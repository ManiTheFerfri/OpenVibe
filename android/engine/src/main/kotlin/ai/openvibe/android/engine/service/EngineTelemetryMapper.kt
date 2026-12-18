// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.service

import ai.openvibe.android.engine.runtime.AgentTurnSubPhase
import ai.openvibe.android.engine.runtime.EngineLifecycleSnapshot
import ai.openvibe.android.engine.runtime.EngineRuntimeState
import java.io.File
import java.net.URI
import java.util.Locale

data class MappedTelemetryPresentation(
    val contentTitle: String,
    val actionLine: String,
    val statsLine: String,
    val subPhase: AgentTurnSubPhase,
)

/**
 * Maps OpenCode `v2.5.1` SSE / tool taxonomy into the 9 canonical Zone-1 action strings
 * with `36`-char basename truncation and secret redaction (Section 1.7.2 & 1.10.1, `SRV-07`).
 */
object EngineTelemetryMapper {
    const val MAX_BASENAME_CHARS = 36

    fun mapToolCallAction(toolName: String, argumentHint: String): Pair<AgentTurnSubPhase, String> {
        val normalized = toolName.lowercase(Locale.US).trim()
        return when (normalized) {
            "read", "glob", "grep", "list" ->
                AgentTurnSubPhase.READING_FILES to "Reading files: ${truncateBasename(argumentHint)}"

            "edit", "write", "patch", "multiedit" ->
                AgentTurnSubPhase.WRITING_CODE to "Writing code: ${truncateBasename(argumentHint)}"

            "shell" ->
                AgentTurnSubPhase.EXECUTING_SHELL to "Executing command: ${redactFirstTwoTokens(argumentHint)}"

            "webfetch", "websearch" ->
                AgentTurnSubPhase.WEB_RESEARCH to "Executing web research: ${extractDomain(argumentHint)}"

            "subagent" ->
                AgentTurnSubPhase.REASONING to "Delegating sub-task: ${truncateLabel(argumentHint, MAX_BASENAME_CHARS)}"

            else ->
                AgentTurnSubPhase.EXECUTING_SHELL to "Executing tool: ${truncateLabel(normalized, MAX_BASENAME_CHARS)}"
        }
    }

    fun preparingWorkspaceAction(): String = "Preparing workspace & locking files..."

    fun thinkingAction(): String = "Thinking & planning architecture..."

    fun retryingAction(attempt: Int, nextSeconds: Int): String =
        "Retrying connection (Attempt $attempt • Next in ${nextSeconds.coerceAtLeast(0)}s)..."

    fun flushingSafAction(): String = "Flushing changes to project folder..."

    fun formatPresentation(snapshot: EngineLifecycleSnapshot): MappedTelemetryPresentation {
        val title = when (snapshot.runtimeState) {
            EngineRuntimeState.VERIFYING_ROOTFS, EngineRuntimeState.EXTRACTING_ROOTFS ->
                "Setting Up Linux Runtime"
            EngineRuntimeState.ALLOCATING_IPC_AND_PORTS,
            EngineRuntimeState.SPAWNING_PROOT_DAEMON,
            EngineRuntimeState.AWAITING_HANDSHAKE ->
                "Starting Coding Engine"
            EngineRuntimeState.CRASHED_RECOVERING ->
                "Recovering Engine (Attempt ${snapshot.crashRecoveryAttempts.coerceAtLeast(1)})"
            EngineRuntimeState.FROZEN_NETWORK_WAIT ->
                "Frozen • Awaiting Signal"
            EngineRuntimeState.HALTING_TURN ->
                "Halting Agent Turn"
            EngineRuntimeState.EXECUTING_AGENT_TURN -> when (snapshot.turnSubPhase) {
                AgentTurnSubPhase.RETRYING_NETWORK ->
                    if (snapshot.retryMaxAttempts > 0) {
                        "Network Retry (${snapshot.retryAttempt}/${snapshot.retryMaxAttempts})"
                    } else {
                        "Network Retry"
                    }
                AgentTurnSubPhase.AWAITING_TOOL_PERMISSION ->
                    "Approval Needed • Step ${snapshot.stepNumber.coerceAtLeast(1)}"
                AgentTurnSubPhase.AWAITING_DUPLICATE_TOOL_CONFIRM ->
                    "Duplicate Action Hold • Step ${snapshot.stepNumber.coerceAtLeast(1)}"
                else ->
                    "Working • Step ${snapshot.stepNumber.coerceAtLeast(1)}"
            }
            EngineRuntimeState.READY_IDLE ->
                "Engine Ready • Idle"
            EngineRuntimeState.BOOTSTRAP_FAILED ->
                "Engine Setup Failed"
            EngineRuntimeState.SHUTTING_DOWN,
            EngineRuntimeState.STOPPED,
            EngineRuntimeState.UNINITIALIZED ->
                "OpenVibe Stopped"
        }

        val actionLine = if (snapshot.isFlushingPostTurnSafSync) {
            flushingSafAction()
        } else {
            snapshot.actionLine.ifBlank { preparingWorkspaceAction() }
        }
        val statsLine = "Tools run: ${snapshot.toolsRunCount} • Files locked: ${snapshot.filesLockedCount}"

        return MappedTelemetryPresentation(
            contentTitle = title,
            actionLine = actionLine,
            statsLine = statsLine,
            subPhase = snapshot.turnSubPhase,
        )
    }

    fun truncateBasename(pathOrPattern: String, maxChars: Int = MAX_BASENAME_CHARS): String {
        val cleaned = pathOrPattern.trim().trim('"', '\'')
        val base = cleaned.substringAfterLast('/').substringAfterLast(File.separatorChar)
        return truncateLabel(base.ifBlank { cleaned }, maxChars)
    }

    fun redactFirstTwoTokens(command: String): String {
        val tokens = command.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }.take(2)
        if (tokens.isEmpty()) return "shell"
        val sanitized = tokens.joinToString(" ") { tok ->
            if (tok.contains("=") || tok.startsWith("sk-") || tok.startsWith("ghp_") || tok.length > 24) {
                "[REDACTED]"
            } else {
                tok
            }
        }
        return truncateLabel(sanitized, MAX_BASENAME_CHARS)
    }

    fun extractDomain(urlOrQuery: String): String {
        val trimmed = urlOrQuery.trim()
        val host = runCatching {
            val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
            URI(withScheme).host
        }.getOrNull()
        return truncateLabel(host?.ifBlank { null } ?: trimmed, MAX_BASENAME_CHARS)
    }

    private fun truncateLabel(value: String, maxChars: Int): String {
        if (value.length <= maxChars) return value
        return value.take((maxChars - 1).coerceAtLeast(1)) + "…"
    }
}
