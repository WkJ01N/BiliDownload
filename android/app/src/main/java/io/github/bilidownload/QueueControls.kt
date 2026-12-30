package io.github.bilidownload

import java.net.URI
import java.text.Normalizer
import java.util.Locale

internal enum class QueuePlatform(val label: String) {
    All("全部"), Bilibili("B 站"), YouTube("YouTube"), Netease("网易云"), X("X"),
    SoundCloud("SoundCloud"), Douyin("抖音"), Xiaohongshu("小红书"),
    TikTok("TikTok"), Instagram("Instagram"), Twitch("Twitch"), NicoNico("NicoNico"),
    Reddit("Reddit"), Vimeo("Vimeo"), Facebook("Facebook"), Bandcamp("Bandcamp"), Pixiv("Pixiv"), Osu("osu!");

    companion object {
        fun of(item: MediaItem) = when {
            item.netease != null -> Netease
            item.x != null -> X
            item.externalPlatform == BridgePlatform.SoundCloud -> SoundCloud
            item.externalPlatform == BridgePlatform.Douyin -> Douyin
            item.externalPlatform == BridgePlatform.Xiaohongshu -> Xiaohongshu
            item.externalPlatform == BridgePlatform.TikTok -> TikTok
            item.externalPlatform == BridgePlatform.Instagram -> Instagram
            item.externalPlatform == BridgePlatform.Twitch -> Twitch
            item.externalPlatform == BridgePlatform.NicoNico -> NicoNico
            item.externalPlatform == BridgePlatform.Reddit -> Reddit
            item.externalPlatform == BridgePlatform.Vimeo -> Vimeo
            item.externalPlatform == BridgePlatform.Facebook -> Facebook
            item.externalPlatform == BridgePlatform.Bandcamp -> Bandcamp
            item.externalPlatform == BridgePlatform.Pixiv -> Pixiv
            item.externalPlatform == BridgePlatform.Osu -> Osu
            item.youtubeId != null || item.music -> YouTube
            else -> Bilibili
        }
    }
}

internal enum class QueueMediaType(val label: String) {
    All("全部"), Video("视频"), Audio("音频"), ImageAndDoc("图片与正文");

    companion object {
        private val audioExtensions = setOf("mp3", "m4a", "flac", "opus", "ogg", "wav")
        private val videoExtensions = setOf("mp4", "mkv", "webm", "avi", "flv", "mov")

        fun of(entry: DownloadEntry): QueueMediaType = when {
            entry.item.x?.kind == "image" || entry.item.x?.document != null || entry.item.isExternalImage || entry.item.isExternalUgoira -> ImageAndDoc
            entry.audioOutput != null || entry.item.netease != null || entry.item.music || entry.item.isExternalAudioItem -> Audio
            else -> {
                val name = entry.finalFileName?.takeIf { it.isNotBlank() }
                    ?: entry.outputFileName?.takeIf { it.isNotBlank() }
                    ?: legacyFileName(entry.uri)
                val extension = name?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
                    ?: entry.item.externalExtension?.trimStart('.')?.lowercase(Locale.ROOT)
                when {
                    extension != null && extension in audioExtensions -> Audio
                    entry.item.isExternalFile -> if (extension != null && extension in videoExtensions) Video else ImageAndDoc
                    else -> Video
                }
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
    Newest("最新优先"),
    Oldest("最早优先"),
    SizeDesc("文件从大到小"),
    SizeAsc("文件从小到大"),
    TitleAsc("按标题 A-Z"),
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
        ).count { it }

    val hasActiveFilters: Boolean get() = activeFilterCount > 0

    val isDefault: Boolean get() = activeFilterCount == 0 && sortOrder == QueueSortOrder.Newest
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
        completedFileSizes: Map<out String?, Long?> = emptyMap(),
    ): List<DownloadEntry> {
        val terms = normalized(query).split(Separators).filter { it.isNotEmpty() }
        if (documents.size.toLong() > 2L * entries.size) {
            documents.keys.retainAll(entries.mapTo(HashSet(entries.size)) { it.id })
        }
        fun effectiveSize(entry: DownloadEntry): Long? =
            CompletedVideoFiles.totalDisplaySizeBytes(entry, completedFileStates, completedFileSizes)
        fun effectiveTime(entry: DownloadEntry): Long =
            entry.completedAtMs.takeIf { it > 0L } ?: entry.createdAtMs.takeIf { it > 0L } ?: 0L
        if (terms.isEmpty() && filter.isDefault) {
            if (entries.size <= 1) return entries
            var ordered = true
            for (i in 1 until entries.size) {
                if (effectiveTime(entries[i - 1]) < effectiveTime(entries[i])) {
                    ordered = false
                    break
                }
            }
            if (ordered) return entries
            return entries.withIndex()
                .sortedWith(
                    compareByDescending<IndexedValue<DownloadEntry>> { effectiveTime(it.value) }
                        .thenBy { it.index },
                )
                .map { it.value }
        }
        val hasPlatformFilter = filter.hasPlatformFilter
        val matches = entries.filter { entry ->
            (!hasPlatformFilter || QueuePlatform.of(entry.item) in filter.platforms) &&
                (filter.mediaType == QueueMediaType.All || filter.mediaType == QueueMediaType.of(entry)) &&
                filter.taskState.accepts(entry.state) && filter.fileFilter.accepts(entry.uri, completedFileStates) &&
                (terms.isEmpty() || document(entry).let { text -> terms.all { it in text } })
        }
        val hasRealTimestamps = matches.any { effectiveTime(it) > 0L }
        return when (filter.sortOrder) {
            QueueSortOrder.Newest -> if (hasRealTimestamps) {
                matches.withIndex()
                    .sortedWith(
                        compareByDescending<IndexedValue<DownloadEntry>> { effectiveTime(it.value) }
                            .thenBy { it.index },
                    )
                    .map { it.value }
            } else matches
            QueueSortOrder.Oldest -> if (hasRealTimestamps) {
                matches.withIndex()
                    .sortedWith(
                        compareBy<IndexedValue<DownloadEntry>> { effectiveTime(it.value) <= 0L }
                            .thenBy { effectiveTime(it.value) }
                            .thenByDescending { it.index },
                    )
                    .map { it.value }
            } else matches.asReversed()
            QueueSortOrder.SizeDesc -> matches.sortedWith(
                compareBy<DownloadEntry> { effectiveSize(it) == null }
                    .thenByDescending { effectiveSize(it) ?: 0L },
            )
            QueueSortOrder.SizeAsc -> matches.sortedWith(
                compareBy<DownloadEntry> { effectiveSize(it) == null }
                    .thenBy { effectiveSize(it) ?: Long.MAX_VALUE },
            )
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
        Continue, Retry -> entry.queuedAgain()
        ClearCanceled, ClearCompleted -> null
    }
}
