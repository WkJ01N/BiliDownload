package io.github.bilidownload

/**
 * XM (虾米音乐) decoder — research §B.6.
 *
 * `ifmt` magic at [0,4), `FE FE FE FE` at [8,12), container tag at [4,8), a one-byte key at 0x0F
 * and a 24-bit little-endian data offset at 0x0C.
 */
internal object XmDecoder {
    const val DAMAGED = "无法解析这个 XM 文件：文件可能损坏或格式不受支持。"

    private val MAGIC1 = byteArrayOf(0x69, 0x66, 0x6D, 0x74) // "ifmt"
    private val MAGIC2 = byteArrayOf(0xFE.toByte(), 0xFE.toByte(), 0xFE.toByte(), 0xFE.toByte())

    private val CONTAINERS = mapOf(
        " WAV" to ".wav",
        "FLAC" to ".flac",
        " MP3" to ".mp3",
        " A4M" to ".m4a"
    )

    fun isXm(head: ByteArray): Boolean =
        head.size >= 12 && matches(head, 0, MAGIC1) && matches(head, 8, MAGIC2)

    fun decode(bytes: ByteArray): DecodedAudio {
        if (!isXm(bytes)) throw BiliException(DAMAGED)
        val type = String(bytes, 4, 4, Charsets.ISO_8859_1)
        val extension = CONTAINERS[type] ?: throw BiliException(DAMAGED)
        val key = bytes[0x0F].toInt() and 0xFF
        val dataOffset = (bytes[0x0C].toInt() and 0xFF) or
            ((bytes[0x0D].toInt() and 0xFF) shl 8) or
            ((bytes[0x0E].toInt() and 0xFF) shl 16)
        if (bytes.size <= 0x10) throw BiliException(DAMAGED)
        val audio = bytes.copyOfRange(0x10, bytes.size)
        if (dataOffset >= audio.size) throw BiliException(DAMAGED)
        for (index in dataOffset until audio.size) {
            audio[index] = (((audio[index].toInt() and 0xFF) - key) xor 0xFF).toByte()
        }
        return DecodedAudio(audio, extension, AudioSniff.codec(extension), 0)
    }

    private fun matches(bytes: ByteArray, offset: Int, magic: ByteArray): Boolean {
        if (offset < 0 || offset + magic.size > bytes.size) return false
        for (index in magic.indices) if (bytes[offset + index] != magic[index]) return false
        return true
    }
}
