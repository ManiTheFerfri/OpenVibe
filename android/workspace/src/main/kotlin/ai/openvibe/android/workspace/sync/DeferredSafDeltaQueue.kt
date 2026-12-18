// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace.sync

import ai.openvibe.android.core.database.DeferredSafDeltaEntity
import ai.openvibe.android.core.database.SafDeltaEventKind
import ai.openvibe.android.core.database.SyncJournalAndCacheDao
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import java.util.concurrent.atomic.AtomicLong

/**
 * Queues external SAF changes observed while `LOCKED_AGENT_EXCLUSIVE` is held using
 * monotonic `event_seq` ordering (Invariant 5 & `M11`).
 */
class DeferredSafDeltaQueue(
    private val journalDao: SyncJournalAndCacheDao,
    private val clock: MonotonicClock = SystemMonotonicClock(),
) {
    private val sequence = AtomicLong(0L)

    suspend fun enqueueDelta(
        projectUuid: String,
        relativePath: String,
        observedUriString: String,
        eventKind: SafDeltaEventKind,
        latestSafSha256: ByteArray? = null,
    ): Long {
        val existingMax = journalDao.listDeferredDeltas(projectUuid).maxOfOrNull { it.eventSeq } ?: 0L
        val nextSeq = sequence.updateAndGet { cur -> maxOf(cur, existingMax) + 1L }
        return journalDao.upsertDeferredDelta(
            DeferredSafDeltaEntity(
                projectUuid = projectUuid,
                relativePath = relativePath,
                observedUriString = observedUriString,
                eventKind = eventKind,
                eventSeq = nextSeq,
                latestSafSha256Nullable = latestSafSha256,
                detectedEpochMs = clock.currentTimeMillis(),
            ),
        )
    }

    suspend fun peekAll(projectUuid: String): List<DeferredSafDeltaEntity> =
        journalDao.listDeferredDeltas(projectUuid)

    suspend fun drainAll(projectUuid: String): List<DeferredSafDeltaEntity> {
        val rows = journalDao.listDeferredDeltas(projectUuid)
        if (rows.isNotEmpty()) {
            journalDao.deleteDeferredDeltas(rows.map { it.deltaId })
        }
        return rows
    }
}
