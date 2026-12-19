package io.github.bilidownload

import java.io.DataInputStream
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.CopyOption
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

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
    fun extension(data: ByteArray): String = knownExtension(data) ?: ".mp3"

    fun knownExtension(data: ByteArray): String? {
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
        }
        if (isAac(data)) return ".aac"
        if (data.size >= 2 && data[0] == 0xFF.toByte() && (data[1].toInt() and 0xE0) == 0xE0) return ".mp3"
        return null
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
    internal const val UC_DAMAGED = "无法识别网易云音乐缓存中的音频。文件可能已损坏。"
    internal const val SUPPORTED_FORMATS = "支持 .ncm、.uc、.qmc*、.mflac、.mflac0、.mgg*、.tkm、.bkc*、.kwm、.xm、.kgm、.kgma 和 .vpr（v3，密钥槽 1）"

    private val PLAIN_EXTENSIONS = setOf("mp3", "flac", "ogg", "opus", "m4a", "mp4", "wav", "aac", "wma", "ape", "dff")
    private val KUGOU_EXTENSIONS = setOf("kgm", "kgma", "vpr")

    private val UNSUPPORTED_FORMATS = mapOf(
        "mflac1" to "QMCv2", "mflac2" to "QMCv2",
        "mg3d" to "咪咕 MG3D", "x2m" to "X2M", "x3m" to "X3M",
        "ofl_en" to "OFL", "mmp4" to "MMP4"
    )

    fun extensionOf(fileName: String?): String? = QmcDecoder.extensionOf(fileName)

    internal fun canDecode(fileName: String?, head: ByteArray): Boolean =
        isEncrypted(fileName, head) || extensionOf(fileName) in PLAIN_EXTENSIONS

    /** True when [head]/[fileName] identify a file that must go through [decode]. */
    fun isEncrypted(fileName: String?, head: ByteArray): Boolean {
        if (NcmDecoder.isNcm(head) || KwmDecoder.isKwm(head) || XmDecoder.isXm(head) || KgmDecoder.isKgm(head)) return true
        val extension = extensionOf(fileName) ?: return false
        return extension == "ncm" || extension == "kwm" || extension == "xm" || extension == "uc" ||
            extension in KUGOU_EXTENSIONS || isUnsupported(fileName) || QmcDecoder.isQmcExtension(fileName)
    }

    /** True when the extension alone marks an unsupported (but recognised) encrypted format. */
    fun isUnsupported(fileName: String?): Boolean {
        val extension = extensionOf(fileName) ?: return false
        return extension in UNSUPPORTED_FORMATS || extension == "mflach"
    }

    fun unsupportedMessage(fileName: String?): String {
        val extension = extensionOf(fileName).orEmpty()
        if (extension == "mflach") return QmcDecoder.NO_KEY
        val format = UNSUPPORTED_FORMATS[extension]
        return if (format != null) "暂不支持这种加密音频格式（$format）。" else UNSUPPORTED
    }

    /** Decode [source] with bounded buffers and publish the finished output under [outputDirectory]. */
    fun decodeToFile(source: File, fileName: String, outputDirectory: File, baseName: String,
                     checkActive: () -> Unit = {}): Pair<File, DecodedAudioMeta> {
        checkActive()
        val staging = File.createTempFile("decoded-", ".tmp", outputDirectory)
        try {
            val meta = source.inputStream().use { input ->
                val length = input.channel.size()
                val checked = object : java.io.FilterInputStream(input) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        checkActive()
                        return super.read(b, off, len)
                    }
                }
                fun readAt(offset: Long, count: Int): ByteArray {
                    if (offset < 0 || count < 0 || offset > length - count) throw BiliException("音频文件不完整。")
                    input.channel.position(offset)
                    return ByteArray(count).also { DataInputStream(checked).readFully(it) }
                }
                val head = readAt(0, minOf(length, 0x3C).toInt())
                staging.outputStream().buffered(64 * 1024).use { output ->
                    if (NcmDecoder.isNcm(head)) {
                        input.channel.position(0)
                        NcmDecoder.decodeStream(checked.buffered(64 * 1024), output)
                    } else {
                        val payload = audioPayload(fileName, head, length, ::readAt)
                        input.channel.position(payload.start)
                        payload.decode(checked, output)
                    }
                }
            }
            checkActive()
            if (staging.length() == 0L) throw BiliException("音频文件为空。")
            val finalFile = File(outputDirectory, baseName + meta.extension)
            moveDecodedAudio(staging.toPath(), finalFile.toPath())
            return finalFile to meta
        } catch (_: java.io.EOFException) {
            throw BiliException("音频文件不完整。")
        } finally {
            staging.delete()
        }
    }

    fun decode(fileName: String?, bytes: ByteArray): DecodedAudio {
        if (NcmDecoder.isNcm(bytes)) return NcmDecoder.decode(bytes)
        return audioPayload(fileName, bytes, bytes.size.toLong()) { offset, count ->
            bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
        }.decode(bytes)
    }

    private fun audioPayload(fileName: String?, head: ByteArray, length: Long, readAt: (Long, Int) -> ByteArray): AudioPayload {
        val extension = extensionOf(fileName)
        return when {
            KwmDecoder.isKwm(head) -> KwmDecoder.payload(head, length)
            XmDecoder.isXm(head) -> XmDecoder.payload(head, length)
            KgmDecoder.isKgm(head) -> KgmDecoder.payload(head, length)
            extension == "kwm" -> KwmDecoder.payload(head, length)
            extension == "xm" -> XmDecoder.payload(head, length)
            extension == "uc" -> ucPayload(length)
            extension in KUGOU_EXTENSIONS -> KgmDecoder.payload(head, length)
            isUnsupported(fileName) -> throw BiliException(unsupportedMessage(fileName))
            QmcDecoder.isQmcExtension(fileName) -> QmcDecoder.payload(length, fileName, readAt)
            extension == "ncm" -> throw BiliException(NcmDecoder.DAMAGED)
            extension != null && extension in PLAIN_EXTENSIONS -> {
                val normalized = if (extension == "mp4") ".m4a" else ".$extension"
                AudioPayload(0, length, extension = normalized)
            }
            else -> throw BiliException(UNSUPPORTED)
        }
    }

    private fun ucPayload(length: Long) = AudioPayload(0, length, unknownHeaderMessage = UC_DAMAGED) { buffer, count, _ ->
        for (index in 0 until count) {
            buffer[index] = (buffer[index].toInt() xor 0xA3).toByte()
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

internal fun moveDecodedAudio(
    source: Path,
    target: Path,
    move: (Path, Path, Array<out CopyOption>) -> Path = { from, to, options -> Files.move(from, to, *options) },
) {
    try {
        move(source, target, arrayOf(StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE))
    } catch (_: AtomicMoveNotSupportedException) {
        move(source, target, arrayOf(StandardCopyOption.REPLACE_EXISTING))
    }
}
