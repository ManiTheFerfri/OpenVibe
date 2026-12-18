// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.bootstrap

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

class EngineBootstrapController(
    private val extractor: AssetRootfsVerifyAndExtractor,
    private val selfTester: ProotSeccompSelfTester,
) {
    private val controllerMutex = Mutex()
    private val _state = MutableStateFlow<BootstrapUiState>(BootstrapUiState.Idle)
    val state: StateFlow<BootstrapUiState> = _state.asStateFlow()

    suspend fun ensureReady(): Result<BootstrapUiState.Ready> = controllerMutex.withLock {
        ensureReadyLocked()
    }

    private suspend fun ensureReadyLocked(): Result<BootstrapUiState.Ready> {
        _state.value = BootstrapUiState.Verifying("Checking bundled guest runtime...")
        val manifestResult = extractor.verifyOrExtractIfNeeded { progress ->
            _state.value = BootstrapUiState.Extracting(progress)
        }
        val manifest = manifestResult.getOrElse { error ->
            val failure = (error as? BootstrapFailureException)
                ?: BootstrapFailureException(
                    BootstrapFailureReason.IO_FAILURE,
                    error.message ?: "Unknown rootfs extraction error",
                    cause = error,
                )
            _state.value = BootstrapUiState.Failed(
                reason = failure.reason,
                message = failure.message ?: failure.reason.name,
                missingBytes = failure.missingBytes,
            )
            return Result.failure(failure)
        }

        _state.value = BootstrapUiState.Verifying("Verifying kernel & guest runtimes...")
        val selfTestResult = selfTester.verifyKernelAndGuestRuntimes(
            rootfsDir = extractor.rootfsDir,
            expectedOpencodeVersion = manifest.opencodeBundledVersion,
            rootfsSha256Hex = manifest.compressedSha256Hex,
            onStageProgress = { stageLabel ->
                _state.value = BootstrapUiState.Verifying(stageLabel)
            },
        )
        val selfTest = selfTestResult.getOrElse { error ->
            val failure = (error as? BootstrapFailureException)
                ?: BootstrapFailureException(
                    BootstrapFailureReason.PROOT_SELF_TEST_FAILED,
                    error.message ?: "Unknown kernel self-test error",
                    cause = error,
                )
            _state.value = BootstrapUiState.Failed(
                reason = failure.reason,
                message = failure.message ?: failure.reason.name,
                missingBytes = failure.missingBytes,
            )
            return Result.failure(failure)
        }

        val ready = BootstrapUiState.Ready(manifest = manifest, selfTest = selfTest)
        _state.value = ready
        return Result.success(ready)
    }

    suspend fun retryBootstrap(): Result<BootstrapUiState.Ready> = controllerMutex.withLock {
        val current = _state.value
        if (current is BootstrapUiState.Failed && !current.allowRetry) {
            return Result.failure(
                BootstrapFailureException(
                    current.reason,
                    "Retry disabled for non-recoverable failure: ${current.message}",
                ),
            )
        }
        ensureReadyLocked()
    }

    /**
     * Preserves `<filesDir>/workspace/` and `<filesDir>/security/` while wiping corrupt rootfs/staging,
     * then re-extracts and re-runs kernel/runtime self-tests cleanly.
     */
    suspend fun resetAndReextractRootfs(): Result<BootstrapUiState.Ready> = controllerMutex.withLock {
        val current = _state.value
        if (current is BootstrapUiState.Failed && !current.allowResetRootfs) {
            return Result.failure(
                BootstrapFailureException(
                    current.reason,
                    "Reset disabled for failure reason ${current.reason}: ${current.message}",
                ),
            )
        }
        // Only remove rootfs + staging; never touch workspace/ or security/
        File(extractor.rootfsDir.parentFile, "rootfs_staging").deleteRecursively()
        extractor.rootfsDir.deleteRecursively()
        ensureReadyLocked()
    }
}
