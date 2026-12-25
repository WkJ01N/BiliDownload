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
