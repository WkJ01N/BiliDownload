package io.github.bilidownload

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** Copy with bounded memory and allow cancellation between large I/O requests. */
internal suspend fun copyMediaFile(file: File, output: OutputStream) {
    val coroutine = currentCoroutineContext()
    file.inputStream().use { input ->
        val buffer = ByteArray(512 * 1024)
        while (true) {
            coroutine.ensureActive()
            val size = input.read(buffer)
            if (size < 0) break
            output.write(buffer, 0, size)
        }
    }
}

internal enum class SidecarFormat(val extension: String, val mime: String) {
    Lyrics(".lrc", "application/lrc"),
    Subtitles(".srt", "application/x-subrip");

    fun filename(media: String): String = media.substringBeforeLast('.') + extension
}

internal data class MediaSidecar(val format: SidecarFormat, val text: String)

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
                        sidecar: MediaSidecar? = null, collectionDirectory: String? = null,
                        onSaved: (Uri) -> Unit = {}): Uri {
        val (target, slot, sidecarKey) = synchronized(reservations) {
            val target = resolveDestination(mime, destination, x, tree, collectionDirectory)
            val occupied = occupiedNames(target)
            val sidecars = if (sidecar != null && target.parent == null) {
                runCatching { occupiedNames(target.copy(collection = sidecarCollection)) }.getOrDefault(occupied)
            } else occupied
            var suffix = 0
            var name = requested
            while (name in occupied || (sidecar != null && sidecar.format.filename(name) in sidecars)) {
                name = FileNaming.candidate(requested, ++suffix)
            }
            val slot = reserve(target, name, mime)
            val sidecarKey = sidecar?.let { target.location to it.format.filename(name) }
            if (sidecarKey != null) reservations += sidecarKey
            Triple(target, slot, sidecarKey)
        }
        try {
            val uri = write(slot) { uri ->
                resolver.openOutputStream(uri, "w")?.use { copyMediaFile(file, it) }
                    ?: throw IOException("无法写入目录")
            }
            try {
                if (sidecar != null && sidecarKey != null) saveSidecar(target, uri, sidecar, sidecarKey)
            } finally {
                // The main file is already published, including when a sidecar is canceled.
                onSaved(uri)
            }
            return uri
        } finally {
            if (sidecarKey != null) synchronized(reservations) { reservations.remove(sidecarKey) }
        }
    }

    private suspend fun saveSidecar(target: Destination, media: Uri, sidecar: MediaSidecar, held: Pair<String, String>) {
        try {
            currentCoroutineContext().ensureActive()
            val name = sidecar.format.filename(displayName(media) ?: return)
            val directory = target.copy(collection = sidecarCollection)
            val slot = synchronized(reservations) {
                if (name in occupiedNames(directory, except = held)) return
                reserve(directory, name, sidecar.format.mime)
            }
            write(slot, releaseReservation = slot.key != held) { uri ->
                if (displayName(uri) != name) throw IOException("无法保留配套文件名")
                resolver.openOutputStream(uri, "w")?.use { it.write(sidecar.text.toByteArray(Charsets.UTF_8)) }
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
                                   collectionDirectory: String?): Destination {
        val folder = when {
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
            val root = DocumentFile.fromTreeUri(context, Uri.parse(it)) ?: throw IOException("目录不可用")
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
