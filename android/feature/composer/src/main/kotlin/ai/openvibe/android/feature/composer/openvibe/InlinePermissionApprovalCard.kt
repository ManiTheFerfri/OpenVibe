// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.composer.openvibe

import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodePermissionReply
import ai.opencode.server.model.OpenCodePermissionRequest
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.openvibe.android.ui.state.UiHarnessConstants
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import java.util.Locale
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * Coordinates permission replies via `POST /api/session/{sessionID}/permission/{requestID}/reply`,
 * background notification actions (`ACTION_PERMISSION_DECISION`), and `30-minute` monotonic
 * auto-Reject timeout (`§4.2.4`, `M20`, `TC-44..TC-46`).
 */
class PermissionDecisionCoordinator(
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val timeoutMs: Long = PERMISSION_PROMPT_TIMEOUT_MS,
    private val replySender: suspend (
        server: OpenCodeServer,
        sessionID: String,
        requestID: String,
        reply: OpenCodePermissionReply,
        message: String?,
    ) -> Unit = { srv, sid, rid, rep, msg ->
        OpenCodeClient.liveValue.replyPermission(srv, sid, rid, rep, msg)
    },
) {
    fun remainingMs(askedAtElapsedMs: Long): Long {
        val elapsed = (clock.elapsedRealtime() - askedAtElapsedMs).coerceAtLeast(0L)
        return (timeoutMs - elapsed).coerceAtLeast(0L)
    }

    fun isTimedOut(askedAtElapsedMs: Long): Boolean = remainingMs(askedAtElapsedMs) == 0L

    suspend fun evaluateTimeoutAndAutoRejectIfExpired(
        server: OpenCodeServer,
        request: OpenCodePermissionRequest,
        askedAtElapsedMs: Long,
    ): Boolean {
        if (!isTimedOut(askedAtElapsedMs)) return false
        replySender(
            server,
            request.sessionID,
            request.id,
            OpenCodePermissionReply.Reject,
            "Permission prompt timed out after 30 minutes (auto-denied).",
        )
        return true
    }

    suspend fun submitDecision(
        server: OpenCodeServer,
        sessionID: String,
        requestID: String,
        reply: OpenCodePermissionReply,
        message: String? = null,
    ): Result<Unit> = runCatching {
        replySender(server, sessionID, requestID, reply, message)
    }

    /** Handles background notification parity intent (`ACTION_PERMISSION_DECISION`). */
    suspend fun handleNotificationAction(
        server: OpenCodeServer,
        intent: Intent,
    ): Result<OpenCodePermissionReply> = runCatching {
        require(intent.action == ACTION_PERMISSION_DECISION) {
            "Unexpected action: ${intent.action}"
        }
        val sessionId = requireNotNull(intent.getStringExtra(EXTRA_SESSION_ID)) { "Missing session ID" }
        val requestId = requireNotNull(intent.getStringExtra(EXTRA_REQUEST_ID)) { "Missing request ID" }
        val rawDecision = intent.getStringExtra(EXTRA_DECISION) ?: "reject"
        val reply = when (rawDecision.lowercase()) {
            "once" -> OpenCodePermissionReply.Once
            "always" -> OpenCodePermissionReply.Always
            else -> OpenCodePermissionReply.Reject
        }
        replySender(server, sessionId, requestId, reply, null)
        reply
    }

    companion object {
        const val PERMISSION_PROMPT_TIMEOUT_MS: Long = 1_800_000L // 30 minutes
        const val ACTION_PERMISSION_DECISION = "ai.openvibe.android.ACTION_PERMISSION_DECISION"
        const val EXTRA_SESSION_ID = "extra_session_id"
        const val EXTRA_REQUEST_ID = "extra_request_id"
        const val EXTRA_DECISION = "extra_decision"
    }
}

/**
 * Thumb-zone permission approval card docked directly above [PromptComposerDock] (`§4.2.4`, `M20`):
 * - `Deny` (`Reject`) button is focused by default and all buttons enforce `>= 48.dp` height.
 * - Counts down monotonically toward `30m` auto-Reject deadline cleanly via [clock].
 */
@Composable
fun InlinePermissionApprovalCard(
    request: OpenCodePermissionRequest,
    askedAtElapsedMs: Long,
    clock: MonotonicClock = SystemMonotonicClock(),
    timeoutMs: Long = PermissionDecisionCoordinator.PERMISSION_PROMPT_TIMEOUT_MS,
    onDecision: (OpenCodePermissionReply) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    val denyFocusRequester = remember(request.id) { FocusRequester() }
    val currentOnDecision by rememberUpdatedState(onDecision)
    var autoRejectedFired by remember(request.id, askedAtElapsedMs) { mutableStateOf(false) }
    var remainingMs by remember(request.id, askedAtElapsedMs) {
        mutableLongStateOf((timeoutMs - (clock.elapsedRealtime() - askedAtElapsedMs)).coerceAtLeast(0L))
    }

    LaunchedEffect(request.id) {
        runCatching { denyFocusRequester.requestFocus() }
    }

    LaunchedEffect(request.id, askedAtElapsedMs, timeoutMs) {
        while (true) {
            val left = (timeoutMs - (clock.elapsedRealtime() - askedAtElapsedMs).coerceAtLeast(0L)).coerceAtLeast(0L)
            remainingMs = left
            if (left == 0L && !autoRejectedFired) {
                autoRejectedFired = true
                currentOnDecision(OpenCodePermissionReply.Reject)
                break
            }
            if (autoRejectedFired) break
            delay(1_000L)
        }
    }

    val remSeconds = (remainingMs / 1_000L).toInt()
    val mm = remSeconds / 60
    val ss = remSeconds % 60

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = colors.groupedCard,
        border = BorderStroke(1.5.dp, colors.accent.copy(alpha = 0.65f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("openvibe_inline_permission_card_${request.id}"),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Permission Required · ${request.action}",
                    style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.strongText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                LtrCodeSubtree {
                    Text(
                        text = String.format(Locale.US, "%02d:%02d", mm, ss),
                        style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.jetbrainsMono),
                        color = colors.secondaryText,
                        modifier = Modifier.testTag("openvibe_permission_countdown_${request.id}"),
                    )
                }
            }

            if (request.resources.isNotEmpty()) {
                LtrCodeSubtree {
                    Text(
                        text = request.resources.joinToString("\n"),
                        style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.jetbrainsMono),
                        color = colors.text,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { onDecision(OpenCodePermissionReply.Reject) },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.destructive),
                    border = BorderStroke(1.5.dp, colors.destructive.copy(alpha = 0.65f)),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .focusRequester(denyFocusRequester)
                        .focusable()
                        .testTag("openvibe_permission_deny_btn_${request.id}"),
                ) {
                    Text("Deny", style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold))
                }
                OutlinedButton(
                    onClick = { onDecision(OpenCodePermissionReply.Once) },
                    border = BorderStroke(1.dp, colors.border),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .testTag("openvibe_permission_once_btn_${request.id}"),
                ) {
                    Text("Allow Once", style = OpenCodeTextStyles.caption1)
                }
                OutlinedButton(
                    onClick = { onDecision(OpenCodePermissionReply.Always) },
                    border = BorderStroke(1.dp, colors.border),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .testTag("openvibe_permission_always_btn_${request.id}"),
                ) {
                    Text("Always", style = OpenCodeTextStyles.caption1)
                }
            }
        }
    }
}
