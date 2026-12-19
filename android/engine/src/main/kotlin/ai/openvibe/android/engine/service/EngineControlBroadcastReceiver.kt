// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.service

import ai.openvibe.android.engine.runtime.EngineLifecycleRepository
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

interface EngineControlCommandHandler {
    fun onHaltAgent(turnUuid: String?)
    fun onRetryFrozenTurn(turnUuid: String?)
    fun onAbortFrozenTurn(turnUuid: String?)
    fun onApprovePermission(turnUuid: String?)
    fun onRejectPermission(turnUuid: String?)
    fun onShutdownEngineIdle()
}

object EngineControlBridge {
    const val ACTION_RUN_POST_UPDATE_MIGRATION: String = "ai.openvibe.android.action.RUN_POST_UPDATE_MIGRATION"

    @Volatile
    var lifecycleRepository: EngineLifecycleRepository? = null

    @Volatile
    var commandHandler: EngineControlCommandHandler? = null

    @Volatile
    var postUpdateMigrationHandler: (suspend () -> Unit)? = null

    @Volatile
    var isAppInForeground: Boolean = true

    @Volatile
    var isTurnActiveProvider: (() -> Boolean)? = null

    private val _isForegroundServiceActive = MutableStateFlow(false)
    val isForegroundServiceActive: StateFlow<Boolean> = _isForegroundServiceActive.asStateFlow()

    fun setForegroundServiceActive(active: Boolean) {
        _isForegroundServiceActive.value = active
    }

    @Volatile
    var ignoredStaleIntentsCount: Int = 0
        internal set

    @Volatile
    var lastHandledAction: String? = null
        internal set

    fun resetForTest() {
        ignoredStaleIntentsCount = 0
        lastHandledAction = null
        postUpdateMigrationHandler = null
        isTurnActiveProvider = null
        isAppInForeground = true
        _isForegroundServiceActive.value = false
    }
}

/**
 * Receives notification action intents (`Stop / Halt`, `Retry Now`, `Abort & Unlock`,
 * `Approve Once`, `Reject`, `Shut Down Engine`) and drops stale-turn broadcasts (Section 1.7.3).
 */
class EngineControlBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val extraTurnUuid = intent.getStringExtra(TelemetryNotificationController.EXTRA_TURN_UUID)
        val activeTurnUuid = EngineControlBridge.lifecycleRepository?.snapshot?.value?.activeTurnUuid

        val turnScoped = action != TelemetryNotificationController.ACTION_SHUTDOWN_ENGINE_IDLE
        if (turnScoped && (activeTurnUuid == null || extraTurnUuid != activeTurnUuid)) {
            EngineControlBridge.ignoredStaleIntentsCount++
            return
        }

        EngineControlBridge.lastHandledAction = action
        val handler = EngineControlBridge.commandHandler
        if (handler != null) {
            when (action) {
                TelemetryNotificationController.ACTION_HALT_AGENT -> handler.onHaltAgent(extraTurnUuid)
                TelemetryNotificationController.ACTION_RETRY_FROZEN_TURN -> handler.onRetryFrozenTurn(extraTurnUuid)
                TelemetryNotificationController.ACTION_ABORT_FROZEN_TURN -> handler.onAbortFrozenTurn(extraTurnUuid)
                TelemetryNotificationController.ACTION_APPROVE_PERMISSION -> handler.onApprovePermission(extraTurnUuid)
                TelemetryNotificationController.ACTION_REJECT_PERMISSION -> handler.onRejectPermission(extraTurnUuid)
                TelemetryNotificationController.ACTION_SHUTDOWN_ENGINE_IDLE -> handler.onShutdownEngineIdle()
            }
            return
        }

        if (action == TelemetryNotificationController.ACTION_HALT_AGENT) {
            val repo = EngineControlBridge.lifecycleRepository ?: return
            val pending = goAsync()
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try {
                    repo.haltActiveTurn(requestedTurnUuid = extraTurnUuid)
                } finally {
                    pending.finish()
                }
            }
        } else if (action == TelemetryNotificationController.ACTION_SHUTDOWN_ENGINE_IDLE) {
            runCatching { context.stopService(Intent(context, EngineForegroundService::class.java)) }
        }
    }
}
