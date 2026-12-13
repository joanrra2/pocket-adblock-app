package io.github.joanrra2.pocketadblock.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.webkit.HttpAuthHandler
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import io.github.joanrra2.pocketadblock.board.BoardAddress
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.util.Locale

private const val TAG = "PocketWebView"

/**
 * The board's page in an Android WebView. The page uses the browser's Basic auth (its
 * fetch() calls send no credentials), so the WebView answers the board's 401 challenge
 * with the saved user and password in [WebViewClient.onReceivedHttpAuthRequest].
 *
 * What a browser does by itself and a WebView doesn't is done here, so the page's own
 * buttons work inside the app:
 * - `<input type=file>` (blocklist and firmware upload, restore from a backup) opens the
 *   system file picker ([WebChromeClient.onShowFileChooser]);
 * - downloads (the backup, the saved log) open the system "save as" screen. The file is
 *   read by the page itself, so the WebView's login is used, and handed over through
 *   [SaveBridge];
 * - copying to the clipboard (the Pocket Wake link): `navigator.clipboard` needs HTTPS,
 *   which a board on the home network doesn't have.
 */
@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
@Composable
actual fun BoardWebView(
    address: BoardAddress,
    user: String,
    password: String,
    reloadKey: Int,
    onAuthRejected: () -> Unit,
    onOpenExternal: (String) -> Unit,
    onExit: () -> Unit,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val strings = remember { Strings.forLanguage(Locale.getDefault().language) }
    val authRejected by rememberUpdatedState(onAuthRejected)
    val openExternal by rememberUpdatedState(onOpenExternal)
    val exit by rememberUpdatedState(onExit)

    // One file request at a time: the page's input waits for exactly one answer.
    val pending = remember { PendingFiles() }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        pending.chooser?.onReceiveValue(uri?.let { arrayOf(it) })
        pending.chooser = null
    }
    val saveFile = rememberLauncherForActivityResult(CreateDocument) { uri ->
        val bytes = pending.download
        pending.download = null
        if (uri != null && bytes != null) toast(context, if (write(context, uri, bytes)) strings.fileSaved else strings.fileNotSaved)
    }
    val launchPicker by rememberUpdatedState { pickFile.launch("*/*") }
    val launchSave by rememberUpdatedState { name: String, mime: String -> saveFile.launch(name to mime) }

    val webView = remember(address, user, password) {
        WebView(context).apply {
            setBackgroundColor(Tokens.bg.toArgb())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.setSupportMultipleWindows(false)
            val view = this
            val main = Handler(Looper.getMainLooper())
            fun onBoard(url: String?): Boolean = url != null && isBoardUrl(Uri.parse(url), address)

            webViewClient = object : WebViewClient() {
                // The login was checked just before opening the page, so a challenge after a few
                // means the board refused it: stop, never loop on a wrong password.
                private var challenges = 0

                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    challenges = 0
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    if (onBoard(url)) view.evaluateJavascript(pageHooksScript(BRIDGE), null)
                }

                override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String, realm: String) {
                    challenges++
                    Log.d(TAG, "auth challenge #$challenges from $host realm=$realm")
                    if (host.equals(address.host, ignoreCase = true) && challenges <= MAX_CHALLENGES) {
                        handler.proceed(user, password)
                    } else {
                        handler.cancel()
                        authRejected()
                    }
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (isBoardUrl(request.url, address)) return false
                    openExternal(request.url.toString())
                    return true
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView,
                    filePathCallback: ValueCallback<Array<Uri>>,
                    fileChooserParams: FileChooserParams,
                ): Boolean {
                    pending.chooser?.onReceiveValue(null)
                    pending.chooser = filePathCallback
                    return try {
                        // "*/*": the board's files (.bin, .txt) have no MIME type a picker knows.
                        launchPicker()
                        true
                    } catch (e: Exception) {
                        Log.w(TAG, "no file picker: ${e.message}")
                        pending.chooser = null
                        false
                    }
                }
            }

            // The backup is a plain link the board answers as an attachment: the page reads
            // it again with its own login and hands it over like the saved log.
            setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                if (!onBoard(url)) return@setDownloadListener
                val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
                view.evaluateJavascript("window.$SAVE_URL && window.$SAVE_URL(${jsString(url)}, ${jsString(name)});", null)
            }

            addJavascriptInterface(object : SaveBridge {
                @JavascriptInterface
                override fun save(name: String, mime: String, base64: String) {
                    if (base64.length > MAX_SAVE_BASE64) return
                    main.post {
                        // Only the board's own page may ask (the WebView shows nothing else).
                        if (!onBoard(view.url)) return@post
                        val bytes = runCatching { Base64.decode(base64, Base64.DEFAULT) }.getOrNull() ?: return@post
                        pending.download = bytes
                        launchSave(safeFileName(name), mime.ifBlank { "application/octet-stream" })
                    }
                }

                @JavascriptInterface
                override fun copy(text: String) {
                    main.post {
                        if (!onBoard(view.url)) return@post
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Pocket AdBlock", text.take(4096)))
                        // Android 13 and later show their own "copied" note.
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) toast(context, strings.copied)
                    }
                }
            }, BRIDGE)

            loadUrl(address.url())
        }
    }

    LaunchedEffect(webView, reloadKey) { if (reloadKey > 0) webView.reload() }
    BackHandler { if (webView.canGoBack()) webView.goBack() else exit() }
    DisposableEffect(webView) {
        onDispose {
            pending.chooser?.onReceiveValue(null)
            pending.chooser = null
            webView.stopLoading()
            webView.destroy()
        }
    }
    AndroidView(factory = { webView }, modifier = modifier)
}

/** What the page script may call (window.PocketAdBlockApp). */
private interface SaveBridge {
    fun save(name: String, mime: String, base64: String)
    fun copy(text: String)
}

private class PendingFiles {
    var chooser: ValueCallback<Array<Uri>>? = null
    var download: ByteArray? = null
}

/** The system "save as" screen, with the file name and type the page gave. */
private object CreateDocument : ActivityResultContract<Pair<String, String>, Uri?>() {
    override fun createIntent(context: Context, input: Pair<String, String>): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(input.second)
            .putExtra(Intent.EXTRA_TITLE, input.first)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = intent?.data
}

private fun isBoardUrl(u: Uri, address: BoardAddress): Boolean {
    val port = if (u.port == -1) 80 else u.port
    return u.scheme == "http" && u.host.equals(address.host, ignoreCase = true) && port == address.port
}

private fun write(context: Context, uri: Uri, bytes: ByteArray): Boolean = try {
    context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } != null
} catch (e: Exception) {
    Log.w(TAG, "saving failed: ${e.message}")
    false
}

private fun toast(context: Context, text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

private fun jsString(s: String): String = Json.encodeToString(String.serializer(), s)

/** A plain file name: no folders, nothing the picker would refuse. */
internal fun safeFileName(name: String): String =
    name.substringAfterLast('/').substringAfterLast('\\').replace(Regex("""[^\w.\- ]"""), "_").take(80).ifBlank { "download" }

private const val MAX_CHALLENGES = 3
private const val BRIDGE = "PocketAdBlockApp"
private const val SAVE_URL = "__pocketSaveUrl"
// Backups are a few KB (64 KB at most in the firmware); logs are smaller.
private const val MAX_SAVE_BASE64 = 2 * 1024 * 1024

/**
 * Runs in the board's page after each load. Downloads made with `<a download>` and a
 * blob: link (the saved log) and the backup link go to [SaveBridge.save] as base64;
 * `navigator.clipboard.writeText` goes to [SaveBridge.copy] when the page can't use it.
 */
internal fun pageHooksScript(bridge: String): String = """
    (function () {
      var app = window.$bridge;
      if (!app || window.__pocketHooks) return;
      window.__pocketHooks = true;
      function hand(blob, name) {
        var r = new FileReader();
        r.onload = function () {
          var s = String(r.result);
          app.save(name, blob.type || 'application/octet-stream', s.substring(s.indexOf(',') + 1));
        };
        r.readAsDataURL(blob);
      }
      function fetchAndHand(url, name) {
        fetch(url).then(function (res) { if (!res.ok) throw new Error(res.status); return res.blob(); })
          .then(function (b) { hand(b, name); })
          .catch(function (e) { console.warn('save failed', e); });
      }
      window.$SAVE_URL = fetchAndHand;
      var click = HTMLAnchorElement.prototype.click;
      HTMLAnchorElement.prototype.click = function () {
        if (this.hasAttribute('download') && /^blob:/.test(this.href)) {
          fetchAndHand(this.href, this.getAttribute('download') || 'download');
          return;
        }
        return click.apply(this, arguments);
      };
      if (!window.isSecureContext || !navigator.clipboard || !navigator.clipboard.writeText) {
        try {
          Object.defineProperty(navigator, 'clipboard', {
            configurable: true,
            value: { writeText: function (t) { app.copy(String(t)); return Promise.resolve(); } }
          });
        } catch (e) { console.warn('clipboard', e); }
      }
    })();
""".trimIndent()
