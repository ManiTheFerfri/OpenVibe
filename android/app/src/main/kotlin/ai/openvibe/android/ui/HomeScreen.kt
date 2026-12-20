// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.ui

import ai.opencode.app.R
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.motion.Motion
import ai.opencode.core.motion.MotionSwap
import ai.opencode.core.motion.motionBlurReveal
import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeAlertDialog
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.openvibe.android.core.chambers.RemoteChamberProfile
import ai.openvibe.android.core.preferences.OpenVibePreferences
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.engine.bootstrap.BootstrapUiState
import ai.openvibe.android.engine.runtime.OpenChamberServerState
import ai.openvibe.android.workspace.direct.DirectPhoneStorageManager
import ai.openvibe.android.workspace.direct.RecentPhoneWorkspace
import ai.openvibe.android.workspace.direct.ResolvedPhoneWorkspace
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeScreen(
    bootstrapState: BootstrapUiState,
    serverState: OpenChamberServerState,
    prefs: OpenVibePreferences,
    hasAllFilesAccess: Boolean,
    activeWorkspace: ResolvedPhoneWorkspace,
    recentWorkspaces: List<RecentPhoneWorkspace>,
    remoteChambers: List<RemoteChamberProfile>,
    recentLogs: List<String>,
    noticeBanner: String?,
    onDismissNotice: () -> Unit,
    onRequestAllFilesAccess: () -> Unit,
    onPickPhoneFolder: () -> Unit,
    onSelectWorkspacePath: (String) -> Unit,
    onOpenLocalChamber: () -> Unit,
    onOpenRemoteChamber: (RemoteChamberProfile) -> Unit,
    onRestartEngine: () -> Unit,
    onStopEngine: () -> Unit,
    onRepairRuntime: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    defaultWorkspacePath: String = OpenVibePreferencesRepository.DEFAULT_PHONE_WORKSPACE_PATH,
    onCopyLogs: (() -> Unit)? = null,
    onLogsExpandedChanged: (Boolean) -> Unit = {},
) {
    val colors = OpenCodeTheme.colors
    val haptics = remember { dependency(HapticsClient) }
    val layoutDir = LocalLayoutDirection.current
    val reduceMotion = rememberReduceMotion()
    val activeLabel = stringResource(R.string.openvibe_state_active)

    var showLogs by rememberSaveable { mutableStateOf(false) }
    var showRepairConfirm by remember { mutableStateOf(false) }
    LaunchedEffect(showLogs) { onLogsExpandedChanged(showLogs) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp)
            .testTag("openvibe_embedded_bootstrap_root"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(
            modifier = Modifier.widthIn(max = 580.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .entranceReveal(0, reduceMotion),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.app_name),
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.strongText,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = stringResource(R.string.openvibe_home_subtitle),
                        fontSize = 13.sp,
                        color = colors.secondaryText,
                    )
                }
                OutlinedButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("openvibe_open_settings_btn"),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(stringResource(R.string.openvibe_action_settings))
                }
            }

            if (!noticeBanner.isNullOrBlank()) {
                val noticeBg = if (colors.isDark) Color(0xFF2E2311) else Color(0xFFFEF7E6)
                val noticeBorder = if (colors.isDark) Color(0xFF8E6723) else Color(0xFFD9A641)
                val noticeInk = if (colors.isDark) Color(0xFFF6D38D) else Color(0xFF6B4C0E)
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    shape = RoundedCornerShape(12.dp),
                    color = noticeBg,
                    border = BorderStroke(1.dp, noticeBorder),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = noticeBanner,
                            color = noticeInk,
                            fontSize = 13.sp,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = onDismissNotice,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(stringResource(R.string.openvibe_action_ok), color = noticeInk)
                        }
                    }
                }
            }

            // Card 1: Engine Boot & OpenChamber Status
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .entranceReveal(1, reduceMotion)
                    .testTag("openvibe_bootstrap_status_card"),
                shape = RoundedCornerShape(16.dp),
                color = colors.groupedCard,
                border = BorderStroke(1.dp, colors.border),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    EngineStatusHeader(
                        bootstrapState = bootstrapState,
                        serverState = serverState,
                        reduceMotion = reduceMotion,
                    )

                    val canOpen = serverState is OpenChamberServerState.Running
                    val isStarting = serverState is OpenChamberServerState.Starting ||
                        bootstrapState is BootstrapUiState.Extracting ||
                        bootstrapState is BootstrapUiState.Verifying
                    Button(
                        onClick = {
                            haptics.play(Haptic.lightTap)
                            if (canOpen) onOpenLocalChamber() else onRestartEngine()
                        },
                        enabled = canOpen || !isStarting,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("openvibe_primary_engine_btn"),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        if (isStarting && !canOpen) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp).padding(end = 2.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.size(8.dp))
                        }
                        Text(
                            text = when {
                                canOpen -> stringResource(R.string.openvibe_home_btn_open_chamber)
                                bootstrapState is BootstrapUiState.Failed || serverState is OpenChamberServerState.Failed ->
                                    stringResource(R.string.openvibe_home_btn_retry_boot)
                                isStarting -> stringResource(R.string.openvibe_home_btn_starting)
                                else -> stringResource(R.string.openvibe_home_btn_start_engine)
                            },
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    }

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (serverState is OpenChamberServerState.Running || serverState is OpenChamberServerState.Starting) {
                            OutlinedButton(
                                onClick = {
                                    haptics.play(Haptic.lightTap)
                                    onRestartEngine()
                                },
                                modifier = Modifier.heightIn(min = 48.dp),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(
                                    stringResource(R.string.openvibe_home_btn_restart),
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    haptics.play(Haptic.lightTap)
                                    onStopEngine()
                                },
                                modifier = Modifier.heightIn(min = 48.dp),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(
                                    stringResource(R.string.openvibe_home_btn_stop),
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = { showLogs = !showLogs },
                            modifier = Modifier.heightIn(min = 48.dp),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(
                                text = stringResource(
                                    if (showLogs) R.string.openvibe_home_btn_hide_logs else R.string.openvibe_home_btn_logs,
                                ),
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                        if (bootstrapState is BootstrapUiState.Failed || serverState is OpenChamberServerState.Failed) {
                            TextButton(
                                onClick = { showRepairConfirm = true },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(
                                    stringResource(R.string.openvibe_home_btn_repair),
                                    color = colors.danger,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }

                    AnimatedVisibility(visible = showLogs) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (recentLogs.isNotEmpty() && onCopyLogs != null) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End,
                                ) {
                                    TextButton(
                                        onClick = {
                                            haptics.play(Haptic.lightTap)
                                            onCopyLogs()
                                        },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        OpenCodeIcon(
                                            symbol = SFSymbol.DocOnDoc,
                                            contentDescription = null,
                                            size = 16.dp,
                                            tint = colors.accent,
                                        )
                                        Spacer(Modifier.size(6.dp))
                                        Text(stringResource(R.string.openvibe_action_copy_logs))
                                    }
                                }
                            }
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                                color = colors.codeBand,
                                border = BorderStroke(1.dp, colors.border),
                            ) {
                                val emptyLogsText = stringResource(R.string.openvibe_home_logs_empty)
                                LtrCodeSubtree {
                                    val text = if (recentLogs.isEmpty()) {
                                        emptyLogsText
                                    } else {
                                        recentLogs.takeLast(16).joinToString("\n")
                                    }
                                    SelectionContainer(
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(
                                            text = text,
                                            fontFamily = OpenCodeFonts.jetbrainsMono,
                                            fontSize = 11.sp,
                                            lineHeight = 15.sp,
                                            color = colors.secondaryText,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .horizontalScroll(rememberScrollState())
                                                .padding(10.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Card 2: Direct Phone Storage & Folder Picker
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .entranceReveal(2, reduceMotion)
                    .testTag("openvibe_storage_card"),
                shape = RoundedCornerShape(16.dp),
                color = colors.groupedCard,
                border = BorderStroke(1.dp, colors.border),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.openvibe_home_workspace_title),
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.strongText,
                            modifier = Modifier.weight(1f).semantics { heading() },
                        )
                        StorageAccessPill(granted = hasAllFilesAccess)
                    }

                    if (!hasAllFilesAccess) {
                        val warnBg = if (colors.isDark) Color(0xFF281B18) else Color(0xFFFFF4EC)
                        val warnBorder = if (colors.isDark) Color(0xFF8C4C32) else Color(0xFFE8A474)
                        val warnInk = if (colors.isDark) Color(0xFFF3C6B6) else Color(0xFF6E2F10)
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = warnBg,
                            border = BorderStroke(1.dp, warnBorder),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.openvibe_home_storage_rationale,
                                        "\u2066$defaultWorkspacePath\u2069",
                                    ),
                                    fontSize = 13.sp,
                                    color = warnInk,
                                )
                                Button(
                                    onClick = onRequestAllFilesAccess,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("openvibe_grant_all_files_btn"),
                                    // WCAG AA >= 5.2:1 contrast ratio with white label.
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFA64B12)),
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Text(
                                        stringResource(R.string.openvibe_home_btn_grant_storage),
                                        color = Color.White,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }

                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = colors.canvas,
                        border = BorderStroke(1.dp, colors.border),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.openvibe_home_active_folder),
                                fontSize = 11.sp,
                                color = colors.tertiaryText,
                            )
                            LtrCodeSubtree {
                                Text(
                                    text = activeWorkspace.guestWorkDir,
                                    fontFamily = OpenCodeFonts.jetbrainsMono,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.strongText,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = onPickPhoneFolder,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("openvibe_saf_picker_btn"),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.openvibe_home_btn_choose_folder),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                            )
                        }
                        OutlinedButton(
                            onClick = { onSelectWorkspacePath(DirectPhoneStorageManager.GUEST_PRIVATE_PATH) },
                            modifier = Modifier.heightIn(min = 48.dp),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.openvibe_home_btn_private_sandbox),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }

                    if (recentWorkspaces.isNotEmpty()) {
                        Text(
                            text = stringResource(R.string.openvibe_home_quick_switch),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.secondaryText,
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            recentWorkspaces.take(6).forEach { item ->
                                val isCurrent = item.path == activeWorkspace.guestWorkDir
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .clickable(role = Role.Button) { onSelectWorkspacePath(item.path) }
                                        .semantics {
                                            if (isCurrent) stateDescription = activeLabel
                                        },
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (isCurrent) colors.groupedCanvas else colors.canvas,
                                    border = BorderStroke(
                                        width = 1.dp,
                                        color = if (isCurrent) colors.accent else colors.border,
                                    ),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = item.label,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = colors.strongText,
                                            )
                                            LtrCodeSubtree {
                                                Text(
                                                    text = item.path,
                                                    fontFamily = OpenCodeFonts.jetbrainsMono,
                                                    fontSize = 11.sp,
                                                    color = colors.tertiaryText,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                        if (isCurrent) {
                                            Text(
                                                text = activeLabel,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = colors.accent,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Card 3: Remote Chambers
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .entranceReveal(3, reduceMotion),
                shape = RoundedCornerShape(16.dp),
                color = colors.groupedCard,
                border = BorderStroke(1.dp, colors.border),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.openvibe_home_remote_title),
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.strongText,
                            modifier = Modifier.weight(1f).semantics { heading() },
                        )
                        TextButton(
                            onClick = onOpenSettings,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(
                                stringResource(
                                    if (remoteChambers.isEmpty()) R.string.openvibe_home_remote_add else R.string.openvibe_home_remote_manage,
                                ),
                            )
                        }
                    }

                    if (remoteChambers.isEmpty()) {
                        Text(
                            text = stringResource(R.string.openvibe_home_remote_empty),
                            fontSize = 13.sp,
                            color = colors.secondaryText,
                        )
                    } else {
                        remoteChambers.forEach { chamber ->
                            val isSelected = prefs.activeChamberTargetId == chamber.id
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clickable(role = Role.Button) { onOpenRemoteChamber(chamber) }
                                    .semantics {
                                        if (isSelected) stateDescription = activeLabel
                                    },
                                shape = RoundedCornerShape(10.dp),
                                color = colors.canvas,
                                border = BorderStroke(
                                    1.dp,
                                    if (isSelected) colors.accent else colors.border,
                                ),
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = chamber.name,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.strongText,
                                        )
                                        LtrCodeSubtree {
                                            Text(
                                                text = chamber.baseUrl,
                                                fontFamily = OpenCodeFonts.jetbrainsMono,
                                                fontSize = 11.sp,
                                                color = colors.tertiaryText,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.openvibe_action_connect),
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.accent,
                                        )
                                        OpenCodeIcon(
                                            symbol = SFSymbol.ArrowRight,
                                            contentDescription = null,
                                            size = 16.dp,
                                            tint = colors.accent,
                                            modifier = Modifier.graphicsLayer {
                                                scaleX = if (layoutDir == LayoutDirection.Rtl) -1f else 1f
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }

    if (showRepairConfirm) {
        OpenCodeAlertDialog(
            onDismissRequest = { showRepairConfirm = false },
            title = { Text(stringResource(R.string.openvibe_repair_confirm_title)) },
            text = { Text(stringResource(R.string.openvibe_repair_confirm_message)) },
            confirmButton = {
                Button(
                    onClick = {
                        showRepairConfirm = false
                        onRepairRuntime()
                    },
                ) {
                    Text(stringResource(R.string.openvibe_repair_confirm_btn))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRepairConfirm = false }) {
                    Text(stringResource(R.string.openvibe_action_cancel))
                }
            },
        )
    }
}

private enum class StatusIndicator { None, Working, Ready }

@Composable
private fun EngineStatusHeader(
    bootstrapState: BootstrapUiState,
    serverState: OpenChamberServerState,
    reduceMotion: Boolean,
) {
    val colors = OpenCodeTheme.colors
    val statusTitle = when {
        bootstrapState is BootstrapUiState.Failed ->
            stringResource(R.string.openvibe_home_status_bootstrap_error)
        serverState is OpenChamberServerState.Running ->
            stringResource(R.string.openvibe_home_status_ready)
        serverState is OpenChamberServerState.Failed ->
            stringResource(R.string.openvibe_home_status_failed)
        bootstrapState is BootstrapUiState.Extracting ->
            stringResource(R.string.openvibe_home_status_extracting)
        bootstrapState is BootstrapUiState.Verifying ->
            stringResource(R.string.openvibe_home_status_verifying)
        serverState is OpenChamberServerState.Starting ->
            stringResource(R.string.openvibe_home_status_starting)
        else -> stringResource(R.string.openvibe_home_status_idle)
    }
    val detail = when {
        bootstrapState is BootstrapUiState.Failed -> bootstrapState.message
        serverState is OpenChamberServerState.Running -> {
            val ocLabel = stringResource(
                if (serverState.opencodeReady) {
                    R.string.openvibe_home_detail_opencode_ready
                } else {
                    R.string.openvibe_home_detail_opencode_warming
                },
            )
            val versionAndUrl = buildString {
                append(serverState.openchamberVersion)
                append(" • ")
                append("\u2066")
                append(serverState.baseUrl)
                append("\u2069")
            }
            stringResource(R.string.openvibe_home_detail_running, versionAndUrl, ocLabel)
        }
        serverState is OpenChamberServerState.Failed -> serverState.message
        bootstrapState is BootstrapUiState.Extracting -> {
            val pct = (bootstrapState.progress.fraction * 100f).toInt().coerceIn(0, 100)
            stringResource(
                R.string.openvibe_home_detail_extracting,
                pct,
                bootstrapState.progress.extractedEntries,
            )
        }
        bootstrapState is BootstrapUiState.Verifying -> bootstrapState.message
        serverState is OpenChamberServerState.Starting -> serverState.stage
        else -> stringResource(R.string.openvibe_home_detail_idle)
    }
    val isError = bootstrapState is BootstrapUiState.Failed || serverState is OpenChamberServerState.Failed
    val indicator = when {
        bootstrapState is BootstrapUiState.Failed || serverState is OpenChamberServerState.Failed -> StatusIndicator.None
        bootstrapState is BootstrapUiState.Verifying ||
            bootstrapState is BootstrapUiState.Extracting ||
            serverState is OpenChamberServerState.Starting -> StatusIndicator.Working
        serverState is OpenChamberServerState.Running -> StatusIndicator.Ready
        else -> StatusIndicator.None
    }
    Column(
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                MotionSwap(
                    value = statusTitle,
                    reduceMotion = reduceMotion,
                ) { title ->
                    Text(
                        text = title,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.strongText,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                Spacer(Modifier.height(2.dp))
                MotionSwap(
                    value = detail to isError,
                    reduceMotion = reduceMotion,
                ) { (shownDetail, shownError) ->
                    Text(
                        text = shownDetail,
                        fontSize = 12.sp,
                        color = if (shownError) colors.danger else colors.secondaryText,
                    )
                }
            }

            if (indicator != StatusIndicator.None) {
                MotionSwap(
                    value = indicator,
                    reduceMotion = reduceMotion,
                ) { shown ->
                    when (shown) {
                        StatusIndicator.Working -> CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.5.dp,
                        )
                        StatusIndicator.Ready -> OpenCodeIcon(
                            symbol = SFSymbol.CheckmarkCircleFill,
                            contentDescription = stringResource(R.string.openvibe_home_status_ready),
                            tint = colors.accent,
                            modifier = Modifier.size(22.dp),
                        )
                        StatusIndicator.None -> Unit
                    }
                }
            }
        }

        when (bootstrapState) {
            is BootstrapUiState.Extracting -> {
                val fraction = bootstrapState.progress.fraction.coerceIn(0f, 1f)
                val pct = (fraction * 100f).toInt().coerceIn(0, 100)
                val progressDesc = stringResource(R.string.openvibe_home_progress_percent, pct)
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .semantics { contentDescription = progressDesc },
                )
            }
            is BootstrapUiState.Verifying -> {
                val workingDesc = stringResource(R.string.openvibe_home_progress_indeterminate)
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .semantics { contentDescription = workingDesc },
                )
            }
            else -> {
                if (serverState is OpenChamberServerState.Starting) {
                    val workingDesc = stringResource(R.string.openvibe_home_progress_indeterminate)
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .semantics { contentDescription = workingDesc },
                    )
                }
            }
        }
    }
}

/**
 * Staggered entrance reveal for the Control Room cold-start sections: each section arrives on
 * [Motion.surface] `index` beats apart, blurring and rising into place (a plain fade under
 * Reduce Motion).
 */
@Composable
private fun Modifier.entranceReveal(index: Int, reduceMotion: Boolean): Modifier {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        progress.animateTo(1f, Motion.surface.staggered(index, reduceMotion = reduceMotion))
    }
    return motionBlurReveal(progress.value, Motion.blurPanel, Motion.entranceRise, reduceMotion)
}

@Composable
private fun StorageAccessPill(granted: Boolean) {
    val isDark = OpenCodeTheme.colors.isDark
    val bg = when {
        granted && isDark -> Color(0xFF143524)
        granted -> Color(0xFFEAF7EF)
        isDark -> Color(0xFF3A2318)
        else -> Color(0xFFFFF2E8)
    }
    val border = when {
        granted && isDark -> Color(0xFF2B7A4B)
        granted -> Color(0xFF7BC899)
        isDark -> Color(0xFF9C5430)
        else -> Color(0xFFE59D6C)
    }
    val ink = when {
        granted && isDark -> Color(0xFF7DE0A4)
        granted -> Color(0xFF14532D)
        isDark -> Color(0xFFF5B796)
        else -> Color(0xFF8A3A10)
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = bg,
        border = BorderStroke(1.dp, border),
    ) {
        Text(
            text = stringResource(
                if (granted) R.string.openvibe_home_storage_granted else R.string.openvibe_home_storage_needed,
            ),
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = ink,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}
