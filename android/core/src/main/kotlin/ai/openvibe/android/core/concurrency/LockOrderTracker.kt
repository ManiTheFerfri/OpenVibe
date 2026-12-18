// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.concurrency

import ai.opencode.core.BuildConfig
import ai.opencode.core.dependencies.DependencyValues
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Six-level global lock-ordering hierarchy (Section 13.1).
 * Valid acquisition order is strictly increasing rank (`0 -> 1 -> 2 -> 3 -> 4 -> 5`).
 */
enum class LockLevel(val rank: Int) {
    LEVEL_0_LIFECYCLE_ORCHESTRATION_GATE(0),
    LEVEL_1_ORCHESTRATOR_MUTEX(1),
    LEVEL_2_DAEMON_BOOTSTRAP(2),
    LEVEL_3_WORKSPACE_LOCK(3),
    LEVEL_4_SERIAL_IO_LANE(4),
    LEVEL_5_LEAF_STORE(5),
}

class LockHierarchyViolationException(message: String) : IllegalStateException(message)

class HeldLockLevelsElement(
    val heldLevels: List<LockLevel>,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<HeldLockLevelsElement>
}

object LockOrderTracker {
    @PublishedApi
    internal val isEnforcementEnabled: Boolean
        get() = BuildConfig.DEBUG || DependencyValues.isProcessTesting

    /**
     * Verifies that acquiring [level] does not violate the caller's held lock levels.
     * Throws [LockHierarchyViolationException] if any currently held level has `rank >= level.rank`.
     */
    fun checkAcquisition(
        level: LockLevel,
        context: CoroutineContext,
        label: String = level.name,
    ): List<LockLevel> {
        val current = context[HeldLockLevelsElement]?.heldLevels.orEmpty()
        val offending = current.lastOrNull { it.rank >= level.rank }
        if (offending != null) {
            throw LockHierarchyViolationException(
                "Lock hierarchy violation: attempted to acquire $label (${level.name}, rank=${level.rank}) " +
                    "while holding ${offending.name} (rank=${offending.rank}); held=$current",
            )
        }
        return current + level
    }

    /**
     * Acquires [mutex] at [level], tracking the held hierarchy in the coroutine context in
     * debug/test builds and acting as a zero-overhead passthrough in release builds.
     */
    suspend inline fun <T> withOrderedLock(
        level: LockLevel,
        mutex: Mutex,
        label: String = level.name,
        crossinline block: suspend () -> T,
    ): T {
        if (!isEnforcementEnabled) {
            return mutex.withLock { block() }
        }
        val nextLevels = checkAcquisition(level, coroutineContext, label)
        return kotlinx.coroutines.withContext(HeldLockLevelsElement(nextLevels)) {
            mutex.withLock { block() }
        }
    }
}
