// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.system.banners

import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.feature.system.R
import ai.openvibe.android.core.thermal.ThermalMitigationDirectives
import ai.openvibe.android.ui.state.ThermalWarningUiState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Non-blocking thermal advisory & automatic self-mitigation banner (`§6.3`, `M14`/`M21`).
 *
 * Never kills or interrupts active turns; renders elevated (`15m` snooze) or critical (`10m` snooze,
 * broken on `+2.0°C` spike) advisories with active self-mitigation badges.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NonBlockingThermalWarningBanner(
    state: ThermalWarningUiState,
    onSnooze: () -> Unit,
    modifier: Modifier = Modifier,
    directives: ThermalMitigationDirectives = ThermalMitigationDirectives.NOMINAL,
) {
    if (state is ThermalWarningUiState.Hidden) return

    val colors = OpenCodeTheme.colors
    val isCritical = state is ThermalWarningUiState.CriticalOverheatAdvisory
    val toneColor = if (isCritical) colors.destructive else Color(0xFFE65100)

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = toneColor.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, toneColor.copy(alpha = 0.44f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("openvibe_thermal_warning_banner"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (state) {
                is ThermalWarningUiState.ElevatedAdvisory -> {
                    val tempC = state.celsiusTenths / 10.0f
                    Text(
                        text = stringResource(R.string.openvibe_thermal_elevated_title, tempC),
                        style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.strongText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stringResource(
                            if (state.isPluggedIn) {
                                R.string.openvibe_thermal_elevated_plugged
                            } else {
                                R.string.openvibe_thermal_elevated_unplugged
                            },
                        ),
                        style = OpenCodeTextStyles.footnote,
                        color = colors.text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    BannerActionButton(
                        label = stringResource(R.string.openvibe_thermal_snooze_15m),
                        tint = colors.text,
                        tag = "openvibe_thermal_snooze_btn",
                        onClick = onSnooze,
                    )
                }

                is ThermalWarningUiState.CriticalOverheatAdvisory -> {
                    val tempC = state.celsiusTenths / 10.0f
                    Text(
                        text = stringResource(R.string.openvibe_thermal_critical_title, tempC),
                        style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.strongText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stringResource(R.string.openvibe_thermal_critical_detail),
                        style = OpenCodeTextStyles.footnote,
                        color = colors.text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val badges = buildList {
                        if (directives.pauseBackgroundInboundSafSync) {
                            add(stringResource(R.string.openvibe_thermal_mitigation_saf))
                        }
                        if (directives.trimUiImageAndDiffCaches) {
                            add(stringResource(R.string.openvibe_thermal_mitigation_cache))
                        }
                        directives.guestEnvOverrides[ThermalMitigationDirectives.ENV_MAX_TEST_WORKERS]?.let { workers ->
                            add(stringResource(R.string.openvibe_thermal_mitigation_workers, workers))
                        }
                        if (directives.throttleTerminalFps < ThermalMitigationDirectives.DEFAULT_TERMINAL_FPS) {
                            add(stringResource(R.string.openvibe_thermal_mitigation_fps, directives.throttleTerminalFps))
                        }
                    }
                    if (badges.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.testTag("openvibe_thermal_mitigation_badges"),
                        ) {
                            badges.forEach { badge ->
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = colors.groupedCard,
                                    border = BorderStroke(1.dp, toneColor.copy(alpha = 0.35f)),
                                ) {
                                    Text(
                                        text = badge,
                                        style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                                        color = colors.strongText,
                                        maxLines = 1,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    )
                                }
                            }
                        }
                    }
                    BannerActionButton(
                        label = stringResource(R.string.openvibe_thermal_snooze_10m),
                        tint = colors.destructive,
                        tag = "openvibe_thermal_snooze_btn",
                        onClick = onSnooze,
                    )
                }

                ThermalWarningUiState.Hidden -> Unit
            }
        }
    }
}
