package io.github.bilidownload

import java.io.File

/**
 * Result of decoding one encrypted audio file. Pure JVM value type (no `android.*`).
 *
 * [extension] always includes the leading dot and reflects the *decoded bytes*, never the source
 * container. [tags] may be empty for formats without embedded metadata (the local-unlock flow then
 * falls back to the source file name).
 */
data class DecodedAudio(
    val audio: ByteArray,
    val extension: String,
    val codec: String,
    val bitrate: Int = 0,
    val tags: MusicTags = MusicTags(""),
    val cover: ByteArray? = null,
    val coverMime: String? = null
)

/** Metadata produced by streaming decoders without holding the whole audio payload in memory. */
data class DecodedAudioMeta(
    val extension: String,
    val codec: String,
    val bitrate: Int = 0,
    val tags: MusicTags = MusicTags(""),
    val cover: ByteArray? = null,
    val coverMime: String? = null
)

/** Magic-number based audio extension/codec/MIME detection shared by all decoders. */
internal object AudioSniff {
    fun extension(data: ByteArray): String {
        if (data.size >= 3 && data[0] == 'I'.code.toByte() && data[1] == 'D'.code.toByte() && data[2] == '3'.code.toByte()) return ".mp3"
        if (data.size >= 4) {
            val head = String(data, 0, 4, Charsets.ISO_8859_1)
            when (head) {
                "fLaC" -> return ".flac"
                "OggS" -> return ".ogg"
                "RIFF" -> return ".wav"
                "MAC " -> return ".ape"
                "FRM8" -> return ".dff"
            }
            if (data.size >= 8) {
                if (String(data, 4, 4, Charsets.ISO_8859_1) == "ftyp") return ".m4a"
                if (data[0] == 0x30.toByte() && data[1] == 0x26.toByte() && data[2] == 0xB2.toByte() && data[3] == 0x75.toByte()) return ".wma"
            }
            if (data[0] == 0xFF.toByte() && (data[1].toInt() and 0xF6) == 0xF0) return ".aac"
        }
        return ".mp3"
    }

    fun isAac(data: ByteArray): Boolean = data.size >= 2 && data[0] == 0xFF.toByte() && (data[1].toInt() and 0xF6) == 0xF0

    fun codec(extension: String): String = when (extension.lowercase()) {
        ".mp3" -> "MP3"
        ".flac" -> "FLAC"
        ".m4a" -> "AAC"
        ".ogg" -> "OGG"
        ".opus" -> "Opus"
        ".wav" -> "WAV"
        ".aac" -> "AAC"
        ".wma" -> "WMA"
        ".ape" -> "APE"
        ".dff" -> "DFF"
        else -> "MP3"
    }

    fun mime(extension: String): String = when (extension.lowercase()) {
        ".mp3" -> "audio/mpeg"
        ".flac" -> "audio/flac"
        ".m4a" -> "audio/mp4"
        ".ogg", ".opus" -> "audio/ogg"
        ".wav" -> "audio/wav"
        ".aac" -> "audio/aac"
        ".wma" -> "audio/x-ms-wma"
        ".ape" -> "audio/x-ape"
        else -> "audio/mpeg"
    }

    fun imageMime(data: ByteArray): String? {
        if (data.size >= 3 && data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte() && data[2] == 0xFF.toByte()) return "image/jpeg"
        if (data.size >= 8 && data[0] == 0x89.toByte() && data[1] == 0x50.toByte() && data[2] == 0x4E.toByte() && data[3] == 0x47.toByte()) return "image/png"
        if (data.size >= 12 && data[0] == 'R'.code.toByte() && data[1] == 'I'.code.toByte() && data[2] == 'F'.code.toByte() && data[3] == 'F'.code.toByte() &&
            data[8] == 'W'.code.toByte() && data[9] == 'E'.code.toByte() && data[10] == 'B'.code.toByte() && data[11] == 'P'.code.toByte()
        ) return "image/webp"
        if (data.size >= 3 && data[0] == 'G'.code.toByte() && data[1] == 'I'.code.toByte() && data[2] == 'F'.code.toByte()) return "image/gif"
        return null
    }
}

/**
 * Detection + dispatch for all supported encrypted audio formats (research §B).
 *
 * Pure JVM: used both by the offline local-unlock flow and as a defensive safety net after an
 * online download (the online API should never return encrypted bytes, but we verify anyway).
 */
object EncryptedAudio {
    const val UNSUPPORTED = "暂不支持这种加密音频格式。"
    const val DAMAGED = "无法解析这个加密音频文件：文件可能损坏或格式不受支持。"

    private val PLAIN_EXTENSIONS = setOf("mp3", "flac", "ogg", "opus", "m4a", "mp4", "wav", "aac", "wma", "ape", "dff")

    private val UNSUPPORTED_FORMATS = mapOf(
        "mflac" to "QMCv2", "mflac0" to "QMCv2", "mflac1" to "QMCv2", "mflac2" to "QMCv2", "mflach" to "QMCv2",
        "mgg" to "QMCv2", "mgg0" to "QMCv2", "mgg1" to "QMCv2", "mggl" to "QMCv2",
        "kgm" to "酷狗 KGM", "kgma" to "酷狗 KGM", "vpr" to "酷狗 VPR",
        "uc" to "虾米 UC", "mg3d" to "咪咕 MG3D", "x2m" to "X2M", "x3m" to "X3M",
        "ofl_en" to "OFL", "mmp4" to "MMP4"
    )

    fun extensionOf(fileName: String?): String? = QmcDecoder.extensionOf(fileName)

    /** True when [head]/[fileName] identify a file that must go through [decode]. */
    fun isEncrypted(fileName: String?, head: ByteArray): Boolean {
        if (NcmDecoder.isNcm(head) || KwmDecoder.isKwm(head) || XmDecoder.isXm(head)) return true
        val extension = extensionOf(fileName) ?: return false
        return extension == "ncm" || extension == "kwm" || extension == "xm" ||
            extension in UNSUPPORTED_FORMATS || QmcDecoder.isQmcExtension(fileName)
    }

    /** True when the extension alone marks an unsupported (but recognised) encrypted format. */
    fun isUnsupported(fileName: String?): Boolean {
        val extension = extensionOf(fileName) ?: return false
        return extension in UNSUPPORTED_FORMATS
    }

    fun unsupportedMessage(fileName: String?): String {
        val extension = extensionOf(fileName).orEmpty()
        val format = UNSUPPORTED_FORMATS[extension]
        return if (format != null) "暂不支持这种加密音频格式（$format）。" else UNSUPPORTED
    }

    fun decode(file: File, fileName: String = file.name): DecodedAudio = decode(fileName, file.readBytes())

    /**
     * Decode [source] into a plain audio file under [outputDirectory], streaming `.ncm` directly
     * from disk so large lossless/Hi-Res files do not exhaust the Android heap.
     */
    fun decodeToFile(source: File, fileName: String, outputDirectory: File, baseName: String): Pair<File, DecodedAudioMeta> {
        val head = ByteArray(16).let { buf ->
            source.inputStream().use { input ->
                val read = input.read(buf)
                if (read <= 0) ByteArray(0) else buf.copyOf(read)
            }
        }
        if (NcmDecoder.isNcm(head)) {
            val staging = File(outputDirectory, "$baseName.ncm.tmp")
            val meta = try {
                source.inputStream().buffered(64 * 1024).use { input ->
                    staging.outputStream().buffered(64 * 1024).use { output ->
                        NcmDecoder.decodeStream(input, output)
                    }
                }
            } catch (e: Exception) {
                staging.delete()
                throw e
            }
            val finalFile = File(outputDirectory, baseName + meta.extension)
            if (finalFile.exists()) finalFile.delete()
            if (!staging.renameTo(finalFile)) {
                staging.copyTo(finalFile, overwrite = true)
                staging.delete()
            }
            return finalFile to meta
        }
        val decoded = decode(fileName, source.readBytes())
        val finalFile = File(outputDirectory, baseName + decoded.extension)
        finalFile.writeBytes(decoded.audio)
        return finalFile to DecodedAudioMeta(
            decoded.extension, decoded.codec, decoded.bitrate, decoded.tags, decoded.cover, decoded.coverMime
        )
    }

    fun decode(fileName: String?, bytes: ByteArray): DecodedAudio {
        val extension = extensionOf(fileName)
        return when {
            NcmDecoder.isNcm(bytes) -> NcmDecoder.decode(bytes)
            KwmDecoder.isKwm(bytes) -> KwmDecoder.decode(bytes)
            XmDecoder.isXm(bytes) -> XmDecoder.decode(bytes)
            extension == "kwm" -> KwmDecoder.decode(bytes)
            extension == "xm" -> XmDecoder.decode(bytes)
            extension in UNSUPPORTED_FORMATS -> throw BiliException(unsupportedMessage(fileName))
            QmcDecoder.isQmcExtension(fileName) || QmcDecoder.UNSUPPORTED_NAMES.contains(extension) -> QmcDecoder.decode(bytes, fileName)
            extension == "ncm" -> throw BiliException(NcmDecoder.DAMAGED)
            extension != null && extension in PLAIN_EXTENSIONS -> {
                val normalized = if (extension == "mp4") ".m4a" else ".$extension"
                DecodedAudio(bytes, normalized, AudioSniff.codec(normalized), 0)
            }
            else -> throw BiliException(UNSUPPORTED)
        }
    }

    /**
     * Safety net used by [NeteaseClient] after an online download: decodes only when the payload
     * actually looks encrypted. Returns `null` for ordinary (plain) audio bytes.
     */
    fun decodeIfNeeded(fileName: String?, bytes: ByteArray): DecodedAudio? =
        if (isEncrypted(fileName, bytes)) decode(fileName, bytes) else null

    fun mime(extension: String): String = AudioSniff.mime(extension)
}
