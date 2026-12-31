package io.github.bilidownload

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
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
import android.opengl.Matrix
import android.os.Build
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
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

internal enum class VideoCompressionPreset(val label: String, val description: String) {
    None("不压缩", "保持原始下载文件不变。"),
    Light("画质优先", "肉眼几乎无损，优先保留画面细节与原音轨，适度削减冗余码率。"),
    Balanced("智能均衡", "画质与体积最佳平衡，原音轨零重编码直通，通常可节省 25%–50% 体积。"),
    Compact("高压缩率", "保持原分辨率与原音轨，更积极地压缩视频码率，适合节省存储与分享。");

    companion object {
        fun fromSetting(raw: String?): VideoCompressionPreset =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: None
    }
}

internal enum class VideoCompressionCodec { H264, Hevc }

internal data class VideoCompressionOptions(
    val preset: VideoCompressionPreset = VideoCompressionPreset.Balanced,
    val preferHevc: Boolean = true,
)

internal data class VideoCompressionPlan(
    val shouldCompress: Boolean,
    val targetVideoBitrateBps: Int,
    val targetCodec: VideoCompressionCodec,
    val skipReason: String = "",
)

internal data class VideoCompressionOutcome(
    val compressed: Boolean,
    val keptOriginal: Boolean,
    val originalBytes: Long,
    val finalBytes: Long,
    val outputFile: File,
    val codecUsed: String,
    val usedHardware: Boolean,
    val summary: String,
) {
    val savedBytes: Long get() = (originalBytes - finalBytes).coerceAtLeast(0L)
    val savedPercent: Double
        get() = if (originalBytes > 0L) ((originalBytes - finalBytes) * 100.0 / originalBytes).coerceAtLeast(0.0) else 0.0
}

internal object VideoCompressionPolicy {
    fun plan(
        width: Int,
        height: Int,
        fps: Double,
        sourceVideoBitrateBps: Long,
        sourceCodec: String?,
        preset: VideoCompressionPreset,
        preferHevc: Boolean,
        hevcEncoderAvailable: Boolean,
    ): VideoCompressionPlan {
        if (preset == VideoCompressionPreset.None) {
            return VideoCompressionPlan(false, 0, VideoCompressionCodec.H264, "未开启视频压缩")
        }

        val safeW = width.coerceAtLeast(16)
        val safeH = height.coerceAtLeast(16)
        val safeFps = if (fps.isFinite()) fps.coerceIn(15.0, 120.0) else 30.0
        val useHevc = preferHevc && hevcEncoderAvailable
        val targetCodec = if (useHevc) VideoCompressionCodec.Hevc else VideoCompressionCodec.H264

        val fpsScale = sqrt(safeFps / 30.0)
        val h264RefBps = safeW.toDouble() * safeH.toDouble() * 30.0 * fpsScale * 0.055
        val codecEfficiency = if (useHevc) 0.66 else 1.0

        val ratioH264Src: Double
        val ratioModernSrc: Double
        val floorFactor: Double
        val capFactor: Double
        when (preset) {
            VideoCompressionPreset.Light -> {
                ratioH264Src = 0.80; ratioModernSrc = 0.90; floorFactor = 0.42; capFactor = 1.35
            }
            VideoCompressionPreset.Compact -> {
                ratioH264Src = 0.56; ratioModernSrc = 0.68; floorFactor = 0.22; capFactor = 0.92
            }
            else -> {
                ratioH264Src = 0.68; ratioModernSrc = 0.80; floorFactor = 0.30; capFactor = 1.12
            }
        }

        val src = sourceCodec.orEmpty().lowercase(Locale.ROOT)
        val srcIsModern = "hevc" in src || "h265" in src || "hvc1" in src || "av01" in src || "av1" in src || "vp9" in src

        val minAbsoluteBps = if (useHevc) 180_000L else 260_000L
        val maxAbsoluteBps = if (useHevc) 16_000_000L else 22_000_000L
        val qualityFloorBps = (h264RefBps * codecEfficiency * floorFactor).roundToLong()
            .coerceIn(minAbsoluteBps, if (useHevc) 2_800_000L else 4_000_000L)
        val qualityCapBps = (h264RefBps * codecEfficiency * capFactor).roundToLong()
            .coerceIn(max(qualityFloorBps + 100_000L, 1_500_000L), maxAbsoluteBps)

        if (sourceVideoBitrateBps <= 0L) {
            val fallbackScale = when (preset) {
                VideoCompressionPreset.Light -> 0.78
                VideoCompressionPreset.Compact -> 0.52
                else -> 0.64
            }
            val clamped = (h264RefBps * codecEfficiency * fallbackScale).roundToLong()
                .coerceIn(qualityFloorBps, qualityCapBps)
            return VideoCompressionPlan(true, clamped.toInt(), targetCodec)
        }

        val effectiveRatio = when {
            srcIsModern && !useHevc -> when (preset) {
                VideoCompressionPreset.Light -> 0.88
                VideoCompressionPreset.Compact -> 0.72
                else -> 0.82
            }
            !srcIsModern && useHevc -> ratioH264Src * 0.82
            srcIsModern -> ratioModernSrc
            else -> ratioH264Src
        }

        val desired = min((sourceVideoBitrateBps * effectiveRatio).roundToLong(), qualityCapBps)
        val target = max(desired, qualityFloorBps)

        if (target >= (sourceVideoBitrateBps * 0.93).roundToLong()) {
            return VideoCompressionPlan(false, 0, targetCodec, "原视频码率已足够紧凑，保留原画质无需重编码")
        }

        return VideoCompressionPlan(true, target.coerceIn(minAbsoluteBps, maxAbsoluteBps).toInt(), targetCodec)
    }

    fun estimateCompressedRange(
        originalBytes: Long?,
        preset: VideoCompressionPreset,
        preferHevc: Boolean = true,
    ): Pair<Long, Long>? {
        if (preset == VideoCompressionPreset.None || originalBytes == null || originalBytes <= 0L) return null
        val (lowFactor, highFactor) = when (preset) {
            VideoCompressionPreset.Light -> if (preferHevc) 0.62 to 0.88 else 0.74 to 0.94
            VideoCompressionPreset.Compact -> if (preferHevc) 0.40 to 0.70 else 0.52 to 0.80
            else -> if (preferHevc) 0.50 to 0.80 else 0.64 to 0.88
        }
        val low = max(1L, ceil(originalBytes * lowFactor).toLong())
        val high = ceil(originalBytes * highFactor).toLong().coerceIn(low, originalBytes)
        return low to high
    }

    fun shouldKeepCompressedOutput(originalBytes: Long, outputBytes: Long): Boolean =
        originalBytes > 0L && outputBytes > 0L && outputBytes < floor(originalBytes * 0.98).toLong()

    fun formatSavings(originalBytes: Long, finalBytes: Long): String {
        if (originalBytes <= 0L || finalBytes <= 0L) return "压缩完成"
        if (finalBytes >= originalBytes) return "保留原文件（${MediaSize.format(originalBytes)}）"
        val saved = originalBytes - finalBytes
        val pct = saved * 100.0 / originalBytes
        return String.format(
            Locale.US,
            "%s → %s（节省 %.1f%%，约 %s）",
            MediaSize.format(originalBytes),
            MediaSize.format(finalBytes),
            pct,
            MediaSize.format(saved),
        )
    }

    fun compressedFileName(sourceName: String): String {
        val stem = sourceName.substringBeforeLast('.', sourceName).ifBlank { "video" }
        return FileNaming.normalize("$stem [已压缩]", ".mp4")
    }
}

/**
 * Pure Android native GPU hardware video compressor:
 * MediaExtractor -> MediaCodec HW Decoder -> SurfaceTexture (GPU OES)
 * -> EGL14 / GLES20 pass-through (auto rotation) -> MediaCodec HW HEVC / H.264 Encoder
 * -> MediaMuxer (zero-reencode direct audio stream copy).
 */
internal object AndroidGpuVideoCompressor {
    private const val EGL_RECORDABLE_ANDROID = 0x3142
    private const val TIMEOUT_US = 15_000L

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

    val isHevcHardwareEncoderAvailable: Boolean by lazy {
        runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            list.codecInfos.any { info ->
                info.isEncoder &&
                    (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || info.isHardwareAccelerated) &&
                    info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }
            }
        }.getOrDefault(false)
    }

    suspend fun compress(
        inputFile: File,
        outputFile: File,
        options: VideoCompressionOptions = VideoCompressionOptions(),
        onProgress: (Float, String) -> Unit = { _, _ -> },
    ): VideoCompressionOutcome = withContext(Dispatchers.IO) {
        val coroutine = currentCoroutineContext()
        val originalBytes = inputFile.length()
        if (!inputFile.isFile || originalBytes <= 0L) throw BiliException("找不到有效的视频文件。")
        if (options.preset == VideoCompressionPreset.None) {
            return@withContext VideoCompressionOutcome(
                compressed = false,
                keptOriginal = true,
                originalBytes = originalBytes,
                finalBytes = originalBytes,
                outputFile = inputFile,
                codecUsed = "COPY",
                usedHardware = false,
                summary = "未启用压缩，保留原文件。",
            )
        }

        val videoExtractor = MediaExtractor()
        var audioExtractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var decoderSurface: Surface? = null
        var surfaceTexture: SurfaceTexture? = null
        var encoderInputSurface: Surface? = null
        var eglState: CompressEglState? = null
        var callbackThread: HandlerThread? = null
        var success = false

        try {
            videoExtractor.setDataSource(inputFile.path)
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
            val srcVideoFmt = videoFormat ?: throw BiliException("无法读取视频轨道，无法压缩。")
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

            val durationUs = resolveDurationUs(inputFile, srcVideoFmt, audioFormat)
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
            val measuredVideoBitrate = AndroidGpuDanmakuBurner.measureSourceVideoBitrateBps(
                fileSizeBytes = originalBytes,
                durationUs = durationUs,
                containerVideoBitrateBps = containerVideoBitrate,
                containerAudioBitrateBps = containerAudioBitrate,
                hasAudio = audioTrackIndex >= 0,
            )

            val hevcAvail = options.preferHevc && isHevcHardwareEncoderAvailable
            var plan = VideoCompressionPolicy.plan(
                width = displayWidth,
                height = displayHeight,
                fps = frameRate.toDouble(),
                sourceVideoBitrateBps = measuredVideoBitrate,
                sourceCodec = srcVideoMime,
                preset = options.preset,
                preferHevc = options.preferHevc,
                hevcEncoderAvailable = hevcAvail,
            )
            if (!plan.shouldCompress) {
                return@withContext VideoCompressionOutcome(
                    compressed = false,
                    keptOriginal = true,
                    originalBytes = originalBytes,
                    finalBytes = originalBytes,
                    outputFile = inputFile,
                    codecUsed = srcVideoMime.substringAfter('/').uppercase(Locale.ROOT),
                    usedHardware = true,
                    summary = plan.skipReason,
                )
            }

            fun configureEncoder(codec: VideoCompressionCodec, bitrate: Int): MediaCodec {
                val mime = if (codec == VideoCompressionCodec.Hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
                fun buildFormat(withProfile: Boolean): MediaFormat =
                    MediaFormat.createVideoFormat(mime, displayWidth, displayHeight).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                        setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                        setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3)
                        setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                        if (withProfile && codec == VideoCompressionCodec.H264) {
                            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                            val level = if (displayWidth.toLong() * displayHeight.toLong() > 1920L * 1080L) {
                                MediaCodecInfo.CodecProfileLevel.AVCLevel52
                            } else {
                                MediaCodecInfo.CodecProfileLevel.AVCLevel42
                            }
                            setInteger(MediaFormat.KEY_LEVEL, level)
                        }
                    }
                var enc = MediaCodec.createEncoderByType(mime)
                try {
                    enc.configure(buildFormat(withProfile = true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    return enc
                } catch (e: Exception) {
                    runCatching { enc.release() }
                    if (codec == VideoCompressionCodec.H264) {
                        enc = MediaCodec.createEncoderByType(mime)
                        enc.configure(buildFormat(withProfile = false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        return enc
                    }
                    throw e
                }
            }

            var activeCodec = plan.targetCodec
            val enc = try {
                configureEncoder(activeCodec, plan.targetVideoBitrateBps)
            } catch (_: Exception) {
                if (activeCodec == VideoCompressionCodec.Hevc) {
                    val h264Plan = VideoCompressionPolicy.plan(
                        width = displayWidth,
                        height = displayHeight,
                        fps = frameRate.toDouble(),
                        sourceVideoBitrateBps = measuredVideoBitrate,
                        sourceCodec = srcVideoMime,
                        preset = options.preset,
                        preferHevc = false,
                        hevcEncoderAvailable = false,
                    )
                    if (!h264Plan.shouldCompress) {
                        return@withContext VideoCompressionOutcome(
                            compressed = false,
                            keptOriginal = true,
                            originalBytes = originalBytes,
                            finalBytes = originalBytes,
                            outputFile = inputFile,
                            codecUsed = srcVideoMime.substringAfter('/').uppercase(Locale.ROOT),
                            usedHardware = true,
                            summary = h264Plan.skipReason,
                        )
                    }
                    plan = h264Plan
                    activeCodec = VideoCompressionCodec.H264
                    configureEncoder(VideoCompressionCodec.H264, h264Plan.targetVideoBitrateBps)
                } else {
                    throw BiliException("设备硬件编码器初始化失败，已保留原视频。")
                }
            }
            encoder = enc
            val encSurface = enc.createInputSurface()
            encoderInputSurface = encSurface
            enc.start()

            val gl = CompressEglState.create(encSurface, displayWidth, displayHeight)
            eglState = gl

            val thread = HandlerThread("BiliCompressGl").apply { start() }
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

            val dec = MediaCodec.createDecoderByType(srcVideoMime)
            decoder = dec
            dec.configure(srcVideoFmt, decSurface, null, 0)
            dec.start()

            val outMuxer = MediaMuxer(outputFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = outMuxer
            var muxerVideoTrack = -1
            var muxerAudioTrack = -1
            var muxerStarted = false

            val codecLabel = if (activeCodec == VideoCompressionCodec.Hevc) "HEVC" else "H.264"
            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            val stMatrix = FloatArray(16)
            val mvpMatrix = FloatArray(16)
            Matrix.setIdentityM(mvpMatrix, 0)
            if (rotation != 0) Matrix.rotateM(mvpMatrix, 0, -rotation.toFloat(), 0f, 0f, 1f)

            var inputDone = false
            var decoderDone = false
            var encoderDone = false
            var lastProgressMs = 0L
            var firstPtsUs = -1L
            onProgress(0f, "正在 GPU 硬件压缩 ($codecLabel)…")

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
                                runCatching { muxerAudioTrack = outMuxer.addTrack(audioFormat) }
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
                            dec.queueInputBuffer(inIdx, 0, sampleSize, videoExtractor.sampleTime, 0)
                            videoExtractor.advance()
                        }
                    }
                }

                if (!decoderDone) {
                    val outIdx = dec.dequeueOutputBuffer(decInfo, TIMEOUT_US)
                    if (outIdx >= 0) {
                        val eos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val doRender = decInfo.size > 0
                        if (doRender) synchronized(frameLock) { frameAvailable = false }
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
                            gl.drawVideoFrame(mvpMatrix, stMatrix)
                            gl.swapBuffers(decInfo.presentationTimeUs * 1000L)

                            if (durationUs > 0L) {
                                if (firstPtsUs < 0L) firstPtsUs = decInfo.presentationTimeUs
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastProgressMs >= 100L) {
                                    lastProgressMs = now
                                    val relUs = (decInfo.presentationTimeUs - firstPtsUs).coerceAtLeast(0L)
                                    val frac = (relUs.toFloat() / durationUs.toFloat()).coerceIn(0f, 0.99f)
                                    val pct = (frac * 100f).roundToInt().coerceIn(0, 99)
                                    onProgress(frac, "正在 GPU 硬件压缩 ($codecLabel $pct%)…")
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

            if (muxerStarted && muxerAudioTrack >= 0 && audioTrackIndex >= 0) {
                val aExt = MediaExtractor()
                audioExtractor = aExt
                aExt.setDataSource(inputFile.path)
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
                    } else 0
                    outMuxer.writeSampleData(muxerAudioTrack, audioBuf, audioInfo)
                    aExt.advance()
                }
            }

            if (muxerStarted) {
                outMuxer.stop()
                success = outputFile.isFile && outputFile.length() > 0L
            }
            if (!success) throw BiliException("硬件压缩未生成有效视频文件。")

            val finalBytes = outputFile.length()
            if (!VideoCompressionPolicy.shouldKeepCompressedOutput(originalBytes, finalBytes)) {
                runCatching { outputFile.delete() }
                onProgress(1f, "原视频已紧凑，保留原文件")
                return@withContext VideoCompressionOutcome(
                    compressed = false,
                    keptOriginal = true,
                    originalBytes = originalBytes,
                    finalBytes = originalBytes,
                    outputFile = inputFile,
                    codecUsed = codecLabel,
                    usedHardware = true,
                    summary = "原视频已足够紧凑，保留原文件以维持最佳画质",
                )
            }

            onProgress(1f, "压缩完成")
            VideoCompressionOutcome(
                compressed = true,
                keptOriginal = false,
                originalBytes = originalBytes,
                finalBytes = finalBytes,
                outputFile = outputFile,
                codecUsed = codecLabel,
                usedHardware = true,
                summary = VideoCompressionPolicy.formatSavings(originalBytes, finalBytes),
            )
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
            runCatching { callbackThread?.quitSafely() }
            if (!success) runCatching { outputFile.delete() }
        }
    }

    private fun resolveDurationUs(input: File, videoFmt: MediaFormat, audioFmt: MediaFormat?): Long {
        if (videoFmt.containsKey(MediaFormat.KEY_DURATION)) {
            val d = runCatching { videoFmt.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)
            if (d > 0L) return d
        }
        if (audioFmt != null && audioFmt.containsKey(MediaFormat.KEY_DURATION)) {
            val d = runCatching { audioFmt.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)
            if (d > 0L) return d
        }
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(input.path)
            val ms = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            ms * 1000L
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { mmr.release() }
        }
    }

    private class CompressEglState(
        private val display: EGLDisplay,
        private val context: EGLContext,
        private val surface: EGLSurface,
        val oesTextureId: Int,
        private val oesProgram: Int,
        private val quadBuf: FloatBuffer,
        private val width: Int,
        private val height: Int,
    ) {
        private val oesPosLoc = GLES20.glGetAttribLocation(oesProgram, "aPosition")
        private val oesTexLoc = GLES20.glGetAttribLocation(oesProgram, "aTexCoord")
        private val oesMvpLoc = GLES20.glGetUniformLocation(oesProgram, "uMvpMatrix")
        private val oesTexMatLoc = GLES20.glGetUniformLocation(oesProgram, "uTexMatrix")

        fun drawVideoFrame(mvpMatrix: FloatArray, stMatrix: FloatArray) {
            GLES20.glViewport(0, 0, width, height)
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glUseProgram(oesProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES20.glUniformMatrix4fv(oesMvpLoc, 1, false, mvpMatrix, 0)
            GLES20.glUniformMatrix4fv(oesTexMatLoc, 1, false, stMatrix, 0)
            quadBuf.position(0)
            GLES20.glEnableVertexAttribArray(oesPosLoc)
            GLES20.glVertexAttribPointer(oesPosLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuf)
            quadBuf.position(2)
            GLES20.glEnableVertexAttribArray(oesTexLoc)
            GLES20.glVertexAttribPointer(oesTexLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuf)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(oesPosLoc)
            GLES20.glDisableVertexAttribArray(oesTexLoc)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        }

        fun swapBuffers(presentationTimeNs: Long) {
            EGLExt.eglPresentationTimeANDROID(display, surface, presentationTimeNs)
            EGL14.eglSwapBuffers(display, surface)
        }

        fun release() {
            runCatching {
                GLES20.glDeleteProgram(oesProgram)
                GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(display, surface)
                EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
        }

        companion object {
            fun create(encSurface: Surface, width: Int, height: Int): CompressEglState {
                val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                if (display == EGL14.EGL_NO_DISPLAY) throw BiliException("无法初始化 EGL 显示设备。")
                val version = IntArray(2)
                if (!EGL14.eglInitialize(display, version, 0, version, 1)) throw BiliException("EGL 初始化失败。")
                val configAttribs = intArrayOf(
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
                if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
                    throw BiliException("无法选择 EGL 录制配置。")
                }
                val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
                val context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
                if (context == EGL14.EGL_NO_CONTEXT) throw BiliException("EGL 上下文创建失败。")
                val surfAttribs = intArrayOf(EGL14.EGL_NONE)
                val surface = EGL14.eglCreateWindowSurface(display, configs[0], encSurface, surfAttribs, 0)
                if (surface == EGL14.EGL_NO_SURFACE) throw BiliException("EGL 窗口表面创建失败。")
                if (!EGL14.eglMakeCurrent(display, surface, surface, context)) throw BiliException("EGL 上下文切换失败。")

                val texIds = IntArray(1)
                GLES20.glGenTextures(1, texIds, 0)
                val oesTex = texIds[0]
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

                val oesProgram = linkProgram(VERTEX_SHADER, OES_FRAGMENT_SHADER)
                val quadBuf = ByteBuffer.allocateDirect(QUAD_COORDS.size * 4)
                    .order(ByteOrder.nativeOrder())
                    .asFloatBuffer()
                    .apply { put(QUAD_COORDS); position(0) }

                return CompressEglState(display, context, surface, oesTex, oesProgram, quadBuf, width, height)
            }

            private fun linkProgram(vs: String, fs: String): Int {
                val v = compileShader(GLES20.GL_VERTEX_SHADER, vs)
                val f = compileShader(GLES20.GL_FRAGMENT_SHADER, fs)
                val p = GLES20.glCreateProgram()
                GLES20.glAttachShader(p, v)
                GLES20.glAttachShader(p, f)
                GLES20.glLinkProgram(p)
                val status = IntArray(1)
                GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
                GLES20.glDeleteShader(v)
                GLES20.glDeleteShader(f)
                if (status[0] == 0) {
                    val log = GLES20.glGetProgramInfoLog(p)
                    GLES20.glDeleteProgram(p)
                    throw BiliException("GL 着色器链接失败：$log")
                }
                return p
            }

            private fun compileShader(type: Int, src: String): Int {
                val shader = GLES20.glCreateShader(type)
                GLES20.glShaderSource(shader, src)
                GLES20.glCompileShader(shader)
                val status = IntArray(1)
                GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
                if (status[0] == 0) {
                    val log = GLES20.glGetShaderInfoLog(shader)
                    GLES20.glDeleteShader(shader)
                    throw BiliException("GL 着色器编译失败：$log")
                }
                return shader
            }
        }
    }
}
