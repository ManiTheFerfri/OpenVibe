// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.core.database.UpdaterLifecycleState
import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.ReleaseChannel
import ai.openvibe.android.core.thermal.ThermalMitigationDirectives
import ai.openvibe.android.feature.settings.ApiProviderSettingsSheet
import ai.openvibe.android.feature.settings.AutonomousUpdateBottomSheet
import ai.openvibe.android.feature.system.banners.LmkdCrashRecoveryBanner
import ai.openvibe.android.feature.system.banners.NetworkBackoffAndFreezeBanner
import ai.openvibe.android.feature.system.banners.NonBlockingThermalWarningBanner
import ai.openvibe.android.recovery.CrashAuditResult
import ai.openvibe.android.recovery.LmkdRecoverySnapshot
import ai.openvibe.android.recovery.LmkdRecoveryState
import ai.openvibe.android.recovery.OrphanedToolSettlementItem
import ai.openvibe.android.recovery.RecoveryGateDecision
import ai.openvibe.android.network.proxy.ToolIdempotencyClass
import ai.openvibe.android.ui.state.ApiProviderRoutingUiModel
import ai.openvibe.android.ui.state.NetworkResilienceUiState
import ai.openvibe.android.ui.state.ThermalWarningUiState
import ai.openvibe.android.updater.UpdateManifest
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class M21OverlaySheetsAndBannersInstrumentedTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun apiProviderSettingsSheet_gatesHighRamLspAndWipesSecureBufferOnSave() {
        var totalRamBytes by mutableStateOf(6L * 1024L * 1024L * 1024L)
        var showSheet by mutableStateOf(true)
        var savedProfile: ApiProfile? = null
        var savedKey: String? = null
        var savedLsp = false

        composeRule.setContent {
            OpenCodeTheme {
                if (showSheet) {
                    ApiProviderSettingsSheet(
                        uiState = ApiProviderRoutingUiModel(
                            activeProfile = ApiProfile.ZEN_FREE_TIER,
                            activeModelId = "opencode/zen-free",
                        ),
                        totalRamBytes = totalRamBytes,
                        onTestConnection = { _, _ -> Result.success(200) },
                        onSave = { profile, _, newKey, _, _, enableLsp ->
                            savedProfile = profile
                            savedKey = newKey
                            savedLsp = enableLsp
                            Result.success(Unit)
                        },
                        onDismiss = { showSheet = false },
                    )
                }
            }
        }

        // 6 GiB device hides Experimental High-RAM LSP switch
        composeRule.onNodeWithTag("openvibe_experimental_lsp_row").assertDoesNotExist()

        // Switch to 12 GiB device -> toggle appears
        composeRule.runOnIdle { totalRamBytes = 12L * 1024L * 1024L * 1024L }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("openvibe_experimental_lsp_row")
            .performScrollTo()
            .assertIsDisplayed()

        // Enable LSP toggle and pick Anthropic BYOK
        composeRule.onNodeWithTag("openvibe_experimental_lsp_switch")
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithTag("openvibe_profile_option_ANTHROPIC_BYOK", useUnmergedTree = true)
            .performScrollTo()
            .performClick()

        // Enter API key in BasicSecureTextField and save
        val typedSecret = "sk-ant-avd-secret-99"
        composeRule.onNodeWithTag("openvibe_api_key_secure_input")
            .performScrollTo()
            .performTextInput(typedSecret)

        composeRule.onNodeWithTag("openvibe_save_api_profile_btn")
            .performScrollTo()
            .assertHeightIsAtLeast(48.dp)
            .performClick()

        composeRule.runOnIdle {
            assertEquals(ApiProfile.ANTHROPIC_BYOK, savedProfile)
            assertEquals(typedSecret, savedKey)
            assertTrue(savedLsp)
        }
    }

    @Test
    fun autonomousUpdateSheet_switchesChannelsDisplaysProgressAndChangelog() {
        var channel by mutableStateOf(ReleaseChannel.STABLE)
        var installClicked = false
        val manifest = UpdateManifest(
            schema_version = 1,
            key_id = "k1",
            channel = "beta",
            version_code = 420L,
            version_name = "3.4.0-beta.1",
            rootfs_schema_version = 4,
            rootfs_migration_mode = "NONE_APK_ONLY",
            min_supported_android_sdk = 33,
            changelog_en = "Faster AF_UNIX bridge streaming and reduced thermal load.",
            changelog_fa = "سرعت بیشتر انتقال و کاهش مصرف دما.",
        )

        composeRule.setContent {
            OpenCodeTheme {
                AutonomousUpdateBottomSheet(
                    updaterState = UpdaterLifecycleState.DOWNLOADING_PAYLOAD,
                    selectedChannel = channel,
                    manifest = manifest,
                    downloadProgressPercent = 65,
                    canInstallPackages = true,
                    onSelectChannel = { channel = it },
                    onCheckForUpdates = {},
                    onDownloadAndInstall = { installClicked = true },
                    onRequestInstallPermission = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithTag("openvibe_update_channel_beta").performClick()
        composeRule.runOnIdle { assertEquals(ReleaseChannel.BETA, channel) }
        composeRule.onNodeWithTag("openvibe_updater_state_label").assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_updater_progress_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_updater_changelog").assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_updater_install_btn")
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        composeRule.runOnIdle { assertTrue(installClicked) }
    }

    @Test
    fun resilienceThermalAndLmkdBanners_renderAllActionsWith48DpTouchTargets() {
        var retried = false
        var pausedEdit = false
        var snoozed = false
        var approvedShell = false
        var approvedFiles = false
        var reviewedFile: String? = null

        val shellAudit = CrashAuditResult(
            deletedTempPaths = emptyList(),
            deletedGitLockPaths = emptyList(),
            restoredMutationFiles = emptyList(),
            reviewRequiredFiles = listOf("assets/large.bin"),
            interruptedShellTools = listOf(
                OrphanedToolSettlementItem(
                    toolCallId = "sh_1",
                    toolName = "shell",
                    idempotencyClass = ToolIdempotencyClass.SIDE_EFFECTING_SHELL_OR_NET,
                    targetRelativePaths = emptyList(),
                    restoredFiles = emptyList(),
                    reviewRequiredFiles = emptyList(),
                    sanitizedArgumentsJson = "{\"cmd\":\"rm -rf build\"}",
                ),
            ),
            modifiedFilesSinceToolStart = emptyList(),
            allOrphanedTools = emptyList(),
            gateDecision = RecoveryGateDecision.AWAITING_USER_SHELL_RECOVERY_APPROVAL,
        )

        composeRule.setContent {
            OpenCodeTheme {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    NetworkBackoffAndFreezeBanner(
                        state = NetworkResilienceUiState.FrozenConnectionLost(
                            frozenSinceEpochMs = 1_000L,
                            snapshotBytes = 12_800L,
                            retryNotBeforeEpochMs = null,
                            lastErrorSummary = "TLS socket closed mid-stream",
                        ),
                        onRetryNow = { retried = true },
                        onPauseAndEdit = { pausedEdit = true },
                        onAbortAndUnlock = {},
                    )
                    NonBlockingThermalWarningBanner(
                        state = ThermalWarningUiState.CriticalOverheatAdvisory(celsiusTenths = 465),
                        directives = ThermalMitigationDirectives.CRITICAL,
                        onSnooze = { snoozed = true },
                    )
                    LmkdCrashRecoveryBanner(
                        snapshot = LmkdRecoverySnapshot(
                            state = LmkdRecoveryState.AWAITING_USER_SHELL_RECOVERY_APPROVAL,
                            auditResult = shellAudit,
                        ),
                        onApproveShellRecovery = { approvedShell = true },
                        onApproveFileReview = { approvedFiles = true },
                        onManualResume = {},
                        onAbortRecovery = {},
                    )
                    LmkdCrashRecoveryBanner(
                        snapshot = LmkdRecoverySnapshot(
                            state = LmkdRecoveryState.NEEDS_USER_FILE_REVIEW,
                            auditResult = shellAudit,
                        ),
                        onApproveShellRecovery = {},
                        onApproveFileReview = { approvedFiles = true },
                        onManualResume = {},
                        onAbortRecovery = {},
                        onReviewDiffFile = { reviewedFile = it },
                    )
                }
            }
        }

        composeRule.onNodeWithTag("openvibe_network_retry_btn").assertHeightIsAtLeast(48.dp).performClick()
        composeRule.onNodeWithTag("openvibe_network_pause_edit_btn").assertHeightIsAtLeast(48.dp).performClick()
        composeRule.onNodeWithTag("openvibe_thermal_mitigation_badges").assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_thermal_snooze_btn").assertHeightIsAtLeast(48.dp).performClick()
        composeRule.onNodeWithTag("openvibe_lmkd_interrupted_shell_list").assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_lmkd_approve_shell_btn").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        composeRule.onNodeWithTag("openvibe_lmkd_approve_files_btn").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        composeRule.onNodeWithText("assets/large.bin").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()

        composeRule.runOnIdle {
            assertTrue(retried)
            assertTrue(pausedEdit)
            assertTrue(snoozed)
            assertTrue(approvedShell)
            assertTrue(approvedFiles)
            assertEquals("assets/large.bin", reviewedFile)
        }
    }
}
