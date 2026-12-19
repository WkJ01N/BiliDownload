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

internal enum class QueueMediaType(val label: String) {
    All("全部"), Video("视频"), Audio("音频"), ImageAndDoc("图片与正文");

    companion object {
        private val audioExtensions = setOf("mp3", "m4a", "flac", "opus", "ogg", "wav")

        fun of(entry: DownloadEntry): QueueMediaType = when {
            entry.item.x?.kind == "image" || entry.item.x?.document != null -> ImageAndDoc
            entry.audioOutput != null || entry.item.netease != null || entry.item.music -> Audio
            else -> {
                val name = entry.finalFileName?.takeIf { it.isNotBlank() }
                    ?: entry.outputFileName?.takeIf { it.isNotBlank() }
                    ?: legacyFileName(entry.uri)
                val extension = name?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
                if (extension != null && extension in audioExtensions) Audio else Video
            }
        }
    }
}

internal enum class QueueTaskStateFilter(val label: String) {
    All("全部"), Active("进行中"), Paused("已暂停"), Failed("失败"), Canceled("已取消");

    fun accepts(state: String): Boolean = when (this) {
        All -> true
        Active -> state == "Queued" || state == "Downloading" || state == "Merging"
        Paused -> state == "Paused"
        Failed -> state == "Failed"
        Canceled -> state == "Canceled"
    }
}

internal enum class CompletedFileFilter(val label: String) {
    All("全部"), Available("文件正常"), Missing("已移动或删除");

    fun accepts(uri: String?, states: Map<out String?, CompletedFileState>): Boolean {
        if (this == All) return true
        val missing = uri.isNullOrBlank() || states[uri] == CompletedFileState.Missing
        return if (this == Missing) missing else !missing
    }
}

internal enum class QueueSortOrder(val label: String) {
    Newest("最新优先"), Oldest("最早优先"), TitleAsc("按标题 A-Z"),
}

internal data class QueueFilterState(
    val platforms: Set<QueuePlatform> = emptySet(),
    val mediaType: QueueMediaType = QueueMediaType.All,
    val taskState: QueueTaskStateFilter = QueueTaskStateFilter.All,
    val fileFilter: CompletedFileFilter = CompletedFileFilter.All,
    val sortOrder: QueueSortOrder = QueueSortOrder.Newest,
) {
    val hasPlatformFilter: Boolean get() = platforms.isNotEmpty() && QueuePlatform.All !in platforms

    val activeFilterCount: Int
        get() = listOf(
            hasPlatformFilter,
            mediaType != QueueMediaType.All,
            taskState != QueueTaskStateFilter.All,
            fileFilter != CompletedFileFilter.All,
            sortOrder != QueueSortOrder.Newest,
        ).count { it }

    val isDefault: Boolean get() = activeFilterCount == 0
}

internal fun retainVisibleSelection(selected: Set<String>, visible: List<DownloadEntry>): Set<String> {
    if (selected.isEmpty()) return emptySet()
    return visible.asSequence().map { it.id }.filter { it in selected }.toSet()
}

/** Search documents reuse normalized fields across progress snapshots. */
internal class QueueSearch {
    private data class Fields(val title: String?, val part: String?, val artist: String?, val track: MusicTags?, val source: MusicTags?,
                              val output: String?, val finalName: String?, val uri: String?)
    private data class Document(val fields: Fields, val text: String)

    private val documents = mutableMapOf<String, Document>()

    fun filter(entries: List<DownloadEntry>, query: String, platform: QueuePlatform): List<DownloadEntry> =
        filter(entries, query, QueueFilterState(platforms = if (platform == QueuePlatform.All) emptySet() else setOf(platform)))

    fun filter(
        entries: List<DownloadEntry>,
        query: String,
        filter: QueueFilterState,
        completedFileStates: Map<out String?, CompletedFileState> = emptyMap(),
    ): List<DownloadEntry> {
        val terms = normalized(query).split(Separators).filter { it.isNotEmpty() }
        if (documents.size.toLong() > 2L * entries.size) {
            documents.keys.retainAll(entries.mapTo(HashSet(entries.size)) { it.id })
        }
        if (terms.isEmpty() && filter.isDefault) return entries
        val hasPlatformFilter = filter.hasPlatformFilter
        val matches = entries.filter { entry ->
            (!hasPlatformFilter || QueuePlatform.of(entry.item) in filter.platforms) &&
                (filter.mediaType == QueueMediaType.All || filter.mediaType == QueueMediaType.of(entry)) &&
                filter.taskState.accepts(entry.state) && filter.fileFilter.accepts(entry.uri, completedFileStates) &&
                (terms.isEmpty() || document(entry).let { text -> terms.all { it in text } })
        }
        return when (filter.sortOrder) {
            QueueSortOrder.Newest -> matches
            QueueSortOrder.Oldest -> matches.asReversed()
            QueueSortOrder.TitleAsc -> matches.map { normalized(it.item.title).trim() to it }.sortedBy { it.first }.map { it.second }
        }
    }

    private fun document(entry: DownloadEntry): String {
        val fields = Fields(entry.item.title, entry.item.partTitle, entry.item.netease?.artist,
            entry.audioOutput?.track?.tags, entry.item.sourceTags, entry.outputFileName, entry.finalFileName, entry.uri)
        documents[entry.id]?.takeIf { it.fields == fields }?.let { return it.text }
        val text = normalized(listOfNotNull(fields.title, fields.part, fields.artist, fields.track?.title,
            fields.track?.artist, fields.source?.title, fields.source?.artist, fields.output, fields.finalName, legacyFileName(fields.uri)).joinToString("\u0000"))
        documents[entry.id] = Document(fields, text)
        return text
    }

    private companion object {
        val Separators = Regex("[\\p{Z}\\s]+")
        fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
    }
}

private fun legacyFileName(location: String?): String? = location?.let { uri ->
    runCatching { URI(uri).path?.substringAfterLast('/')?.takeIf { '.' in it } }.getOrNull()
}

internal enum class QueueBatchAction(val label: String) {
    Pause("暂停全部"), Continue("继续全部"), Retry("重试全部失败"),
    ClearCanceled("清理已取消任务"), ClearCompleted("清空全部记录");

    fun accepts(state: String) = when (this) {
        Pause -> QueueTaskStateFilter.Active.accepts(state)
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
