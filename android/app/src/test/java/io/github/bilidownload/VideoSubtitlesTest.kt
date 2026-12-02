package io.github.bilidownload

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoSubtitlesTest {
    @Test
    fun formatsSortedCuesAndSkipsInvalidRows() {
        val captions = JSONObject("""
            {"body":[
              {"from":3661.009,"to":3662,"content":"后一条"},
              {"from":0.0015,"to":2.051,"content":"第一行\r\n\r\n 第二行 "},
              {"from":1,"to":0,"content":"倒序"},
              {"from":1,"to":2,"content":"   "},
              {"from":-2,"to":3,"content":"非法时间"},
              null
            ]}
        """.trimIndent())

        assertEquals("1\n00:00:00,002 --> 00:00:02,051\n第一行\n第二行\n\n" +
            "2\n01:01:01,009 --> 01:01:02,000\n后一条\n\n", VideoSubtitles.toSrt(captions))
        assertNull(VideoSubtitles.toSrt(JSONObject("""{"body":[]}""")))
    }

    @Test
    fun selectsChineseThenEnglishThenOriginal() {
        val languages = listOf("fr", "ja", "en-US", "ai-zh", "zh-Hant")
        assertEquals(languages.reversed(), languages.sortedBy {
            VideoSubtitles.languageRank(it, "ja", it.startsWith("ai-"))
        })
    }

    @Test
    fun acceptsOnlyBiliCaptionHosts() {
        assertEquals("https://aisubtitle.hdslb.com/a.json",
            VideoSubtitles.biliCaptionUri("//aisubtitle.hdslb.com/a.json").toString())
        assertNull(VideoSubtitles.biliCaptionUri("https://hdslb.com.invalid/a.json"))
        assertNull(VideoSubtitles.biliCaptionUri("https://user@aisubtitle.hdslb.com/a.json"))
        assertNull(VideoSubtitles.biliCaptionUri("https://aisubtitle.hdslb.com:8443/a.json"))
    }
}
