package io.github.bilidownload

import android.content.ContentResolver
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
        val uri = location.toUri()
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
            val result = if (location.startsWith('/')) {
                Files.readAttributes(Paths.get(location), BasicFileAttributes::class.java).isRegularFile
            } else {
                val uri = URI(location)
                when (uri.scheme) {
                    "content" -> contentExists(location)
                    "file" -> Files.readAttributes(Paths.get(uri), BasicFileAttributes::class.java).isRegularFile
                    else -> null
                }
            }
            when (result) {
                true -> CompletedFileState.Available
                false -> CompletedFileState.Missing
                null -> CompletedFileState.Unknown
            }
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
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalStateException) {
            CompletedFileState.Unknown
        }
    }

    private companion object {
        val dispatcher = Dispatchers.IO.limitedParallelism(3)
    }
}
