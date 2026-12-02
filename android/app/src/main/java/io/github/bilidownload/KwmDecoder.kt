package io.github.bilidownload

/**
 * KWM (酷我音乐) decoder — research §B.5.
 *
 * The header carries an 8-byte key that is formatted as an unsigned 64-bit decimal string, then
 * cycled to exactly 32 characters and XORed with a fixed key table.
 */
internal object KwmDecoder {
    const val DAMAGED = "不是有效的 KWM 文件。"

    private val MAGIC1 = "yeelion-kuwo-tme".toByteArray(Charsets.ISO_8859_1)
    private val MAGIC2 = "yeelion-kuwo".toByteArray(Charsets.ISO_8859_1) + ByteArray(4)
    private val PRE_DEFINED_KEY = "MoOtOiTvINGwd2E6n0E1i7L5t2IoOoNk".toByteArray(Charsets.ISO_8859_1)

    fun isKwm(head: ByteArray): Boolean = startsWith(head, MAGIC1) || startsWith(head, MAGIC2)

    fun payload(head: ByteArray, size: Long): AudioPayload {
        if (!isKwm(head)) {
            if (AudioSniff.isAac(head)) return AudioPayload(0, size, extension = ".aac")
            throw BiliException(DAMAGED)
        }
        if (size <= 0x400 || head.size < 0x20) throw BiliException(DAMAGED)
        var value = 0UL
        for (index in 7 downTo 0) {
            value = (value shl 8) or head[0x18 + index].toUByte().toULong()
        }
        val keyStr = value.toString()
        val mask = ByteArray(32) { index ->
            (PRE_DEFINED_KEY[index].toInt() xor keyStr[index % keyStr.length].code).toByte()
        }
        return AudioPayload(0x400, size - 0x400) { buffer, count, offset ->
            for (index in 0 until count) {
                val maskIndex = ((offset + index) % mask.size).toInt()
                buffer[index] = (buffer[index].toInt() xor mask[maskIndex].toInt()).toByte()
            }
        }
    }

    private fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean {
        if (bytes.size < prefix.size) return false
        for (index in prefix.indices) if (bytes[index] != prefix[index]) return false
        return true
    }
}
