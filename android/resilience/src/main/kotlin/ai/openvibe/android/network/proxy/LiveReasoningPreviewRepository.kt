// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.network.proxy

import ai.opencode.core.dependencies.DependencyKey
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class LiveReasoningPreviewSnapshot(
    val turnUuid: String? = null,
    val stepIndex: Int = 0,
    val previewText: String = "",
    val lastEmittedElapsedMs: Long = 0L,
)

/**
 * Conflated `32 ms` UI-throttled streaming reasoning preview repository (`Section 3.1` & `M12`).
 * Reads occur strictly in leaf UI collectors without triggering full transcript list recompositions.
 */
class LiveReasoningPreviewRepository(
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val throttleIntervalMs: Long = REASONING_UI_THROTTLE_MS,
) {
    private val lock = Any()
    private val pendingText = StringBuilder()
    private var currentTurnUuid: String? = null
    private var currentStepIndex: Int = 0
    private var lastEmitElapsedMs: Long = 0L

    private val _preview = MutableStateFlow(LiveReasoningPreviewSnapshot())
    val preview: StateFlow<LiveReasoningPreviewSnapshot> = _preview.asStateFlow()

    val uiEmissionCount: Int
        get() = emissionCountInternal

    @Volatile
    private var emissionCountInternal: Int = 0

    fun appendReasoningDelta(
        turnUuid: String,
        stepIndex: Int,
        delta: String,
        forceFlush: Boolean = false,
    ): Boolean {
        if (delta.isEmpty() && !forceFlush) return false
        val now = clock.elapsedRealtime()
        synchronized(lock) {
            if (currentTurnUuid != turnUuid || currentStepIndex != stepIndex) {
                currentTurnUuid = turnUuid
                currentStepIndex = stepIndex
                pendingText.setLength(0)
                lastEmitElapsedMs = 0L
            }
            if (delta.length >= MAX_PREVIEW_CHARS) {
                pendingText.setLength(0)
                pendingText.append(delta, delta.length - MAX_PREVIEW_CHARS, delta.length)
            } else {
                pendingText.append(delta)
                if (pendingText.length > MAX_PREVIEW_CHARS) {
                    val trimCount = pendingText.length - MAX_PREVIEW_CHARS
                    pendingText.delete(0, trimCount)
                }
            }
            val elapsed = now - lastEmitElapsedMs
            if (!forceFlush && lastEmitElapsedMs > 0L && elapsed < throttleIntervalMs) {
                return false
            }
            lastEmitElapsedMs = now
            emissionCountInternal++
            _preview.value = LiveReasoningPreviewSnapshot(
                turnUuid = currentTurnUuid,
                stepIndex = currentStepIndex,
                previewText = pendingText.toString(),
                lastEmittedElapsedMs = now,
            )
            return true
        }
    }

    fun clear() {
        synchronized(lock) {
            pendingText.setLength(0)
            currentTurnUuid = null
            currentStepIndex = 0
            lastEmitElapsedMs = 0L
            _preview.value = LiveReasoningPreviewSnapshot()
        }
    }

    companion object Key : DependencyKey<LiveReasoningPreviewRepository> {
        override val liveValue: LiveReasoningPreviewRepository by lazy {
            LiveReasoningPreviewRepository()
        }

        const val REASONING_UI_THROTTLE_MS = 32L
        const val MAX_PREVIEW_CHARS = 4_000
    }
}
