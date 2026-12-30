package io.github.bilidownload

import android.content.Context
import android.os.ParcelFileDescriptor
import com.kyant.taglib.Picture
import com.kyant.taglib.TagLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.TimeUnit

internal class FfmpegProgressParser(private val onProgress: (Float) -> Unit) {
    private var durationSeconds = 0.0
    private var lastFraction = 0f

    fun onLine(line: String) {
        val trimmed = line.trimStart()
        if (durationSeconds <= 0.0 && trimmed.startsWith("Duration:")) {
            val comma = trimmed.indexOf(',')
            if (comma > "Duration:".length) {
                parseClockSeconds(trimmed.substring("Duration:".length, comma))?.let {
                    durationSeconds = it
                }
            }
            return
        }
        if (trimmed == "progress=end") {
            if (lastFraction < 1f) {
                lastFraction = 1f
                onProgress(1f)
            }
            return
        }
        val duration = durationSeconds
        if (duration <= 0.0) return
        val elapsedSeconds = when {
            trimmed.startsWith("out_time_us=") ->
                trimmed.substring("out_time_us=".length).trim().toLongOrNull()?.takeIf { it >= 0L }?.let { it / 1_000_000.0 }
            trimmed.startsWith("out_time=") ->
                parseClockSeconds(trimmed.substring("out_time=".length))
            else -> TIME_STAT.find(trimmed)?.groupValues?.getOrNull(1)?.let(::parseClockSeconds)
        } ?: return
        val fraction = (elapsedSeconds / duration).toFloat().coerceIn(0f, 1f)
        if (fraction > lastFraction) {
            lastFraction = fraction
            onProgress(fraction)
        }
    }

    companion object {
        private val CLOCK = Regex("""^(\d+):(\d{2}):(\d{2}(?:\.\d+)?)$""")
        private val TIME_STAT = Regex("""\btime=(\d+:\d{2}:\d{2}(?:\.\d+)?)""")

        internal fun parseClockSeconds(raw: String): Double? {
            val match = CLOCK.matchEntire(raw.trim()) ?: return null
            val hours = match.groupValues[1].toLongOrNull() ?: return null
            val minutes = match.groupValues[2].toIntOrNull() ?: return null
            val seconds = match.groupValues[3].toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
            val total = hours * 3600.0 + minutes * 60.0 + seconds
            return total.takeIf { it > 0.0 }
        }
    }
}

internal fun mkvDanmakuArguments(mp4: File, ass: File, output: File): List<String> = listOf(
    "-hide_banner", "-nostdin", "-loglevel", "error", "-y",
    "-protocol_whitelist", "file", "-i", mp4.absolutePath,
    "-protocol_whitelist", "file", "-i", ass.absolutePath,
    "-map", "0:v:0", "-map", "0:a?", "-map", "1:s:0", "-c", "copy",
    "-metadata:s:s:0", "language=chi", "-metadata:s:s:0", "title=B站弹幕",
    "-disposition:s:0", "default", "-f", "matroska", output.absolutePath,
)

class AudioProcessor(context: Context) {
    private val executable = File(context.applicationInfo.nativeLibraryDir, "libaudio-ffmpeg.so")
    private val cacheDirectory = context.cacheDir.toPath()
    private val mkvDanmakuProbe = Mutex()
    private var mkvDanmakuSupported: Boolean? = null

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

    suspend fun convert(files: List<File>, out: File, selection: AudioOutput, onProgress: ((Float) -> Unit)? = null) {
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
        process(files, out, muxer, args, onProgress = onProgress)
    }

    suspend fun convertGif(source: File, output: File, onProgress: ((Float) -> Unit)? = null) {
        process(listOf(source), output, "gif", listOf("-an", "-sn", "-dn", "-filter_complex",
            "[0:v:0]fps=15,scale='min(480,iw)':-2:flags=lanczos,split[frames][colors];[colors]palettegen[palette];[frames][palette]paletteuse",
            "-loop", "0"), onProgress = onProgress)
    }

    suspend fun convertUgoiraGif(concatFile: File, output: File, onProgress: ((Float) -> Unit)? = null) {
        convertTo(output, onProgress = onProgress) { _, staged ->
            val args = mutableListOf(
                "-nostdin", "-hide_banner", "-loglevel", if (onProgress == null) "error" else "info",
                "-y", "-protocol_whitelist", "file",
                "-f", "concat", "-safe", "0", "-i", concatFile.absolutePath,
                "-filter_complex", "split[a][b];[a]palettegen=stats_mode=diff[p];[b][p]paletteuse=dither=bayer",
                "-loop", "0",
            )
            if (onProgress != null) args += "-stats"
            args + listOf("-f", "gif", staged.absolutePath)
        }
    }

    suspend fun muxVideo(video: File, audio: File, output: File, onProgress: ((Float) -> Unit)? = null) {
        process(listOf(video), output, "mp4", listOf("-map", "0:v:0", "-map", "1:a:0", "-c", "copy", "-sn", "-dn"), audio, onProgress = onProgress)
    }

    suspend fun supportsMkvDanmaku(): Boolean = mkvDanmakuProbe.withLock {
        mkvDanmakuSupported ?: (supports("-muxers", "matroska") && supports("-demuxers", "ass"))
            .also { mkvDanmakuSupported = it }
    }

    suspend fun muxMkvWithDanmaku(mp4File: File, assFile: File, outputMkv: File, onProgress: ((Float) -> Unit)? = null) {
        convertTo(outputMkv, onProgress = onProgress) { _, staged ->
            val base = mkvDanmakuArguments(mp4File, assFile, staged)
            if (onProgress == null) base else withProgressArguments(base)
        }
    }

    private fun withProgressArguments(base: List<String>): List<String> {
        val result = base.toMutableList()
        val levelIdx = result.indexOf("-loglevel")
        if (levelIdx >= 0 && levelIdx + 1 < result.size) result[levelIdx + 1] = "info"
        val formatIdx = result.lastIndexOf("-f")
        val insertAt = if (formatIdx >= 0) formatIdx else result.size
        result.add(insertAt, "-stats")
        return result
    }

    private suspend fun process(files: List<File>, out: File, muxer: String, options: List<String>,
                                audio: File? = null, onProgress: ((Float) -> Unit)? = null) {
        require(files.isNotEmpty())
        convertTo(out, onProgress = onProgress) { work, staged ->
            val args = mutableListOf("-nostdin", "-hide_banner", "-loglevel", if (onProgress == null) "error" else "info", "-y", "-protocol_whitelist", "file")
            if (files.size == 1) {
                args += listOf("-i", files.single().absolutePath)
            } else {
                val playlist = File(work, "segments.txt")
                playlist.writeText(files.joinToString("\n") { file ->
                    val path = file.absolutePath
                    require('\n' !in path && '\r' !in path)
                    "file '${path.replace("'", "'\\''")}'"
                })
                args += listOf("-f", "concat", "-safe", "0", "-i", playlist.absolutePath)
            }
            if (audio != null) args += listOf("-protocol_whitelist", "file", "-i", audio.absolutePath)
            val progressFlags = if (onProgress != null) listOf("-stats") else emptyList()
            args + options + progressFlags + listOf("-f", muxer, staged.absolutePath)
        }
    }

    private suspend fun convertTo(
        out: File,
        onProgress: ((Float) -> Unit)? = null,
        arguments: (work: File, staged: File) -> List<String>,
    ) = withContext(Dispatchers.IO) {
        requireInstalled()
        val work = Files.createTempDirectory(cacheDirectory, "convert-").toFile()
        try {
            val staged = File(work, "converted")
            val command = listOf(executable.path) + arguments(work, staged)
            val parser = onProgress?.let { FfmpegProgressParser(it) }
            if (run(command, work, File("/dev/null"), onLine = parser?.let { p -> { line -> p.onLine(line) } }) != 0 || staged.length() == 0L)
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

    private suspend fun run(
        command: List<String>,
        work: File,
        output: File,
        limitBytes: Long? = null,
        onLine: ((String) -> Unit)? = null,
    ): Int = coroutineScope {
        val coroutine = currentCoroutineContext()
        coroutine.ensureActive()
        val builder = ProcessBuilder(command).directory(work).redirectErrorStream(true)
        if (onLine == null) builder.redirectOutput(output)
        val process = try {
            builder.start()
        } catch (_: IOException) {
            throw BiliException("无法启动媒体转换组件。", BiliErrorKind.AudioComponent)
        }
        val readerJob = if (onLine != null) {
            async(Dispatchers.IO) {
                runCatching {
                    process.inputStream.bufferedReader().use { reader ->
                        val line = StringBuilder()
                        while (true) {
                            val ch = reader.read()
                            if (ch < 0) break
                            if (ch == '\r'.code || ch == '\n'.code) {
                                if (line.isNotEmpty()) {
                                    onLine(line.toString())
                                    line.setLength(0)
                                }
                            } else if (line.length < 4096) {
                                line.append(ch.toChar())
                            }
                        }
                        if (line.isNotEmpty()) onLine(line.toString())
                    }
                }
            }
        } else null
        try {
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                coroutine.ensureActive()
                if (limitBytes != null && output.length() > limitBytes) return@coroutineScope -1
            }
            readerJob?.await()
            coroutine.ensureActive()
            if (limitBytes != null && output.length() > limitBytes) -1 else process.exitValue()
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor(2, TimeUnit.SECONDS)
            }
            readerJob?.cancel()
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

    suspend fun write(file: File, tags: MusicTags, coverBytes: ByteArray? = null) {
        writePrepared(file, tags, coverBytes?.takeIf { it.size > 8 } ?: downloadAudioCover(tags.cover))
    }

    // A null cover is final here, including after a timed-out prefetch.
    internal suspend fun writePrepared(file: File, tags: MusicTags, cover: ByteArray?) = withContext(Dispatchers.IO) {
        ensureActive()
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE).use { fd ->
            val props = TagLib.getMetadata(fd.dup().detachFd(),false)?.propertyMap ?: hashMapOf()
            if(tags.title.isNotBlank()) props["TITLE"] = arrayOf(tags.title)
            if(tags.artist.isNotBlank()) props["ARTIST"] = arrayOf(tags.artist)
            if(tags.album.isNotBlank()) props["ALBUM"] = arrayOf(tags.album)
            if(!TagLib.savePropertyMap(fd.dup().detachFd(),props)) throw BiliException("无法写入音频标签。")
            val type = cover?.let(::audioCoverMime)
            if (cover != null && type != null) {
                if (!TagLib.savePictures(fd.dup().detachFd(), arrayOf(Picture(cover, "", "Front Cover", type))))
                    throw BiliException("无法写入封面。")
            }
        }
    }
}
