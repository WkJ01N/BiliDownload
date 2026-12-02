package io.github.bilidownload

/**
 * KWM (酷我音乐) decoder — research §B.5.
 *
 * The header carries an 8-byte key that is formatted as an unsigned 64-bit decimal string, then
 * cycled to exactly 32 characters and XORed with a fixed key table.
 */
internal object KwmDecoder {
    const val DAMAGED = "无法解析这个 KWM 文件：文件可能损坏或格式不受支持。"

    private val MAGIC1 = "yeelion-kuwo-tme".toByteArray(Charsets.ISO_8859_1)
    private val MAGIC2 = "yeelion-kuwo".toByteArray(Charsets.ISO_8859_1) + ByteArray(4)
    private val PRE_DEFINED_KEY = "MoOtOiTvINGwd2E6n0E1i7L5t2IoOoNk".toByteArray(Charsets.ISO_8859_1)

    fun isKwm(head: ByteArray): Boolean = startsWith(head, MAGIC1) || startsWith(head, MAGIC2)

    fun decode(bytes: ByteArray): DecodedAudio {
        if (!isKwm(bytes)) {
            if (AudioSniff.isAac(bytes)) return DecodedAudio(bytes, ".aac", "AAC", 0)
            throw BiliException(DAMAGED)
        }
        if (bytes.size <= 0x400) throw BiliException(DAMAGED)
        var value = 0UL
        for (index in 7 downTo 0) {
            value = (value shl 8) or bytes[0x18 + index].toUByte().toULong()
        }
        val keyStr = value.toString()
        val keyTrim = if (keyStr.length > 32) keyStr.substring(0, 32) else buildString {
            while (length < 32) append(keyStr)
        }.take(32)
        val mask = ByteArray(32) { index -> (PRE_DEFINED_KEY[index].toInt() xor keyTrim[index].code).toByte() }
        val audio = bytes.copyOfRange(0x400, bytes.size)
        for (index in audio.indices) audio[index] = (audio[index].toInt() xor mask[index % 32].toInt()).toByte()
        val extension = AudioSniff.extension(audio)
        return DecodedAudio(audio, extension, AudioSniff.codec(extension), 0)
    }

    private fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean {
        if (bytes.size < prefix.size) return false
        for (index in prefix.indices) if (bytes[index] != prefix[index]) return false
        return true
    }
}
