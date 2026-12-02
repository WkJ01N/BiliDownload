package io.github.bilidownload

/**
 * XM (虾米音乐) decoder — research §B.6.
 *
 * `ifmt` magic at [0,4), `FE FE FE FE` at [8,12), container tag at [4,8), a one-byte key at 0x0F
 * and a 24-bit little-endian data offset at 0x0C.
 */
internal object XmDecoder {
    const val DAMAGED = "无法识别的 XM 加密音频文件。"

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

    fun payload(head: ByteArray, size: Long): AudioPayload {
        if (head.size < 0x10 || !isXm(head)) throw BiliException(DAMAGED)
        val type = String(head, 4, 4, Charsets.ISO_8859_1)
        val extension = CONTAINERS[type] ?: throw BiliException(DAMAGED)
        val key = head[0x0F].toInt() and 0xFF
        val dataOffset = (head[0x0C].toInt() and 0xFF) or
            ((head[0x0D].toInt() and 0xFF) shl 8) or
            ((head[0x0E].toInt() and 0xFF) shl 16)
        val audioSize = size - 0x10
        if (audioSize <= 0 || dataOffset > audioSize) throw BiliException(DAMAGED)
        return AudioPayload(0x10, audioSize, extension = extension) { buffer, count, offset ->
            val firstEncryptedByte = (dataOffset - offset).coerceIn(0, count.toLong()).toInt()
            for (index in firstEncryptedByte until count) {
                buffer[index] = (((buffer[index].toInt() and 0xFF) - key) xor 0xFF).toByte()
            }
        }
    }

    private fun matches(bytes: ByteArray, offset: Int, magic: ByteArray): Boolean {
        if (offset < 0 || offset + magic.size > bytes.size) return false
        for (index in magic.indices) if (bytes[offset + index] != magic[index]) return false
        return true
    }
}
