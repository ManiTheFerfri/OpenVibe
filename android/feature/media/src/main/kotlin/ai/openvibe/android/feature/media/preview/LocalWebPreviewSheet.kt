// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.media.preview

import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.ui.state.UiHarnessConstants
import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.launch

enum class PreviewViewportMode(val widthPx: Int, val label: String) {
    MOBILE_390(390, "Mobile 390px"),
    DESKTOP_1280(1280, "Desktop 1280px"),
}

/**
 * Formats captured console errors into a prompt-safe `<untrusted_browser_console_output>` fence
 * truncated strictly to `4,096` UTF-8 bytes with triple backticks escaped (`§4.5.2`).
 */
object BrowserConsoleErrorFormatter {
    const val MAX_PAYLOAD_BYTES: Int = UiHarnessConstants.CONSOLE_ERROR_FENCE_MAX_BYTES

    fun formatFencedOutput(errors: List<String>): String {
        if (errors.isEmpty()) {
            return "<untrusted_browser_console_output>\n</untrusted_browser_console_output>"
        }
        val escaped = errors.joinToString("\n") { line ->
            line.replace("```", "\\`\\`\\`")
        }
        val bounded = truncateUtf8(escaped, MAX_PAYLOAD_BYTES)
        return "<untrusted_browser_console_output>\n$bounded\n</untrusted_browser_console_output>"
    }

    internal fun truncateUtf8(text: String, maxBytes: Int): String {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size <= maxBytes) return text
        var end = maxBytes
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) {
            end--
        }
        return String(bytes, 0, end, StandardCharsets.UTF_8)
    }
}

/**
 * Cookie-gated, leak-free local web preview sheet (`§4.5.2`, `M18`):
 * - `92%` height modal sheet with editable manual port bar (`1024..65535`), path/URL bar & Reload.
 * - `Mobile 390px` vs `Desktop 1280px` viewport mode toggle.
 * - Console error counter badge + `Copy Console Error to Prompt` (`<= 4,096 B` untrusted fence).
 * - `Open in External Browser` launcher.
 * - Hard blocks `allowFileAccess`, `allowContentAccess`, and `blockedInternalPorts`.
 * - Enforces predictive back navigating WebView history first before dismissing the sheet, and
 *   disposes Chromium WebView cleanly inside `DisposableEffect`.
 */
@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalWebPreviewSheet(
    initialPort: Int,
    bootstrapUrl: String,
    blockedInternalPorts: Set<Int> = setOf(4096, 4097, 4098, 4099),
    onSwitchPort: suspend (Int) -> Result<String>,
    onStageConsoleErrorToPrompt: (String) -> Unit,
    onDismiss: () -> Unit,
    externalBrowserLauncher: ((Uri) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = OpenCodeTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var activePort by remember(initialPort) { mutableIntStateOf(initialPort) }
    var portInput by remember(initialPort) { mutableStateOf(initialPort.toString()) }
    var pathInput by remember { mutableStateOf("/") }
    var currentUrl by remember(bootstrapUrl) { mutableStateOf(bootstrapUrl) }
    var portError by remember { mutableStateOf<String?>(null) }
    var viewportMode by remember { mutableStateOf(PreviewViewportMode.MOBILE_390) }
    var canGoBack by remember { mutableStateOf(false) }
    val consoleErrors = remember { mutableStateListOf<String>() }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    BackHandler(enabled = true) {
        val wv = webViewRef
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
            canGoBack = wv.canGoBack()
        } else {
            onDismiss()
        }
    }

    LaunchedEffect(viewportMode, webViewRef) {
        val wv = webViewRef ?: return@LaunchedEffect
        wv.settings.useWideViewPort = viewportMode == PreviewViewportMode.DESKTOP_1280
        wv.settings.loadWithOverviewMode = viewportMode == PreviewViewportMode.DESKTOP_1280
        val viewportMeta = "width=${viewportMode.widthPx}, initial-scale=1.0"
        wv.evaluateJavascript(
            """
            (function(){
              var m = document.querySelector('meta[name=viewport]');
              if (!m) { m = document.createElement('meta'); m.name='viewport'; document.head && document.head.appendChild(m); }
              if (m) m.content = '$viewportMeta';
            })();
            """.trimIndent(),
            null,
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.let { wv ->
                wv.stopLoading()
                wv.clearHistory()
                wv.loadUrl("about:blank")
                wv.removeAllViews()
                wv.destroy()
            }
            webViewRef = null
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.groupedCanvas,
        modifier = modifier.testTag("openvibe_local_web_preview_sheet"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.92f)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Top bar: manual port bar + Go + Reload + Close
            LtrCodeSubtree {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedTextField(
                        value = portInput,
                        onValueChange = { portInput = it.filter { ch -> ch.isDigit() }.take(5) },
                        singleLine = true,
                        label = { Text("Port", style = OpenCodeTextStyles.caption2) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier
                            .weight(0.32f)
                            .testTag("openvibe_preview_port_input"),
                    )
                    OutlinedTextField(
                        value = pathInput,
                        onValueChange = { pathInput = it },
                        singleLine = true,
                        label = { Text("Path", style = OpenCodeTextStyles.caption2) },
                        modifier = Modifier
                            .weight(0.45f)
                            .testTag("openvibe_preview_path_input"),
                    )
                    OutlinedButton(
                        onClick = {
                            val parsed = portInput.toIntOrNull()
                            if (parsed == null || parsed !in 1024..65535) {
                                portError = "Port must be 1024..65535"
                                return@OutlinedButton
                            }
                            if (parsed in blockedInternalPorts) {
                                portError = "Port $parsed blocked (internal engine port)"
                                return@OutlinedButton
                            }
                            scope.launch {
                                val switched = onSwitchPort(parsed)
                                switched.onSuccess { newBootstrapUrl ->
                                    portError = null
                                    activePort = parsed
                                    consoleErrors.clear()
                                    val cleanPath = pathInput.trim().let { p ->
                                        if (p.isEmpty() || !p.startsWith('/') || p.startsWith("//") || p.startsWith("/\\")) "/" else p
                                    }
                                    val targetUrl = runCatching {
                                        val u = Uri.parse(newBootstrapUrl)
                                        if (u.getQueryParameter("nonce") != null && cleanPath != "/") {
                                            val b = u.buildUpon().clearQuery()
                                            for (k in u.queryParameterNames) {
                                                if (k != "redirect") {
                                                    b.appendQueryParameter(k, u.getQueryParameter(k))
                                                }
                                            }
                                            b.appendQueryParameter("redirect", cleanPath)
                                            b.build().toString()
                                        } else {
                                            newBootstrapUrl
                                        }
                                    }.getOrDefault(newBootstrapUrl)
                                    currentUrl = targetUrl
                                    webViewRef?.loadUrl(targetUrl)
                                }.onFailure { err ->
                                    portError = err.message ?: "Unable to connect to port $parsed"
                                }
                            }
                        },
                        border = BorderStroke(1.dp, colors.border),
                        contentPadding = PaddingValues(horizontal = 10.dp),
                        modifier = Modifier
                            .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                            .testTag("openvibe_preview_go_btn"),
                    ) {
                        Text("Go", style = OpenCodeTextStyles.caption1)
                    }
                    OutlinedButton(
                        onClick = { webViewRef?.reload() },
                        border = BorderStroke(1.dp, colors.border),
                        contentPadding = PaddingValues(horizontal = 10.dp),
                        modifier = Modifier
                            .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                            .testTag("openvibe_preview_reload_btn"),
                    ) {
                        Text("Reload", style = OpenCodeTextStyles.caption1)
                    }
                }
            }

            if (portError != null) {
                Text(
                    text = portError.orEmpty(),
                    style = OpenCodeTextStyles.caption1,
                    color = colors.destructive,
                    modifier = Modifier.testTag("openvibe_preview_port_error"),
                )
            }

            // Secondary toolbar: viewport toggle + console errors + external browser + close
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = viewportMode == PreviewViewportMode.MOBILE_390,
                    onClick = { viewportMode = PreviewViewportMode.MOBILE_390 },
                    label = { Text("390px", style = OpenCodeTextStyles.caption2) },
                    modifier = Modifier
                        .defaultMinSize(minHeight = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .testTag("openvibe_preview_viewport_390"),
                )
                FilterChip(
                    selected = viewportMode == PreviewViewportMode.DESKTOP_1280,
                    onClick = { viewportMode = PreviewViewportMode.DESKTOP_1280 },
                    label = { Text("1280px", style = OpenCodeTextStyles.caption2) },
                    modifier = Modifier
                        .defaultMinSize(minHeight = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .testTag("openvibe_preview_viewport_1280"),
                )
                OutlinedButton(
                    onClick = {
                        onStageConsoleErrorToPrompt(
                            BrowserConsoleErrorFormatter.formatFencedOutput(consoleErrors),
                        )
                    },
                    enabled = consoleErrors.isNotEmpty(),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = if (consoleErrors.isNotEmpty()) colors.destructive else colors.secondaryText,
                    ),
                    border = BorderStroke(1.dp, colors.border),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .testTag("openvibe_preview_console_copy_btn"),
                ) {
                    Text(
                        text = "Errors (${consoleErrors.size})",
                        style = OpenCodeTextStyles.caption2.copy(fontWeight = FontWeight.Medium),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedButton(
                    onClick = {
                        val safePath = if (pathInput.startsWith('/')) pathInput else "/$pathInput"
                        val uri = Uri.parse("http://127.0.0.1:$activePort$safePath")
                        if (externalBrowserLauncher != null) {
                            externalBrowserLauncher(uri)
                        } else {
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        }
                    },
                    border = BorderStroke(1.dp, colors.border),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                    modifier = Modifier
                        .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .testTag("openvibe_preview_external_btn"),
                ) {
                    Text("External", style = OpenCodeTextStyles.caption2)
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .testTag("openvibe_preview_close_btn"),
                ) {
                    Text("Close", style = OpenCodeTextStyles.caption2)
                }
            }

            // Hardened WebView surface
            Surface(
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, colors.border),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .testTag("openvibe_preview_webview_container"),
            ) {
                LtrCodeSubtree(Modifier.fillMaxSize()) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                @Suppress("DEPRECATION")
                                settings.allowFileAccessFromFileURLs = false
                                @Suppress("DEPRECATION")
                                settings.allowUniversalAccessFromFileURLs = false
                                settings.useWideViewPort = viewportMode == PreviewViewportMode.DESKTOP_1280
                                settings.loadWithOverviewMode = viewportMode == PreviewViewportMode.DESKTOP_1280

                                webChromeClient = object : WebChromeClient() {
                                    override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                                        if (msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                                            if (consoleErrors.size >= MAX_CAPTURED_CONSOLE_ERRORS) {
                                                consoleErrors.removeAt(0)
                                            }
                                            consoleErrors.add("[L${msg.lineNumber()}] ${msg.message()}")
                                        }
                                        return super.onConsoleMessage(msg)
                                    }
                                }

                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView,
                                        request: WebResourceRequest,
                                    ): Boolean {
                                        val scheme = request.url.scheme?.lowercase()
                                        if (scheme != "http" && scheme != "https") return true
                                        if (request.url.port in blockedInternalPorts) return true
                                        return false
                                    }

                                    override fun shouldInterceptRequest(
                                        view: WebView,
                                        request: WebResourceRequest,
                                    ): WebResourceResponse? {
                                        val reqPort = request.url.port
                                        if (reqPort in blockedInternalPorts) {
                                            return WebResourceResponse(
                                                "text/plain",
                                                "utf-8",
                                                403,
                                                "Forbidden",
                                                emptyMap(),
                                                ByteArrayInputStream("Blocked internal engine port".toByteArray()),
                                            )
                                        }
                                        return null
                                    }

                                    override fun onPageFinished(view: WebView, url: String?) {
                                        canGoBack = view.canGoBack()
                                        url?.let {
                                            runCatching { Uri.parse(it).encodedPath }
                                                .getOrNull()
                                                ?.let { p -> if (p.isNotBlank() && !p.startsWith("/__openvibe")) pathInput = p }
                                        }
                                    }
                                }

                                webViewRef = this
                                loadUrl(currentUrl)
                            }
                        },
                        update = { wv ->
                            webViewRef = wv
                            canGoBack = wv.canGoBack()
                        },
                    )
                }
            }
        }
    }
}

private const val MAX_CAPTURED_CONSOLE_ERRORS: Int = 100
