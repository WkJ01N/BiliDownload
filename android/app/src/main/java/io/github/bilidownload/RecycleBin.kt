package io.github.bilidownload

import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.ceil

internal data class RecycledEntry(
    val entry: DownloadEntry,
    val deletedAtMs: Long,
)

internal enum class RecycleBinSortOrder(val label: String) {
    DeletedNewest("最近删除"),
    DeletedOldest("最早删除"),
    SizeDesc("文件从大到小"),
    SizeAsc("文件从小到大"),
    TitleAsc("按标题 A-Z"),
}

internal data class RecycleBinFilterState(
    val platforms: Set<QueuePlatform> = emptySet(),
    val mediaType: QueueMediaType = QueueMediaType.All,
    val fileFilter: CompletedFileFilter = CompletedFileFilter.All,
    val sortOrder: RecycleBinSortOrder = RecycleBinSortOrder.DeletedNewest,
) {
    val hasPlatformFilter: Boolean get() = platforms.isNotEmpty() && QueuePlatform.All !in platforms

    val activeFilterCount: Int
        get() = listOf(
            hasPlatformFilter,
            mediaType != QueueMediaType.All,
            fileFilter != CompletedFileFilter.All,
        ).count { it }

    val hasActiveFilters: Boolean get() = activeFilterCount > 0

    val isDefault: Boolean get() = activeFilterCount == 0 && sortOrder == RecycleBinSortOrder.DeletedNewest
}

internal enum class CompletedBatchPrimaryAction {
    Share,
    RedownloadMissing,
}

internal object RecycleBinPolicy {
    const val PREF_AUTO_DELETE_DAYS = "recycleBinAutoDeleteDays"
    const val DISABLED_DAYS = 0
    const val MIN_CUSTOM_DAYS = 1
    const val MAX_CUSTOM_DAYS = 3650
    const val DAY_MS = 86_400_000L
    val PRESET_DAYS = listOf(0, 7, 14, 30, 90)

    fun normalizeDays(days: Int): Int =
        if (days <= 0) DISABLED_DAYS else days.coerceIn(MIN_CUSTOM_DAYS, MAX_CUSTOM_DAYS)

    fun isExpired(deletedAtMs: Long, retentionDays: Int, nowMs: Long): Boolean {
        val days = normalizeDays(retentionDays)
        if (days <= 0) return false
        return nowMs - deletedAtMs >= days.toLong() * DAY_MS
    }

    fun remainingDays(deletedAtMs: Long, retentionDays: Int, nowMs: Long): Int? {
        val days = normalizeDays(retentionDays)
        if (days <= 0) return null
        val expiresAt = deletedAtMs + days.toLong() * DAY_MS
        val remainingMs = expiresAt - nowMs
        if (remainingMs <= 0L) return 0
        return ceil(remainingMs.toDouble() / DAY_MS.toDouble()).toInt()
    }

    fun autoDeleteLabel(retentionDays: Int): String {
        val days = normalizeDays(retentionDays)
        return if (days <= 0) "从不自动删除" else "$days 天后自动删除"
    }

    fun shortSummary(retentionDays: Int): String {
        val days = normalizeDays(retentionDays)
        return if (days <= 0) "手动清理" else "$days 天后自动清理"
    }

    fun formatDeletedAt(deletedAtMs: Long, nowMs: Long): String {
        val delta = nowMs - deletedAtMs
        if (delta < 60_000L) return "刚刚删除"
        if (delta < 3_600_000L) return "${delta / 60_000L} 分钟前删除"
        val deletedCal = Calendar.getInstance().apply { timeInMillis = deletedAtMs }
        val nowCal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val sameYear = deletedCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR)
        val dayDiff = nowCal.get(Calendar.DAY_OF_YEAR) - deletedCal.get(Calendar.DAY_OF_YEAR)
        return when {
            sameYear && dayDiff == 0 -> "今天 ${timeFmt.format(Date(deletedAtMs))} 删除"
            sameYear && dayDiff == 1 -> "昨天 ${timeFmt.format(Date(deletedAtMs))} 删除"
            sameYear -> SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(deletedAtMs)) + " 删除"
            else -> SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(deletedAtMs)) + " 删除"
        }
    }

    fun resolveCompletedBatchAction(
        selectedRows: List<DownloadEntry>,
        completedFileStates: Map<out String?, CompletedFileState>,
    ): CompletedBatchPrimaryAction {
        val hasMissing = selectedRows.any { isEntryFileMissing(it, completedFileStates) }
        return if (hasMissing) CompletedBatchPrimaryAction.RedownloadMissing else CompletedBatchPrimaryAction.Share
    }

    fun isEntryFileMissing(
        entry: DownloadEntry,
        completedFileStates: Map<out String?, CompletedFileState>,
    ): Boolean = entry.uri.isNullOrBlank() || completedFileStates[entry.uri] == CompletedFileState.Missing
}

internal class RecycleBinSearch {
    private val queueSearch = QueueSearch()

    fun filter(
        items: List<RecycledEntry>,
        query: String,
        filter: RecycleBinFilterState,
        completedFileStates: Map<out String?, CompletedFileState> = emptyMap(),
        completedFileSizes: Map<out String?, Long?> = emptyMap(),
    ): List<RecycledEntry> {
        if (items.isEmpty()) return emptyList()
        val byId = items.associateBy { it.entry.id }
        val queueFilter = QueueFilterState(
            platforms = filter.platforms,
            mediaType = filter.mediaType,
            taskState = QueueTaskStateFilter.All,
            fileFilter = filter.fileFilter,
            sortOrder = QueueSortOrder.Newest,
        )
        val matchedEntries = queueSearch.filter(
            entries = items.map { it.entry },
            query = query,
            filter = queueFilter,
            completedFileStates = completedFileStates,
            completedFileSizes = completedFileSizes,
        )
        val matched = matchedEntries.mapNotNull { byId[it.id] }
        fun effectiveSize(recycled: RecycledEntry): Long? =
            recycled.entry.fileSizeBytes?.takeIf { it > 0L } ?: completedFileSizes[recycled.entry.uri]?.takeIf { it > 0L }
        return when (filter.sortOrder) {
            RecycleBinSortOrder.DeletedNewest -> matched.sortedByDescending { it.deletedAtMs }
            RecycleBinSortOrder.DeletedOldest -> matched.sortedBy { it.deletedAtMs }
            RecycleBinSortOrder.SizeDesc -> matched.sortedWith(
                compareBy<RecycledEntry> { effectiveSize(it) == null }
                    .thenByDescending { effectiveSize(it) ?: 0L }
                    .thenByDescending { it.deletedAtMs },
            )
            RecycleBinSortOrder.SizeAsc -> matched.sortedWith(
                compareBy<RecycledEntry> { effectiveSize(it) == null }
                    .thenBy { effectiveSize(it) ?: Long.MAX_VALUE }
                    .thenByDescending { it.deletedAtMs },
            )
            RecycleBinSortOrder.TitleAsc -> matched.sortedBy {
                Normalizer.normalize(it.entry.item.title, Normalizer.Form.NFKC).lowercase(Locale.ROOT).trim()
            }
        }
    }
}
