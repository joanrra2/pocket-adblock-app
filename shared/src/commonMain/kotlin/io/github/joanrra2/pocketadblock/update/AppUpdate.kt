package io.github.joanrra2.pocketadblock.update

import io.github.joanrra2.pocketadblock.platform.KeyValueStore
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A published release of this app, as far as an update needs it. */
data class AppRelease(
    /** "0.5.0" */
    val version: String,
    /** The release page, for "what's new". */
    val pageUrl: String,
    /** The signed APK. */
    val apkUrl: String,
    /** The release's `SHA256SUMS.txt`. */
    val sumsUrl: String,
) {
    /** File name of the APK, as listed in `SHA256SUMS.txt`. */
    val apkName: String get() = apkUrl.substringAfterLast('/')
}

/**
 * What a platform that can install updates provides. Android only: on iOS the app is
 * signed and installed from a computer, so the shared code never checks there.
 */
interface AppUpdater {
    /** This build's version ("0.4.0"); null for builds that must not update (debug, dev). */
    val currentVersion: String?

    /** Where the release feed is read: GitHub, or a local test server. */
    val feedUrl: String

    /**
     * Downloads [release]'s APK, checks it against [sha256] (hex), and opens the system
     * installer. [progress] gets 0..100 while downloading.
     */
    suspend fun install(release: AppRelease, sha256: String, progress: (Int) -> Unit): InstallResult
}

sealed interface InstallResult {
    /** The system installer is open; Android asks the user to confirm. */
    data object Started : InstallResult
    /** The user must first allow this app to install apps; Settings was opened. */
    data object NeedsPermission : InstallResult
    data class Failed(val reason: String) : InstallResult
}

object Versions {
    /** "0.4.0" or "v0.4.0" -> [0, 4, 0]; null for anything else ("0.1.0-dev", "0.4.0-debug"). */
    fun parse(v: String): List<Int>? {
        val parts = v.trim().removePrefix("v").split('.')
        if (parts.size !in 2..4) return null
        return parts.map { p -> p.takeIf { it.isNotEmpty() && it.length <= 6 && it.all(Char::isDigit) }?.toInt() ?: return null }
    }

    /** True when [candidate] is a later release than [current]. */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = parse(candidate) ?: return false
        val b = parse(current) ?: return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}

object ReleaseFeed {
    const val GITHUB = "https://api.github.com/repos/joanrra2/pocket-adblock-app/releases/latest"
    private const val GITHUB_RELEASES = "https://github.com/joanrra2/pocket-adblock-app/releases"
    private const val GITHUB_DOWNLOADS = "$GITHUB_RELEASES/download/"

    @Serializable
    private data class Asset(val name: String = "", @SerialName("browser_download_url") val url: String = "")

    @Serializable
    private data class Release(
        @SerialName("tag_name") val tag: String = "",
        @SerialName("html_url") val page: String = "",
        val draft: Boolean = false,
        val prerelease: Boolean = false,
        val assets: List<Asset> = emptyList(),
    )

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Reads GitHub's "latest release" answer. Null for drafts, pre-releases, tags that are
     * not plain versions, or releases without one APK and its `SHA256SUMS.txt`.
     * Files must come from this repository's releases, or, for a test build whose feed is
     * another server (set when building, never from the network), from that same server.
     */
    fun parse(body: String, feedUrl: String = GITHUB): AppRelease? {
        val r = runCatching { json.decodeFromString(Release.serializer(), body) }.getOrNull() ?: return null
        if (r.draft || r.prerelease) return null
        val version = r.tag.removePrefix("v").takeIf { Versions.parse(it) != null } ?: return null
        val allowed = if (feedUrl == GITHUB) GITHUB_DOWNLOADS else origin(feedUrl)?.plus("/") ?: return null
        fun ok(a: Asset) = a.url.startsWith(allowed) && a.url.substringAfterLast('/') == a.name
        val apk = r.assets.singleOrNull { it.name.endsWith(".apk") && ok(it) } ?: return null
        val sums = r.assets.firstOrNull { it.name == "SHA256SUMS.txt" && ok(it) } ?: return null
        val page = r.page.takeIf { it.startsWith(if (feedUrl == GITHUB) "$GITHUB_RELEASES/" else allowed) } ?: GITHUB_RELEASES
        return AppRelease(version, page, apk.url, sums.url)
    }

    /** The SHA-256 (lowercase hex) of [name] in a `sha256sum` listing, or null. */
    fun sha256For(sums: String, name: String): String? =
        sums.lineSequence().map { it.trim() }.mapNotNull { line ->
            val hash = line.substringBefore(' ').lowercase()
            val file = line.substringAfter(' ').trim().removePrefix("*")
            hash.takeIf { file == name && it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
        }.firstOrNull()

    /** "http://10.0.2.2:8081" from "http://10.0.2.2:8081/latest"; null when it has no path. */
    private fun origin(url: String): String? =
        Regex("""^(https?://[A-Za-z0-9.-]+(:\d+)?)/""").find(url)?.groupValues?.get(1)
}

/**
 * Asks the release feed at most once a day, and only when the user left the check on.
 * Remembers the last answer, so opening the app again the same day shows the same offer.
 */
class UpdateChecker(
    private val http: HttpClient,
    private val settings: KeyValueStore,
    private val feedUrl: String,
    private val now: () -> Long,
) {
    var enabled: Boolean
        get() = settings.get(K_ENABLED) != "0"
        set(value) = settings.put(K_ENABLED, if (value) null else "0")

    /** The newer release to offer, or null (up to date, check off, offline, or a dev build). */
    suspend fun check(current: String?): AppRelease? {
        if (current == null || !enabled) return null
        val last = settings.get(K_CHECKED_AT)?.toLongOrNull()
        val release = if (last != null && now() - last in 0 until DAY_MS) {
            decode(settings.get(K_LAST))
        } else {
            val body = runCatching {
                val r = http.get(feedUrl) { header("Accept", "application/vnd.github+json") }
                if (r.status.isSuccess()) r.bodyAsText() else null
            }.getOrNull() ?: return null // offline: ask again next time
            ReleaseFeed.parse(body, feedUrl).also {
                settings.put(K_CHECKED_AT, now().toString())
                settings.put(K_LAST, it?.let(::encode))
            }
        }
        return release?.takeIf { Versions.isNewer(it.version, current) }
    }

    /** Downloads the release's checksum list and returns the APK's SHA-256, or null. */
    suspend fun sha256(release: AppRelease): String? = runCatching {
        val r = http.get(release.sumsUrl)
        if (r.status.isSuccess()) ReleaseFeed.sha256For(r.bodyAsText(), release.apkName) else null
    }.getOrNull()

    private companion object {
        const val K_ENABLED = "update.check"
        const val K_CHECKED_AT = "update.checkedAt"
        const val K_LAST = "update.last"
        const val DAY_MS = 24 * 60 * 60 * 1000L

        fun encode(r: AppRelease) = listOf(r.version, r.pageUrl, r.apkUrl, r.sumsUrl).joinToString("\n")

        fun decode(s: String?): AppRelease? {
            val p = s?.split('\n')?.takeIf { it.size == 4 } ?: return null
            return AppRelease(p[0], p[1], p[2], p[3])
        }
    }
}
