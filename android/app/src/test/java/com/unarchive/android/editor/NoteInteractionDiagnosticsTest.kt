package com.unarchive.android.editor

import com.unarchive.android.editor.native.ScrollCaptureBuffer
import com.unarchive.android.editor.native.ScrollStackBudget
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class NoteInteractionDiagnosticsTest {
    @Test fun openingSeparatesExposedFeedbackBodyAndIdleFrames() = runBlocking {
        val stages = mutableListOf<Pair<String, Long>>()
        var now = 300L
        val trace = NoteOpenTrace({ now }) { stage, ms, _ -> stages += stage to ms }
        trace.surfaceDrawn(settled = true) // Still drawing the outgoing page.
        trace.incomingRecorded()
        now += 10
        trace.navigationStarted()
        now += 6
        trace.surfaceDrawn(settled = false)
        trace.awaitFeedback()
        now += 37
        trace.documentDrawn()
        trace.surfaceDrawn(settled = false)
        assertEquals(listOf("click" to 0L, "transition_start" to 10L, "feedback_draw" to 16L, "body_draw" to 53L), stages)
        now += 33
        trace.navigationEnded()
        now += 16
        trace.surfaceDrawn(settled = true)
        trace.surfaceDrawn(settled = true)
        trace.cancel()
        assertEquals(listOf("transition_end" to 86L, "stable_draw" to 102L), stages.takeLast(2))
        assertEquals(6, stages.size)
    }

    @Test fun reducedMotionAndBodyFailureDoNotInventTransitionOrReady() {
        val stages = mutableListOf<Pair<String, String?>>()
        val trace = NoteOpenTrace({ 0L }) { stage, _, result -> stages += stage to result }
        trace.incomingRecorded()
        trace.surfaceDrawn(settled = true)
        trace.unavailable("load_failed")
        trace.documentDrawn()
        trace.surfaceDrawn(settled = true)
        assertEquals(listOf("click" to null, "feedback_draw" to null, "body_unavailable" to "load_failed"), stages)
    }

    @Test fun interruptedBeforeDrawDoesNotBackfillSuccessfulEvents() {
        val stages = mutableListOf<String>()
        val trace = NoteOpenTrace({ 0L }) { stage, _, _ -> stages += stage }
        trace.cancel()
        trace.incomingRecorded()
        trace.surfaceDrawn(settled = true)
        trace.documentDrawn()
        assertEquals(listOf("click", "abandoned"), stages)
    }

    @Test fun openingRecordsPreparationAndContentLoadOnlyOnceAndStopsAfterCancellation() = runBlocking {
        val stages = mutableListOf<String>()
        val trace = NoteOpenTrace({ 0L }) { stage, _, _ -> stages += stage }
        trace.incomingRecorded()
        trace.surfaceDrawn(settled = true)
        trace.awaitFeedback()
        assertEquals(true, trace.preparationStarted())
        assertEquals(true, trace.preparationStarted())
        trace.contentLoadStarted()
        trace.contentLoadStarted()
        trace.cancel()
        assertEquals(false, trace.preparationStarted())
        trace.contentLoadStarted()
        trace.documentDrawn()
        assertEquals(listOf("click", "feedback_draw", "prepare_start", "content_load_start", "abandoned"), stages)
    }

    @Test fun returnHandoffReportsItsDrawsAfterAbandonmentWithoutReopening() {
        val stages = mutableListOf<String>()
        val trace = NoteOpenTrace({ 0L }) { stage, _, _ -> stages += stage }
        trace.backStarted(tookOverEntry = true)
        trace.backFinished(committed = true)
        repeat(3) { trace.returnSourceDrawn(retained = true) }
        trace.documentDrawn()
        repeat(2) { trace.returnSourceDrawn(retained = false) }
        trace.returnSourceDrawn(retained = true)
        assertEquals(listOf("click", "back_start", "back_commit", "abandoned",
            "return_source_retained_draw", "return_source_live_draw"), stages)
    }

    @Test fun sideToolsOnlyReportsFirstDrawAndOneTerminalStage() {
        val events = mutableListOf<Triple<String, Long, String?>>()
        var now = 80L
        val change = ReadingToolsChange(ReadingToolsTrigger.TabRight, { now }) { stage, elapsed, result ->
            events += Triple(stage, elapsed, result)
        }
        now += 16
        change.drawn(settled = false)
        now += 28
        repeat(5) { change.drawn(settled = false) }
        change.cancel("superseded")
        change.cancel("tab_hidden")
        change.drawn(settled = true)
        assertEquals(listOf(Triple("requested", 0L, "collapsed"), Triple("feedback_draw", 16L, "collapsed"),
            Triple("cancelled", 44L, "superseded")), events)
    }

    @Test fun sideToolsReducedMotionCanLogFeedbackAndStableOnTheSameDraw() {
        val events = mutableListOf<Pair<String, Long>>()
        var now = 20L
        val change = ReadingToolsChange(ReadingToolsTrigger.ArrowTap, { now }) { stage, elapsed, _ -> events += stage to elapsed }
        now += 18
        repeat(12) { change.drawn(settled = true) }
        change.cancel("tab_hidden")
        assertEquals(listOf("requested" to 0L, "feedback_draw" to 18L, "settled_draw" to 18L), events)
    }

    @Test fun shortOpposingJumpsGetStacksWithinOneCaptureBudget() {
        val policy = ScrollStackBudget(limit = 2, intervalMs = 180)
        assertEquals("opposes_body_drag", policy.candidate(-367, 2137, 1, 120))
        assertEquals("opposes_body_drag", policy.candidate(367, 2137, -1, 120))
        assertEquals(null, policy.candidate(-367, 2137, -1, 120))
        assertEquals(null, policy.candidate(-119, 2137, 1, 120))
        assertEquals(null, policy.candidate(-611, 2137, 0, 120))
        assertEquals("large_backward", policy.candidate(-1194, 2137, 0, 120))
        assertEquals(listOf(true, false, true, false), listOf(0L, 179L, 180L, 400L).map(policy::acquire))
        assertEquals(2, policy.used)
        assertEquals(2, policy.throttled)
    }

    @Test fun scrollBufferKeepsRecentContextAndStopsAtDeadline() {
        val buffer = ScrollCaptureBuffer<String>(2, expiresAt = 100)
        buffer.add(90, 20, "drop")
        buffer.add(91, 21, "move")
        buffer.add(99, 29, "up")
        buffer.add(100, 30, "expired")
        assertEquals(1, buffer.overwritten)
        assertEquals(listOf(21L to "move", 29L to "up"), buffer.snapshot().map { it.elapsedMs to it.sample })
    }
}
