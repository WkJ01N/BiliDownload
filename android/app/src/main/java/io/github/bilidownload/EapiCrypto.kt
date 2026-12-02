package io.github.bilidownload

/**
 * NetEase eapi request encryption (research §C.3).
 *
 * ```text
 * digest  = MD5("nobody" + url + "use" + json + "md5forencrypt")
 * payload = url + "-36cd479b6b5-" + json + "-36cd479b6b5-" + digest
 * params  = HEX_UPPER(AES-128-ECB-PKCS7("e82ckenh8dichen8", payload))
 * ```
 *
 * Note the [url] passed to [encrypt] must be the `/api/...` path (for example
 * `/api/song/enhance/player/url/v1`), even though the request itself goes to `/eapi/...`.
 */
object EapiCrypto {
    const val KEY_TEXT = "e82ckenh8dichen8"
    const val SEPARATOR = "-36cd479b6b5-"

    private val KEY = NeteaseCrypto.utf8(KEY_TEXT)

    fun digest(url: String, json: String): String =
        NeteaseCrypto.md5Hex("nobody" + url + "use" + json + "md5forencrypt")

    fun payload(url: String, json: String): String = url + SEPARATOR + json + SEPARATOR + digest(url, json)

    fun encrypt(url: String, json: String): String =
        NeteaseCrypto.hexUpper(NeteaseCrypto.aesEcbEncrypt(KEY, NeteaseCrypto.utf8(payload(url, json))))

    /** Request body for `application/x-www-form-urlencoded` eapi calls. */
    fun body(url: String, json: String): String = "params=" + encrypt(url, json)
}
