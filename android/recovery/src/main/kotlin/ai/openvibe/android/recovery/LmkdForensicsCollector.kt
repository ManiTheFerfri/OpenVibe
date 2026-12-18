// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.recovery

import ai.openvibe.android.core.database.CrashExitSource
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ComponentCallbacks2
import android.content.Context
import android.system.OsConstants
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

enum class CrashCauseCategory {
    LMKD_LOW_MEMORY,
    PHANTOM_PROCESS_KILL,
    OEM_EXCESSIVE_KILL,
    ANR,
    USER_FORCE_STOP,
    ENGINE_EXIT_FAILURE,
    UNKNOWN,
}

data class ProcessExitSample(
    val reason: Int,
    val status: Int,
    val timestampMs: Long,
    val pid: Int,
    val pssKb: Long,
    val rssKb: Long,
    val description: String = "",
)

data class TrimMemoryObservation(
    val trimLevel: Int,
    val elapsedMs: Long,
    val epochMs: Long,
)

data class ExitForensicsReport(
    val category: CrashCauseCategory,
    val exitSource: CrashExitSource,
    val exitReasonCode: Int,
    val exitStatus: Int,
    val occurredAtEpochMs: Long,
    val pid: Int,
    val pssKb: Long,
    val rssKb: Long,
    val lastTrimMemoryLevel: Int,
    val description: String,
    val blocksAutoRestart: Boolean,
    val shouldWarnPhantomKiller: Boolean,
)

interface ProcessExitInfoProvider {
    fun getRecentExitReasons(maxCount: Int): List<ProcessExitSample>
    fun isLowMemoryKillReportSupported(): Boolean
    fun setProcessStateSummary(summary: ByteArray)
}

class AndroidProcessExitInfoProvider(
    private val context: Context,
) : ProcessExitInfoProvider {
    private val activityManager: ActivityManager?
        get() = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

    override fun getRecentExitReasons(maxCount: Int): List<ProcessExitSample> {
        val am = activityManager ?: return emptyList()
        return runCatching {
            am.getHistoricalProcessExitReasons(context.packageName, 0, maxCount).map { info ->
                ProcessExitSample(
                    reason = info.reason,
                    status = info.status,
                    timestampMs = info.timestamp,
                    pid = info.pid,
                    pssKb = info.pss,
                    rssKb = info.rss,
                    description = info.description.orEmpty(),
                )
            }
        }.getOrDefault(emptyList())
    }

    override fun isLowMemoryKillReportSupported(): Boolean =
        runCatching { ActivityManager.isLowMemoryKillReportSupported() }.getOrDefault(false)

    override fun setProcessStateSummary(summary: ByteArray) {
        val am = activityManager ?: return
        runCatching { am.setProcessStateSummary(summary) }
    }
}

/**
 * Collects API 33+ [ApplicationExitInfo] process kills, `onTrimMemory` pressure levels,
 * and host-alive child `SIGKILL` (`137`) phantom-killer kills (Section 5.2).
 */
class LmkdForensicsCollector(
    private val exitInfoProvider: ProcessExitInfoProvider,
    private val preferencesRepository: OpenVibePreferencesRepository,
    private val clock: MonotonicClock = SystemMonotonicClock(),
) {
    constructor(
        context: Context,
        preferencesRepository: OpenVibePreferencesRepository,
        clock: MonotonicClock = SystemMonotonicClock(),
    ) : this(
        exitInfoProvider = AndroidProcessExitInfoProvider(context),
        preferencesRepository = preferencesRepository,
        clock = clock,
    )

    private val queryMutex = Mutex()
    private val lastTrim = AtomicReference<TrimMemoryObservation?>(null)

    fun onMemoryTrimReceived(trimLevel: Int) {
        lastTrim.set(
            TrimMemoryObservation(
                trimLevel = trimLevel,
                elapsedMs = clock.elapsedRealtime(),
                epochMs = clock.currentTimeMillis(),
            ),
        )
    }

    fun updateProcessStateSummary(stepSummary: String) {
        val raw = stepSummary.toByteArray(Charsets.UTF_8)
        val bounded = if (raw.size <= MAX_STATE_SUMMARY_BYTES) raw else raw.copyOf(MAX_STATE_SUMMARY_BYTES)
        exitInfoProvider.setProcessStateSummary(bounded)
    }

    /** Returns the newest unseen [ExitForensicsReport] and advances the watermark timestamp. */
    suspend fun inspectLatestExitForensics(): ExitForensicsReport? = queryMutex.withLock {
        val lastWatermarkMs = preferencesRepository.current().lastProcessedExitInfoTimestampMs
        val recent = exitInfoProvider.getRecentExitReasons(maxCount = 5)
            .filter { it.timestampMs > lastWatermarkMs }
            .sortedByDescending { it.timestampMs }
        val newest = recent.firstOrNull() ?: return@withLock null
        preferencesRepository.setLastProcessedExitInfoTimestampMs(newest.timestampMs)
        classifyAppExit(newest)
    }

    /**
     * Classifies a dead child guest `PRoot` / `opencode` process observed while the Android host
     * process stayed alive (`SIGKILL` = status `137` -> phantom-process killer diagnostic).
     */
    fun classifyChildProcessKill(
        exitStatus: Int,
        pid: Int = 0,
        pssKb: Long = 0L,
        rssKb: Long = 0L,
    ): ExitForensicsReport {
        val trimLevel = recentTrimLevel(withinMs = TRIM_CORRELATION_WINDOW_MS)
        val isSigkill = exitStatus == SIGKILL_EXIT_STATUS || exitStatus == OsConstants.SIGKILL
        val category = when {
            isSigkill -> CrashCauseCategory.PHANTOM_PROCESS_KILL
            else -> CrashCauseCategory.ENGINE_EXIT_FAILURE
        }
        return ExitForensicsReport(
            category = category,
            exitSource = CrashExitSource.CHILD_SIGNAL,
            exitReasonCode = exitStatus,
            exitStatus = exitStatus,
            occurredAtEpochMs = clock.currentTimeMillis(),
            pid = pid,
            pssKb = pssKb,
            rssKb = rssKb,
            lastTrimMemoryLevel = trimLevel,
            description = if (isSigkill) {
                "Guest PRoot/opencode killed via SIGKILL (137) while host remained alive"
            } else {
                "Guest PRoot/opencode exited unexpectedly with status $exitStatus"
            },
            blocksAutoRestart = false,
            shouldWarnPhantomKiller = isSigkill,
        )
    }

    private fun classifyAppExit(sample: ProcessExitSample): ExitForensicsReport {
        val trimLevel = recentTrimLevel(withinMs = TRIM_CORRELATION_WINDOW_MS)
        val lowMemSupported = exitInfoProvider.isLowMemoryKillReportSupported()
        val sigkillSignal = sample.status == OsConstants.SIGKILL || sample.status == SIGKILL_EXIT_STATUS

        val category = when {
            sample.reason == ApplicationExitInfo.REASON_USER_REQUESTED ->
                CrashCauseCategory.USER_FORCE_STOP
            sample.reason == ApplicationExitInfo.REASON_LOW_MEMORY && lowMemSupported ->
                CrashCauseCategory.LMKD_LOW_MEMORY
            sample.reason == ApplicationExitInfo.REASON_LOW_MEMORY ->
                CrashCauseCategory.LMKD_LOW_MEMORY
            sample.reason == ApplicationExitInfo.REASON_SIGNALED &&
                sigkillSignal &&
                @Suppress("DEPRECATION")
                (trimLevel >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) ->
                CrashCauseCategory.LMKD_LOW_MEMORY
            sample.reason == ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE ||
                sample.reason == ApplicationExitInfo.REASON_OTHER ->
                CrashCauseCategory.OEM_EXCESSIVE_KILL
            sample.reason == ApplicationExitInfo.REASON_ANR ->
                CrashCauseCategory.ANR
            else -> CrashCauseCategory.UNKNOWN
        }

        return ExitForensicsReport(
            category = category,
            exitSource = CrashExitSource.APP_EXIT_INFO,
            exitReasonCode = sample.reason,
            exitStatus = sample.status,
            occurredAtEpochMs = sample.timestampMs,
            pid = sample.pid,
            pssKb = sample.pssKb,
            rssKb = sample.rssKb,
            lastTrimMemoryLevel = trimLevel,
            description = sample.description.ifBlank { "ApplicationExitInfo reason=${sample.reason} status=${sample.status}" },
            blocksAutoRestart = category == CrashCauseCategory.USER_FORCE_STOP,
            shouldWarnPhantomKiller = category == CrashCauseCategory.OEM_EXCESSIVE_KILL,
        )
    }

    private fun recentTrimLevel(withinMs: Long): Int {
        val obs = lastTrim.get() ?: return 0
        val age = clock.elapsedRealtime() - obs.elapsedMs
        return if (age in 0..withinMs) obs.trimLevel else 0
    }

    companion object {
        const val TRIM_CORRELATION_WINDOW_MS = 30_000L
        const val SIGKILL_EXIT_STATUS = 137
        private const val MAX_STATE_SUMMARY_BYTES = 128

        fun computeCauseSignatureSha256(
            category: CrashCauseCategory,
            toolName: String?,
            targetPaths: List<String>,
            stepIndex: Int,
        ): String {
            val normalizedTargets = targetPaths.map { it.replace('\\', '/').trim() }.sorted().joinToString(",")
            val material = "${category.name}|${toolName.orEmpty()}|$normalizedTargets|$stepIndex"
            val digest = MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
