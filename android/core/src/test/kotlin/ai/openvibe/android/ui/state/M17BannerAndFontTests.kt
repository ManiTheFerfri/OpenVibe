// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.ui.state

import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.openCodeTypographyForFont
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class M17BannerAndFontTests {
    @Test
    fun bannerPrioritizerCapsAtTwoAndEnforcesFiveTierOrder() {
        val banners = listOf(
            TopBannerUiModel(
                id = "saf",
                severity = TopBannerSeverity.SAF_CONFLICT_OR_EXPORT,
                title = "SAF Conflict",
                detail = "External edit",
            ),
            TopBannerUiModel(
                id = "thermal_elevated",
                severity = TopBannerSeverity.THERMAL_WARNING,
                title = "Device Warm",
                detail = "43.5C",
                isCriticalSubRank = false,
            ),
            TopBannerUiModel(
                id = "thermal_critical",
                severity = TopBannerSeverity.THERMAL_WARNING,
                title = "Device Overheating",
                detail = "46.8C",
                isCriticalSubRank = true,
            ),
            TopBannerUiModel(
                id = "approval",
                severity = TopBannerSeverity.PENDING_APPROVAL,
                title = "Shell Permission",
                detail = "npm test",
            ),
            TopBannerUiModel(
                id = "network",
                severity = TopBannerSeverity.NETWORK_OR_CONTEXT,
                title = "Retry 2/10",
                detail = "Reconnect in 4s",
            ),
            TopBannerUiModel(
                id = "lmkd",
                severity = TopBannerSeverity.LMKD_CRASH_RECOVERY,
                title = "Interrupted Turn Recovered",
                detail = "Review dirty files",
            ),
        )

        val partitioned = OpenVibeBannerPrioritizer.partition(banners)
        assertEquals(UiHarnessConstants.MAX_VISIBLE_TOP_BANNERS, partitioned.visibleBanners.size)
        assertEquals(listOf("lmkd", "network"), partitioned.visibleBanners.map { it.id })
        assertEquals(4, partitioned.collapsedBannerCount)
        assertEquals(
            listOf("lmkd", "network", "approval", "thermal_critical", "thermal_elevated", "saf"),
            partitioned.allSortedBanners.map { it.id },
        )
    }

    @Test
    fun persianLocaleSelectsVazirmatnWhileCodeUsesJetBrainsMono() {
        assertSame(OpenCodeFonts.vazirmatn, OpenCodeFonts.uiFontForLocale(Locale.forLanguageTag("fa-IR")))
        assertSame(OpenCodeFonts.vazirmatn, openCodeTypographyForFont(OpenCodeFonts.vazirmatn).bodyLarge.fontFamily)
        assertNull(OpenCodeTextStyles.body.fontFamily)
        assertSame(OpenCodeFonts.system, OpenCodeFonts.uiFontForLocale(Locale.US))
        assertSame(OpenCodeFonts.jetbrainsMono, OpenCodeFonts.monospace)
        assertTrue(UiHarnessConstants.MAX_VISIBLE_TOP_BANNERS == 2)
    }
}
