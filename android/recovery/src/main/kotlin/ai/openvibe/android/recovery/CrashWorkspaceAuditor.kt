// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.recovery

import ai.openvibe.android.core.io.AtomicFilePersistence
import ai.openvibe.android.network.proxy.SseToolCallParser
import ai.openvibe.android.network.proxy.ToolCallDispatchedWalPayload
import ai.openvibe.android.network.proxy.ToolIdempotencyClass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.security.MessageDigest

enum class RecoveryGateDecision {
    CLEAN_NO_ORPHANS,
    AUTO_RESUME_ALLOWED,
    NEEDS_USER_FILE_REVIEW,
    AWAITING_USER_SHELL_RECOVERY_APPROVAL,
}

data class OrphanedToolSettlementItem(
    val toolCallId: String,
    val toolName: String,
    val idempotencyClass: ToolIdempotencyClass,
    val targetRelativePaths: List<String>,
    val restoredFiles: List<String>,
    val reviewRequiredFiles: List<String>,
    val sanitizedArgumentsJson: String,
)

data class CrashAuditResult(
    val deletedTempPaths: List<String>,
    val deletedGitLockPaths: List<String>,
    val restoredMutationFiles: List<String>,
    val reviewRequiredFiles: List<String>,
    val interruptedShellTools: List<OrphanedToolSettlementItem>,
    val modifiedFilesSinceToolStart: List<String>,
    val allOrphanedTools: List<OrphanedToolSettlementItem>,
    val gateDecision: RecoveryGateDecision,
)

/**
 * Performs post-crash workspace cleanup and per-idempotency-class WAL rollback/gating
 * (Section 5.3.2 & Section 5.4):
 * - Scrubs ONLY OpenVibe temp paths (never user files such as `report.tmp.csv`, `TC-36`).
 * - Unlinks stale git lockfiles under `.git/` ONLY when zero guest processes exist AND `.git/HEAD` validates.
 * - Restores `< 4 MiB` backed-up mutations from `undo_staging/`, flags `>= 4 MiB` / secret changes
 *   to `NEEDS_USER_FILE_REVIEW`, and holds `shell` / `subagent` / unknown tools in
 *   `AWAITING_USER_SHELL_RECOVERY_APPROVAL` (`SRV-07` fail-closed).
 */
class CrashWorkspaceAuditor(
    private val filesDir: File,
    private val workspaceRootResolver: (projectUuid: String) -> File = { projectUuid ->
        File(File(filesDir, "workspace"), projectUuid)
    },
    private val hasActiveGuestProcesses: () -> Boolean = { false },
) {
    suspend fun auditAndScrub(
        projectUuid: String,
        transcript: ValidatedWalTranscript?,
        walTrackedTempPaths: Set<String> = emptySet(),
    ): CrashAuditResult = withContext(Dispatchers.IO) {
        val workspaceRoot = workspaceRootResolver(projectUuid).canonicalFile
        val undoRoot = File(File(File(filesDir, "snapshots"), projectUuid), "undo_staging")

        val deletedTemps = scrubOpenVibeOnlyTemps(workspaceRoot, walTrackedTempPaths)
        val deletedLocks = scrubStaleGitLocks(workspaceRoot)

        val restoredFiles = ArrayList<String>()
        val reviewFiles = ArrayList<String>()
        val shellTools = ArrayList<OrphanedToolSettlementItem>()
        val allOrphans = ArrayList<OrphanedToolSettlementItem>()

        val inFlight = transcript?.inFlightTools.orEmpty()
        var earliestToolDispatchMs = transcript?.turnInitiated?.startedAtEpochMs ?: Long.MAX_VALUE
        if (transcript != null && transcript.steps.isNotEmpty() && earliestToolDispatchMs == Long.MAX_VALUE) {
            earliestToolDispatchMs = transcript.steps.minOf { it.startedAtEpochMs }
        }

        for (tool in inFlight) {
            val idempotency = SseToolCallParser.classifyTool(
                toolName = tool.toolName,
                argsJson = tool.sanitizedToolArgumentsJson,
            )
            when (idempotency) {
                ToolIdempotencyClass.PURE_READ_IDEMPOTENT -> {
                    val drifted = findDriftedPreToolHashes(workspaceRoot, tool)
                    if (drifted.isNotEmpty()) {
                        reviewFiles += drifted
                    }
                    allOrphans += OrphanedToolSettlementItem(
                        toolCallId = tool.toolCallId,
                        toolName = tool.toolName,
                        idempotencyClass = idempotency,
                        targetRelativePaths = tool.targetRelativePaths,
                        restoredFiles = emptyList(),
                        reviewRequiredFiles = drifted,
                        sanitizedArgumentsJson = tool.sanitizedToolArgumentsJson,
                    )
                }
                ToolIdempotencyClass.DETERMINISTIC_FILE_MUTATION -> {
                    val itemRestored = ArrayList<String>()
                    val itemReview = ArrayList<String>()
                    if (tool.undoBackupCreated) {
                        val toolUndoDir = File(undoRoot, sanitizePathToken(tool.toolCallId))
                        for (rel in tool.targetRelativePaths) {
                            val norm = normalizeSafeRelativePath(rel) ?: continue
                            val backupFile = File(toolUndoDir, norm)
                            val targetFile = safeWorkspaceChild(workspaceRoot, norm) ?: continue
                            if (backupFile.isFile) {
                                val bytes = backupFile.readBytes()
                                targetFile.parentFile?.mkdirs()
                                AtomicFilePersistence.writeBytesBlocking(targetFile, bytes)
                                val expectedHash = tool.preToolFileHashes[norm]
                                val actualHash = sha256File(targetFile)
                                if (expectedHash == null || expectedHash == actualHash) {
                                    restoredFiles += norm
                                    itemRestored += norm
                                } else {
                                    reviewFiles += norm
                                    itemReview += norm
                                }
                            } else {
                                val expectedHash = tool.preToolFileHashes[norm]
                                if (expectedHash != null) {
                                    val actual = if (targetFile.isFile) sha256File(targetFile) else null
                                    if (actual != expectedHash) {
                                        reviewFiles += norm
                                        itemReview += norm
                                    }
                                }
                            }
                        }
                    } else {
                        val changed = findDriftedPreToolHashes(workspaceRoot, tool)
                        if (changed.isNotEmpty()) {
                            reviewFiles += changed
                            itemReview += changed
                        } else if (tool.targetRelativePaths.isNotEmpty()) {
                            // Mutation without undo backup whose target files don't match unchanged pre-hashes
                            // or lacked a pre-tool file hash check
                            for (rel in tool.targetRelativePaths) {
                                val norm = normalizeSafeRelativePath(rel) ?: continue
                                if (norm !in tool.preToolFileHashes) {
                                    reviewFiles += norm
                                    itemReview += norm
                                }
                            }
                        }
                    }
                    allOrphans += OrphanedToolSettlementItem(
                        toolCallId = tool.toolCallId,
                        toolName = tool.toolName,
                        idempotencyClass = idempotency,
                        targetRelativePaths = tool.targetRelativePaths,
                        restoredFiles = itemRestored,
                        reviewRequiredFiles = itemReview,
                        sanitizedArgumentsJson = tool.sanitizedToolArgumentsJson,
                    )
                }
                ToolIdempotencyClass.SIDE_EFFECTING_SHELL_OR_NET -> {
                    val item = OrphanedToolSettlementItem(
                        toolCallId = tool.toolCallId,
                        toolName = tool.toolName,
                        idempotencyClass = idempotency,
                        targetRelativePaths = tool.targetRelativePaths,
                        restoredFiles = emptyList(),
                        reviewRequiredFiles = emptyList(),
                        sanitizedArgumentsJson = tool.sanitizedToolArgumentsJson,
                    )
                    shellTools += item
                    allOrphans += item
                }
            }
        }

        val modifiedSinceStart = if (shellTools.isNotEmpty() && earliestToolDispatchMs < Long.MAX_VALUE) {
            findFilesModifiedSince(workspaceRoot, earliestToolDispatchMs - 1_000L)
        } else {
            emptyList()
        }

        val decision = when {
            shellTools.isNotEmpty() -> RecoveryGateDecision.AWAITING_USER_SHELL_RECOVERY_APPROVAL
            reviewFiles.isNotEmpty() -> RecoveryGateDecision.NEEDS_USER_FILE_REVIEW
            allOrphans.isEmpty() -> RecoveryGateDecision.CLEAN_NO_ORPHANS
            else -> RecoveryGateDecision.AUTO_RESUME_ALLOWED
        }

        CrashAuditResult(
            deletedTempPaths = deletedTemps,
            deletedGitLockPaths = deletedLocks,
            restoredMutationFiles = restoredFiles.distinct(),
            reviewRequiredFiles = reviewFiles.distinct(),
            interruptedShellTools = shellTools,
            modifiedFilesSinceToolStart = modifiedSinceStart,
            allOrphanedTools = allOrphans,
            gateDecision = decision,
        )
    }

    private fun scrubOpenVibeOnlyTemps(
        workspaceRoot: File,
        walTrackedTempPaths: Set<String>,
    ): List<String> {
        if (!workspaceRoot.isDirectory) return emptyList()
        val deleted = ArrayList<String>()
        val canonPrefix = workspaceRoot.canonicalPath + File.separator
        workspaceRoot.walkTopDown()
            .onEnter { dir -> !Files.isSymbolicLink(dir.toPath()) }
            .forEach { file ->
                if (Files.isSymbolicLink(file.toPath()) || !file.isFile) return@forEach
                val canon = runCatching { file.canonicalFile }.getOrNull() ?: return@forEach
                if (!canon.path.startsWith(canonPrefix)) return@forEach
                val rel = canon.path.removePrefix(canonPrefix).replace('\\', '/')
                val name = canon.name
                val isOpenVibeTemp = name.startsWith(".openvibe-tmp-") ||
                    name.endsWith(".openvibe.swap") ||
                    rel in walTrackedTempPaths
                if (isOpenVibeTemp && canon.delete()) {
                    deleted += rel
                }
            }
        return deleted
    }

    private fun scrubStaleGitLocks(workspaceRoot: File): List<String> {
        if (hasActiveGuestProcesses()) return emptyList()
        val gitDir = File(workspaceRoot, ".git")
        val headFile = File(gitDir, "HEAD")
        if (!gitDir.isDirectory || Files.isSymbolicLink(gitDir.toPath()) || !isValidGitHead(headFile)) return emptyList()

        val deleted = ArrayList<String>()
        val prefix = workspaceRoot.canonicalPath + File.separator
        gitDir.walkTopDown()
            .onEnter { dir -> !Files.isSymbolicLink(dir.toPath()) }
            .forEach { file ->
                if (!Files.isSymbolicLink(file.toPath()) && file.isFile && file.name.endsWith(".lock")) {
                    val canon = runCatching { file.canonicalFile }.getOrNull() ?: return@forEach
                    if (canon.path.startsWith(prefix) && canon.delete()) {
                        deleted += canon.path.removePrefix(prefix).replace('\\', '/')
                    }
                }
            }
        return deleted
    }

    private fun isValidGitHead(headFile: File): Boolean {
        if (!headFile.isFile || headFile.length() > 1_024L) return false
        val text = runCatching { headFile.readText(Charsets.UTF_8).trim() }.getOrNull() ?: return false
        if (text.startsWith("ref: ") && text.length > 5) return true
        return text.matches(Regex("""^[0-9a-fA-F]{40}$|^[0-9a-fA-F]{64}$"""))
    }

    private fun findDriftedPreToolHashes(
        workspaceRoot: File,
        tool: ToolCallDispatchedWalPayload,
    ): List<String> {
        val drifted = ArrayList<String>()
        for ((rel, expectedSha) in tool.preToolFileHashes) {
            val file = safeWorkspaceChild(workspaceRoot, rel)
            val actualSha = if (file != null && file.isFile) sha256File(file) else null
            if (actualSha != expectedSha) {
                drifted += rel
            }
        }
        return drifted
    }

    private fun findFilesModifiedSince(
        workspaceRoot: File,
        cutoffEpochMs: Long,
    ): List<String> {
        if (!workspaceRoot.isDirectory) return emptyList()
        val prefix = workspaceRoot.canonicalPath + File.separator
        val changed = ArrayList<String>()
        workspaceRoot.walkTopDown()
            .onEnter { dir -> !Files.isSymbolicLink(dir.toPath()) && dir.name != ".git" && dir.name != "node_modules" }
            .forEach { file ->
                if (!Files.isSymbolicLink(file.toPath()) && file.isFile && file.lastModified() >= cutoffEpochMs) {
                    val canon = runCatching { file.canonicalPath }.getOrNull() ?: return@forEach
                    if (!canon.startsWith(prefix)) return@forEach
                    val rel = canon.removePrefix(prefix).replace('\\', '/')
                    if (!rel.startsWith(".openvibe-")) {
                        changed += rel
                    }
                }
            }
        return changed.sorted()
    }

    private fun safeWorkspaceChild(workspaceRoot: File, rel: String): File? {
        val norm = normalizeSafeRelativePath(rel) ?: return null
        val candidate = File(workspaceRoot, norm).canonicalFile
        val prefix = workspaceRoot.canonicalPath + File.separator
        return if (candidate.path.startsWith(prefix)) candidate else null
    }

    private fun normalizeSafeRelativePath(raw: String): String? {
        val clean = raw.replace('\\', '/').trim().removePrefix("./")
        if (clean.isEmpty() || clean.startsWith("/") || clean.split('/').any { it == ".." || it.isEmpty() }) {
            return null
        }
        return clean
    }

    private fun sanitizePathToken(token: String): String =
        token.replace(Regex("""[^A-Za-z0-9._-]"""), "_").ifBlank { "tool" }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(16_384)
            while (true) {
                val n = fis.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
