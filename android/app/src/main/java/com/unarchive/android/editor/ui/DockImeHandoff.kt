package com.unarchive.android.editor.ui

/** An IME show can take the dock back, but a hide alone does not tell us who dismissed it. */
internal class DockImeHandoff(private val startedWithIme: Boolean, initialBandPx: Int) {
    private var sawHiddenTarget = false
    private var lowestBandPx = initialBandPx
    private var bandDecreased = false

    fun returningToInput(visible: Boolean, bandPx: Int): Boolean {
        if (!startedWithIme) return visible || bandPx > 0
        if ((sawHiddenTarget && visible) || (bandDecreased && bandPx > lowestBandPx)) return true
        if (!visible) sawHiddenTarget = true
        if (bandPx < lowestBandPx) {
            lowestBandPx = bandPx
            bandDecreased = true
        }
        return false
    }
}
