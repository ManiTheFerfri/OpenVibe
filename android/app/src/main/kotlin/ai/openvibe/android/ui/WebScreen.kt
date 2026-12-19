// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.ui

import ai.opencode.app.R
import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.openvibe.android.core.chambers.RemoteChamberProfile
import ai.openvibe.android.engine.runtime.OpenChamberServerState
import ai.openvibe.android.web.OpenChamberWebViewPool
import ai.openvibe.android.web.PooledWebSlot
import ai.openvibe.android.web.WebAuthOutcome
import ai.openvibe.android.web.WebSessionAuthenticator
import ai.openvibe.android.workspace.direct.DirectPhoneStorageManager
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.webkit.WebViewCompat
import kotlinx.coroutines.delay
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
        override val displayTitle: String =
            "OpenVibe Local (${activeWorkspaceDir.trimEnd('/').substringAfterLast('/').ifBlank { "Storage" }})"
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

private fun copyPlainText(context: Context, label: String, text: String) {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}

private fun hasActiveInternet(context: Context): Boolean {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
    val active = cm.activeNetwork ?: return false
    val caps = cm.getNetworkCapabilities(active) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
}

@OptIn(ExperimentalLayoutApi::class)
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
    onCopyLogs: (() -> Unit)? = null,
    onNotice: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val hostView = LocalView.current
    val haptics = LocalHapticFeedback.current
    val layoutDir = LocalLayoutDirection.current
    val colors = OpenCodeTheme.colors

    val noFilePickerMsg = stringResource(R.string.openvibe_web_no_file_picker)
    val errorCopiedMsg = stringResource(R.string.openvibe_error_copied)
    val blankDomErrorMsg = stringResource(R.string.openvibe_web_blank_dom_error)
    val phoneStorageFallback = stringResource(R.string.openvibe_phone_storage_label)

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

    // Match system bar icons to the active OpenCodeTheme (dark vs light) and restore prior state on dispose.
    DisposableEffect(context, hostView, keepScreenAwake, colors.isDark) {
        val window = (context as? Activity)?.window
        val insetsController = window?.let { WindowCompat.getInsetsController(it, hostView) }
        val priorLightStatusBars = insetsController?.isAppearanceLightStatusBars
        val priorLightNavBars = insetsController?.isAppearanceLightNavigationBars
        val useLightBars = !colors.isDark
        insetsController?.isAppearanceLightStatusBars = useLightBars
        insetsController?.isAppearanceLightNavigationBars = useLightBars
        if (keepScreenAwake && window != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            if (priorLightStatusBars != null) {
                insetsController.isAppearanceLightStatusBars = priorLightStatusBars
            }
            if (priorLightNavBars != null) {
                insetsController.isAppearanceLightNavigationBars = priorLightNavBars
            }
            if (keepScreenAwake && window != null) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    DisposableEffect(target.id) {
        onDispose {
            pendingFileCallback?.onReceiveValue(null)
            pendingFileCallback = null
            webViewPool.pauseInactive(null)
        }
    }

    // Non-destructive offline / reconnecting indicator for remote chambers.
    var isRemoteOffline by remember(target.id) { mutableStateOf(false) }
    DisposableEffect(context, target.id) {
        if (target !is ChamberTarget.Remote) {
            isRemoteOffline = false
            return@DisposableEffect onDispose {}
        }
        val cm = context.getSystemService(ConnectivityManager::class.java)
            ?: return@DisposableEffect onDispose {}
        isRemoteOffline = !hasActiveInternet(context)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                hostView.post { isRemoteOffline = false }
            }

            override fun onLost(network: Network) {
                hostView.post { isRemoteOffline = !hasActiveInternet(context) }
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val online = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                hostView.post { isRemoteOffline = !online }
            }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val registered = runCatching { cm.registerNetworkCallback(request, callback) }.isSuccess
        onDispose {
            if (registered) runCatching { cm.unregisterNetworkCallback(callback) }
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
    var loadProgress by remember(target.id) { mutableIntStateOf(0) }
    var errorState by remember(target.id) { mutableStateOf<String?>(null) }
    var menuExpanded by remember(target.id) { mutableStateOf(false) }
    var reloadNonce by remember(target.id) { mutableIntStateOf(0) }
    var lastHandledReloadNonce by remember(target.id) { mutableIntStateOf(0) }
    var showAccessoryBar by rememberSaveable { mutableStateOf(false) }
    var ctrlLatched by remember { mutableStateOf(false) }
    LaunchedEffect(showAccessoryBar) {
        if (!showAccessoryBar) ctrlLatched = false
    }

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
                    onNotice(noFilePickerMsg)
                }
            },
            onPageReadyChanged = { ready -> pageReady = ready },
            onLoadFailure = { err -> errorState = err },
            onOpenControlRoom = onNavigateHome,
            onNotice = onNotice,
            onProgressChanged = { progress -> loadProgress = progress },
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

        val explicitReload = reloadNonce != lastHandledReloadNonce
        lastHandledReloadNonce = reloadNonce

        when (authOutcome) {
            WebAuthOutcome.Authenticated -> {
                val needsReload = slot.loadedUrl != url ||
                    slot.sessionFingerprint != endpointSessionKey ||
                    explicitReload
                if (needsReload) {
                    pageReady = false
                    domMounted = false
                    loadProgress = 0
                    slot.webView.clearJsErrors()
                    slot.loadedUrl = url
                    slot.sessionFingerprint = endpointSessionKey
                    slot.isPageReady = false
                    slot.webView.loadUrl(url)
                } else if (slot.isPageReady) {
                    domMounted = true
                    loadProgress = 100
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

    // Blank-DOM watchdog: never leave the user staring at a silent screen if #root fails to mount.
    LaunchedEffect(activeSlot, pageReady, domMounted, errorState, reloadNonce) {
        val slot = activeSlot ?: return@LaunchedEffect
        if (!pageReady || domMounted || errorState != null) return@LaunchedEffect
        val wv = slot.webView
        val mounted = AtomicBoolean(false)
        for (attempt in 0 until 60) {
            if (activeSlot !== slot) return@LaunchedEffect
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
            append(blankDomErrorMsg)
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

    val topBarBg = colors.canvas
    val pillBg = colors.groupedCard
    val pillBorder = colors.border
    val overlayScrim = colors.canvas.copy(alpha = 0.88f)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(topBarBg)
            .windowInsetsPadding(WindowInsets.safeDrawing.union(WindowInsets.ime))
            .testTag("openvibe_web_screen"),
    ) {
        // Accessible >= 48dp top bar above OpenChamber WebView (zero overlap, theme-aware, RTL-safe).
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .background(topBarBg)
                .padding(horizontal = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val backDesc = stringResource(R.string.openvibe_web_back_description)
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clickable(role = Role.Button) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onNavigateHome()
                    }
                    .semantics { contentDescription = backDesc },
                contentAlignment = Alignment.Center,
            ) {
                OpenCodeIcon(
                    symbol = SFSymbol.ChevronBackward,
                    contentDescription = null,
                    size = 20.dp,
                    tint = colors.strongText,
                    modifier = Modifier.graphicsLayer {
                        scaleX = if (layoutDir == LayoutDirection.Rtl) -1f else 1f
                    },
                )
            }

            val folderChipLabel = when (target) {
                is ChamberTarget.Local -> target.activeWorkspaceDir
                    .trimEnd('/')
                    .removePrefix(DirectPhoneStorageManager.DEFAULT_PRIMARY_EXTERNAL_ROOT)
                    .removePrefix("/root")
                    .trimStart('/')
                    .ifBlank { phoneStorageFallback }
                is ChamberTarget.Remote -> target.profile.name.ifBlank { target.profile.baseUrl }
            }
            val remotePrefix = stringResource(R.string.openvibe_web_remote_prefix)

            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clickable(role = Role.Button) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        if (target is ChamberTarget.Local) onPickPhoneFolder() else onNavigateHome()
                    },
                contentAlignment = Alignment.CenterStart,
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = pillBg,
                    border = BorderStroke(1.dp, pillBorder),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        if (target is ChamberTarget.Remote) {
                            Text(
                                text = remotePrefix,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.secondaryText,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                        LtrCodeSubtree {
                            Text(
                                text = folderChipLabel,
                                fontFamily = OpenCodeFonts.jetbrainsMono,
                                fontSize = 11.sp,
                                color = colors.strongText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            val reloadDesc = stringResource(R.string.openvibe_web_reload_description)
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clickable(role = Role.Button) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        reloadNonce++
                    }
                    .semantics { contentDescription = reloadDesc },
                contentAlignment = Alignment.Center,
            ) {
                OpenCodeIcon(
                    symbol = SFSymbol.ArrowClockwise,
                    contentDescription = null,
                    size = 18.dp,
                    tint = colors.secondaryText,
                )
            }

            Box {
                val menuDesc = stringResource(R.string.openvibe_web_menu_description)
                Box(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clickable(role = Role.Button) {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            menuExpanded = true
                        }
                        .padding(horizontal = 2.dp)
                        .semantics { contentDescription = menuDesc }
                        .testTag("openvibe_web_edge_handle"),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = pillBg,
                        border = BorderStroke(1.dp, pillBorder),
                    ) {
                        Text(
                            text = stringResource(R.string.openvibe_web_menu_label),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.strongText,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
                }

                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.openvibe_web_menu_home)) },
                        onClick = {
                            menuExpanded = false
                            onNavigateHome()
                        },
                    )
                    if (target is ChamberTarget.Local) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.openvibe_web_menu_pick_folder)) },
                            onClick = {
                                menuExpanded = false
                                onPickPhoneFolder()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(
                                    if (showAccessoryBar) {
                                        R.string.openvibe_web_menu_hide_keys
                                    } else {
                                        R.string.openvibe_web_menu_show_keys
                                    },
                                ),
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            showAccessoryBar = !showAccessoryBar
                        },
                    )
                    if (onCopyLogs != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.openvibe_web_menu_copy_logs)) },
                            onClick = {
                                menuExpanded = false
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onCopyLogs()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.openvibe_web_menu_settings)) },
                        onClick = {
                            menuExpanded = false
                            onNavigateSettings()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.openvibe_web_menu_reload)) },
                        onClick = {
                            menuExpanded = false
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            reloadNonce++
                        },
                    )
                }
            }
        }

        // Slim 2dp determinate loading progress bar driven by WebChromeClient.onProgressChanged.
        val showProgressBar = resolvedEndpoint != null && errorState == null && (loadProgress in 1..99 || isAuthenticating)
        if (showProgressBar) {
            val pct = loadProgress.coerceIn(0, 100)
            val progressDesc = stringResource(R.string.openvibe_web_progress_description, pct)
            if (isAuthenticating && loadProgress == 0) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                        .semantics { contentDescription = progressDesc },
                    color = colors.accent,
                    trackColor = colors.border,
                )
            } else {
                LinearProgressIndicator(
                    progress = { pct / 100f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                        .semantics { contentDescription = progressDesc },
                    color = colors.accent,
                    trackColor = colors.border,
                )
            }
        } else {
            HorizontalDivider(thickness = 1.dp, color = colors.rowDivider)
        }

        // Non-destructive offline / reconnecting banner for remote chambers.
        AnimatedVisibility(visible = target is ChamberTarget.Remote && isRemoteOffline) {
            val warnBg = if (colors.isDark) Color(0xFF2E2311) else Color(0xFFFEF7E6)
            val warnInk = if (colors.isDark) Color(0xFFF6D38D) else Color(0xFF6B4C0E)
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { liveRegion = LiveRegionMode.Polite },
                color = warnBg,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OpenCodeIcon(
                        symbol = SFSymbol.WifiSlash,
                        contentDescription = null,
                        size = 16.dp,
                        tint = warnInk,
                    )
                    Text(
                        text = stringResource(R.string.openvibe_web_offline_banner),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = warnInk,
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(colors.canvas),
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

            if (resolvedEndpoint == null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(overlayScrim)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        )
                        .verticalScroll(rememberScrollState()),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        modifier = Modifier.padding(24.dp).widthIn(max = 520.dp).fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = colors.groupedCard,
                        border = BorderStroke(1.dp, colors.border),
                    ) {
                        Column(
                            modifier = Modifier
                                .padding(20.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            val localState = (target as? ChamberTarget.Local)?.state
                            if (localState is OpenChamberServerState.Failed) {
                                Text(
                                    text = stringResource(R.string.openvibe_web_engine_stopped),
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.strongText,
                                    modifier = Modifier.semantics { heading() },
                                )
                                SelectionContainer {
                                    LtrCodeSubtree {
                                        Text(
                                            text = localState.message,
                                            fontSize = 13.sp,
                                            color = colors.danger,
                                        )
                                    }
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Button(
                                        onClick = {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            onRestartLocalEngine()
                                        },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        Text(stringResource(R.string.openvibe_web_btn_restart_engine))
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            copyPlainText(context, "OpenVibe Error", localState.message)
                                            onNotice(errorCopiedMsg)
                                        },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        Text(stringResource(R.string.openvibe_action_copy_error))
                                    }
                                    OutlinedButton(
                                        onClick = onNavigateHome,
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        Text(stringResource(R.string.openvibe_action_control_room))
                                    }
                                }
                            } else if (localState is OpenChamberServerState.Stopped) {
                                Text(
                                    text = stringResource(R.string.openvibe_web_engine_paused),
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.strongText,
                                    modifier = Modifier.semantics { heading() },
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Button(
                                        onClick = {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            onRestartLocalEngine()
                                        },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        Text(stringResource(R.string.openvibe_web_btn_start_engine))
                                    }
                                    OutlinedButton(
                                        onClick = onNavigateHome,
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        Text(stringResource(R.string.openvibe_action_control_room))
                                    }
                                }
                            } else {
                                CircularProgressIndicator()
                                Text(
                                    text = stringResource(R.string.openvibe_web_starting_engine),
                                    fontSize = 14.sp,
                                    color = colors.strongText,
                                )
                                OutlinedButton(
                                    onClick = onNavigateHome,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(stringResource(R.string.openvibe_action_control_room))
                                }
                            }
                        }
                    }
                }
            } else if (errorState != null) {
                val errText = errorState.orEmpty()
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(overlayScrim)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        )
                        .verticalScroll(rememberScrollState()),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        modifier = Modifier.padding(24.dp).widthIn(max = 520.dp).fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = colors.groupedCard,
                        border = BorderStroke(1.dp, colors.border),
                    ) {
                        Column(
                            modifier = Modifier
                                .padding(20.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.openvibe_web_error_title),
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.strongText,
                                modifier = Modifier.semantics { heading() },
                            )
                            SelectionContainer {
                                LtrCodeSubtree {
                                    Text(
                                        text = errText,
                                        fontFamily = OpenCodeFonts.jetbrainsMono,
                                        fontSize = 12.sp,
                                        color = colors.danger,
                                    )
                                }
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Button(
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        errorState = null
                                        reloadNonce++
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(stringResource(R.string.openvibe_action_retry))
                                }
                                OutlinedButton(
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        copyPlainText(context, "OpenVibe Error", errText)
                                        onNotice(errorCopiedMsg)
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(stringResource(R.string.openvibe_action_copy_error))
                                }
                                OutlinedButton(
                                    onClick = onNavigateSettings,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(stringResource(R.string.openvibe_action_settings))
                                }
                                OutlinedButton(
                                    onClick = onNavigateHome,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(stringResource(R.string.openvibe_action_home))
                                }
                            }
                        }
                    }
                }
            } else if (isAuthenticating || !pageReady || !domMounted) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(overlayScrim)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        )
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(24.dp),
                    ) {
                        CircularProgressIndicator()
                        Text(
                            text = when {
                                isAuthenticating -> stringResource(R.string.openvibe_web_auth_loading)
                                !pageReady -> stringResource(R.string.openvibe_web_page_loading)
                                else -> stringResource(R.string.openvibe_web_dom_loading)
                            },
                            fontSize = 13.sp,
                            color = colors.secondaryText,
                        )
                    }
                }
            }
        }

        // Optional collapsible Mobile Coding Accessory Bar (collapsed by default).
        AnimatedVisibility(visible = showAccessoryBar && resolvedEndpoint != null && errorState == null) {
            Column {
                HorizontalDivider(thickness = 1.dp, color = colors.rowDivider)
                val ctrlActiveDesc = stringResource(R.string.openvibe_web_key_ctrl_active)
                val ctrlInactiveDesc = stringResource(R.string.openvibe_web_key_ctrl_inactive)
                val upDesc = stringResource(R.string.openvibe_web_key_up)
                val downDesc = stringResource(R.string.openvibe_web_key_down)
                val slashDesc = stringResource(R.string.openvibe_web_key_slash)

                LtrCodeSubtree {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(colors.groupedCard)
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AccessoryKeyButton(
                            label = "Esc",
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                activeSlot?.webView?.dispatchAccessoryKey(KeyEvent.KEYCODE_ESCAPE, ctrl = ctrlLatched)
                                ctrlLatched = false
                            },
                        )
                        AccessoryKeyButton(
                            label = "Tab",
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                activeSlot?.webView?.dispatchAccessoryKey(KeyEvent.KEYCODE_TAB, ctrl = ctrlLatched)
                                ctrlLatched = false
                            },
                        )
                        AccessoryKeyButton(
                            label = "Ctrl",
                            active = ctrlLatched,
                            stateDesc = if (ctrlLatched) ctrlActiveDesc else ctrlInactiveDesc,
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                ctrlLatched = !ctrlLatched
                            },
                        )
                        if (ctrlLatched) {
                            AccessoryKeyButton(
                                label = "^C",
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    activeSlot?.webView?.dispatchAccessoryKey(KeyEvent.KEYCODE_C, ctrl = true)
                                    ctrlLatched = false
                                },
                            )
                            AccessoryKeyButton(
                                label = "^D",
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    activeSlot?.webView?.dispatchAccessoryKey(KeyEvent.KEYCODE_D, ctrl = true)
                                    ctrlLatched = false
                                },
                            )
                            AccessoryKeyButton(
                                label = "^L",
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    activeSlot?.webView?.dispatchAccessoryKey(KeyEvent.KEYCODE_L, ctrl = true)
                                    ctrlLatched = false
                                },
                            )
                        }
                        AccessoryKeyButton(
                            label = "↑",
                            contentDesc = upDesc,
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                activeSlot?.webView?.dispatchAccessoryKey(KeyEvent.KEYCODE_DPAD_UP, ctrl = ctrlLatched)
                                ctrlLatched = false
                            },
                        )
                        AccessoryKeyButton(
                            label = "↓",
                            contentDesc = downDesc,
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                activeSlot?.webView?.dispatchAccessoryKey(KeyEvent.KEYCODE_DPAD_DOWN, ctrl = ctrlLatched)
                                ctrlLatched = false
                            },
                        )
                        AccessoryKeyButton(
                            label = "/",
                            contentDesc = slashDesc,
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                if (ctrlLatched) {
                                    activeSlot?.webView?.dispatchAccessoryKey(KeyEvent.KEYCODE_SLASH, ctrl = true)
                                    ctrlLatched = false
                                } else {
                                    activeSlot?.webView?.dispatchAccessorySlash()
                                }
                            },
                        )
                        Spacer(Modifier.size(2.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun AccessoryKeyButton(
    label: String,
    active: Boolean = false,
    contentDesc: String? = null,
    stateDesc: String? = null,
    onClick: () -> Unit,
) {
    val colors = OpenCodeTheme.colors
    Surface(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .widthIn(min = 48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics {
                if (contentDesc != null) contentDescription = contentDesc
                if (stateDesc != null) stateDescription = stateDesc
            },
        shape = RoundedCornerShape(10.dp),
        color = if (active) colors.accent else colors.canvas,
        border = BorderStroke(1.dp, if (active) colors.accent else colors.border),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                fontFamily = OpenCodeFonts.jetbrainsMono,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (active) colors.sendButtonForeground else colors.strongText,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}
