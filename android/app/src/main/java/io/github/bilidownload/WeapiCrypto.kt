package io.github.bilidownload

import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Shared crypto primitives for the NetEase Cloud Music formats.
 *
 * Pure JVM (no `android.*`) so unit tests can run on the desktop JVM. Only algorithms that are
 * available on both Android and the JVM are used.
 */
internal object NeteaseCrypto {
    private val HEX = "0123456789abcdef".toCharArray()
    private val HEX_UPPER = "0123456789ABCDEF".toCharArray()

    fun hex(bytes: ByteArray): String = hex(bytes, HEX)
    fun hexUpper(bytes: ByteArray): String = hex(bytes, HEX_UPPER)

    private fun hex(bytes: ByteArray, table: CharArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            out.append(table[value ushr 4]).append(table[value and 0x0F])
        }
        return out.toString()
    }

    fun unhex(text: String): ByteArray {
        val clean = text.trim()
        require(clean.length % 2 == 0) { "hex length must be even" }
        return ByteArray(clean.length / 2) { index ->
            val high = Character.digit(clean[index * 2], 16)
            val low = Character.digit(clean[index * 2 + 1], 16)
            require(high >= 0 && low >= 0) { "invalid hex" }
            ((high shl 4) or low).toByte()
        }
    }

    fun utf8(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)

    fun md5(data: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(data)
    fun md5Hex(text: String): String = hex(md5(utf8(text)))
    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
    fun sha256Hex(data: ByteArray): String = hex(sha256(data))

    fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    fun base64Decode(text: String): ByteArray = Base64.getDecoder().decode(text)

    fun aesEcbEncrypt(key: ByteArray, data: ByteArray): ByteArray = aes("AES/ECB/PKCS5Padding", key, data, null, Cipher.ENCRYPT_MODE)
    fun aesEcbDecrypt(key: ByteArray, data: ByteArray): ByteArray = aes("AES/ECB/PKCS5Padding", key, data, null, Cipher.DECRYPT_MODE)
    fun aesCbcEncrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray = aes("AES/CBC/PKCS5Padding", key, data, iv, Cipher.ENCRYPT_MODE)
    fun aesCbcDecrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray = aes("AES/CBC/PKCS5Padding", key, data, iv, Cipher.DECRYPT_MODE)

    private fun aes(transformation: String, key: ByteArray, data: ByteArray, iv: ByteArray?, mode: Int): ByteArray {
        val cipher = Cipher.getInstance(transformation)
        val spec = SecretKeySpec(key, "AES")
        if (iv == null) cipher.init(mode, spec) else cipher.init(mode, spec, IvParameterSpec(iv))
        return cipher.doFinal(data)
    }
}

/**
 * NetEase weapi request encryption (research §C.2).
 *
 * ```text
 * params    = Base64(AES-128-CBC(secret, IV, Base64(AES-128-CBC(preset, IV, json))))
 * encSecKey = Hex(RSA-1024-NoPadding(padLeft128(reverse(secret))))
 * body      = params=<urlencoded params>&encSecKey=<hex>
 * ```
 */
object WeapiCrypto {
    const val IV_TEXT = "0102030405060708"
    const val PRESET_KEY_TEXT = "0CoJUm6Qyw8W8jud"
    const val BASE62 = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    const val PUBLIC_KEY_BASE64 =
        "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDgtQn2JZ34ZC28NWYpAUd98iZ37BUrX/aKzmFbt7clFSs6sXqHauqKWqdtLkF2KexO40H1YTX8z2lSgBBOAxLsvaklV8k4cBFK9snQXE9/DDaFt6Rr7iVZMldczhC0JNgTz+SHXT6CBHuX3e9SdB1Ua44oncaTWz7OBGLbCiK45wIDAQAB"

    private val IV = NeteaseCrypto.utf8(IV_TEXT)
    private val PRESET_KEY = NeteaseCrypto.utf8(PRESET_KEY_TEXT)

    data class Encrypted(val params: String, val encSecKey: String) {
        fun body(): String = "params=" + encode(params) + "&encSecKey=" + encSecKey
    }

    fun randomSecret(random: SecureRandom = SecureRandom()): ByteArray =
        ByteArray(16) { BASE62[random.nextInt(BASE62.length)].code.toByte() }

    /** Deterministic overload used by the KAT unit test; production callers pass a random secret. */
    fun encrypt(json: String, secretKey: ByteArray = randomSecret()): Encrypted {
        require(secretKey.isNotEmpty() && secretKey.size <= 128) { "invalid secret key" }
        // 官方 JS 的两层 AES 都以 base64 文本作为下一层输入，而不是原始密文字节。
        val firstLayer = NeteaseCrypto.base64(NeteaseCrypto.aesCbcEncrypt(PRESET_KEY, IV, NeteaseCrypto.utf8(json)))
        val params = NeteaseCrypto.base64(NeteaseCrypto.aesCbcEncrypt(secretKey, IV, NeteaseCrypto.utf8(firstLayer)))
        val padded = ByteArray(128)
        val reversed = secretKey.reversedArray()
        reversed.copyInto(padded, padded.size - reversed.size)
        val encSecKey = NeteaseCrypto.hex(rsaNoPadding(padded))
        return Encrypted(params, encSecKey)
    }

    /** Values are serialized with org.json in insertion order of the map. */
    fun encrypt(values: Map<String, String>, secretKey: ByteArray = randomSecret()): Encrypted =
        encrypt(org.json.JSONObject(values).toString(), secretKey)

    fun csrf(cookieHeader: String?): String = if (cookieHeader.isNullOrBlank()) "" else NeteaseCookies.csrf(cookieHeader)

    fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private val publicKey: PublicKey by lazy {
        val der = Base64.getDecoder().decode(PUBLIC_KEY_BASE64)
        KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der))
    }

    /** Raw RSA (no padding) over exactly the 128-byte left-padded reversed secret key. */
    fun rsaNoPadding(data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, publicKey)
        return cipher.doFinal(data)
    }
}
