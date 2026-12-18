// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.system

import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.feature.system.R
import ai.openvibe.android.core.database.WorkspaceLockState
import ai.openvibe.android.ui.state.EngineBadgeUiState
import ai.openvibe.android.ui.state.OpenVibeWorkspaceUiState
import ai.openvibe.android.ui.state.SafSyncIconState
import ai.openvibe.android.ui.state.ThermalWarningUiState
import ai.openvibe.android.ui.state.UiHarnessConstants
import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * Sticky top telemetry strip displaying project/branch, live `EngineRuntimeState`,
 * `WorkspaceLockState`, SAF sync badge, and thermal indicator (`§4.1`, `M17`).
 */
@Composable
fun EngineTelemetryTopBar(
    uiState: OpenVibeWorkspaceUiState,
    onOpenDrawer: (() -> Unit)? = null,
    onOpenProjectSwitcher: () -> Unit,
    onOpenSettings: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("openvibe_telemetry_top_bar"),
        color = colors.groupedCanvas,
        contentColor = colors.text,
        border = BorderStroke(1.dp, colors.rowDivider),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (onOpenDrawer != null) {
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .defaultMinSize(
                                minWidth = UiHarnessConstants.MIN_TOUCH_TARGET_DP,
                                minHeight = UiHarnessConstants.MIN_TOUCH_TARGET_DP,
                            )
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(onClick = onOpenDrawer)
                            .testTag("openvibe_telemetry_drawer_btn"),
                        contentAlignment = Alignment.Center,
                    ) {
                        OpenCodeIcon(
                            symbol = SFSymbol.SidebarLeft,
                            contentDescription = stringResource(R.string.openvibe_telemetry_project_none),
                            tint = colors.strongText,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                // Active project & LTR branch switcher button (`>= 48.dp` touch target)
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.groupedCard,
                    border = BorderStroke(1.dp, colors.border),
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .clickable(onClick = onOpenProjectSwitcher)
                        .testTag("openvibe_telemetry_project_btn"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = uiState.activeProject?.displayName
                                ?: stringResource(R.string.openvibe_telemetry_project_none),
                            style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.strongText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        val branch = uiState.activeProject?.gitBranchName
                        if (!branch.isNullOrBlank()) {
                            LtrCodeSubtree(modifier = Modifier.testTag("openvibe_telemetry_branch_ltr")) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = colors.inlineCodeFill,
                                ) {
                                    Text(
                                        text = branch,
                                        style = OpenCodeTextStyles.caption1.copy(
                                            fontFamily = OpenCodeFonts.jetbrainsMono,
                                        ),
                                        color = colors.secondaryText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                if (onOpenSettings != null) {
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .defaultMinSize(
                                minWidth = UiHarnessConstants.MIN_TOUCH_TARGET_DP,
                                minHeight = UiHarnessConstants.MIN_TOUCH_TARGET_DP,
                            )
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(onClick = onOpenSettings)
                            .testTag("openvibe_telemetry_settings_btn"),
                        contentAlignment = Alignment.Center,
                    ) {
                        OpenCodeIcon(
                            symbol = SFSymbol.Gearshape,
                            contentDescription = stringResource(R.string.system_open_session),
                            tint = colors.secondaryText,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            // Secondary telemetry chips: engine state, workspace lock, SAF sync, thermal
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                EngineStatusChip(uiState.engineStatus)
                WorkspaceLockChip(uiState.lockUiState.lockState)
                SafSyncChip(uiState.syncUiState.statusIconState)
                ThermalBadgeChip(uiState.thermalBannerState)
            }
        }
    }
}

@Composable
private fun EngineStatusChip(status: EngineBadgeUiState) {
    val colors = OpenCodeTheme.colors
    var nowElapsed by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(status) {
        if (status is EngineBadgeUiState.Working) {
            while (true) {
                nowElapsed = SystemClock.elapsedRealtime()
                delay(1_000L)
            }
        }
    }
    val (dotColor, label) = when (status) {
        is EngineBadgeUiState.BootstrappingExtracting ->
            colors.signal to stringResource(R.string.openvibe_telemetry_extracting, status.progressPercent)
        EngineBadgeUiState.StartingDaemon ->
            colors.signal to stringResource(R.string.openvibe_telemetry_starting)
        EngineBadgeUiState.IdleReady ->
            Color(0xFF2E7D32) to stringResource(R.string.openvibe_telemetry_ready)
        is EngineBadgeUiState.Working -> {
            val activeDelta = if (status.currentSegmentStartElapsedMs > 0L) {
                (nowElapsed - status.currentSegmentStartElapsedMs).coerceAtLeast(0L)
            } else {
                0L
            }
            val totalSeconds = (status.accumulatedPriorWorkMs + activeDelta) / 1_000L
            val stepText = stringResource(R.string.openvibe_telemetry_working, status.stepNumber)
            colors.accent to "$stepText · ${totalSeconds}s"
        }
        EngineBadgeUiState.Halting ->
            colors.danger to stringResource(R.string.openvibe_telemetry_halting)
        EngineBadgeUiState.FrozenOffline ->
            colors.danger to stringResource(R.string.openvibe_telemetry_frozen)
        EngineBadgeUiState.RecoveringFromLmkd ->
            Color(0xFFE65100) to stringResource(R.string.openvibe_telemetry_recovering)
        is EngineBadgeUiState.FatalError ->
            colors.destructive to stringResource(R.string.openvibe_telemetry_error)
    }

    TelemetryPill(
        dotColor = dotColor,
        label = label,
        modifier = Modifier
            .testTag("openvibe_telemetry_engine_chip")
            .semantics { stateDescription = label },
    )
}

@Composable
private fun WorkspaceLockChip(lockState: WorkspaceLockState) {
    val colors = OpenCodeTheme.colors
    val (dotColor, label) = when (lockState) {
        WorkspaceLockState.UNLOCKED_USER_EDITABLE,
        WorkspaceLockState.PAUSED_USER_EDITING,
        -> Color(0xFF2E7D32) to stringResource(R.string.openvibe_telemetry_lock_user)
        WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE,
        WorkspaceLockState.INITIAL_IMPORT_LOCKED,
        WorkspaceLockState.UPDATE_CONFIRMATION_LEASE,
        -> Color(0xFFE65100) to stringResource(R.string.openvibe_telemetry_lock_agent)
        WorkspaceLockState.FLUSHING_PRE_TURN_USER_EDITS,
        WorkspaceLockState.FLUSHING_POST_TURN_SAF_SYNC,
        -> colors.signal to stringResource(R.string.openvibe_telemetry_lock_sync)
    }
    TelemetryPill(
        dotColor = dotColor,
        label = label,
        modifier = Modifier.testTag("openvibe_telemetry_lock_chip"),
    )
}

@Composable
private fun SafSyncChip(syncState: SafSyncIconState) {
    if (syncState == SafSyncIconState.IN_SYNC) return
    val colors = OpenCodeTheme.colors
    val (dotColor, label) = when (syncState) {
        SafSyncIconState.SYNCING -> colors.signal to "SAF Syncing"
        SafSyncIconState.DEFERRED_WHILE_LOCKED -> Color(0xFFE65100) to "SAF Deferred"
        SafSyncIconState.CONFLICT_PENDING -> colors.destructive to "SAF Conflict"
        SafSyncIconState.SAF_PERMISSION_LOST -> colors.destructive to "SAF Permission Lost"
        SafSyncIconState.SAF_DISCONNECTED_INTERNAL_SAFE -> colors.danger to "Internal Safe Mode"
        SafSyncIconState.IN_SYNC -> colors.signal to "In Sync"
    }
    TelemetryPill(
        dotColor = dotColor,
        label = label,
        modifier = Modifier.testTag("openvibe_telemetry_saf_chip"),
    )
}

@Composable
private fun ThermalBadgeChip(thermalState: ThermalWarningUiState) {
    val tenths = when (thermalState) {
        ThermalWarningUiState.Hidden -> return
        is ThermalWarningUiState.ElevatedAdvisory -> thermalState.celsiusTenths
        is ThermalWarningUiState.CriticalOverheatAdvisory -> thermalState.celsiusTenths
    }
    val isCritical = thermalState is ThermalWarningUiState.CriticalOverheatAdvisory
    val color = if (isCritical) OpenCodeTheme.colors.destructive else Color(0xFFE65100)
    val tempLabel = String.format(Locale.US, "%.1f°C", tenths / 10.0)
    LtrCodeSubtree {
        TelemetryPill(
            dotColor = color,
            label = tempLabel,
            modifier = Modifier.testTag("openvibe_telemetry_thermal_chip"),
        )
    }
}

@Composable
private fun TelemetryPill(
    dotColor: Color,
    label: String,
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = colors.groupedCard,
        border = BorderStroke(1.dp, colors.rowDivider),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
