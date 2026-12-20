// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import ai.opencode.app.R
import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodePrimaryButton
import ai.opencode.core.ui.OpenCodeSecondaryButton
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.openvibe.android.engine.bootstrap.BootstrapFailureReason
import ai.openvibe.android.engine.runtime.EngineRuntimeState
import ai.openvibe.android.engine.runtime.EngineLifecycleSnapshot
import ai.openvibe.android.feature.system.PriorityStatusBannerStack
import ai.openvibe.android.ui.state.ProjectSummaryUiModel
import ai.openvibe.android.ui.state.TopBannerAction
import ai.openvibe.android.ui.state.TopBannerUiModel
import ai.openvibe.android.ui.state.UiHarnessConstants
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/**
 * Embedded-only cold-start navigation host (`AND-03`, `M17`):
 * Replaces upstream's external LAN pairing (`Resonance`) screen cleanly when OpenVibe launches
 * in embedded mode, routing straight to local engine bootstrap status and the SAF workspace
 * directory picker.
 */
@Composable
fun OpenVibeRootNavHost(
    engineSnapshot: EngineLifecycleSnapshot,
    projects: ImmutableList<ProjectSummaryUiModel>,
    banners: ImmutableList<TopBannerUiModel> = persistentListOf(),
    onSafTreePicked: (Uri) -> Unit,
    onOpenProject: (ProjectSummaryUiModel) -> Unit,
    onRetryBootstrap: () -> Unit,
    onBannerAction: (TopBannerUiModel, TopBannerAction) -> Unit = { _, _ -> },
    onCustomPickSafClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    val safPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) onSafTreePicked(uri)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp)
            .testTag("openvibe_embedded_bootstrap_root"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (banners.isNotEmpty()) {
            PriorityStatusBannerStack(
                banners = banners,
                isCompactImeOpen = false,
                onAction = onBannerAction,
            )
        }

        Column(
            modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.openvibe_bootstrap_title),
                    style = OpenCodeTextStyles.title1.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.strongText,
                    modifier = Modifier.testTag("openvibe_bootstrap_heading"),
                )
                Text(
                    text = stringResource(R.string.openvibe_bootstrap_subtitle),
                    style = OpenCodeTextStyles.body,
                    color = colors.secondaryText,
                )
            }

            // Live embedded PRoot daemon / rootfs bootstrap card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = colors.groupedCard,
                border = BorderStroke(1.dp, colors.border),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("openvibe_bootstrap_status_card"),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (engineSnapshot.runtimeState == EngineRuntimeState.READY_IDLE) {
                            OpenCodeIcon(
                                symbol = SFSymbol.CheckmarkCircleFill,
                                contentDescription = stringResource(R.string.openvibe_bootstrap_status_ready),
                                tint = colors.accent,
                                modifier = Modifier.size(22.dp),
                            )
                        } else if (engineSnapshot.runtimeState != EngineRuntimeState.BOOTSTRAP_FAILED) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = colors.accent,
                            )
                        }
                        Text(
                            text = bootstrapStatusText(engineSnapshot.runtimeState),
                            style = OpenCodeTextStyles.headline,
                            color = colors.strongText,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    LtrCodeSubtree {
                        Text(
                            text = "${engineSnapshot.runtimeState.name} · ${engineSnapshot.actionLine}",
                            style = OpenCodeTextStyles.caption1.copy(
                                fontFamily = OpenCodeFonts.jetbrainsMono,
                            ),
                            color = colors.secondaryText,
                            modifier = Modifier.testTag("openvibe_bootstrap_code_status"),
                        )
                    }

                    if (engineSnapshot.runtimeState == EngineRuntimeState.BOOTSTRAP_FAILED &&
                        engineSnapshot.bootstrapFailureReason != BootstrapFailureReason.UNSUPPORTED_LEGACY_KERNEL
                    ) {
                        OpenCodeSecondaryButton(
                            onClick = onRetryBootstrap,
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                                .testTag("openvibe_bootstrap_retry_btn"),
                        ) {
                            Text(stringResource(R.string.openvibe_bootstrap_retry))
                        }
                    }
                }
            }

            // Primary SAF Workspace Directory Picker (AND-03)
            OpenCodePrimaryButton(
                onClick = {
                    if (onCustomPickSafClick != null) {
                        onCustomPickSafClick()
                    } else {
                        safPickerLauncher.launch(null)
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                    .testTag("openvibe_saf_picker_btn"),
            ) {
                Text(stringResource(R.string.openvibe_bootstrap_select_saf_folder))
            }

            if (projects.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.openvibe_bootstrap_recent_projects),
                    style = OpenCodeTextStyles.headline,
                    color = colors.strongText,
                )
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    projects.forEach { project ->
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = colors.groupedCard,
                            border = BorderStroke(1.dp, colors.border),
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                                .clickable { onOpenProject(project) }
                                .testTag("openvibe_project_card_${project.projectUuid}"),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = project.displayName,
                                        style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                                        color = colors.strongText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    LtrCodeSubtree {
                                        Text(
                                            text = project.gitBranchName ?: project.projectUuid,
                                            style = OpenCodeTextStyles.caption1.copy(
                                                fontFamily = OpenCodeFonts.jetbrainsMono,
                                            ),
                                            color = colors.secondaryText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                OpenCodeIcon(
                                    symbol = SFSymbol.ChevronRight,
                                    contentDescription = stringResource(R.string.openvibe_bootstrap_open_project),
                                    tint = colors.secondaryText,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun bootstrapStatusText(state: EngineRuntimeState): String = when (state) {
    EngineRuntimeState.UNINITIALIZED,
    EngineRuntimeState.VERIFYING_ROOTFS,
    -> stringResource(R.string.openvibe_bootstrap_status_verifying)
    EngineRuntimeState.EXTRACTING_ROOTFS -> stringResource(R.string.openvibe_bootstrap_status_extracting)
    EngineRuntimeState.ALLOCATING_IPC_AND_PORTS,
    EngineRuntimeState.SPAWNING_PROOT_DAEMON,
    EngineRuntimeState.AWAITING_HANDSHAKE,
    -> stringResource(R.string.openvibe_bootstrap_status_spawning)
    EngineRuntimeState.READY_IDLE,
    EngineRuntimeState.EXECUTING_AGENT_TURN,
    -> stringResource(R.string.openvibe_bootstrap_status_ready)
    EngineRuntimeState.BOOTSTRAP_FAILED -> stringResource(R.string.openvibe_bootstrap_status_failed)
    else -> state.name
}
