package io.github.bilidownload

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Offline local-audio unlock flow (design §3.5): pick `.ncm` / QMC / KWM / XM files with SAF,
 * decode them to plain audio, write tags when possible and publish the result through
 * [MediaPublisher] (so it lands in the configured directory or `Music/BiliDownload`).
 */
class LocalAudioUnlock(private val context: Context) {
    data class Outcome(val unlocked: Int, val failures: List<String>, val exported: List<Uri>)

    suspend fun unlock(
        uris: List<Uri>,
        onProgress: (index: Int, total: Int, name: String) -> Unit = { _, _, _ -> }
    ): Outcome = withContext(Dispatchers.IO) {
        val work = File(context.cacheDir, "unlock-" + System.currentTimeMillis())
        work.mkdirs()
        val failures = mutableListOf<String>()
        val exported = mutableListOf<Uri>()
        var unlocked = 0
        try {
            uris.forEachIndexed { index, uri ->
                currentCoroutineContext().ensureActive()
                val name = displayName(uri)
                onProgress(index, uris.size, name)
                try {
                    exported += unlockOne(uri, name, work)
                    unlocked++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: BiliException) {
                    failures += name + "：" + (e.message ?: "解锁失败")
                } catch (e: Exception) {
                    failures += name + "：" + (e.message ?: "解锁失败")
                }
            }
        } finally {
            work.deleteRecursively()
        }
        onProgress(uris.size, uris.size, "")
        Outcome(unlocked, failures, exported)
    }

    private suspend fun unlockOne(uri: Uri, name: String, work: File): Uri {
        if (EncryptedAudio.isUnsupported(name)) throw BiliException(EncryptedAudio.unsupportedMessage(name))
        val safeName = Links.safeName(name.substringBeforeLast('.', name)).ifBlank { "audio" }
        val input = File(work, safeName + ".src")
        context.contentResolver.openInputStream(uri)?.use { stream ->
            input.outputStream().use { output -> stream.copyTo(output, 64 * 1024) }
        } ?: throw IOException("无法读取文件")
        if (input.length() == 0L) throw BiliException("无法读取文件")
        val (output, meta) = EncryptedAudio.decodeToFile(input, name, work, safeName)
        input.delete()
        val title = meta.tags.title.ifBlank { name.substringBeforeLast('.', name) }.ifBlank { "audio" }
        val tags = MusicTags(title = title, artist = meta.tags.artist, album = meta.tags.album)
        runCatching { AudioTags.write(output, tags, meta.cover) }
        val publishName = Links.safeName(title).ifBlank { "audio" } + meta.extension
        return MediaPublisher(context).publish(
            output,
            publishName,
            EncryptedAudio.mime(meta.extension),
            null,
            null
        )
    }

    private fun displayName(uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment ?: "audio"
}
