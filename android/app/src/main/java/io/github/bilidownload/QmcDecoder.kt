package io.github.bilidownload

import java.util.Locale

/**
 * QMCv1 (QQ 音乐旧格式) decoder — research §B.2.
 *
 * The static cipher is fully implemented (the common `.qmc0/.qmc3/.qmcflac/.qmcogg/.tkm/.bkc*`
 * case). Files that carry a tail key need the QMCv2 key derivation (TEA + RC4/Map cipher), which
 * is deliberately reported as unsupported with a clear message.
 */
internal object QmcDecoder {
    const val UNSUPPORTED_V2 = "暂不支持这种加密音频格式（QMCv2）。"
    const val NO_KEY = "文件中没有写入密钥，无法解锁，请更换文件后重试。"

    private const val SEGMENT_LIMIT = 0x7FFF

    private val STATIC_EXTENSIONS = setOf(
        "qmc0", "qmc3", "qmcflac", "qmcogg", "qmc2", "qmc4", "qmc6", "qmc8", "tkm",
        "bkcmp3", "bkcm4a", "bkcflac", "bkcwav", "bkcape", "bkcogg", "bkcwma"
    )

    private val HEX_EXTENSIONS = mapOf(
        "666c6163" to ".flac",
        "6d7033" to ".mp3",
        "6f6767" to ".ogg",
        "6d3461" to ".m4a",
        "776176" to ".wav"
    )

    private val EXTENSION_BY_QMC = mapOf(
        "qmcflac" to ".flac", "qmcogg" to ".ogg", "tkm" to ".m4a",
        "bkcmp3" to ".mp3", "bkcm4a" to ".m4a", "bkcflac" to ".flac",
        "bkcwav" to ".wav", "bkcape" to ".ape", "bkcogg" to ".ogg", "bkcwma" to ".wma"
    )

    /** 256-byte QMCv1 static cipher box (research §B.2, verbatim). */
    private val BOX: ByteArray = NeteaseCrypto.unhex(
        "77483273DEF2C0C895EC30B251C3E1A09EE69DCFFA7F14D1CEB8DCC34A6793D6" +
            "28C29170CA8DA2A4F00861907E6FA2E0EBAE3EB667C792F491B5F66C5E8440F7" +
            "F31B027FD5AB418928F425CC5211AD4368A6418B84B5FF2C924A26D8476A7C95" +
            "61CCE6CBBB3F47588975C375A1D9AFCC087317DCAA9AA21641D8A206C68BFC66" +
            "349FCF1823A00A74E72B277092E9AF37E68CA7BC62659CC208C988B3F343AC74" +
            "2C0FD4AFA1C30164954E489FF43578957A39D66AA06D40E84FA8EF111DF31B3F" +
            "3F07DD6F5B193019FBEF0E37F00ECD1649FE5347131ABDA4F14019600EED6809" +
            "065F4DCF3D1AFE2077E4D9DAF9A42B761C71DB00BCFD0C6CA547F7F600794A11"
    )

    fun isQmcExtension(fileName: String?): Boolean {
        val extension = extensionOf(fileName) ?: return false
        return extension in STATIC_EXTENSIONS || extension in HEX_EXTENSIONS
    }

    fun isQmc(fileName: String?, head: ByteArray): Boolean {
        // There is no reliable magic; dispatch is extension based (the tail marker only exists for
        // files that appended a key, which QMCv2 files always do).
        if (isQmcExtension(fileName)) return true
        val extension = extensionOf(fileName) ?: return false
        return extension in HEX_EXTENSIONS
    }

    /** Static-cipher mask for a byte offset (research §B.2). */
    internal fun mask(offset: Int): Int {
        var index = offset
        if (index > 0x7FFF) index %= SEGMENT_LIMIT
        return BOX[((index * index) + 27) and 0xFF].toInt() and 0xFF
    }

    internal fun decryptStatic(data: ByteArray): ByteArray {
        val out = data.copyOf()
        for (index in out.indices) out[index] = (out[index].toInt() xor mask(index)).toByte()
        return out
    }

    fun decode(bytes: ByteArray, fileName: String?): DecodedAudio {
        if (bytes.size < 4) throw BiliException(NcmDecoder.DAMAGED)
        val last4 = String(bytes, bytes.size - 4, 4, Charsets.ISO_8859_1)
        val extension = extensionOf(fileName) ?: ""
        if (last4 == "STag") throw BiliException(NO_KEY)
        if (last4 == "QTag") throw BiliException(UNSUPPORTED_V2)
        val keySize = le32(bytes, bytes.size - 4)
        if (keySize in 1..(bytes.size - 4) && keySize < 0x400) {
            // Legacy tail-key form: needs QMCv2 key derivation + RC4/Map cipher.
            throw BiliException(UNSUPPORTED_V2)
        }
        if (extension in QmcDecoder.UNSUPPORTED_NAMES) throw BiliException(UNSUPPORTED_V2)
        val audio = decryptStatic(bytes)
        val outputExtension = outputExtension(extension, audio)
        return DecodedAudio(audio, outputExtension, AudioSniff.codec(outputExtension), 0)
    }

    /** Extensions that require QMCv2/TEA and must be rejected by the caller. */
    val UNSUPPORTED_NAMES = setOf("mflac", "mflac0", "mflac1", "mflac2", "mflach", "mgg", "mgg0", "mgg1", "mggl")

    private fun outputExtension(extension: String, audio: ByteArray): String =
        EXTENSION_BY_QMC[extension] ?: HEX_EXTENSIONS[extension] ?: AudioSniff.extension(audio)

    internal fun extensionOf(fileName: String?): String? {
        if (fileName.isNullOrBlank()) return null
        val name = fileName.substringAfterLast('/').substringAfterLast('\\')
        if (!name.contains('.')) return null
        return name.substringAfterLast('.').lowercase(Locale.ROOT).ifBlank { null }
    }

    private fun le32(bytes: ByteArray, pos: Int): Int {
        if (pos < 0 || pos + 4 > bytes.size) return 0
        return (bytes[pos].toInt() and 0xFF) or
            ((bytes[pos + 1].toInt() and 0xFF) shl 8) or
            ((bytes[pos + 2].toInt() and 0xFF) shl 16) or
            ((bytes[pos + 3].toInt() and 0xFF) shl 24)
    }
}
