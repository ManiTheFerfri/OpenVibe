package ai.opencode.app

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.dependencies.VoiceAvailability
import ai.opencode.core.haptics.AudioSessionHaptics
import ai.opencode.core.log.AppLog
import ai.opencode.core.scene.ActiveScene
import ai.opencode.devtools.DevTools
import ai.opencode.feature.media.AgentImageSizeCache
import ai.opencode.feature.media.DecodedImageCache
import ai.opencode.feature.session.AgentActivityLedger
import ai.opencode.feature.transcript.markdown.withMarkdownStream
import ai.opencode.server.EventBatcherHooks
import ai.opencode.server.retry.AppPhase
import ai.opencode.server.retry.AppPhases
import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Process
import java.io.File
import androidx.core.content.ContextCompat
import androidx.core.os.UserManagerCompat
import androidx.work.Configuration
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi
import ai.opencode.core.dependencies.dependency
import ai.opencode.devtools.DevToolsClient
import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.StorageRetentionPruner
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.thermal.ThermalMitigationRegistry
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.engine.runtime.EngineLifecycleRepository
import ai.openvibe.android.engine.service.EngineControlBridge
import ai.openvibe.android.thermal.ThermalMonitorRepository
import ai.openvibe.android.updater.PostUpdateMigrationOrchestrator
import ai.openvibe.android.updater.UpdateSignatureVerifier
import ai.openvibe.android.updater.UpdaterRuntimeConfig
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import ai.opencode.feature.settings.AppVersion
import ai.opencode.feature.system.liveactivity.DictationLiveActivityClient
import ai.opencode.feature.system.liveactivity.SessionLiveActivityClient
import ai.opencode.feature.system.liveactivity.VoiceLiveActivityClient
import ai.opencode.feature.voice.VoiceCallLogClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import android.util.Log

/**
 * Process entry. Installs the application context as the one process-wide override; no synchronous
 * disk reads beyond what the first frame needs.
 */
class OpenCodeApplication : Application(), Configuration.Provider {
    private val launchScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Some devices report a locked user while storage is readable (issuetracker.google.com/578572401).
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setInitializationExceptionHandler { error ->
                if (UserManagerCompat.isUserUnlocked(this)) throw error
                AppLog.app.error { "WorkManager skipped its start-up checks: user locked" }
            }
            .build()

    private var started = false
    private var unlockReceiver: BroadcastReceiver? = null

    override fun onCreate() {
        super.onCreate()
        // A WebView renderer can run this class in its isolated process, which has no storage.
        if (Process.isIsolated()) return
        if (UserManagerCompat.isUserUnlocked(this)) {
            startUp()
            return
        }
        // Started before the first unlock: the app's storage opens at unlock.
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                startUp()
            }
        }
        unlockReceiver = receiver
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(Intent.ACTION_USER_UNLOCKED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
                startUp()
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        if (UserManagerCompat.isUserUnlocked(this)) startUp()
    }

    @OptIn(ExperimentalFoundationApi::class)
    private fun startUp() {
        if (started) return
        started = true
        unlockReceiver?.let { rx ->
            runCatching { unregisterReceiver(rx) }
            unlockReceiver = null
        }
        // Compose Foundation 1.12.1 crashes on mouse presses after the last of multiple selectable texts.
        ComposeFoundationFlags.isMouseSelectionBetweenTextEnabled = false
        DependencyValues.installRoot {
            this[AppContext] = applicationContext
            this[UpdaterRuntimeConfig] = UpdaterRuntimeConfig(
                pinnedPublicKeyB64 = BuildConfig.OPENVIBE_UPDATE_PUBKEY_B64,
                repoSlug = BuildConfig.OPENVIBE_REPO_SLUG,
                installedVersionCode = BuildConfig.VERSION_CODE.toLong(),
                installedRootfsSchemaVersion = 2,
            )
            // The batcher prepares streaming Markdown and records every event into the agent activity ledger.
            val markdown = this[EventBatcherHooks].withMarkdownStream()
            this[EventBatcherHooks] = EventBatcherHooks(
                prepareMarkdown = markdown.prepareMarkdown,
                record = { event ->
                    markdown.record(event)
                    AgentActivityLedger.shared.record(event)
                },
            )
        }
        // Cold-start invariant: restore persisted workspace lock state synchronously (< 1 ms)
        // from active_lock.state before any UI composable or background worker starts.
        dependency(WorkspaceLockCoordinator)
        // Foreground/background phases for retries and reconnects, from the first activity start.
        AppPhases.install(this)
        // The app's windows, from the first activity: the one in use and the one a URL opens beside.
        ActiveScene.install(this)
        if (BuildConfig.DEBUG) AppLog.minimumPriority = Log.DEBUG
        DevTools.install()
        // Voice's admitted sends, log uploads, diagnostics sinks and screen hold (installed
        // before anything resolves their keys).
        AppDependencies.install(this)
        // Open in New Window (tablet multi-instance windows).
        SceneWindows.install()
        // The haptics diagnostics trace's `dictating=`/`call=`.
        AudioSessionHaptics.isCallActive = { SceneWindows.all.any { it.isResolved && it.store.state.hasLiveCall } }
        AudioSessionHaptics.isDictating = { SceneWindows.all.any { it.isResolved && it.store.state.home?.dictationActivity != null } }
        // Version, distribution, model, system.
        val device = dependency(DevToolsClient).device()
        AppLog.app.notice { "Launch: ${AppVersion.current.label}, ${device.distribution}, ${device.model}, ${device.system}" }
        // A call, a recording or a followed run never outlives its process: end any ongoing
        // notification a killed process left behind.
        val voiceEnabled = VoiceAvailability.liveValue
        val sessionActivity = dependency(SessionLiveActivityClient)
        launchScope.launch { sessionActivity.endAll() }
        val voiceCallLog = if (voiceEnabled) {
            val voiceActivity = dependency(VoiceLiveActivityClient)
            val dictationActivity = dependency(DictationLiveActivityClient)
            launchScope.launch { voiceActivity.endAll() }
            launchScope.launch { dictationActivity.endAll() }
            // A call log a previous process left in progress is saved as interrupted, off the main
            // thread. Resolved after AppDependencies so the recorder gets the installed uploader.
            dependency(VoiceCallLogClient).also { client ->
                launchScope.launch(Dispatchers.IO) { client.recoverInterrupted() }
            }
        } else {
            null
        }
        // Remembered image shapes are read off the main thread.
        AgentImageSizeCache.live.warm()
        // Run file-before-row retention cleanup off the main thread at startup.
        launchScope.launch(Dispatchers.IO) {
            runCatching {
                StorageRetentionPruner(
                    database = dependency(OpenVibeCoreDatabase),
                    filesDir = File(filesDir, "openvibe"),
                    clock = dependency(MonotonicClock),
                ).pruneAll()
            }.onFailure { err ->
                AppLog.app.error { "Startup retention prune failed: ${err.message ?: err.javaClass.simpleName}" }
            }
        }
        launchScope.launch {
            AppPhases.phases().collect { phase ->
                EngineControlBridge.isAppInForeground = (phase == AppPhase.Active)
                if (phase == AppPhase.Background && voiceCallLog != null) {
                    launch(Dispatchers.IO) { voiceCallLog.persistOpenCalls() }
                }
            }
        }
        val thermalMonitor = dependency(ThermalMonitorRepository)
        val decodedImages = dependency(DecodedImageCache)
        launchScope.launch {
            kotlinx.coroutines.flow.combine(
                AppPhases.phases(),
                EngineControlBridge.isForegroundServiceActive,
            ) { phase, serviceActive ->
                phase == AppPhase.Active || serviceActive
            }.collect { shouldMonitor ->
                if (shouldMonitor) {
                    thermalMonitor.start()
                } else {
                    thermalMonitor.stop()
                }
            }
        }
        launchScope.launch {
            ThermalMitigationRegistry.cacheTrimRequests.collect { seq ->
                if (seq > 0L) {
                    runCatching { decodedImages.trimMemory() }
                }
            }
        }
        val workspaceLocks = dependency(WorkspaceLockCoordinator)
        EngineControlBridge.lifecycleRepository = dependency(EngineLifecycleRepository)
        EngineControlBridge.postUpdateMigrationHandler = {
            PostUpdateMigrationOrchestrator(
                context = applicationContext,
                filesDir = File(filesDir, "openvibe"),
                updateStateDao = dependency(OpenVibeCoreDatabase).autonomousUpdateStateDao(),
                lockCoordinator = workspaceLocks,
                preferencesRepository = dependency(OpenVibePreferencesRepository),
                clock = dependency(MonotonicClock),
            ).reconcileOrRunMigrationInFgs()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!started || !ai.openvibe.android.app.OpenVibeEngineCoordinator.hasLiveInstance) return
        @Suppress("DEPRECATION")
        val shouldTrim = level >= TRIM_MEMORY_BACKGROUND || level == TRIM_MEMORY_RUNNING_LOW
        if (shouldTrim) {
            runCatching {
                val coordinator = dependency(ai.openvibe.android.app.OpenVibeEngineCoordinator)
                coordinator.trimInactiveWebViews(coordinator.activeChamberTargetId)
            }
        }
    }
}
