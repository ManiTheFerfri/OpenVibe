// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.service

import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.openvibe.android.engine.R
import ai.openvibe.android.engine.runtime.AgentTurnSubPhase
import ai.openvibe.android.engine.runtime.EngineLifecycleSnapshot
import ai.openvibe.android.engine.runtime.EngineRuntimeState
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages the `openvibe_live_telemetry_v1` & `openvibe_critical_alerts_v1` notification channels,
 * `VISIBILITY_PRIVATE` lock-screen redaction, 2-line `BigTextStyle`, native `SystemUI` chronometer,
 * `400 ms` trailing debounce (bypassed on `HALTING_TURN`), and per-turn `EXTRA_TURN_UUID` action
 * request codes (Section 1.7.2 & 1.9.1).
 */
class TelemetryNotificationController(
    private val context: Context,
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val contentTapIntentFactory: (Context, String?) -> PendingIntent = ::defaultContentTapIntent,
) {
    private val notificationManager: NotificationManager =
        context.getSystemService(NotificationManager::class.java)
    private val lastPostedElapsedMs = AtomicLong(0L)

    @Volatile
    private var lastPostedRuntimeState: EngineRuntimeState? = null

    @Volatile
    private var lastPostedSubPhase: AgentTurnSubPhase? = null

    fun ensureChannelsCreated() {
        val liveChannel = NotificationChannel(
            CHANNEL_LIVE_TELEMETRY,
            context.getString(R.string.openvibe_channel_live_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.openvibe_channel_live_desc)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        val alertsChannel = NotificationChannel(
            CHANNEL_CRITICAL_ALERTS,
            context.getString(R.string.openvibe_channel_alerts_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.openvibe_channel_alerts_desc)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        val agentAlertsChannel = NotificationChannel(
            CHANNEL_AGENT_ALERTS,
            context.getString(R.string.openvibe_channel_agent_alerts_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.openvibe_channel_agent_alerts_desc)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        notificationManager.createNotificationChannels(listOf(liveChannel, alertsChannel, agentAlertsChannel))
    }

    fun buildLiveNotification(
        snapshot: EngineLifecycleSnapshot,
        redactOnLockscreen: Boolean = true,
    ): Notification {
        ensureChannelsCreated()
        val presentation = EngineTelemetryMapper.formatPresentation(snapshot)
        val smallIcon = iconForState(snapshot.runtimeState)
        val isActiveChronometer = snapshot.runtimeState == EngineRuntimeState.EXECUTING_AGENT_TURN &&
            snapshot.turnStartedElapsedMs > 0L
        val elapsedSinceTurnStartMs = if (isActiveChronometer) {
            (clock.elapsedRealtime() - snapshot.turnStartedElapsedMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val chronometerBaseWallMs = System.currentTimeMillis() - elapsedSinceTurnStartMs

        val publicVersion = buildPublicRedactedNotification(
            smallIcon = smallIcon,
            isActiveChronometer = isActiveChronometer,
            chronometerBaseWallMs = chronometerBaseWallMs,
            turnUuid = snapshot.activeTurnUuid,
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_LIVE_TELEMETRY)
            .setSmallIcon(smallIcon)
            .setContentTitle(presentation.contentTitle)
            .setContentText(presentation.actionLine)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .setBigContentTitle(presentation.contentTitle)
                    .bigText("${presentation.actionLine}\n${presentation.statsLine}"),
            )
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setVisibility(if (redactOnLockscreen) NotificationCompat.VISIBILITY_PRIVATE else NotificationCompat.VISIBILITY_PUBLIC)
            .setPublicVersion(publicVersion)
            .setContentIntent(contentTapIntentFactory(context, snapshot.activeProjectUuid))
            .setUsesChronometer(isActiveChronometer)
            .setShowWhen(isActiveChronometer)
            .setWhen(chronometerBaseWallMs)

        snapshot.activeProjectDisplayName?.takeIf { it.isNotBlank() }?.let { projName ->
            builder.setSubText("Project: $projName")
        }

        // Swipe-dismiss re-post receiver on Android 14+ (re-posted at most once per turnUuid)
        snapshot.activeTurnUuid?.let { turnUuid ->
            val deleteIntent = Intent(context, NotificationDismissRestoreReceiver::class.java).apply {
                action = ACTION_NOTIFICATION_DISMISSED
                putExtra(EXTRA_TURN_UUID, turnUuid)
            }
            builder.setDeleteIntent(
                PendingIntent.getBroadcast(
                    context,
                    requestCodeFor(DISMISS_PENDING_INTENT_BASE_REQ_CODE, turnUuid),
                    deleteIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        }

        attachActionsForState(builder, snapshot)
        return builder.build()
    }

    fun postOrUpdateLiveNotification(
        snapshot: EngineLifecycleSnapshot,
        redactOnLockscreen: Boolean = true,
        forceImmediate: Boolean = false,
    ): Boolean {
        val now = clock.elapsedRealtime()
        val stateChanged = lastPostedRuntimeState != snapshot.runtimeState ||
            lastPostedSubPhase != snapshot.turnSubPhase
        val bypassDebounce = forceImmediate ||
            snapshot.runtimeState == EngineRuntimeState.HALTING_TURN ||
            stateChanged
        if (!bypassDebounce) {
            val prev = lastPostedElapsedMs.get()
            if (prev > 0L && (now - prev) < TELEMETRY_DEBOUNCE_MS) {
                return false
            }
        }
        val notification = buildLiveNotification(snapshot, redactOnLockscreen)
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        NotificationManagerCompat.from(context).notify(TELEMETRY_NOTIFICATION_ID, notification)
        lastPostedElapsedMs.set(now)
        lastPostedRuntimeState = snapshot.runtimeState
        lastPostedSubPhase = snapshot.turnSubPhase
        return true
    }

    fun postFgsStartBlockedNotification() {
        postCriticalAlert(
            notificationId = CRITICAL_ALERT_FGS_BLOCKED_ID,
            title = context.getString(R.string.openvibe_notif_fgs_blocked_title),
            body = context.getString(R.string.openvibe_notif_fgs_blocked_body),
            projectUuid = null,
        )
    }

    fun postMigrationFailedNotification(detail: String?) {
        val baseBody = context.getString(R.string.openvibe_notif_migration_failed_body)
        val body = if (detail.isNullOrBlank()) baseBody else "$baseBody\n${detail.take(160)}"
        postCriticalAlert(
            notificationId = CRITICAL_ALERT_MIGRATION_FAILED_ID,
            title = context.getString(R.string.openvibe_notif_migration_failed_title),
            body = body,
            projectUuid = null,
        )
    }

    fun postCriticalAlert(
        notificationId: Int,
        title: String,
        body: String,
        projectUuid: String?,
        silent: Boolean = false,
    ) {
        ensureChannelsCreated()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        val notif = NotificationCompat.Builder(context, CHANNEL_CRITICAL_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_openvibe_recovering)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setSilent(silent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(contentTapIntentFactory(context, projectUuid))
            .build()
        NotificationManagerCompat.from(context).notify(notificationId, notif)
    }

    private fun buildPublicRedactedNotification(
        smallIcon: Int,
        isActiveChronometer: Boolean,
        chronometerBaseWallMs: Long,
        turnUuid: String?,
    ): Notification {
        val builder = NotificationCompat.Builder(context, CHANNEL_LIVE_TELEMETRY)
            .setSmallIcon(smallIcon)
            .setContentTitle(context.getString(R.string.openvibe_notif_public_active))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setUsesChronometer(isActiveChronometer)
            .setShowWhen(isActiveChronometer)
            .setWhen(chronometerBaseWallMs)
        if (turnUuid != null) {
            builder.addAction(
                0,
                context.getString(R.string.openvibe_action_halt),
                createBroadcastActionPendingIntent(ACTION_HALT_AGENT, HALT_PENDING_INTENT_BASE_REQ_CODE, turnUuid),
            )
        }
        return builder.build()
    }

    private fun attachActionsForState(
        builder: NotificationCompat.Builder,
        snapshot: EngineLifecycleSnapshot,
    ) {
        val turnUuid = snapshot.activeTurnUuid ?: "idle"
        when (snapshot.runtimeState) {
            EngineRuntimeState.EXECUTING_AGENT_TURN -> {
                if (snapshot.turnSubPhase == AgentTurnSubPhase.AWAITING_TOOL_PERMISSION) {
                    builder.addAction(
                        0,
                        context.getString(R.string.openvibe_action_approve_once),
                        createBroadcastActionPendingIntent(ACTION_APPROVE_PERMISSION, APPROVE_PENDING_INTENT_BASE_REQ_CODE, turnUuid),
                    )
                    builder.addAction(
                        0,
                        context.getString(R.string.openvibe_action_reject),
                        createBroadcastActionPendingIntent(ACTION_REJECT_PERMISSION, REJECT_PENDING_INTENT_BASE_REQ_CODE, turnUuid),
                    )
                }
                builder.addAction(
                    0,
                    context.getString(R.string.openvibe_action_halt),
                    createBroadcastActionPendingIntent(ACTION_HALT_AGENT, HALT_PENDING_INTENT_BASE_REQ_CODE, turnUuid),
                )
            }
            EngineRuntimeState.FROZEN_NETWORK_WAIT -> {
                builder.addAction(
                    0,
                    context.getString(R.string.openvibe_action_retry_now),
                    createBroadcastActionPendingIntent(ACTION_RETRY_FROZEN_TURN, RETRY_PENDING_INTENT_BASE_REQ_CODE, turnUuid),
                )
                builder.addAction(
                    0,
                    context.getString(R.string.openvibe_action_abort_unlock),
                    createBroadcastActionPendingIntent(ACTION_ABORT_FROZEN_TURN, ABORT_PENDING_INTENT_BASE_REQ_CODE, turnUuid),
                )
            }
            EngineRuntimeState.READY_IDLE -> {
                builder.addAction(
                    0,
                    context.getString(R.string.openvibe_action_shutdown),
                    createBroadcastActionPendingIntent(ACTION_SHUTDOWN_ENGINE_IDLE, SHUTDOWN_PENDING_INTENT_BASE_REQ_CODE, "idle"),
                )
            }
            else -> Unit
        }
    }

    private fun createBroadcastActionPendingIntent(
        action: String,
        baseReqCode: Int,
        turnUuid: String,
    ): PendingIntent {
        val intent = Intent(context, EngineControlBroadcastReceiver::class.java).apply {
            this.action = action
            putExtra(EXTRA_TURN_UUID, turnUuid)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCodeFor(baseReqCode, turnUuid),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun iconForState(state: EngineRuntimeState): Int = when (state) {
        EngineRuntimeState.READY_IDLE,
        EngineRuntimeState.UNINITIALIZED,
        EngineRuntimeState.STOPPED -> R.drawable.ic_stat_openvibe_idle

        EngineRuntimeState.FROZEN_NETWORK_WAIT -> R.drawable.ic_stat_openvibe_paused_net

        EngineRuntimeState.CRASHED_RECOVERING,
        EngineRuntimeState.BOOTSTRAP_FAILED -> R.drawable.ic_stat_openvibe_recovering

        else -> R.drawable.ic_stat_openvibe_working
    }

    companion object {
        const val CHANNEL_LIVE_TELEMETRY = "openvibe_live_telemetry_v1"
        const val CHANNEL_CRITICAL_ALERTS = "openvibe_critical_alerts_v1"
        const val CHANNEL_AGENT_ALERTS = "openvibe_agent_alerts_v1"
        const val TELEMETRY_NOTIFICATION_ID = 409601
        const val CRITICAL_ALERT_FGS_BLOCKED_ID = 409650
        const val CRITICAL_ALERT_REBOOT_UNFINISHED_ID = 409651
        const val CRITICAL_ALERT_MIGRATION_FAILED_ID = 409652

        const val HALT_PENDING_INTENT_BASE_REQ_CODE = 409602
        const val RETRY_PENDING_INTENT_BASE_REQ_CODE = 419602
        const val ABORT_PENDING_INTENT_BASE_REQ_CODE = 429602
        const val APPROVE_PENDING_INTENT_BASE_REQ_CODE = 439602
        const val REJECT_PENDING_INTENT_BASE_REQ_CODE = 449602
        const val SHUTDOWN_PENDING_INTENT_BASE_REQ_CODE = 459602
        const val DISMISS_PENDING_INTENT_BASE_REQ_CODE = 469602

        const val ACTION_HALT_AGENT = "ai.openvibe.android.engine.ACTION_HALT_AGENT"
        const val ACTION_RETRY_FROZEN_TURN = "ai.openvibe.android.engine.ACTION_RETRY_FROZEN_TURN"
        const val ACTION_ABORT_FROZEN_TURN = "ai.openvibe.android.engine.ACTION_ABORT_FROZEN_TURN"
        const val ACTION_APPROVE_PERMISSION = "ai.openvibe.android.engine.ACTION_APPROVE_PERMISSION"
        const val ACTION_REJECT_PERMISSION = "ai.openvibe.android.engine.ACTION_REJECT_PERMISSION"
        const val ACTION_SHUTDOWN_ENGINE_IDLE = "ai.openvibe.android.engine.ACTION_SHUTDOWN_ENGINE_IDLE"
        const val ACTION_NOTIFICATION_DISMISSED = "ai.openvibe.android.engine.ACTION_NOTIFICATION_DISMISSED"

        const val EXTRA_TURN_UUID = "extra_turn_uuid"
        const val TELEMETRY_DEBOUNCE_MS = 400L

        fun requestCodeFor(baseReqCode: Int, turnUuid: String): Int =
            baseReqCode + (turnUuid.hashCode() and 0x7FFF)

        private fun defaultContentTapIntent(context: Context, projectUuid: String?): PendingIntent {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                if (!projectUuid.isNullOrBlank()) {
                    putExtra("openvibe_project_uuid", projectUuid)
                }
            } ?: Intent()
            return PendingIntent.getActivity(
                context,
                TELEMETRY_NOTIFICATION_ID,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }
}
