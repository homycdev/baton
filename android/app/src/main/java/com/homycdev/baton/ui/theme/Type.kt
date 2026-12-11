package com.homycdev.baton.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.DeviceFontFamilyName
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.googlefonts.GoogleFont
import androidx.compose.ui.text.googlefonts.Font as GoogleFontFont
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/*
 * Font chains (docs/DESIGN.md §3, docs/research/android-stack.md §10). Entries with the same weight
 * are tried in order, then the platform default:
 *  1. Pixel system fonts by name (instant, the native Pixel look; absent elsewhere → skipped),
 *  2. downloadable Google Sans Flex (not yet in the Play services directory everywhere),
 *  3. downloadable Roboto Flex (in the directory),
 *  4. system default.
 */

@OptIn(ExperimentalTextApi::class)
private fun deviceFont(name: String, weight: FontWeight, variable: Boolean = false): Font =
    if (variable) {
        Font(
            DeviceFontFamilyName(name),
            weight,
            variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)),
        )
    } else {
        Font(DeviceFontFamilyName(name), weight)
    }

/**
 * Play services font provider with the certificates bundled in ui-text-google-fonts 1.13+ (the
 * app's own font_certs.xml copy is gone). Empty variation settings keep the request exactly as
 * before: one static instance per weight (variable axes through the provider are unverified).
 */
private fun downloadable(name: String, weight: FontWeight): Font =
    GoogleFontFont(googleFont = GoogleFont(name), weight = weight, variationSettings = FontVariation.Settings())

private val uiWeights = listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold)
private val monoWeights = listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.Bold)

object BatonFonts {
    val ui: FontFamily = FontFamily(
        uiWeights.flatMap { w ->
            listOf(
                deviceFont("google-sans-flex", w, variable = true),
                deviceFont("google-sans-text", w),
                deviceFont("google-sans", w),
                downloadable("Google Sans Flex", w),
                downloadable("Roboto Flex", w),
            )
        },
    )
    val mono: FontFamily = FontFamily(
        monoWeights.flatMap { w ->
            listOf(
                downloadable("JetBrains Mono", w),
                downloadable("Roboto Mono", w),
                // Last resort must stay monospace (the platform default after the chain is sans).
                deviceFont("monospace", w),
            )
        },
    )
}

private val base = Typography()

private fun TextStyle.ui(weight: FontWeight? = null, tracking: Float? = null): TextStyle = copy(
    fontFamily = BatonFonts.ui,
    fontWeight = weight ?: fontWeight,
    letterSpacing = tracking?.em ?: letterSpacing,
)

val BatonTypography = Typography(
    displayLarge = base.displayLarge.ui(FontWeight.SemiBold, -0.015f),
    displayMedium = base.displayMedium.ui(FontWeight.SemiBold, -0.015f),
    displaySmall = base.displaySmall.ui(FontWeight.SemiBold, -0.01f),
    headlineLarge = base.headlineLarge.copy(fontSize = 34.sp, lineHeight = 40.sp).ui(FontWeight.SemiBold, -0.012f),
    headlineMedium = base.headlineMedium.ui(FontWeight.SemiBold, -0.01f),
    headlineSmall = base.headlineSmall.ui(FontWeight.SemiBold, -0.005f),
    titleLarge = base.titleLarge.ui(FontWeight.SemiBold, -0.005f),
    titleMedium = base.titleMedium.ui(FontWeight.SemiBold),
    titleSmall = base.titleSmall.ui(FontWeight.SemiBold),
    bodyLarge = base.bodyLarge.ui(),
    bodyMedium = base.bodyMedium.ui(),
    bodySmall = base.bodySmall.ui(),
    labelLarge = base.labelLarge.ui(FontWeight.SemiBold),
    labelMedium = base.labelMedium.ui(FontWeight.SemiBold),
    labelSmall = base.labelSmall.ui(FontWeight.Medium),
)

/** Monospace styles for commands, code and diffs. */
object BatonCode {
    val body = TextStyle(fontFamily = BatonFonts.mono, fontSize = 13.sp, lineHeight = 19.sp)
    val small = TextStyle(fontFamily = BatonFonts.mono, fontSize = 12.sp, lineHeight = 17.sp)
    val tiny = TextStyle(fontFamily = BatonFonts.mono, fontSize = 11.sp, lineHeight = 15.sp)
}
