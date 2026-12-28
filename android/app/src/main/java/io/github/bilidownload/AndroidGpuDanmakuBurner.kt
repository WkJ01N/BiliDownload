package io.github.bilidownload

import android.graphics.Bitmap
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix as GraphicsMatrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import kotlin.math.abs
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Pure Android native GPU hardware danmaku burner:
 * MediaExtractor -> MediaCodec HW Decoder -> SurfaceTexture (GPU OES)
 * -> EGL14 / GLES20 composite with native Canvas/Paint danmaku overlay (full-color Emoji + CJK)
 * -> MediaCodec HW H.264 Encoder -> MediaMuxer (with zero-reencode direct audio stream copy).
 */
internal object AndroidGpuDanmakuBurner {
    private const val EGL_RECORDABLE_ANDROID = 0x3142
    private const val TIMEOUT_US = 15_000L
    private const val MAX_OVERLAY_HEIGHT = 1080

    private val QUAD_COORDS = floatArrayOf(
        -1f, -1f, 0f, 0f,
         1f, -1f, 1f, 0f,
        -1f,  1f, 0f, 1f,
         1f,  1f, 1f, 1f,
    )

    private const val VERTEX_SHADER = """
        uniform mat4 uMvpMatrix;
        uniform mat4 uTexMatrix;
        attribute vec2 aPosition;
        attribute vec2 aTexCoord;
        varying vec2 vTexCoord;
        void main() {
            gl_Position = uMvpMatrix * vec4(aPosition, 0.0, 1.0);
            vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
        }
    """

    private const val OES_FRAGMENT_SHADER = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        varying vec2 vTexCoord;
        uniform samplerExternalOES sTexture;
        void main() {
            gl_FragColor = texture2D(sTexture, vTexCoord);
        }
    """

    private const val OVERLAY_FRAGMENT_SHADER = """
        precision mediump float;
        varying vec2 vTexCoord;
        uniform sampler2D sTexture;
        void main() {
            gl_FragColor = texture2D(sTexture, vec2(vTexCoord.x, 1.0 - vTexCoord.y));
        }
    """

    suspend fun burn(
        inputMp4: File,
        outputMp4: File,
        comments: List<DanmakuComment>,
        style: DanmakuStyleSettings = DanmakuStyleSettings.DEFAULT,
        onProgress: (Float) -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        val coroutine = currentCoroutineContext()
        val videoExtractor = MediaExtractor()
        var audioExtractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var decoderSurface: Surface? = null
        var surfaceTexture: SurfaceTexture? = null
        var encoderInputSurface: Surface? = null
        var eglState: EglState? = null
        var overlayBitmap: Bitmap? = null
        var callbackThread: HandlerThread? = null
        var success = false

        try {
            videoExtractor.setDataSource(inputMp4.path)
            var videoTrackIndex = -1
            var audioTrackIndex = -1
            var videoFormat: MediaFormat? = null
            var audioFormat: MediaFormat? = null
            for (i in 0 until videoExtractor.trackCount) {
                val fmt = videoExtractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (videoTrackIndex < 0 && mime.startsWith("video/")) {
                    videoTrackIndex = i
                    videoFormat = fmt
                } else if (audioTrackIndex < 0 && mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = fmt
                }
            }
            val srcVideoFmt = videoFormat ?: throw BiliException("无法读取视频轨道，无法烧录弹幕。")
            val srcVideoMime = srcVideoFmt.getString(MediaFormat.KEY_MIME)
                ?: throw BiliException("无法识别视频编码格式。")
            videoExtractor.selectTrack(videoTrackIndex)

            val rawWidth = srcVideoFmt.getInteger(MediaFormat.KEY_WIDTH)
            val rawHeight = srcVideoFmt.getInteger(MediaFormat.KEY_HEIGHT)
            val rotation = if (srcVideoFmt.containsKey(MediaFormat.KEY_ROTATION)) {
                srcVideoFmt.getInteger(MediaFormat.KEY_ROTATION)
            } else 0
            val swapAxes = (rotation % 180) != 0
            val displayWidth = ((if (swapAxes) rawHeight else rawWidth) / 2) * 2
            val displayHeight = ((if (swapAxes) rawWidth else rawHeight) / 2) * 2
            if (displayWidth <= 0 || displayHeight <= 0) throw BiliException("视频分辨率无效。")

            val durationUs = resolveDurationUs(inputMp4, srcVideoFmt, audioFormat)
            val frameRate = when {
                srcVideoFmt.containsKey(MediaFormat.KEY_FRAME_RATE) ->
                    runCatching { srcVideoFmt.getInteger(MediaFormat.KEY_FRAME_RATE) }
                        .getOrElse { runCatching { srcVideoFmt.getFloat(MediaFormat.KEY_FRAME_RATE).roundToInt() }.getOrDefault(30) }
                        .coerceIn(15, 120)
                else -> 30
            }
            val containerVideoBitrate = if (srcVideoFmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
                runCatching { srcVideoFmt.getInteger(MediaFormat.KEY_BIT_RATE) }.getOrDefault(0)
            } else 0
            val containerAudioBitrate = if (audioFormat != null && audioFormat.containsKey(MediaFormat.KEY_BIT_RATE)) {
                runCatching { audioFormat.getInteger(MediaFormat.KEY_BIT_RATE) }.getOrDefault(0)
            } else 0
            val measuredSourceVideoBitrate = measureSourceVideoBitrateBps(
                fileSizeBytes = inputMp4.length(),
                durationUs = durationUs,
                containerVideoBitrateBps = containerVideoBitrate,
                containerAudioBitrateBps = containerAudioBitrate,
                hasAudio = audioTrackIndex >= 0,
            )
            // Pre-layout all danmaku in exact display coordinates
            val placed = DanmakuLayoutEngine.layout(comments, displayWidth, displayHeight, style)
            if (placed.isEmpty()) throw BiliException("没有可渲染的弹幕内容。")

            val burnProfile = detectBurnProfile(placed)
            val targetBitrate = computeTargetBitrate(
                width = displayWidth,
                height = displayHeight,
                fps = frameRate,
                sourceVideoBitrateBps = measuredSourceVideoBitrate,
                sourceMime = srcVideoMime,
                profile = burnProfile,
            )

            // Setup hardware H.264 encoder (prefer High Profile + VBR + 3s GOP for crisp danmaku at compact size)
            fun buildEncFormat(preferHighProfile: Boolean): MediaFormat =
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, displayWidth, displayHeight).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    if (preferHighProfile) {
                        setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                        val level = if (displayWidth.toLong() * displayHeight.toLong() > 1920L * 1080L) {
                            MediaCodecInfo.CodecProfileLevel.AVCLevel52
                        } else {
                            MediaCodecInfo.CodecProfileLevel.AVCLevel42
                        }
                        setInteger(MediaFormat.KEY_LEVEL, level)
                    }
                }
            var enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder = enc
            try {
                enc.configure(buildEncFormat(preferHighProfile = true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (_: Exception) {
                runCatching { enc.release() }
                enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                encoder = enc
                enc.configure(buildEncFormat(preferHighProfile = false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            val encSurface = enc.createInputSurface()
            encoderInputSurface = encSurface
            enc.start()

            // Setup EGL + GLES20 bound to encoder input surface
            val gl = EglState.create(encSurface, displayWidth, displayHeight)
            eglState = gl

            val thread = HandlerThread("BiliDanmakuGl").apply { start() }
            callbackThread = thread
            val frameLock = Object()
            var frameAvailable = false

            val st = SurfaceTexture(gl.oesTextureId)
            surfaceTexture = st
            st.setDefaultBufferSize(rawWidth, rawHeight)
            st.setOnFrameAvailableListener({
                synchronized(frameLock) {
                    frameAvailable = true
                    frameLock.notifyAll()
                }
            }, Handler(thread.looper))
            val decSurface = Surface(st)
            decoderSurface = decSurface

            // Setup hardware decoder -> SurfaceTexture
            val dec = MediaCodec.createDecoderByType(srcVideoMime)
            decoder = dec
            dec.configure(srcVideoFmt, decSurface, null, 0)
            dec.start()

            // Prepare overlay bitmap (capped at 1080p height for blazing speed on 4K inputs)
            val overlayScale = if (displayHeight > MAX_OVERLAY_HEIGHT) {
                MAX_OVERLAY_HEIGHT.toFloat() / displayHeight.toFloat()
            } else 1f
            val bmpW = max(2, (displayWidth * overlayScale).roundToInt())
            val bmpH = max(2, (displayHeight * overlayScale).roundToInt())
            val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
            overlayBitmap = bmp
            val canvas = Canvas(bmp)
            gl.initOverlayTexture(bmp)

            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                this.style = Paint.Style.STROKE
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
            }
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                this.style = Paint.Style.FILL
            }
            val boldTypeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            val normalTypeface = Typeface.DEFAULT
            val frameScratchPath = Path()
            val frameScratchMatrix = GraphicsMatrix()
            val frameFontMetrics = Paint.FontMetrics()
            val frameCamera = Camera()

            val outMuxer = MediaMuxer(outputMp4.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = outMuxer
            var muxerVideoTrack = -1
            var muxerAudioTrack = -1
            var muxerStarted = false

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            val stMatrix = FloatArray(16)
            val mvpMatrix = FloatArray(16)
            Matrix.setIdentityM(mvpMatrix, 0)
            if (rotation != 0) {
                Matrix.rotateM(mvpMatrix, 0, -rotation.toFloat(), 0f, 0f, 1f)
            }
            val identityMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

            var inputDone = false
            var decoderDone = false
            var encoderDone = false
            var lastProgressMs = 0L
            var firstPtsUs = -1L
            var cursor = 0
            val activeBuffer = ArrayList<Pair<Int, PlacedDanmaku>>(64)
            val basPathCache = HashMap<Int, Pair<Path, Int>>()
            val basEvictKeys = ArrayList<Int>(16)
            onProgress(0f)

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) enc.signalEndOfInputStream()
                var eosEmptySpins = 0
                while (true) {
                    coroutine.ensureActive()
                    val outIndex = enc.dequeueOutputBuffer(encInfo, if (endOfStream) TIMEOUT_US else 0L)
                    when {
                        outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                            if (++eosEmptySpins >= 300) {
                                encoderDone = true
                                break
                            }
                        }
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            eosEmptySpins = 0
                            if (muxerStarted) throw BiliException("编码器输出格式异常变更。")
                            muxerVideoTrack = outMuxer.addTrack(enc.outputFormat)
                            if (audioFormat != null) {
                                muxerAudioTrack = outMuxer.addTrack(audioFormat)
                            }
                            outMuxer.start()
                            muxerStarted = true
                        }
                        outIndex >= 0 -> {
                            eosEmptySpins = 0
                            val encodedBuf = enc.getOutputBuffer(outIndex)
                            if (encodedBuf != null && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && encInfo.size > 0) {
                                if (!muxerStarted) throw BiliException("混流器尚未就绪。")
                                encodedBuf.position(encInfo.offset)
                                encodedBuf.limit(encInfo.offset + encInfo.size)
                                outMuxer.writeSampleData(muxerVideoTrack, encodedBuf, encInfo)
                            }
                            val eos = (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            enc.releaseOutputBuffer(outIndex, false)
                            if (eos) {
                                encoderDone = true
                                break
                            }
                        }
                    }
                }
            }

            while (!encoderDone) {
                coroutine.ensureActive()

                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = dec.getInputBuffer(inIdx)!!
                        val sampleSize = videoExtractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val pts = videoExtractor.sampleTime
                            dec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                            videoExtractor.advance()
                        }
                    }
                }

                if (!decoderDone) {
                    val outIdx = dec.dequeueOutputBuffer(decInfo, TIMEOUT_US)
                    if (outIdx >= 0) {
                        val eos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val doRender = decInfo.size > 0
                        if (doRender) {
                            synchronized(frameLock) { frameAvailable = false }
                        }
                        dec.releaseOutputBuffer(outIdx, doRender)
                        if (doRender) {
                            synchronized(frameLock) {
                                val deadline = SystemClock.uptimeMillis() + 1500L
                                while (!frameAvailable) {
                                    val waitMs = deadline - SystemClock.uptimeMillis()
                                    if (waitMs <= 0L) break
                                    frameLock.wait(waitMs)
                                }
                                frameAvailable = false
                            }
                            st.updateTexImage()
                            st.getTransformMatrix(stMatrix)

                            val ptsMs = (decInfo.presentationTimeUs / 1000L).toInt()
                            // Advance sweep cursor & gather active danmaku for this exact frame
                            while (cursor < placed.size && placed[cursor].endMs <= ptsMs) cursor++
                            activeBuffer.clear()
                            var i = cursor
                            while (i < placed.size && placed[i].startMs <= ptsMs) {
                                val item = placed[i]
                                if (item.endMs > ptsMs) activeBuffer += i to item
                                i++
                            }
                            if (basPathCache.isNotEmpty()) {
                                basEvictKeys.clear()
                                for ((k, v) in basPathCache) {
                                    if (v.second <= ptsMs) basEvictKeys += k
                                }
                                for (k in basEvictKeys) basPathCache.remove(k)
                            }

                            gl.drawVideoFrame(mvpMatrix, stMatrix)
                            if (activeBuffer.isNotEmpty()) {
                                drawDanmakuOverlay(
                                    canvas = canvas,
                                    active = activeBuffer,
                                    ptsMs = ptsMs,
                                    scale = overlayScale,
                                    displayWidth = displayWidth,
                                    displayHeight = displayHeight,
                                    strokePaint = strokePaint,
                                    fillPaint = fillPaint,
                                    boldTypeface = boldTypeface,
                                    normalTypeface = normalTypeface,
                                    scratchPath = frameScratchPath,
                                    scratchMatrix = frameScratchMatrix,
                                    fontMetrics = frameFontMetrics,
                                    camera = frameCamera,
                                    basPathCache = basPathCache,
                                )
                                gl.uploadAndDrawOverlay(bmp, identityMatrix)
                            }
                            gl.swapBuffers(decInfo.presentationTimeUs * 1000L)

                            if (durationUs > 0L) {
                                if (firstPtsUs < 0L) firstPtsUs = decInfo.presentationTimeUs
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastProgressMs >= 100L) {
                                    lastProgressMs = now
                                    val relUs = (decInfo.presentationTimeUs - firstPtsUs).coerceAtLeast(0L)
                                    onProgress((relUs.toFloat() / durationUs.toFloat()).coerceIn(0f, 0.99f))
                                }
                            }
                        }
                        if (eos) {
                            decoderDone = true
                            drainEncoder(endOfStream = true)
                        } else {
                            drainEncoder(endOfStream = false)
                        }
                    } else {
                        drainEncoder(endOfStream = false)
                    }
                } else {
                    drainEncoder(endOfStream = true)
                }
            }

            // Copy original audio track directly without re-encoding
            if (muxerStarted && muxerAudioTrack >= 0 && audioTrackIndex >= 0) {
                val aExt = MediaExtractor()
                audioExtractor = aExt
                aExt.setDataSource(inputMp4.path)
                aExt.selectTrack(audioTrackIndex)
                val maxBuf = audioFormat?.takeIf { it.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE) }
                    ?.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)?.coerceAtLeast(65_536) ?: 262_144
                val audioBuf = ByteBuffer.allocateDirect(maxBuf)
                val audioInfo = MediaCodec.BufferInfo()
                while (true) {
                    coroutine.ensureActive()
                    val size = aExt.readSampleData(audioBuf, 0)
                    if (size < 0) break
                    audioInfo.offset = 0
                    audioInfo.size = size
                    audioInfo.presentationTimeUs = aExt.sampleTime
                    audioInfo.flags = if ((aExt.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                    outMuxer.writeSampleData(muxerAudioTrack, audioBuf, audioInfo)
                    aExt.advance()
                }
            }

            if (muxerStarted) {
                outMuxer.stop()
                success = outputMp4.isFile && outputMp4.length() > 0L
            }
            if (!success) throw BiliException("硬件烧录未生成有效的视频文件。")
            onProgress(1f)
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor?.release() }
            runCatching { muxer?.release() }
            runCatching { decoderSurface?.release() }
            runCatching { surfaceTexture?.release() }
            runCatching { eglState?.release() }
            runCatching { encoderInputSurface?.release() }
            runCatching { overlayBitmap?.recycle() }
            runCatching { callbackThread?.quitSafely() }
            if (!success) runCatching { outputMp4.delete() }
        }
    }

    private val thumbsUpBasePath: Path by lazy {
        Path().apply {
            // Left cuff
            addRoundRect(RectF(2f, 11f, 6.4f, 21.2f), 1.4f, 1.4f, Path.Direction.CW)
            // Palm + raised thumb silhouette in 24x24 normalized box
            moveTo(8.2f, 11.4f)
            lineTo(12.2f, 4.0f)
            quadTo(13.2f, 2.2f, 14.9f, 3.0f)
            quadTo(16.1f, 3.8f, 15.4f, 6.2f)
            lineTo(14.5f, 9.2f)
            lineTo(19.6f, 9.2f)
            quadTo(22.1f, 9.2f, 21.7f, 11.8f)
            lineTo(20.5f, 18.8f)
            quadTo(20.1f, 21.2f, 17.6f, 21.2f)
            lineTo(9.4f, 21.2f)
            quadTo(8.2f, 21.2f, 8.2f, 19.8f)
            close()
        }
    }

    internal fun drawDanmakuItem(
        canvas: Canvas,
        item: PlacedDanmaku,
        x: Float,
        topY: Float,
        fontPx: Float,
        outlinePx: Float,
        strokePaint: Paint,
        fillPaint: Paint,
        boldTypeface: Typeface,
        normalTypeface: Typeface,
        scratchPath: Path = Path(),
        scratchMatrix: GraphicsMatrix = GraphicsMatrix(),
        fontMetrics: Paint.FontMetrics = Paint.FontMetrics(),
        opacityOverride: Float = item.opacity,
        camera: Camera? = null,
    ) {
        val alphaInt = (opacityOverride.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        if (alphaInt <= 1) return
        val typeface = if (item.bold) boldTypeface else normalTypeface
        val effectiveOutline = if (item.hasOutline) outlinePx else 0f
        strokePaint.typeface = typeface
        strokePaint.textSize = fontPx
        strokePaint.strokeWidth = max(1.4f, effectiveOutline * 2f)
        strokePaint.color = Color.argb((alphaInt * 0.92f).roundToInt().coerceIn(0, 255), 0, 0, 0)

        val hasAdvancedTransform = item.isAdvanced && (abs(item.rotateZDeg) > 0.01f || abs(item.rotateYDeg) > 0.01f)
        if (hasAdvancedTransform) {
            canvas.save()
            canvas.translate(x, topY)
            if (abs(item.rotateZDeg) > 0.01f) {
                canvas.rotate(item.rotateZDeg)
            }
            if (abs(item.rotateYDeg) > 0.01f && camera != null) {
                camera.save()
                camera.rotateY(item.rotateYDeg)
                camera.applyToCanvas(canvas)
                camera.restore()
            }
        }
        val drawX = if (hasAdvancedTransform) 0f else x
        val drawY = if (hasAdvancedTransform) 0f else topY

        var textX = drawX
        if (!item.isAdvanced && item.isHighLike) {
            val iconSize = fontPx * 0.92f
            val iconScale = iconSize / 24f
            val iconTop = drawY + fontPx * 0.08f
            scratchMatrix.reset()
            scratchMatrix.setScale(iconScale, iconScale)
            scratchMatrix.postTranslate(drawX, iconTop)
            thumbsUpBasePath.transform(scratchMatrix, scratchPath)

            fillPaint.shader = null
            fillPaint.color = Color.argb(
                alphaInt,
                (DanmakuLayoutEngine.HIGH_LIKE_GOLD_RGB ushr 16) and 0xFF,
                (DanmakuLayoutEngine.HIGH_LIKE_GOLD_RGB ushr 8) and 0xFF,
                DanmakuLayoutEngine.HIGH_LIKE_GOLD_RGB and 0xFF,
            )
            canvas.drawPath(scratchPath, strokePaint)
            canvas.drawPath(scratchPath, fillPaint)
            textX = drawX + DanmakuLayoutEngine.highLikeIconAdvancePx(fontPx)
        }

        fillPaint.typeface = typeface
        fillPaint.textSize = fontPx
        if (item.isVipGradual) {
            val span = max(fontPx * 2.5f, fillPaint.measureText(item.text))
            val c0 = Color.argb(
                alphaInt,
                (DanmakuLayoutEngine.VIP_PINK_START_RGB ushr 16) and 0xFF,
                (DanmakuLayoutEngine.VIP_PINK_START_RGB ushr 8) and 0xFF,
                DanmakuLayoutEngine.VIP_PINK_START_RGB and 0xFF,
            )
            val c1 = Color.argb(
                alphaInt,
                (DanmakuLayoutEngine.VIP_PINK_MID_RGB ushr 16) and 0xFF,
                (DanmakuLayoutEngine.VIP_PINK_MID_RGB ushr 8) and 0xFF,
                DanmakuLayoutEngine.VIP_PINK_MID_RGB and 0xFF,
            )
            val c2 = Color.argb(
                alphaInt,
                (DanmakuLayoutEngine.VIP_PINK_END_RGB ushr 16) and 0xFF,
                (DanmakuLayoutEngine.VIP_PINK_END_RGB ushr 8) and 0xFF,
                DanmakuLayoutEngine.VIP_PINK_END_RGB and 0xFF,
            )
            fillPaint.color = c0
            fillPaint.shader = LinearGradient(
                textX,
                0f,
                textX + span,
                0f,
                intArrayOf(c0, c1, c2),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        } else {
            fillPaint.shader = null
            fillPaint.color = Color.argb(
                alphaInt,
                (item.rgbColor ushr 16) and 0xFF,
                (item.rgbColor ushr 8) and 0xFF,
                item.rgbColor and 0xFF,
            )
        }

        fillPaint.getFontMetrics(fontMetrics)
        val baseLineY = drawY - fontMetrics.top
        if (item.isAdvanced && item.text.indexOf('\n') >= 0) {
            val lineStep = fontPx * 1.22f
            val lines = item.text.split('\n')
            for (idx in lines.indices) {
                val line = lines[idx]
                val ly = baseLineY + idx * lineStep
                if (effectiveOutline > 0.01f) canvas.drawText(line, textX, ly, strokePaint)
                canvas.drawText(line, textX, ly, fillPaint)
            }
        } else {
            if (effectiveOutline > 0.01f) canvas.drawText(item.text, textX, baseLineY, strokePaint)
            canvas.drawText(item.text, textX, baseLineY, fillPaint)
        }
        fillPaint.shader = null
        if (hasAdvancedTransform) {
            canvas.restore()
        }
    }

    private fun buildAndroidPath(svgPathData: String): Path? {
        val segs = SvgPathParser.parse(svgPathData)
        if (segs.isEmpty()) return null
        val path = Path().apply { fillType = Path.FillType.WINDING }
        for (s in segs) {
            when (s.command) {
                SvgPathParser.CMD_MOVE -> path.moveTo(s.x1, s.y1)
                SvgPathParser.CMD_LINE -> path.lineTo(s.x1, s.y1)
                SvgPathParser.CMD_CUBIC -> path.cubicTo(s.x1, s.y1, s.x2, s.y2, s.x3, s.y3)
                SvgPathParser.CMD_QUAD -> path.quadTo(s.x1, s.y1, s.x2, s.y2)
                SvgPathParser.CMD_CLOSE -> path.close()
            }
        }
        return path
    }

    private fun drawBasPathItem(
        canvas: Canvas,
        placedIdx: Int,
        item: PlacedDanmaku,
        ptsMs: Int,
        scale: Float,
        displayWidth: Int,
        displayHeight: Int,
        strokePaint: Paint,
        fillPaint: Paint,
        camera: Camera,
        basPathCache: MutableMap<Int, Pair<Path, Int>>,
    ) {
        val bp = item.basPath ?: return
        val st = item.sampleBasState(ptsMs)
        if (st.alpha <= 0.005f) return
        val path = basPathCache[placedIdx]?.first ?: buildAndroidPath(bp.svgPathData)?.also {
            basPathCache[placedIdx] = it to item.endMs
        } ?: return

        val w = displayWidth.toFloat()
        val h = displayHeight.toFloat()
        var renderW = if (bp.widthValue > 0f) {
            if (bp.widthPercent) bp.widthValue * w else bp.widthValue * (w / 1280f)
        } else 0f
        var renderH = if (bp.heightValue > 0f) {
            if (bp.heightPercent) bp.heightValue * h else bp.heightValue * (h / 720f)
        } else 0f
        val vbScaleX: Float
        val vbScaleY: Float
        if (bp.viewBoxWidth > 0f && bp.viewBoxHeight > 0f) {
            if (renderW > 0f && renderH <= 0f) renderH = renderW * (bp.viewBoxHeight / bp.viewBoxWidth)
            else if (renderH > 0f && renderW <= 0f) renderW = renderH * (bp.viewBoxWidth / bp.viewBoxHeight)
            else if (renderW <= 0f && renderH <= 0f) { renderW = w; renderH = h }
            vbScaleX = renderW / bp.viewBoxWidth
            vbScaleY = renderH / bp.viewBoxHeight
        } else {
            vbScaleX = w / 1280f
            vbScaleY = h / 720f
        }

        canvas.save()
        canvas.translate(st.x * scale, st.y * scale)
        if (abs(st.rotateZDeg) > 0.01f) canvas.rotate(st.rotateZDeg)
        if (abs(st.rotateYDeg) > 0.01f) {
            camera.save()
            camera.rotateY(st.rotateYDeg)
            camera.applyToCanvas(canvas)
            camera.restore()
        }
        val sx = vbScaleX * st.scale * scale
        val sy = vbScaleY * st.scale * scale
        canvas.scale(sx, sy)
        if (bp.viewBoxX != 0f || bp.viewBoxY != 0f) {
            canvas.translate(-bp.viewBoxX, -bp.viewBoxY)
        }
        val fillAlphaInt = ((st.alpha * bp.fillAlpha).coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        if (fillAlphaInt > 1) {
            fillPaint.shader = null
            fillPaint.color = Color.argb(
                fillAlphaInt,
                (bp.fillColorRgb ushr 16) and 0xFF,
                (bp.fillColorRgb ushr 8) and 0xFF,
                bp.fillColorRgb and 0xFF,
            )
            canvas.drawPath(path, fillPaint)
        }
        val strokeAlphaInt = ((st.alpha * bp.borderAlpha).coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        if (bp.borderWidth > 0.01f && strokeAlphaInt > 1) {
            val avgScale = max(0.001f, (abs(sx) + abs(sy)) * 0.5f)
            strokePaint.strokeWidth = (bp.borderWidth * scale) / avgScale
            strokePaint.color = Color.argb(
                strokeAlphaInt,
                (bp.borderColorRgb ushr 16) and 0xFF,
                (bp.borderColorRgb ushr 8) and 0xFF,
                bp.borderColorRgb and 0xFF,
            )
            canvas.drawPath(path, strokePaint)
        }
        canvas.restore()
    }

    private fun drawDanmakuOverlay(
        canvas: Canvas,
        active: List<Pair<Int, PlacedDanmaku>>,
        ptsMs: Int,
        scale: Float,
        displayWidth: Int,
        displayHeight: Int,
        strokePaint: Paint,
        fillPaint: Paint,
        boldTypeface: Typeface,
        normalTypeface: Typeface,
        scratchPath: Path,
        scratchMatrix: GraphicsMatrix,
        fontMetrics: Paint.FontMetrics,
        camera: Camera,
        basPathCache: MutableMap<Int, Pair<Path, Int>>,
    ) {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        for ((placedIdx, item) in active) {
            if (item.basPath != null) {
                drawBasPathItem(
                    canvas = canvas,
                    placedIdx = placedIdx,
                    item = item,
                    ptsMs = ptsMs,
                    scale = scale,
                    displayWidth = displayWidth,
                    displayHeight = displayHeight,
                    strokePaint = strokePaint,
                    fillPaint = fillPaint,
                    camera = camera,
                    basPathCache = basPathCache,
                )
                continue
            }
            if (item.basText != null) {
                val st = item.sampleBasState(ptsMs)
                if (st.alpha <= 0.005f) continue
                drawDanmakuItem(
                    canvas = canvas,
                    item = item.copy(rotateZDeg = st.rotateZDeg, rotateYDeg = st.rotateYDeg),
                    x = st.x * scale,
                    topY = st.y * scale,
                    fontPx = item.fontPx * st.scale * scale,
                    outlinePx = item.outlinePx * scale,
                    strokePaint = strokePaint,
                    fillPaint = fillPaint,
                    boldTypeface = boldTypeface,
                    normalTypeface = normalTypeface,
                    scratchPath = scratchPath,
                    scratchMatrix = scratchMatrix,
                    fontMetrics = fontMetrics,
                    opacityOverride = st.alpha,
                    camera = camera,
                )
                continue
            }
            val op = item.currentOpacity(ptsMs)
            if (op <= 0.005f) continue
            val (px, py) = item.currentPosition(ptsMs)
            drawDanmakuItem(
                canvas = canvas,
                item = item,
                x = px * scale,
                topY = py * scale,
                fontPx = item.fontPx * scale,
                outlinePx = item.outlinePx * scale,
                strokePaint = strokePaint,
                fillPaint = fillPaint,
                boldTypeface = boldTypeface,
                normalTypeface = normalTypeface,
                scratchPath = scratchPath,
                scratchMatrix = scratchMatrix,
                fontMetrics = fontMetrics,
                opacityOverride = op,
                camera = camera,
            )
        }
    }

    private fun resolveDurationUs(inputMp4: File, videoFormat: MediaFormat, audioFormat: MediaFormat?): Long {
        if (videoFormat.containsKey(MediaFormat.KEY_DURATION)) {
            val v = runCatching { videoFormat.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)
            if (v > 0L) return v
        }
        if (audioFormat != null && audioFormat.containsKey(MediaFormat.KEY_DURATION)) {
            val a = runCatching { audioFormat.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)
            if (a > 0L) return a
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(inputMp4.path)
            val ms = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (ms > 0L) ms * 1000L else 0L
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    internal fun measureSourceVideoBitrateBps(
        fileSizeBytes: Long,
        durationUs: Long,
        containerVideoBitrateBps: Int,
        containerAudioBitrateBps: Int,
        hasAudio: Boolean,
    ): Long {
        if (containerVideoBitrateBps in 200_000..40_000_000) {
            return containerVideoBitrateBps.toLong()
        }
        if (fileSizeBytes <= 0L || durationUs <= 250_000L) return 0L
        val totalBps = ((fileSizeBytes.toDouble() * 8_000_000.0) / durationUs.toDouble()).roundToLong()
        val audioBps = when {
            !hasAudio -> 0L
            containerAudioBitrateBps in 32_000..1_000_000 -> containerAudioBitrateBps.toLong()
            else -> 128_000L
        }
        return (totalBps - audioBps).coerceAtLeast(0L)
    }

    internal fun detectBurnProfile(placed: List<PlacedDanmaku>): DanmakuBurnProfile {
        if (placed.isEmpty()) return DanmakuBurnProfile.None
        var hasRegular = false
        var hasAdvanced = false
        for (item in placed) {
            if (item.isAdvanced || item.isBas) {
                hasAdvanced = true
            } else if (!(item.startMs == 0 && item.isFixed && item.text.startsWith("原视频："))) {
                hasRegular = true
            }
            if (hasRegular && hasAdvanced) return DanmakuBurnProfile.RegularAndAdvanced
        }
        return when {
            hasRegular && hasAdvanced -> DanmakuBurnProfile.RegularAndAdvanced
            hasRegular -> DanmakuBurnProfile.RegularOnly
            hasAdvanced -> DanmakuBurnProfile.AdvancedOnly
            else -> DanmakuBurnProfile.BvidIntroOnly
        }
    }

    internal fun computeTargetBitrate(
        width: Int,
        height: Int,
        fps: Int,
        sourceVideoBitrateBps: Long,
        sourceMime: String? = null,
        profile: DanmakuBurnProfile = DanmakuBurnProfile.RegularOnly,
    ): Int {
        val safeW = width.coerceAtLeast(16).toDouble()
        val safeH = height.coerceAtLeast(16).toDouble()
        val safeFps = fps.coerceIn(15, 120).toDouble()
        // Sublinear FPS scaling: 60fps needs ~1.41x of 30fps, not 2.0x.
        val fpsScale = sqrt(safeFps / 30.0)
        val refBps = (safeW * safeH * 30.0 * fpsScale * 0.055).roundToLong()
        val minRatio: Double
        val minLow: Long
        val minHigh: Long
        val maxRatio: Double
        val maxHigh: Long
        val fallbackScale: Double
        when (profile) {
            DanmakuBurnProfile.BvidIntroOnly -> {
                minRatio = 0.16; minLow = 250_000L; minHigh = 1_600_000L
                maxRatio = 2.00; maxHigh = 20_000_000L; fallbackScale = 0.85
            }
            DanmakuBurnProfile.AdvancedOnly -> {
                minRatio = 0.28; minLow = 400_000L; minHigh = 2_800_000L
                maxRatio = 2.15; maxHigh = 22_000_000L; fallbackScale = 0.96
            }
            DanmakuBurnProfile.RegularAndAdvanced -> {
                minRatio = 0.40; minLow = 600_000L; minHigh = 4_000_000L
                maxRatio = 2.35; maxHigh = 24_000_000L; fallbackScale = 1.06
            }
            else -> {
                minRatio = 0.35; minLow = 500_000L; minHigh = 3_500_000L
                maxRatio = 2.20; maxHigh = 22_000_000L; fallbackScale = 1.00
            }
        }
        val minBps = (refBps * minRatio).roundToLong().coerceIn(minLow, minHigh)
        val maxBps = (refBps * maxRatio).roundToLong().coerceIn(3_000_000L, maxHigh)
        if (sourceVideoBitrateBps <= 0L) {
            return (refBps * fallbackScale).roundToLong().coerceIn(minBps, maxBps).toInt()
        }
        val mime = sourceMime?.lowercase().orEmpty()
        val codecFactor = when {
            mime.contains("hevc") || mime.contains("h265") -> when (profile) {
                DanmakuBurnProfile.BvidIntroOnly -> 1.12
                DanmakuBurnProfile.AdvancedOnly -> 1.16
                DanmakuBurnProfile.RegularAndAdvanced -> 1.24
                else -> 1.18
            }
            mime.contains("av01") || mime.contains("av1") || mime.contains("vp9") -> when (profile) {
                DanmakuBurnProfile.BvidIntroOnly -> 1.16
                DanmakuBurnProfile.AdvancedOnly -> 1.20
                DanmakuBurnProfile.RegularAndAdvanced -> 1.28
                else -> 1.22
            }
            else -> when (profile) {
                DanmakuBurnProfile.BvidIntroOnly -> 1.00
                DanmakuBurnProfile.AdvancedOnly -> 1.03
                DanmakuBurnProfile.RegularAndAdvanced -> 1.10
                else -> 1.05
            }
        }
        return (sourceVideoBitrateBps.toDouble() * codecFactor).roundToLong()
            .coerceIn(minBps, maxBps)
            .toInt()
    }

    private class EglState private constructor(
        private val display: EGLDisplay,
        private val context: EGLContext,
        private val surface: EGLSurface,
        private val width: Int,
        private val height: Int,
        val oesTextureId: Int,
        private val overlayTextureId: Int,
        private val oesProgram: ShaderProgram,
        private val overlayProgram: ShaderProgram,
        private val vertexBuffer: FloatBuffer,
    ) {
        fun initOverlayTexture(bitmap: Bitmap) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextureId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        }

        fun drawVideoFrame(mvpMatrix: FloatArray, texMatrix: FloatArray) {
            GLES20.glViewport(0, 0, width, height)
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            drawQuad(oesProgram, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId, mvpMatrix, texMatrix)
        }

        fun uploadAndDrawOverlay(bitmap: Bitmap, identityMatrix: FloatArray) {
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextureId)
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
            drawQuad(overlayProgram, GLES20.GL_TEXTURE_2D, overlayTextureId, identityMatrix, identityMatrix)
        }

        fun swapBuffers(ptsNanos: Long) {
            EGLExt.eglPresentationTimeANDROID(display, surface, ptsNanos)
            EGL14.eglSwapBuffers(display, surface)
        }

        private fun drawQuad(
            program: ShaderProgram,
            target: Int,
            texId: Int,
            mvpMatrix: FloatArray,
            texMatrix: FloatArray,
        ) {
            GLES20.glUseProgram(program.id)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(target, texId)
            GLES20.glUniformMatrix4fv(program.uMvp, 1, false, mvpMatrix, 0)
            GLES20.glUniformMatrix4fv(program.uTex, 1, false, texMatrix, 0)

            vertexBuffer.position(0)
            GLES20.glEnableVertexAttribArray(program.aPos)
            GLES20.glVertexAttribPointer(program.aPos, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)

            vertexBuffer.position(2)
            GLES20.glEnableVertexAttribArray(program.aTex)
            GLES20.glVertexAttribPointer(program.aTex, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(program.aPos)
            GLES20.glDisableVertexAttribArray(program.aTex)
        }

        fun release() {
            GLES20.glDeleteProgram(oesProgram.id)
            GLES20.glDeleteProgram(overlayProgram.id)
            GLES20.glDeleteTextures(2, intArrayOf(oesTextureId, overlayTextureId), 0)
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(display)
        }

        companion object {
            fun create(outputSurface: Surface, width: Int, height: Int): EglState {
                val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                if (display == EGL14.EGL_NO_DISPLAY) throw BiliException("无法初始化 GPU EGL 显示设备。")
                val version = IntArray(2)
                if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
                    throw BiliException("无法初始化 GPU EGL。")
                }
                val attribList = intArrayOf(
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE,
                )
                val configs = arrayOfNulls<EGLConfig>(1)
                val numConfigs = IntArray(1)
                if (!EGL14.eglChooseConfig(display, attribList, 0, configs, 0, 1, numConfigs, 0) || configs[0] == null) {
                    EGL14.eglTerminate(display)
                    throw BiliException("设备不支持可录制 GPU 渲染配置。")
                }
                val context = EGL14.eglCreateContext(
                    display,
                    configs[0],
                    EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                    0,
                )
                if (context == EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglTerminate(display)
                    throw BiliException("无法创建 GPU OpenGL ES 上下文。")
                }
                val surface = EGL14.eglCreateWindowSurface(display, configs[0], outputSurface, intArrayOf(EGL14.EGL_NONE), 0)
                if (surface == EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                    throw BiliException("无法绑定编码器 GPU 渲染面。")
                }
                if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                    EGL14.eglDestroySurface(display, surface)
                    EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                    throw BiliException("无法激活 GPU 渲染上下文。")
                }

                val textures = IntArray(2)
                GLES20.glGenTextures(2, textures, 0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textures[0])
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

                val oesProg = ShaderProgram.compile(VERTEX_SHADER, OES_FRAGMENT_SHADER)
                val ovlProg = ShaderProgram.compile(VERTEX_SHADER, OVERLAY_FRAGMENT_SHADER)
                val vb = ByteBuffer.allocateDirect(QUAD_COORDS.size * 4)
                    .order(ByteOrder.nativeOrder())
                    .asFloatBuffer()
                    .apply { put(QUAD_COORDS); position(0) }

                return EglState(display, context, surface, width, height, textures[0], textures[1], oesProg, ovlProg, vb)
            }
        }
    }

    private data class ShaderProgram(
        val id: Int,
        val aPos: Int,
        val aTex: Int,
        val uMvp: Int,
        val uTex: Int,
    ) {
        companion object {
            fun compile(vertexSrc: String, fragmentSrc: String): ShaderProgram {
                val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
                val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
                val program = GLES20.glCreateProgram()
                GLES20.glAttachShader(program, vs)
                GLES20.glAttachShader(program, fs)
                GLES20.glLinkProgram(program)
                val linked = IntArray(1)
                GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
                GLES20.glDeleteShader(vs)
                GLES20.glDeleteShader(fs)
                if (linked[0] == 0) {
                    val log = GLES20.glGetProgramInfoLog(program)
                    GLES20.glDeleteProgram(program)
                    throw BiliException("GPU 着色器链接失败：$log")
                }
                return ShaderProgram(
                    id = program,
                    aPos = GLES20.glGetAttribLocation(program, "aPosition"),
                    aTex = GLES20.glGetAttribLocation(program, "aTexCoord"),
                    uMvp = GLES20.glGetUniformLocation(program, "uMvpMatrix"),
                    uTex = GLES20.glGetUniformLocation(program, "uTexMatrix"),
                )
            }

            private fun compileShader(type: Int, src: String): Int {
                val shader = GLES20.glCreateShader(type)
                GLES20.glShaderSource(shader, src)
                GLES20.glCompileShader(shader)
                val compiled = IntArray(1)
                GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
                if (compiled[0] == 0) {
                    val log = GLES20.glGetShaderInfoLog(shader)
                    GLES20.glDeleteShader(shader)
                    throw BiliException("GPU 着色器编译失败：$log")
                }
                return shader
            }
        }
    }
}
