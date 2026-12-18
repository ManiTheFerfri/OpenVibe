// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace.lock

import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import java.io.IOException

data class DirtyTabBufferWrite(
    val relativePath: String,
    val writer: () -> Unit,
)

class PreTurnFlushFailedException(
    val blockingRelativePath: String,
    val timedOut: Boolean,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

fun interface DirtyTabFlushSource {
    fun dirtyTabsForProject(projectUuid: String): List<DirtyTabBufferWrite>
}

/**
 * Enforces the `500 ms` pre-turn dirty editor flush gate (Section 2.7 & `M09`, `TC-17`).
 * Any timeout breach or `IOException` immediately aborts turn initiation and names the exact
 * blocking `relativePath` while preserving unsaved editor buffers intact.
 */
class EditorBufferPreTurnGate(
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val flushSource: DirtyTabFlushSource = DirtyTabFlushSource { emptyList() },
) {
    fun flushRegisteredDirtyBuffers(
        projectUuid: String,
        deadlineMs: Long = PRE_TURN_FLUSH_DEADLINE_MS,
    ): Result<Int> = flushAllDirtyTabsWithinDeadline(
        dirtyTabs = flushSource.dirtyTabsForProject(projectUuid),
        deadlineMs = deadlineMs,
    )

    fun flushAllDirtyTabsWithinDeadline(
        dirtyTabs: List<DirtyTabBufferWrite>,
        deadlineMs: Long = PRE_TURN_FLUSH_DEADLINE_MS,
    ): Result<Int> = runCatching {
        val startedAt = clock.elapsedRealtime()
        var flushed = 0
        for (tab in dirtyTabs) {
            val elapsedBefore = clock.elapsedRealtime() - startedAt
            if (elapsedBefore > deadlineMs) {
                throw PreTurnFlushFailedException(
                    blockingRelativePath = tab.relativePath,
                    timedOut = true,
                    message = "Pre-turn buffer flush exceeded ${deadlineMs}ms deadline before saving '${tab.relativePath}' (${elapsedBefore}ms elapsed)",
                )
            }
            try {
                tab.writer()
            } catch (io: Exception) {
                throw PreTurnFlushFailedException(
                    blockingRelativePath = tab.relativePath,
                    timedOut = false,
                    message = "Failed flushing '${tab.relativePath}': ${io.message ?: io.javaClass.simpleName}",
                    cause = io,
                )
            }
            val elapsedAfter = clock.elapsedRealtime() - startedAt
            if (elapsedAfter > deadlineMs) {
                throw PreTurnFlushFailedException(
                    blockingRelativePath = tab.relativePath,
                    timedOut = true,
                    message = "Pre-turn buffer flush exceeded ${deadlineMs}ms deadline while saving '${tab.relativePath}' (${elapsedAfter}ms elapsed)",
                )
            }
            flushed++
        }
        flushed
    }

    companion object {
        const val PRE_TURN_FLUSH_DEADLINE_MS = 500L
    }
}
