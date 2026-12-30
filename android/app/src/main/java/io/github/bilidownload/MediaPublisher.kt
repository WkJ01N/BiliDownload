package io.github.bilidownload

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** Copy with bounded memory and allow cancellation between large I/O requests. */
internal suspend fun copyMediaFile(file: File, output: OutputStream, onProgress: ((Float) -> Unit)? = null) {
    val coroutine = currentCoroutineContext()
    val total = file.length()
    var copied = 0L
    var lastReportNs = 0L
    file.inputStream().use { input ->
        val buffer = ByteArray(512 * 1024)
        while (true) {
            coroutine.ensureActive()
            val size = input.read(buffer)
            if (size < 0) break
            output.write(buffer, 0, size)
            copied += size
            if (onProgress != null && total > 0L) {
                val nowNs = System.nanoTime()
                if (nowNs - lastReportNs >= 80_000_000L || copied >= total) {
                    lastReportNs = nowNs
                    onProgress((copied.toDouble() / total).toFloat().coerceIn(0f, 1f))
                }
            }
        }
    }
    if (onProgress != null) onProgress(1f)
}

internal const val MKV_VIDEO_MIME = "video/x-matroska"

internal fun videoContainerFilename(filename: String, extension: String): String {
    if (filename.endsWith(extension, ignoreCase = true)) return filename
    val stem = if (filename.endsWith(".mp4", ignoreCase = true) || filename.endsWith(".mkv", ignoreCase = true)) {
        filename.dropLast(4)
    } else filename
    return stem + extension
}

internal enum class SidecarFormat(val extension: String, val mime: String) {
    Lyrics(".lrc", "application/lrc"),
    Subtitles(".srt", "application/x-subrip"),
    DanmakuXml(".xml", "application/xml"),
    DanmakuAss(".ass", "text/x-ssa");

    fun filename(media: String): String = media.substringBeforeLast('.') + extension
}

internal class MediaSidecar(val format: SidecarFormat, val bytes: ByteArray) {
    constructor(format: SidecarFormat, text: String) : this(format, text.toByteArray(Charsets.UTF_8))
}

internal class MediaPublisher(private val context: Context) {
    private data class Reservation(val uri: Uri, val pending: Boolean, val key: Pair<String, String>)
    private data class Destination(
        val parent: DocumentFile?,
        val directory: String,
        val collection: Uri,
    ) {
        val location: String get() = parent?.uri?.toString() ?: directory
    }
    private val resolver = context.contentResolver
    private val reservations = mutableSetOf<Pair<String, String>>()

    fun selectedTree(): String? = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("directory", null)

    fun displayName(uri: Uri): String? = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null }

    suspend fun publish(file: File, requested: String, mime: String, destination: XDestination?, x: XContent?,
                        tree: String? = if (destination != null) destination.tree else selectedTree(),
                        sidecars: List<MediaSidecar> = emptyList(), collectionDirectory: String? = null,
                        onProgress: ((Float) -> Unit)? = null,
                        onSaved: (Uri) -> Unit = {}): Uri {
        val (target, slot, sidecarKeys) = synchronized(reservations) {
            // MediaStore restricts placing arbitrary document sidecars beside media in Movies/Music.
            val withDocumentSidecar = tree == null && sidecars.any {
                it.format == SidecarFormat.Lyrics || it.format == SidecarFormat.DanmakuXml || it.format == SidecarFormat.DanmakuAss
            }
            val target = resolveDestination(mime, destination, x, tree, collectionDirectory, withDocumentSidecar)
            val occupied = occupiedNames(target)
            val occupiedSidecars = if (sidecars.isNotEmpty() && target.parent == null) {
                runCatching { occupiedNames(target.copy(collection = sidecarCollection)) }.getOrDefault(occupied)
            } else occupied
            var suffix = 0
            var name = requested
            while (name in occupied || sidecars.any { it.format.filename(name) in occupiedSidecars }) {
                name = FileNaming.candidate(requested, ++suffix)
            }
            val slot = reserve(target, name, mime)
            val keys = sidecars.map { target.location to it.format.filename(name) }
            reservations.addAll(keys)
            Triple(target, slot, keys)
        }
        try {
            val uri = write(slot) { uri ->
                resolver.openOutputStream(uri, "w")?.use { copyMediaFile(file, it, onProgress) }
                    ?: throw IOException("无法写入目录")
            }
            // The main URI is now permanent. Record it outside write's rollback boundary
            // and before any optional sidecar I/O can fail or suspend.
            onSaved(uri)
            for ((sidecar, key) in sidecars.zip(sidecarKeys)) saveSidecar(target, uri, sidecar, key)
            return uri
        } finally {
            if (sidecarKeys.isNotEmpty()) synchronized(reservations) { reservations.removeAll(sidecarKeys) }
        }
    }

    private suspend fun saveSidecar(target: Destination, media: Uri, sidecar: MediaSidecar, held: Pair<String, String>) {
        try {
            currentCoroutineContext().ensureActive()
            val name = sidecar.format.filename(displayName(media) ?: return)
            val directory = target.copy(collection = sidecarCollection)
            val mime = when (sidecar.format) {
                SidecarFormat.DanmakuXml, SidecarFormat.DanmakuAss ->
                    MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.')) ?: sidecar.format.mime
                else -> sidecar.format.mime
            }
            val slot = synchronized(reservations) {
                if (name in occupiedNames(directory, except = held)) return
                reserve(directory, name, mime)
            }
            write(slot, releaseReservation = slot.key != held) { uri ->
                if (displayName(uri) != name) throw IOException("无法保留配套文件名")
                resolver.openOutputStream(uri, "w")?.use { it.write(sidecar.bytes) }
                    ?: throw IOException("无法写入目录")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A missing or unwritable sidecar must not fail the published media.
        }
    }

    private val sidecarCollection: Uri get() = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    private suspend fun write(slot: Reservation, releaseReservation: Boolean = true, writer: suspend (Uri) -> Unit): Uri {
        try {
            writer(slot.uri)
            currentCoroutineContext().ensureActive()
            if (slot.pending) {
                val published = resolver.update(slot.uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                if (published < 1) throw IOException("无法保存媒体")
            }
            return slot.uri
        } catch (e: Exception) {
            runCatching {
                if (slot.pending) resolver.delete(slot.uri, null, null)
                else DocumentFile.fromSingleUri(context, slot.uri)?.delete()
            }
            throw e
        } finally {
            if (releaseReservation) synchronized(reservations) { reservations.remove(slot.key) }
        }
    }

    private fun resolveDestination(mime: String, destination: XDestination?, x: XContent?, tree: String?,
                                   collectionDirectory: String?, withDocumentSidecar: Boolean): Destination {
        val folder = when {
            withDocumentSidecar -> Environment.DIRECTORY_DOWNLOADS
            mime.startsWith("audio/") -> Environment.DIRECTORY_MUSIC
            mime.startsWith("video/") -> Environment.DIRECTORY_MOVIES
            mime.startsWith("image/") -> Environment.DIRECTORY_PICTURES
            else -> Environment.DIRECTORY_DOWNLOADS
        }
        val postFolder = if (destination?.grouped == true && x != null) Links.safeName(x.handle + "-" + x.postId) else null
        val group = if (destination == null && x == null) collectionDirectory?.let(FileNaming::safeDirectoryName) else null
        val collection = when {
            postFolder != null || folder == Environment.DIRECTORY_DOWNLOADS -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
            folder == Environment.DIRECTORY_MUSIC -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            folder == Environment.DIRECTORY_PICTURES -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val directory = when {
            postFolder != null -> "${Environment.DIRECTORY_DOWNLOADS}/BiliDownload/$postFolder"
            group != null -> "$folder/BiliDownload/$group"
            else -> "$folder/BiliDownload"
        }
        val parent = tree?.let {
            val root = DocumentFile.fromTreeUri(context, it.toUri()) ?: throw IOException("目录不可用")
            val child = if (destination != null) postFolder ?: folder else group
            if (child == null) root else {
                (root.findFile(child) ?: root.createDirectory(child))?.takeIf { it.isDirectory }
                    ?: throw IOException("无法创建子目录")
            }
        }
        return Destination(parent, directory, collection)
    }

    private fun occupiedNames(target: Destination, except: Pair<String, String>? = null): Set<String> {
        val names = reservations.asSequence().filter { it.first == target.location && it != except }
            .mapTo(mutableSetOf()) { it.second }
        if (target.parent != null) target.parent.listFiles().mapNotNullTo(names) { it.name }
        else resolver.query(target.collection, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ?", arrayOf("${target.directory}/"), null)?.use { cursor ->
            while (cursor.moveToNext()) names += cursor.getString(0)
        }
        return names
    }

    private fun reserve(target: Destination, name: String, mime: String): Reservation {
        val uri = if (target.parent != null) target.parent.createFile(mime, name)?.uri else
            resolver.insert(target.collection, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, target.directory)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            })
        if (uri == null) throw IOException("无法创建输出文件")
        val key = target.location to name
        reservations += key
        return Reservation(uri, target.parent == null, key)
    }
}
