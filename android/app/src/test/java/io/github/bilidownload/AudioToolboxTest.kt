package io.github.bilidownload

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AudioToolboxTest {
    @Test
    fun muxesOptionalAudioAndAssByCopyIntoMatroska() {
        val video = File("输入 文件.mp4")
        val ass = File("弹幕 文件.ass")
        val output = File("内嵌 弹幕.mkv")
        assertEquals(listOf(
            "-hide_banner", "-nostdin", "-loglevel", "error", "-y",
            "-protocol_whitelist", "file", "-i", video.absolutePath,
            "-protocol_whitelist", "file", "-i", ass.absolutePath,
            "-map", "0:v:0", "-map", "0:a?", "-map", "1:s:0", "-c", "copy",
            "-metadata:s:s:0", "language=chi", "-metadata:s:s:0", "title=B站弹幕",
            "-disposition:s:0", "default", "-f", "matroska", output.absolutePath,
        ), mkvDanmakuArguments(video, ass, output))
    }

    @Test
    fun buildsLocalTranscodeOptionsForEveryOutput() {
        val base = listOf("-map", "0:a:0", "-vn", "-sn", "-dn", "-map_metadata", "0", "-c:a")
        val formats = mapOf(
            LocalAudioFormat.Mp3_320 to ("mp3" to listOf("libmp3lame", "-b:a", "320k", "-ac", "2")),
            LocalAudioFormat.Mp3_192 to ("mp3" to listOf("libmp3lame", "-b:a", "192k", "-ac", "2")),
            LocalAudioFormat.Mp3_128 to ("mp3" to listOf("libmp3lame", "-b:a", "128k", "-ac", "2")),
            LocalAudioFormat.Flac to ("flac" to listOf("flac")),
            LocalAudioFormat.M4a to ("mp4" to listOf("aac", "-b:a", "256k", "-movflags", "+faststart")),
            LocalAudioFormat.Wav to ("wav" to listOf("pcm_s16le")),
            LocalAudioFormat.Ogg to ("ogg" to listOf("vorbis", "-strict", "experimental", "-q:a", "5", "-ac", "2")),
        )
        for ((format, expected) in formats) {
            assertEquals(expected.first, format.muxer)
            assertEquals(base + expected.second, format.ffmpegOptions())
        }
        assertThrows(IllegalArgumentException::class.java) { LocalAudioFormat.Original.ffmpegOptions() }
    }

    @Test
    fun derivesReplayGainFromOnlyTheFinalInputMeasurements() {
        val log = """
            Stream mapping: stream #0:0 -> #0:0
            {"input_i":"-7.5","input_tp":"1.2"}
            [Parsed_loudnorm] Results
            {
                "input_i" : "-15.35",
                "input_tp" : "-1.00",
                "output_i" : "-18.01",
                "output_tp" : "-2.0"
            }
        """.trimIndent()
        val result = requireNotNull(LocalReplayGain.parse(log))
        assertEquals(-2.65, result.gainDb, 0.001)
        assertEquals(0.89125094, result.peak, 0.00000001)
        val tags = result.tags()
        assertArrayEquals(arrayOf("-2.65 dB"), tags["REPLAYGAIN_TRACK_GAIN"])
        assertArrayEquals(arrayOf("0.89125094"), tags["REPLAYGAIN_TRACK_PEAK"])
    }

    @Test
    fun ignoresSilentIncompleteAndNonFiniteReplayGain() {
        assertNull(LocalReplayGain.parse("""{"input_i":"-inf","input_tp":"-inf"}"""))
        assertNull(LocalReplayGain.parse("""{"input_i":"-12.0","output_tp":"-1.0"}"""))
        assertNull(LocalReplayGain.parse("""{"input_i":"NaN","input_tp":"-1.0"}"""))
        assertNull(LocalReplayGain.parse("""log with no measure block"""))
        assertEquals("+2.00 dB", LocalReplayGain.parse("""{"input_i":-20,"input_tp":0}""")
            ?.tags()?.get("REPLAYGAIN_TRACK_GAIN")?.single())
    }

    @Test
    fun editingSelectedTagFieldsPreservesOtherPropertiesAndUnchangedArtistList() {
        val props = hashMapOf(
            "TITLE" to arrayOf("原歌名"),
            "ARTIST" to arrayOf("甲", "乙"),
            "ALBUM" to arrayOf("旧专辑"),
            "LYRICS" to arrayOf("歌词"),
            "REPLAYGAIN_ALBUM_GAIN" to arrayOf("-2.00 dB"),
        )
        val tags = LocalAudioTags.from(props)
        assertEquals("甲 / 乙", tags.artist)
        tags.copy(title = " 新歌名 ", album = "").applyTo(props)
        assertArrayEquals(arrayOf("新歌名"), props["TITLE"])
        assertArrayEquals(arrayOf("甲", "乙"), props["ARTIST"])
        assertFalse(props.containsKey("ALBUM"))
        assertTrue(props.containsKey("LYRICS"))
        assertTrue(props.containsKey("REPLAYGAIN_ALBUM_GAIN"))
    }

    @Test
    fun audioTagSnapshotRejectsDifferentLength() {
        val original = AudioFileSnapshot(1024, 500L)
        original.requireUnchanged(AudioFileSnapshot(1024, 500L))
        assertThrows(BiliException::class.java) {
            original.requireUnchanged(AudioFileSnapshot(1025, 500L))
        }
    }

    @Test
    fun audioTagSnapshotRejectsSameLengthModification() {
        val original = AudioFileSnapshot(1024, 500L)
        assertThrows(BiliException::class.java) {
            original.requireUnchanged(AudioFileSnapshot(1024, 501L))
        }
    }
}
