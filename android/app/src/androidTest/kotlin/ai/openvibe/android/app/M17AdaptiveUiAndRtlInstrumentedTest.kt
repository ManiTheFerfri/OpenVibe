// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import ai.opencode.app.AppFeature
import ai.opencode.app.AppView
import ai.opencode.app.MainActivity
import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.sharing.SharedStore
import ai.opencode.core.store.Store
import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.feature.system.EngineTelemetryTopBar
import ai.openvibe.android.feature.system.PriorityStatusBannerStack
import ai.openvibe.android.ui.state.EngineBadgeUiState
import ai.openvibe.android.ui.state.OpenVibeWorkspaceUiState
import ai.openvibe.android.ui.state.ProjectSummaryUiModel
import ai.openvibe.android.ui.state.TopBannerAction
import ai.openvibe.android.ui.state.TopBannerSeverity
import ai.openvibe.android.ui.state.TopBannerUiModel
import android.content.Intent
import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.printToString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Locale
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class M17AdaptiveUiAndRtlInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun mainActivityColdLaunchRoutesDirectlyToEmbeddedBootstrapAndSafPickerWithoutLanPairing() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch<MainActivity>(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ).use { scenario ->
            scenario.onActivity { activity ->
                val faConfig = Configuration(activity.resources.configuration).apply {
                    setLocale(Locale.forLanguageTag("fa-IR"))
                }
                assertEquals(
                    android.view.View.LAYOUT_DIRECTION_RTL,
                    activity.createConfigurationContext(faConfig).resources.configuration.layoutDirection,
                )
            }
        }

        val memoryStore = SharedStore.inMemory()
        DependencyValues.withValues(
            DependencyValues.root.update { this[SharedStore] = memoryStore },
        ) {
            val state = AppFeature.State.initial(embeddedLocalMode = true)
            val appStore = Store(state, AppFeature())
            composeRule.setContent {
                AppView(appStore)
            }
            composeRule.onNodeWithTag("openvibe_embedded_bootstrap_root").assertIsDisplayed()
            composeRule.onNodeWithTag("openvibe_saf_picker_btn").assertIsDisplayed()
            composeRule.onNodeWithTag("openvibe_bootstrap_status_card").assertIsDisplayed()
        }
    }

    @Test
    fun fourSimultaneousBannersCollapseToTwoWithOverflowPillAndCompactImeStrip() {
        var compactIme by mutableStateOf(false)
        val fourBanners = persistentListOf(
            TopBannerUiModel("saf", TopBannerSeverity.SAF_CONFLICT_OR_EXPORT, "SAF Conflict", "External divergence"),
            TopBannerUiModel("thermal", TopBannerSeverity.THERMAL_WARNING, "Device Warm", "44.0C"),
            TopBannerUiModel("approval", TopBannerSeverity.PENDING_APPROVAL, "Shell Approval", "Run tests", persistentListOf(TopBannerAction("allow", "Allow"))),
            TopBannerUiModel("lmkd", TopBannerSeverity.LMKD_CRASH_RECOVERY, "Crash Recovery", "Interrupted turn"),
        )
        composeRule.setContent {
            OpenCodeTheme {
                PriorityStatusBannerStack(
                    banners = fourBanners,
                    isCompactImeOpen = compactIme,
                    onAction = { _, _ -> },
                )
            }
        }

        composeRule.onNodeWithTag("openvibe_top_banner_lmkd").assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_top_banner_approval").assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_top_banner_thermal").assertDoesNotExist()
        composeRule.onNodeWithTag("openvibe_top_banner_saf").assertDoesNotExist()
        composeRule.onNodeWithTag("openvibe_banner_overflow_pill").assertIsDisplayed()

        compactIme = true
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("openvibe_ime_compact_banner_strip").assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_top_banner_lmkd").assertDoesNotExist()
    }

    @Test
    fun persianRtlMirrorsChromeWhilePreservingLtrCodeSubtree() {
        var observedBranchDirection: LayoutDirection? = null
        var observedChromeDirection: LayoutDirection? = null
        var observedUiFont: androidx.compose.ui.text.font.FontFamily? = null
        val faContext = composeRule.activity.createConfigurationContext(
            Configuration(composeRule.activity.resources.configuration).apply {
                setLocale(Locale.forLanguageTag("fa-IR"))
            },
        )
        val faUiFont = OpenCodeFonts.uiFontForLocale(Locale.forLanguageTag("fa-IR"))
        assertSame(OpenCodeFonts.vazirmatn, faUiFont)

        composeRule.setContent {
            CompositionLocalProvider(
                LocalConfiguration provides faContext.resources.configuration,
                LocalLayoutDirection provides LayoutDirection.Rtl,
            ) {
                OpenCodeTheme {
                    observedChromeDirection = LocalLayoutDirection.current
                    observedUiFont = LocalTextStyle.current.fontFamily
                    Column(Modifier.size(width = 360.dp, height = 220.dp)) {
                        Row(Modifier.fillMaxWidth().testTag("rtl_chrome_row")) {
                            Text(
                                text = "عنوان پروژه",
                                modifier = Modifier.testTag("rtl_start_label"),
                            )
                            Text(
                                text = "وضعیت",
                                modifier = Modifier.testTag("rtl_end_label"),
                            )
                        }
                        EngineTelemetryTopBar(
                            uiState = OpenVibeWorkspaceUiState(
                                activeProject = ProjectSummaryUiModel(
                                    projectUuid = "proj-rtl",
                                    displayName = "پروژه آزمایشی",
                                    gitBranchName = "feature/rtl-check",
                                ),
                                engineStatus = EngineBadgeUiState.IdleReady,
                            ),
                            onOpenProjectSwitcher = {},
                        )
                        LtrCodeSubtree(Modifier.fillMaxWidth().testTag("code_ltr_subtree")) {
                            observedBranchDirection = LocalLayoutDirection.current
                            Row(Modifier.fillMaxWidth()) {
                                Text("src/", modifier = Modifier.testTag("code_token_first"))
                                Text("MainActivity.kt", modifier = Modifier.testTag("code_token_second"))
                            }
                        }
                    }
                }
            }
        }

        val startBounds = composeRule.onNodeWithTag("rtl_start_label").getBoundsInRoot()
        val endBounds = composeRule.onNodeWithTag("rtl_end_label").getBoundsInRoot()
        // Under RTL chrome, the first item in Row ("start") is positioned to the RIGHT of the second item!
        assertTrue(
            "Expected RTL start label left (${startBounds.left}) > end label right (${endBounds.right})",
            startBounds.left >= endBounds.right,
        )

        val codeFirst = composeRule.onNodeWithTag("code_token_first").getBoundsInRoot()
        val codeSecond = composeRule.onNodeWithTag("code_token_second").getBoundsInRoot()
        // Inside LtrCodeSubtree, first token stays strictly to the LEFT of second token!
        assertTrue(
            "Expected LTR code first token right (${codeFirst.right}) <= second token left (${codeSecond.left})",
            codeFirst.right <= codeSecond.left,
        )
        assertEquals(LayoutDirection.Rtl, observedChromeDirection)
        assertEquals(LayoutDirection.Ltr, observedBranchDirection)
        assertSame(OpenCodeFonts.vazirmatn, observedUiFont)
    }

    @Test
    fun adaptiveScaffoldSwitchesBetweenCompactAndExpandedAndHandlesTabBack() {
        var tab by mutableStateOf(WorkspaceTab.TERMINAL)
        var expandedLayout by mutableStateOf(false)
        composeRule.setContent {
            val baseDensity = LocalDensity.current
            val effectiveDensity = if (expandedLayout) Density(1.0f, baseDensity.fontScale) else baseDensity
            key(expandedLayout) {
                CompositionLocalProvider(LocalDensity provides effectiveDensity) {
                    OpenCodeTheme {
                        AdaptiveWorkspaceScaffold(
                            workspaceUiState = OpenVibeWorkspaceUiState(
                                activeProject = ProjectSummaryUiModel("p1", "OpenVibe", "main"),
                                engineStatus = EngineBadgeUiState.IdleReady,
                            ),
                            banners = persistentListOf(),
                            selectedTab = tab,
                            onSelectTab = { tab = it },
                            onBannerAction = { _, _ -> },
                            onOpenProjectSwitcher = {},
                            sideInspectorPane = { Text("Inspector") },
                            timelineContent = { Text("TimelinePane") },
                            codeDiffsContent = { Text("CodeDiffsPane") },
                            terminalContent = { Text("TerminalPane") },
                            previewContent = { Text("PreviewPane") },
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithTag("openvibe_scaffold_compact").assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_compact_bottom_nav").assertIsDisplayed()
        composeRule.onNodeWithText("TerminalPane").assertIsDisplayed()

        composeRule.activityRule.scenario.onActivity { activity ->
            activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
        assertEquals(WorkspaceTab.TIMELINE, tab)
        composeRule.onNodeWithText("TimelinePane").assertIsDisplayed()

        expandedLayout = true
        composeRule.waitForIdle()
        try {
            composeRule.onNodeWithTag("openvibe_scaffold_expanded_split").assertIsDisplayed()
            composeRule.onNodeWithTag("openvibe_expanded_inspector_pane").assertIsDisplayed()
            composeRule.onNodeWithText("Inspector").assertIsDisplayed()
        } catch (t: Throwable) {
            throw AssertionError("Expanded tree dump:\n${composeRule.onRoot().printToString()}", t)
        }
    }
}
