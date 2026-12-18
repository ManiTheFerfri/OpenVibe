// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.bootstrap

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class RootfsPackageMeta(
    @SerialName("rootfs_schema_version")
    val rootfsSchemaVersion: Int,
    @SerialName("abi")
    val abi: String,
    @SerialName("opencode_bundled_version")
    val opencodeBundledVersion: String,
    @SerialName("node_bundled_version")
    val nodeBundledVersion: String,
    @SerialName("uncompressed_bytes")
    val uncompressedBytes: Long,
    @SerialName("inode_count")
    val inodeCount: Long,
    @SerialName("compressed_sha256_hex")
    val compressedSha256Hex: String,
    @SerialName("shim_count")
    val shimCount: Int,
    @SerialName("openchamber_bundled_version")
    val openchamberBundledVersion: String = "",
)

@Serializable
data class InstalledRootfsManifest(
    @SerialName("rootfs_schema_version")
    val rootfsSchemaVersion: Int,
    @SerialName("abi")
    val abi: String,
    @SerialName("opencode_bundled_version")
    val opencodeBundledVersion: String,
    @SerialName("node_bundled_version")
    val nodeBundledVersion: String,
    @SerialName("compressed_sha256_hex")
    val compressedSha256Hex: String,
    @SerialName("installed_at_epoch_ms")
    val installedAtEpochMs: Long,
    @SerialName("link2symlink_required")
    val link2symlinkRequired: Boolean,
    @SerialName("extracted_entries")
    val extractedEntries: Int,
    @SerialName("openchamber_bundled_version")
    val openchamberBundledVersion: String = "",
)

data class BootstrapProgress(
    val compressedBytesRead: Long,
    val totalCompressedBytes: Long,
    val extractedEntries: Int,
) {
    val fraction: Float
        get() = if (totalCompressedBytes <= 0L) 0f else (compressedBytesRead.toFloat() / totalCompressedBytes.toFloat()).coerceIn(0f, 1f)
}

enum class BootstrapFailureReason {
    INSUFFICIENT_STORAGE,
    CORRUPT_ARCHIVE_PATH_ESCAPE,
    ARCHIVE_DIGEST_MISMATCH,
    MIGRATION_JOURNAL_PRESENT,
    UNSUPPORTED_LEGACY_KERNEL,
    PROOT_SELF_TEST_FAILED,
    IO_FAILURE,
}

class BootstrapFailureException(
    val reason: BootstrapFailureReason,
    message: String,
    val missingBytes: Long = 0L,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

data class KernelSelfTestReport(
    val kernelRelease: String,
    val kernelMajor: Int,
    val kernelMinor: Int,
    val kernelPatch: Int,
    val prootNoSeccompCompat: Boolean,
    val hasHwcapCrc32: Boolean,
    val opencodeVersion: String,
    val nodeCheckPassed: Boolean,
)

sealed interface BootstrapUiState {
    data object Idle : BootstrapUiState
    data class Verifying(val message: String) : BootstrapUiState
    data class Extracting(val progress: BootstrapProgress) : BootstrapUiState
    data class Ready(
        val manifest: InstalledRootfsManifest,
        val selfTest: KernelSelfTestReport,
    ) : BootstrapUiState

    data class Failed(
        val reason: BootstrapFailureReason,
        val message: String,
        val missingBytes: Long = 0L,
        val allowRetry: Boolean = reason != BootstrapFailureReason.UNSUPPORTED_LEGACY_KERNEL,
        val allowResetRootfs: Boolean = reason != BootstrapFailureReason.UNSUPPORTED_LEGACY_KERNEL &&
            reason != BootstrapFailureReason.MIGRATION_JOURNAL_PRESENT,
    ) : BootstrapUiState
}
