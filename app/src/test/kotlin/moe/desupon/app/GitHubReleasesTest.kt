package moe.desupon.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GitHubReleasesTest {
    @Test
    fun `release parser selects the requested ABI and ignores drafts`() {
        val body = """
            [
              {
                "tag_name": "v0.3.0",
                "html_url": "https://github.com/nerodono/desupon/releases/tag/v0.3.0",
                "draft": true,
                "assets": [{"name":"desupon-arm64-v8a-release.apk","browser_download_url":"https://github.com/draft.apk","size":100}]
              },
              {
                "tag_name": "v0.2.0",
                "html_url": "https://github.com/nerodono/desupon/releases/tag/v0.2.0",
                "prerelease": true,
                "assets": [
                  {"name":"desupon-armeabi-v7a-release.apk","browser_download_url":"https://github.com/v7a.apk","size":200},
                  {"name":"desupon-arm64-v8a-release.apk","browser_download_url":"https://github.com/arm64.apk","size":300,"digest":"sha256:${"ab".repeat(32)}"}
                ]
              }
            ]
        """.trimIndent()

        val parsed = parseGitHubReleases(body, "arm64-v8a")
        assertEquals(1, parsed.size)
        assertEquals("0.2.0", parsed.single().version)
        assertEquals("https://github.com/arm64.apk", parsed.single().downloadUrl)
        assertEquals(300, parsed.single().size)
        assertEquals("ab".repeat(32), parsed.single().sha256)
        assertEquals(emptyList(), parseGitHubReleases(body, "x86_64"))
    }

    @Test
    fun `release parser rejects malformed assets and versions`() {
        val body = """
            [
              {"tag_name":"nightly","html_url":"https://github.com/release","assets":[{"name":"desupon-arm64-v8a-release.apk","browser_download_url":"https://github.com/a.apk","size":1}]},
              {"tag_name":"v1.0.0","html_url":"https://github.com/release","assets":[{"name":"desupon-arm64-v8a-release.apk","browser_download_url":"http://github.com/a.apk","size":1}]}
            ]
        """.trimIndent()
        assertEquals(emptyList(), parseGitHubReleases(body, "arm64-v8a"))
    }

    @Test
    fun `versions follow semver precedence`() {
        assertTrue(ReleaseVersion.isNewer("v0.2.0", "0.1.0"))
        assertTrue(ReleaseVersion.isNewer("0.10.0", "0.9.9"))
        assertTrue(ReleaseVersion.isNewer("0.2.0", "0.2.0-beta.1"))
        assertTrue(ReleaseVersion.isNewer("0.2.0-beta.2", "0.2.0-beta.1"))
        assertFalse(ReleaseVersion.isNewer("0.1.0", "0.1.0"))
        assertFalse(ReleaseVersion.isNewer("0.1.0", "0.2.0"))
        assertEquals(0, ReleaseVersion.compare("v1.0.0", "1.0.0+build.5"))
    }

    @Test
    fun `invalid versions do not trigger an update`() {
        assertNull(ReleaseVersion.parse("nightly"))
        assertFalse(ReleaseVersion.isNewer("nightly", "0.1.0"))
        assertFalse(ReleaseVersion.isNewer("0.2.0", "development"))
    }
}
