// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.recovery

import ai.openvibe.android.network.proxy.SseToolCallParser

/**
 * Constructs the sanitized 5-clause recovery continuation envelope injected via
 * OpenCode V2 `POST /api/session/{sessionID}/synthetic` (Section 5.4).
 */
class ContinuationPromptBuilder {
    fun buildFiveClauseEnvelope(
        transcript: ValidatedWalTranscript,
        forensics: ExitForensicsReport,
        audit: CrashAuditResult,
        dbReport: DbIntegrityReport?,
    ): String {
        val promptPreview = transcript.turnInitiated?.userPromptPreview
            ?.ifBlank { transcript.turnInitiated.userPromptText.take(280) }
            .orEmpty()
        val lastReasoning = transcript.latestReasoning?.accumulatedReasoningSummary
            ?.takeLast(1_500)
            .orEmpty()

        val clause1CrashContext = buildString {
            append("[Clause 1 — Interrupted Turn & Exit Forensics]\n")
            append("Previous guest execution ended unexpectedly (category=${forensics.category.name}, ")
            append("exitStatus=${forensics.exitStatus}, attempt=${(transcript.turnInitiated?.recoveryAttemptCounter ?: 0) + 1}).")
            if (dbReport?.archivedCorruptDbPath != null) {
                append(" Note: corrupted session database was archived and reinitialized.")
            }
        }

        val clause2ObjectiveAndProgress = buildString {
            append("[Clause 2 — Original Request & Pre-Crash Progress]\n")
            append("User request preview: ${SseToolCallParser.redactSecrets(promptPreview)}\n")
            if (lastReasoning.isNotBlank()) {
                append("Latest pre-crash reasoning summary:\n${SseToolCallParser.redactSecrets(lastReasoning)}")
            } else {
                append("Completed tool calls before interruption: ${transcript.completedTools.size}.")
            }
        }

        val clause3WorkspaceState = buildString {
            append("[Clause 3 — Audited Workspace & Settled Tools]\n")
            append("Settled orphaned tool calls: ${audit.allOrphanedTools.joinToString { "${it.toolName}(${it.toolCallId})" }.ifEmpty { "none" }}.\n")
            append("Restored pre-tool files from Zone-1 backup: ${audit.restoredMutationFiles.joinToString().ifEmpty { "none" }}.\n")
            if (audit.modifiedFilesSinceToolStart.isNotEmpty()) {
                append("Files modified near interruption: ${audit.modifiedFilesSinceToolStart.joinToString()}.\n")
            }
        }

        val clause4Constraints = buildString {
            append("[Clause 4 — Preserved Sandbox & Duplicate-Replay Guardrails]\n")
            append("Operate strictly inside /workspace/${transcript.projectUuid}. ")
            if (transcript.completedMutatingToolCallIds.isNotEmpty()) {
                append("Do NOT re-run already-completed mutating tool IDs: ${transcript.completedMutatingToolCallIds.joinToString()}.")
            } else {
                append("Obey OPENVIBE_RUNTIME_RULES and verify current file contents on disk before mutating.")
            }
        }

        val clause5NextStep = "[Clause 5 — Resume Instruction]\n" +
            "Inspect the current workspace state, verify interrupted work, and continue toward the user's objective cleanly."

        return SseToolCallParser.redactSecrets(
            listOf(
                clause1CrashContext,
                clause2ObjectiveAndProgress,
                clause3WorkspaceState,
                clause4Constraints,
                clause5NextStep,
            ).joinToString("\n\n"),
        )
    }
}
