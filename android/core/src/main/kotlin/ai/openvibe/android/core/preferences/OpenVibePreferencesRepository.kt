// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.preferences

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import android.app.ActivityManager
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Authoritative 7-profile API routing selector (Section 3.7 & Section 8.3.1). */
enum class ApiProfile(val prefValue: String) {
    ZEN_FREE_TIER("ZEN_FREE_TIER"),
    ZEN_PRO_BYOK("ZEN_PRO_BYOK"),
    ANTHROPIC_BYOK("ANTHROPIC_BYOK"),
    OPENAI_BYOK("OPENAI_BYOK"),
    GEMINI_BYOK("GEMINI_BYOK"),
    OPENROUTER_BYOK("OPENROUTER_BYOK"),
    CUSTOM_OPENAI_BYOK("CUSTOM_OPENAI_BYOK");

    companion object {
        fun fromPref(value: String?): ApiProfile =
            entries.firstOrNull { it.prefValue == value } ?: ZEN_FREE_TIER
    }
}

enum class ReleaseChannel(val wireValue: String) {
    STABLE("stable"),
    BETA("beta"),
    NIGHTLY("nightly");

    companion object {
        fun fromWire(value: String?): ReleaseChannel =
            entries.firstOrNull { it.wireValue == value } ?: STABLE
    }
}

data class OpenVibePreferences(
    val apiProfile: ApiProfile = ApiProfile.ZEN_FREE_TIER,
    val activeModelId: String = "",
    val enableExperimentalLspHighRam: Boolean = false,
    val byokCustomBaseUrl: String? = null,
    val allowLanCustomByok: Boolean = false,
    val updaterReleaseChannel: ReleaseChannel = ReleaseChannel.STABLE,
    val updaterAutoDownloadWifi: Boolean = true,
    val lockscreenRedactedNotifications: Boolean = true,
    val prootDisableSeccompCompat: Boolean = false,
    val seccompTestedBuildFingerprint: String = "",
    val lastProcessedExitInfoTimestampMs: Long = 0L,
    val activeProjectUuid: String? = null,
    val editorFontSizeSp: Float = 13.5f,
    val editorAutoSaveIdle: Boolean = true,
    val oemAutostartAcknowledged: Boolean = false,
    val verifiedRootfsSha256Hex: String = "",
    val autoOpenOpenChamber: Boolean = true,
    val keepScreenAwake: Boolean = false,
    val activeWorkspaceHostPath: String = OpenVibePreferencesRepository.DEFAULT_PHONE_WORKSPACE_PATH,
    val recentWorkspacePathsJson: String = "[]",
    val activeChamberTargetId: String = "local",
    val enableOtherProviders: Boolean = false,
    val showPaidZenModels: Boolean = false,
    val zenModelVisibilityPending: Boolean = true,
    val zenHiddenBaselineHash: String? = null,
)

/**
 * Preferences DataStore repository stored at `<filesDir>/datastore/openvibe_preferences.preferences_pb`
 * (Section 8.3.1).
 */
class OpenVibePreferencesRepository(
    private val dataStore: DataStore<Preferences>,
    private val totalRamBytesProvider: () -> Long,
) {
    constructor(context: Context, file: File = File(File(context.filesDir, "datastore"), DATASTORE_FILENAME)) : this(
        dataStore = sharedDataStoreFor(file),
        totalRamBytesProvider = {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            memInfo.totalMem
        },
    )

    private val totalPhysicalRamBytes: Long by lazy { totalRamBytesProvider() }

    val isHighRamDevice: Boolean
        get() = totalPhysicalRamBytes > EIGHT_GIB_BYTES

    val preferences: Flow<OpenVibePreferences> = dataStore.data.map { prefs ->
        val rawExperimentalLsp = prefs[KEY_ENABLE_EXPERIMENTAL_LSP_HIGH_RAM] ?: false
        val showPaidZenModels = prefs[KEY_SHOW_PAID_ZEN_MODELS] ?: false
        OpenVibePreferences(
            apiProfile = ApiProfile.fromPref(prefs[KEY_API_PROFILE]),
            activeModelId = prefs[KEY_ACTIVE_MODEL_ID] ?: "",
            enableExperimentalLspHighRam = rawExperimentalLsp && isHighRamDevice,
            byokCustomBaseUrl = prefs[KEY_BYOK_CUSTOM_BASE_URL],
            allowLanCustomByok = prefs[KEY_ALLOW_LAN_CUSTOM_BYOK] ?: false,
            updaterReleaseChannel = ReleaseChannel.fromWire(prefs[KEY_UPDATER_RELEASE_CHANNEL]),
            updaterAutoDownloadWifi = prefs[KEY_UPDATER_AUTO_DOWNLOAD_WIFI] ?: true,
            lockscreenRedactedNotifications = prefs[KEY_LOCKSCREEN_REDACTED_NOTIFICATIONS] ?: true,
            prootDisableSeccompCompat = prefs[KEY_PROOT_DISABLE_SECCOMP_COMPAT] ?: false,
            seccompTestedBuildFingerprint = prefs[KEY_SECCOMP_TESTED_BUILD_FINGERPRINT] ?: "",
            lastProcessedExitInfoTimestampMs = prefs[KEY_LAST_PROCESSED_EXIT_INFO_TS_MS] ?: 0L,
            activeProjectUuid = prefs[KEY_ACTIVE_PROJECT_UUID],
            editorFontSizeSp = (prefs[KEY_EDITOR_FONT_SIZE_SP] ?: 13.5f).coerceIn(10.0f, 22.0f),
            editorAutoSaveIdle = prefs[KEY_EDITOR_AUTO_SAVE_IDLE] ?: true,
            oemAutostartAcknowledged = prefs[KEY_OEM_AUTOSTART_ACKNOWLEDGED] ?: false,
            verifiedRootfsSha256Hex = prefs[KEY_VERIFIED_ROOTFS_SHA256] ?: "",
            autoOpenOpenChamber = prefs[KEY_AUTO_OPEN_OPENCHAMBER] ?: true,
            keepScreenAwake = prefs[KEY_KEEP_SCREEN_AWAKE] ?: false,
            activeWorkspaceHostPath = prefs[KEY_ACTIVE_WORKSPACE_HOST_PATH] ?: DEFAULT_PHONE_WORKSPACE_PATH,
            recentWorkspacePathsJson = prefs[KEY_RECENT_WORKSPACE_PATHS_JSON] ?: "[]",
            activeChamberTargetId = prefs[KEY_ACTIVE_CHAMBER_TARGET_ID] ?: "local",
            enableOtherProviders = prefs[KEY_ENABLE_OTHER_PROVIDERS] ?: false,
            showPaidZenModels = showPaidZenModels,
            // Older installs only tracked the initial free-only seed. Preserve subsequent manual choices.
            // Also detect a downgrade/re-upgrade where an older build toggled free-only while stopped
            // (clearing pref_free_zen_models_seeded without touching the newer pending flag).
            zenModelVisibilityPending = when {
                prefs[KEY_ZEN_MODEL_VISIBILITY_PENDING] == true -> true
                prefs[KEY_ZEN_MODEL_VISIBILITY_PENDING] == false &&
                    !showPaidZenModels &&
                    prefs[KEY_FREE_ZEN_MODELS_SEEDED] == false -> true
                prefs[KEY_ZEN_MODEL_VISIBILITY_PENDING] != null -> false
                else -> !showPaidZenModels && prefs[KEY_FREE_ZEN_MODELS_SEEDED] != true
            },
            zenHiddenBaselineHash = prefs[KEY_ZEN_HIDDEN_BASELINE_HASH],
        )
    }

    suspend fun current(): OpenVibePreferences = preferences.first()

    suspend fun setApiProfile(profile: ApiProfile) {
        dataStore.edit { it[KEY_API_PROFILE] = profile.prefValue }
    }

    suspend fun setActiveModelId(modelId: String) {
        dataStore.edit { it[KEY_ACTIVE_MODEL_ID] = modelId }
    }

    suspend fun setExperimentalLspHighRam(enabled: Boolean) {
        val effective = enabled && isHighRamDevice
        dataStore.edit { it[KEY_ENABLE_EXPERIMENTAL_LSP_HIGH_RAM] = effective }
    }

    suspend fun setCustomByokConfig(baseUrl: String?, allowLan: Boolean) {
        dataStore.edit { prefs ->
            if (baseUrl.isNullOrBlank()) {
                prefs.remove(KEY_BYOK_CUSTOM_BASE_URL)
            } else {
                prefs[KEY_BYOK_CUSTOM_BASE_URL] = baseUrl.trim()
            }
            prefs[KEY_ALLOW_LAN_CUSTOM_BYOK] = allowLan
        }
    }

    suspend fun setUpdaterReleaseChannel(channel: ReleaseChannel) {
        dataStore.edit { it[KEY_UPDATER_RELEASE_CHANNEL] = channel.wireValue }
    }

    suspend fun setUpdaterAutoDownloadWifi(enabled: Boolean) {
        dataStore.edit { it[KEY_UPDATER_AUTO_DOWNLOAD_WIFI] = enabled }
    }

    suspend fun setLockscreenRedactedNotifications(redacted: Boolean) {
        dataStore.edit { it[KEY_LOCKSCREEN_REDACTED_NOTIFICATIONS] = redacted }
    }

    suspend fun setSeccompState(
        disableSeccompCompat: Boolean,
        buildFingerprint: String,
        rootfsSha256Hex: String = "",
    ) {
        dataStore.edit {
            it[KEY_PROOT_DISABLE_SECCOMP_COMPAT] = disableSeccompCompat
            it[KEY_SECCOMP_TESTED_BUILD_FINGERPRINT] = buildFingerprint
            if (rootfsSha256Hex.isNotEmpty()) {
                it[KEY_VERIFIED_ROOTFS_SHA256] = rootfsSha256Hex
            }
        }
    }

    suspend fun setAutoOpenOpenChamber(enabled: Boolean) {
        dataStore.edit { it[KEY_AUTO_OPEN_OPENCHAMBER] = enabled }
    }

    suspend fun setKeepScreenAwake(enabled: Boolean) {
        dataStore.edit { it[KEY_KEEP_SCREEN_AWAKE] = enabled }
    }

    suspend fun setActiveWorkspaceHostPath(path: String) {
        val clean = path.trim().ifEmpty { DEFAULT_PHONE_WORKSPACE_PATH }
        dataStore.edit { it[KEY_ACTIVE_WORKSPACE_HOST_PATH] = clean }
    }

    suspend fun setRecentWorkspacePathsJson(json: String) {
        dataStore.edit { it[KEY_RECENT_WORKSPACE_PATHS_JSON] = json }
    }

    suspend fun setActiveChamberTargetId(targetId: String) {
        val clean = targetId.trim().ifEmpty { "local" }
        dataStore.edit { it[KEY_ACTIVE_CHAMBER_TARGET_ID] = clean }
    }

    suspend fun setEnableOtherProviders(enabled: Boolean) {
        dataStore.edit { it[KEY_ENABLE_OTHER_PROVIDERS] = enabled }
    }

    suspend fun setShowPaidZenModels(showPaid: Boolean, hiddenBaselineHash: String? = null) {
        dataStore.edit {
            it[KEY_SHOW_PAID_ZEN_MODELS] = showPaid
            it[KEY_ZEN_MODEL_VISIBILITY_PENDING] = true
            if (hiddenBaselineHash != null) {
                it[KEY_ZEN_HIDDEN_BASELINE_HASH] = hiddenBaselineHash
            } else {
                it.remove(KEY_ZEN_HIDDEN_BASELINE_HASH)
            }
        }
    }

    suspend fun markZenModelVisibilitySynced(showPaid: Boolean) {
        dataStore.edit {
            if ((it[KEY_SHOW_PAID_ZEN_MODELS] ?: false) == showPaid) {
                it[KEY_ZEN_MODEL_VISIBILITY_PENDING] = false
                it.remove(KEY_ZEN_HIDDEN_BASELINE_HASH)
                if (!showPaid) {
                    it[KEY_FREE_ZEN_MODELS_SEEDED] = true
                }
            }
        }
    }

    suspend fun setLastProcessedExitInfoTimestampMs(timestampMs: Long) {
        dataStore.edit { it[KEY_LAST_PROCESSED_EXIT_INFO_TS_MS] = timestampMs }
    }

    suspend fun setActiveProjectUuid(projectUuid: String?) {
        dataStore.edit {
            if (projectUuid == null) it.remove(KEY_ACTIVE_PROJECT_UUID)
            else it[KEY_ACTIVE_PROJECT_UUID] = projectUuid
        }
    }

    suspend fun setEditorPreferences(fontSizeSp: Float, autoSaveIdle: Boolean) {
        dataStore.edit {
            it[KEY_EDITOR_FONT_SIZE_SP] = fontSizeSp.coerceIn(10.0f, 22.0f)
            it[KEY_EDITOR_AUTO_SAVE_IDLE] = autoSaveIdle
        }
    }

    suspend fun setOemAutostartAcknowledged(acknowledged: Boolean) {
        dataStore.edit { it[KEY_OEM_AUTOSTART_ACKNOWLEDGED] = acknowledged }
    }

    companion object Key : DependencyKey<OpenVibePreferencesRepository> {
        const val DATASTORE_FILENAME = "openvibe_preferences.preferences_pb"
        const val EIGHT_GIB_BYTES = 8L * 1024L * 1024L * 1024L
        const val DEFAULT_PHONE_WORKSPACE_PATH = "/storage/emulated/0/OpenVibe/projects"

        private val KEY_API_PROFILE = stringPreferencesKey("pref_api_profile")
        private val KEY_ACTIVE_MODEL_ID = stringPreferencesKey("pref_active_model_id")
        private val KEY_ENABLE_EXPERIMENTAL_LSP_HIGH_RAM = booleanPreferencesKey("pref_enable_experimental_lsp_high_ram")
        private val KEY_BYOK_CUSTOM_BASE_URL = stringPreferencesKey("pref_byok_custom_base_url")
        private val KEY_ALLOW_LAN_CUSTOM_BYOK = booleanPreferencesKey("pref_allow_lan_custom_byok")
        private val KEY_UPDATER_RELEASE_CHANNEL = stringPreferencesKey("pref_updater_release_channel")
        private val KEY_UPDATER_AUTO_DOWNLOAD_WIFI = booleanPreferencesKey("pref_updater_auto_download_wifi")
        private val KEY_LOCKSCREEN_REDACTED_NOTIFICATIONS = booleanPreferencesKey("pref_lockscreen_redacted_notifications")
        private val KEY_PROOT_DISABLE_SECCOMP_COMPAT = booleanPreferencesKey("pref_proot_disable_seccomp_compat")
        private val KEY_SECCOMP_TESTED_BUILD_FINGERPRINT = stringPreferencesKey("pref_seccomp_tested_build_fingerprint")
        private val KEY_LAST_PROCESSED_EXIT_INFO_TS_MS = longPreferencesKey("pref_last_processed_exit_info_timestamp_ms")
        private val KEY_ACTIVE_PROJECT_UUID = stringPreferencesKey("pref_active_project_uuid")
        private val KEY_EDITOR_FONT_SIZE_SP = floatPreferencesKey("pref_editor_font_size_sp")
        private val KEY_EDITOR_AUTO_SAVE_IDLE = booleanPreferencesKey("pref_editor_auto_save_idle")
        private val KEY_OEM_AUTOSTART_ACKNOWLEDGED = booleanPreferencesKey("pref_oem_autostart_acknowledged")
        private val KEY_VERIFIED_ROOTFS_SHA256 = stringPreferencesKey("pref_verified_rootfs_sha256")
        private val KEY_AUTO_OPEN_OPENCHAMBER = booleanPreferencesKey("pref_auto_open_openchamber")
        private val KEY_KEEP_SCREEN_AWAKE = booleanPreferencesKey("pref_keep_screen_awake")
        private val KEY_ACTIVE_WORKSPACE_HOST_PATH = stringPreferencesKey("pref_active_workspace_host_path")
        private val KEY_RECENT_WORKSPACE_PATHS_JSON = stringPreferencesKey("pref_recent_workspace_paths_json")
        private val KEY_ACTIVE_CHAMBER_TARGET_ID = stringPreferencesKey("pref_active_chamber_target_id")
        private val KEY_ENABLE_OTHER_PROVIDERS = booleanPreferencesKey("pref_enable_other_providers")
        private val KEY_SHOW_PAID_ZEN_MODELS = booleanPreferencesKey("pref_show_paid_zen_models")
        private val KEY_ZEN_MODEL_VISIBILITY_PENDING = booleanPreferencesKey("pref_zen_model_visibility_pending")
        private val KEY_ZEN_HIDDEN_BASELINE_HASH = stringPreferencesKey("pref_zen_hidden_baseline_hash")
        private val KEY_FREE_ZEN_MODELS_SEEDED = booleanPreferencesKey("pref_free_zen_models_seeded")

        override val liveValue: OpenVibePreferencesRepository by lazy {
            OpenVibePreferencesRepository(dependency(AppContext).applicationContext)
        }

        private val dataStoresByPath = ConcurrentHashMap<String, DataStore<Preferences>>()

        private fun sharedDataStoreFor(file: File): DataStore<Preferences> {
            val canonical = runCatching { file.canonicalFile }.getOrElse { file.absoluteFile }
            return dataStoresByPath.computeIfAbsent(canonical.path) {
                PreferenceDataStoreFactory.create(
                    produceFile = {
                        canonical.parentFile?.mkdirs()
                        canonical
                    },
                )
            }
        }
    }
}
