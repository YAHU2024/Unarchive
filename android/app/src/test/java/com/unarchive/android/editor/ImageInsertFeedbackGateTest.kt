package com.unarchive.android.editor

import org.junit.Assert.*
import org.junit.Test

class ImageInsertFeedbackGateTest {
    @Test fun readyBeforeTheThresholdNeverDrawsTheScrim() {
        val gate = ImageInsertFeedbackGate(startedAt = 1000)
        assertEquals(1L, gate.remainingMs(1399))
        assertFalse(gate.shouldShow(1399))
        gate.finish()
        assertFalse(gate.shouldShow(1400))
        assertFalse(gate.beginDraw(1400))
        assertFalse(gate.hasDrawn)
    }

    @Test fun readyAfterTheTimerButBeforeTheDrawDoesNotStartAnExitFlash() {
        val gate = ImageInsertFeedbackGate(startedAt = 1000)
        assertTrue(gate.shouldShow(1400))
        gate.finish()
        assertFalse(gate.beginDraw(1416))
        assertFalse(gate.hasDrawn)
    }

    @Test fun aScrimThatActuallyDrewMayFadeOutAfterTheImageIsReady() {
        val gate = ImageInsertFeedbackGate(startedAt = 1000)
        assertFalse(gate.beginDraw(1399))
        assertTrue(gate.beginDraw(1400))
        gate.finish()
        assertFalse(gate.shouldShow(1450))
        assertTrue(gate.beginDraw(1450))
        assertTrue(gate.hasDrawn)
    }
}
