package io.github.bilidownload

import android.content.ContentResolver
import android.database.sqlite.SQLiteException
import android.os.OperationCanceledException
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes

internal const val MissingCompletedFileLabel = "文件已移动或删除"
internal const val DeletedCompletedFileBadge = "已删除"
internal enum class CompletedFileState { Available, Missing, Unknown }

internal enum class DeleteVideoFileScope(val label: String) {
    Both("全部删除"),
    OriginalOnly("仅删原视频"),
    DanmakuOnly("仅删弹幕版"),
}

internal data class EntryVideoFileSummary(
    val originalUri: String?,
    val danmakuUri: String?,
    val originalSizeBytes: Long?,
    val danmakuSizeBytes: Long?,
) {
    val hasOriginal: Boolean get() = !originalUri.isNullOrBlank()
    val hasDanmaku: Boolean get() = !danmakuUri.isNullOrBlank()
    val hasBoth: Boolean get() = hasOriginal && hasDanmaku
}

internal object CompletedVideoFiles {
    fun summarizeDeletable(
        entries: List<DownloadEntry>,
        states: Map<out String?, CompletedFileState>,
        sizes: Map<out String?, Long?>,
        requireExplicitAvailable: Boolean = false,
    ): List<Pair<DownloadEntry, EntryVideoFileSummary>> {
        fun isDeletable(uri: String?): Boolean {
            if (uri.isNullOrBlank()) return false
            val st = states[uri]
            return if (requireExplicitAvailable) st == CompletedFileState.Available else st != CompletedFileState.Missing
        }
        return entries.map { entry ->
            val origUri = entry.uri?.takeIf(::isDeletable)
            val dmUri = entry.danmakuVideoUri?.takeIf { it != entry.uri && isDeletable(it) }
            val origSize = if (origUri != null) (sizes[origUri] ?: entry.fileSizeBytes)?.takeIf { it > 0L } else null
            val dmSize = if (dmUri != null) (sizes[dmUri] ?: entry.danmakuVideoFileSizeBytes)?.takeIf { it > 0L } else null
            entry to EntryVideoFileSummary(origUri, dmUri, origSize, dmSize)
        }
    }

    fun needsVariantChoice(summaries: List<Pair<DownloadEntry, EntryVideoFileSummary>>): Boolean =
        summaries.any { it.second.hasOriginal } && summaries.any { it.second.hasDanmaku }

    fun resolveUrisToDelete(
        summaries: List<Pair<DownloadEntry, EntryVideoFileSummary>>,
        scope: DeleteVideoFileScope,
    ): Map<String, List<String>> = buildMap {
        val useScope = if (needsVariantChoice(summaries)) scope else DeleteVideoFileScope.Both
        for ((entry, summary) in summaries) {
            val uris = buildList {
                if (useScope != DeleteVideoFileScope.DanmakuOnly && summary.hasOriginal) add(summary.originalUri!!)
                if (useScope != DeleteVideoFileScope.OriginalOnly && summary.hasDanmaku) add(summary.danmakuUri!!)
            }
            if (uris.isNotEmpty()) put(entry.id, uris)
        }
    }

    fun totalDisplaySizeBytes(
        entry: DownloadEntry,
        states: Map<out String?, CompletedFileState>,
        sizes: Map<out String?, Long?>,
    ): Long? {
        val origAvailable = !entry.uri.isNullOrBlank() && states[entry.uri] != CompletedFileState.Missing
        val hasDistinctDm = !entry.danmakuVideoUri.isNullOrBlank() && entry.danmakuVideoUri != entry.uri
        val dmAvailable = hasDistinctDm && states[entry.danmakuVideoUri] != CompletedFileState.Missing
        val origSize = (sizes[entry.uri] ?: entry.fileSizeBytes)?.takeIf { it > 0L }
        val dmSize = if (hasDistinctDm) (sizes[entry.danmakuVideoUri] ?: entry.danmakuVideoFileSizeBytes)?.takeIf { it > 0L } else null
        return when {
            origAvailable && dmAvailable -> ((origSize ?: 0L) + (dmSize ?: 0L)).takeIf { it > 0L }
            origAvailable -> origSize
            dmAvailable -> dmSize
            else -> ((origSize ?: 0L) + (dmSize ?: 0L)).takeIf { it > 0L }
        }
    }

    fun applyKeptEntryFileDeletion(
        entry: DownloadEntry,
        deletedOriginal: Boolean,
        deletedDanmaku: Boolean,
    ): DownloadEntry {
        val hasDistinctDm = !entry.danmakuVideoUri.isNullOrBlank() && entry.danmakuVideoUri != entry.uri
        return when {
            deletedOriginal && !deletedDanmaku && hasDistinctDm -> {
                val baseName = (entry.finalFileName ?: entry.outputFileName ?: Links.safeName(entry.item.title))
                    .substringBeforeLast('.')
                val promotedName = if (baseName.endsWith(" [弹幕]")) "$baseName.mp4" else "$baseName [弹幕].mp4"
                entry.copy(
                    uri = entry.danmakuVideoUri,
                    fileSizeBytes = entry.danmakuVideoFileSizeBytes ?: entry.fileSizeBytes,
                    finalFileName = promotedName,
                    danmakuVideoUri = null,
                    danmakuVideoFileSizeBytes = null,
                )
            }
            !deletedOriginal && deletedDanmaku -> {
                entry.copy(
                    danmakuVideoUri = null,
                    danmakuVideoFileSizeBytes = null,
                )
            }
            deletedOriginal && deletedDanmaku -> {
                entry.copy(
                    danmakuVideoUri = null,
                    danmakuVideoFileSizeBytes = null,
                )
            }
            else -> entry
        }
    }
}

internal data class CompletedFileInspection(
    val state: CompletedFileState,
    val sizeBytes: Long? = null,
    val modifiedAtMs: Long? = null,
)

internal class CompletedFileProbe private constructor(
    private val contentInspector: (String) -> CompletedFileInspection,
    @Suppress("UNUSED_PARAMETER") internalMarker: Int,
) {
    constructor(contentExists: (String) -> Boolean?) : this(
        contentInspector = { location ->
            val state = when (contentExists(location)) {
                true -> CompletedFileState.Available
                false -> CompletedFileState.Missing
                null -> CompletedFileState.Unknown
            }
            CompletedFileInspection(state)
        },
        internalMarker = 0,
    )

    constructor(resolver: ContentResolver) : this(
        contentInspector = { location ->
            val uri = location.toUri().normalizeScheme()
            if (uri.authority == "media") {
                // A MediaStore row can remain after the underlying file disappears.
                val pfdStatSize = resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    pfd.statSize
                }
                if (pfdStatSize == null) {
                    CompletedFileInspection(CompletedFileState.Missing)
                } else {
                    val fdSize = pfdStatSize.takeIf { it > 0L }
                    var queriedSize: Long? = null
                    var modifiedAtMs: Long? = null
                    try {
                        val projection = arrayOf(
                            OpenableColumns.SIZE,
                            MediaStore.MediaColumns.DATE_MODIFIED,
                            MediaStore.MediaColumns.DATE_ADDED,
                        )
                        resolver.query(uri, projection, null, null, null)?.use { c ->
                            if (c.moveToFirst()) {
                                if (c.columnCount > 0 && !c.isNull(0)) {
                                    queriedSize = c.getLong(0).takeIf { it > 0L }
                                }
                                val rawMod = if (c.columnCount > 1 && !c.isNull(1)) c.getLong(1).takeIf { it > 0L } else null
                                val rawAdd = if (c.columnCount > 2 && !c.isNull(2)) c.getLong(2).takeIf { it > 0L } else null
                                val best = rawMod ?: rawAdd
                                if (best != null) {
                                    // MediaStore stores DATE_MODIFIED / DATE_ADDED in seconds since epoch.
                                    modifiedAtMs = if (best < 10_000_000_000L) best * 1000L else best
                                }
                            }
                        }
                    } catch (_: Exception) {
                        // Metadata query is best-effort; file existence is already proven by openFileDescriptor.
                    }
                    CompletedFileInspection(
                        state = CompletedFileState.Available,
                        sizeBytes = fdSize ?: queriedSize,
                        modifiedAtMs = modifiedAtMs,
                    )
                }
            } else {
                val projection = arrayOf(
                    OpenableColumns.DISPLAY_NAME,
                    OpenableColumns.SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                )
                resolver.query(uri, projection, null, null, null)?.use { cursor ->
                    if (!cursor.moveToFirst()) {
                        CompletedFileInspection(CompletedFileState.Missing)
                    } else {
                        val size = if (cursor.columnCount > 1 && !cursor.isNull(1)) cursor.getLong(1).takeIf { it > 0L } else null
                        val modified = if (cursor.columnCount > 2 && !cursor.isNull(2)) cursor.getLong(2).takeIf { it > 0L } else null
                        CompletedFileInspection(CompletedFileState.Available, sizeBytes = size, modifiedAtMs = modified)
                    }
                } ?: CompletedFileInspection(CompletedFileState.Unknown)
            }
        },
        internalMarker = 0,
    )

    suspend fun check(location: String?): CompletedFileState = inspect(location).state

    suspend fun inspect(location: String?): CompletedFileInspection = withContext(dispatcher) {
        if (location.isNullOrBlank()) return@withContext CompletedFileInspection(CompletedFileState.Missing)
        try {
            when {
                location.startsWith("content://", ignoreCase = true) -> contentInspector(location)
                location.startsWith('/') -> {
                    val attrs = Files.readAttributes(Paths.get(location), BasicFileAttributes::class.java)
                    if (attrs.isRegularFile) {
                        CompletedFileInspection(
                            CompletedFileState.Available,
                            sizeBytes = attrs.size().takeIf { it > 0L },
                            modifiedAtMs = attrs.lastModifiedTime().toMillis().takeIf { it > 0L },
                        )
                    } else {
                        CompletedFileInspection(CompletedFileState.Missing)
                    }
                }
                location.startsWith("file:", ignoreCase = true) -> {
                    val attrs = Files.readAttributes(Paths.get(URI(location)), BasicFileAttributes::class.java)
                    if (attrs.isRegularFile) {
                        CompletedFileInspection(
                            CompletedFileState.Available,
                            sizeBytes = attrs.size().takeIf { it > 0L },
                            modifiedAtMs = attrs.lastModifiedTime().toMillis().takeIf { it > 0L },
                        )
                    } else {
                        CompletedFileInspection(CompletedFileState.Missing)
                    }
                }
                else -> CompletedFileInspection(CompletedFileState.Unknown)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: NoSuchFileException) {
            CompletedFileInspection(CompletedFileState.Missing)
        } catch (_: FileNotFoundException) {
            CompletedFileInspection(CompletedFileState.Missing)
        } catch (_: SecurityException) {
            CompletedFileInspection(CompletedFileState.Unknown)
        } catch (_: IOException) {
            CompletedFileInspection(CompletedFileState.Unknown)
        } catch (_: URISyntaxException) {
            CompletedFileInspection(CompletedFileState.Unknown)
        } catch (_: IllegalArgumentException) {
            CompletedFileInspection(CompletedFileState.Unknown)
        } catch (_: UnsupportedOperationException) {
            CompletedFileInspection(CompletedFileState.Unknown)
        } catch (_: SQLiteException) {
            CompletedFileInspection(CompletedFileState.Unknown)
        } catch (_: OperationCanceledException) {
            CompletedFileInspection(CompletedFileState.Unknown)
        } catch (_: IllegalStateException) {
            CompletedFileInspection(CompletedFileState.Unknown)
        }
    }

    private companion object {
        val dispatcher = Dispatchers.IO.limitedParallelism(3)
    }
}
