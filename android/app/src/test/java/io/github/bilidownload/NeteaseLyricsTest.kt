package io.github.bilidownload

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NeteaseLyricsTest {
    @Test
    fun mergeMatchesMillisecondsAndExpandsMultipleTimestamps() {
        val original = "[ti:标题]\r\n[00:03.200][00:01.2]原文\r\n[00:02]独白\r\n[00:01.20]原文\r\n"
        val translation = "[00:01.200]Translation\n[00:04.3]Extra line\n[00:03.20]Translation\n"
        val expected = "[ti:标题]\n[00:01.200]原文 / Translation\n[00:02.000]独白\n[00:03.200]原文 / Translation\n[00:04.300]Extra line\n"

        assertEquals(expected, NeteaseLyrics.merge(original, translation))
    }

    @Test
    fun mergeKeepsOriginalUnchangedWithoutTimedTranslations() {
        val original = "[00:01.50]保留原文\r\n"
        for (translation in listOf(null, " ", "[ar:Anonymous]\n没有时间戳", "[00:01.500] \n")) {
            assertEquals(original, NeteaseLyrics.merge(original, translation))
        }
    }

    @Test
    fun fetchesOriginalAndTranslationFromLyricEndpoint() = runBlocking {
        val actual = NeteaseClient.requestLyrics("186016") { url ->
            assertEquals("https://music.163.com/api/song/lyric?id=186016&lv=1&tv=-1", url)
            JSONObject("""{"code":200,"lrc":{"lyric":"[00:01.20]原文\n"},"tlyric":{"lyric":"[00:01.200]Translation\n"}}""")
        }

        assertEquals("[00:01.200]原文 / Translation\n", actual)
    }

    @Test
    fun handlesMissingTranslationsAndLyrics() = runBlocking {
        val untranslated = NeteaseClient.requestLyrics("186016") {
            JSONObject("""{"code":200,"lrc":{"lyric":"[00:01.20]原文\r\n"},"tlyric":null}""")
        }
        assertEquals("[00:01.20]原文\r\n", untranslated)

        val instrumental = NeteaseClient.requestLyrics("186016") {
            JSONObject("""{"code":200,"nolyric":true,"lrc":{"lyric":"[00:00]纯音乐"}}""")
        }
        assertNull(instrumental)
    }
}
