// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.ui

import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.core.chambers.RemoteChamberProfile
import ai.openvibe.android.engine.runtime.OpenChamberServerState
import ai.openvibe.android.web.OpenChamberWebViewPool
import ai.openvibe.android.web.PooledWebSlot
import ai.openvibe.android.web.WebAuthOutcome
import ai.openvibe.android.web.WebSessionAuthenticator
import android.app.Activity
import android.content.ActivityNotFoundException
import android.net.Uri
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.webkit.WebViewCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

sealed interface ChamberTarget {
    val id: String
    val displayTitle: String

    data class Local(
        val state: OpenChamberServerState,
        val activeWorkspaceDir: String,
    ) : ChamberTarget {
        override val id: String = "local"
        override val displayTitle: String = "OpenVibe Local (${activeWorkspaceDir.substringAfterLast('/')})"
    }

    data class Remote(
        val profile: RemoteChamberProfile,
        val password: String?,
        val credentialsLoading: Boolean = false,
    ) : ChamberTarget {
        override val id: String = profile.id
        override val displayTitle: String = profile.name
    }
}

private fun shortSessionDigest(value: String?): String {
    if (value.isNullOrEmpty()) return "none"
    return MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .take(8)
        .joinToString("") { "%02x".format(it) }
}

private fun normalizeAcceptTypes(rawTypes: Array<String>?): Array<String> {
    val mimeMap = MimeTypeMap.getSingleton()
    val resolved = rawTypes.orEmpty()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .mapNotNull { entry ->
            when {
                entry.contains('/') -> entry
                entry.startsWith('.') -> mimeMap.getMimeTypeFromExtension(entry.removePrefix(".").lowercase())
                else -> null
            }
        }
        .distinct()
    return if (resolved.isNotEmpty()) resolved.toTypedArray() else arrayOf("*/*")
}

@Composable
fun WebScreen(
    target: ChamberTarget,
    webViewPool: OpenChamberWebViewPool,
    keepScreenAwake: Boolean,
    onNavigateHome: () -> Unit,
    onNavigateSettings: () -> Unit,
    onPickPhoneFolder: () -> Unit,
    onRestartLocalEngine: () -> Unit,
    modifier: Modifier = Modifier,
    onNotice: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val hostView = LocalView.current
    val scope = rememberCoroutineScope()
    val colors = OpenCodeTheme.colors

    var pendingFileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    val multiFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        pendingFileCallback?.onReceiveValue(uris.toTypedArray())
        pendingFileCallback = null
    }
    val singleFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        pendingFileCallback?.onReceiveValue(if (uri != null) arrayOf(uri) else emptyArray())
        pendingFileCallback = null
    }

    DisposableEffect(context, hostView, keepScreenAwake, colors.isDark) {
        val window = (context as? Activity)?.window
        val insetsController = window?.let { WindowCompat.getInsetsController(it, hostView) }
        insetsController?.isAppearanceLightStatusBars = false
        insetsController?.isAppearanceLightNavigationBars = false
        if (keepScreenAwake && window != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            insetsController?.isAppearanceLightStatusBars = !colors.isDark
            insetsController?.isAppearanceLightNavigationBars = !colors.isDark
            if (keepScreenAwake && window != null) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            pendingFileCallback?.onReceiveValue(null)
            pendingFileCallback = null
        }
    }

    DisposableEffect(target.id) {
        onDispose {
            webViewPool.pauseInactive(null)
        }
    }

    val isRemoteCredentialsLoading = (target as? ChamberTarget.Remote)?.credentialsLoading == true
    val resolvedEndpoint: Triple<String, String?, Boolean>? = when (target) {
        is ChamberTarget.Local -> when (val s = target.state) {
            is OpenChamberServerState.Running -> Triple(s.baseUrl, s.uiPassword, true)
            else -> null
        }
        is ChamberTarget.Remote -> Triple(
            target.profile.baseUrl,
            target.password,
            target.profile.allowInsecureHttp,
        )
    }
    val endpointSessionKey: String? = when (target) {
        is ChamberTarget.Local -> when (val s = target.state) {
            is OpenChamberServerState.Running ->
                "${s.baseUrl}|${s.instanceId}|${s.prootPid}|${target.activeWorkspaceDir}|${shortSessionDigest(s.uiPassword)}"
            else -> null
        }
        is ChamberTarget.Remote -> if (target.credentialsLoading) {
            null
        } else {
            "${target.profile.baseUrl}|${target.profile.defaultDirectory}|${target.profile.username}|${shortSessionDigest(target.password)}"
        }
    }

    var activeSlot by remember(target.id) { mutableStateOf<PooledWebSlot?>(null) }
    var isAuthenticating by remember(target.id) { mutableStateOf(false) }
    var pageReady by remember(target.id) { mutableStateOf(false) }
    var domMounted by remember(target.id) { mutableStateOf(false) }
    var errorState by remember(target.id) { mutableStateOf<String?>(null) }
    var menuExpanded by remember(target.id) { mutableStateOf(false) }
    var reloadNonce by remember(target.id) { mutableStateOf(0) }
    var lastHandledReloadNonce by remember(target.id) { mutableStateOf(0) }

    val desiredMobileUrl = resolvedEndpoint?.let { (base, _, _) ->
        val clean = base.trimEnd('/')
        if (target is ChamberTarget.Remote && target.profile.defaultDirectory.isNotBlank()) {
            val encodedDir = Uri.encode(target.profile.defaultDirectory)
            "$clean/mobile.html?directory=$encodedDir"
        } else {
            "$clean/mobile.html"
        }
    }

    LaunchedEffect(target.id, desiredMobileUrl, endpointSessionKey, isRemoteCredentialsLoading, reloadNonce) {
        val endpoint = resolvedEndpoint ?: return@LaunchedEffect
        val url = desiredMobileUrl ?: return@LaunchedEffect
        if (isRemoteCredentialsLoading) {
            isAuthenticating = true
            errorState = null
            return@LaunchedEffect
        }
        val (baseUrl, password, allowInsecureHttp) = endpoint
        errorState = null
        isAuthenticating = true

        val slot = webViewPool.acquireOrCreate(
            context = context,
            targetId = target.id,
            baseUrl = baseUrl,
            onRequestFileChooser = { cb, params ->
                pendingFileCallback?.onReceiveValue(null)
                pendingFileCallback = cb
                val accept = normalizeAcceptTypes(params.acceptTypes)
                try {
                    if (params.mode == android.webkit.WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                        multiFilePicker.launch(accept)
                    } else {
                        singleFilePicker.launch(accept)
                    }
                } catch (_: ActivityNotFoundException) {
                    pendingFileCallback?.onReceiveValue(null)
                    pendingFileCallback = null
                    onNotice("No file picker app available on this device.")
                }
            },
            onPageReadyChanged = { ready -> pageReady = ready },
            onLoadFailure = { err -> errorState = err },
            onOpenControlRoom = onNavigateHome,
            onNotice = onNotice,
            backgroundColor = colors.canvas.toArgb(),
        )
        webViewPool.onResume(target.id)
        activeSlot = slot
        pageReady = slot.isPageReady

        val authOutcome = WebSessionAuthenticator.authenticateSession(
            baseUrl = baseUrl,
            password = password,
            username = (target as? ChamberTarget.Remote)?.profile?.username.orEmpty(),
            cookieManager = slot.profileHandle.cookieManager,
            allowInsecureHttp = allowInsecureHttp,
        )
        isAuthenticating = false

        when (authOutcome) {
            WebAuthOutcome.Authenticated -> {
                val explicitReload = reloadNonce != lastHandledReloadNonce
                lastHandledReloadNonce = reloadNonce
                val needsReload = slot.loadedUrl != url ||
                    slot.sessionFingerprint != endpointSessionKey ||
                    explicitReload
                if (needsReload) {
                    pageReady = false
                    domMounted = false
                    slot.webView.clearJsErrors()
                    slot.loadedUrl = url
                    slot.sessionFingerprint = endpointSessionKey
                    slot.isPageReady = false
                    slot.webView.loadUrl(url)
                } else if (slot.isPageReady) {
                    domMounted = true
                }
            }
            is WebAuthOutcome.NeedsCredentials -> {
                errorState = authOutcome.message
            }
            is WebAuthOutcome.Error -> {
                errorState = authOutcome.message
            }
        }
    }

    // Blank-DOM watchdog: never leave the user staring at a silent dark screen if #root fails to mount.
    LaunchedEffect(activeSlot, pageReady, domMounted, errorState, reloadNonce) {
        val slot = activeSlot ?: return@LaunchedEffect
        if (!pageReady || domMounted || errorState != null) return@LaunchedEffect
        val wv = slot.webView
        val mounted = AtomicBoolean(false)
        for (attempt in 0 until 60) { // up to ~18s after onPageFinished
            wv.evaluateJavascript(
                "(function(){var r=document.getElementById('root');if(r){return String(r.childElementCount);}return (document.body&&document.body.innerText&&document.body.innerText.trim().length>0)?'1':'-1';})()",
            ) { res ->
                val count = res?.trim()?.trim('"')?.toIntOrNull() ?: 0
                if (count > 0 && mounted.compareAndSet(false, true)) {
                    domMounted = true
                }
            }
            delay(300L)
            if (mounted.get() || domMounted) return@LaunchedEffect
        }
        val webVer = runCatching { WebViewCompat.getCurrentWebViewPackage(context)?.versionName }.getOrNull() ?: "unknown"
        val jsErr = wv.lastJsErrorSummary()
        errorState = buildString {
            append("OpenChamber UI loaded but did not finish rendering (#root empty).")
            if (!jsErr.isNullOrBlank()) {
                append("\nJS Error: ")
                append(jsErr)
            }
            append("\nWebView: ")
            append(webVer)
        }
    }

    BackHandler {
        val wv = activeSlot?.webView
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            onNavigateHome()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF131211))
            .windowInsetsPadding(WindowInsets.safeDrawing.union(WindowInsets.ime))
            .testTag("openvibe_web_screen"),
    ) {
        // Slim, zero-overlap OpenVibe top bar above OpenChamber WebView (keeps header icons uncovered & active folder visible)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
                .background(Color(0xFF131211))
                .padding(horizontal = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val folderChipLabel = when (target) {
                is ChamberTarget.Local -> target.activeWorkspaceDir
                    .removePrefix("/storage/emulated/0/")
                    .removePrefix("/root/")
                is ChamberTarget.Remote -> target.profile.name
            }
            Surface(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .padding(end = 8.dp)
                    .clickable {
                        if (target is ChamberTarget.Local) onPickPhoneFolder() else onNavigateHome()
                    },
                shape = RoundedCornerShape(999.dp),
                color = Color(0xFF1E1C1A),
                border = BorderStroke(1.dp, Color(0xFF312E2B)),
            ) {
                LtrCodeSubtree {
                    Text(
                        text = if (target is ChamberTarget.Local) folderChipLabel else "Remote: $folderChipLabel",
                        fontFamily = OpenCodeFonts.jetbrainsMono,
                        fontSize = 11.sp,
                        color = Color(0xFFD0D4DC),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }

            Box {
                Surface(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.testTag("openvibe_web_edge_handle"),
                    shape = RoundedCornerShape(999.dp),
                    color = Color(0xFF23211E),
                    border = BorderStroke(1.dp, Color(0xFF3E3A36)),
                ) {
                    Text(
                        text = "OV • Menu",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFFE6EDF5),
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }

                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text("Control Room (Home)") },
                        onClick = {
                            menuExpanded = false
                            onNavigateHome()
                        },
                    )
                    if (target is ChamberTarget.Local) {
                        DropdownMenuItem(
                            text = { Text("Choose Folder on Phone") },
                            onClick = {
                                menuExpanded = false
                                onPickPhoneFolder()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Settings & Remote Chambers") },
                        onClick = {
                            menuExpanded = false
                            onNavigateSettings()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Reload Web UI") },
                        onClick = {
                            menuExpanded = false
                            scope.launch { reloadNonce++ }
                        },
                    )
                }
            }
        }
        HorizontalDivider(thickness = 1.dp, color = Color(0xFF242220))

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color(0xFF131211)),
        ) {
            val currentSlot = activeSlot
            if (currentSlot != null && resolvedEndpoint != null && errorState == null) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        FrameLayout(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                        }
                    },
                    update = { container ->
                        val wv = currentSlot.webView
                        if (wv.parent !== container) {
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            container.removeAllViews()
                            container.addView(
                                wv,
                                FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                ),
                            )
                        }
                    },
                )
            }

            // Waiting / Error overlay when server isn't running yet or auth failed
            if (resolvedEndpoint == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Surface(
                        modifier = Modifier.padding(24.dp),
                        shape = RoundedCornerShape(16.dp),
                        color = colors.groupedCard,
                        border = BorderStroke(1.dp, colors.border),
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            val localState = (target as? ChamberTarget.Local)?.state
                            if (localState is OpenChamberServerState.Failed) {
                                Text(
                                    text = "Local Engine Stopped",
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.strongText,
                                )
                                LtrCodeSubtree {
                                    Text(
                                        text = localState.message,
                                        fontSize = 13.sp,
                                        color = colors.danger,
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Button(onClick = onRestartLocalEngine) { Text("Restart Engine") }
                                    OutlinedButton(onClick = onNavigateHome) { Text("Control Room") }
                                }
                            } else if (localState is OpenChamberServerState.Stopped) {
                                Text(
                                    text = "Local Engine Paused",
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.strongText,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Button(onClick = onRestartLocalEngine) { Text("Start Engine") }
                                    OutlinedButton(onClick = onNavigateHome) { Text("Control Room") }
                                }
                            } else {
                                CircularProgressIndicator()
                                Text(
                                    text = "Starting OpenChamber & OpenCode...",
                                    fontSize = 14.sp,
                                    color = colors.strongText,
                                )
                                OutlinedButton(onClick = onNavigateHome) { Text("Control Room") }
                            }
                        }
                    }
                }
            } else if (errorState != null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Surface(
                        modifier = Modifier.padding(24.dp).fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = colors.groupedCard,
                        border = BorderStroke(1.dp, colors.border),
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = "Unable to Open Chamber",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.strongText,
                            )
                            LtrCodeSubtree {
                                Text(
                                    text = errorState.orEmpty(),
                                    fontFamily = OpenCodeFonts.jetbrainsMono,
                                    fontSize = 12.sp,
                                    color = colors.danger,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(onClick = {
                                    errorState = null
                                    reloadNonce++
                                }) { Text("Retry") }
                                OutlinedButton(onClick = onNavigateSettings) { Text("Settings") }
                                OutlinedButton(onClick = onNavigateHome) { Text("Home") }
                            }
                        }
                    }
                }
            } else if (isAuthenticating || !pageReady || !domMounted) {
                Box(
                    modifier = Modifier.fillMaxSize().background(Color(0xD9131211)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator()
                        Text(
                            text = when {
                                isAuthenticating -> "Authenticating session..."
                                !pageReady -> "Loading OpenChamber UI..."
                                else -> "Starting OpenChamber interface..."
                            },
                            fontSize = 13.sp,
                            color = Color(0xFFA6ADBA),
                        )
                    }
                }
            }
        }
    }
}
