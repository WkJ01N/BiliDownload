package io.github.bilidownload

import android.content.Context
import android.os.ParcelFileDescriptor
import com.kyant.taglib.Picture
import com.kyant.taglib.TagLib
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.TimeUnit

class AudioProcessor(context: Context) {
    private val executable = File(context.applicationInfo.nativeLibraryDir, "libaudio-ffmpeg.so")
    private val cacheDirectory = context.cacheDir.toPath()

    fun requireInstalled() {
        if (!executable.isFile) throw BiliException("当前安装包缺少媒体转换组件，请重新安装 BiliDownload。")
    }

    fun requireGif() = requireInstalled()

    internal suspend fun requireLocalTools(format: LocalAudioFormat, replayGain: Boolean) {
        if (format != LocalAudioFormat.Original &&
            (!supports("-encoders", format.encoder) || !supports("-muxers", format.muxer))
        ) throw BiliException("此格式需要完整版 FFmpeg，请更新应用的音频组件或选择原格式。", BiliErrorKind.AudioComponent)
        if (replayGain && (!supports("-filters", "loudnorm") || !supports("-muxers", "null")))
            throw BiliException("音量均衡测算需要完整版 FFmpeg，请更新应用的音频组件或关闭此选项。", BiliErrorKind.AudioComponent)
    }

    internal suspend fun transcodeLocal(source: File, output: File, format: LocalAudioFormat) =
        process(listOf(source), output, format.muxer, format.ffmpegOptions())

    internal suspend fun replayGain(source: File): LocalReplayGain? =
        commandOutput(listOf("-hide_banner", "-nostdin", "-loglevel", "info", "-nostats", "-protocol_whitelist", "file",
            "-i", source.absolutePath, "-map", "0:a:0", "-vn", "-sn", "-dn", "-af", LocalReplayGain.FILTER, "-f", "null", "-"))
            ?.let(LocalReplayGain::parse)

    private suspend fun supports(option: String, name: String): Boolean {
        if (!executable.isFile) return false
        val output = commandOutput(listOf("-hide_banner", option)) ?: return false
        return Regex("(?m)^\\s*\\S+\\s+" + Regex.escape(name) + "(?:\\s|$)").containsMatchIn(output)
    }

    suspend fun convert(files: List<File>, out: File, selection: AudioOutput) {
        val muxer = when (selection.extension) {
            ".m4a" -> "mp4"
            ".mp3" -> "mp3"
            ".opus" -> "opus"
            ".flac" -> "flac"
            else -> throw BiliException("不支持此音频输出格式。")
        }
        val convert = selection.mp3Kbps > 0
        val args = mutableListOf("-map", "0:a:0", "-vn", "-c:a", if (convert) "libmp3lame" else "copy")
        if (convert) args += listOf("-b:a", "${selection.mp3Kbps}k", "-ac", if (selection.track.channels == 1) "1" else "2")
        process(files, out, muxer, args)
    }

    suspend fun convertGif(source: File, output: File) {
        process(listOf(source), output, "gif", listOf("-an", "-sn", "-dn", "-filter_complex",
            "[0:v:0]fps=15,scale='min(480,iw)':-2:flags=lanczos,split[frames][colors];[colors]palettegen[palette];[frames][palette]paletteuse",
            "-loop", "0"))
    }

    suspend fun muxVideo(video: File, audio: File, output: File) {
        process(listOf(video), output, "mp4", listOf("-map", "0:v:0", "-map", "1:a:0", "-c", "copy", "-sn", "-dn"), audio)
    }

    private suspend fun process(files: List<File>, out: File, muxer: String, options: List<String>,
                                audio: File? = null) = withContext(Dispatchers.IO) {
        requireInstalled()
        require(files.isNotEmpty())
        val work = Files.createTempDirectory(cacheDirectory, "convert-").toFile()
        try {
            val command = mutableListOf(executable.path, "-nostdin", "-hide_banner", "-loglevel", "error",
                "-y", "-protocol_whitelist", "file")
            if (files.size == 1) {
                command += listOf("-i", files.single().absolutePath)
            } else {
                val playlist = File(work, "segments.txt")
                playlist.writeText(files.joinToString("\n") { file ->
                    val path = file.absolutePath
                    require('\n' !in path && '\r' !in path)
                    "file '${path.replace("'", "'\\''")}'"
                })
                command += listOf("-f", "concat", "-safe", "0", "-i", playlist.absolutePath)
            }
            if (audio != null) command += listOf("-protocol_whitelist", "file", "-i", audio.absolutePath)
            val staged = File(work, "converted")
            command += options
            command += listOf("-f", muxer, staged.absolutePath)
            if (run(command, work, File("/dev/null")) != 0 || staged.length() == 0L)
                throw BiliException("格式转换失败，请检查源文件后重试。")
            Files.move(staged.toPath(), out.toPath(), REPLACE_EXISTING)
        } finally {
            work.deleteRecursively()
        }
    }

    private suspend fun commandOutput(args: List<String>): String? = withContext(Dispatchers.IO) {
        val work = Files.createTempDirectory(cacheDirectory, "audio-command-").toFile()
        try {
            val log = File(work, "ffmpeg.log")
            if (run(listOf(executable.path) + args, work, log, limitBytes = 4 * 1024 * 1024) == 0) log.readText()
            else null
        } finally {
            work.deleteRecursively()
        }
    }

    private suspend fun run(command: List<String>, work: File, output: File, limitBytes: Long? = null): Int {
        val coroutine = kotlinx.coroutines.currentCoroutineContext()
        coroutine.ensureActive()
        val process = try {
            ProcessBuilder(command).directory(work).redirectErrorStream(true).redirectOutput(output).start()
        } catch (_: IOException) {
            throw BiliException("无法启动媒体转换组件。", BiliErrorKind.AudioComponent)
        }
        try {
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                coroutine.ensureActive()
                if (limitBytes != null && output.length() > limitBytes) return -1
            }
            coroutine.ensureActive()
            return if (limitBytes != null && output.length() > limitBytes) -1 else process.exitValue()
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor(2, TimeUnit.SECONDS)
            }
        }
    }
}

object AudioTags {
    internal const val LOCAL_COVER_LIMIT = 8 * 1024 * 1024

    internal fun readLocal(descriptor: ParcelFileDescriptor): LocalAudioTags {
        val metadata = TagLib.getMetadata(descriptor.dup().detachFd(), true)
            ?: throw BiliException("无法读取音频标签，请检查文件格式。")
        val cover = (metadata.pictures.firstOrNull { it.pictureType.equals("Front Cover", ignoreCase = true) }
            ?: metadata.pictures.firstOrNull())?.data?.takeIf { it.size <= LOCAL_COVER_LIMIT }
        return LocalAudioTags.from(metadata.propertyMap, cover)
    }

    internal fun writeLocal(file: File, tags: LocalAudioTags, replacementCover: ByteArray? = null) {
        val properties = localMetadata(file, withPictures = false)?.propertyMap
            ?: throw BiliException("无法读取音频标签，请检查文件格式。")
        tags.applyTo(properties)
        saveLocalProperties(file, properties)
        if (replacementCover != null) {
            val mime = AudioSniff.imageMime(replacementCover)?.takeIf { it == "image/jpeg" || it == "image/png" }
                ?: throw BiliException("请选择 JPG 或 PNG 封面。")
            if (replacementCover.size > LOCAL_COVER_LIMIT) throw BiliException("封面不能超过 8 MB。")
            val existing = localMetadata(file, withPictures = true)?.pictures.orEmpty()
            val otherPictures = if (file.extension.equals("m4a", ignoreCase = true)) {
                existing.drop(1)
            } else {
                existing.filterNot { it.pictureType.equals("Front Cover", ignoreCase = true) }
            }
            val pictures = listOf(Picture(replacementCover, "", "Front Cover", mime)) + otherPictures
            saveLocalPictures(file, pictures.toTypedArray())
        }
    }

    internal fun copyLocal(source: File, target: File) {
        val metadata = localMetadata(source, withPictures = true) ?: return
        if (metadata.propertyMap.isNotEmpty()) {
            val properties = localMetadata(target, withPictures = false)?.propertyMap ?: hashMapOf()
            properties.putAll(metadata.propertyMap)
            saveLocalProperties(target, properties)
        }
        if (metadata.pictures.isNotEmpty()) saveLocalPictures(target, metadata.pictures)
    }

    internal fun writeReplayGain(file: File, result: LocalReplayGain) {
        val properties = localMetadata(file, withPictures = false)?.propertyMap
            ?: throw BiliException("无法读取音频标签，请检查文件格式。")
        val tags = result.tags()
        properties.putAll(tags)
        saveLocalProperties(file, properties)
        val stored = localMetadata(file, withPictures = false)?.propertyMap
        if (tags.any { (key, value) -> stored?.get(key)?.contentEquals(value) != true })
            throw BiliException("此音频格式无法写入音量均衡信息。")
    }

    private fun localMetadata(file: File, withPictures: Boolean) =
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            TagLib.getMetadata(fd.dup().detachFd(), withPictures)
        }

    private fun saveLocalProperties(file: File, properties: HashMap<String, Array<String>>) {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE).use { fd ->
            if (!TagLib.savePropertyMap(fd.dup().detachFd(), properties)) throw BiliException("无法写入音频标签。")
        }
    }

    private fun saveLocalPictures(file: File, pictures: Array<Picture>) {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE).use { fd ->
            if (!TagLib.savePictures(fd.dup().detachFd(), pictures)) throw BiliException("无法写入封面。")
        }
        val saved = localMetadata(file, withPictures = true)?.pictures.orEmpty()
        if (pictures.any { original -> saved.none { it.data.contentEquals(original.data) } })
            throw BiliException("此音频格式无法保存封面。")
    }

    suspend fun writeLyrics(file: File, lyrics: String) = withContext(Dispatchers.IO) {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE).use { fd ->
            val props = TagLib.getMetadata(fd.dup().detachFd(), false)?.propertyMap
                ?: throw BiliException("无法读取音频标签。")
            props["LYRICS"] = arrayOf(lyrics)
            if (!TagLib.savePropertyMap(fd.dup().detachFd(), props)) throw BiliException("无法写入歌词标签。")
        }
    }

    suspend fun write(file: File, tags: MusicTags, coverBytes: ByteArray? = null) = withContext(Dispatchers.IO) {
        val cover = if (coverBytes != null && coverBytes.size > 8) {
            coverBytes
        } else {
            val url = tags.cover.replaceFirst("http://", "https://")
            if (url.startsWith("https://")) try {
                val conn = BiliApplication.networkSettings.current.openConnection(URI(url))
                try {
                    conn.connectTimeout = 4000; conn.readTimeout = 4000
                    conn.inputStream.use { input ->
                        val bytes = ByteArrayOutputStream(); val buffer = ByteArray(8192)
                        while (true) {
                            ensureActive(); val count = input.read(buffer); if (count < 0) break
                            if (bytes.size() + count > 6 * 1024 * 1024) return@use null
                            bytes.write(buffer, 0, count)
                        }
                        bytes.toByteArray()
                    }
                } finally { conn.disconnect() }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { null } else null
        }
        ensureActive()
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE).use { fd ->
            val props = TagLib.getMetadata(fd.dup().detachFd(),false)?.propertyMap ?: hashMapOf()
            if(tags.title.isNotBlank()) props["TITLE"] = arrayOf(tags.title)
            if(tags.artist.isNotBlank()) props["ARTIST"] = arrayOf(tags.artist)
            if(tags.album.isNotBlank()) props["ALBUM"] = arrayOf(tags.album)
            if(!TagLib.savePropertyMap(fd.dup().detachFd(),props)) throw BiliException("无法写入音频标签。")
            if(cover != null && cover.size > 8) {
                val type = when { cover[0] == 0xff.toByte() && cover[1] == 0xd8.toByte() -> "image/jpeg"
                    cover[0] == 0x89.toByte() && cover[1] == 0x50.toByte() -> "image/png"; else -> null }
                if(type != null) TagLib.savePictures(fd.dup().detachFd(), arrayOf(Picture(cover,"","Front Cover",type)))
            }
        }
    }
}
