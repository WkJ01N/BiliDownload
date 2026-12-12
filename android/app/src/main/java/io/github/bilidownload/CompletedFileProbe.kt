package io.github.bilidownload

import android.content.ContentResolver
import android.database.sqlite.SQLiteException
import android.os.OperationCanceledException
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
internal enum class CompletedFileState { Available, Missing, Unknown }

internal class CompletedFileProbe(private val contentExists: (String) -> Boolean?) {
    constructor(resolver: ContentResolver) : this({ location ->
        val uri = location.toUri().normalizeScheme()
        if (uri.authority == "media") {
            // A MediaStore row can remain after the underlying file disappears.
            resolver.openFileDescriptor(uri, "r")?.use { true }
        } else {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { it.moveToFirst() }
        }
    })

    suspend fun check(location: String?): CompletedFileState = withContext(dispatcher) {
        if (location.isNullOrBlank()) return@withContext CompletedFileState.Missing
        try {
            val result = when {
                location.startsWith("content://", ignoreCase = true) -> contentExists(location)
                location.startsWith('/') -> Files.readAttributes(Paths.get(location), BasicFileAttributes::class.java).isRegularFile
                location.startsWith("file:", ignoreCase = true) ->
                    Files.readAttributes(Paths.get(URI(location)), BasicFileAttributes::class.java).isRegularFile
                else -> null
            }
            when (result) {
                true -> CompletedFileState.Available
                false -> CompletedFileState.Missing
                null -> CompletedFileState.Unknown
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: NoSuchFileException) {
            CompletedFileState.Missing
        } catch (_: FileNotFoundException) {
            CompletedFileState.Missing
        } catch (_: SecurityException) {
            CompletedFileState.Unknown
        } catch (_: IOException) {
            CompletedFileState.Unknown
        } catch (_: URISyntaxException) {
            CompletedFileState.Unknown
        } catch (_: IllegalArgumentException) {
            CompletedFileState.Unknown
        } catch (_: UnsupportedOperationException) {
            CompletedFileState.Unknown
        } catch (_: SQLiteException) {
            CompletedFileState.Unknown
        } catch (_: OperationCanceledException) {
            CompletedFileState.Unknown
        } catch (_: IllegalStateException) {
            CompletedFileState.Unknown
        }
    }

    private companion object {
        val dispatcher = Dispatchers.IO.limitedParallelism(3)
    }
}
