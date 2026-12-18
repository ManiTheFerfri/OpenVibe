// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.settings

import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.core.database.UpdaterLifecycleState
import ai.openvibe.android.core.preferences.ReleaseChannel
import ai.openvibe.android.ui.state.UiHarnessConstants
import ai.openvibe.android.updater.UpdateManifest
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Autonomous GitHub-Releases updater sheet (`§7.6`, `M21`):
 * - Lets user pick `stable` / `beta` / `nightly` channel.
 * - Renders `changelog_fa` / `changelog_en` matched to active locale.
 * - Displays all 20 [UpdaterLifecycleState] milestones, download progress %, and Install /
 *   Check Now / Retry / Grant Unknown-Sources actions (`>= 48.dp`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AutonomousUpdateBottomSheet(
    updaterState: UpdaterLifecycleState,
    selectedChannel: ReleaseChannel,
    manifest: UpdateManifest? = null,
    downloadProgressPercent: Int = 0,
    errorMessage: String? = null,
    canInstallPackages: Boolean = true,
    onSelectChannel: (ReleaseChannel) -> Unit,
    onCheckForUpdates: () -> Unit,
    onDownloadAndInstall: () -> Unit,
    onRequestInstallPermission: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    val config = LocalConfiguration.current
    val fallbackLang = LocalLocale.current.platformLocale.language
    val primaryLang = if (!config.locales.isEmpty) {
        config.locales[0].language
    } else {
        fallbackLang
    }
    val isPersian = primaryLang.equals("fa", ignoreCase = true)

    ModalBottomSheet(
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        onDismissRequest = onDismiss,
        containerColor = colors.groupedCanvas,
        modifier = modifier.testTag("openvibe_autonomous_update_sheet"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "App & Runtime Updates",
                style = OpenCodeTextStyles.title3.copy(fontWeight = FontWeight.SemiBold),
                color = colors.strongText,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ReleaseChannel.entries.forEach { ch ->
                    FilterChip(
                        selected = selectedChannel == ch,
                        onClick = { onSelectChannel(ch) },
                        label = {
                            Text(
                                text = ch.name.lowercase().replaceFirstChar { it.uppercase() },
                                style = OpenCodeTextStyles.caption1,
                            )
                        },
                        modifier = Modifier
                            .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                            .testTag("openvibe_update_channel_${ch.name.lowercase()}"),
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(14.dp),
                color = colors.groupedCard,
                border = BorderStroke(1.dp, colors.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LtrCodeSubtree {
                        Text(
                            text = "State: ${updaterState.name}",
                            style = OpenCodeTextStyles.caption1.copy(
                                fontFamily = OpenCodeFonts.jetbrainsMono,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = colors.accent,
                            modifier = Modifier.testTag("openvibe_updater_state_label"),
                        )
                    }

                    if (updaterState == UpdaterLifecycleState.DOWNLOADING_PAYLOAD ||
                        updaterState == UpdaterLifecycleState.MIGRATING_POST_UPDATE
                    ) {
                        LinearProgressIndicator(
                            progress = { (downloadProgressPercent.coerceIn(0, 100)) / 100f },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("openvibe_updater_progress_bar"),
                        )
                    }

                    if (manifest != null) {
                        LtrCodeSubtree {
                            Text(
                                text = "Available: ${manifest.version_name} (code ${manifest.version_code}, mode=${manifest.rootfs_migration_mode})",
                                style = OpenCodeTextStyles.subheadline.copy(
                                    fontFamily = OpenCodeFonts.jetbrainsMono,
                                    fontWeight = FontWeight.Medium,
                                ),
                                color = colors.strongText,
                            )
                        }
                        val notes = if (isPersian && manifest.changelog_fa.isNotBlank()) {
                            manifest.changelog_fa
                        } else {
                            manifest.changelog_en
                        }
                        if (notes.isNotBlank()) {
                            Text(
                                text = notes,
                                style = OpenCodeTextStyles.footnote,
                                color = colors.text,
                                modifier = Modifier.testTag("openvibe_updater_changelog"),
                            )
                        }
                    }

                    if (!errorMessage.isNullOrBlank()) {
                        Text(
                            text = errorMessage,
                            style = OpenCodeTextStyles.caption1,
                            color = colors.destructive,
                            modifier = Modifier.testTag("openvibe_updater_error_text"),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onCheckForUpdates,
                    border = BorderStroke(1.dp, colors.border),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .testTag("openvibe_updater_check_btn"),
                ) {
                    Text("Check Now", style = OpenCodeTextStyles.caption1)
                }

                if (!canInstallPackages) {
                    Button(
                        onClick = onRequestInstallPermission,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                            .testTag("openvibe_updater_permission_btn"),
                    ) {
                        Text("Allow Installs", style = OpenCodeTextStyles.caption1)
                    }
                } else if (manifest != null) {
                    Button(
                        onClick = onDownloadAndInstall,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                            .testTag("openvibe_updater_install_btn"),
                    ) {
                        Text("Download & Install", style = OpenCodeTextStyles.caption1)
                    }
                }
            }

            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP),
            ) {
                Text("Close", style = OpenCodeTextStyles.subheadline)
            }
        }
    }
}
