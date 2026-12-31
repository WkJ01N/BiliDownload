package io.github.bilidownload

import android.app.Application
import android.content.Context
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

internal object DownloadExtraPreferences {
    const val SAVE_NETEASE_LYRICS = "saveNeteaseLyrics"
    const val EMBED_NETEASE_LYRICS = "embedNeteaseLyrics"
    const val DOWNLOAD_VIDEO_SUBTITLES = "downloadVideoSubtitles"
    const val BILI_DANMAKU_FORMAT = "biliDanmakuFormat"
}

class DownloadEngine(private val context: Application) {
    private val publisher = MediaPublisher(context)
    private val preferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val settings = MutableStateFlow(DownloadPerformanceSettings.load(preferences::getInt))
    internal val performanceSettings = settings.asStateFlow()
    private val limit = DownloadSlots(settings.value.concurrentDownloads)
    private val metrics = MutableStateFlow<Map<String, DownloadTelemetry>>(emptyMap())
    internal val downloadMetrics = metrics.asStateFlow()
    private data class ActiveRun(val generation: Long, val job: Job)
    private val documents = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val locks = DownloadLocks()
    private val downloadCache = File(context.cacheDir, "downloads")
    private val running = ConcurrentHashMap<String, ActiveRun>()

    internal fun configureDownloads(change: (DownloadPerformanceSettings) -> DownloadPerformanceSettings) {
        synchronized(settings) {
            val next = change(settings.value).normalized()
            if (next == settings.value) return
            preferences.edit {
                next.save { key, value -> putInt(key, value) }
            }
            settings.value = next
            limit.resize(next.concurrentDownloads)
        }
    }

    internal suspend fun pause(id: String, canceled: Boolean = false, generation: Long? = null) {
        val paused = BiliApplication.store.pause(id, canceled, generation) ?: return
        stop(paused)
        if (canceled) discardCanceledCache(paused)
    }

    internal fun stop(entry: DownloadEntry) {
        running[entry.id]?.takeIf { it.generation == entry.runGeneration }?.job?.cancel()
        wakeDocuments(entry.id)
    }

    internal fun systemStopped(id: String, generation: Long) {
        documents.launch {
            try { pause(id, generation = generation) }
            catch (e: Exception) { Log.w("BiliDownload", "Could not pause stopped job", e) }
        }
    }

    internal suspend fun discardCanceledCache(entry: DownloadEntry) {
        locks.withLock(entry.id) {
            val latest = BiliApplication.store.get(entry.id)
            if (latest != null && (latest.state != "Canceled" || latest.runGeneration != entry.runGeneration)) return@withLock
            discardTaskCache(downloadCache, entry.id)
        }
    }

    internal suspend fun run(id: String, generation: Long, notify: (DownloadEntry) -> Unit) {
        try {
            runEntry(id, generation, notify)
        } finally {
            wakeDocuments(id)
        }
    }

    // A dependent document must not extend the lifetime of a broadcast or a canceled service job.
    internal fun wakeDocuments(dependency: String) {
        val rows = BiliApplication.store.entries.value
        for (row in rows) {
            if (row.state == "Queued" && dependency in row.xDestination?.dependencies.orEmpty() && !row.waitsForAttachments(rows)) {
                documents.launch {
                    try { runEntry(row.id, row.runGeneration) {} }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { Log.e("BiliDownload", "Document download failed", e) }
                }
            }
        }
    }

    private suspend fun runEntry(id: String, generation: Long, notify: (DownloadEntry) -> Unit) {
        locks.withLock(id) {
            val run = ActiveRun(generation, currentCoroutineContext().job)
            running[id] = run
            try {
                limit.withPermit {
                    val entry = BiliApplication.store.get(id) ?: return@withPermit
                    if (entry.state == "Queued" && entry.runGeneration == generation) executeEntry(entry, notify)
                }
            } finally {
                running.remove(id, run)
            }
        }
    }

    private suspend fun executeEntry(entry: DownloadEntry, notify: (DownloadEntry) -> Unit) {
        coroutineScope {
            val id = entry.id
            val notifications = DownloadNotifications(notify)
            val transfer = DownloadTransfer({ settings.value.taskSpeedLimitKbPerSecond }, { value ->
                metrics.update { if (value == null) it - id else it + (id to value) }
            })
            val metricTicker = launch {
                while (isActive) {
                    delay(500)
                    transfer.refresh()
                    notifications.flush()
                }
            }
            var lastProgressEmitMs = 0L
            var lastEmittedProgress = -1f
            var lastMessage: String? = null
            var lastState: String? = null
            fun update(state: String = "Downloading", progress: Float? = null, message: String) {
                val now = android.os.SystemClock.uptimeMillis()
                val isFinal = progress != null && progress >= 0.999f
                val bigDelta = progress != null && kotlin.math.abs(progress - lastEmittedProgress) >= 0.015f
                if (state == lastState && progress != null && message == lastMessage && !isFinal && !bigDelta && now - lastProgressEmitMs < 60L) {
                    return
                }
                lastState = state
                lastMessage = message
                if (progress != null) lastEmittedProgress = progress
                lastProgressEmitMs = now
                BiliApplication.store.updateProgress(id, entry.runGeneration, state, progress, message)?.let(notifications::offer)
            }
            var publication: Publication? = null
            fun complete(uri: Uri, filename: String, output: AudioOutput? = entry.audioOutput, fileSizeBytes: Long? = null, message: String = "下载完成") {
                val finalName = runCatching { publisher.displayName(uri) }.getOrNull() ?: filename
                val result = BiliApplication.store.complete(entry, uri.toString(), finalName, output, fileSizeBytes, message)
                publication = result
                notifications.offer(result.entry)
            }
            try {
                val directory = taskCacheDirectory(downloadCache, id) ?: throw BiliException("下载任务缓存目录无效。")
                if (!directory.isDirectory && !directory.mkdirs()) throw BiliException("无法创建下载缓存，请检查存储空间。")
                currentCoroutineContext().ensureActive(); update(message = "获取媒体源")
                val selection = entry.audioOutput
                if (entry.item.isExternalAudioItem && entry.item.externalAttachment != "bgm" && selection == null)
                    throw BiliException("请选择 ${entry.item.externalPlatform?.label ?: "音频"} 音轨后再下载。")
                if (selection?.needsProcessor == true) BiliApplication.audio.requireInstalled()
                if(entry.item.x != null) {
                    val x = entry.item.x
                    val name = requireNotNull(entry.outputFileName)
                    val document = x.document
                    val file = if(document != null) {
                        val files = entry.xDestination?.dependencies.orEmpty().mapNotNull(BiliApplication.store::get)
                            .filter { it.state == "Completed" && it.xDestination?.tree == entry.xDestination?.tree && it.xDestination?.grouped == true }
                            .filter { it.item.x?.handle == x.handle && it.item.x.postId == x.postId }.sortedBy { it.item.index }
                            .mapNotNull { saved -> saved.finalFileName?.let { it to saved.mime } }
                        File(directory,"post.md").apply { writeText(document.markdown(files),Charsets.UTF_8) }
                    } else {
                        if(name.endsWith(".gif")) BiliApplication.audio.requireGif()
                        val (source,_) = BiliApplication.youtube.fetch(entry, directory, transfer) { update(progress=it.coerceIn(0f, 1f),message="正在下载 X 附件") }
                        transfer.finish()
                        when {
                            selection != null -> File(directory,"audio"+selection.extension).also {
                                exportAudio(listOf(source), it, selection, entry.item) { p, m -> update("Merging", p, m) }
                            }
                            name.endsWith(".gif") -> File(directory,"animation.gif").also {
                                update("Merging", .02f,"正在转换 GIF")
                                BiliApplication.audio.convertGif(source, it) { frac ->
                                    val pct = (frac.coerceIn(0f, 1f) * 100f).toInt().coerceIn(0, 100)
                                    update("Merging", 0.02f + frac.coerceIn(0f, 1f) * 0.93f, "正在转换 GIF ($pct%)")
                                }
                                update("Merging", .96f, "保存 GIF")
                            }
                            else -> source
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    var finalXFile = file
                    var xCompleteMessage = "下载完成"
                    val xCompressionPreset = VideoCompressionPreset.fromSetting(entry.videoCompression)
                    if (xCompressionPreset != VideoCompressionPreset.None && document == null && selection == null &&
                        x.kind == "video" && !name.endsWith(".gif", ignoreCase = true) && file.isFile
                    ) {
                        val compressedOut = File(directory, "x-compressed.mp4")
                        update("Merging", 0.05f, "正在分析并智能压缩视频…")
                        try {
                            val outcome = AndroidGpuVideoCompressor.compress(
                                inputFile = file,
                                outputFile = compressedOut,
                                options = VideoCompressionOptions(preset = xCompressionPreset, preferHevc = true),
                            ) { frac, stage ->
                                update("Merging", 0.05f + frac.coerceIn(0f, 1f) * 0.90f, stage)
                            }
                            if (outcome.compressed && compressedOut.isFile) {
                                finalXFile = compressedOut
                                xCompleteMessage = "下载完成 · 已压缩（节省 ${outcome.savedPercent.toInt()}%）"
                            } else {
                                runCatching { compressedOut.delete() }
                                xCompleteMessage = "下载完成 · 原视频已紧凑，保留原画质"
                            }
                        } catch (e: CancellationException) {
                            runCatching { compressedOut.delete() }
                            throw e
                        } catch (_: Exception) {
                            runCatching { compressedOut.delete() }
                            xCompleteMessage = "下载完成 · 跳过压缩，已保留原视频"
                        }
                    }
                    val xSize = finalXFile.length().takeIf { it > 0L }
                    publisher.publish(finalXFile, name, entry.mime, entry.xDestination, x) {
                        complete(it, name, fileSizeBytes = xSize, message = xCompleteMessage)
                    }
                    return@coroutineScope
                }
                val song = entry.item.netease
                if(song != null) {
                    val download = BiliApplication.netease.fetchSong(entry, entry.quality, directory, transfer) { fraction, message ->
                        update(progress = fraction.coerceIn(0f, 1f), message = message)
                    }
                    currentCoroutineContext().ensureActive()
                    var file = download.audio
                    var extension = download.extension
                    var mime = EncryptedAudio.mime(download.extension)
                    if(selection != null && selection.needsProcessor) {
                        update("Merging", .05f, "处理音频")
                        val output = File(directory, "merged" + selection.extension)
                        exportAudio(listOf(file), output, selection, entry.item) { p, m -> update("Merging", p, m) }
                        file = output
                        extension = selection.extension
                        mime = selection.mime
                    } else {
                        update("Merging", .35f, "写入音频标签")
                        tagDecodedCopy(file) { copy ->
                            AudioTags.write(
                                copy,
                                selection?.track?.tags ?: download.output.track.tags
                                    ?: MusicTags(entry.item.title, artist = entry.item.partTitle, cover = entry.item.cover)
                            )
                        }
                    }
                    val resolvedOutput = if (selection != null && selection.needsProcessor) selection else download.output
                    val filename = FileNaming.neteaseDownloadName(entry, extension, download.quality, resolvedOutput)
                    val saveLyrics = preferences.getBoolean(DownloadExtraPreferences.SAVE_NETEASE_LYRICS, false)
                    val embedLyrics = preferences.getBoolean(DownloadExtraPreferences.EMBED_NETEASE_LYRICS, false)
                    val lyrics = if (saveLyrics || embedLyrics) {
                        optionalText { BiliApplication.netease.getLyrics(song.songId.toString()) }
                    } else null
                    if (embedLyrics && lyrics != null) file = withEmbeddedLyrics(file, directory, lyrics)
                    val sidecar = lyrics?.takeIf { saveLyrics }?.let { MediaSidecar(SidecarFormat.Lyrics, it) }
                    update("Merging", .50f, "保存音频")
                    val neteaseSize = file.length().takeIf { it > 0L }
                    publisher.publish(file, filename, mime, null, null, sidecars = listOfNotNull(sidecar),
                        collectionDirectory = entry.collectionDirectory,
                        onProgress = { frac -> update("Merging", 0.50f + frac * 0.49f, "保存音频") }) { uri ->
                        complete(uri, filename, resolvedOutput, fileSizeBytes = neteaseSize)
                    }
                    return@coroutineScope
                }
                var videos = emptyList<File>(); var audio: File? = null
                if (entry.item.isExternalDirectMedia || (entry.item.externalPlatform != null && entry.item.externalAttachment == "bgm" && selection == null)) {
                    val platform = entry.item.externalPlatform?.label ?: "媒体"
                    val fetchLabel = when {
                        entry.item.isExternalImage -> "正在下载 $platform 图片"
                        entry.item.isExternalUgoira -> "正在下载 $platform 动图帧包"
                        entry.item.externalMediaKind == "video" -> "正在下载 $platform 视频"
                        entry.item.isExternalFile -> "正在下载 $platform 文件"
                        else -> "正在下载 $platform 音频"
                    }
                    val direct = BiliApplication.youtube.fetchExternalDirect(entry, directory, transfer) { fraction ->
                        update(progress = fraction.coerceIn(0f, 1f), message = fetchLabel)
                    }
                    transfer.finish()
                    val finalFile: File
                    val finalExt: String
                    if (direct.isUgoira) {
                        update("Merging", 0.02f, "合成动图 GIF")
                        finalFile = File(directory, "ugoira.gif")
                        BiliApplication.audio.convertUgoiraGif(direct.file, finalFile) { frac ->
                            val pct = (frac.coerceIn(0f, 1f) * 100f).toInt().coerceIn(0, 100)
                            update("Merging", 0.02f + frac.coerceIn(0f, 1f) * 0.93f, "合成动图 GIF ($pct%)")
                        }
                        finalExt = ".gif"
                        update("Merging", 0.96f, "保存动图")
                    } else {
                        finalFile = direct.file
                        finalExt = direct.extension
                    }
                    val mime = when (finalExt.lowercase()) {
                        ".png" -> "image/png"
                        ".webp" -> "image/webp"
                        ".gif" -> "image/gif"
                        ".mp3" -> "audio/mpeg"
                        ".m4a" -> "audio/mp4"
                        ".flac" -> "audio/flac"
                        ".opus", ".ogg" -> "audio/ogg"
                        ".wav" -> "audio/wav"
                        ".mp4" -> "video/mp4"
                        ".mkv" -> "video/x-matroska"
                        ".webm" -> "video/webm"
                        ".avi" -> "video/x-msvideo"
                        ".flv" -> "video/x-flv"
                        ".osz" -> "application/octet-stream"
                        else -> "image/jpeg"
                    }
                    val name = entry.outputFileName?.let { FileNaming.normalize(it.substringBeforeLast('.'), finalExt) }
                        ?: FileNaming.render(entry.item, extension = finalExt, quality = entry.quality)
                    val sizeBytes = finalFile.length().takeIf { it > 0L }
                    publisher.publish(finalFile, name, mime, null, null, collectionDirectory = entry.collectionDirectory) { uri ->
                        complete(uri, name, fileSizeBytes = sizeBytes)
                    }
                    return@coroutineScope
                }
                if (entry.item.usesBridge) {
                    val platform = entry.item.externalPlatform?.label ?: "YouTube"
                    val tracks = BiliApplication.youtube.fetch(entry, directory, transfer) { fraction ->
                        update(progress = fraction.coerceIn(0f, 1f), message = if (selection != null) "正在下载音轨" else "正在下载 $platform 视频")
                    }
                    videos = listOf(tracks.first); audio = tracks.second
                } else for (attempt in 0..2) {
                    try {
                        val plan = if(selection != null) BiliApplication.api.audioPlan(entry.item, selection) else BiliApplication.api.plan(entry.item, entry.quality)
                        val parts = plan.video + listOfNotNull(plan.audio)
                        val files = Array(parts.size) { index -> File(directory, Links.safeName(parts[index].key) + ".part") }
                        val partReceived = LongArray(parts.size)
                        val partTotal = LongArray(parts.size)
                        val partFraction = FloatArray(parts.size)
                        var compositeHighWater = 0f
                        val progressLock = Any()
                        val threadsPerTask = settings.value.downloadThreadsPerTask.coerceIn(1, 6)

                        val plannedDanmakuFormat = if (selection == null && entry.item.cid > 0 && !entry.item.usesBridge) {
                            entry.danmakuFormatOverride?.let(BiliDanmakuFormat::fromSetting)
                                ?: BiliDanmakuFormat.fromSetting(preferences.getString(DownloadExtraPreferences.BILI_DANMAKU_FORMAT, null))
                        } else BiliDanmakuFormat.Off
                        val downloadCap = if (plannedDanmakuFormat != BiliDanmakuFormat.Off) 0.98f else 1.0f

                        fun reportComposite() {
                            val combined = synchronized(progressLock) {
                                val next = computeCompositeDownloadProgress(
                                    received = partReceived,
                                    total = partTotal,
                                    fraction = partFraction,
                                    videoPartCount = plan.video.size,
                                    estimatedTotalBytes = plan.variant.estimatedBytes,
                                    previousProgress = compositeHighWater,
                                )
                                compositeHighWater = next
                                next
                            }
                            update(progress = combined * downloadCap, message = "正在下载  ${plan.variant.label}")
                        }

                        suspend fun downloadOnePart(index: Int) {
                            val part = parts[index]
                            val file = files[index]
                            val partThreads = if (index < plan.video.size) threadsPerTask else minOf(threadsPerTask, 2)
                            transferPart(
                                part = part,
                                file = file,
                                transfer = transfer,
                                estimatedBytes = plan.variant.estimatedBytes,
                                lastPart = parts.size == 1 || index == parts.lastIndex,
                                maxSegments = partThreads,
                                onBytes = { recv, tot ->
                                    synchronized(progressLock) {
                                        partReceived[index] = recv
                                        if (tot != null && tot > 0L) partTotal[index] = tot
                                    }
                                },
                            ) { fraction ->
                                synchronized(progressLock) { partFraction[index] = fraction.coerceIn(0f, 1f) }
                                reportComposite()
                            }
                        }

                        if (plan.video.size == 1 && plan.audio != null) {
                            coroutineScope {
                                val vJob = async(Dispatchers.IO) { downloadOnePart(0) }
                                val aJob = async(Dispatchers.IO) { downloadOnePart(1) }
                                vJob.await()
                                aJob.await()
                            }
                        } else {
                            for (index in parts.indices) downloadOnePart(index)
                        }
                        videos = files.take(plan.video.size); audio = if(plan.audio != null) files.last() else null
                        break
                    } catch (e: IOException) {
                        currentCoroutineContext().ensureActive()
                        val failure = e as? MediaSourceFailure
                        val cause = failure?.error ?: e
                        val endpoint = failure?.endpoint ?: "api.bilibili.com/playurl"
                        Log.w("BiliDownload", "Bilibili download attempt ${attempt + 1}: $endpoint ${downloadFailureType(cause)} cachedBytes=${failure?.bytes ?: 0}")
                        if (attempt == 2 || cause is BiliMediaFileException) throw e
                        update(message = "${downloadFailureMessage(cause)} 正在刷新地址后重试。")
                        delay(2000L shl attempt)
                    }
                }
                transfer.finish()
                val filename = entry.outputFileName ?: if (entry.item.externalPlatform != null)
                    FileNaming.render(entry.item, extension = selection?.extension ?: ".mp4", quality = entry.quality, audio = selection)
                else Links.safeName("${entry.item.title} P${entry.item.index} ${entry.item.partTitle}") + " [${entry.item.id.replace(':', '-')}-${id.take(6)}].mp4"
                currentCoroutineContext().ensureActive()
                if (selection == null) {
                    val format = entry.danmakuFormatOverride?.let(BiliDanmakuFormat::fromSetting)
                        ?: BiliDanmakuFormat.fromSetting(
                            preferences.getString(DownloadExtraPreferences.BILI_DANMAKU_FORMAT, null),
                        )
                    val baseDanmakuStyle = DanmakuStyleSettings.load(preferences)
                    val danmakuStyle = baseDanmakuStyle.copy(
                        showSourceBvidIntro = entry.danmakuShowBvidIntroOverride ?: baseDanmakuStyle.showSourceBvidIntro,
                        includeRegularDanmaku = entry.danmakuIncludeRegularOverride ?: baseDanmakuStyle.includeRegularDanmaku,
                        includeAdvancedDanmaku = entry.danmakuIncludeAdvancedOverride ?: baseDanmakuStyle.includeAdvancedDanmaku,
                    )
                    val isBiliVideo = entry.item.cid > 0 && !entry.item.usesBridge
                    val wantBvidIntroOnly = isBiliVideo && format == BiliDanmakuFormat.Off &&
                        entry.danmakuShowBvidIntroOverride == true && entry.item.bvid.isNotBlank()
                    val rawBurnComments = if (isBiliVideo && format == BiliDanmakuFormat.BurnMp4) {
                        update("Downloading", 0.98f, "正在拉取全片 B 站弹幕…")
                        optional { BiliApplication.api.getDanmakuComments(entry.item, includeSpecialDms = danmakuStyle.includeAdvancedDanmaku) }
                    } else null
                    val burnComments = when {
                        !rawBurnComments.isNullOrEmpty() ->
                            DanmakuLayoutEngine.withSourceBvidIntro(rawBurnComments, entry.item.bvid, danmakuStyle)
                        wantBvidIntroOnly ->
                            DanmakuLayoutEngine.withSourceBvidIntro(emptyList(), entry.item.bvid, danmakuStyle.copy(showSourceBvidIntro = true))
                        else -> null
                    }
                    val sidecars = videoSidecars(
                        item = entry.item,
                        format = if (!burnComments.isNullOrEmpty()) BiliDanmakuFormat.Off else format,
                        style = danmakuStyle,
                    )
                    update("Downloading", 1.0f, "下载完成")
                    finishVideo(
                        videos = videos,
                        audio = audio,
                        work = directory,
                        filename = filename,
                        sidecars = sidecars,
                        collectionDirectory = entry.collectionDirectory,
                        embedDanmaku = format == BiliDanmakuFormat.EmbedMkv,
                        burnDanmakuComments = burnComments?.takeIf { it.isNotEmpty() },
                        danmakuStyle = danmakuStyle,
                        compressionPreset = VideoCompressionPreset.fromSetting(entry.videoCompression),
                        onSaved = { uri, actualName, sizeBytes, completionNote ->
                            val msg = if (completionNote.isNullOrBlank()) "下载完成" else "下载完成 · $completionNote"
                            complete(uri, actualName, fileSizeBytes = sizeBytes, message = msg)
                        },
                        onBurnProgress = { frac ->
                            val pct = (frac.coerceIn(0f, 1f) * 100f).toInt().coerceIn(0, 100)
                            update("Merging", 0.04f + frac.coerceIn(0f, 1f) * 0.86f, "正在 GPU 硬件烧录弹幕 ($pct%)")
                        },
                    ) { stageFrac, message -> update("Merging", stageFrac, message) }
                } else {
                    val output = File(directory, "merged" + selection.extension)
                    exportAudio(videos, output, selection, entry.item) { progress, message ->
                        update("Merging", progress * 0.72f, message)
                    }
                    update("Merging", .72f, "保存音频")
                    val audioSize = output.length().takeIf { it > 0L }
                    timedAudioStage("save") {
                        publisher.publish(output, filename, selection.mime, null, null,
                            collectionDirectory = entry.collectionDirectory,
                            onProgress = { frac -> update("Merging", 0.72f + frac * 0.27f, "保存音频") }) { complete(it, filename, fileSizeBytes = audioSize) }
                    }
                }
            } catch (e: CancellationException) {
                if (publication == null) update("Paused", message = "已暂停，可继续")
                throw e
            } catch (e: Exception) {
                if (publication != null) {
                    Log.w("BiliDownload", "Post-publication operation failed", e)
                    return@coroutineScope
                }
                if (!currentCoroutineContext().isActive) {
                    update("Paused", message = "已暂停，可继续")
                    throw CancellationException("下载已停止", e)
                }
                val message = when (e) {
                    is BiliException -> e.message.orEmpty()
                    is MediaSourceFailure -> downloadFailureMessage(e.error)
                    is IOException -> downloadFailureMessage(e)
                    else -> "媒体处理失败，请重试或更换画质。"
                }
                BiliApplication.store.updateProgress(id, entry.runGeneration, "Failed", null, message,
                    (e as? BiliException)?.kind?.name)?.let(notifications::offer)
            }
            finally {
                metricTicker.cancel()
                transfer.finish()
                if (publication?.committed == true) discardTaskCache(downloadCache, id)
            }
        }
    }

    private suspend fun <T> optional(action: suspend () -> T): T? = try {
        action()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun optionalText(fetch: suspend () -> String?): String? =
        optional { withTimeoutOrNull(30_000) { fetch() } }?.takeIf { it.isNotBlank() }

    private suspend fun videoSidecars(
        item: MediaItem,
        format: BiliDanmakuFormat,
        style: DanmakuStyleSettings = DanmakuStyleSettings.DEFAULT,
    ): List<MediaSidecar> = coroutineScope {
        val subtitles = if (preferences.getBoolean(DownloadExtraPreferences.DOWNLOAD_VIDEO_SUBTITLES, false)) async {
            optionalText {
                if (item.usesBridge) BiliApplication.youtube.getSubtitles(item)
                else BiliApplication.api.getSubtitles(item)
            }?.let { MediaSidecar(SidecarFormat.Subtitles, it) }
        } else null
        val danmaku = if (format != BiliDanmakuFormat.Off && !item.usesBridge) async {
            optional { withTimeoutOrNull(20_000) { BiliApplication.api.getDanmaku(item, format, style) } }
        } else null
        listOfNotNull(subtitles?.await(), danmaku?.await())
    }

    private suspend fun withEmbeddedLyrics(audio: File, directory: File, lyrics: String): File {
        val tagged = File(directory, "lyrics-tagged." + audio.extension)
        var saved = false
        try {
            saved = optional {
                tagged.outputStream().use { copyMediaFile(audio, it) }
                AudioTags.writeLyrics(tagged, lyrics)
                true
            } ?: false
            return if (saved) tagged else audio
        } finally {
            if (!saved) tagged.delete()
        }
    }

    private inline fun <T> timedAudioStage(stage: String, action: () -> T): T {
        if (!BuildConfig.DEBUG) return action()
        val start = android.os.SystemClock.elapsedRealtime()
        return action().also {
            Log.d("BiliDownload", "Audio $stage: ${android.os.SystemClock.elapsedRealtime() - start} ms")
        }
    }

    internal suspend fun exportAudio(
        videos: List<File>, output: File, selection: AudioOutput, item: MediaItem,
        loadCover: suspend (String) -> ByteArray? = { youtubeAudioCover(it) },
        status: (Float, String) -> Unit = { _, _ -> },
    ) = coroutineScope {
        val youtubeOriginal = item.youtubeId != null && selection.mp3Kbps == 0
        val tags = selection.track.tags ?: item.sourceTags
            ?: MusicTags(if (item.partCount > 1) item.partTitle else item.title, cover = item.cover)
        val coverUrl = tags.cover.ifBlank { item.cover }
        val cover = if (youtubeOriginal && coverUrl.isNotBlank()) async(start = CoroutineStart.UNDISPATCHED) {
            timedAudioStage("cover") { loadCover(coverUrl) }
        } else null
        val route = audioExportRoute(videos, selection, youtubeOriginal)
        val stageLabel = when {
            route == AudioExportRoute.FFmpegFirst -> "正在封装 Opus"
            youtubeOriginal && route == AudioExportRoute.Copy -> "复制原始音频"
            selection.mp3Kbps > 0 -> "正在转码 MP3"
            else -> "处理音频"
        }
        status(.35f, stageLabel)
        val stageStartNs = System.nanoTime()
        val reportBodyProgress: (Float) -> Unit = { frac ->
            val clamped = frac.coerceIn(0f, 1f)
            if (clamped > 0.02f && clamped < 0.99f && System.nanoTime() - stageStartNs >= 250_000_000L) {
                val pct = (clamped * 100f).toInt().coerceIn(1, 99)
                status(0.35f + clamped * 0.45f, "$stageLabel ($pct%)")
            }
        }
        val ffmpeg: suspend () -> Unit = {
            timedAudioStage("FFmpeg") { BiliApplication.audio.convert(videos, output, selection, onProgress = reportBodyProgress) }
        }
        when (route) {
            AudioExportRoute.Copy -> timedAudioStage("copy") {
                copyFileWithProgress(videos.single(), output, reportBodyProgress)
            }
            AudioExportRoute.FFmpegOnly -> ffmpeg()
            AudioExportRoute.FFmpegFirst, AudioExportRoute.PlatformFirst ->
                remuxAudio(output, route == AudioExportRoute.FFmpegFirst, ffmpeg) {
                    timedAudioStage("MediaMuxer") {
                        val format = if (selection.extension == ".opus") MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG
                            else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
                        muxMedia(videos, null, MediaMuxer(output.path, format), audioOnly = true, onProgress = reportBodyProgress)
                    }
                }
        }
        ensureActive()
        if (youtubeOriginal) {
            if (cover != null && !cover.isCompleted) status(.82f, "获取封面")
            val bytes = cover?.await()
            status(.90f, "写入音频标签")
            timedAudioStage("tags") { AudioTags.writePrepared(output, tags, bytes) }
        } else {
            status(.90f, "写入音频标签")
            AudioTags.write(output, tags)
        }
    }

    internal suspend fun finishVideo(videos: List<File>, audio: File?, work: File, filename: String,
                                     sidecars: List<MediaSidecar> = emptyList(), collectionDirectory: String? = null,
                                     embedDanmaku: Boolean = false,
                                     burnDanmakuComments: List<DanmakuComment>? = null,
                                     danmakuStyle: DanmakuStyleSettings = DanmakuStyleSettings.DEFAULT,
                                     compressionPreset: VideoCompressionPreset = VideoCompressionPreset.None,
                                     onSaved: (Uri, String, Long?, String?) -> Unit = { _, _, _, _ -> },
                                     onBurnProgress: (Float) -> Unit = {},
                                     status: (Float, String) -> Unit = { _, _ -> }): Uri {
        val tree = publisher.selectedTree()
        val video = videos.singleOrNull()
        val hasBurn = !burnDanmakuComments.isNullOrEmpty()
        val willEmbedMkv = !hasBurn && embedDanmaku && sidecars.any { it.format == SidecarFormat.DanmakuAss }
        var preMerged = false
        val mp4 = if (audio == null && video != null && canSaveMp4Directly(video)) {
            video
        } else {
            preMerged = true
            val mergeStart = if (hasBurn) 0.01f else 0.02f
            val mergeSpan = when {
                hasBurn -> 0.03f
                willEmbedMkv -> 0.35f
                else -> 0.53f
            }
            val mergeLabel = if (hasBurn) "合并音视频准备烧录弹幕…" else "合并音视频"
            status(mergeStart, mergeLabel)
            val reportMerge: (Float) -> Unit = { frac ->
                val clamped = frac.coerceIn(0f, 1f)
                val pct = (clamped * 100f).toInt().coerceIn(0, 100)
                status(
                    mergeStart + clamped * mergeSpan,
                    if (hasBurn) mergeLabel else "合并音视频 ($pct%)",
                )
            }
            val staging = File(work, "merged.mp4")
            val streamCopied = if (video != null && audio != null) {
                try {
                    BiliApplication.audio.muxVideo(video, audio, staging, onProgress = reportMerge)
                    true
                } catch (_: BiliException) { false }
            } else false
            if (!streamCopied) {
                muxMedia(videos, audio, MediaMuxer(staging.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4), onProgress = reportMerge)
            }
            staging
        }
        var burnedMp4: File? = null
        var fallbackSidecars = sidecars
        if (hasBurn) {
            status(0.05f, "正在 GPU 硬件烧录弹幕…")
            val burnedTarget = File(work, "burned-danmaku.mp4")
            val ok = try {
                AndroidGpuDanmakuBurner.burn(mp4, burnedTarget, burnDanmakuComments!!, danmakuStyle, onBurnProgress)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("BiliDownload", "Android GPU danmaku burn failed, falling back to ASS sidecar", e)
                runCatching { burnedTarget.delete() }
                false
            }
            if (ok) {
                burnedMp4 = burnedTarget
            } else {
                val placed = DanmakuLayoutEngine.layout(burnDanmakuComments!!, 1280, 720, danmakuStyle)
                if (placed.isNotEmpty()) {
                    fallbackSidecars = sidecars + MediaSidecar(
                        SidecarFormat.DanmakuAss,
                        DanmakuLayoutEngine.toStyledAss(placed, 1280, 720, danmakuStyle),
                    )
                }
            }
        }
        val danmaku = if (burnedMp4 == null && embedDanmaku) fallbackSidecars.firstOrNull { it.format == SidecarFormat.DanmakuAss } else null
        val mkvStart = if (preMerged) 0.37f else 0.02f
        val mkvSpan = 0.75f - mkvStart
        val mkv = danmaku?.let {
            muxDanmakuIfSupported(mp4, work, it) { frac, msg ->
                status(mkvStart + frac.coerceIn(0f, 1f) * mkvSpan, msg)
            }
        }
        val name = videoContainerFilename(filename, if (mkv == null) ".mp4" else ".mkv")
        val mime = if (mkv == null) "video/mp4" else MKV_VIDEO_MIME
        val publishedSidecars = if (mkv == null) fallbackSidecars else fallbackSidecars.filterNot { it.format == SidecarFormat.DanmakuAss }
        var finalFile = burnedMp4 ?: mkv ?: mp4
        var compressionNote: String? = null
        val wantCompress = compressionPreset != VideoCompressionPreset.None && mkv == null && finalFile.isFile
        if (wantCompress) {
            val compressStart = if (hasBurn) 0.90f else if (preMerged) 0.56f else 0.08f
            val compressSpan = (0.95f - compressStart).coerceAtLeast(0.05f)
            val compressedTarget = File(work, "compressed.mp4")
            status(compressStart, "正在分析并智能压缩视频…")
            try {
                val outcome = AndroidGpuVideoCompressor.compress(
                    inputFile = finalFile,
                    outputFile = compressedTarget,
                    options = VideoCompressionOptions(preset = compressionPreset, preferHevc = true),
                ) { frac, stage ->
                    status(compressStart + frac.coerceIn(0f, 1f) * compressSpan, stage)
                }
                if (outcome.compressed && compressedTarget.isFile) {
                    finalFile = compressedTarget
                    compressionNote = "已压缩（节省 ${outcome.savedPercent.toInt()}%）"
                } else {
                    runCatching { compressedTarget.delete() }
                    compressionNote = "原视频已紧凑，保留原画质"
                }
            } catch (e: CancellationException) {
                runCatching { compressedTarget.delete() }
                throw e
            } catch (_: Exception) {
                runCatching { compressedTarget.delete() }
                compressionNote = "跳过压缩，已保留原视频"
            }
        }
        val finalSize = finalFile.length().takeIf { it > 0L }
        val publishStart = when {
            wantCompress -> 0.96f
            hasBurn -> 0.90f
            mkv != null -> 0.75f
            preMerged -> 0.55f
            else -> 0.05f
        }
        status(publishStart, "保存视频")
        return publisher.publish(finalFile, name, mime, null, null, tree, publishedSidecars, collectionDirectory,
            onProgress = { frac -> status(publishStart + frac * (0.99f - publishStart), "保存视频") }) { uri ->
            onSaved(uri, name, finalSize, compressionNote)
        }
    }

    /** Post-burn Bilibili danmaku onto an already-downloaded local MP4 file (create `<name> [弹幕].mp4` or overwrite original). */
    internal suspend fun postBurnDanmakuToCompleted(
        entry: DownloadEntry,
        showBvidIntroOverride: Boolean? = null,
        overwriteOriginal: Boolean = false,
        onProgress: (Float, String) -> Unit = { _, _ -> },
    ): Uri {
        val srcUriStr = entry.uri ?: throw BiliException("本地视频文件不可用。")
        val srcUri = Uri.parse(srcUriStr)
        if (entry.item.cid <= 0) throw BiliException("该视频不是 B 站视频，无法拉取弹幕。")
        val baseStyle = DanmakuStyleSettings.load(preferences)
        val style = showBvidIntroOverride?.let { baseStyle.copy(showSourceBvidIntro = it) } ?: baseStyle
        onProgress(0.01f, "正在拉取全片 B 站弹幕…")
        val rawComments = BiliApplication.api.getDanmakuComments(entry.item, includeSpecialDms = style.includeAdvancedDanmaku).orEmpty()
        val comments = DanmakuLayoutEngine.withSourceBvidIntro(rawComments, entry.item.bvid, style)
        if (comments.isEmpty()) throw BiliException("未能获取到该视频的弹幕。")
        val work = File(downloadCache, "postburn-${entry.id.take(8)}-${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            onProgress(0.02f, "正在读取本地视频…")
            val inputCopy = File(work, "source.mp4")
            withContext(Dispatchers.IO) {
                val totalBytes = runCatching {
                    context.contentResolver.openAssetFileDescriptor(srcUri, "r")?.use { it.length }
                }.getOrNull()?.takeIf { it > 0L } ?: (entry.fileSizeBytes ?: 0L)
                context.contentResolver.openInputStream(srcUri)?.use { input ->
                    inputCopy.outputStream().use { out ->
                        val buffer = ByteArray(262_144)
                        var copied = 0L
                        var lastReportMs = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            copied += n
                            if (totalBytes > 0L) {
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (now - lastReportMs >= 100L) {
                                    lastReportMs = now
                                    val copyFrac = (copied.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                                    onProgress(0.02f + copyFrac * 0.02f, "正在读取本地视频…")
                                }
                            }
                        }
                    }
                } ?: throw BiliException("无法读取本地视频文件，请确认文件未被移动或删除。")
            }
            onProgress(0.04f, "正在 GPU 硬件烧录弹幕…")
            val outputBurned = File(work, "burned.mp4")
            AndroidGpuDanmakuBurner.burn(inputCopy, outputBurned, comments, style) { frac ->
                val clamped = frac.coerceIn(0f, 1f)
                val pct = (clamped * 100f).toInt().coerceIn(0, 100)
                onProgress(0.04f + clamped * 0.94f, "正在 GPU 硬件烧录弹幕 ($pct%)…")
            }
            val burnedSizeBytes = outputBurned.length().takeIf { it > 0L }
            onProgress(0.98f, if (overwriteOriginal) "正在覆盖原视频…" else "正在保存带弹幕视频…")
            val resultUri = if (overwriteOriginal) {
                overwriteVideoUri(srcUri, outputBurned, entry)
            } else {
                val baseName = (entry.finalFileName ?: entry.outputFileName ?: Links.safeName(entry.item.title))
                    .substringBeforeLast('.')
                val targetName = "$baseName [弹幕].mp4"
                publisher.publish(
                    outputBurned,
                    targetName,
                    "video/mp4",
                    null,
                    null,
                    publisher.selectedTree(),
                    emptyList(),
                    entry.collectionDirectory,
                )
            }
            BiliApplication.store.updatePostBurnResult(
                id = entry.id,
                overwriteOriginal = overwriteOriginal,
                savedUri = resultUri.toString(),
                sizeBytes = burnedSizeBytes,
            )
            onProgress(1f, if (overwriteOriginal) "已覆盖原视频" else "弹幕视频合成完成")
            return resultUri
        } finally {
            runCatching { work.deleteRecursively() }
        }
    }

    private suspend fun overwriteVideoUri(srcUri: Uri, burnedFile: File, entry: DownloadEntry): Uri = withContext(Dispatchers.IO) {
        val inPlaceOk = runCatching {
            val out = context.contentResolver.openOutputStream(srcUri, "wt")
                ?: context.contentResolver.openOutputStream(srcUri, "w")
                ?: return@runCatching false
            out.use { stream ->
                burnedFile.inputStream().use { input -> input.copyTo(stream, 262_144) }
                stream.flush()
            }
            true
        }.getOrDefault(false)
        if (inPlaceOk) return@withContext srcUri

        // Fallback when provider/MediaStore refuses in-place truncate: publish replacement then delete old URI.
        val targetName = (entry.finalFileName ?: entry.outputFileName ?: "${Links.safeName(entry.item.title)}.mp4")
            .let { if (it.endsWith(".mp4", ignoreCase = true)) it else "${it.substringBeforeLast('.')}.mp4" }
        val replacement = publisher.publish(
            burnedFile,
            targetName,
            "video/mp4",
            null,
            null,
            publisher.selectedTree(),
            emptyList(),
            entry.collectionDirectory,
        )
        if (replacement.toString() != srcUri.toString()) {
            runCatching { context.contentResolver.delete(srcUri, null, null) }
            runCatching { androidx.documentfile.provider.DocumentFile.fromSingleUri(context, srcUri)?.delete() }
        }
        replacement
    }

    private suspend fun muxDanmakuIfSupported(mp4: File, work: File, danmaku: MediaSidecar,
                                              status: (Float, String) -> Unit): File? = optional {
        if (!BiliApplication.audio.supportsMkvDanmaku()) return@optional null
        status(0f, "正在封装弹幕")
        withContext(Dispatchers.IO) {
            val ass = File(work, "danmaku.ass")
            val mkv = File(work, "merged.mkv")
            try {
                ass.writeBytes(danmaku.bytes)
                BiliApplication.audio.muxMkvWithDanmaku(mp4, ass, mkv) { frac ->
                    val pct = (frac.coerceIn(0f, 1f) * 100f).toInt().coerceIn(0, 100)
                    status(frac.coerceIn(0f, 1f), "正在封装弹幕 ($pct%)")
                }
                mkv
            } finally {
                ass.delete()
            }
        }
    }

    private suspend fun transferPart(
        part: StreamPart,
        file: File,
        transfer: DownloadTransfer,
        estimatedBytes: Long?,
        lastPart: Boolean,
        maxSegments: Int = 1,
        onBytes: (Long, Long?) -> Unit = { _, _ -> },
        progress: (Float) -> Unit,
    ) {
        val urls = prioritizeBiliMediaUrls(part.url, part.backups)
        var endpoint = biliMediaEndpoint(part.url)
        try {
            if (urls.isEmpty()) throw BiliMediaUrlException("没有可用的 HTTPS 媒体源。")
            val totalUrls = urls.size
            var urlIdx = 0
            transferBiliMediaCandidates(
                urls = urls,
                downloadedBytes = file::length,
                onFailure = { _, error, bytes ->
                    Log.w("BiliDownload", "Bilibili media $endpoint ${downloadFailureType(error)} cachedBytes=$bytes")
                    if (error is MediaHttpException && error.status == 412) {
                        val kind = BiliErrorKind.RequestRestricted
                        throw BiliException(AuthRecovery.message(kind, BiliApplication.session.state), kind, httpStatus = 412)
                    }
                    if (error is BiliMediaFileException) throw error
                },
                shouldResume = { isBiliMediaInterruption(it) && canResumeBiliMedia(part.key, file) },
            ) { url ->
                val hasMoreMirrors = urlIdx + 1 < totalUrls
                urlIdx++
                endpoint = biliMediaEndpoint(url)
                val shouldTrySegmented = maxSegments > 1 && (
                    (estimatedBytes ?: 0L) >= SegmentCoordinator.MIN_SEGMENTED_BYTES ||
                        File(file.path + ".seg.json").isFile ||
                        runCatching { java.net.URI(url).host?.endsWith(".bilivideo.com", ignoreCase = true) == true }.getOrDefault(false)
                    )
                if (shouldTrySegmented && transferBiliMediaSegmented(
                        key = part.key,
                        url = url,
                        file = file,
                        threads = maxSegments,
                        transfer = transfer,
                        estimatedBytes = estimatedBytes,
                        lastPart = lastPart,
                        hasAlternativeMirror = hasMoreMirrors,
                        progress = progress,
                        onBytes = onBytes,
                        openConnection = { BiliApplication.api.connection(it.toString()) },
                        onEndpoint = { endpoint = biliMediaEndpoint(it) },
                    )
                ) return@transferBiliMediaCandidates
                transferBiliMediaUrl(
                    part.key, url, file, transfer, estimatedBytes, lastPart, progress,
                    openConnection = { BiliApplication.api.connection(it.toString()) },
                    onEndpoint = { endpoint = biliMediaEndpoint(it) },
                    hasAlternativeMirror = hasMoreMirrors,
                    onBytes = onBytes,
                )
            }
        } catch (e: IOException) {
            throw MediaSourceFailure(endpoint, file.length(), e)
        }
    }

    internal suspend fun publish(file: File, requested: String, audioMime: String? = null,
                                 destination: XDestination? = null, x: XContent? = null): Uri =
        publisher.publish(file, requested, audioMime ?: "video/mp4", destination, x)
}

private class MediaSourceFailure(val endpoint: String, val bytes: Long, val error: IOException) :
    IOException("Bilibili media transfer failed", error)

private suspend fun copyFileWithProgress(source: File, target: File, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
    val total = source.length()
    if (total <= 0L) {
        target.outputStream().use { copyMediaFile(source, it) }
        onProgress(1f)
        return@withContext
    }
    val buffer = ByteArray(64 * 1024)
    var copied = 0L
    var lastReportNs = 0L
    source.inputStream().use { input ->
        target.outputStream().use { output ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read <= 0) break
                output.write(buffer, 0, read)
                copied += read
                val nowNs = System.nanoTime()
                if (nowNs - lastReportNs >= 150_000_000L || copied >= total) {
                    lastReportNs = nowNs
                    onProgress((copied.toDouble() / total).toFloat().coerceIn(0f, 1f))
                }
            }
        }
    }
}

internal fun computeCompositeDownloadProgress(
    received: LongArray,
    total: LongArray,
    fraction: FloatArray,
    videoPartCount: Int,
    estimatedTotalBytes: Long?,
    previousProgress: Float = 0f,
): Float {
    val count = minOf(received.size, total.size, fraction.size)
    if (count == 0) return previousProgress.coerceIn(0f, 1f)

    var sumRecv = 0L
    var knownTotal = 0L
    var unknownCount = 0
    var allDone = true
    for (i in 0 until count) {
        sumRecv += received[i].coerceAtLeast(0L)
        if (total[i] > 0L) knownTotal += total[i] else unknownCount++
        if (fraction[i] < 1f) allDone = false
    }
    if (allDone) return 1f

    val raw = when {
        unknownCount == 0 && knownTotal > 0L ->
            (sumRecv.toDouble() / knownTotal).toFloat().coerceIn(0f, 1f)
        count == 2 && videoPartCount == 1 -> {
            val r0 = received[0].coerceAtLeast(0L)
            val r1 = received[1].coerceAtLeast(0L)
            val t0 = total[0]
            val t1 = total[1]
            val estVideo = when {
                t0 > 0L -> t0
                estimatedTotalBytes != null && estimatedTotalBytes > 0L && estimatedTotalBytes > t1 ->
                    maxOf(r0, estimatedTotalBytes - maxOf(t1, r1))
                t1 > 0L -> maxOf(r0, t1 * 11L)
                else -> 0L
            }
            val estAudio = when {
                t1 > 0L -> t1
                estimatedTotalBytes != null && estimatedTotalBytes > 0L && estimatedTotalBytes > t0 ->
                    maxOf(r1, estimatedTotalBytes - maxOf(t0, r0))
                t0 > 0L -> maxOf(r1, maxOf(1L, t0 / 11L))
                else -> 0L
            }
            val combinedTotal = estVideo + estAudio
            if (combinedTotal > 0L && sumRecv > 0L) {
                (sumRecv.toDouble() / maxOf(combinedTotal, sumRecv)).toFloat().coerceIn(0f, 0.99f)
            } else {
                (0.92f * fraction[0].coerceIn(0f, 1f) + 0.08f * fraction[1].coerceIn(0f, 1f)).coerceIn(0f, 0.99f)
            }
        }
        estimatedTotalBytes != null && estimatedTotalBytes > 0L && sumRecv > 0L -> {
            val denom = maxOf(estimatedTotalBytes, maxOf(knownTotal, sumRecv))
            (sumRecv.toDouble() / denom).toFloat().coerceIn(0f, 0.99f)
        }
        else -> {
            var avg = 0f
            for (i in 0 until count) avg += fraction[i].coerceIn(0f, 1f)
            (avg / count).coerceIn(0f, 0.99f)
        }
    }
    return maxOf(previousProgress, raw).coerceIn(0f, 1f)
}

private fun downloadFailureType(error: IOException): String =
    if (error is MediaHttpException) "HTTP ${error.status}" else error.javaClass.simpleName

private fun downloadFailureMessage(error: IOException): String = when (error) {
    is MediaHttpException -> when {
        error.detail != null -> "${error.detail}（HTTP ${error.status}）。"
        error.status in 300..399 -> "媒体源重定向失败（HTTP ${error.status}）。"
        else -> "媒体源返回 HTTP ${error.status}。"
    }
    is BiliMediaUrlException -> error.message ?: "媒体地址无效。"
    is BiliMediaFileException, is FileNotFoundException -> "本地文件写入失败，请检查存储空间和目录权限。"
    is SocketTimeoutException -> "连接超时。"
    is SSLHandshakeException -> "TLS 握手失败。"
    is SSLException -> "TLS 连接失败。"
    is UnknownHostException -> "无法解析下载域名。"
    is ConnectException, is NoRouteToHostException -> "无法连接下载服务器。"
    is SocketException -> "连接被重置或中断。"
    is EOFException -> "连接提前结束，媒体文件未下载完整。"
    is ProtocolException -> if (isBiliMediaInterruption(error)) "连接提前结束，媒体文件未下载完整。"
        else "服务器返回了异常的媒体响应。"
    else -> "下载或保存失败（${error.javaClass.simpleName}）。"
}
