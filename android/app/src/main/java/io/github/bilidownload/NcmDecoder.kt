package io.github.bilidownload

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

/**
 * NetEase `.ncm` decoder — exact port of research §A.2–§A.5.
 *
 * Pure JVM: no `android.*` imports. Every malformed input surfaces as a friendly Chinese
 * [BiliException] instead of a raw crypto/protocol exception.
 */
internal object NcmDecoder {
    const val MAGIC = "CTENFDAM"
    const val DAMAGED = "无法解析这个 NCM 文件：文件可能损坏或格式不受支持。"

    private const val KEY_PREFIX = "neteasecloudmusic"
    private const val META_PREFIX = "163 key(Don't modify):"
    private val CORE_KEY = NeteaseCrypto.unhex("687a4852416d736f356b496e62617857")
    private val META_KEY = NeteaseCrypto.unhex("2331346C6A6B5F215C5D2630553C2728")
    private const val CORE_KEY_HEX = "687a4852416d736f356b496e62617857"
    private const val META_KEY_HEX = "2331346C6A6B5F215C5D2630553C2728"

    fun isNcm(head: ByteArray): Boolean = head.size >= 8 && ascii(head, 0, 8) == MAGIC

    fun decode(bytes: ByteArray): DecodedAudio {
        val output = ByteArrayOutputStream(bytes.size.coerceAtLeast(64))
        val meta = decodeStream(ByteArrayInputStream(bytes), output)
        return DecodedAudio(output.toByteArray(), meta.extension, meta.codec, meta.bitrate, meta.tags, meta.cover, meta.coverMime)
    }

    /** Stream-decrypt an NCM payload in 64 KiB chunks so large lossless/Hi-Res files do not OOM. */
    fun decodeStream(input: InputStream, output: OutputStream): DecodedAudioMeta = try {
        decodeStreamInner(input, output)
    } catch (e: BiliException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (_: EOFException) {
        throw BiliException(DAMAGED)
    } catch (e: IOException) {
        throw e
    } catch (_: Exception) {
        throw BiliException(DAMAGED)
    }

    private fun decodeStreamInner(input: InputStream, output: OutputStream): DecodedAudioMeta {
        val magic = readExact(input, 8)
        if (!isNcm(magic)) throw BiliException(DAMAGED)
        readExact(input, 2) // version bytes, ignored

        val keyLen = u32(readExact(input, 4), 0)
        if (keyLen <= 0L || keyLen % 16L != 0L || keyLen > 1024L * 1024L) throw BiliException(DAMAGED)
        val keyCipher = readExact(input, keyLen.toInt())
        for (index in keyCipher.indices) keyCipher[index] = (keyCipher[index].toInt() xor 0x64).toByte()
        val keyPlain = NeteaseCrypto.aesEcbDecrypt(CORE_KEY, keyCipher)
        if (keyPlain.size <= 17 || ascii(keyPlain, 0, 17) != KEY_PREFIX) throw BiliException(DAMAGED)
        val keyData = keyPlain.copyOfRange(17, keyPlain.size)
        val keyBox = deriveKeyBox(keyData)

        val metaLen = u32(readExact(input, 4), 0)
        if (metaLen < 0L || metaLen > 16L * 1024L * 1024L) throw BiliException(DAMAGED)
        var meta: NcmMeta? = null
        if (metaLen > 0L) {
            val metaCipher = readExact(input, metaLen.toInt())
            for (index in metaCipher.indices) metaCipher[index] = (metaCipher[index].toInt() xor 0x63).toByte()
            meta = parseMeta(metaCipher)
        }

        // CRC(4) + version(1) + frameLen(4) + imageLen(4) + image data / padding
        val coverHeader = readExact(input, 13)
        val frameLen = u32(coverHeader, 5)
        val imageLen = u32(coverHeader, 9)
        val coverSpan = maxOf(frameLen, imageLen)
        if (coverSpan > 64L * 1024L * 1024L) throw BiliException(DAMAGED)
        val cover = if (imageLen in 1L..8L * 1024 * 1024) readExact(input, imageLen.toInt()) else null
        val padding = coverSpan - (cover?.size ?: 0)
        if (padding > 0L) skipExact(input, padding)

        val buffer = ByteArray(64 * 1024)
        var offset = 0L
        val head = ByteArray(16)
        var headSize = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) throw BiliException(DAMAGED)
            for (i in 0 until read) {
                buffer[i] = (buffer[i].toInt() xor (keyBox[((offset + i) and 0xFFL).toInt()].toInt() and 0xFF)).toByte()
            }
            if (headSize < head.size) {
                val count = minOf(read, head.size - headSize)
                buffer.copyInto(head, headSize, 0, count)
                headSize += count
            }
            output.write(buffer, 0, read)
            offset += read
        }
        if (offset <= 0L) throw BiliException(DAMAGED)

        val extension = normalizeExtension(meta?.format) ?: AudioSniff.extension(head.copyOf(headSize))
        val tags = MusicTags(
            title = meta?.title.orEmpty(),
            artist = meta?.artist.orEmpty(),
            album = meta?.album.orEmpty(),
            cover = meta?.coverUrl.orEmpty()
        )
        return DecodedAudioMeta(extension, AudioSniff.codec(extension), 0, tags, cover, cover?.let(AudioSniff::imageMime))
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var pos = 0
        while (pos < count) {
            val read = input.read(out, pos, count - pos)
            if (read <= 0) throw EOFException("unexpected EOF")
            pos += read
        }
        return out
    }

    private fun skipExact(input: InputStream, count: Long) {
        var remaining = count
        val scratch = ByteArray(8192)
        while (remaining > 0L) {
            val read = input.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
            if (read <= 0) throw EOFException("unexpected EOF")
            remaining -= read
        }
    }

    private class NcmMeta(val title: String, val artist: String, val album: String, val coverUrl: String, val format: String?)

    private fun parseMeta(cipher: ByteArray): NcmMeta? {
        if (cipher.size <= 22) return null
        val payload = try {
            NeteaseCrypto.base64Decode(ascii(cipher, 22, cipher.size - 22))
        } catch (_: Exception) {
            return null
        }
        val plain = try {
            String(NeteaseCrypto.aesEcbDecrypt(META_KEY, payload), Charsets.UTF_8)
        } catch (_: Exception) {
            return null
        }
        val colon = plain.indexOf(':')
        if (colon < 0) return null
        val label = plain.substring(0, colon)
        var json = plain.substring(colon + 1)
        return try {
            var root = JSONObject(json)
            if (label.equals("dj", ignoreCase = true)) {
                val main = root.optJSONObject("mainMusic")
                    ?: root.optString("mainMusic").takeIf { it.isNotBlank() }?.let { JSONObject(it) }
                if (main != null) root = main
            }
            NcmMeta(
                title = root.optString("musicName"),
                artist = artistText(root.opt("artist")),
                album = root.optString("album"),
                coverUrl = fixCoverUrl(root.optString("albumPic")),
                format = root.optString("format").takeIf { it.isNotBlank() }
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun artistText(value: Any?): String = when (value) {
        null -> ""
        is JSONArray -> (0 until value.length()).mapNotNull { index ->
            when (val row = value.opt(index)) {
                is JSONArray -> row.optString(0).takeIf { it.isNotBlank() }
                is String -> row.takeIf { it.isNotBlank() }
                else -> null
            }
        }.joinToString("、")
        is String -> value
        else -> ""
    }

    /** `http` → `https` plus the 500×500 album-art suffix (research §A.3). */
    private fun fixCoverUrl(url: String): String {
        if (url.isBlank()) return ""
        var fixed = url.trim().replaceFirst("http://", "https://")
        if (!fixed.contains("param=")) fixed += (if (fixed.contains('?')) "&" else "?") + "param=500y500"
        return fixed
    }

    private fun normalizeExtension(format: String?): String? = when (format?.trim()?.lowercase(Locale.ROOT)) {
        null, "" -> null
        "mp3" -> ".mp3"
        "flac" -> ".flac"
        "ogg", "opus" -> ".ogg"
        "m4a", "mp4", "aac" -> ".m4a"
        "wav" -> ".wav"
        "wma" -> ".wma"
        "ape" -> ".ape"
        "dff" -> ".dff"
        else -> null
    }

    /** KSA + unlock-music permutation from research §A.5 / §A.2. */
    internal fun deriveKeyBox(keyData: ByteArray): ByteArray {
        require(keyData.isNotEmpty()) { "empty key" }
        val box = IntArray(256) { it }
        var j = 0
        for (i in 0..255) {
            j = (box[i] + j + (keyData[i % keyData.size].toInt() and 0xFF)) and 0xFF
            val swap = box[i]
            box[i] = box[j]
            box[j] = swap
        }
        val out = ByteArray(256)
        for (i in 0..255) {
            val next = (i + 1) and 0xFF
            val si = box[next]
            val sj = box[(next + si) and 0xFF]
            out[i] = box[(si + sj) and 0xFF].toByte()
        }
        return out
    }

    /** Test hooks for the two AES KAT vectors. */
    internal fun coreKey(): ByteArray = CORE_KEY.copyOf()
    internal fun metaKey(): ByteArray = META_KEY.copyOf()
    internal fun coreKeyHex(): String = CORE_KEY_HEX
    internal fun metaKeyHex(): String = META_KEY_HEX
    internal fun keyPrefix(): String = KEY_PREFIX
    internal fun metaPrefix(): String = META_PREFIX

    private fun u32(bytes: ByteArray, pos: Int): Long {
        if (pos < 0 || pos + 4 > bytes.size) throw BiliException(DAMAGED)
        return ((bytes[pos].toInt() and 0xFF).toLong()) or
            ((bytes[pos + 1].toInt() and 0xFF).toLong() shl 8) or
            ((bytes[pos + 2].toInt() and 0xFF).toLong() shl 16) or
            ((bytes[pos + 3].toInt() and 0xFF).toLong() shl 24)
    }

    private fun ascii(bytes: ByteArray, offset: Int, length: Int): String =
        String(bytes, offset, length, Charsets.ISO_8859_1)
}
