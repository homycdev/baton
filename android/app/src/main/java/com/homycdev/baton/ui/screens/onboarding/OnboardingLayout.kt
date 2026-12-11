package com.homycdev.baton.ui.screens.onboarding

/*
 * Pure layout maths for onboarding (unit-tested).
 */

/** The hero illustrations are designed this tall (dp). */
internal const val HeroDesignHeight = 280f

/**
 * How much to shrink a page's hero so the title and text under it still fit: they grow with the font scale, the
 * hero gives way, down to half its size. [pageHeight] is the page's height in dp.
 */
internal fun heroScale(pageHeight: Float, fontScale: Float): Float {
    val text = 150f * fontScale.coerceAtLeast(1f) + 70f
    val room = pageHeight - text
    return (room / HeroDesignHeight).coerceIn(0.5f, 1f)
}
