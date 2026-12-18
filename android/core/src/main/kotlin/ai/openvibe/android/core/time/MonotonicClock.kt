// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.time

import ai.opencode.core.dependencies.DependencyKey
import android.os.SystemClock
import java.io.File
import java.util.UUID

/**
 * Boot-scoped monotonic timing and persisted epoch clock (`Invariant 2`).
 * All in-memory timeouts, backoff deadlines, and chronometer offsets MUST use [elapsedRealtime].
 */
interface MonotonicClock {
    fun elapsedRealtime(): Long
    fun currentTimeMillis(): Long
    fun bootId(): String

    companion object Key : DependencyKey<MonotonicClock> {
        override val liveValue: MonotonicClock by lazy { SystemMonotonicClock() }
        override val testValue: MonotonicClock get() = SystemMonotonicClock()
    }
}

class SystemMonotonicClock : MonotonicClock {
    private val cachedBootId: String by lazy {
        runCatching {
            File("/proc/sys/kernel/random/boot_id").readText().trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: fallbackBootId
    }

    override fun elapsedRealtime(): Long = SystemClock.elapsedRealtime()

    override fun currentTimeMillis(): Long = System.currentTimeMillis()

    override fun bootId(): String = cachedBootId

    private companion object {
        private val fallbackBootId: String = UUID.randomUUID().toString()
    }
}

/** Deterministic clock for unit and fault-injection tests. */
class TestMonotonicClock(
    var elapsedMs: Long = 1_000L,
    var epochMs: Long = 1_765_900_000_000L,
    var bootIdValue: String = "00000000-0000-4000-8000-000000000001",
) : MonotonicClock {
    override fun elapsedRealtime(): Long = elapsedMs
    override fun currentTimeMillis(): Long = epochMs
    override fun bootId(): String = bootIdValue

    fun advanceBy(millis: Long) {
        elapsedMs += millis
        epochMs += millis
    }
}
