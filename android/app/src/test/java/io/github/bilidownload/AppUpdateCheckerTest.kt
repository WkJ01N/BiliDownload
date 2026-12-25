package io.github.bilidownload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckerTest {
    @Test
    fun compareVersionsHandlesMultiDigitAndPreRelease() {
        assertEquals(0, AppUpdateChecker.compareVersions("v0.5.5", "0.5.5"))
        assertTrue(AppUpdateChecker.compareVersions("0.5.10", "0.5.9") > 0)
        assertTrue(AppUpdateChecker.compareVersions("0.6.0", "0.5.9") > 0)
        assertTrue(AppUpdateChecker.compareVersions("0.5.5", "0.5.5-beta1") > 0)
        assertTrue(AppUpdateChecker.compareVersions("0.5.4", "0.5.5") < 0)
    }

    @Test
    fun parseReleaseJsonPicksMatchingAbiApkAndDetectsUpdate() {
        val json = """
            {
              "tag_name": "v0.5.6",
              "name": "BiliDownload 0.5.6",
              "body": "修复若干问题",
              "html_url": "https://github.com/WkJ01N/BiliDownload/releases/tag/v0.5.6",
              "assets": [
                {
                  "name": "BiliDownload-0.5.6-armeabi-v7a.apk",
                  "browser_download_url": "https://github.com/WkJ01N/BiliDownload/releases/download/v0.5.6/BiliDownload-0.5.6-armeabi-v7a.apk"
                },
                {
                  "name": "BiliDownload-0.5.6-arm64-v8a.apk",
                  "browser_download_url": "https://github.com/WkJ01N/BiliDownload/releases/download/v0.5.6/BiliDownload-0.5.6-arm64-v8a.apk"
                }
              ]
            }
        """.trimIndent()

        val result = AppUpdateChecker.parseReleaseJson(json, "0.5.5", listOf("arm64-v8a", "armeabi-v7a"))
        assertTrue(result is AppUpdateCheckState.UpdateAvailable)
        val available = result as AppUpdateCheckState.UpdateAvailable
        assertEquals("0.5.6", available.latest.version)
        assertTrue(available.latest.downloadUrl.endsWith("arm64-v8a.apk"))

        val upToDate = AppUpdateChecker.parseReleaseJson(json, "0.5.6", listOf("arm64-v8a"))
        assertTrue(upToDate is AppUpdateCheckState.UpToDate)
    }

    @Test
    fun validateGithubUrlRejectsNonGithubAndHttp() {
        assertNull(AppUpdateChecker.validateGithubUrl("http://github.com/WkJ01N/BiliDownload"))
        assertNull(AppUpdateChecker.validateGithubUrl("https://evil.example.com/a.apk"))
        assertEquals(
            "https://github.com/WkJ01N/BiliDownload/releases/tag/v0.5.5",
            AppUpdateChecker.validateGithubUrl("https://github.com/WkJ01N/BiliDownload/releases/tag/v0.5.5"),
        )
    }

    @Test
    fun redirectFallbackAndCnProxyRoutesAndStartupPromptPolicy() {
        assertTrue(AppUpdateChecker.routes.any { it.url.contains("gh-proxy.com") })
        assertTrue(AppUpdateChecker.routes.any { it.kind == AppUpdateChecker.RouteKind.WebLatestRedirect })

        val redirectState = AppUpdateChecker.parseReleaseRedirectLocation(
            "https://gh-proxy.com/https://github.com/WkJ01N/BiliDownload/releases/tag/v0.5.6",
            "0.5.5",
        )
        assertTrue(redirectState is AppUpdateCheckState.UpdateAvailable)
        val available = redirectState as AppUpdateCheckState.UpdateAvailable
        assertEquals("0.5.6", available.latest.version)
        assertEquals("https://github.com/WkJ01N/BiliDownload/releases/tag/v0.5.6", available.latest.releaseUrl)
        assertEquals("https://github.com/WkJ01N/BiliDownload/releases/tag/v0.5.6", available.latest.downloadUrl)

        assertEquals(available.latest, AppUpdatePromptPolicy.shouldShowStartupBanner(available, null))
        assertNull(AppUpdatePromptPolicy.shouldShowStartupBanner(available, "0.5.6"))
        assertNull(AppUpdatePromptPolicy.shouldShowStartupBanner(available, "v0.5.6"))
        assertEquals(available.latest, AppUpdatePromptPolicy.shouldShowStartupBanner(available, "0.5.5"))
        assertNull(AppUpdatePromptPolicy.shouldShowStartupBanner(AppUpdateCheckState.Failed("timeout"), null))
    }
}
