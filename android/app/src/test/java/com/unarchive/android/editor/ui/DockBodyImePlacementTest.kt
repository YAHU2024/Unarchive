package com.unarchive.android.editor.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class DockBodyImePlacementTest {
    @Test fun matchingKeyboardKeepsToolbarFixed() {
        val placement = DockBodyImePlacement(900, 0)
        assertEquals(900, placement.uncoveredPx(0, 0))
        assertEquals(600, placement.uncoveredPx(300, 900))
        assertEquals(0, placement.uncoveredPx(900, 900))
    }

    @Test fun compactPanelMovesOnlyTowardHigherToolbarPosition() {
        val placement = DockBodyImePlacement(480, 0)
        assertEquals(480, placement.uncoveredPx(0, 850))
        assertEquals(240, placement.uncoveredPx(425, 850))
        assertEquals(0, placement.uncoveredPx(850, 850))
    }

    @Test fun tallPanelMovesOnlyTowardLowerToolbarPosition() {
        val placement = DockBodyImePlacement(1100, 0)
        assertEquals(1100, placement.uncoveredPx(0, 800))
        assertEquals(550, placement.uncoveredPx(400, 800))
        assertEquals(0, placement.uncoveredPx(800, 800))
    }

    @Test fun interruptedHideHoldsPreviousEdgeUntilKeyboardRisesAgain() {
        val placement = DockBodyImePlacement(800, 300)
        assertEquals(620, placement.uncoveredPx(180, 800))
        assertEquals(250, placement.uncoveredPx(550, 800))
        assertEquals(0, placement.uncoveredPx(800, 800))
    }
}
