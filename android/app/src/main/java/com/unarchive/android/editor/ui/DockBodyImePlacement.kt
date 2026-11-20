package com.unarchive.android.editor.ui

import kotlin.math.roundToInt

/** Preserve the old toolbar edge, then interpolate its bottom band on the real IME frames. */
internal class DockBodyImePlacement(private val startBandPx: Int, val startImePx: Int) {
    fun uncoveredPx(animatedImePx: Int, targetImePx: Int): Int {
        val distance = targetImePx - startImePx
        val total = if (targetImePx > 0 && distance != 0) {
            val progress = ((animatedImePx - startImePx).toFloat() / distance).coerceIn(0f, 1f)
            (startBandPx + (targetImePx - startBandPx) * progress).roundToInt()
        } else if (targetImePx > 0 && animatedImePx == targetImePx) targetImePx
        else startBandPx
        // Only the uncovered space participates in app layout; the real IME already owns the rest.
        return (total - animatedImePx).coerceAtLeast(0)
    }
}
