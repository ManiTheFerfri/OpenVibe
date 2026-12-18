// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.composer.openvibe

import ai.opencode.core.dependencies.VoiceAvailability
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import androidx.compose.material3.LocalTextStyle
import ai.opencode.server.model.OpenCodePermissionReply
import ai.opencode.server.model.OpenCodePermissionRequest
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.openvibe.android.network.proxy.DuplicateToolHoldRequest
import ai.openvibe.android.network.proxy.HostResilienceInterceptor
import ai.openvibe.android.ui.state.UiHarnessConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp

/**
 * Thumbed prompt composer dock (`§4.1`, `§4.2.1`, `§4.2.4`, `AND-01`, `AND-06`, `M20`):
 * - Docks [InlinePermissionApprovalCard] and [DuplicateToolReplayApprovalCard] directly above
 *   input controls when active.
 * - Includes [DeveloperSymbolStrip] with `>= 48.dp` tap targets.
 * - Sets `TextStyle(textDirection = TextDirection.Content)` on [BasicTextField] for natural TR9
 *   Persian + LTR English mixed-script paragraph alignment.
 * - Enforces `VoiceAvailability == false`: zero mic/voice buttons rendered.
 */
@Composable
fun PromptComposerDock(
    textFieldState: TextFieldState = rememberTextFieldState(),
    isTurnRunning: Boolean,
    pendingPermission: Pair<OpenCodePermissionRequest, Long>? = null,
    pendingDuplicateHold: DuplicateToolHoldRequest? = null,
    interceptor: HostResilienceInterceptor? = null,
    clock: MonotonicClock = SystemMonotonicClock(),
    permissionTimeoutMs: Long = PermissionDecisionCoordinator.PERMISSION_PROMPT_TIMEOUT_MS,
    onPermissionDecision: (OpenCodePermissionRequest, OpenCodePermissionReply) -> Unit = { _, _ -> },
    onDuplicateDecision: (turnUuid: String, toolCallId: String, approved: Boolean) -> Unit = { _, _, _ -> },
    onSendPrompt: (String) -> Unit,
    onHaltTurn: () -> Unit,
    voiceAvailableOverride: Boolean? = null,
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    val voiceAvailable = remember(voiceAvailableOverride) {
        voiceAvailableOverride ?: runCatching { dependency(VoiceAvailability) }.getOrDefault(false)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .testTag("openvibe_prompt_composer_dock"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (pendingPermission != null) {
            val (req, askedAt) = pendingPermission
            InlinePermissionApprovalCard(
                request = req,
                askedAtElapsedMs = askedAt,
                clock = clock,
                timeoutMs = permissionTimeoutMs,
                onDecision = { reply -> onPermissionDecision(req, reply) },
            )
        }

        if (pendingDuplicateHold != null) {
            DuplicateToolReplayApprovalCard(
                hold = pendingDuplicateHold,
                interceptor = interceptor,
                onDecision = onDuplicateDecision,
            )
        }

        DeveloperSymbolStrip(
            onInsertSymbol = { sym ->
                textFieldState.edit { append(sym) }
            },
        )

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = colors.groupedCard,
            border = BorderStroke(1.dp, colors.border),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    val activeFontFamily = LocalTextStyle.current.fontFamily ?: OpenCodeFonts.system
                    if (textFieldState.text.isEmpty()) {
                        Text(
                            text = "Ask OpenVibe...",
                            style = OpenCodeTextStyles.body.copy(
                                fontFamily = activeFontFamily,
                                textDirection = TextDirection.Content,
                            ),
                            color = colors.tertiaryText,
                        )
                    }
                    BasicTextField(
                        state = textFieldState,
                        textStyle = TextStyle(
                            fontFamily = activeFontFamily,
                            fontSize = OpenCodeTextStyles.body.fontSize,
                            lineHeight = OpenCodeTextStyles.body.lineHeight,
                            color = colors.text,
                            textDirection = TextDirection.Content,
                        ),
                        cursorBrush = SolidColor(colors.accent),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                            .testTag("openvibe_composer_input"),
                    )
                }

                // Voice buttons are strictly omitted when VoiceAvailability == false (AND-01)
                if (voiceAvailable) {
                    OutlinedButton(
                        onClick = {},
                        modifier = Modifier
                            .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                            .testTag("openvibe_composer_voice_btn"),
                    ) {
                        Text("Mic")
                    }
                }

                if (isTurnRunning) {
                    OutlinedButton(
                        onClick = onHaltTurn,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.destructive),
                        border = BorderStroke(1.dp, colors.destructive.copy(alpha = 0.55f)),
                        contentPadding = PaddingValues(horizontal = 14.dp),
                        modifier = Modifier
                            .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                            .testTag("openvibe_composer_halt_btn"),
                    ) {
                        Text("Stop", style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold))
                    }
                } else {
                    OutlinedButton(
                        onClick = {
                            val prompt = textFieldState.text.toString()
                            if (prompt.isNotBlank()) {
                                textFieldState.edit { replace(0, length, "") }
                                onSendPrompt(prompt)
                            }
                        },
                        enabled = textFieldState.text.isNotBlank(),
                        border = BorderStroke(1.dp, colors.accent),
                        contentPadding = PaddingValues(horizontal = 14.dp),
                        modifier = Modifier
                            .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                            .testTag("openvibe_composer_send_btn"),
                    ) {
                        Text("Send", style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold))
                    }
                }
            }
        }
    }
}
