package com.ridehailing.core.ui

import androidx.compose.ui.graphics.Color

/**
 * Mono design tokens (ux-overhaul, board-13 "Mono UI kit"). One design-system module
 * (core-ui) owns every token; both apps and all card modules consume them through
 * [RideHailingTheme] + the Mono* components. No accent hues: status is conveyed by
 * label, weight and icon, never color (board rule).
 */
object Mono {
    /** Raw palette — the only greys allowed anywhere in the UI. */
    object ColorToken {
        val bg = Color(0xFFF5F5F5)
        val surface = Color(0xFFFFFFFF)
        val surface2 = Color(0xFFF0F0F0)
        val line = Color(0xFFE0E0E0)
        val ink = Color(0xFF0A0A0A)
        val muted = Color(0xFF5E5E5E)
        val black = Color(0xFF000000)
        val white = Color(0xFFFFFFFF)
        val grey800 = Color(0xFF333333)

        /** Dark theme = the same ramp inverted (board: "black surfaces, white ink"). */
        val bgDark = Color(0xFF0A0A0A)
        val surfaceDark = Color(0xFF151515)
        val surface2Dark = Color(0xFF1F1F1F)
        val lineDark = Color(0xFF2E2E2E)
        val inkDark = Color(0xFFFAFAFA)
        val mutedDark = Color(0xFFA3A3A3)
        val grey800Dark = Color(0xFFC6C6C6)
    }

    /** Spacing — 4/8dp grid only. */
    object Spacing {
        const val xs = 4
        const val sm = 8
        const val md = 12
        const val lg = 16
        const val xl = 20
        const val screen = 20
    }

    /** Shape — sheet 32, card 20, button 18, chip 18, map button 48dp circle. */
    object Radius {
        const val sheet = 32
        const val card = 20
        const val button = 18
        const val chip = 18
        const val control = 14
        const val circle = 50
    }

    /** Type scale (sp) — 44/26/22/17/15/13, weights 400-800. */
    object Type {
        const val display = 44
        const val title = 26
        const val heading = 22
        const val bodyStrong = 17
        const val body = 15
        const val caption = 13
    }

    /** Touch targets — a11y floor. */
    object Target {
        const val min = 48
    }

    /** Sheet peek bar height (dp) - what stays visible when the sheet is dragged down. */
    object Sheet {
        const val peek = 72
    }
}
