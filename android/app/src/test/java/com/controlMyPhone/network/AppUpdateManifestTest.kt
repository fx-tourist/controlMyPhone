package com.controlMyPhone.network

import org.junit.Assert.*
import org.junit.Test

class AppUpdateManifestTest {
    private fun manifest(
        code: Int = 27,
        url: String = "https://control.example.invalid/downloads/controlmyphone-latest.apk"
    ) = """{"available":true,"versionCode":$code,"versionName":"2.1.$code","downloadUrl":"$url","releaseNotes":"隐藏提示与更新检测","futureField":true}"""

    @Test
    fun publishedReleaseUsesNumericVersionAndPreservesDownload() {
        val release = requireNotNull(AppUpdateManifest.parse(manifest(100)))
        assertTrue(release.isNewerThan(99))
        assertFalse(release.isNewerThan(100))
        assertFalse(release.isNewerThan(101))
        assertEquals("2.1.100", release.versionName)
        assertTrue(release.downloadUrl.endsWith(".apk"))
        assertEquals("隐藏提示与更新检测", release.releaseNotes)
    }

    @Test
    fun unpublishedReleaseDoesNotPromptForUpdate() {
        assertNull(AppUpdateManifest.parse("""{"available":false}"""))
    }

    @Test
    fun invalidVersionsAndMalformedResponsesAreRejected() {
        for (body in listOf(manifest(0), manifest(-1), "{}", "[]", "not json",
            """{"available":true,"versionCode":27,"versionName":"","downloadUrl":"https://control.example.invalid/a.apk"}""")) {
            assertThrows(Exception::class.java) { AppUpdateManifest.parse(body) }
        }
    }

    @Test
    fun onlyOfficialHttpsDownloadsAreAccepted() {
        val invalidUrls = listOf(
            "http://control.example.invalid/a.apk",
            "https://control.example.invalid.evil.example/a.apk",
            "https://evil.example/a.apk",
            "https://user@control.example.invalid/a.apk",
            "https://control.example.invalid:8443/a.apk",
            "javascript:alert(1)",
            "https://control.example.invalid/a.apk#fragment"
        )
        for (url in invalidUrls) {
            assertThrows("Should reject $url", Exception::class.java) { AppUpdateManifest.parse(manifest(url = url)) }
        }
    }
}
