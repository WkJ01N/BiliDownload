package io.github.bilidownload

import android.app.Application
import android.content.Context
import android.media.MediaMuxer
import android.net.Uri
import androidx.core.content.edit
import androidx.core.net.toUri
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.ConcurrentHashMap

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
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val running = ConcurrentHashMap<String, Job>()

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

    suspend fun pause(id: String, canceled: Boolean = false) {
        running[id]?.cancelAndJoin()
        BiliApplication.store.update(id) { if (it.state == "Completed") it else it.copy(state = if(canceled) "Canceled" else "Paused", message = if(canceled) "已取消" else "已暂停") }
        if (canceled) BiliApplication.store.get(id)?.takeIf { it.state == "Canceled" }?.let { discardCanceledCache(it) }
        finishDocuments(id)
    }

    internal suspend fun stopBatch(ids: Set<String>) {
        val jobs = ids.mapNotNull(running::get).distinct()
        jobs.forEach { it.cancel() }
        jobs.joinAll()
    }

    internal suspend fun discardCanceledCache(entry: DownloadEntry) {
        File(context.cacheDir, "downloads/${entry.id}").deleteRecursively()
        if (entry.item.usesBridge) BiliApplication.youtube.clean(entry.id)
    }
    suspend fun run(id: String, notify: (DownloadEntry) -> Unit) {
        try { runEntry(id, notify) }
        finally { withContext(NonCancellable + Dispatchers.IO) { coroutineScope { finishDocuments(id) } } }
    }
    private suspend fun finishDocuments(dependency: String) {
        val rows = BiliApplication.store.entries.value
        for(row in rows) {
            if(row.state == "Queued" && dependency in row.xDestination?.dependencies.orEmpty() && !row.waitsForAttachments(rows))
                runEntry(row.id) {}
        }
    }
    private suspend fun runEntry(id: String, notify: (DownloadEntry) -> Unit) {
        locks.getOrPut(id) { Mutex() }.withLock {
            val job = currentCoroutineContext().job; running[id] = job
            try { limit.withPermit { executeEntry(id, notify) } }
            finally { running.remove(id, job) }
        }
    }

    private suspend fun executeEntry(id: String, notify: (DownloadEntry) -> Unit) {
        coroutineScope {
            val entry = BiliApplication.store.get(id) ?: return@coroutineScope
            if (entry.state != "Queued") return@coroutineScope
            val transfer = DownloadTransfer({ settings.value.taskSpeedLimitKbPerSecond }, { value ->
                metrics.update { if (value == null) it - id else it + (id to value) }
            })
            val metricTicker = launch {
                while (isActive) {
                    delay(500)
                    transfer.refresh()
                }
            }
            var lastProgressEmitMs = 0L
            fun update(state: String = "Downloading", progress: Float? = null, message: String) {
                val now = android.os.SystemClock.uptimeMillis()
                if (state == "Downloading" && progress != null && progress < 0.94f && now - lastProgressEmitMs < 250L) {
                    return
                }
                lastProgressEmitMs = now
                BiliApplication.store.updateProgress(id, state, progress, message)?.let(notify)
            }
            val directory = File(context.cacheDir, "downloads/$id").apply { mkdirs() }
            var published = false
            fun complete(uri: Uri, filename: String, output: AudioOutput? = entry.audioOutput) {
                published = true
                val finalName = runCatching { publisher.displayName(uri) }.getOrNull() ?: filename
                BiliApplication.store.update(id) {
                    it.copy(state = "Completed", progress = 1f, message = "下载完成", uri = uri.toString(),
                        audioOutput = output, finalFileName = finalName)
                }
                BiliApplication.store.get(id)?.let(notify)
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
                    val uri = publish(file,name,entry.mime,entry.xDestination,x)
                    complete(uri, name)
                    directory.deleteRecursively()
                    if(document == null) BiliApplication.youtube.clean(id)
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
                    } catch (e: IOException) { if(attempt == 2) throw e; update(message = "连接中断，刷新地址后重试"); delay(2000L shl attempt) }
                }
                transfer.finish()
                val filename = entry.outputFileName ?: if (entry.item.externalPlatform != null)
                    FileNaming.render(entry.item, extension = selection?.extension ?: ".mp4", quality = entry.quality, audio = selection)
                else Links.safeName("${entry.item.title} P${entry.item.index} ${entry.item.partTitle}") + " [${entry.item.id.replace(':', '-')}-${id.take(6)}].mp4"
                currentCoroutineContext().ensureActive()
                if (selection == null) {
                    val format = BiliDanmakuFormat.fromSetting(preferences.getString(DownloadExtraPreferences.BILI_DANMAKU_FORMAT, null))
                    val sidecars = videoSidecars(entry.item, format)
                    finishVideo(videos, audio, directory, filename,
                        sidecars = sidecars,
                        collectionDirectory = entry.collectionDirectory,
                        embedDanmaku = format == BiliDanmakuFormat.EmbedMkv,
                        onSaved = { uri, actualName -> complete(uri, actualName) }) { message -> update("Merging", .96f, message) }
                } else {
                    update("Merging", .96f, "处理音频")
                    val output = File(directory, "merged" + selection.extension)
                    exportAudio(videos, output, selection, entry.item)
                    update("Merging", .99f, "保存音频")
                    complete(publisher.publish(output, filename, selection.mime, null, null,
                        collectionDirectory = entry.collectionDirectory), filename)
                }
            } catch (e: CancellationException) {
                if (BiliApplication.store.get(id)?.state != "Completed") update("Paused", message = "已暂停，可继续")
                throw e
            }
            catch (e: Exception) {
                if (published || BiliApplication.store.get(id)?.state == "Completed") return@coroutineScope
                if(!currentCoroutineContext().isActive) { update("Paused", message = "已暂停，可继续"); throw CancellationException("下载已停止", e) }
                update("Failed", message = if(e is BiliException) e.message.orEmpty() else if(e is IOException) "网络或文件写入失败，请检查网络、空间和目录权限。" else "媒体处理失败，请重试或更换画质。")
                BiliApplication.store.update(id) {
                    if (it.state == "Failed") it.copy(failureKind = (e as? BiliException)?.kind?.name) else it
                }
            }
            finally {
                metricTicker.cancel()
                transfer.finish()
                if (published || BiliApplication.store.get(id)?.state == "Completed") {
                    directory.deleteRecursively()
                    if (entry.item.usesBridge) withContext(NonCancellable) { BiliApplication.youtube.clean(id) }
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
    internal suspend fun exportAudio(videos: List<File>, output: File, selection: AudioOutput, item: MediaItem) {
        var finished = false
        if (selection.mp3Kbps == 0) {
            val source = videos.singleOrNull()?.takeUnless { selection.track.mixed }
            val unchanged = source != null && when (selection.extension) {
                ".mp3" -> {
                    val head = ByteArray(8)
                    val size = source.inputStream().use { it.read(head) }
                    size > 0 && AudioSniff.knownExtension(head.copyOf(size)) == ".mp3"
                }
                ".flac", ".opus" -> {
                    val head = ByteArray(4)
                    source.inputStream().use { it.read(head) }
                    String(head, Charsets.ISO_8859_1) == if (selection.extension == ".flac") "fLaC" else "OggS"
                }
                ".m4a" -> canSaveMp4Directly(source, audioOnly = true)
                else -> false
            }
            if (unchanged) {
                output.outputStream().use { copyMediaFile(source!!, it) }
                finished = true
            } else if (selection.extension == ".opus" || selection.extension == ".m4a") {
                try {
                    val format = if (selection.extension == ".opus") MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG
                        else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
                    muxMedia(videos, null, MediaMuxer(output.path, format), audioOnly = true)
                    finished = true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    output.delete()
                }
            }
        }
        if(!finished) BiliApplication.audio.convert(videos,output,selection)
        AudioTags.write(output, selection.track.tags ?: item.sourceTags
            ?: MusicTags(if (item.partCount > 1) item.partTitle else item.title, cover = item.cover))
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

    private class MediaHttpException(val status: Int) : IOException("HTTP $status")
    private suspend fun transferPart(part: StreamPart, file: File, transfer: DownloadTransfer, estimatedBytes: Long?,
                                     lastPart: Boolean, progress: (Float) -> Unit) {
        var last: IOException? = null
        for (url in listOf(part.url) + part.backups) {
            try { transferUrl(part.key, url, file, transfer, estimatedBytes, lastPart, progress); return }
            catch (e: IOException) { last = e }
        }
        if ((last as? MediaHttpException)?.status == 412)
            throw BiliException(AuthRecovery.message(BiliErrorKind.RequestRestricted, BiliApplication.session.state), BiliErrorKind.RequestRestricted, httpStatus = 412)
        throw last ?: IOException("没有可用媒体源")
    }
    private suspend fun transferUrl(key: String, url: String, file: File, transfer: DownloadTransfer,
                                    estimatedBytes: Long?, lastPart: Boolean, progress: (Float) -> Unit) {
        val secureUrl = url.replaceFirst("http://", "https://")
        if (secureUrl.toUri().scheme != "https") throw BiliException("视频源不是 HTTPS，无法下载。")
        val metaFile = File(file.path + ".json")
        val meta = runCatching { JSONObject(metaFile.readText()) }.getOrNull()
        var offset = if(file.exists() && meta?.optString("key") == key && (!meta.optString("etag").isNullOrBlank() || !meta.optString("modified").isNullOrBlank())) file.length() else 0
        if(offset > 0 && offset == meta?.optLong("total")) { progress(1f); return }
        val conn = BiliApplication.api.connection(secureUrl)
        val cancelMonitor = CoroutineScope(currentCoroutineContext()).launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { conn.disconnect() }
        }
        try {
            if(offset > 0) { conn.setRequestProperty("Range", "bytes=$offset-"); conn.setRequestProperty("If-Range", meta!!.optString("etag").ifBlank { meta.optString("modified") }) }
            val code = conn.responseCode
            if(code == 416) { metaFile.delete(); file.delete(); throw IOException("源文件发生变化") }
            if(code !in listOf(200, 206)) throw MediaHttpException(code)
            if(code == 200) offset = 0
            val range = conn.getHeaderField("Content-Range")
            if(code == 206 && range?.substringAfter("bytes ")?.substringBefore('-')?.toLongOrNull() != offset) throw BiliException("断点位置不匹配，请重试。")
            val total = range?.substringAfter('/')?.toLongOrNull() ?: conn.contentLengthLong.takeIf { it >= 0 }?.plus(offset) ?: -1
            val taskBytes = if (lastPart && total > 0) total else estimatedBytes?.takeIf { it > 0 && it >= total }
            val etag = conn.getHeaderField("ETag").orEmpty().takeUnless { it.startsWith("W/") }.orEmpty()
            var count = offset; var last = 0L
            transfer.report(0, taskBytes?.minus(count)?.takeIf { it >= 0 })
            file.outputStreamFor(offset > 0).use { output ->
                metaFile.writeText(JSONObject().put("key", key).put("etag", etag).put("modified", conn.getHeaderField("Last-Modified").orEmpty()).put("total", total).toString())
                conn.inputStream.use { input ->
                    val bytes = ByteArray(65536)
                    while(true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(bytes, 0, transfer.readSize(bytes.size)); if(read < 0) break
                        transfer.pace(read)
                        output.write(bytes, 0, read); count += read
                        transfer.report(read.toLong(), taskBytes?.minus(count)?.takeIf { it >= 0 })
                        val now = System.currentTimeMillis()
                        if(now - last > 700) { last = now; progress(if(total > 0) count.toFloat()/total else 0f) }
                    }
                }
            }
            if(count == 0L || total >= 0 && count != total) throw IOException("文件不完整")
            progress(1f)
        } finally { cancelMonitor.cancel(); conn.disconnect() }
    }
    private fun File.outputStreamFor(append: Boolean) = java.io.FileOutputStream(this, append)

    internal suspend fun publish(file: File, requested: String, audioMime: String? = null,
                                 destination: XDestination? = null, x: XContent? = null): Uri =
        publisher.publish(file, requested, audioMime ?: "video/mp4", destination, x)
}
