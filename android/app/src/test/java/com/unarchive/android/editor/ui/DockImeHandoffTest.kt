package com.unarchive.android.editor.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DockImeHandoffTest {
    @Test fun initiallyVisibleImeCanHideAndRemainHiddenWithoutDismissingPanel() {
        val handoff = DockImeHandoff(true, 600)
        assertFalse(handoff.returningToInput(true, 600))
        assertFalse(handoff.returningToInput(false, 600))
        assertFalse(handoff.returningToInput(false, 320))
        assertFalse(handoff.returningToInput(false, 0))
        assertFalse(handoff.returningToInput(false, 0))
    }

    @Test fun risingInsetTakesPanelBackEvenIfVisibilityChangeWasCoalesced() {
        val handoff = DockImeHandoff(true, 600)
        assertFalse(handoff.returningToInput(true, 600))
        assertFalse(handoff.returningToInput(true, 320))
        assertTrue(handoff.returningToInput(true, 400))
    }

    @Test fun visibleTargetCanTakePanelBackBeforeInsetStartsToMove() {
        val handoff = DockImeHandoff(true, 600)
        assertFalse(handoff.returningToInput(false, 600))
        assertTrue(handoff.returningToInput(true, 600))
    }

    @Test fun imeShowFromKeyboardClosedPanelTakesOverOnEitherSignal() {
        val handoff = DockImeHandoff(false, 0)
        assertFalse(handoff.returningToInput(false, 0))
        assertTrue(handoff.returningToInput(true, 0))
        assertTrue(handoff.returningToInput(false, 1))
    }
}
