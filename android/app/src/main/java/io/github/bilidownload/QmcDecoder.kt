package io.github.bilidownload

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.Locale

/** QQ 音乐 static and keyed QMC formats, documented in research §B.2–B.3. */
internal object QmcDecoder {
    const val NO_KEY = "暂不支持这种 QQ 音乐加密格式（缺少内嵌密钥）。"
    const val DAMAGED = "无法解锁 QQ 音乐加密文件。文件可能已损坏或密钥无效。"

    private const val MAP_OFFSET_LIMIT = 0x7FFF
    private const val FIRST_SEGMENT_SIZE = 0x80
    private const val SEGMENT_SIZE = 5120
    private const val MAX_TAG_SIZE = 64 * 1024
    private const val TEA_DELTA = 0x9E3779B9.toInt()
    private const val TEA_INITIAL_SUM = 0xE3779B90.toInt()
    private const val UINT_MASK = 0xFFFFFFFFL

    private val V2_EXTENSIONS = setOf("mflac", "mflac0", "mgg", "mgg0", "mgg1", "mggl")
    private val ENC_V2_PREFIX = "QQMusic EncV2,Key:".toByteArray(Charsets.US_ASCII)
    private val MIX_KEY1 = "386ZJY!@#*$%^&)(".toByteArray(Charsets.US_ASCII)
    private val MIX_KEY2 = "**#!(#$%&^a1cZ,T".toByteArray(Charsets.US_ASCII)
    private val SIMPLE_KEY = NeteaseCrypto.unhex("695646382B20150B")

    private val HEX_EXTENSIONS = mapOf(
        "666c6163" to ".flac",
        "6d7033" to ".mp3",
        "6f6767" to ".ogg",
        "6d3461" to ".m4a",
        "776176" to ".wav"
    )

    private val EXTENSION_BY_QMC = mapOf(
        "qmcflac" to ".flac", "qmcogg" to ".ogg", "tkm" to ".m4a",
        "qmc2" to ".ogg", "qmc4" to ".ogg", "qmc6" to ".ogg", "qmc8" to ".ogg",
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
        return extension.startsWith("qmc") || extension.startsWith("bkc") ||
            extension == "tkm" || extension in HEX_EXTENSIONS || extension in V2_EXTENSIONS
    }

    /** Static-cipher mask for a byte offset (research §B.2). */
    internal fun mask(offset: Int): Int = staticMask(offset.toLong())

    private fun staticMask(offset: Long): Int {
        val index = normalizeMapOffset(offset)
        return BOX[((index * index) + 27) and 0xFF].toUByte().toInt()
    }

    private fun normalizeMapOffset(offset: Long): Int =
        (if (offset > MAP_OFFSET_LIMIT) offset % MAP_OFFSET_LIMIT else offset).toInt()

    fun payload(size: Long, fileName: String?, readAt: (Long, Int) -> ByteArray): AudioPayload {
        if (size < 4) throw BiliException(DAMAGED)
        val extension = extensionOf(fileName)
        val last4 = readAt(size - 4, 4)
        val marker = String(last4, Charsets.US_ASCII)
        if (marker == "STag") throw BiliException(NO_KEY)

        if (marker == "QTag") {
            if (size <= 8) throw BiliException(DAMAGED)
            val keySize = ByteBuffer.wrap(readAt(size - 8, 4)).int
            if (keySize !in 1..MAX_TAG_SIZE || keySize >= size - 8) throw BiliException(DAMAGED)
            val audioSize = size - keySize - 8
            val tag = readAt(audioSize, keySize)
            val keyEnd = tag.indexOf(','.code.toByte())
            if (keyEnd <= 0) throw BiliException(DAMAGED)
            return keyedPayload(audioSize, String(tag, 0, keyEnd, Charsets.US_ASCII))
        }

        val keySize = ByteBuffer.wrap(last4).order(ByteOrder.LITTLE_ENDIAN).int
        if (keySize in 1 until 0x400) {
            if (keySize >= size - 4) throw BiliException(DAMAGED)
            val audioSize = size - keySize - 4
            return keyedPayload(audioSize, String(readAt(audioSize, keySize), Charsets.US_ASCII))
        }
        if (extension in V2_EXTENSIONS) throw BiliException(DAMAGED)

        val fallback = EXTENSION_BY_QMC[extension] ?: HEX_EXTENSIONS[extension] ?: ".mp3"
        return AudioPayload(0, size, fallbackExtension = fallback) { buffer, count, offset ->
            for (index in 0 until count) {
                buffer[index] = (buffer[index].toInt() xor staticMask(offset + index)).toByte()
            }
        }
    }

    private fun keyedPayload(audioSize: Long, keyText: String): AudioPayload {
        val key = deriveKey(keyText)
        val transform: (ByteArray, Int, Long) -> Unit = if (key.size > 300) {
            Rc4Cipher(key)::apply
        } else {
            { buffer, count, offset -> applyMap(buffer, count, offset, key) }
        }
        return AudioPayload(0, audioSize, unknownHeaderMessage = DAMAGED, transform = transform)
    }

    internal fun deriveKey(text: String): ByteArray {
        var raw = decodeBase64(text)
        if (raw.size >= ENC_V2_PREFIX.size && ENC_V2_PREFIX.indices.all { raw[it] == ENC_V2_PREFIX[it] }) {
            val layer1 = decryptTea(raw.copyOfRange(ENC_V2_PREFIX.size, raw.size), MIX_KEY1)
            val layer2 = decryptTea(layer1, MIX_KEY2)
            raw = decodeBase64(String(layer2, Charsets.US_ASCII))
        }
        if (raw.size < 16) throw BiliException(DAMAGED)
        val teaKey = ByteArray(16)
        for (index in SIMPLE_KEY.indices) {
            teaKey[index * 2] = SIMPLE_KEY[index]
            teaKey[index * 2 + 1] = raw[index]
        }
        val suffix = decryptTea(raw.copyOfRange(8, raw.size), teaKey)
        return raw.copyOf(8 + suffix.size).also { suffix.copyInto(it, destinationOffset = 8) }
    }

    private fun decodeBase64(text: String): ByteArray = try {
        Base64.getDecoder().decode(text.trim())
    } catch (_: IllegalArgumentException) {
        throw BiliException(DAMAGED)
    }

    private fun decryptTea(bytes: ByteArray, key: ByteArray): ByteArray {
        if (bytes.size < 16 || bytes.size % 8 != 0) throw BiliException(DAMAGED)
        val words = ByteBuffer.wrap(key)
        val k0 = words.int
        val k1 = words.int
        val k2 = words.int
        val k3 = words.int
        val encrypted = ByteBuffer.wrap(bytes)
        val plain = ByteBuffer.allocate(bytes.size)
        var previousMixed = 0L
        var previousCipher = 0L
        while (encrypted.hasRemaining()) {
            val cipher = encrypted.long
            val block = cipher xor previousMixed
            var left = (block ushr 32).toInt()
            var right = block.toInt()
            var sum = TEA_INITIAL_SUM
            repeat(16) {
                right -= ((left shl 4) + k2) xor (left + sum) xor ((left ushr 5) + k3)
                left -= ((right shl 4) + k0) xor (right + sum) xor ((right ushr 5) + k1)
                sum -= TEA_DELTA
            }
            val mixed = (left.toLong() shl 32) or (right.toLong() and UINT_MASK)
            plain.putLong(mixed xor previousCipher)
            previousMixed = mixed
            previousCipher = cipher
        }
        val frame = plain.array()
        val bodyStart = 1 + (frame[0].toInt() and 7) + 2
        val bodyEnd = frame.size - 7
        if (bodyStart > bodyEnd || (bodyEnd until frame.size).any { frame[it] != 0.toByte() }) {
            throw BiliException(DAMAGED)
        }
        return frame.copyOfRange(bodyStart, bodyEnd)
    }

    internal fun applyMap(buffer: ByteArray, count: Int, offset: Long, key: ByteArray) {
        for (index in 0 until count) {
            val position = normalizeMapOffset(offset + index)
            val keyIndex = (position * position + 71214) % key.size
            val value = key[keyIndex].toUByte().toInt()
            val shift = (keyIndex + 4) % 8
            // QMC Map uses the same shift count in both directions.
            val mask = (value shl shift) or (value ushr shift)
            buffer[index] = (buffer[index].toInt() xor mask).toByte()
        }
    }

    internal class Rc4Cipher(private val key: ByteArray) {
        private val seed = IntArray(key.size) { it and 0xFF }
        private val state = IntArray(key.size)
        private val hash: Long

        init {
            var j = 0
            for (i in seed.indices) {
                j = (seed[i] + j + key[i].toUByte().toInt()) % key.size
                val value = seed[i]
                seed[i] = seed[j]
                seed[j] = value
            }
            var rollingHash = 1L
            for (byte in key) {
                val value = byte.toUByte().toInt()
                if (value == 0) continue
                val next = (rollingHash * value) and UINT_MASK
                if (next <= rollingHash) break
                rollingHash = next
            }
            hash = rollingHash
        }

        fun apply(buffer: ByteArray, count: Int, offset: Long) {
            val first = (FIRST_SEGMENT_SIZE - offset).coerceIn(0, count.toLong()).toInt()
            for (index in 0 until first) {
                val keyIndex = segmentKey(offset + index)
                if (keyIndex >= 0) buffer[index] = (buffer[index].toInt() xor key[keyIndex].toInt()).toByte()
            }
            var processed = first
            while (processed < count) {
                val position = offset + processed
                val withinSegment = (position % SEGMENT_SIZE).toInt()
                val end = minOf(count, processed + SEGMENT_SIZE - withinSegment)
                val skip = withinSegment + segmentKey(position / SEGMENT_SIZE).coerceAtLeast(0)
                seed.copyInto(state)
                var j = 0
                var k = 0
                for (i in (processed - skip) until end) {
                    j = (j + 1) % key.size
                    k = (state[j] + k) % key.size
                    val value = state[j]
                    state[j] = state[k]
                    state[k] = value
                    if (i >= processed) {
                        val mask = state[(state[j] + state[k]) % key.size]
                        buffer[i] = (buffer[i].toInt() xor mask).toByte()
                    }
                }
                processed = end
            }
        }

        private fun segmentKey(id: Long): Int {
            val value = key[(id % key.size).toInt()].toUByte().toInt()
            if (value == 0) return -1
            val index = (hash / ((id + 1).toDouble() * value) * 100).toLong()
            return (index % key.size).toInt()
        }
    }

    internal fun extensionOf(fileName: String?): String? {
        if (fileName.isNullOrBlank()) return null
        val name = fileName.substringAfterLast('/').substringAfterLast('\\')
        if (!name.contains('.')) return null
        return name.substringAfterLast('.').lowercase(Locale.ROOT).ifBlank { null }
    }
}
