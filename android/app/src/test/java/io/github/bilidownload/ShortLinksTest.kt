package io.github.bilidownload
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.*
class ShortLinksTest {
    @Test fun liveRoomsSuggestPublishedReplaysAfterShortLinkExpansion() = runBlocking {
        val resolver = ShortLinks(request = { RedirectResponse(302, "https://live.bilibili.com/123?from=share") })
        for (source in listOf("https://b23.tv/live", "http://LIVE.bilibili.com/blanc/123", "https://m.live.bilibili.com/123")) {
            val expanded = resolver.expand(Links.extract(source).single())
            val error = assertThrows(BiliException::class.java) { BiliApi.resolvedUri(expanded) }
            assertTrue(error.message.orEmpty().contains("直播间"))
            assertTrue(error.message.orEmpty().contains("暂不支持"))
            assertTrue(error.message.orEmpty().contains("已发布回放"))
        }
        val replay = "https://www.bilibili.com/video/av42?from=live.bilibili.com"
        assertEquals(replay, BiliApi.resolvedUri(replay).toString())
    }

    @Test fun upgradesHttpDefaultPortOnEveryHopAndPreservesEscaping() = runBlocking {
        val requests = mutableListOf<String>()
        val resolver = ShortLinks(request = { url ->
            requests += url
            if (requests.size == 1) RedirectResponse(302, "http://b23.tv:80/b%2Fc")
            else RedirectResponse(302, "http://www.bilibili.com:80/video/av42?token=%2B%3D#p2")
        })
        val expected = "https://www.bilibili.com/video/av42?token=%2B%3D#p2"
        assertEquals(expected, resolver.expand("http://b23.tv:80/a"))
        assertEquals(expected, resolver.expand("https://b23.tv/a"))
        assertEquals(listOf("https://b23.tv/a", "https://b23.tv/b%2Fc"), requests)
    }

    @Test fun rejectsNonDefaultPortBeforeChangingScheme() = runBlocking {
        val resolver = ShortLinks(request = { RedirectResponse(302, "http://www.bilibili.com:443/video/av42") })
        assertTrue(runCatching { resolver.expand("http://b23.tv:80/a") }.exceptionOrNull() is BiliException)
    }

    @Test fun cachedRedirectRetainsPageAndExpires() = runBlocking {
        var calls=0; var time=0L
        val resolver=ShortLinks(request={ calls++; RedirectResponse(302,"https://www.bilibili.com/video/BV1xx411c7mD?p=2") }, clock={time})
        repeat(2) { assertTrue(resolver.expand("https://b23.tv/link").endsWith("p=2")) }; assertEquals(1,calls)
        time=600001; resolver.expand("https://b23.tv/link"); assertEquals(2,calls)
    }
    @Test fun rejectsLoopsAndExternalHosts() = runBlocking {
        listOf("https://b23.tv/link","https://example.com/video/BV1xx411c7mD").forEach { target ->
            val resolver=ShortLinks(request={ RedirectResponse(302,target) })
            assertTrue(runCatching { resolver.expand("https://b23.tv/link") }.exceptionOrNull() is BiliException)
        }
    }
    @Test fun relativeRedirectAndNoFailedCache() = runBlocking {
        var calls=0
        val resolver=ShortLinks(request={ url -> calls++; if(calls==1) throw BiliException("请求受限",BiliErrorKind.RequestRestricted); RedirectResponse(302,if(url.endsWith("start")) "/end" else "https://www.bilibili.com/bangumi/play/ep2") })
        assertTrue(runCatching { resolver.expand("https://b23.tv/start") }.isFailure)
        assertTrue(resolver.expand("https://b23.tv/start").endsWith("ep2")); assertEquals(3,calls)
    }
    @Test fun propagatesCancellation() = runBlocking {
        val resolver=ShortLinks(request={ delay(10000); RedirectResponse(302,null) })
        val work=async { resolver.expand("https://b23.tv/link") }; yield(); work.cancel()
        assertTrue(runCatching { work.await() }.exceptionOrNull() is CancellationException)
    }

    @Test fun expandsBili2233AndPortableLinks() = runBlocking {
        val hops = mutableListOf<String>()
        val resolver = ShortLinks(request = { url ->
            hops += url
            if (url.contains("bili2233.cn")) RedirectResponse(302, "https://b23.tv/next")
            else RedirectResponse(302, "https://www.bilibili.com/video/BV1hJ1vzjEs9?p=1")
        })
        val extracted = Links.extract("【觉醒了前世记忆-哔哩哔哩】 https://bili2233.cn/gM621C5").single()
        assertEquals("https://www.bilibili.com/video/BV1hJ1vzjEs9?p=1", resolver.expand(extracted))
        assertEquals(listOf("https://bili2233.cn/gM621C5", "https://b23.tv/next"), hops)
        assertEquals("https://bili2233.cn/gM621C5", PortableLinks.canonical("https://bili2233.cn/gM621C5?share_medium=android", allowShort = true))
    }
}
