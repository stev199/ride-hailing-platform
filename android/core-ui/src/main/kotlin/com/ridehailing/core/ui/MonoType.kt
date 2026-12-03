@file:OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)

package com.ridehailing.core.ui

import androidx.compose.material3.Typography
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.ridehailing.core.ui.R

/**
 * Manrope (OFL, bundled locally — see third-party/manrope-OFL.txt): the single geometric
 * sans of the mono design (board-13). Variable font, weights 400-800 pinned per style.
 * Price/ETA/balance styles use tabular numerals (tnum) so live figures never jitter.
 */
private val ManropeVariable = R.font.manrope_variable

private fun manrope(weight: Int) = Font(
    resId = ManropeVariable,
    weight = FontWeight(weight),
    variationSettings = FontVariation.Settings(FontVariation.weight(weight)),
)

val Manrope = FontFamily(
    manrope(400),
    manrope(500),
    manrope(600),
    manrope(700),
    manrope(800),
)

/** Tabular-numerals variant for money, ETA, PIN, counters (board: "tabular numerals for price, ETA and balance"). */
private const val TABULAR = "tnum"

private val noLigatures = PlatformTextStyle(includeFontPadding = false)

val MonoDisplay = TextStyle(
    fontFamily = Manrope,
    fontWeight = FontWeight.W800,
    fontSize = Mono.Type.display.sp,
    lineHeight = Mono.Type.display.sp * 1.1f,
    letterSpacing = (-1).sp,
    fontFeatureSettings = TABULAR,
    platformStyle = noLigatures,
)

val MonoTitle = TextStyle(
    fontFamily = Manrope,
    fontWeight = FontWeight.W800,
    fontSize = Mono.Type.title.sp,
    lineHeight = Mono.Type.title.sp * 1.15f,
    letterSpacing = (-0.5).sp,
    fontFeatureSettings = TABULAR,
    platformStyle = noLigatures,
)

val MonoHeading = TextStyle(
    fontFamily = Manrope,
    fontWeight = FontWeight.W700,
    fontSize = Mono.Type.heading.sp,
    lineHeight = Mono.Type.heading.sp * 1.2f,
    letterSpacing = (-0.3).sp,
    fontFeatureSettings = TABULAR,
    platformStyle = noLigatures,
)

val MonoBodyStrong = TextStyle(
    fontFamily = Manrope,
    fontWeight = FontWeight.W700,
    fontSize = Mono.Type.bodyStrong.sp,
    lineHeight = Mono.Type.bodyStrong.sp * 1.25f,
    fontFeatureSettings = TABULAR,
    platformStyle = noLigatures,
)

val MonoBody = TextStyle(
    fontFamily = Manrope,
    fontWeight = FontWeight.W500,
    fontSize = Mono.Type.body.sp,
    lineHeight = Mono.Type.body.sp * 1.35f,
    platformStyle = noLigatures,
)

val MonoCaption = TextStyle(
    fontFamily = Manrope,
    fontWeight = FontWeight.W500,
    fontSize = Mono.Type.caption.sp,
    lineHeight = Mono.Type.caption.sp * 1.3f,
    platformStyle = noLigatures,
)

/** Section labels (RESULTS / SAVED / NEW REQUEST) — uppercase, letterspaced, muted (board-03/12). */
val MonoSectionLabel = MonoCaption.copy(fontWeight = FontWeight.W700, letterSpacing = 1.2.sp)

/**
 * Material3 typography mapping: existing MaterialTheme.textStyle consumers get the mono
 * ramp for free; new Mono* components use the named styles above.
 */
val MonoTypography = Typography(
    displayLarge = MonoDisplay,
    displayMedium = MonoTitle,
    displaySmall = MonoHeading,
    headlineLarge = MonoTitle,
    headlineMedium = MonoTitle,
    headlineSmall = MonoHeading,
    titleLarge = MonoHeading,
    titleMedium = MonoBodyStrong,
    titleSmall = MonoBodyStrong,
    bodyLarge = MonoBody,
    bodyMedium = MonoBody,
    bodySmall = MonoCaption,
    labelLarge = MonoBodyStrong,
    labelMedium = MonoCaption,
    labelSmall = MonoCaption,
)
