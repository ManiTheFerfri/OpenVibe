// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.ui.state

import ai.openvibe.android.core.database.WorkspaceLockState
import ai.openvibe.android.core.preferences.ApiProfile
import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.dp
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList

/**
 * Authoritative Phase 4 UI constants (`§4.7`).
 */
object UiHarnessConstants {
    val MIN_TOUCH_TARGET_DP = 48.dp
    const val MAX_VISIBLE_TOP_BANNERS: Int = 2
    val SYMBOL_STRIP_HEIGHT_DP = 40.dp
    val DRAWER_EDGE_SWIPE_WIDTH_DP = 36.dp
    val EDITOR_FONT_RANGE_SP: ClosedFloatingPointRange<Float> = 10.0f..22.0f
    const val EDITOR_DEFAULT_FONT_SP: Float = 13.5f
    const val MAX_OPEN_TABS: Int = 8
    const val MAX_EDITABLE_FILE_SIZE_BYTES: Long = 2_097_152L
    const val MAX_DIFF_RENDER_LINES: Int = 2_500
    const val MAX_DIFF_RENDER_BYTES: Long = 512_000L
    const val MAX_DIFF_SINGLE_LINE_CHARS: Int = 4_096
    const val DIFF_TRUNCATED_PREVIEW_LINES: Int = 200
    const val BINARY_SNIFF_HEADER_BYTES: Int = 8_192
    const val TERMINAL_MAX_RING_LINES_PER_TOOL: Int = 5_000
    const val TERMINAL_COMBINED_MAX_LINES: Int = 10_000
    const val TERMINAL_FRAME_COALESCE_MS: Long = 16L
    const val CONSOLE_ERROR_FENCE_MAX_BYTES: Int = 4_096
}

@Immutable
data class ProjectSummaryUiModel(
    val projectUuid: String,
    val displayName: String,
    val gitBranchName: String? = null,
    val syncHeavyDependenciesEnabled: Boolean = false,
)

@Immutable
sealed interface EngineBadgeUiState {
    data class BootstrappingExtracting(val progressPercent: Int) : EngineBadgeUiState
    data object StartingDaemon : EngineBadgeUiState
    data object IdleReady : EngineBadgeUiState
    data class Working(
        val actionLabel: String,
        val stepNumber: Int,
        val accumulatedPriorWorkMs: Long,
        val currentSegmentStartElapsedMs: Long,
    ) : EngineBadgeUiState
    data object Halting : EngineBadgeUiState
    data object FrozenOffline : EngineBadgeUiState
    data object RecoveringFromLmkd : EngineBadgeUiState
    data class FatalError(
        val reasonCode: String,
        val diagnosticMessage: String,
        val canRetry: Boolean,
        val canResetRootfs: Boolean,
    ) : EngineBadgeUiState
}

enum class FileDrawerBadgeKind {
    WRITING,
    READING,
    MODIFIED,
    CONFLICT,
    INTERNAL_ONLY,
}

@Immutable
data class WorkspaceLockUiModel(
    val lockState: WorkspaceLockState = WorkspaceLockState.UNLOCKED_USER_EDITABLE,
    val isManualEditPermitted: Boolean =
        lockState == WorkspaceLockState.UNLOCKED_USER_EDITABLE ||
            lockState == WorkspaceLockState.PAUSED_USER_EDITING,
    val lockBannerReason: String? = null,
    val fileBadges: ImmutableMap<String, FileDrawerBadgeKind> = persistentMapOf(),
)

enum class SafSyncIconState {
    IN_SYNC,
    SYNCING,
    DEFERRED_WHILE_LOCKED,
    CONFLICT_PENDING,
    SAF_PERMISSION_LOST,
    SAF_DISCONNECTED_INTERNAL_SAFE,
}

@Immutable
data class SafSyncUiModel(
    val statusIconState: SafSyncIconState = SafSyncIconState.IN_SYNC,
    val pendingOutboundCount: Int = 0,
    val deferredInboundCount: Int = 0,
    val unresolvedConflictPaths: ImmutableList<String> = persistentListOf(),
)

/**
 * Strict 5-tier severity priority for `PriorityStatusBannerStack` (`§4.1`).
 * Lower ordinal = higher display priority.
 */
enum class TopBannerSeverity {
    LMKD_CRASH_RECOVERY,
    NETWORK_OR_CONTEXT,
    PENDING_APPROVAL,
    THERMAL_WARNING,
    SAF_CONFLICT_OR_EXPORT,
}

enum class TopBannerActionStyle {
    PRIMARY,
    SECONDARY,
    DESTRUCTIVE,
}

@Immutable
data class TopBannerAction(
    val id: String,
    val label: String,
    val style: TopBannerActionStyle = TopBannerActionStyle.SECONDARY,
)

@Immutable
data class TopBannerUiModel(
    val id: String,
    val severity: TopBannerSeverity,
    val title: String,
    val detail: String,
    val actions: ImmutableList<TopBannerAction> = persistentListOf(),
    val isCriticalSubRank: Boolean = false,
)

@Immutable
data class PrioritizedBannerPartition(
    val visibleBanners: ImmutableList<TopBannerUiModel>,
    val allSortedBanners: ImmutableList<TopBannerUiModel>,
    val collapsedBannerCount: Int,
)

object OpenVibeBannerPrioritizer {
    fun partition(
        banners: List<TopBannerUiModel>,
        maxVisible: Int = UiHarnessConstants.MAX_VISIBLE_TOP_BANNERS,
    ): PrioritizedBannerPartition {
        val sorted = banners
            .distinctBy { it.id }
            .sortedWith(
                compareBy<TopBannerUiModel> { it.severity.ordinal }
                    .thenByDescending { it.isCriticalSubRank }
                    .thenBy { it.id },
            )
            .toImmutableList()
        val cap = maxVisible.coerceAtLeast(0)
        val visible = sorted.take(cap).toImmutableList()
        val overflow = (sorted.size - visible.size).coerceAtLeast(0)
        return PrioritizedBannerPartition(
            visibleBanners = visible,
            allSortedBanners = sorted,
            collapsedBannerCount = overflow,
        )
    }
}

@Immutable
sealed interface NetworkResilienceUiState {
    data object Hidden : NetworkResilienceUiState
    data class RetryingCountdown(
        val attempt: Int,
        val maxAttempts: Int,
        val secondsRemaining: Int,
        val faultReason: String,
        val isCaptivePortal: Boolean,
    ) : NetworkResilienceUiState
    data class FrozenConnectionLost(
        val frozenSinceEpochMs: Long,
        val snapshotBytes: Long,
        val retryNotBeforeEpochMs: Long?,
        val lastErrorSummary: String,
    ) : NetworkResilienceUiState
}

@Immutable
sealed interface ContextExhaustedUiState {
    data object Hidden : ContextExhaustedUiState
    data class Exhausted(
        val archivedSessionId: String,
        val estimatedTokens: Int,
        val modelId: String,
        val isSummarizing: Boolean,
    ) : ContextExhaustedUiState
}

@Immutable
sealed interface ThermalWarningUiState {
    data object Hidden : ThermalWarningUiState
    data class ElevatedAdvisory(
        val celsiusTenths: Int,
        val isPluggedIn: Boolean,
    ) : ThermalWarningUiState
    data class CriticalOverheatAdvisory(
        val celsiusTenths: Int,
    ) : ThermalWarningUiState
}

enum class ConnectionTestUiStatus {
    IDLE,
    TESTING,
    SUCCEEDED,
    FAILED,
}

@Immutable
data class ApiProviderRoutingUiModel(
    val activeProfile: ApiProfile = ApiProfile.ZEN_FREE_TIER,
    val activeModelId: String = "opencode/zen-free",
    val hasStoredKeyInVault: Boolean = false,
    val connectionTestStatus: ConnectionTestUiStatus = ConnectionTestUiStatus.IDLE,
    val activeCredentialGrantsCount: Int = 0,
)

@Immutable
data class OpenVibeWorkspaceUiState(
    val activeProject: ProjectSummaryUiModel? = null,
    val engineStatus: EngineBadgeUiState = EngineBadgeUiState.StartingDaemon,
    val lockUiState: WorkspaceLockUiModel = WorkspaceLockUiModel(),
    val syncUiState: SafSyncUiModel = SafSyncUiModel(),
    val visibleTopBanners: ImmutableList<TopBannerUiModel> = persistentListOf(),
    val collapsedBannerCount: Int = 0,
    val networkBannerState: NetworkResilienceUiState = NetworkResilienceUiState.Hidden,
    val contextExhaustedState: ContextExhaustedUiState = ContextExhaustedUiState.Hidden,
    val thermalBannerState: ThermalWarningUiState = ThermalWarningUiState.Hidden,
    val apiRoutingUiState: ApiProviderRoutingUiModel = ApiProviderRoutingUiModel(),
)
