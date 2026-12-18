// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace.sync

import ai.openvibe.android.core.database.JournalPolicyStatus
import ai.openvibe.android.core.database.SyncJournalAndCacheDao
import ai.openvibe.android.core.database.SyncMerkleJournalEntity
import ai.openvibe.android.core.database.WorkspaceProjectDao
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import ai.openvibe.android.workspace.lock.WorkspaceLockState
import java.io.File
import java.nio.file.Files
import java.util.Locale

enum class HeavyEnableResultStatus {
    COMPLETED,
    CONFIRMATION_REQUIRED,
    BLOCKED_WORKSPACE_LOCKED,
}

data class HeavyEnableResult(
    val status: HeavyEnableResultStatus,
    val estimatedFileCount: Int = 0,
    val estimatedBytes: Long = 0L,
    val reanchoredCount: Int = 0,
    val orphanNeedsPushCount: Int = 0,
)

enum class HeavyDisableOption {
    STOP_FUTURE_SYNC_ONLY,
    STOP_SYNC_AND_DELETE_SAF_COPIES,
    CANCEL,
}

/**
 * Governs canonical heavy artifact directory exclusions, `OFF -> ON` confirmation (> 2,500 files)
 * with `500`-entry batched re-anchoring, and `ON -> OFF` 3-option transition (Section 2.4).
 */
class HeavyDependencyPolicyController(
    private val projectDao: WorkspaceProjectDao? = null,
    private val journalDao: SyncJournalAndCacheDao? = null,
    private val lockCoordinator: WorkspaceLockCoordinator? = null,
) {
    suspend fun setHeavyDependencySyncEnabled(
        projectUuid: String,
        enabled: Boolean,
        confirmedLargeSubtree: Boolean = false,
        disableOption: HeavyDisableOption = HeavyDisableOption.STOP_FUTURE_SYNC_ONLY,
        destructiveConfirmChecked: Boolean = false,
        internalWorkspaceDir: File? = null,
        safDocumentExistsCheck: suspend (safDocumentId: String) -> Boolean = { true },
        onDeleteSafDocument: suspend (safDocumentId: String) -> Unit = {},
    ): Result<HeavyEnableResult> = runCatching {
        val lockState = lockCoordinator?.lockState?.value ?: WorkspaceLockState.UNLOCKED_USER_EDITABLE
        if (lockState != WorkspaceLockState.UNLOCKED_USER_EDITABLE) {
            return Result.success(HeavyEnableResult(status = HeavyEnableResultStatus.BLOCKED_WORKSPACE_LOCKED))
        }

        if (enabled) {
            if (internalWorkspaceDir != null && !confirmedLargeSubtree) {
                val (count, bytes) = countInternalHeavyEntries(internalWorkspaceDir)
                if (count > HEAVY_CONFIRM_FILE_THRESHOLD) {
                    return Result.success(
                        HeavyEnableResult(
                            status = HeavyEnableResultStatus.CONFIRMATION_REQUIRED,
                            estimatedFileCount = count,
                            estimatedBytes = bytes,
                        ),
                    )
                }
            }

            projectDao?.setSyncHeavyDependencies(projectUuid, 1)

            // Re-anchor INTERNAL_ONLY_HEAVY and DETACHED_POLICY_EXCLUDED rows in 500-entry batches
            var reanchored = 0
            var orphanNeedsPush = 0
            val existingRows = journalDao?.listJournalForProject(projectUuid).orEmpty()
            val updatedBatch = ArrayList<SyncMerkleJournalEntity>(REANCHOR_BATCH_SIZE)

            for (row in existingRows) {
                val nextStatus = when (row.policyStatus) {
                    JournalPolicyStatus.INTERNAL_ONLY_HEAVY -> {
                        reanchored++
                        JournalPolicyStatus.ORPHAN_NEEDS_PUSH
                    }
                    JournalPolicyStatus.DETACHED_POLICY_EXCLUDED -> {
                        val docId = row.safDocumentId
                        val stillOnSaf = docId != null && safDocumentExistsCheck(docId)
                        if (stillOnSaf) {
                            reanchored++
                            JournalPolicyStatus.SYNCED
                        } else {
                            orphanNeedsPush++
                            JournalPolicyStatus.ORPHAN_NEEDS_PUSH
                        }
                    }
                    else -> continue
                }
                updatedBatch.add(row.copy(policyStatus = nextStatus))
                if (updatedBatch.size >= REANCHOR_BATCH_SIZE) {
                    journalDao?.upsertJournalEntries(updatedBatch.toList())
                    updatedBatch.clear()
                }
            }
            if (updatedBatch.isNotEmpty()) {
                journalDao?.upsertJournalEntries(updatedBatch.toList())
            }
            return Result.success(
                HeavyEnableResult(
                    status = HeavyEnableResultStatus.COMPLETED,
                    reanchoredCount = reanchored,
                    orphanNeedsPushCount = orphanNeedsPush,
                ),
            )
        } else {
            when (disableOption) {
                HeavyDisableOption.CANCEL -> {
                    return Result.success(HeavyEnableResult(status = HeavyEnableResultStatus.COMPLETED))
                }
                HeavyDisableOption.STOP_FUTURE_SYNC_ONLY -> {
                    projectDao?.setSyncHeavyDependencies(projectUuid, 0)
                    markSyncedHeavyEntriesDetached(projectUuid)
                }
                HeavyDisableOption.STOP_SYNC_AND_DELETE_SAF_COPIES -> {
                    require(destructiveConfirmChecked) {
                        "Destructive Option B requires explicit secondary confirmation checkbox"
                    }
                    projectDao?.setSyncHeavyDependencies(projectUuid, 0)
                    val rows = journalDao?.listJournalForProject(projectUuid).orEmpty()
                    for (row in rows) {
                        if (isHeavyDirectoryOrChild(row.relativePath, gitignoreBuildDistPatterns = setOf("dist", "build"))) {
                            row.safDocumentId?.let { runCatching { onDeleteSafDocument(it) } }
                            journalDao?.deleteJournalEntry(projectUuid, row.relativePath)
                        }
                    }
                }
            }
            return Result.success(HeavyEnableResult(status = HeavyEnableResultStatus.COMPLETED))
        }
    }

    private suspend fun markSyncedHeavyEntriesDetached(projectUuid: String) {
        val rows = journalDao?.listJournalForProject(projectUuid).orEmpty()
        val updated = ArrayList<SyncMerkleJournalEntity>()
        for (row in rows) {
            if (isHeavyDirectoryOrChild(row.relativePath, gitignoreBuildDistPatterns = setOf("dist", "build"))) {
                updated.add(
                    row.copy(policyStatus = JournalPolicyStatus.DETACHED_POLICY_EXCLUDED),
                )
            }
        }
        if (updated.isNotEmpty()) {
            updated.chunked(REANCHOR_BATCH_SIZE).forEach { batch ->
                journalDao?.upsertJournalEntries(batch)
            }
        }
    }

    companion object {
        const val HEAVY_CONFIRM_FILE_THRESHOLD = 2_500
        const val REANCHOR_BATCH_SIZE = 500

        /** JS/TS, Python (dirs only — never `.env*` files), Build/Cache dirs (`Section 2.4.1`). */
        val DEFAULT_HEAVY_SINGLE_DIRS: Set<String> = setOf(
            "node_modules",
            ".pnpm-store",
            ".parcel-cache",
            ".next",
            ".nuxt",
            ".svelte-kit",
            ".astro",
            ".turbo",
            ".vite",
            "venv",
            ".venv",
            "env",
            ".env_virtualenv",
            "__pycache__",
            ".pytest_cache",
            ".mypy_cache",
            ".ruff_cache",
            ".tox",
            ".nox",
            "site-packages",
            ".cache",
            ".gradle",
            "coverage",
            ".nyc_output",
        )

        val DEFAULT_HEAVY_MULTI_SEGMENT_PATHS: Set<String> = setOf(
            ".yarn/cache",
            ".yarn/unplugged",
            ".git/objects",
        )

        fun isAlwaysInternalEphemeral(relativePath: String, name: String): Boolean {
            if (name.startsWith(".openvibe-tmp-")) return true
            if (name.endsWith(".openvibe.swap")) return true
            if (name.contains(".external-conflict-")) return true
            if (relativePath.startsWith(".git/") && name.endsWith(".lock")) return true
            return false
        }

        fun isExcludedDirectory(
            relativePath: String,
            dirName: String,
            gitignoreBuildDistPatterns: Set<String> = emptySet(),
        ): Boolean {
            val normalizedRel = relativePath.trim('/').lowercase(Locale.ROOT)
            val normalizedName = dirName.lowercase(Locale.ROOT)
            if (normalizedName in DEFAULT_HEAVY_SINGLE_DIRS) return true
            if (normalizedRel in DEFAULT_HEAVY_MULTI_SEGMENT_PATHS ||
                DEFAULT_HEAVY_MULTI_SEGMENT_PATHS.any { normalizedRel.startsWith("$it/") }
            ) {
                return true
            }
            if ((normalizedName == "dist" || normalizedName == "build") && normalizedName in gitignoreBuildDistPatterns) {
                return true
            }
            return false
        }

        fun isHeavyDirectoryOrChild(
            relativePath: String,
            gitignoreBuildDistPatterns: Set<String> = emptySet(),
        ): Boolean {
            val parts = relativePath.trim('/').split('/').filter { it.isNotEmpty() }
            if (parts.isEmpty()) return false
            val prefix = StringBuilder()
            for (i in 0 until parts.size) {
                if (i > 0) prefix.append('/')
                prefix.append(parts[i])
                if (isExcludedDirectory(prefix.toString(), parts[i], gitignoreBuildDistPatterns)) {
                    return true
                }
            }
            return false
        }

        fun countInternalHeavyEntries(workspaceDir: File): Pair<Int, Long> {
            if (!workspaceDir.isDirectory) return 0 to 0L
            var files = 0
            var bytes = 0L
            fun walk(dir: File, relPrefix: String, insideHeavy: Boolean) {
                val children = dir.listFiles() ?: return
                for (c in children) {
                    if (Files.isSymbolicLink(c.toPath())) continue
                    val rel = if (relPrefix.isEmpty()) c.name else "$relPrefix/${c.name}"
                    if (c.isDirectory) {
                        val nextHeavy = insideHeavy || isExcludedDirectory(rel, c.name, setOf("dist", "build"))
                        walk(c, rel, nextHeavy)
                    } else if (c.isFile && insideHeavy) {
                        files++
                        bytes += c.length()
                    }
                }
            }
            walk(workspaceDir, "", false)
            return files to bytes
        }
    }
}
