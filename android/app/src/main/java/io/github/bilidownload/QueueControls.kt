package io.github.bilidownload

import java.net.URI
import java.text.Normalizer
import java.util.Locale

internal enum class QueuePlatform(val label: String) {
    All("全部"), Bilibili("B 站"), YouTube("YouTube"), Netease("网易云"), X("X"),
    SoundCloud("SoundCloud"), Douyin("抖音"), Xiaohongshu("小红书");

    companion object {
        fun of(item: MediaItem) = when {
            item.netease != null -> Netease
            item.x != null -> X
            item.externalPlatform == BridgePlatform.SoundCloud -> SoundCloud
            item.externalPlatform == BridgePlatform.Douyin -> Douyin
            item.externalPlatform == BridgePlatform.Xiaohongshu -> Xiaohongshu
            item.youtubeId != null || item.music -> YouTube
            else -> Bilibili
        }
    }
}

/** Search documents reuse normalized fields across progress snapshots. */
internal class QueueSearch {
    private data class Fields(val title: String?, val part: String?, val artist: String?, val track: MusicTags?, val source: MusicTags?,
                              val output: String?, val finalName: String?, val uri: String?)
    private data class Document(val fields: Fields, val text: String)

    private val documents = mutableMapOf<String, Document>()

    fun filter(entries: List<DownloadEntry>, query: String, platform: QueuePlatform): List<DownloadEntry> {
        val terms = normalized(query).split(Separators).filter { it.isNotEmpty() }
        if (documents.size.toLong() > 2L * entries.size) {
            documents.keys.retainAll(entries.mapTo(HashSet(entries.size)) { it.id })
        }
        if (terms.isEmpty() && platform == QueuePlatform.All) return entries
        return entries.filter { entry ->
            (platform == QueuePlatform.All || platform == QueuePlatform.of(entry.item)) &&
                (terms.isEmpty() || document(entry).let { text -> terms.all { it in text } })
        }
    }

    private fun document(entry: DownloadEntry): String {
        val fields = Fields(entry.item.title, entry.item.partTitle, entry.item.netease?.artist,
            entry.audioOutput?.track?.tags, entry.item.sourceTags, entry.outputFileName, entry.finalFileName, entry.uri)
        documents[entry.id]?.takeIf { it.fields == fields }?.let { return it.text }
        val legacyName = fields.uri?.let { uri ->
            runCatching { URI(uri).path?.substringAfterLast('/')?.takeIf { '.' in it } }.getOrNull()
        }
        val text = normalized(listOfNotNull(fields.title, fields.part, fields.artist, fields.track?.title,
            fields.track?.artist, fields.source?.title, fields.source?.artist, fields.output, fields.finalName, legacyName).joinToString("\u0000"))
        documents[entry.id] = Document(fields, text)
        return text
    }

    private companion object {
        val Separators = Regex("[\\p{Z}\\s]+")
        fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
    }
}

internal enum class QueueBatchAction(val label: String) {
    Pause("暂停全部"), Continue("继续全部"), Retry("重试全部失败"),
    ClearCanceled("清理已取消任务"), ClearCompleted("清空全部记录");

    fun accepts(state: String) = when (this) {
        Pause -> state == "Queued" || state == "Downloading" || state == "Merging"
        Continue -> state == "Paused"
        Retry -> state == "Failed"
        ClearCanceled -> state == "Canceled"
        ClearCompleted -> state == "Completed"
    }

    fun targets(entries: List<DownloadEntry>, ids: Set<String>? = null): List<DownloadEntry> =
        entries.filter { accepts(it.state) && (ids == null || it.id in ids) }

    fun replacement(entry: DownloadEntry): DownloadEntry? = when (this) {
        Pause -> entry.copy(state = "Paused", message = "已暂停")
        Continue, Retry -> entry.copy(state = "Queued", message = "等待下载", failureKind = null)
        ClearCanceled, ClearCompleted -> null
    }
}
