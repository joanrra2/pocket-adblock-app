package io.github.joanrra2.pocketadblock.update

import io.github.joanrra2.pocketadblock.platform.MemoryStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppUpdateTest {
    private val dl = "https://github.com/joanrra2/pocket-adblock-app/releases/download/v0.5.0"

    private fun release(
        tag: String = "v0.5.0",
        prerelease: Boolean = false,
        apk: String = "$dl/pocket-adblock-0.5.0.apk",
        sums: String = "$dl/SHA256SUMS.txt",
        page: String = "https://github.com/joanrra2/pocket-adblock-app/releases/tag/v0.5.0",
    ) = """{"tag_name":"$tag","html_url":"$page","draft":false,"prerelease":$prerelease,"body":"notes",
        "assets":[{"name":"${apk.substringAfterLast('/')}","browser_download_url":"$apk","size":1},
                  {"name":"pocket-adblock-0.5.0-unsigned.ipa","browser_download_url":"$dl/pocket-adblock-0.5.0-unsigned.ipa"},
                  {"name":"SHA256SUMS.txt","browser_download_url":"$sums"}]}"""

    @Test fun comparesVersions() {
        assertTrue(Versions.isNewer("0.5.0", "0.4.0"))
        assertTrue(Versions.isNewer("v0.10.0", "0.9.9"))
        assertTrue(Versions.isNewer("1.0", "0.99.1"))
        assertFalse(Versions.isNewer("0.4.0", "0.4.0"))
        assertFalse(Versions.isNewer("0.3.9", "0.4.0"))
        // Dev and debug builds never update; neither do odd tags.
        assertNull(Versions.parse("0.4.0-debug"))
        assertNull(Versions.parse("0.1.0-dev"))
        assertFalse(Versions.isNewer("0.5.0-rc.1", "0.4.0"))
    }

    @Test fun readsTheLatestRelease() {
        val r = assertNotNull(ReleaseFeed.parse(release()))
        assertEquals("0.5.0", r.version)
        assertEquals("$dl/pocket-adblock-0.5.0.apk", r.apkUrl)
        assertEquals("pocket-adblock-0.5.0.apk", r.apkName)
        assertEquals("$dl/SHA256SUMS.txt", r.sumsUrl)
        assertEquals("https://github.com/joanrra2/pocket-adblock-app/releases/tag/v0.5.0", r.pageUrl)
    }

    @Test fun refusesReleasesItShouldNotInstall() {
        assertNull(ReleaseFeed.parse(release(prerelease = true)))
        assertNull(ReleaseFeed.parse(release(tag = "nightly")))
        // Files must come from this repository's releases.
        assertNull(ReleaseFeed.parse(release(apk = "https://example.com/pocket-adblock-0.5.0.apk")))
        assertNull(ReleaseFeed.parse(release(apk = "https://github.com/someone/else/releases/download/v1/pocket-adblock-0.5.0.apk")))
        assertNull(ReleaseFeed.parse(release(sums = "https://example.com/SHA256SUMS.txt")))
        assertNull(ReleaseFeed.parse("""{"tag_name":"v0.5.0","assets":[]}"""))
        assertNull(ReleaseFeed.parse("not json"))
        // A page link elsewhere falls back to the releases list.
        assertEquals(
            "https://github.com/joanrra2/pocket-adblock-app/releases",
            ReleaseFeed.parse(release(page = "https://example.com/x"))?.pageUrl,
        )
    }

    @Test fun aTestFeedServesItsOwnFiles() {
        val feed = "http://10.0.2.2:8081/latest"
        val local = release(apk = "http://10.0.2.2:8081/files/pocket-adblock-0.5.0.apk", sums = "http://10.0.2.2:8081/files/SHA256SUMS.txt")
        assertNotNull(ReleaseFeed.parse(local, feed))
        assertNull(ReleaseFeed.parse(local)) // not from the GitHub feed
        assertNull(ReleaseFeed.parse(release(), feed)) // nor GitHub files from a test feed
        assertNull(ReleaseFeed.parse(local, "http://10.0.2.20:8081/latest")) // same server only
        assertNull(ReleaseFeed.parse(local, "http://10.0.2.2:8081")) // a feed without a path
    }

    @Test fun findsTheChecksum() {
        val a = "a".repeat(64)
        val b = "B".repeat(64)
        val sums = "$a  pocket-adblock-0.5.0-unsigned.ipa\n$b  pocket-adblock-0.5.0.apk\n"
        assertEquals("b".repeat(64), ReleaseFeed.sha256For(sums, "pocket-adblock-0.5.0.apk"))
        assertEquals("b".repeat(64), ReleaseFeed.sha256For("$b *pocket-adblock-0.5.0.apk", "pocket-adblock-0.5.0.apk"))
        assertNull(ReleaseFeed.sha256For(sums, "other.apk"))
        assertNull(ReleaseFeed.sha256For("abc  pocket-adblock-0.5.0.apk", "pocket-adblock-0.5.0.apk"))
    }

    @Test fun checksAtMostOnceADayAndOnlyWhenOn() = runTest {
        var calls = 0
        var answer = release()
        val http = HttpClient(MockEngine { calls++; respond(answer) })
        val store = MemoryStore()
        var now = 1_000_000L
        val checker = UpdateChecker(http, store, ReleaseFeed.GITHUB) { now }

        assertEquals("0.5.0", checker.check("0.4.0")?.version)
        assertEquals(1, calls)
        // The same day: no request, same offer.
        now += 60 * 60 * 1000L
        assertEquals("0.5.0", checker.check("0.4.0")?.version)
        assertEquals(1, calls)
        // Already on it: nothing to offer.
        assertNull(checker.check("0.5.0"))
        // A day later it asks again.
        now += 24 * 60 * 60 * 1000L
        answer = release(tag = "v0.6.0", apk = "$dl/pocket-adblock-0.6.0.apk")
        assertEquals("0.6.0", checker.check("0.5.0")?.version)
        assertEquals(2, calls)
        // Dev builds and the switch turned off never ask.
        now += 2 * 24 * 60 * 60 * 1000L
        assertNull(checker.check(null))
        checker.enabled = false
        assertNull(checker.check("0.4.0"))
        assertEquals(2, calls)
        assertFalse(checker.enabled)
    }

    @Test fun offlineAsksAgainNextTime() = runTest {
        var calls = 0
        val http = HttpClient(MockEngine { calls++; respondError(HttpStatusCode.ServiceUnavailable) })
        val checker = UpdateChecker(http, MemoryStore(), ReleaseFeed.GITHUB) { 5L }
        assertNull(checker.check("0.4.0"))
        assertNull(checker.check("0.4.0"))
        assertEquals(2, calls)
    }

    @Test fun downloadsTheChecksumList() = runTest {
        val sha = "c".repeat(64)
        val http = HttpClient(MockEngine { respond("$sha  pocket-adblock-0.5.0.apk\n") })
        val checker = UpdateChecker(http, MemoryStore(), ReleaseFeed.GITHUB) { 0L }
        assertEquals(sha, checker.sha256(assertNotNull(ReleaseFeed.parse(release()))))
    }
}
