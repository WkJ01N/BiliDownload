package io.github.bilidownload

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.CopyOption
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

class EncryptedAudioTest {
    @Test fun canceledStreamingDecodePreservesPriorOutputAndRemovesStaging() {
        val root = Files.createTempDirectory("audio-cancel").toFile()
        try {
            val source = root.resolve("input.mp3").apply { writeBytes(ByteArray(512 * 1024)) }
            val target = root.resolve("out.mp3").apply { writeText("prior") }
            var reads = 0
            assertThrows(kotlinx.coroutines.CancellationException::class.java) {
                EncryptedAudio.decodeToFile(source, source.name, root, "out") {
                    if (++reads == 5) throw kotlinx.coroutines.CancellationException("stop")
                }
            }
            assertEquals("prior", target.readText())
            assertEquals(setOf(source, target), root.listFiles()?.toSet())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun replacesExistingDecodedFileWhenAtomicMoveIsUnsupported() {
        val directory = Files.createTempDirectory("audio-nonatomic-test").toFile()
        try {
            val staged = File(directory, "decoded.tmp").apply { writeText("decoded audio") }.toPath()
            val target = File(directory, "out.flac").apply { writeText("old audio") }.toPath()
            val attempts = mutableListOf<List<CopyOption>>()
            moveDecodedAudio(staged, target) { from, to, options ->
                attempts += options.toList()
                if (StandardCopyOption.ATOMIC_MOVE in options) {
                    throw AtomicMoveNotSupportedException(from.toString(), to.toString(), "test filesystem")
                }
                Files.move(from, to, *options)
            }

            assertEquals(listOf(listOf(StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE),
                listOf(StandardCopyOption.REPLACE_EXISTING)), attempts)
            assertEquals("decoded audio", target.toFile().readText())
            assertFalse(Files.exists(staged))
        } finally {
            directory.deleteRecursively()
        }
    }
    @Test
    fun qmcKeyMatchesUpstreamKnownAnswer() {
        // unlock-music testdata/mflac_map_key_raw.bin and mflac_map_key.bin
        val ekey = "eXc3eFdPeU6+3f7GVeF35bMpIEIQj5JWOWt7G+jsR68Hx3BUFBavkTQ8dpPdP0XBIwPe+OfdsnTGVQq" +
            "Pyg3GCtQSrkgA0mwSQdr4DPzKLkEZFX+Cf1V6ChyipOuC6KT37eAxWMdV1UHf9/OCvydr1dc6SWK1ijRUcP6IAHQhiB" +
            "+mZLay7XXrSPo32WjdBkn9c9sa2SLtI48atj5kfZ4oOq6QGeld2JA3Z+3wwCe6uTHthKaEHY8ufDYodEe3qqrjYpzkdx55p" +
            "CtxCQa1JiNqFmJigWm4m3CDzhuJ7YqnjbD+mXxLi7BP1+z4L6nccE2h+DGHVqpGjR9+4LBpe4WHB4DrAzVp2qQRRQJxeHd1v88="
        assertEquals("9e6c9310741ec3c90d233aa0cdd39158c76057e5ad204e4cb6868d586da32d66", sha256(QmcDecoder.deriveKey(ekey)))
    }

    @Test
    fun qmcV2MapEncV2QTagRoundTripAcrossBufferBoundary() {
        val expectedKey = NeteaseCrypto.unhex("172a3d506376899cafc2d5e8fb0e2134475a6d8093a6b9cc")
        val ekey = "UVFNdXNpYyBFbmNWMixLZXk6/UgKbjocHn4C40+xwLuC/zxN7DZpfQMTrpqPn7/P83zSxnHY90PV9qorqc7" +
            "Yn2RG0F4VOavFByTS7qivWSTBTQXiKDQbyJxBAfVPtuSKxz5fbthcgCVprQ=="
        assertArrayEquals(expectedKey, QmcDecoder.deriveKey(ekey))
        val audio = audioFixture("OggS")
        val cipher = audio.copyOf().also { QmcDecoder.applyMap(it, it.size, 0, expectedKey) }
        assertEquals("04aca34f3173883e2989d280afd07694fc373bc922eff2b28c57111c532dc2fc", sha256(cipher))
        val tag = "$ekey,song,1".toByteArray()

        assertStreamedAudio("sample.mgg1", cipher + tag + ByteBuffer.allocate(4).putInt(tag.size).array() + "QTag".toByteArray(), ".ogg", audio)
    }

    @Test
    fun qmcV2Rc4LegacyFooterRoundTripAcrossSegmentAndBufferBoundaries() {
        val expectedKey = ByteArray(320) { ((it * 73 + 17) % 255 + 1).toByte() }
        val ekey = "Eluk7TeAyRMJQRU0LWVZ9AOIog+GJbZLU9jhLLSIW+a7Ow/sjQvuusiV4figNbIOXqA0UogW9ct+/8GN95sbqtJp" +
            "McmyoppzbhBqUe1tuz6d3OTteAPpt/VQTLeLR5JDGNqi8VPtJ7BCZpmYigqjJF2EUtPMqEl9/F2c0QqSJllfQclCT2alZ5e" +
            "wsVKej3L0r08vw/o5iaO+ks4vMk2+80JP8Ic0mS/plYO3KzFZczjgEVSiQBJE2gHrjQ/dCivW9eD0PazTExKLswLg9k2d0h" +
            "7ygF7oKzz6RMmHkweOeLMsaIKou0sAnsrIhz9GsuVLQa6ql0XLd2jNZWlBD072bXCXqppMN3X78/TDSqVpOP7Jpg1ol+q3C" +
            "9vbWC8fJfzBmbNJAoRHKN4sl7gPtyCF1URTNbP5p1KGtOH6FePSQP2o8OyzPBnKOTimHy7HjU9R"
        assertArrayEquals(expectedKey, QmcDecoder.deriveKey(ekey + "\u0000\u0000"))
        val audio = audioFixture("fLaC")
        val cipher = audio.copyOf().also { QmcDecoder.Rc4Cipher(expectedKey).apply(it, it.size, 0) }
        // Independently verify segment 1 (offset 5120) uses & 0x1FF skip (matching C# QmcDecoder & unlock-music).
        var hash = 1L
        for (b in expectedKey) {
            val v = b.toUByte().toLong()
            if (v == 0L) continue
            val next = (hash * v) and 0xFFFFFFFFL
            if (next <= hash) break
            hash = next
        }
        val seed = IntArray(expectedKey.size) { it and 0xFF }
        var j0 = 0
        for (i in seed.indices) {
            j0 = (seed[i] + j0 + expectedKey[i].toUByte().toInt()) % expectedKey.size
            val t = seed[i]; seed[i] = seed[j0]; seed[j0] = t
        }
        val seg1Raw = (hash / (2.0 * expectedKey[1].toUByte().toDouble()) * 100.0).toLong()
        assertNotEquals((seg1Raw % expectedKey.size).toInt(), (seg1Raw and 0x1FFL).toInt())
        val skip = (seg1Raw and 0x1FFL).toInt()
        var a = 0; var c = 0
        for (i in 0..skip) {
            a = (a + 1) % seed.size
            c = (seed[a] + c) % seed.size
            val t = seed[a]; seed[a] = seed[c]; seed[c] = t
        }
        val expectedByte5120 = (audio[5120].toInt() xor seed[(seed[a] + seed[c]) % seed.size]).toByte()
        assertEquals(expectedByte5120, cipher[5120])
        val footerSize = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(ekey.length).array()

        assertStreamedAudio("sample.mflac0", cipher + ekey.toByteArray() + footerSize, ".flac", audio)
    }

    @Test
    fun ucRoundTripSniffsDecryptedAudioHeader() {
        val audio = audioFixture("fLaC")
        val encrypted = ByteArray(audio.size) { (audio[it].toInt() xor 0xA3).toByte() }
        assertStreamedAudio("sample.UC", encrypted, ".flac", audio)
    }

    @Test
    fun damagedFilesReportFormatErrorsAndLeaveNoStagingOutput() {
        val directory = Files.createTempDirectory("audio-damage-test").toFile()
        try {
            val original = File(directory, "out.flac").apply { writeText("existing audio") }
            val invalidKey = "invalid*,song,1".toByteArray()
            val invalidQTag = ByteArray(16) + invalidKey +
                ByteBuffer.allocate(4).putInt(invalidKey.size).array() + "QTag".toByteArray()
            val cases = listOf(
                Triple("short.mgg", "QTag".toByteArray(), QmcDecoder.DAMAGED),
                Triple("large.mflac", ByteArray(16) + byteArrayOf(0, 1, 0, 1) + "QTag".toByteArray(), QmcDecoder.DAMAGED),
                Triple("key.mgg0", invalidQTag, QmcDecoder.DAMAGED),
                Triple("empty.uc", ByteArray(0), EncryptedAudio.UC_DAMAGED),
                Triple("unknown.uc", ByteArray(32), EncryptedAudio.UC_DAMAGED),
                Triple("short.xm", "ifmtFLAC".toByteArray() + ByteArray(4) { 0xFE.toByte() }, XmDecoder.DAMAGED),
                Triple("short.kwm", "yeelion-kuwo-tme".toByteArray(), KwmDecoder.DAMAGED)
            )
            for ((fileName, bytes, error) in cases) {
                val source = File(directory, fileName).apply { writeBytes(bytes) }
                val exception = assertThrows(BiliException::class.java) {
                    EncryptedAudio.decodeToFile(source, fileName, directory, "out")
                }
                assertEquals(error, exception.message)
                assertEquals(setOf("out.flac", fileName), directory.list().orEmpty().toSet())
                assertEquals("existing audio", original.readText())
                source.delete()
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun kugouKgmAndVprMatchKnownAnswer() {
        val headerTail = NeteaseCrypto.unhex(
            "40000000030000000100000000000000000000000000000000000000000102030405060708090a0b0c0d0e0f00000000"
        )
        val ciphertext = NeteaseCrypto.unhex(
            "90e659aef4b87f827ac0003bd42c6b143f11b8bb92a2acb10674f2be57c270cf95b8d209c7c4b6623508464cd2419ed4"
        )
        val audio = ByteArray(48) { it.toByte() }.also { "fLaC".toByteArray().copyInto(it) }
        val kgm = NeteaseCrypto.unhex("7cd532eb86027f4ba8afa68e0fff9914") + headerTail + ciphertext
        val vprDiff = byteArrayOf(
            0x25, 0xDF.toByte(), 0xE8.toByte(), 0xA6.toByte(), 0x75, 0x1E, 0x75, 0x0E,
            0x2F, 0x80.toByte(), 0xF3.toByte(), 0x2D, 0xB8.toByte(), 0xB6.toByte(), 0xE3.toByte(), 0x11,
            0x00
        )
        val vprCiphertext = ByteArray(ciphertext.size) { i ->
            val d = vprDiff[i % vprDiff.size].toInt()
            (ciphertext[i].toInt() xor d xor (d shl 4)).toByte()
        }
        val vpr = NeteaseCrypto.unhex("0528bc96e9e45a4391aabdd07af53631") + headerTail + vprCiphertext
        assertStreamedAudio("sample.kgma", kgm, ".flac", audio)
        assertStreamedAudio("sample.vpr", vpr, ".flac", audio)
        assertThrows(BiliException::class.java) {
            EncryptedAudio.decode("wrong.vpr", NeteaseCrypto.unhex("0528bc96e9e45a4391aabdd07af53631") + headerTail + ciphertext)
        }

        val v5 = kgm.copyOf().also { it[0x14] = 5 }
        val v5Error = assertThrows(BiliException::class.java) { EncryptedAudio.decode("new.kgm", v5) }
        assertEquals(KgmDecoder.DATABASE_KEY, v5Error.message)
        val truncated = kgm.copyOf(0x3B)
        val shortError = assertThrows(BiliException::class.java) { EncryptedAudio.decode("short.kgm", truncated) }
        assertEquals(KgmDecoder.DAMAGED, shortError.message)
    }

    private fun audioFixture(magic: String): ByteArray =
        ByteArray(65_553) { (it * 31 + 7).toByte() }.also { magic.toByteArray().copyInto(it) }

    private fun sha256(bytes: ByteArray): String = NeteaseCrypto.hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun assertStreamedAudio(fileName: String, encrypted: ByteArray, extension: String, expected: ByteArray) {
        val directory = Files.createTempDirectory("audio-stream-test").toFile()
        try {
            val source = File(directory, fileName).apply { writeBytes(encrypted) }
            val (file, meta) = EncryptedAudio.decodeToFile(source, fileName, directory, "out")
            assertEquals("out$extension", file.name)
            assertEquals(extension, meta.extension)
            assertArrayEquals(expected, file.readBytes())
        } finally {
            directory.deleteRecursively()
        }
    }
}
