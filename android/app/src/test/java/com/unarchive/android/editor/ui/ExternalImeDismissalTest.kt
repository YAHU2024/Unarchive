package com.unarchive.android.editor.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalImeDismissalTest {
    private fun ExternalImeDismissal.observe(visible: Boolean, inset: Boolean = visible, canTrack: Boolean = true, hide: Long = 0) =
        observe(ExternalImeDismissal.Sample(canTrack, visible, inset, hide))

    @Test fun onlyASettledVisibleToHiddenTransitionEntersPreview() {
        val dismissal = ExternalImeDismissal(0)
        assertFalse(dismissal.observe(false))
        assertFalse(dismissal.observe(true))
        assertFalse(dismissal.observe(false, inset = true))
        assertTrue(dismissal.observe(false))
        assertFalse(dismissal.observe(false))
    }

    @Test fun interruptedHideDoesNotEnterPreview() {
        val dismissal = ExternalImeDismissal(0)
        assertFalse(dismissal.observe(true))
        assertFalse(dismissal.observe(false, inset = true))
        assertFalse(dismissal.observe(true))
    }

    @Test fun appOwnedHideCannotTriggerPreviewAndTheNextShowRearms() {
        val dismissal = ExternalImeDismissal(0)
        assertFalse(dismissal.observe(true))
        assertFalse(dismissal.observe(true, hide = 1))
        assertFalse(dismissal.observe(false, inset = true, hide = 1))
        assertFalse(dismissal.observe(false, hide = 1))
        assertFalse(dismissal.observe(true, hide = 1))
        assertTrue(dismissal.observe(false, hide = 1))
    }

    @Test fun interruptedAppHideDoesNotSuppressTheNextSystemDismissal() {
        val dismissal = ExternalImeDismissal(0)
        assertFalse(dismissal.observe(true))
        assertFalse(dismissal.observe(true, canTrack = false, hide = 1))
        assertFalse(dismissal.observe(false, inset = true, canTrack = false, hide = 1))
        assertFalse(dismissal.observe(true, hide = 1))
        assertTrue(dismissal.observe(false, hide = 1))
    }

    @Test fun returningFromTheDockCanCancelAnAppHideBeforeItsTargetWasObserved() {
        val dismissal = ExternalImeDismissal(0)
        assertFalse(dismissal.observe(true))
        assertFalse(dismissal.observe(true, canTrack = false, hide = 1))
        dismissal.takeBackFromDock(1)
        assertFalse(dismissal.observe(true, hide = 1))
        assertTrue(dismissal.observe(false, hide = 1))
    }

    @Test fun losingBodyOwnershipDisarmsAndReturningDuringExitDoesNotRearm() {
        val dismissal = ExternalImeDismissal(0)
        assertFalse(dismissal.observe(true))
        assertFalse(dismissal.observe(true, canTrack = false))
        assertFalse(dismissal.observe(false, inset = true))
        assertFalse(dismissal.observe(false))
    }

    @Test fun appHideAndVisibleEdgeMayCoalesceInOneFrame() {
        val dismissal = ExternalImeDismissal(0)
        assertFalse(dismissal.observe(true))
        assertFalse(dismissal.observe(false, hide = 1))
        assertFalse(dismissal.observe(true, hide = 1))
        assertTrue(dismissal.observe(false, hide = 1))
    }
}
