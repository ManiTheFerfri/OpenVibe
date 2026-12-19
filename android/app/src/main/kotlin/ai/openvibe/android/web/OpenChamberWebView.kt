// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.web

import ai.openvibe.android.core.net.AllowedOrigin
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Hardware-accelerated WebView tuned specifically for `@openchamber/web` mobile UI:
 * - Consumes raw Android WindowInsets at the WebView boundary so Compose handles smooth IME insets
 *   without triggering WebView relayout stalls on keyboard open/close.
 * - Exposes the local-only `window.OpenVibeBridge` shim strictly over Chromium's origin-restricted
 *   `WebViewCompat.addWebMessageListener` (exact local origin + top frame only; never exposed to
 *   remote chambers or `*.cloudflareaccess.com`).
 * - Supports rich keyboard image/GIF paste (`image/\*`) via [onCreateInputConnection], dispatching
 *   `openchamber-native-image-paste` CustomEvents cleanly off the UI thread.
 * - Intercepts local `/api/openchamber/update-check` requests cleanly (managed by OpenVibe updater).
 * - Enforces OpenVibe `VoiceAvailability = false` by rejecting all web audio/video capture requests.
 */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class OpenChamberWebView(
    context: Context,
    val targetKey: String,
    private var allowedOrigin: AllowedOrigin,
    var onRequestFileChooser: (ValueCallback<Array<Uri>>, WebChromeClient.FileChooserParams) -> Unit,
    var onPageReadyChanged: (Boolean) -> Unit,
    var onLoadFailure: (String) -> Unit,
    var onRenderGone: (String) -> Unit,
    var onOpenControlRoom: () -> Unit = {},
    var onNotice: (String) -> Unit = {},
    var onProgressChanged: (Int) -> Unit = {},
    initialBackgroundColor: Int = DEFAULT_DARK_BG,
    onConfigureProfile: ((WebView) -> WebProfileHandle)? = null,
) : WebView(context) {

    @Volatile
    private var isDestroyed = false

    @Volatile
    private var mainFrameFailed = false

    private val lastUserGestureElapsedMs = AtomicLong(0L)

    val webProfileHandle: WebProfileHandle? = onConfigureProfile?.invoke(this)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pasteExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OpenVibe-WebPaste").apply { isDaemon = true }
    }
    private val downloadExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OpenVibe-WebDownload").apply { isDaemon = true }
    }
    private val localAssetsDir: File by lazy {
        File(context.filesDir, "openvibe/rootfs/usr/local/lib/node_modules/@openchamber/web/dist/assets")
    }
    private val localAssetsCanonicalPrefix: String? by lazy {
        runCatching { localAssetsDir.canonicalPath + File.separator }.getOrNull()
    }
    private val recentJsErrors = ArrayDeque<String>(MAX_JS_ERRORS)
    private val lastDownloadElapsedMs = AtomicLong(0L)
    private val downloadTimestampsMs = ArrayDeque<Long>()

    private var registeredBridgeOriginRule: String? = null
    private var bridgeShimScriptHandler: ScriptHandler? = null
    private var voiceScriptHandler: ScriptHandler? = null

    fun lastJsErrorSummary(): String? = synchronized(recentJsErrors) {
        recentJsErrors.takeLast(3).joinToString(" | ").takeIf { it.isNotBlank() }
    }

    fun clearJsErrors() {
        synchronized(recentJsErrors) { recentJsErrors.clear() }
    }

    init {
        setBackgroundColor(initialBackgroundColor)
        // Use standard accelerated rendering rather than LAYER_TYPE_HARDWARE (avoids allocating an extra full-screen GPU FBO).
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
            allowContentAccess = false
            allowFileAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        installLocalBridgeIfAllowed()

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            voiceScriptHandler = runCatching {
                WebViewCompat.addDocumentStartJavaScript(this, VOICE_DISABLE_SCRIPT, setOf("*"))
            }.getOrNull()
        }

        setDownloadListener { url, _, contentDisposition, mimeType, _ ->
            if (isDestroyed) return@setDownloadListener
            handleDownloadUrl(url = url, contentDisposition = contentDisposition, mimeType = mimeType)
        }

        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                if (!isDestroyed) {
                    onProgressChanged(newProgress.coerceIn(0, 100))
                }
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                // VoiceAvailability = false (AND-01): unconditionally deny microphone / camera requests.
                request?.deny()
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams,
            ): Boolean {
                if (isDestroyed) {
                    filePathCallback.onReceiveValue(null)
                    return false
                }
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
                if (isDestroyed) return null
                val reqUri = request?.url ?: return super.shouldInterceptRequest(view, request)
                val origin = allowedOrigin
                val matchesLocalOrigin = targetKey == LOCAL_TARGET_KEY &&
                    origin.matches(reqUri.scheme, reqUri.host, reqUri.port)
                if (matchesLocalOrigin) {
                    val path = reqUri.path.orEmpty()
                    if (path == "/api/openchamber/update-check") {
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
                    // Serve content-hashed OpenChamber Vite /assets/* directly from host disk to bypass PRoot ptrace HTTP round-trips.
                    if (path.startsWith("/assets/")) {
                        val served = tryServeLocalStaticAsset(path.removePrefix("/assets/"))
                        if (served != null) return served
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                if (isDestroyed) return true
                val targetUri = request?.url ?: return false
                val scheme = targetUri.scheme?.lowercase().orEmpty()
                if (scheme != "http" && scheme != "https") {
                    return true
                }
                val staysInChamber = shouldStayInChamber(
                    targetKey = targetKey,
                    allowedOrigin = allowedOrigin,
                    candidateScheme = scheme,
                    candidateHost = targetUri.host,
                    candidatePort = targetUri.port,
                )
                if (staysInChamber) {
                    return false
                }
                if (!request.hasGesture()) {
                    Log.w(TAG, "Blocked non-gesture external navigation to ${AllowedOrigin.redactUrlForError(targetUri.toString())}")
                    return true
                }
                runCatching {
                    val intent = Intent(Intent.ACTION_VIEW, targetUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                }.onFailure { err ->
                    Log.w(TAG, "Failed to open external URL: ${err.message}")
                    mainHandler.post { if (!isDestroyed) onNotice("No app available to open external link.") }
                }
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (isDestroyed) return
                mainFrameFailed = false
                onPageReadyChanged(false)
                view?.evaluateJavascript(VOICE_DISABLE_SCRIPT, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (isDestroyed) return
                view?.evaluateJavascript(VOICE_HIDE_STYLE_SCRIPT, null)
                if (!mainFrameFailed) {
                    onPageReadyChanged(true)
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                super.onReceivedError(view, request, error)
                if (isDestroyed) return
                if (request?.isForMainFrame == true) {
                    mainFrameFailed = true
                    onPageReadyChanged(false)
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
                if (isDestroyed) return
                val status = errorResponse?.statusCode ?: 0
                if (request?.isForMainFrame == true && status >= 400) {
                    val mime = errorResponse?.mimeType?.lowercase().orEmpty()
                    val isRemoteSsoLoginPage = targetKey != LOCAL_TARGET_KEY &&
                        (status == 401 || status == 403) &&
                        mime.startsWith("text/html")
                    if (isRemoteSsoLoginPage) {
                        // Keep the WebView visible so the user can complete proxy/SSO login.
                        return
                    }
                    mainFrameFailed = true
                    onPageReadyChanged(false)
                    val reason = errorResponse?.reasonPhrase?.ifBlank { null } ?: "HTTP error"
                    onLoadFailure("OpenChamber UI returned HTTP $status ($reason).")
                }
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?,
            ) {
                handler?.cancel()
                if (isDestroyed) return
                mainFrameFailed = true
                onPageReadyChanged(false)
                val redactedUrl = error?.url?.let { AllowedOrigin.redactUrlForError(it) } ?: allowedOrigin.toOriginRule()
                val reason = when (error?.primaryError) {
                    SslError.SSL_EXPIRED -> "certificate expired"
                    SslError.SSL_IDMISMATCH -> "hostname mismatch"
                    SslError.SSL_NOTYETVALID -> "certificate not yet valid"
                    SslError.SSL_UNTRUSTED -> "untrusted certificate authority"
                    SslError.SSL_DATE_INVALID -> "invalid certificate date"
                    else -> "certificate validation failed"
                }
                onLoadFailure("TLS certificate error for $redactedUrl ($reason). Connection refused.")
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                onRenderGone(targetKey)
                return true
            }
        }
    }

    private fun installLocalBridgeIfAllowed() {
        if (targetKey != LOCAL_TARGET_KEY || isDestroyed) return
        val originRule = allowedOrigin.toOriginRule()
        if (registeredBridgeOriginRule == originRule) return
        removeLocalBridge()

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            Log.w(TAG, "WEB_MESSAGE_LISTENER unavailable; skipping native OpenVibeBridge attachment")
            return
        }

        val listenerResult = runCatching {
            WebViewCompat.addWebMessageListener(
                this,
                INTERNAL_BRIDGE_NAME,
                setOf(originRule),
            ) { _, message, sourceOrigin, isMainFrame, _ ->
                if (isDestroyed || !isMainFrame) return@addWebMessageListener
                if (!allowedOrigin.matches(sourceOrigin.scheme, sourceOrigin.host, sourceOrigin.port)) {
                    Log.w(TAG, "Rejected bridge message from unexpected origin: $sourceOrigin")
                    return@addWebMessageListener
                }
                val raw = message.data ?: return@addWebMessageListener
                handleLocalBridgeMessage(raw)
            }
        }
        if (listenerResult.isFailure) {
            Log.w(TAG, "Failed to register WebMessageListener: ${listenerResult.exceptionOrNull()?.message}")
            return
        }
        registeredBridgeOriginRule = originRule

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            bridgeShimScriptHandler = runCatching {
                WebViewCompat.addDocumentStartJavaScript(this, LOCAL_BRIDGE_SHIM_SCRIPT, setOf(originRule))
            }.getOrNull()
        }
    }

    private fun removeLocalBridge() {
        runCatching { bridgeShimScriptHandler?.remove() }
        bridgeShimScriptHandler = null
        if (registeredBridgeOriginRule != null &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        ) {
            runCatching { WebViewCompat.removeWebMessageListener(this, INTERNAL_BRIDGE_NAME) }
        }
        registeredBridgeOriginRule = null
    }

    private fun handleLocalBridgeMessage(rawJson: String) {
        if (rawJson.length > MAX_BRIDGE_MESSAGE_CHARS) return
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return
        when (obj.optString("action")) {
            "openControlRoom" -> {
                mainHandler.post {
                    if (!isDestroyed) onOpenControlRoom()
                }
            }
            "saveBase64Download" -> {
                val base64Data = obj.optString("base64Data", "")
                val fileName = obj.optString("fileName", "openvibe-export.bin")
                if (base64Data.isEmpty() || base64Data.length > MAX_BASE64_DOWNLOAD_CHARS) {
                    val reason = if (base64Data.isEmpty()) "file is empty" else "file exceeds 25 MiB limit"
                    mainHandler.post { if (!isDestroyed) onNotice("Export rejected: $reason.") }
                    return
                }
                if (!tryAcquireDownloadQuota()) {
                    mainHandler.post { if (!isDestroyed) onNotice("Export rate limit reached. Please wait a moment.") }
                    return
                }
                if (isDestroyed) return
                runCatching {
                    downloadExecutor.execute {
                        if (isDestroyed) return@execute
                        val targetDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
                        val saved = decodeAndSaveBase64Download(
                            base64Data = base64Data,
                            requestedFileName = fileName,
                            targetDir = targetDir,
                        )
                        mainHandler.post {
                            if (isDestroyed) return@post
                            saved.onSuccess { file -> onNotice("Saved download: ${file.name}") }
                                .onFailure { err -> onNotice("Download failed: ${err.message ?: "invalid data"}") }
                        }
                    }
                }.onFailure { err ->
                    Log.w(TAG, "Failed to schedule base64 download: ${err.message}")
                }
            }
        }
    }

    private fun tryAcquireDownloadQuota(): Boolean {
        val now = SystemClock.elapsedRealtime()
        val prev = lastDownloadElapsedMs.get()
        if (prev != 0L && now - prev < DOWNLOAD_COOLDOWN_MS) return false
        synchronized(downloadTimestampsMs) {
            while (downloadTimestampsMs.isNotEmpty() && now - downloadTimestampsMs.first() > DOWNLOAD_WINDOW_MS) {
                downloadTimestampsMs.removeFirst()
            }
            if (downloadTimestampsMs.size >= MAX_DOWNLOADS_PER_MINUTE) return false
            if (!lastDownloadElapsedMs.compareAndSet(prev, now)) return false
            downloadTimestampsMs.addLast(now)
            return true
        }
    }

    private fun handleDownloadUrl(url: String, contentDisposition: String?, mimeType: String?) {
        val parsed = AllowedOrigin.parse(url)
        if (parsed == null) {
            onNotice("Blocked download with unsupported URL scheme.")
            return
        }
        val guessed = runCatching { URLUtil.guessFileName(url, contentDisposition, mimeType) }.getOrNull()
            ?: "download.bin"
        val safeName = sanitizeDownloadFileName(guessed)
        val dm = context.getSystemService(DownloadManager::class.java)
        val enqueued = if (dm != null) {
            runCatching {
                val request = DownloadManager.Request(Uri.parse(url)).apply {
                    setTitle(safeName)
                    if (!mimeType.isNullOrBlank()) setMimeType(mimeType)
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, safeName)
                    val cookieMgr = webProfileHandle?.cookieManager ?: CookieManager.getInstance()
                    val cookie = runCatching { cookieMgr.getCookie(url) }.getOrNull()
                    if (!cookie.isNullOrBlank()) addRequestHeader("Cookie", cookie)
                }
                dm.enqueue(request)
                onNotice("Downloading $safeName...")
                true
            }.getOrDefault(false)
        } else {
            false
        }
        if (!enqueued) {
            if (!hasRecentUserGesture()) {
                Log.w(TAG, "Blocked non-gesture download ACTION_VIEW fallback for $safeName")
                onNotice("Tap the download link directly to open $safeName.")
                return
            }
            runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }.onFailure { err ->
                Log.w(TAG, "Download fallback failed: ${err.message}")
                onNotice("Unable to start download for $safeName.")
            }
        }
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean {
        if (ev?.actionMasked == android.view.MotionEvent.ACTION_DOWN ||
            ev?.actionMasked == android.view.MotionEvent.ACTION_UP
        ) {
            lastUserGestureElapsedMs.set(SystemClock.elapsedRealtime())
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun hasRecentUserGesture(): Boolean {
        val last = lastUserGestureElapsedMs.get()
        return last != 0L && (SystemClock.elapsedRealtime() - last) <= USER_GESTURE_WINDOW_MS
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

    fun updateAllowedOrigin(newOrigin: AllowedOrigin) {
        if (allowedOrigin == newOrigin) return
        allowedOrigin = newOrigin
        installLocalBridgeIfAllowed()
    }

    fun updateAllowedOrigin(baseUrl: String) {
        val parsed = AllowedOrigin.parse(baseUrl) ?: return
        updateAllowedOrigin(parsed)
    }

    fun updateThemeBackground(colorInt: Int) {
        if (!isDestroyed) setBackgroundColor(colorInt)
    }

    /**
     * Dispatches a hardware-style coding key event (`Esc`, `Tab`, arrows, `/`, or `Ctrl+C/D/L`)
     * directly into the active WebView so terminal emulators (xterm.js) and editors respond natively.
     */
    fun dispatchAccessoryKey(keyCode: Int, ctrl: Boolean = false) {
        if (isDestroyed) return
        val now = SystemClock.uptimeMillis()
        val metaState = if (ctrl) KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON else 0
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState)
        val up = KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, metaState)
        runCatching {
            requestFocus()
            dispatchKeyEvent(down)
            dispatchKeyEvent(up)
        }
    }

    /**
     * Inserts literal text (such as `/`) into the currently focused input or dispatches its JS
     * keydown/input/keyup events so terminal views also capture it reliably.
     */
    fun dispatchAccessorySlash() {
        if (isDestroyed) return
        runCatching {
            requestFocus()
            val now = SystemClock.uptimeMillis()
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SLASH, 0, 0)
            val up = KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SLASH, 0, 0)
            val downHandled = dispatchKeyEvent(down)
            dispatchKeyEvent(up)
            if (!downHandled) {
                evaluateJavascript(ACCESSORY_SLASH_JS_FALLBACK, null)
            }
        }
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        EditorInfoCompat.setContentMimeTypes(outAttrs, SUPPORTED_PASTE_MIMES)
        val callback = InputConnectionCompat.OnCommitContentListener { inputContentInfo, flags, _ ->
            if (isDestroyed) return@OnCommitContentListener false
            if (inputContentInfo.description.mimeTypeCount <= 0) return@OnCommitContentListener false
            val mimeType = inputContentInfo.description.getMimeType(0)?.lowercase().orEmpty()
            if (mimeType !in SUPPORTED_PASTE_MIMES) return@OnCommitContentListener false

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
            runCatching {
                pasteExecutor.execute {
                    try {
                        if (isDestroyed) return@execute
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
                        if (raw != null && !isDestroyed) {
                            val b64 = Base64.encodeToString(raw, Base64.NO_WRAP)
                            val fileName = sanitizeDownloadFileName(
                                uri.lastPathSegment?.substringAfterLast('/').orEmpty().ifBlank { "pasted-image" },
                            )
                            val detailJson = JSONObject().apply {
                                put("mimeType", mimeType)
                                put("base64", b64)
                                put("fileName", fileName)
                            }.toString()
                            mainHandler.post {
                                if (!isDestroyed) {
                                    evaluateJavascript(
                                        "window.dispatchEvent(new CustomEvent('openchamber-native-image-paste',{detail:$detailJson}));",
                                        null,
                                    )
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    } finally {
                        runCatching { inputContentInfo.releasePermission() }
                    }
                }
            }.onFailure {
                runCatching { inputContentInfo.releasePermission() }
            }
            true
        }
        return InputConnectionCompat.createWrapper(base, outAttrs, callback)
    }

    override fun destroy() {
        if (isDestroyed) return
        isDestroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        pasteExecutor.shutdownNow()
        downloadExecutor.shutdownNow()
        runCatching { stopLoading() }
        runCatching { removeLocalBridge() }
        runCatching { voiceScriptHandler?.remove() }
        voiceScriptHandler = null
        runCatching { setDownloadListener(null) }
        runCatching { loadUrl("about:blank") }
        runCatching { webChromeClient = WebChromeClient() }
        runCatching { webViewClient = WebViewClient() }
        runCatching { onPause() }
        runCatching { clearHistory() }
        runCatching { removeAllViews() }
        (parent as? ViewGroup)?.removeView(this)
        super.destroy()
    }

    companion object {
        private const val TAG = "OpenChamberWebView"
        internal const val LOCAL_TARGET_KEY = "local"
        private const val INTERNAL_BRIDGE_NAME = "__openvibeHostBridge"
        private val DEFAULT_DARK_BG = Color.parseColor("#131211")
        private const val MAX_PASTE_IMAGE_BYTES = 6 * 1024 * 1024
        internal const val MAX_DOWNLOAD_BYTES = 25 * 1024 * 1024
        // Generous upper bound for Base64 (4/3 expansion + optional line breaks) before decoding.
        internal const val MAX_BASE64_DOWNLOAD_CHARS = ((MAX_DOWNLOAD_BYTES / 3) + 2) * 4 + (MAX_DOWNLOAD_BYTES / 76) * 2
        private const val MAX_BRIDGE_MESSAGE_CHARS = MAX_BASE64_DOWNLOAD_CHARS + 4_096
        private const val DOWNLOAD_COOLDOWN_MS = 1_000L
        private const val DOWNLOAD_WINDOW_MS = 60_000L
        private const val MAX_DOWNLOADS_PER_MINUTE = 10
        private const val USER_GESTURE_WINDOW_MS = 5_000L
        private const val MAX_FILENAME_BASE_LEN = 80
        private const val MAX_FILENAME_EXT_LEN = 16
        private const val MAX_JS_ERRORS = 15
        internal const val ACCESSORY_SLASH_JS_FALLBACK =
            "(function(){var el=document.activeElement;if(el&&typeof el.value==='string'&&el.selectionStart!=null){var s=el.selectionStart,e=el.selectionEnd;var next=el.value.slice(0,s)+'/'+el.value.slice(e);var proto=el.tagName==='TEXTAREA'?window.HTMLTextAreaElement&&HTMLTextAreaElement.prototype:window.HTMLInputElement&&HTMLInputElement.prototype;var setter=proto&&Object.getOwnPropertyDescriptor(proto,'value');if(setter&&setter.set){setter.set.call(el,next);}else{el.value=next;}el.selectionStart=el.selectionEnd=s+1;el.dispatchEvent(new Event('input',{bubbles:true}));}else{document.execCommand&&document.execCommand('insertText',false,'/');}})()"
        private val SUPPORTED_PASTE_MIMES = arrayOf(
            "image/png",
            "image/jpeg",
            "image/webp",
            "image/gif",
        )

        private const val LOCAL_BRIDGE_SHIM_SCRIPT = """
            (function() {
                try {
                    if (window.OpenVibeBridge) return;
                    var port = window.__openvibeHostBridge;
                    if (!port || typeof port.postMessage !== 'function') return;
                    Object.defineProperty(window, 'OpenVibeBridge', {
                        configurable: false,
                        writable: false,
                        value: Object.freeze({
                            openControlRoom: function() {
                                port.postMessage(JSON.stringify({ action: 'openControlRoom' }));
                            },
                            saveBase64Download: function(base64Data, fileName) {
                                port.postMessage(JSON.stringify({
                                    action: 'saveBase64Download',
                                    base64Data: String(base64Data || ''),
                                    fileName: String(fileName || 'openvibe-export.bin')
                                }));
                            }
                        })
                    });
                } catch (_) {}
            })();
        """

        private const val VOICE_DISABLE_SCRIPT = """
            try {
                if (window.localStorage) {
                    window.localStorage.setItem('dictationEnabled', 'false');
                }
                if ('SpeechRecognition' in window) { try { delete window.SpeechRecognition; } catch(_) {} }
                if ('webkitSpeechRecognition' in window) { try { delete window.webkitSpeechRecognition; } catch(_) {} }
            } catch (_) {}
        """

        // Use exact word match (~="voice") instead of substring (*="voice") so labels like "invoice" stay visible.
        internal const val VOICE_HIDE_STYLE_SCRIPT = """
            try {
                if (window.localStorage) { window.localStorage.setItem('dictationEnabled', 'false'); }
                var id = 'openvibe-no-voice-style';
                if (!document.getElementById(id) && document.head) {
                    var s = document.createElement('style');
                    s.id = id;
                    s.textContent = 'button[aria-label~="voice" i],button[aria-label*="dictat" i],button[aria-label*="microphone" i],button[title~="voice" i],button[title*="dictat" i],button[title*="microphone" i]{display:none!important;}';
                    document.head.appendChild(s);
                }
            } catch (_) {}
        """

        internal fun shouldStayInChamber(
            targetKey: String,
            allowedOrigin: AllowedOrigin,
            candidateScheme: String?,
            candidateHost: String?,
            candidatePort: Int,
        ): Boolean {
            if (allowedOrigin.matches(candidateScheme, candidateHost, candidatePort)) {
                return true
            }
            return targetKey != LOCAL_TARGET_KEY &&
                candidateScheme.equals("https", ignoreCase = true) &&
                AllowedOrigin.isCloudflareAccessHost(candidateHost)
        }

        internal fun sanitizeDownloadFileName(rawName: String): String {
            val baseLeaf = rawName.substringAfterLast('/').substringAfterLast('\\')
            val stripped = baseLeaf
                .replace(Regex("[\\u0000-\\u001F\\u007F]"), "")
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .trimStart('.')
            if (stripped.isBlank()) return "openvibe-export.bin"
            val dotIdx = stripped.lastIndexOf('.')
            return if (dotIdx > 0 && dotIdx < stripped.length - 1) {
                val base = stripped.substring(0, dotIdx).take(MAX_FILENAME_BASE_LEN).ifBlank { "openvibe-export" }
                val ext = stripped.substring(dotIdx + 1).take(MAX_FILENAME_EXT_LEN)
                "$base.$ext"
            } else {
                stripped.replace(".", "_").take(MAX_FILENAME_BASE_LEN).ifBlank { "openvibe-export.bin" }
            }
        }

        internal fun resolveUniqueDownloadFile(targetDir: File, sanitizedFileName: String): File {
            val canonicalDir = targetDir.canonicalPath
            val prefix = if (canonicalDir.endsWith(File.separator)) canonicalDir else "$canonicalDir${File.separator}"
            val dotIdx = sanitizedFileName.lastIndexOf('.')
            val stem = if (dotIdx > 0) sanitizedFileName.substring(0, dotIdx) else sanitizedFileName
            val ext = if (dotIdx > 0) sanitizedFileName.substring(dotIdx) else ""
            var attempt = 0
            while (attempt < 10_000) {
                val name = if (attempt == 0) sanitizedFileName else "$stem ($attempt)$ext"
                val candidate = File(targetDir, name)
                val canonical = candidate.canonicalPath
                require(canonical.startsWith(prefix)) { "Resolved download path escapes target directory" }
                if (!candidate.exists()) return candidate
                attempt++
            }
            error("Too many colliding download files for $sanitizedFileName")
        }

        internal fun reserveUniqueDownloadFile(targetDir: File, sanitizedFileName: String): File {
            val canonicalDir = targetDir.canonicalPath
            val prefix = if (canonicalDir.endsWith(File.separator)) canonicalDir else "$canonicalDir${File.separator}"
            val dotIdx = sanitizedFileName.lastIndexOf('.')
            val stem = if (dotIdx > 0) sanitizedFileName.substring(0, dotIdx) else sanitizedFileName
            val ext = if (dotIdx > 0) sanitizedFileName.substring(dotIdx) else ""
            var attempt = 0
            while (attempt < 10_000) {
                val name = if (attempt == 0) sanitizedFileName else "$stem ($attempt)$ext"
                val candidate = File(targetDir, name)
                val canonical = candidate.canonicalPath
                require(canonical.startsWith(prefix)) { "Resolved download path escapes target directory" }
                try {
                    java.nio.file.Files.createFile(candidate.toPath())
                    return candidate
                } catch (_: java.nio.file.FileAlreadyExistsException) {
                    attempt++
                }
            }
            error("Too many colliding download files for $sanitizedFileName")
        }

        internal fun decodeAndSaveBase64Download(
            base64Data: String,
            requestedFileName: String,
            targetDir: File,
            base64Decoder: (String) -> ByteArray = { encoded ->
                Base64.decode(encoded, Base64.DEFAULT)
            },
        ): Result<File> = runCatching {
            require(base64Data.isNotEmpty()) { "Empty download payload" }
            require(base64Data.length <= MAX_BASE64_DOWNLOAD_CHARS) { "Download payload exceeds 25 MiB limit" }
            val bytes = base64Decoder(base64Data)
            require(bytes.isNotEmpty()) { "Decoded download is empty" }
            require(bytes.size <= MAX_DOWNLOAD_BYTES) { "Decoded download exceeds 25 MiB limit" }

            if (!targetDir.exists()) targetDir.mkdirs()
            val safeName = sanitizeDownloadFileName(requestedFileName)
            val destination = reserveUniqueDownloadFile(targetDir, safeName)
            val tempFile = File.createTempFile(".openvibe-dl-", ".tmp", targetDir)
            try {
                FileOutputStream(tempFile).use { out ->
                    out.write(bytes)
                    out.flush()
                    out.fd.sync()
                }
                if (!tempFile.renameTo(destination)) {
                    tempFile.copyTo(destination, overwrite = true)
                    tempFile.delete()
                }
                destination
            } catch (err: Throwable) {
                tempFile.delete()
                destination.delete()
                throw err
            }
        }
    }
}
