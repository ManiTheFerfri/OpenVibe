// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.ui

import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.core.chambers.RemoteChamberProfile
import ai.openvibe.android.core.preferences.OpenVibePreferences
import ai.openvibe.android.engine.bootstrap.BootstrapUiState
import ai.openvibe.android.engine.runtime.OpenChamberServerState
import ai.openvibe.android.workspace.direct.RecentPhoneWorkspace
import ai.openvibe.android.workspace.direct.ResolvedPhoneWorkspace
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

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
    onLogsExpandedChanged: (Boolean) -> Unit = {},
) {
    val colors = OpenCodeTheme.colors
    var showLogs by rememberSaveable { mutableStateOf(false) }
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
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "OpenVibe",
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.strongText,
                    )
                    Text(
                        text = "On-device OpenChamber & OpenCode 2.5.1",
                        fontSize = 13.sp,
                        color = colors.secondaryText,
                    )
                }
                OutlinedButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.testTag("openvibe_open_settings_btn"),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("Settings")
                }
            }

            if (!noticeBanner.isNullOrBlank()) {
                val noticeBg = if (colors.isDark) Color(0xFF2E2311) else Color(0xFFFEF7E6)
                val noticeBorder = if (colors.isDark) Color(0xFF8E6723) else Color(0xFFD9A641)
                val noticeInk = if (colors.isDark) Color(0xFFF6D38D) else Color(0xFF6B4C0E)
                Surface(
                    modifier = Modifier.fillMaxWidth(),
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
                        TextButton(onClick = onDismissNotice) {
                            Text("OK", color = noticeInk)
                        }
                    }
                }
            }

            // Card 1: Engine Boot & OpenChamber Status
            Surface(
                modifier = Modifier.fillMaxWidth().testTag("openvibe_bootstrap_status_card"),
                shape = RoundedCornerShape(16.dp),
                color = colors.groupedCard,
                border = BorderStroke(1.dp, colors.border),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    EngineStatusHeader(bootstrapState = bootstrapState, serverState = serverState)

                    val canOpen = serverState is OpenChamberServerState.Running
                    Button(
                        onClick = {
                            if (canOpen) onOpenLocalChamber() else onRestartEngine()
                        },
                        modifier = Modifier.fillMaxWidth().testTag("openvibe_primary_engine_btn"),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(
                            text = when {
                                canOpen -> "Open OpenChamber"
                                bootstrapState is BootstrapUiState.Failed || serverState is OpenChamberServerState.Failed -> "Retry Boot"
                                serverState is OpenChamberServerState.Starting -> "Restart Boot"
                                else -> "Start Local Engine"
                            },
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (serverState is OpenChamberServerState.Running || serverState is OpenChamberServerState.Starting) {
                            OutlinedButton(
                                onClick = onRestartEngine,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text("Restart", maxLines = 1, softWrap = false, textAlign = TextAlign.Center)
                            }
                            OutlinedButton(
                                onClick = onStopEngine,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text("Stop", maxLines = 1, softWrap = false, textAlign = TextAlign.Center)
                            }
                        }
                        OutlinedButton(
                            onClick = { showLogs = !showLogs },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(
                                text = if (showLogs) "Hide Logs" else "Logs",
                                maxLines = 1,
                                softWrap = false,
                                textAlign = TextAlign.Center,
                            )
                        }
                        if (bootstrapState is BootstrapUiState.Failed || serverState is OpenChamberServerState.Failed) {
                            TextButton(onClick = onRepairRuntime) {
                                Text("Repair", maxLines = 1, softWrap = false)
                            }
                        }
                    }

                    AnimatedVisibility(visible = showLogs) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = colors.codeBand,
                            border = BorderStroke(1.dp, colors.border),
                        ) {
                            LtrCodeSubtree {
                                val text = if (recentLogs.isEmpty()) {
                                    "No daemon logs yet."
                                } else {
                                    recentLogs.takeLast(40).joinToString("\n")
                                }
                                Text(
                                    text = text,
                                    fontFamily = OpenCodeFonts.jetbrainsMono,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    color = colors.secondaryText,
                                    modifier = Modifier.padding(10.dp),
                                )
                            }
                        }
                    }
                }
            }

            // Card 2: Direct Phone Storage & Folder Picker
            Surface(
                modifier = Modifier.fillMaxWidth().testTag("openvibe_storage_card"),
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
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Workspace Folder",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.strongText,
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
                                    text = "Grant All Files Access so OpenVibe can work directly inside /storage/emulated/0/OpenVibe/projects and any folder on your phone without copying files.",
                                    fontSize = 13.sp,
                                    color = warnInk,
                                )
                                Button(
                                    onClick = onRequestAllFilesAccess,
                                    modifier = Modifier.fillMaxWidth().testTag("openvibe_grant_all_files_btn"),
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC96221)),
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Text("Grant All Files Access", color = Color.White, maxLines = 1, softWrap = false)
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
                                text = "Active Folder",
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

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = onPickPhoneFolder,
                            modifier = Modifier.weight(1f).testTag("openvibe_saf_picker_btn"),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text(
                                text = "Choose Folder",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                            )
                        }
                        OutlinedButton(
                            onClick = { onSelectWorkspacePath("/root/projects-private") },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text(
                                text = "Private Sandbox",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }

                    if (recentWorkspaces.isNotEmpty()) {
                        Text(
                            text = "Quick Switch Folders",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.secondaryText,
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            recentWorkspaces.take(6).forEach { item ->
                                val isCurrent = item.path == activeWorkspace.guestWorkDir ||
                                    item.path == activeWorkspace.requestedPath
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onSelectWorkspacePath(item.path) },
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
                                                text = "Active",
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
                modifier = Modifier.fillMaxWidth(),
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
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Remote Chambers",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.strongText,
                        )
                        TextButton(onClick = onOpenSettings) {
                            Text(if (remoteChambers.isEmpty()) "Add Remote" else "Manage")
                        }
                    }

                    if (remoteChambers.isEmpty()) {
                        Text(
                            text = "No remote OpenChamber servers configured. Add one in Settings to connect to a desktop or cloud workstation.",
                            fontSize = 13.sp,
                            color = colors.secondaryText,
                        )
                    } else {
                        remoteChambers.forEach { chamber ->
                            val isSelected = prefs.activeChamberTargetId == chamber.id
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onOpenRemoteChamber(chamber) },
                                shape = RoundedCornerShape(10.dp),
                                color = colors.canvas,
                                border = BorderStroke(
                                    1.dp,
                                    if (isSelected) colors.accent else colors.border,
                                ),
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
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
                                    Text(
                                        text = "Connect ->",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.accent,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun EngineStatusHeader(
    bootstrapState: BootstrapUiState,
    serverState: OpenChamberServerState,
) {
    val colors = OpenCodeTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = when {
                        bootstrapState is BootstrapUiState.Failed -> "Bootstrap Error"
                        serverState is OpenChamberServerState.Running -> "Local Engine Ready"
                        serverState is OpenChamberServerState.Failed -> "Engine Stopped with Error"
                        bootstrapState is BootstrapUiState.Extracting -> "Extracting Local Runtime"
                        bootstrapState is BootstrapUiState.Verifying -> "Verifying Runtime"
                        serverState is OpenChamberServerState.Starting -> "Starting OpenChamber"
                        else -> "Embedded OpenVibe Engine"
                    },
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.strongText,
                )
                Spacer(Modifier.height(2.dp))
                val detail = when {
                    bootstrapState is BootstrapUiState.Failed -> bootstrapState.message
                    serverState is OpenChamberServerState.Running -> {
                        val ocLabel = if (serverState.opencodeReady) "OpenCode 2.5.1 ready" else "Warming OpenCode..."
                        "OpenChamber ${serverState.openchamberVersion} • ${serverState.baseUrl} • $ocLabel"
                    }
                    serverState is OpenChamberServerState.Failed -> serverState.message
                    bootstrapState is BootstrapUiState.Extracting -> {
                        val pct = (bootstrapState.progress.fraction * 100f).toInt().coerceIn(0, 100)
                        "$pct% (${bootstrapState.progress.extractedEntries} entries)"
                    }
                    bootstrapState is BootstrapUiState.Verifying -> bootstrapState.message
                    serverState is OpenChamberServerState.Starting -> serverState.stage
                    else -> "Local Debian PRoot + @openchamber/web 2.10.2"
                }
                Text(
                    text = detail,
                    fontSize = 12.sp,
                    color = if (bootstrapState is BootstrapUiState.Failed || serverState is OpenChamberServerState.Failed) {
                        colors.danger
                    } else {
                        colors.secondaryText
                    },
                )
            }

            val isWorking = bootstrapState is BootstrapUiState.Verifying ||
                bootstrapState is BootstrapUiState.Extracting ||
                serverState is OpenChamberServerState.Starting
            if (isWorking) {
                CircularProgressIndicator(
                    modifier = Modifier.size(22.dp),
                    strokeWidth = 2.5.dp,
                )
            }
        }

        when (bootstrapState) {
            is BootstrapUiState.Extracting -> {
                LinearProgressIndicator(
                    progress = { bootstrapState.progress.fraction.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(6.dp),
                )
            }
            is BootstrapUiState.Verifying -> {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(4.dp))
            }
            else -> {
                if (serverState is OpenChamberServerState.Starting) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(4.dp))
                }
            }
        }
    }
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
            text = if (granted) "All Files Granted" else "Permission Needed",
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = ink,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}
