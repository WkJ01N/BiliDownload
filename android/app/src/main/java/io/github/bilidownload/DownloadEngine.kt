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
            File(context.cacheDir, "downloads/${entry.id}").deleteRecursively()
            if (entry.item.usesBridge) BiliApplication.youtube.clean(entry.id)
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
            var lastMessage: String? = null
            fun update(state: String = "Downloading", progress: Float? = null, message: String) {
                val now = android.os.SystemClock.uptimeMillis()
                if (state == "Downloading" && progress != null && message == lastMessage && now - lastProgressEmitMs < 250L) {
                    return
                }
                lastMessage = message
                lastProgressEmitMs = now
                BiliApplication.store.updateProgress(id, entry.runGeneration, state, progress, message)?.let(notifications::offer)
            }
            val directory = File(context.cacheDir, "downloads/$id").apply { mkdirs() }
            var publication: Publication? = null
            fun complete(uri: Uri, filename: String, output: AudioOutput? = entry.audioOutput) {
                val finalName = runCatching { publisher.displayName(uri) }.getOrNull() ?: filename
                val result = BiliApplication.store.complete(entry, uri.toString(), finalName, output)
                publication = result
                notifications.offer(result.entry)
            }
            try {
                currentCoroutineContext().ensureActive(); update(message = "获取媒体源")
                val selection = entry.audioOutput
                if (entry.item.externalPlatform?.audioOnly == true && selection == null)
                    throw BiliException("请选择 SoundCloud 音轨后再下载。")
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
                        val (source,_) = BiliApplication.youtube.fetch(entry, directory, transfer) { update(progress=it*.95f,message="正在下载 X 附件") }
                        transfer.finish()
                        when {
                            selection != null -> File(directory,"audio"+selection.extension).also { exportAudio(listOf(source),it,selection,entry.item) }
                            name.endsWith(".gif") -> File(directory,"animation.gif").also { update("Merging", .96f,"正在转换 GIF"); BiliApplication.audio.convertGif(source,it) }
                            else -> source
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    publisher.publish(file, name, entry.mime, entry.xDestination, x) { complete(it, name) }
                    return@coroutineScope
                }
                val song = entry.item.netease
                if(song != null) {
                    val download = BiliApplication.netease.fetchSong(entry, entry.quality, directory, transfer) { fraction, message ->
                        update(progress = fraction * .92f, message = message)
                    }
                    currentCoroutineContext().ensureActive()
                    var file = download.audio
                    var extension = download.extension
                    var mime = EncryptedAudio.mime(download.extension)
                    if(selection != null && selection.needsProcessor) {
                        update("Merging", .95f, "处理音频")
                        val output = File(directory, "merged" + selection.extension)
                        exportAudio(listOf(file), output, selection, entry.item)
                        file = output
                        extension = selection.extension
                        mime = selection.mime
                    } else {
                        optional {
                            AudioTags.write(
                                file,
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
                    update("Merging", .99f, "保存音频")
                    publisher.publish(file, filename, mime, null, null, sidecars = listOfNotNull(sidecar),
                        collectionDirectory = entry.collectionDirectory) { uri ->
                        complete(uri, filename, resolvedOutput)
                    }
                    return@coroutineScope
                }
                var videos = emptyList<File>(); var audio: File? = null
                if (entry.item.usesBridge) {
                    val platform = entry.item.externalPlatform?.label ?: "YouTube"
                    val tracks = BiliApplication.youtube.fetch(entry, directory, transfer) { fraction ->
                        update(progress = fraction * .95f, message = if (selection != null) "正在下载音轨" else "正在下载 $platform 视频")
                    }
                    videos = listOf(tracks.first); audio = tracks.second
                } else for (attempt in 0..2) {
                    try {
                        val plan = if(selection != null) BiliApplication.api.audioPlan(entry.item, selection) else BiliApplication.api.plan(entry.item, entry.quality)
                        val parts = plan.video + listOfNotNull(plan.audio)
                        val files = mutableListOf<File>()
                        var precedingBytes = 0L
                        for ((index, part) in parts.withIndex()) {
                            val file = File(directory, Links.safeName(part.key) + ".part")
                            transferPart(part, file, transfer, plan.variant.estimatedBytes?.minus(precedingBytes), index == parts.lastIndex) { fraction ->
                                update(progress = (index + fraction) / parts.size * .95f, message = "正在下载  ${plan.variant.label}")
                            }
                            precedingBytes += file.length()
                            files += file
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
                    val format = BiliDanmakuFormat.fromSetting(
                        preferences.getString(DownloadExtraPreferences.BILI_DANMAKU_FORMAT, null)
                    ).androidFormat
                    val sidecars = videoSidecars(entry.item, format)
                    finishVideo(videos, audio, directory, filename,
                        sidecars = sidecars,
                        collectionDirectory = entry.collectionDirectory,
                        embedDanmaku = format == BiliDanmakuFormat.EmbedMkv,
                        onSaved = { uri, actualName -> complete(uri, actualName) }) { message -> update("Merging", .96f, message) }
                } else {
                    val output = File(directory, "merged" + selection.extension)
                    exportAudio(videos, output, selection, entry.item) { progress, message ->
                        update("Merging", progress, message)
                    }
                    update("Merging", .99f, "保存音频")
                    timedAudioStage("save") {
                        publisher.publish(output, filename, selection.mime, null, null,
                            collectionDirectory = entry.collectionDirectory) { complete(it, filename) }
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
                if (publication?.committed == true) {
                    directory.deleteRecursively()
                    if (entry.item.usesBridge) BiliApplication.youtube.clean(id)
                }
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

    private suspend fun videoSidecars(item: MediaItem, format: BiliDanmakuFormat): List<MediaSidecar> = coroutineScope {
        val subtitles = if (preferences.getBoolean(DownloadExtraPreferences.DOWNLOAD_VIDEO_SUBTITLES, false)) async {
            optionalText {
                if (item.usesBridge) BiliApplication.youtube.getSubtitles(item)
                else BiliApplication.api.getSubtitles(item)
            }?.let { MediaSidecar(SidecarFormat.Subtitles, it) }
        } else null
        val danmaku = if (format != BiliDanmakuFormat.Off && !item.usesBridge) async {
            optional { withTimeoutOrNull(15_000) { BiliApplication.api.getDanmaku(item, format) } }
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
        status(.96f, when {
            route == AudioExportRoute.FFmpegFirst -> "正在封装 Opus"
            youtubeOriginal && route == AudioExportRoute.Copy -> "复制原始音频"
            else -> "处理音频"
        })
        val ffmpeg: suspend () -> Unit = {
            timedAudioStage("FFmpeg") { BiliApplication.audio.convert(videos, output, selection) }
        }
        when (route) {
            AudioExportRoute.Copy -> timedAudioStage("copy") {
                output.outputStream().use { copyMediaFile(videos.single(), it) }
            }
            AudioExportRoute.FFmpegOnly -> ffmpeg()
            AudioExportRoute.FFmpegFirst, AudioExportRoute.PlatformFirst ->
                remuxAudio(output, route == AudioExportRoute.FFmpegFirst, ffmpeg) {
                    timedAudioStage("MediaMuxer") {
                        val format = if (selection.extension == ".opus") MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG
                            else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
                        muxMedia(videos, null, MediaMuxer(output.path, format), audioOnly = true)
                    }
                }
        }
        ensureActive()
        if (youtubeOriginal) {
            if (cover != null && !cover.isCompleted) status(.97f, "获取封面")
            val bytes = cover?.await()
            status(.98f, "写入音频标签")
            timedAudioStage("tags") { AudioTags.writePrepared(output, tags, bytes) }
        } else {
            AudioTags.write(output, tags)
        }
    }

    internal suspend fun finishVideo(videos: List<File>, audio: File?, work: File, filename: String,
                                     sidecars: List<MediaSidecar> = emptyList(), collectionDirectory: String? = null,
                                     embedDanmaku: Boolean = false,
                                     onSaved: (Uri, String) -> Unit = { _, _ -> },
                                     status: (String) -> Unit = {}): Uri {
        val tree = publisher.selectedTree()
        val video = videos.singleOrNull()
        val mp4 = if (audio == null && video != null && canSaveMp4Directly(video)) {
            video
        } else {
            status("合并音视频")
            val staging = File(work, "merged.mp4")
            val streamCopied = if (video != null && audio != null) {
                try {
                    BiliApplication.audio.muxVideo(video, audio, staging)
                    true
                } catch (_: BiliException) { false }
            } else false
            if (!streamCopied) muxMedia(videos, audio, MediaMuxer(staging.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4))
            staging
        }
        val danmaku = if (embedDanmaku) sidecars.firstOrNull { it.format == SidecarFormat.DanmakuAss } else null
        val mkv = danmaku?.let { muxDanmakuIfSupported(mp4, work, it, status) }
        val name = videoContainerFilename(filename, if (mkv == null) ".mp4" else ".mkv")
        val mime = if (mkv == null) "video/mp4" else MKV_VIDEO_MIME
        val publishedSidecars = if (mkv == null) sidecars else sidecars.filterNot { it.format == SidecarFormat.DanmakuAss }
        status("保存视频")
        return publisher.publish(mkv ?: mp4, name, mime, null, null, tree, publishedSidecars, collectionDirectory) { uri ->
            onSaved(uri, name)
        }
    }

    private suspend fun muxDanmakuIfSupported(mp4: File, work: File, danmaku: MediaSidecar,
                                              status: (String) -> Unit): File? = optional {
        if (!BiliApplication.audio.supportsMkvDanmaku()) return@optional null
        status("正在封装弹幕")
        withContext(Dispatchers.IO) {
            val ass = File(work, "danmaku.ass")
            val mkv = File(work, "merged.mkv")
            try {
                ass.writeBytes(danmaku.bytes)
                BiliApplication.audio.muxMkvWithDanmaku(mp4, ass, mkv)
                mkv
            } finally {
                ass.delete()
            }
        }
    }

    private suspend fun transferPart(part: StreamPart, file: File, transfer: DownloadTransfer, estimatedBytes: Long?,
                                     lastPart: Boolean, progress: (Float) -> Unit) {
        val urls = prioritizeBiliMediaUrls(part.url, part.backups)
        var endpoint = biliMediaEndpoint(part.url)
        try {
            if (urls.isEmpty()) throw BiliMediaUrlException("没有可用的 HTTPS 媒体源。")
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
                endpoint = biliMediaEndpoint(url)
                transferBiliMediaUrl(
                    part.key, url, file, transfer, estimatedBytes, lastPart, progress,
                    openConnection = { BiliApplication.api.connection(it.toString()) },
                    onEndpoint = { endpoint = biliMediaEndpoint(it) },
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
