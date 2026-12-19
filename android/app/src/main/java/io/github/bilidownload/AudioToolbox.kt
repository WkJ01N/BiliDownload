package io.github.bilidownload

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

internal data class AudioFileSnapshot(val length: Long, val lastModified: Long?) {
    fun requireUnchanged(current: AudioFileSnapshot) {
        if (current != this) throw BiliException("文件已发生变化，请重新打开后再编辑。")
    }
}

internal data class LocalAudioTagEdit(val tags: LocalAudioTags, val snapshot: AudioFileSnapshot)

// Decoded files are still private staging files. Keep an untouched fallback for unsupported tag formats.
internal suspend fun tagDecodedCopy(file: File, edit: suspend (File) -> Unit): Boolean {
    currentCoroutineContext().ensureActive()
    val copy = try {
        File.createTempFile("tags-", "." + file.extension, file.parentFile)
    } catch (_: IOException) {
        return false
    }
    try {
        copy.outputStream().use { copyMediaFile(file, it) }
        edit(copy)
        currentCoroutineContext().ensureActive()
        if (copy.length() == 0L) return false
        moveDecodedAudio(copy.toPath(), file.toPath())
        return true
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        return false
    } finally {
        copy.delete()
    }
}

// Some providers only commit changes when the last write descriptor closes.
private fun verifyAudioDocument(expected: File, read: () -> InputStream) {
    expected.inputStream().use { source ->
        DataInputStream(read()).use { saved ->
            val chunk = ByteArray(64 * 1024)
            val actual = ByteArray(chunk.size)
            while (true) {
                val count = source.read(chunk)
                if (count < 0) break
                saved.readFully(actual, 0, count)
                if ((0 until count).any { chunk[it] != actual[it] }) throw IOException("音频回读内容不一致。")
            }
            if (saved.read() != -1) throw IOException("音频回读长度不一致。")
        }
    }
}

internal suspend fun saveAudioTagDocument(
    filesDir: File,
    extension: String,
    snapshot: AudioFileSnapshot,
    prepare: suspend (original: File, edited: File) -> Unit,
    write: suspend (source: File, beforeWrite: (AudioFileSnapshot) -> Unit) -> Unit,
    read: () -> InputStream,
) {
    if (snapshot.length < 0) throw BiliException("此文件位置不支持安全地写入音频标签。")
    // Reserve a durable location before changing the document. A full disk must not
    // force a move out of an evictable cache after a failed restore.
    val recovery = Files.createDirectories(File(filesDir, "audio-tag-recovery").toPath())
    val work = Files.createTempDirectory(recovery, "tag-").toFile()
    val original = File(work, "original.$extension")
    val edited = File(work, "edited.$extension")
    var keepOriginal = false
    try {
        prepare(original, edited)
        snapshot.requireUnchanged(snapshot.copy(length = original.length()))
        if (edited.length() == 0L) throw BiliException("未能生成完整音频文件。")
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            try {
                write(edited) { current ->
                    snapshot.requireUnchanged(current)
                    keepOriginal = true
                }
                verifyAudioDocument(edited, read)
                keepOriginal = false
            } catch (failure: Exception) {
                // A stale snapshot or rejected descriptor must never trigger a write.
                if (!keepOriginal) throw failure
                try {
                    write(original) { }
                    verifyAudioDocument(original, read)
                    keepOriginal = false
                } catch (restore: Exception) {
                    throw BiliException("标签写入失败，无法确认原件已恢复。原件备份保存在 ${original.absolutePath}。").apply {
                        addSuppressed(failure)
                        addSuppressed(restore)
                    }
                }
                throw BiliException("标签写入失败，已恢复原文件。")
            }
        }
    } finally {
        edited.delete()
        if (!keepOriginal) original.delete()
        work.delete() // Only removes an empty directory.
    }
}

internal class AudioToolbox(private val context: Context) {
    private val resolver = context.contentResolver
    private val processor = AudioProcessor(context)

    suspend fun process(
        uris: List<Uri>,
        unlock: Boolean,
        format: LocalAudioFormat,
        replayGain: Boolean,
        onProgress: (index: Int, total: Int, name: String) -> Unit = { _, _, _ -> },
    ): LocalAudioUnlock.Outcome = withContext(Dispatchers.IO) {
        require(unlock || format != LocalAudioFormat.Original)
        if (uris.isEmpty()) return@withContext LocalAudioUnlock.Outcome(0, emptyList(), emptyList())
        processor.requireLocalTools(format, replayGain)
        val publisher = MediaPublisher(context)
        val failures = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val exported = mutableListOf<Uri>()
        for ((index, uri) in uris.withIndex()) {
            ensureActive()
            val name = displayName(uri)
            onProgress(index, uris.size, name)
            val work = Files.createTempDirectory(context.cacheDir.toPath(), "audio-toolbox-").toFile()
            try {
                val extension = EncryptedAudio.extensionOf(name).orEmpty()
                if (!unlock && extension !in PLAIN_AUDIO) throw BiliException("请选择普通音频文件。")
                if (unlock && EncryptedAudio.isUnsupported(name)) throw BiliException(EncryptedAudio.unsupportedMessage(name))
                val source = File(work, "source" + if (extension in PLAIN_AUDIO) ".$extension" else ".tmp")
                stageSource(uri, source, name.takeIf { unlock })
                val sourceTitle = name.substringBeforeLast('.', name).ifBlank { "audio" }
                var title = sourceTitle
                val plain = if (unlock) {
                    val coroutine = currentCoroutineContext()
                    val (file, meta) = EncryptedAudio.decodeToFile(source, name, work, "unlocked") { coroutine.ensureActive() }
                    source.delete()
                    title = meta.tags.title.ifBlank { sourceTitle }
                    val tagged = tagDecodedCopy(file) { copy ->
                        AudioTags.write(copy, MusicTags(title, meta.tags.artist, meta.tags.album), meta.cover)
                    }
                    if (!tagged) warnings += name + "：未能写入音频标签，已保留原始音频。"
                    file
                } else source
                var output = plain
                if (format != LocalAudioFormat.Original) {
                    output = File(work, "converted" + format.extension)
                    processor.transcodeLocal(plain, output, format)
                    AudioTags.copyLocal(plain, output)
                }
                if (replayGain) {
                    val tagged = File(work, "gain." + output.extension)
                    try {
                        val result = processor.replayGain(output) ?: throw BiliException("未获得有效的响度测量。")
                        tagged.outputStream().use { copyMediaFile(output, it) }
                        AudioTags.writeReplayGain(tagged, result)
                        output = tagged
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        warnings += name + "：未写入音量均衡信息。"
                    }
                }
                val outputExtension = "." + output.extension
                val publishedName = if (unlock) Links.safeName(title).ifBlank { "audio" } + outputExtension
                    else FileNaming.normalize(title, outputExtension)
                exported += publisher.publish(output, publishedName, EncryptedAudio.mime(outputExtension), null, null)
            } catch (error: CancellationException) {
                throw error
            } catch (error: BiliException) {
                failures += name + "：" + error.message
            } catch (_: Exception) {
                failures += name + "：" + if (unlock) "解锁失败，请检查文件和输出目录。" else "转码失败，请检查文件和输出目录。"
            } finally {
                work.deleteRecursively()
            }
        }
        onProgress(uris.size, uris.size, "")
        LocalAudioUnlock.Outcome(exported.size, failures, exported, warnings)
    }

    suspend fun readTags(uri: Uri): LocalAudioTagEdit = withContext(Dispatchers.IO) {
        resolver.openFileDescriptor(uri, "r")?.use { descriptor ->
            val initial = fileSnapshot(uri, descriptor)
            val tags = AudioTags.readLocal(descriptor)
            initial.requireUnchanged(fileSnapshot(uri, descriptor))
            LocalAudioTagEdit(tags, initial)
        } ?: throw BiliException("无法读取音频标签。")
    }

    suspend fun saveTags(uri: Uri, tags: LocalAudioTags, snapshot: AudioFileSnapshot, coverUri: Uri? = null) = withContext(Dispatchers.IO) {
        val name = displayName(uri)
        val extension = EncryptedAudio.extensionOf(name).orEmpty().takeIf { it in PLAIN_AUDIO }
            ?: throw BiliException("请选择普通音频文件。")
        resolver.openFileDescriptor(uri, "r")?.use { snapshot.requireUnchanged(fileSnapshot(uri, it)) }
            ?: throw BiliException("无法读取音频文件。")
        val cover = coverUri?.let { readCover(it) }
        saveAudioTagDocument(context.filesDir, extension, snapshot,
            prepare = { original, edited ->
                stageSource(uri, original, sync = true)
                edited.outputStream().use { copyMediaFile(original, it) }
                AudioTags.writeLocal(edited, tags, cover)
            },
            write = { source, beforeWrite -> writeDocument(uri, source, beforeWrite) },
            read = { resolver.openInputStream(uri) ?: throw IOException("无法回读音频文件。") },
        )
    }

    private fun fileSnapshot(uri: Uri, descriptor: ParcelFileDescriptor): AudioFileSnapshot {
        val fileModified = runCatching { Os.fstat(descriptor.fileDescriptor) }.getOrNull()
            ?.takeIf { OsConstants.S_ISREG(it.st_mode) }?.st_mtim
            ?.let { it.tv_sec * 1_000L + it.tv_nsec / 1_000_000L }
        val lastModified = fileModified ?: runCatching {
            resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
            }
        }.getOrNull()?.takeIf { it > 0L }
        return AudioFileSnapshot(descriptor.statSize, lastModified)
    }

    private suspend fun writeDocument(uri: Uri, source: File, beforeWrite: (AudioFileSnapshot) -> Unit) {
        val descriptor = resolver.openFileDescriptor(uri, "rw") ?: throw BiliException("音频文件无法写入。")
        descriptor.use { fd ->
            ParcelFileDescriptor.AutoCloseOutputStream(fd.dup()).use { stream ->
                val channel = stream.channel
                channel.position(0)
                beforeWrite(fileSnapshot(uri, fd))
                copyMediaFile(source, stream)
                channel.truncate(source.length())
                stream.fd.sync()
            }
        }
    }

    private suspend fun stageSource(uri: Uri, file: File, checkedName: String? = null, sync: Boolean = false) {
        val coroutine = currentCoroutineContext()
        resolver.openInputStream(uri)?.use { source ->
            val buffer = ByteArray(64 * 1024)
            var count = 0
            while (count < 16) {
                coroutine.ensureActive()
                val read = source.read(buffer, count, 16 - count)
                if (read <= 0) break
                count += read
            }
            if (count == 0) throw BiliException("无法读取音频文件。")
            if (checkedName != null && !EncryptedAudio.canDecode(checkedName, buffer.copyOf(count)))
                throw BiliException(EncryptedAudio.UNSUPPORTED)
            file.outputStream().use { target ->
                while (count > 0) {
                    coroutine.ensureActive()
                    target.write(buffer, 0, count)
                    count = source.read(buffer)
                }
                if (sync) target.fd.sync()
            }
        } ?: throw IOException("无法读取音频文件。")
    }

    private suspend fun readCover(uri: Uri): ByteArray {
        val coroutine = currentCoroutineContext()
        val data = resolver.openInputStream(uri)?.use { source ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                coroutine.ensureActive()
                val count = source.read(buffer)
                if (count < 0) break
                if (count > AudioTags.LOCAL_COVER_LIMIT - output.size()) throw BiliException("封面不能超过 8 MB。")
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        } ?: throw IOException("无法读取封面。")
        if (AudioSniff.imageMime(data) !in setOf("image/jpeg", "image/png"))
            throw BiliException("请选择 JPG 或 PNG 封面。")
        return data
    }

    private fun displayName(uri: Uri): String = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment ?: "audio"

    companion object {
        private val PLAIN_AUDIO = setOf("mp3", "flac", "m4a", "wav", "ogg", "opus", "aac", "mp4", "wma", "ape", "dff")
    }
}
