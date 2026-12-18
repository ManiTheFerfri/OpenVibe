// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace.sync

import ai.openvibe.android.core.database.SyncMerkleJournalEntity
import java.io.File
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class ReconcileAction {
    NO_OP,
    PUSH_INTERNAL_TO_SAF,
    DELETE_ON_SAF,
    PULL_SAF_TO_INTERNAL,
    DELETE_INTERNAL,
    CONVERGENT_METADATA_UPDATE,
    DIVERGENT_CONFLICT_INTERNAL_BACKUP,
    PULL_SAF_TO_INTERNAL_RESTORED,
    CASE_COLLISION_CONFLICT,
}

data class ReconcileDecision(
    val relativePath: String,
    val caseFoldedPath: String,
    val action: ReconcileAction,
    val internalSha256: ByteArray?,
    val safSha256: ByteArray?,
    val conflictBackupRelativePath: String? = null,
)

/**
 * Pure 9-row three-way Merkle reconciler + Unicode NFC case-folding collision guard +
 * internal-only `.external-conflict-*` naming + inbound `#!` execute permission helper
 * (Section 2.6, 2.8.1).
 */
object ThreeWayMerkleReconciler {
    const val POSIX_MODE_FILE = 420 // 0644
    const val POSIX_MODE_EXEC = 493 // 0755

    fun normalizeCaseFoldedPath(relativePath: String): String =
        Normalizer.normalize(relativePath, Normalizer.Form.NFC).lowercase(Locale.ROOT)

    fun detectCaseCollisions(
        internalRelativePaths: Collection<String>,
        safBackingCaseSensitive: Boolean,
    ): Set<String> {
        if (safBackingCaseSensitive) return emptySet()
        val byFolded = HashMap<String, MutableList<String>>()
        for (rel in internalRelativePaths) {
            val folded = normalizeCaseFoldedPath(rel)
            byFolded.getOrPut(folded) { mutableListOf() }.add(rel)
        }
        val colliding = HashSet<String>()
        for (group in byFolded.values) {
            if (group.size > 1) {
                colliding.addAll(group)
            }
        }
        return colliding
    }

    fun decideRow(
        relativePath: String,
        baseline: SyncMerkleJournalEntity?,
        internalExists: Boolean,
        safExists: Boolean,
        detection: ChangeDetectionResult,
        isCaseCollision: Boolean,
        epochMs: Long,
    ): ReconcileDecision {
        val folded = normalizeCaseFoldedPath(relativePath)
        if (isCaseCollision) {
            return ReconcileDecision(
                relativePath = relativePath,
                caseFoldedPath = folded,
                action = ReconcileAction.CASE_COLLISION_CONFLICT,
                internalSha256 = detection.internalSha256,
                safSha256 = detection.safSha256,
            )
        }

        val action = when {
            baseline == null -> when {
                internalExists && !safExists -> ReconcileAction.PUSH_INTERNAL_TO_SAF
                !internalExists && safExists -> ReconcileAction.PULL_SAF_TO_INTERNAL
                internalExists && safExists -> {
                    val iSha = detection.internalSha256
                    val sSha = detection.safSha256
                    if (iSha != null && sSha != null && iSha.contentEquals(sSha)) {
                        ReconcileAction.CONVERGENT_METADATA_UPDATE
                    } else {
                        ReconcileAction.DIVERGENT_CONFLICT_INTERNAL_BACKUP
                    }
                }
                else -> ReconcileAction.NO_OP
            }

            // Rows 1..9 with existing baseline
            !internalExists && !safExists -> ReconcileAction.NO_OP // clean up journal
            internalExists && !safExists -> {
                if (detection.internalChanged) {
                    // Row 8: internal modify + SAF delete -> re-create on SAF
                    ReconcileAction.PUSH_INTERNAL_TO_SAF
                } else {
                    // Row 5: internal unchanged + SAF deleted -> delete internal
                    ReconcileAction.DELETE_INTERNAL
                }
            }
            !internalExists && safExists -> {
                if (detection.safChanged) {
                    // Row 9: internal delete + SAF modify -> restore internally as .external-restored.<ext>
                    ReconcileAction.PULL_SAF_TO_INTERNAL_RESTORED
                } else {
                    // Row 3: internal deleted + SAF unchanged -> delete SAF doc
                    ReconcileAction.DELETE_ON_SAF
                }
            }
            else -> {
                val iChanged = detection.internalChanged
                val sChanged = detection.safChanged
                when {
                    // Row 1: neither changed
                    !iChanged && !sChanged -> ReconcileAction.NO_OP
                    // Row 2: internal changed, SAF unchanged
                    iChanged && !sChanged -> ReconcileAction.PUSH_INTERNAL_TO_SAF
                    // Row 4: internal unchanged, SAF changed
                    !iChanged && sChanged -> ReconcileAction.PULL_SAF_TO_INTERNAL
                    // Row 6 & 7: both changed
                    else -> {
                        val iSha = detection.internalSha256
                        val sSha = detection.safSha256
                        if (iSha != null && sSha != null && iSha.contentEquals(sSha)) {
                            ReconcileAction.CONVERGENT_METADATA_UPDATE
                        } else {
                            ReconcileAction.DIVERGENT_CONFLICT_INTERNAL_BACKUP
                        }
                    }
                }
            }
        }

        val backupPath = when (action) {
            ReconcileAction.DIVERGENT_CONFLICT_INTERNAL_BACKUP -> formatConflictBackupPath(relativePath, epochMs)
            ReconcileAction.PULL_SAF_TO_INTERNAL_RESTORED -> formatRestoredPath(relativePath)
            else -> null
        }
        return ReconcileDecision(
            relativePath = relativePath,
            caseFoldedPath = folded,
            action = action,
            internalSha256 = detection.internalSha256,
            safSha256 = detection.safSha256,
            conflictBackupRelativePath = backupPath,
        )
    }

    fun resolveInboundPosixMode(
        existingFile: File?,
        fileName: String,
        contentBytes: ByteArray,
    ): Int {
        if (existingFile != null && existingFile.exists() && existingFile.canExecute()) {
            return POSIX_MODE_EXEC
        }
        val hasShebang = contentBytes.size >= 2 &&
            contentBytes[0] == '#'.code.toByte() &&
            contentBytes[1] == '!'.code.toByte()
        return if (hasShebang || fileName == "gradlew" || fileName == "mvnw") {
            POSIX_MODE_EXEC
        } else {
            POSIX_MODE_FILE
        }
    }

    fun formatConflictBackupPath(relativePath: String, epochMs: Long): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(epochMs))
        val dir = relativePath.substringBeforeLast('/', missingDelimiterValue = "")
        val name = relativePath.substringAfterLast('/')
        val dot = name.lastIndexOf('.')
        val tagged = if (dot > 0) {
            "${name.substring(0, dot)}.external-conflict-$stamp.${name.substring(dot + 1)}"
        } else {
            "$name.external-conflict-$stamp"
        }
        return if (dir.isEmpty()) tagged else "$dir/$tagged"
    }

    fun formatRestoredPath(relativePath: String): String {
        val dir = relativePath.substringBeforeLast('/', missingDelimiterValue = "")
        val name = relativePath.substringAfterLast('/')
        val dot = name.lastIndexOf('.')
        val tagged = if (dot > 0) {
            "${name.substring(0, dot)}.external-restored.${name.substring(dot + 1)}"
        } else {
            "$name.external-restored"
        }
        return if (dir.isEmpty()) tagged else "$dir/$tagged"
    }
}
