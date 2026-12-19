package io.github.bilidownload

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * Pure-JVM tests for the NetEase Cloud Music feature (design §5, research §A/§B/§C).
 *
 * Everything here runs on the JVM: no Android framework, no Robolectric, no network. Known-answer
 * vectors come from docs/netease-research.md (§A.5 NCM KATs, §B.2 QMCv1 KATs, §C.2 weapi KAT,
 * §C.3 eapi KAT). The RSA `encSecKey` vector below reproduces research §C.2 exactly:
 * reverse the secret key, left-pad it to 128 bytes and run raw RSA-1024 with e=65537.
 */
class NeteaseTest {
    // ------------------------------------------------------------------ crypto KATs

    @Test
    fun weapiKatMatchesFixedSecret() {
        val json = """{"ids":"[186016]","br":999000}"""
        val secret = NeteaseCrypto.unhex("30313233343536373839616263646566") // ASCII "0123456789abcdef"

        val encrypted = WeapiCrypto.encrypt(json, secret)

        // First AES layer (presetKey) — research §C.2 KAT.
        val firstLayer = NeteaseCrypto.aesCbcEncrypt(
            "0CoJUm6Qyw8W8jud".toByteArray(),
            "0102030405060708".toByteArray(),
            json.toByteArray(),
        )
        assertEquals("JdZ8ZXh6c6VIfwybf4eJcy/f2IEJPIVoe6QWYfySEI8=", Base64.getEncoder().encodeToString(firstLayer))
        assertEquals("3v2E7NJu0Wb5B2vwixX9i46QLEecyyZvVoggV3lI2ky1Cb2CLg3hTs+aqQ8PKPsL", encrypted.params)
        assertEquals(
            "35701388baf89fed412e11269b9c76625d095ecaf17f03fa018abe19ea2d38b9" +
                "49debf242ee39a71ca1f6cda71b1b86a45aa909ee27f7e78e267d34e732f0de9" +
                "48206c3340a788d0003372183e2f753c1f78b66ac23d134ac1fc9b993156520e" +
                "a826b8aa89a962d4491b4b8d7e08738e1da9b07aa39bf4a7ef0b1c210728cd52",
            encrypted.encSecKey,
        )
        assertEquals(256, encrypted.encSecKey.length)
        assertTrue(encrypted.encSecKey.matches(Regex("[0-9a-f]{256}")))
    }

    @Test
    fun weapiRoundtripRestoresJson() {
        val json = """{"ids":"[186016]","br":999000}"""
        val secret = "0123456789abcdef".toByteArray()
        val encrypted = WeapiCrypto.encrypt(json, secret)

        val layer1 = Base64.getDecoder().decode(encrypted.params)
        val pass1 = NeteaseCrypto.aesCbcDecrypt(secret, "0102030405060708".toByteArray(), layer1)
        val plain = NeteaseCrypto.aesCbcDecrypt(
            "0CoJUm6Qyw8W8jud".toByteArray(),
            "0102030405060708".toByteArray(),
            Base64.getDecoder().decode(pass1),
        )
        assertEquals(json, String(plain))
        assertTrue(encrypted.body().startsWith("params="))
        assertTrue(encrypted.body().contains("&encSecKey="))
    }

    @Test
    fun weapiIsDeterministicForSameSecret() {
        val json = """{"id":"186016"}"""
        val secret = ByteArray(16) { 'a'.code.toByte() }
        assertEquals(
            WeapiCrypto.encrypt(json, secret).encSecKey,
            WeapiCrypto.encrypt(json, secret).encSecKey,
        )
        assertEquals(
            WeapiCrypto.encrypt(json, secret).params,
            WeapiCrypto.encrypt(json, secret).params,
        )
    }

    @Test
    fun eapiKatMatchesResearchVector() {
        val data = """{"ids":"[186016]","level":"exhigh","encodeType":"flac","header":{"os":"pc","appver":"","osver":"","deviceId":"pyncm!","requestId":"12345678"}}"""
        val url = "/api/song/enhance/player/url/v1"

        assertEquals("f27570411e934f008150af1f669efc14", EapiCrypto.digest(url, data))
        assertEquals(
            "FA90B329E9614F79E79598F37DC2EDB487F00D1BC4C9B24CD57E6C318B907356" +
                "9338432CD7D98D1A3626E997A2C531218543BC970F66310273D4660DAF94B671" +
                "9C2FC721B3DDEEEAF7AD2C922A208A3D3AF14D08BA832D5BE8390E493266BD17" +
                "3385AA2E3A22FD1B251A53685F8EE155F0835C858BDC01808F0EF990AF23A107" +
                "CAD14A8902E3F87A872A58ED8B7EDAA3F679463C1CC0AEE9BD884345695A053C" +
                "F6B43031D37569A16E5D5B57EE5C07779E9C678DE3D8ADB2BE7AA31A9787960E" +
                "ADD93DAEBF0C976F3D35E1A4661E8212472AE32CCAD7145C2FA2D58C76C479AB" +
                "0168B5BBDBB14665E511F69818102817",
            EapiCrypto.encrypt(url, data),
        )
    }

    @Test
    fun eapiPayloadRoundtrip() {
        val data = """{"ids":"[186016]"}"""
        val url = "/api/song/enhance/player/url"
        val hex = EapiCrypto.encrypt(url, data)
        val payload = NeteaseCrypto.aesEcbDecrypt(
            "e82ckenh8dichen8".toByteArray(),
            NeteaseCrypto.unhex(hex),
        )
        val digest = EapiCrypto.digest(url, data)
        assertEquals("$url-36cd479b6b5-$data-36cd479b6b5-$digest", String(payload))
        assertEquals("params=$hex", EapiCrypto.body(url, data))
    }

    @Test
    fun ncmAesKnownAnswers() {
        val zeros = ByteArray(16)
        assertEquals(
            "ab5f68602d845323d4be90da5e3ba14ae74397b7406ef7c523c79202d73e2e8c",
            NeteaseCrypto.hex(NeteaseCrypto.aesEcbEncrypt(NcmDecoder.coreKey(), zeros)),
        )
        assertEquals(
            "d8fd189af4e6b655d0fe90cf1dfe620ce98511001ca244743a088e6dbedc7342",
            NeteaseCrypto.hex(NeteaseCrypto.aesEcbEncrypt(NcmDecoder.metaKey(), zeros)),
        )
    }

    @Test
    fun ncmKeyBoxKnownAnswer() {
        val box = NcmDecoder.deriveKeyBox("0123456789abcdef".toByteArray())
        assertEquals(256, box.size)
        assertEquals(
            "1dafd779face0c2babc48ceb0dc36a5cc60779639272691b77a80b1691d1880e",
            NeteaseCrypto.hex(box.copyOfRange(0, 32)),
        )
        assertEquals(
            "fe35d02ff218dd056aa51662e95c42a9",
            NeteaseCrypto.hex(box.copyOfRange(240, 256)),
        )
    }

    @Test
    fun ncmKatSampleDecodes() {
        val bytes = Base64.getDecoder().decode(NCM_KAT_BASE64)
        assertEquals(357, bytes.size)
        assertEquals("f0bb566bc637423d91353275cac6d79706712edc3416d0f586a778cd714bda47", sha256Hex(bytes))

        val decoded = NcmDecoder.decode(bytes)

        assertEquals(64, decoded.audio.size)
        assertEquals("fdeab9acf3710362bd2658cdc9a29e8f9c757fcf9811603a8c447cd1d9151108", sha256Hex(decoded.audio))
        assertEquals(".mp3", decoded.extension)
        assertEquals("MP3", decoded.codec)
        assertEquals("TestSong", decoded.tags.title)
        assertEquals("TestArtist", decoded.tags.artist)
        assertEquals("TestAlbum", decoded.tags.album)
        assertEquals("https://example.com/p.jpg?param=500y500", decoded.tags.cover)
        assertNull(decoded.cover)
    }

    @Test
    fun ncmRoundtripWithMetaAndCover() {
        val audio = "fLaC".toByteArray() + ByteArray(128) { (it * 7).toByte() }
        val meta = """{"musicName":"夜曲","artist":[["周杰伦",1],["费玉清",2]],"album":"十一月的萧邦","format":"flac","albumPic":"http://example.com/p.jpg"}"""
        val cover = jpegHeader() + ByteArray(64) { (it + 1).toByte() }

        val encoded = ncmFile(audio, meta, cover, ByteArray(16) { (it * 3 + 1).toByte() })
        val decoded = NcmDecoder.decode(encoded)

        assertArrayEquals(audio, decoded.audio)
        assertEquals(".flac", decoded.extension)
        assertEquals("FLAC", decoded.codec)
        assertEquals("夜曲", decoded.tags.title)
        assertEquals("周杰伦、费玉清", decoded.tags.artist)
        assertEquals("十一月的萧邦", decoded.tags.album)
        assertEquals("https://example.com/p.jpg?param=500y500", decoded.tags.cover)
        assertArrayEquals(cover, requireNotNull(decoded.cover))
        assertEquals("image/jpeg", requireNotNull(decoded.coverMime))
    }

    @Test
    fun ncmRoundtripWithoutMetaOrCover() {
        val audio = "ID3".toByteArray() + ByteArray(80) { it.toByte() }
        val encoded = ncmFile(audio, metaJson = null, cover = null, keyData = ByteArray(16) { 0x0F })
        val decoded = NcmDecoder.decode(encoded)
        assertArrayEquals(audio, decoded.audio)
        assertEquals(".mp3", decoded.extension)
    }

    @Test
    fun ncmSniffingSurvivesShortReadsAndPreservesIoErrors() {
        val audio = "fLaCsmall-test-payload".toByteArray()
        val encoded = ncmFile(audio, metaJson = null, cover = null, keyData = ByteArray(16) { 0x0F })
        val shortReads = object : java.io.ByteArrayInputStream(encoded) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 1))
        }
        val output = ByteArrayOutputStream()
        assertEquals(".flac", NcmDecoder.decodeStream(shortReads, output).extension)
        assertArrayEquals(audio, output.toByteArray())
        val broken = object : java.io.OutputStream() {
            override fun write(b: Int): Unit = throw java.io.IOException("full")
        }
        assertThrows(java.io.IOException::class.java) { NcmDecoder.decodeStream(encoded.inputStream(), broken) }
    }

    @Test
    fun ncmCorruptFileThrowsFriendlyError() {
        val error = assertThrows(BiliException::class.java) {
            NcmDecoder.decode("CTENFDAM".toByteArray())
        }
        assertEquals(NcmDecoder.DAMAGED, error.message)
    }

    @Test
    fun qmcStaticMaskKnownAnswers() {
        val start = (0 until 16).map { QmcDecoder.mask(it) }
        assertEquals(listOf(0xC3, 0x4A, 0xD6, 0xCA, 0x90, 0x67, 0xF7, 0x52, 0xD8, 0xA1, 0x66, 0x62, 0x9F, 0x5B, 0x09, 0x00), start)
        val high = (0x7FF0..0x7FFF).map { QmcDecoder.mask(it) }
        assertEquals(listOf(0xC3, 0x00, 0x09, 0x5B, 0x9F, 0x62, 0x66, 0xA1, 0xD8, 0x52, 0xF7, 0x67, 0x90, 0xCA, 0xD6, 0x4A), high)
    }

    @Test
    fun qmcStaticCipherRoundtrip() {
        val plain = ByteArray(2048) { (it * 31 + 7).toByte() }
        "ID3".toByteArray().copyInto(plain)
        val encrypted = ByteArray(plain.size) { i -> (plain[i].toInt() xor QmcDecoder.mask(i)).toByte() }
        // Force the "no key" tail so the decoder takes the static-cipher path:
        // last four bytes encode a little-endian length >= 0x400 but > remaining size.
        for (i in 0 until 4) {
            val position = encrypted.size - 4 + i
            encrypted[position] = 0x7F
            plain[position] = (0x7F xor QmcDecoder.mask(position)).toByte()
        }

        val decoded = EncryptedAudio.decode("track.qmc0", encrypted)

        assertArrayEquals(plain, decoded.audio)
        assertEquals(".mp3", decoded.extension)
    }

    @Test
    fun qmcWithoutTailKeyReportsFriendlyError() {
        val bytes = ByteArray(64) { it.toByte() }
        "STag".toByteArray().copyInto(bytes, bytes.size - 4)
        val error = assertThrows(BiliException::class.java) {
            EncryptedAudio.decode("track.qmcflac", bytes)
        }
        assertEquals(QmcDecoder.NO_KEY, error.message)
    }

    @Test
    fun qmcV2WithoutValidFooterReportsDamage() {
        val error = assertThrows(BiliException::class.java) {
            EncryptedAudio.decode("song.mflac", ByteArray(32))
        }
        assertEquals(QmcDecoder.DAMAGED, error.message)
    }

    @Test
    fun xmRoundtrip() {
        val plain = "fLaC".toByteArray() + ByteArray(130_987) { (it * 5).toByte() }
        val key = 0x2A
        val offset = 65_539
        val file = ByteArray(16 + plain.size)
        "ifmt".toByteArray().copyInto(file, 0)
        "FLAC".toByteArray().copyInto(file, 4)
        for (i in 8 until 12) file[i] = 0xFE.toByte()
        file[12] = (offset and 0xFF).toByte()
        file[13] = ((offset shr 8) and 0xFF).toByte()
        file[14] = ((offset shr 16) and 0xFF).toByte()
        file[15] = key.toByte()
        plain.copyInto(file, 16, 0, offset)
        for (i in offset until plain.size) {
            file[16 + i] = (((plain[i].toInt() - key) and 0xFF) xor 0xFF).toByte()
        }

        val decoded = EncryptedAudio.decode("song.xm", file)

        assertArrayEquals(plain, decoded.audio)
        assertEquals(".flac", decoded.extension)
        assertStreamedAudio("song.xm", file, ".flac", plain)
    }

    @Test
    fun kwmRoundtrip() {
        val plain = "ID3".toByteArray() + ByteArray(130_987) { (it * 11).toByte() }
        val fileKey = 1234567890123456789L
        val file = ByteArray(0x400 + plain.size)
        "yeelion-kuwo-tme".toByteArray().copyInto(file, 0)
        for (i in 0 until 8) file[0x18 + i] = ((fileKey ushr (8 * i)) and 0xFF).toByte()
        val keyStr = fileKey.toString()
        val trimmed = keyStr.repeat(4).substring(0, 32)
        val preDefined = "MoOtOiTvINGwd2E6n0E1i7L5t2IoOoNk"
        val mask = ByteArray(32) { (preDefined[it].code xor trimmed[it].code).toByte() }
        for (i in plain.indices) {
            file[0x400 + i] = (plain[i].toInt() xor mask[i % 32].toInt()).toByte()
        }

        val decoded = EncryptedAudio.decode("song.kwm", file)

        assertArrayEquals(plain, decoded.audio)
        assertEquals(".mp3", decoded.extension)
        assertStreamedAudio("song.kwm", file, ".mp3", plain)
    }

    @Test
    fun encryptedAudioDetection() {
        assertTrue(EncryptedAudio.isEncrypted("a.ncm", ByteArray(0)))
        assertTrue(EncryptedAudio.isEncrypted("a.kwm", ByteArray(0)))
        assertTrue(EncryptedAudio.isEncrypted("a.xm", ByteArray(0)))
        assertTrue(EncryptedAudio.isEncrypted("a.qmc0", ByteArray(0)))
        assertTrue(EncryptedAudio.isEncrypted("a.mgg", ByteArray(0)))
        assertTrue(EncryptedAudio.isEncrypted("a.uc", ByteArray(0)))
        assertTrue(EncryptedAudio.isEncrypted("a.kgm", ByteArray(0)))
        assertFalse(EncryptedAudio.isUnsupported("a.kgm"))
        assertFalse(EncryptedAudio.isEncrypted("a.mp3", "ID3".toByteArray()))
        assertFalse(EncryptedAudio.isEncrypted("a.flac", "fLaC".toByteArray()))
        assertNull(EncryptedAudio.decodeIfNeeded("a.mp3", "ID3".toByteArray()))
        assertEquals("audio/mpeg", EncryptedAudio.mime(".mp3"))
        assertEquals("audio/flac", EncryptedAudio.mime(".flac"))
        assertEquals("audio/mp4", EncryptedAudio.mime(".m4a"))
    }

    private fun assertStreamedAudio(fileName: String, bytes: ByteArray, extension: String, expected: ByteArray) {
        val directory = java.nio.file.Files.createTempDirectory("audio-stream-test").toFile()
        try {
            val source = java.io.File(directory, fileName).apply { writeBytes(bytes) }
            val (file, meta) = EncryptedAudio.decodeToFile(source, fileName, directory, "out")
            assertEquals("out$extension", file.name)
            assertEquals(extension, meta.extension)
            assertArrayEquals(expected, file.readBytes())
        } finally {
            directory.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ link parsing

    @Test
    fun linkParsesSongs() {
        assertEquals(186016L, NeteaseLink.parseUrl("https://music.163.com/song?id=186016")!!.songId ?: 0L)
        assertEquals(186016L, NeteaseLink.parseUrl("https://music.163.com/#/song?id=186016")!!.songId ?: 0L)
        assertEquals(186016L, NeteaseLink.parseUrl("https://y.music.163.com/m/song?id=186016&userid=123")!!.songId ?: 0L)
        assertEquals(186016L, NeteaseLink.parseUrl("https://y.music.163.com/m/song?userid=999999&id=186016")!!.songId ?: 0L)
        assertEquals(186016L, NeteaseLink.parseUrl("https://y.music.163.com/m/song/186016?userid=999999")!!.songId ?: 0L)
        assertEquals(186016L, NeteaseLink.parseUrl("https://music.163.com/song/186016")!!.songId ?: 0L)
        assertEquals(186016L, NeteaseLink.parseUrl("https://music.163.com/m/song/186016")!!.songId ?: 0L)
        assertEquals(NeteaseKind.Song, NeteaseLink.parseUrl("https://music.163.com/song?id=186016")!!.kind)
        assertEquals(
            "https://music.163.com/song?id=186016",
            NeteaseLink.extractUrl("前导链接 https://example.com/x 和 https://music.163.com/song?id=186016"),
        )
    }

    @Test
    fun linksAllowedIsBilibiliOnlyWhileSupportedIncludesNetease() {
        val url = "https://music.163.com/song?id=186016"
        assertFalse(Links.allowed(url))
        assertTrue(Links.extract(url).isEmpty())
        assertEquals(listOf(url), Links.supported(url))
        assertFalse(AuthRecovery.needsLogin(BiliErrorKind.NeteaseSession.name, SessionState.Guest))
    }

    @Test
    fun linkParsesAlbumsPlaylistsArtists() {
        assertEquals(32311L, NeteaseLink.parseUrl("https://music.163.com/album?id=32311")!!.albumId ?: 0L)
        assertEquals(32311L, NeteaseLink.parseUrl("https://music.163.com/album/32311")!!.albumId ?: 0L)
        assertEquals(24381616L, NeteaseLink.parseUrl("https://music.163.com/#/playlist?id=24381616")!!.playlistId ?: 0L)
        assertEquals(24381616L, NeteaseLink.parseUrl("https://music.163.com/playlist?id=24381616")!!.playlistId ?: 0L)
        assertEquals(6452L, NeteaseLink.parseUrl("https://music.163.com/artist?id=6452")!!.artistId ?: 0L)
        assertEquals(NeteaseKind.Artist, NeteaseLink.parseUrl("https://music.163.com/artist/6452")!!.kind)
    }

    @Test
    fun linkParsesShareText() {
        val share = "分享周杰伦的单曲《夜曲》: https://music.163.com/song?id=186016 (来自@网易云音乐)"
        assertEquals(186016L, NeteaseLink.parse(share)!!.songId ?: 0L)
        assertEquals("https://music.163.com/song?id=186016", NeteaseLink.extractUrl(share))
        assertEquals(186016L, NeteaseLink.parse("看看这个 https://y.music.163.com/m/song?id=186016，很不错")!!.songId ?: 0L)
    }

    @Test
    fun linkAcceptsShortLinks() {
        val short = NeteaseLink.parseUrl("https://163cn.tv/abcdEF")!!
        assertTrue(short.short)
        assertNull(short.kind)
        assertTrue(NeteaseLink.isShort("https://163cn.tv/abcdEF"))
        assertTrue(NeteaseLink.isAllowed("https://163cn.tv/abcdEF"))
        assertEquals("https://music.163.com/playlist?id=123", NeteaseLink.canonical(NeteaseKind.Playlist, 123))
        assertEquals("https://music.163.com/song?id=186016", NeteaseLink.canonical(NeteaseKind.Song, 186016))
    }

    @Test
    fun linkRejectsLookalikesAndUnknownHosts() {
        assertFalse(NeteaseLink.isAllowed("https://music.163.com.evil.com/song?id=1"))
        assertFalse(NeteaseLink.isAllowed("https://163cn.tv.evil.com/x"))
        assertFalse(NeteaseLink.isAllowed("https://example.com/song?id=1"))
        assertNull(NeteaseLink.parseUrl("https://example.com/song?id=1"))
        assertNull(NeteaseLink.parseUrl("https://music.163.com/"))
        assertNull(NeteaseLink.parseUrl("https://music.163.com/artist?id=notanumber"))
        assertNull(NeteaseLink.parse("随便一段没有链接的文字，也没有数字 id"))
    }

    @Test
    fun linkCanonicalUrlAndSourceUrl() {
        val link = NeteaseLink.parseUrl("https://music.163.com/#/song?id=186016")!!
        assertEquals("https://music.163.com/song?id=186016", link.canonicalUrl())
        val item = mediaItem()
        assertEquals("https://music.163.com/song?id=186016", item.canonicalUrl())
    }

    // ------------------------------------------------------------------ quality

    @Test
    fun qualityLevelMapping() {
        assertEquals(999, NeteaseQuality.levelFor(999)!!.code)
        assertEquals("lossless", NeteaseQuality.levelFor(999)!!.level)
        assertEquals("无损", NeteaseQuality.label(999))
        assertEquals(".flac", NeteaseQuality.extension(999))
        assertEquals(".mp3", NeteaseQuality.extension(320))
        assertEquals("flac", NeteaseQuality.encodeType(999))
        assertEquals("mp3", NeteaseQuality.encodeType(320))
        assertNull(NeteaseQuality.levelFor(12345))
        assertEquals("standard", NeteaseQuality.levelFor(128)!!.level)
        assertEquals("jymaster", NeteaseQuality.levelFor(2000)!!.level)
    }

    @Test
    fun qualityVariantsRespectMaxBitrate() {
        val unlimited = NeteaseQuality.variants(mediaItem(maxBitrate = 0))
        assertEquals(listOf(128, 192, 320, 999, 1900, 2000), unlimited.map { it.quality })

        val limited = NeteaseQuality.variants(mediaItem(maxBitrate = 192_000))
        assertEquals(listOf(128, 192), limited.map { it.quality })

        val standardOnly = NeteaseQuality.variants(mediaItem(maxBitrate = 1))
        assertEquals(listOf(128), standardOnly.map { it.quality })
    }

    @Test
    fun qualityDefaultsAndDowngradeChain() {
        assertEquals(320, NeteaseQuality.defaultCode(mediaItem(maxBitrate = 0)))
        assertEquals(192, NeteaseQuality.defaultCode(mediaItem(maxBitrate = 192_000)))
        assertEquals(320, NeteaseQuality.defaultCode(mediaItem(maxBitrate = 320_000)))

        val chain = NeteaseQuality.downgradeChain(999).map { it.code }
        assertEquals(listOf(999, 320, 192, 128), chain)
        assertEquals(listOf(128), NeteaseQuality.downgradeChain(1).map { it.code })
        assertEquals(
            22_477_500L,
            NeteaseQuality.estimatedBytes(999, 180_000L) ?: 0L,
        )
    }

    @Test
    fun homeOutputKeepsSourceQualityIndependentOfMp3Bitrate() {
        val song = mediaItem()
        val original = NeteaseQuality.homeOutput(song, 999, 0)
        assertEquals(".flac", original.extension)
        assertFalse(original.needsProcessor)
        assertEquals(22_477_500L, original.estimatedBytes)
        val template = "{title} {quality}"
        assertEquals("夜曲 无损.flac", FileNaming.render(song, template, extension = original.extension, quality = 999, audio = original))
        assertEquals(listOf(320, 192, 128), AudioOutput.mp3Rates)
        for (rate in AudioOutput.mp3Rates) {
            val output = NeteaseQuality.homeOutput(song, 999, rate)
            assertEquals(original.track, output.track)
            assertTrue(output.needsProcessor)
            assertEquals("audio/mpeg", output.mime)
            assertEquals(".mp3", output.extension)
            assertEquals(180L * rate * 125, output.estimatedBytes)
            val name = FileNaming.render(song, template, extension = output.extension, quality = 999, audio = output)
            assertEquals("夜曲 MP3 ${rate}k.mp3", name)
            val entry = DownloadEntry("test", song, 999, outputFileNameTemplate = template, audioOutput = output)
            assertEquals(name, FileNaming.neteaseDownloadName(entry, output.extension, 320, output))
        }
        val capped = NeteaseQuality.homeOutput(mediaItem(maxBitrate = 192_000, durationMs = 0), 999, 128)
        assertEquals("netease-192", capped.track.id)
        assertEquals(128, capped.mp3Kbps)
        assertNull(capped.estimatedBytes)
    }

    @Test
    fun qualityTrackMetadata() {
        val item = mediaItem()
        val track = NeteaseQuality.trackFor(item, 999)
        assertEquals("netease-999", track.id)
        assertEquals("FLAC", track.codec)
        assertEquals(999, track.bitrate)
        assertEquals("audio/flac", track.container)
        assertEquals(".flac", track.extension)
        assertEquals("夜曲", track.tags!!.title)
        assertEquals("周杰伦", track.tags!!.artist)
        assertEquals("十一月的萧邦", track.tags!!.album)
    }

    // ------------------------------------------------------------------ cookies

    @Test
    fun cookieHeaderFiltersAndDeduplicates() {
        val header = NeteaseCookies.header("MUSIC_U=old; foo=bar; __csrf=token; MUSIC_U=new; _ntes_nuid=abc")
        assertEquals("new", NeteaseCookies.musicU(header))
        assertEquals("token", NeteaseCookies.csrf(header))
        assertFalse(header.contains("foo="))
        assertTrue(header.contains("_ntes_nuid=abc"))
    }

    @Test
    fun cookieAuthRequiresMusicU() {
        assertFalse(NeteaseCookies.hasAuth("__remember_me=true; NMTID=00"))
        assertFalse(NeteaseCookies.hasAuth("MUSIC_U=; __csrf=x"))
        assertTrue(NeteaseCookies.hasAuth("MUSIC_U=abc123; __csrf=x"))
        assertNotNull(NeteaseCookies.musicU("MUSIC_U=abc123"))
        assertNull(NeteaseCookies.musicU("__remember_me=true"))
    }

    @Test
    fun cookieAnonymousDefaultsLookValid() {
        val anonymous = NeteaseCookies.anonymous(java.security.SecureRandom())
        assertTrue(anonymous.startsWith("__remember_me=true; NMTID="))
        assertTrue(Regex("NMTID=[0-9a-f]{32}").containsMatchIn(anonymous))
        assertTrue(Regex("_ntes_nuid=[0-9a-f]{32}").containsMatchIn(anonymous))
        assertFalse(NeteaseCookies.hasAuth(anonymous))
    }

    @Test
    fun cookieImportFromNetscapeFile() {
        val text = """
            # Netscape HTTP Cookie File
            #HttpOnly_.music.163.com	TRUE	/	FALSE	4102444800	MUSIC_U	abc123
            .163.com	TRUE	/	FALSE	0	__csrf	csrf456
            .music.163.com	TRUE	/	FALSE	1000000000	NMTID	expired
            .example.com	TRUE	/	TRUE	0	MUSIC_U	evil
        """.trimIndent()
        val header = NeteaseCookies.fromNetscape(text)
        assertEquals("abc123", NeteaseCookies.musicU(header))
        assertEquals("csrf456", NeteaseCookies.csrf(header))
        assertFalse(header.contains("expired"))
        assertFalse(header.contains("evil"))
    }

    @Test
    fun ncmDecodeToFileStreamsCorrectly() {
        val dir = java.nio.file.Files.createTempDirectory("ncm-stream-test").toFile()
        try {
            val audio = "fLaC".toByteArray() + ByteArray(256) { (it * 13).toByte() }
            val meta = """{"musicName":"晴天","artist":[["周杰伦",1]],"album":"叶惠美","format":"flac"}"""
            val cover = jpegHeader() + ByteArray(32) { it.toByte() }
            val source = java.io.File(dir, "sample.ncm")
            source.writeBytes(ncmFile(audio, meta, cover, ByteArray(16) { (it + 5).toByte() }))

            val (decodedFile, decodedMeta) = EncryptedAudio.decodeToFile(source, "sample.ncm", dir, "out")
            assertEquals(".flac", decodedMeta.extension)
            assertEquals("晴天", decodedMeta.tags.title)
            assertArrayEquals(audio, decodedFile.readBytes())
            assertArrayEquals(cover, requireNotNull(decodedMeta.cover))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ file naming

    @Test
    fun neteaseFileNames() {
        assertEquals("周杰伦 - 夜曲.mp3", FileNaming.renderNetease(mediaItem()))
        val playlistItem = mediaItem(playlistId = "ne:playlist:24381616", index = 1)
        assertEquals("01 周杰伦 - 夜曲.mp3", FileNaming.renderNetease(playlistItem))
        assertEquals("我的歌.mp3", FileNaming.renderNetease(mediaItem(), custom = "我的歌"))
        assertEquals("周杰伦 - 夜曲.flac", FileNaming.renderNetease(mediaItem(), extension = ".flac"))
    }

    // ------------------------------------------------------------------ helpers

    private fun mediaItem(
        playlistId: String? = null,
        maxBitrate: Int = 0,
        durationMs: Long = 180_000L,
        index: Int = 1,
    ): MediaItem = MediaItem(
        id = "ne:186016",
        title = "夜曲",
        partTitle = "周杰伦",
        kind = "netease",
        aid = 0,
        bvid = "",
        cid = 0,
        episodeId = 0,
        index = index,
        cover = "https://p1.music.126.net/cover.jpg?param=500y500",
        partCount = 1,
        music = true,
        playlistId = playlistId,
        sourceUrl = "https://music.163.com/song?id=186016",
        netease = NeteaseSong(
            songId = 186016,
            artist = "周杰伦",
            album = "十一月的萧邦",
            coverUrl = "https://p1.music.126.net/cover.jpg?param=500y500",
            durationMs = durationMs,
            maxBitrate = maxBitrate,
            fee = 0,
        ),
    )

    private fun jpegHeader(): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
        0x00, 0x10, 'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(),
    )

    private fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            append("0123456789abcdef"[value ushr 4])
            append("0123456789abcdef"[value and 0x0F])
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun writeLe32(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }

    /** Builds a synthetic .ncm file following research §A.2/§A.4. */
    private fun ncmFile(
        audio: ByteArray,
        metaJson: String?,
        cover: ByteArray?,
        keyData: ByteArray,
        metaPlainPrefix: String = "music:",
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("CTENFDAM".toByteArray())
        out.write(byteArrayOf(0x01, 0x70))

        val keyBox = NcmDecoder.deriveKeyBox(keyData)
        val keyCipher = NeteaseCrypto.aesEcbEncrypt(
            NcmDecoder.coreKey(),
            NcmDecoder.keyPrefix().toByteArray() + keyData,
        )
        writeLe32(out, keyCipher.size)
        out.write(ByteArray(keyCipher.size) { (keyCipher[it].toInt() xor 0x64).toByte() })

        if (metaJson == null) {
            writeLe32(out, 0)
        } else {
            val inner = NcmDecoder.metaPrefix().toByteArray() +
                Base64.getEncoder().encodeToString(
                    NeteaseCrypto.aesEcbEncrypt(
                        NcmDecoder.metaKey(),
                        (metaPlainPrefix + metaJson).toByteArray(),
                    ),
                ).toByteArray()
            writeLe32(out, inner.size)
            out.write(ByteArray(inner.size) { (inner[it].toInt() xor 0x63).toByte() })
        }

        out.write(ByteArray(4)) // CRC (not validated by the decoder)
        out.write(1) // version
        writeLe32(out, cover?.size ?: 0) // frameLen
        writeLe32(out, cover?.size ?: 0) // imageLen
        cover?.let { out.write(it) }

        out.write(ByteArray(audio.size) { i -> (audio[i].toInt() xor keyBox[i and 0xFF].toInt()).toByte() })
        return out.toByteArray()
    }

    private companion object {
        // research §A.5 KAT-3: 357-byte synthetic NCM file.
        const val NCM_KAT_BASE64 =
            "Q1RFTkZEQU0BcDAAAAAsztXraer7FFUNRb9h3RcdUIub1lm9WMe+MRfL++xYTe/JutsjGMF+hmi0pFY+fl3WAAAAUlVQQwgGGksnDA1EF0MODAcKBRpKWS4BSBJMJSkSClcyMQEkJCVRWwQMBlEzCigIDzVVW1o0ICEGVAUMECAyFSxWK1MpAFISFzoRJw4GJAlbJwxIEy8vVC1TOQwwFTIHKVYHMCEOISsNJyAEEAUQLygFITUPV1onWxZTWycTBCkSJSsMMSkvAjE7IUwhFEwPCEwJC1IJJ1JMNgUoNjtSMFIiDyIxAiUkCjAKDwwxOikyMAYvEwkHFxkGUBESJhQuOQIEWihIEiUHNCkvFQcUFisNVS8JVAAAAAABAAAAAAAAAAAdrtV6/ssKLKPNhuABzmRT1hZrcIZnfwxvsRENjcyWEQX7TtAc+WYmd3ogFcrKYh0D+GLEl6a726fSHd4Wvj5M"
    }
}
