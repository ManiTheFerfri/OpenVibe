// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.web

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.util.Base64
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.Keep
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URI
import java.util.concurrent.Executors

/**
 * Hardware-accelerated WebView tuned specifically for `@openchamber/web` mobile UI:
 * - Consumes raw Android WindowInsets at the WebView boundary so Compose handles smooth IME insets
 *   without triggering WebView relayout stalls on keyboard open/close.
 * - Supports rich keyboard image/GIF paste (`image/\*`) via [onCreateInputConnection], dispatching
 *   `openchamber-native-image-paste` CustomEvents cleanly off the UI thread.
 * - Intercepts local `/api/openchamber/update-check` requests cleanly (managed by OpenVibe updater).
 * - Enforces OpenVibe `VoiceAvailability = false` by rejecting all web audio/video capture requests.
 */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class OpenChamberWebView(
    context: Context,
    val targetKey: String,
    private var allowedOriginHost: String,
    var onRequestFileChooser: (ValueCallback<Array<Uri>>, WebChromeClient.FileChooserParams) -> Unit,
    var onPageReadyChanged: (Boolean) -> Unit,
    var onLoadFailure: (String) -> Unit,
    var onRenderGone: (String) -> Unit,
    var onOpenControlRoom: () -> Unit = {},
) : WebView(context) {

    private val pasteExecutor = Executors.newSingleThreadExecutor()
    private val localAssetsDir: File by lazy {
        File(context.filesDir, "openvibe/rootfs/usr/local/lib/node_modules/@openchamber/web/dist/assets")
    }
    private val localAssetsCanonicalPrefix: String? by lazy {
        runCatching { localAssetsDir.canonicalPath + File.separator }.getOrNull()
    }
    private val recentJsErrors = ArrayDeque<String>(MAX_JS_ERRORS)

    fun lastJsErrorSummary(): String? = synchronized(recentJsErrors) {
        recentJsErrors.takeLast(3).joinToString(" | ").takeIf { it.isNotBlank() }
    }

    fun clearJsErrors() {
        synchronized(recentJsErrors) { recentJsErrors.clear() }
    }

    init {
        setBackgroundColor(DEFAULT_DARK_BG)
        // Use standard accelerated rendering rather than LAYER_TYPE_HARDWARE (avoids allocating a extra full-screen GPU FBO).
        setLayerType(LAYER_TYPE_NONE, null)
        overScrollMode = OVER_SCROLL_NEVER
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false

        // Prevent double relayout freeze during IME keyboard animation; Compose parent handles imePadding.
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, _ ->
            WindowInsetsCompat.CONSUMED
        }

        with(settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowContentAccess = true
            allowFileAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        addJavascriptInterface(OpenVibeNativeBridge(context) { onOpenControlRoom() }, "OpenVibeBridge")

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(this, VOICE_DISABLE_SCRIPT, setOf("*"))
            }
        }

        webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                // VoiceAvailability = false (AND-01): unconditionally deny microphone / camera requests.
                request?.deny()
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams,
            ): Boolean {
                onRequestFileChooser(filePathCallback, fileChooserParams)
                return true
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage != null && consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    val src = consoleMessage.sourceId()?.substringAfterLast('/').orEmpty()
                    val entry = "$src:${consoleMessage.lineNumber()} ${consoleMessage.message().orEmpty().take(180)}"
                    synchronized(recentJsErrors) {
                        if (recentJsErrors.size >= MAX_JS_ERRORS) recentJsErrors.removeFirst()
                        recentJsErrors.addLast(entry)
                    }
                }
                return super.onConsoleMessage(consoleMessage)
            }
        }

        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                val reqUri = request?.url ?: return super.shouldInterceptRequest(view, request)
                val host = reqUri.host?.lowercase().orEmpty()
                val isLoopback = host == "127.0.0.1" || host == "localhost" || host == "::1"
                val path = reqUri.path.orEmpty()
                if (isLoopback && path == "/api/openchamber/update-check") {
                    val jsonBytes = """{"available":false,"upToDate":true}""".toByteArray(Charsets.UTF_8)
                    return WebResourceResponse(
                        "application/json",
                        "utf-8",
                        200,
                        "OK",
                        mapOf("Cache-Control" to "no-store"),
                        ByteArrayInputStream(jsonBytes),
                    )
                }
                // Serve content-hashed OpenChamber Vite /assets/* directly from host disk to bypass ~80 PRoot ptrace HTTP round-trips.
                if (isLoopback && targetKey == "local" && path.startsWith("/assets/")) {
                    val served = tryServeLocalStaticAsset(path.removePrefix("/assets/"))
                    if (served != null) return served
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val targetUri = request?.url ?: return false
                val scheme = targetUri.scheme?.lowercase().orEmpty()
                if (scheme != "http" && scheme != "https") {
                    return true
                }
                val host = targetUri.host?.lowercase().orEmpty()
                val staysInChamber = host == allowedOriginHost.lowercase() ||
                    host.endsWith(".cloudflareaccess.com")
                if (staysInChamber) {
                    return false
                }
                runCatching {
                    val intent = Intent(Intent.ACTION_VIEW, targetUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                }
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                view?.evaluateJavascript(VOICE_DISABLE_SCRIPT, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                view?.evaluateJavascript(VOICE_HIDE_STYLE_SCRIPT, null)
                onPageReadyChanged(true)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    val desc = error?.description?.toString()?.ifBlank { null } ?: "Unable to load OpenChamber page"
                    onLoadFailure(desc)
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?,
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request?.isForMainFrame == true && (errorResponse?.statusCode ?: 0) >= 400) {
                    val status = errorResponse?.statusCode ?: 0
                    val reason = errorResponse?.reasonPhrase?.ifBlank { null } ?: "HTTP error"
                    onLoadFailure("OpenChamber UI returned HTTP $status ($reason).")
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                onRenderGone(targetKey)
                return true
            }
        }
    }

    private fun tryServeLocalStaticAsset(relPath: String): WebResourceResponse? {
        if (relPath.isBlank() || relPath.contains("..") || relPath.contains('\\')) return null
        val prefix = localAssetsCanonicalPrefix ?: return null
        val candidate = File(localAssetsDir, relPath)
        val canonical = runCatching { candidate.canonicalPath }.getOrNull() ?: return null
        if (!canonical.startsWith(prefix) || !candidate.isFile) return null
        val ext = candidate.extension.lowercase()
        val mime = when (ext) {
            "js", "mjs" -> "application/javascript"
            "css" -> "text/css"
            "json" -> "application/json"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "woff2" -> "font/woff2"
            "woff" -> "font/woff"
            "ttf" -> "font/ttf"
            "wasm" -> "application/wasm"
            else -> return null
        }
        val stream = runCatching { FileInputStream(candidate) }.getOrNull() ?: return null
        val encoding = if (ext in setOf("js", "mjs", "css", "json", "svg")) "utf-8" else null
        return WebResourceResponse(
            mime,
            encoding,
            200,
            "OK",
            mapOf("Cache-Control" to "public, max-age=31536000, immutable"),
            stream,
        )
    }

    fun updateAllowedOrigin(baseUrl: String) {
        allowedOriginHost = runCatching { URI(baseUrl).host?.lowercase().orEmpty() }.getOrDefault(allowedOriginHost)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        EditorInfoCompat.setContentMimeTypes(outAttrs, SUPPORTED_PASTE_MIMES)
        val callback = InputConnectionCompat.OnCommitContentListener { inputContentInfo, flags, _ ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1 &&
                (flags and InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION) != 0
            ) {
                try {
                    inputContentInfo.requestPermission()
                } catch (_: Exception) {
                    return@OnCommitContentListener false
                }
            }
            val uri = inputContentInfo.contentUri
            val mimeType = inputContentInfo.description.getMimeType(0) ?: "image/png"
            pasteExecutor.execute {
                try {
                    val raw = context.contentResolver.openInputStream(uri)?.use { stream ->
                        val limited = ByteArray(MAX_PASTE_IMAGE_BYTES + 1)
                        var total = 0
                        while (total < limited.size) {
                            val r = stream.read(limited, total, limited.size - total)
                            if (r <= 0) break
                            total += r
                        }
                        if (total > MAX_PASTE_IMAGE_BYTES || total == 0) null else limited.copyOf(total)
                    }
                    if (raw != null) {
                        val b64 = Base64.encodeToString(raw, Base64.NO_WRAP)
                        val fileName = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "pasted-image" }
                            ?: "pasted-image"
                        val detailJson = JSONObject().apply {
                            put("mimeType", mimeType)
                            put("base64", b64)
                            put("fileName", fileName)
                        }.toString()
                        post {
                            evaluateJavascript(
                                "window.dispatchEvent(new CustomEvent('openchamber-native-image-paste',{detail:$detailJson}));",
                                null,
                            )
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    runCatching { inputContentInfo.releasePermission() }
                }
            }
            true
        }
        return InputConnectionCompat.createWrapper(base, outAttrs, callback)
    }

    override fun destroy() {
        pasteExecutor.shutdownNow()
        (parent as? ViewGroup)?.removeView(this)
        super.destroy()
    }

    class OpenVibeNativeBridge(
        private val context: Context,
        private val onOpenControlRoom: () -> Unit,
    ) {
        @Keep
        @JavascriptInterface
        fun openControlRoom() {
            onOpenControlRoom()
        }

        @Keep
        @JavascriptInterface
        fun saveBase64Download(base64Data: String, fileName: String) {
            val safeName = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "openvibe-export.bin" }
            val bytes = runCatching { Base64.decode(base64Data, Base64.DEFAULT) }.getOrNull() ?: return
            val targetDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            targetDir.mkdirs()
            runCatching {
                FileOutputStream(File(targetDir, safeName)).use { out ->
                    out.write(bytes)
                    out.flush()
                }
            }
        }
    }

    companion object {
        private val DEFAULT_DARK_BG = Color.parseColor("#131211")
        private const val MAX_PASTE_IMAGE_BYTES = 12 * 1024 * 1024
        private const val MAX_JS_ERRORS = 15
        private val SUPPORTED_PASTE_MIMES = arrayOf(
            "image/png",
            "image/jpeg",
            "image/webp",
            "image/gif",
        )
        private const val VOICE_DISABLE_SCRIPT = """
            try {
                if (window.localStorage) {
                    window.localStorage.setItem('dictationEnabled', 'false');
                }
                if ('SpeechRecognition' in window) { try { delete window.SpeechRecognition; } catch(_) {} }
                if ('webkitSpeechRecognition' in window) { try { delete window.webkitSpeechRecognition; } catch(_) {} }
            } catch (_) {}
        """
        private const val VOICE_HIDE_STYLE_SCRIPT = """
            try {
                if (window.localStorage) { window.localStorage.setItem('dictationEnabled', 'false'); }
                var id = 'openvibe-no-voice-style';
                if (!document.getElementById(id) && document.head) {
                    var s = document.createElement('style');
                    s.id = id;
                    s.textContent = 'button[aria-label*="voice" i],button[aria-label*="dictat" i],button[title*="voice" i],button[title*="dictat" i]{display:none!important;}';
                    document.head.appendChild(s);
                }
            } catch (_) {}
        """
    }
}
