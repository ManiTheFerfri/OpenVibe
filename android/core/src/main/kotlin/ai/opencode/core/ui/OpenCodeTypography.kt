package ai.opencode.core.ui

import ai.opencode.core.R
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import java.util.Locale

/**
 * Inter (variable) for Latin UI text, Vazirmatn for Persian (`fa`) UI chrome,
 * and JetBrains Mono for code/terminal/paths.
 */
object OpenCodeFonts {
    /**
     * Inter at the desktop's weights: Normal → 440 (`--font-weight-regular`), Medium → 530
     * (`--font-weight-medium`), SemiBold → 600, Bold → 670 (`--font-weight-bold`).
     */
    @OptIn(ExperimentalTextApi::class)
    val system: FontFamily = FontFamily(
        listOf(
            FontWeight.Light to 340,
            FontWeight.Normal to 440,
            FontWeight.Medium to 530,
            FontWeight.SemiBold to 600,
            FontWeight.Bold to 670,
            FontWeight.ExtraBold to 760,
        ).map { (weight, axis) ->
            Font(
                R.font.inter,
                weight = weight,
                variationSettings = FontVariation.Settings(FontVariation.weight(axis)),
            )
        },
    )

    /** Vazirmatn font family for Persian (`fa-IR`) UI chrome and prose (`AND-06`). */
    val vazirmatn: FontFamily = FontFamily(
        Font(R.font.vazirmatn_regular, FontWeight.Normal),
        Font(R.font.vazirmatn_medium, FontWeight.Medium),
        Font(R.font.vazirmatn_bold, FontWeight.SemiBold),
        Font(R.font.vazirmatn_bold, FontWeight.Bold),
    )

    /** JetBrains Mono for code editors, diffs, terminal, and POSIX file paths (`AND-06`). */
    val jetbrainsMono: FontFamily = FontFamily(
        Font(R.font.jetbrains_mono_regular, FontWeight.Normal),
        Font(R.font.jetbrains_mono_medium, FontWeight.Medium),
        Font(R.font.jetbrains_mono_bold, FontWeight.SemiBold),
        Font(R.font.jetbrains_mono_bold, FontWeight.Bold),
    )

    /** Monospace font used across code, tool output, terminal, and file paths. */
    val monospace: FontFamily = jetbrainsMono

    fun uiFontForLocale(locale: Locale = Locale.getDefault()): FontFamily =
        if (locale.language.equals("fa", ignoreCase = true)) vazirmatn else system
}

/** The text styles under Dynamic Type names, sized to the desktop scale. */
object OpenCodeTextStyles {
    private fun style(size: Int, lineHeight: Int, weight: FontWeight = FontWeight.Normal, tracking: Double = 0.0) = TextStyle(
        fontFamily = OpenCodeFonts.system,
        fontWeight = weight,
        fontSize = size.sp,
        lineHeight = lineHeight.sp,
        letterSpacing = if (tracking == 0.0) TextUnit.Unspecified else tracking.sp,
    )

    // The desktop scale (13/14/16/20 px at weights 440/530/670) stretched for a phone held
    // closer than a monitor: body text one step up (15 sp), titles medium-weight and tightly
    // tracked like the desktop's `text-16/20-medium`. Everything stays in sp, so font scaling works.

    /** `.largeTitle`: 28/34 medium. */
    val largeTitle = style(28, 34, FontWeight.Medium, -0.4)
    /** `.title` (title1): 24/30 medium. */
    val title1 = style(24, 30, FontWeight.Medium, -0.32)
    /** `.title2`: 20/26 medium (desktop `text-20-medium`). */
    val title2 = style(20, 26, FontWeight.Medium, -0.32)
    /** `.title3`: 18/24 medium. */
    val title3 = style(18, 24, FontWeight.Medium, -0.16)
    /** `.headline`: 16/22 medium (desktop `text-16-medium`). */
    val headline = style(16, 22, FontWeight.Medium, -0.16)
    /** `.body`: 15/23 (desktop markdown 14 px / 160 %). */
    val body = style(15, 23)
    /** `.callout`: 15/21. */
    val callout = style(15, 21)
    /** `.subheadline`: 14/20 (desktop `text-14`). */
    val subheadline = style(14, 20)
    /** `.footnote`: 13/18 (desktop `text-12`, 13 px). */
    val footnote = style(13, 18)
    /** `.caption` (caption1): 12/16. */
    val caption1 = style(12, 16)
    /** `.caption2`: 11/13. */
    val caption2 = style(11, 13)
}

/** Material 3 type roles mapped onto the text styles. */
fun openCodeTypographyForFont(uiFont: FontFamily): Typography = with(OpenCodeTextStyles) {
    Typography(
        displayLarge = largeTitle.copy(fontFamily = uiFont),
        displayMedium = largeTitle.copy(fontFamily = uiFont),
        displaySmall = title1.copy(fontFamily = uiFont),
        headlineLarge = title1.copy(fontFamily = uiFont),
        headlineMedium = title2.copy(fontFamily = uiFont),
        headlineSmall = title3.copy(fontFamily = uiFont),
        titleLarge = title3.copy(fontFamily = uiFont),
        titleMedium = headline.copy(fontFamily = uiFont),
        titleSmall = subheadline.copy(fontWeight = FontWeight.Medium, fontFamily = uiFont),
        bodyLarge = body.copy(fontFamily = uiFont),
        bodyMedium = subheadline.copy(fontFamily = uiFont),
        bodySmall = footnote.copy(fontFamily = uiFont),
        labelLarge = subheadline.copy(fontWeight = FontWeight.Medium, fontFamily = uiFont),
        labelMedium = caption1.copy(fontWeight = FontWeight.Medium, fontFamily = uiFont),
        labelSmall = caption2.copy(fontWeight = FontWeight.Medium, fontFamily = uiFont),
    )
}

val OpenCodeTypography: Typography = openCodeTypographyForFont(OpenCodeFonts.system)

/**
 * Forces strict left-to-right layout direction on code, diffs, terminal output, and POSIX paths
 * even when app chrome is mirrored in Persian (`fa-IR`) RTL mode (`AND-06`).
 */
@Composable
fun LtrCodeSubtree(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(modifier = modifier) {
            content()
        }
    }
}
