// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace.sync

import ai.openvibe.android.core.database.SyncMerkleJournalEntity
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import kotlin.math.abs

data class ChangeDetectionResult(
    val internalChanged: Boolean,
    val safChanged: Boolean,
    val internalSha256: ByteArray?,
    val safSha256: ByteArray?,
    val detectedLazySafProvider: Boolean = false,
)

/**
 * Two-tier change detector (`+/- 2 ms` internal tolerance, `2,000 ms` SAF tolerance,
 * automatic downgrade of lazy-mtime SAF providers to Tier-2 streaming `64 KiB` SHA-256, Section 2.6.1).
 */
object SafContentChangeTracker {
    const val INTERNAL_MTIME_TOLERANCE_MS = 2L
    const val SAF_MTIME_TOLERANCE_MS = 2_000L
    const val STREAM_BUFFER_BYTES = 64 * 1024

    fun detectChanges(
        baseline: SyncMerkleJournalEntity?,
        internalFile: File?,
        safNode: SafDocumentNode?,
        providerMtimeReliable: Boolean,
        safInputStreamOpener: (() -> InputStream)? = null,
    ): ChangeDetectionResult {
        val internalExists = internalFile != null && internalFile.exists()
        val safExists = safNode != null

        var internalSha: ByteArray? = null
        val internalChanged = when {
            baseline == null && internalExists -> true
            baseline != null && !internalExists -> true
            baseline != null && internalExists -> {
                val curSize = internalFile!!.length()
                val curMtime = internalFile.lastModified()
                val statMatch = curSize == baseline.internalSizeBytes &&
                    abs(curMtime - baseline.internalMtimeEpochMs) <= INTERNAL_MTIME_TOLERANCE_MS
                if (statMatch) {
                    false
                } else {
                    internalSha = sha256File(internalFile)
                    !internalSha.contentEquals(baseline.baselineSha256)
                }
            }
            else -> false
        }

        var safSha: ByteArray? = null
        var lazyProviderDetected = false
        val safChanged = when {
            baseline == null && safExists -> true
            baseline != null && !safExists -> true
            baseline != null && safExists -> {
                val curSafSize = safNode!!.sizeBytes
                val curSafMtime = safNode.lastModifiedEpochMs
                val zeroOrMissingMtime = curSafMtime <= 0L
                if (zeroOrMissingMtime) {
                    lazyProviderDetected = true
                }
                val canTrustTier1 = providerMtimeReliable && !zeroOrMissingMtime && baseline.safMtimeEpochMs != null
                val tier1Match = canTrustTier1 &&
                    curSafSize == baseline.safSizeBytes &&
                    abs(curSafMtime - (baseline.safMtimeEpochMs ?: 0L)) <= SAF_MTIME_TOLERANCE_MS
                if (tier1Match) {
                    false
                } else if (safInputStreamOpener != null) {
                    safSha = safInputStreamOpener().use(::sha256Stream)
                    !safSha.contentEquals(baseline.baselineSha256)
                } else {
                    !tier1Match
                }
            }
            else -> false
        }

        if (internalChanged && internalSha == null && internalExists) {
            internalSha = sha256File(internalFile!!)
        }
        if (safChanged && safSha == null && safExists && safInputStreamOpener != null) {
            safSha = safInputStreamOpener().use(::sha256Stream)
        }

        return ChangeDetectionResult(
            internalChanged = internalChanged,
            safChanged = safChanged,
            internalSha256 = internalSha,
            safSha256 = safSha,
            detectedLazySafProvider = lazyProviderDetected,
        )
    }

    fun sha256File(file: File): ByteArray = file.inputStream().use(::sha256Stream)

    fun sha256Stream(input: InputStream): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return md.digest()
    }
}
