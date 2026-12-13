package io.github.joanrra2.pocketadblock.platform

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import io.github.joanrra2.pocketadblock.update.AppRelease
import io.github.joanrra2.pocketadblock.update.AppUpdater
import io.github.joanrra2.pocketadblock.update.InstallResult
import io.github.joanrra2.pocketadblock.update.Versions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/**
 * Updates from the GitHub releases: downloads the APK into the app's cache, checks its
 * SHA-256 against the release's `SHA256SUMS.txt`, then hands it to the system installer.
 * Android also refuses an APK that isn't signed with the installed app's key.
 *
 * Only release builds update: debug and dev builds have a version with a suffix
 * ("0.4.0-debug"), and a release APK would install next to them, not over them.
 */
class AndroidUpdater(private val context: Context, override val feedUrl: String) : AppUpdater {

    override val currentVersion: String? =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
            .getOrNull()?.takeIf { Versions.parse(it) != null }

    init {
        // An APK left from an earlier update (installed or not) only takes space.
        dir().listFiles()?.forEach { it.delete() }
    }

    private fun dir() = File(context.cacheDir, "updates")

    override suspend fun install(release: AppRelease, sha256: String, progress: (Int) -> Unit): InstallResult {
        if (!context.packageManager.canRequestPackageInstalls()) {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
            return InstallResult.NeedsPermission
        }
        val file = File(dir().apply { mkdirs() }, "update.apk")
        val hash = try {
            withContext(Dispatchers.IO) { download(release.apkUrl, file, progress) }
        } catch (e: Exception) {
            file.delete()
            return InstallResult.Failed(e.message ?: e.javaClass.simpleName)
        }
        if (!hash.equals(sha256, ignoreCase = true)) {
            file.delete()
            return InstallResult.Failed("checksum")
        }
        val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }
            .fold({ InstallResult.Started }, { InstallResult.Failed(it.message ?: "no installer") })
    }

    /** Streams [url] into [file] and returns its SHA-256 (hex). Follows GitHub's redirect to its file host. */
    private suspend fun download(url: String, file: File, progress: (Int) -> Unit): String {
        var target = URL(url)
        var conn: HttpURLConnection
        var hops = 0
        while (true) {
            conn = (target.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = false
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val next = URL(target, conn.getHeaderField("Location") ?: error("redirect without a location"))
                conn.disconnect()
                // Never from HTTPS down to plain HTTP.
                if (target.protocol == "https" && next.protocol != "https") error("insecure redirect")
                if (++hops > 5) error("too many redirects")
                target = next
                continue
            }
            if (code != 200) error("HTTP $code")
            break
        }
        val total = conn.contentLengthLong.takeIf { it in 1..MAX_BYTES }
        if (conn.contentLengthLong > MAX_BYTES) error("file too large")
        val digest = MessageDigest.getInstance("SHA-256")
        conn.inputStream.use { input ->
            file.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var read = 0L
                var shown = -1
                while (true) {
                    coroutineContext.ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    read += n
                    if (read > MAX_BYTES) error("file too large")
                    digest.update(buf, 0, n)
                    out.write(buf, 0, n)
                    val pct = total?.let { (read * 100 / it).toInt() } ?: -1
                    if (pct != shown) { shown = pct; progress(pct) }
                }
            }
        }
        conn.disconnect()
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val MAX_BYTES = 100L * 1024 * 1024
    }
}
