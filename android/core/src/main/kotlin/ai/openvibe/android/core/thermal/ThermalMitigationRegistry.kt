// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.thermal

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Actionable self-mitigation directives emitted by Zone-1 thermal monitoring (`M14`, Section 6.3)
 * and observed across `:workspace` (`SafBidirectionalSyncEngine`), `:engine`
 * (`ProotCommandSpecificationBuilder`), `:feature:media` terminal FPS throttling, and UI caches.
 */
data class ThermalMitigationDirectives(
    val pauseBackgroundInboundSafSync: Boolean = false,
    val trimUiImageAndDiffCaches: Boolean = false,
    val guestEnvOverrides: Map<String, String> = emptyMap(),
    val throttleTerminalFps: Int = DEFAULT_TERMINAL_FPS,
) {
    companion object {
        const val DEFAULT_TERMINAL_FPS: Int = 60
        const val CRITICAL_TERMINAL_FPS: Int = 15
        const val ENV_MAX_TEST_WORKERS: String = "OPENVIBE_MAX_TEST_WORKERS"

        val NOMINAL: ThermalMitigationDirectives = ThermalMitigationDirectives()

        val CRITICAL: ThermalMitigationDirectives = ThermalMitigationDirectives(
            pauseBackgroundInboundSafSync = true,
            trimUiImageAndDiffCaches = true,
            guestEnvOverrides = mapOf(ENV_MAX_TEST_WORKERS to "1"),
            throttleTerminalFps = CRITICAL_TERMINAL_FPS,
        )
    }
}

/**
 * Process-wide observable thermal mitigation bridge in `:core` so `:workspace` and `:engine`
 * observe `ThermalMonitorRepository` directives without creating circular Gradle dependencies.
 */
object ThermalMitigationRegistry {
    private val _directives = MutableStateFlow(ThermalMitigationDirectives.NOMINAL)
    val directives: StateFlow<ThermalMitigationDirectives> = _directives.asStateFlow()

    private val _cacheTrimRequests = MutableStateFlow(0L)
    val cacheTrimRequests: StateFlow<Long> = _cacheTrimRequests.asStateFlow()

    fun update(directives: ThermalMitigationDirectives) {
        _directives.value = directives
    }

    fun requestCacheTrim() {
        _cacheTrimRequests.value = _cacheTrimRequests.value + 1L
    }

    fun reset() {
        _directives.value = ThermalMitigationDirectives.NOMINAL
        _cacheTrimRequests.value = 0L
    }
}
