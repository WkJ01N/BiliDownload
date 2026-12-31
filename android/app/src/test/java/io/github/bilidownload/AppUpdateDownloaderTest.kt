package io.github.bilidownload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateDownloaderTest {
    @Test
    fun resolveAndroidApkAssetUsesDirectAssetOrSynthesizesAbiApk() {
        val direct = AppReleaseInfo(
            version = "0.6.3",
            title = "v0.6.3",
            notes = "",
            releaseUrl = "https://github.com/WkJ01N/BiliDownload/releases/tag/v0.6.3",
            downloadUrl = "https://github.com/WkJ01N/BiliDownload/releases/download/v0.6.3/BiliDownload-0.6.3-arm64-v8a.apk",
            publishedAt = null,
            assetName = "BiliDownload-0.6.3-arm64-v8a.apk",
            assetBytes = 30_000_000L,
        )
        val (url1, name1) = AppUpdateDownloader.resolveAndroidApkAsset(direct, listOf("arm64-v8a"))
        assertEquals(direct.downloadUrl, url1)
        assertEquals("BiliDownload-0.6.3-arm64-v8a.apk", name1)

        val fallback = AppReleaseInfo(
            version = "0.6.3",
            title = "v0.6.3",
            notes = "",
            releaseUrl = "https://github.com/WkJ01N/BiliDownload/releases/tag/v0.6.3",
            downloadUrl = "https://github.com/WkJ01N/BiliDownload/releases/tag/v0.6.3",
            publishedAt = null,
        )
        val (url2, name2) = AppUpdateDownloader.resolveAndroidApkAsset(fallback, listOf("armeabi-v7a"))
        assertEquals("https://github.com/WkJ01N/BiliDownload/releases/download/v0.6.3/BiliDownload-0.6.3-armeabi-v7a.apk", url2)
        assertEquals("BiliDownload-0.6.3-armeabi-v7a.apk", name2)
    }

    @Test
    fun buildRoutesOrdersProxyDirectAndCnMirrorsAppropriately() {
        val asset = "https://github.com/WkJ01N/BiliDownload/releases/download/v0.6.3/BiliDownload-0.6.3-arm64-v8a.apk"
        val defaultNet = NetworkSettings.restore("System", "", "")

        val withProxy = AppUpdateDownloader.buildRoutes(asset, UpdateDownloadChannel.Auto, null, defaultNet, proxyActiveOverride = true)
        assertFalse(withProxy.first().isMirror)
        assertEquals("github-direct", withProxy.first().id)

        val withoutProxy = AppUpdateDownloader.buildRoutes(asset, UpdateDownloadChannel.Auto, null, defaultNet, proxyActiveOverride = false)
        assertTrue(withoutProxy.first().isMirror)
        assertEquals("github-direct", withoutProxy.last().id)

        val custom = AppUpdateDownloader.buildRoutes(asset, UpdateDownloadChannel.CustomMirror, "https://mirror.example.com", defaultNet)
        assertEquals(1, custom.size)
        assertEquals("https://mirror.example.com/$asset", custom.first().url)

        assertNull(AppUpdateDownloader.normalizeMirrorPrefix("http://insecure.example.com"))
        assertEquals("https://mirror.example.com/", AppUpdateDownloader.normalizeMirrorPrefix("https://mirror.example.com"))
    }
}
