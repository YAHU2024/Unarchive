package com.unarchive.android.editor

import android.os.SystemClock
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import com.unarchive.android.editor.session.MarkdownHeadingChange
import com.unarchive.android.log.AppLogger
import com.unarchive.android.log.LogLevel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

internal data class NoteOpenEntry(val entryId: String, val trace: NoteOpenTrace)
internal val LocalNoteOpenEntry = staticCompositionLocalOf<NoteOpenEntry?> { null }

/** Dates are for correlation; elapsed times never depend on changes to the wall clock. */
internal object NoteInteractionDiagnostics {
    private data class Event(val id: String, val name: String, val tag: String, val message: String,
        val stage: String, val elapsedMs: Long?, val timestamp: Long, val result: String?)
    private val dropped = AtomicLong()
    private val events = Channel<Event>(64)
    init {
        CoroutineScope(Dispatchers.IO).launch {
            for (event in events) AppLogger.event(
                level = LogLevel.INFO, tag = event.tag, message = event.message,
                category = "note-interaction", eventName = event.name, operationId = event.id,
                stage = event.stage, result = event.result, durationMs = event.elapsedMs, timestamp = event.timestamp,
            )
        }
    }

    internal val droppedEvents: Long get() = dropped.get()

    private fun sink(name: String, tag: String, message: String? = null): (String, Long?, String?) -> Unit {
        val id = UUID.randomUUID().toString()
        return { stage, elapsedMs, result ->
            val event = Event(id, name, tag, message ?: stage, stage, elapsedMs, System.currentTimeMillis(), result)
            if (events.trySend(event).isFailure) dropped.incrementAndGet()
        }
    }

    fun headingChanged(change: MarkdownHeadingChange, input: NoteHeadingInput) {
        sink("note_heading", "NoteHeading", input.diagnosticName)("applied", null,
            "h${change.fromLevel}->h${change.toLevel}")
    }

    fun beginImagePresentation() = sink("note_image_insert", "NoteImageInsert")

    fun beginRejectedInput(): (String, Long?, String?) -> Unit = sink("note_input", "NoteInput")

    fun beginOpen() = NoteOpenTrace(SystemClock::elapsedRealtime, sink("note_open", "NoteOpen"))

    fun beginDockPanel(panel: NoteEditorPanel): NoteDockTrace {
        val tool = when (panel) {
            NoteEditorPanel.Formatting -> "format"
            NoteEditorPanel.Insert -> "insert"
            NoteEditorPanel.More -> "more"
            else -> error("Not a dock tool")
        }
        return NoteDockTrace(SystemClock::elapsedRealtime, sink("note_dock", "NoteDock", tool))
    }

    fun beginReadingTools(trigger: ReadingToolsTrigger) = ReadingToolsChange(trigger, SystemClock::elapsedRealtime,
        sink("reading_tools", "ReadingTools", trigger.diagnosticName))
}

/** No document or IME contents. Draw and inset markers are app-observable, not display scanout. */
internal class NoteDockTrace(clockMs: () -> Long, emit: (String, Long, String?) -> Unit) {
    private val clickedAt = clockMs()
    private val mark: (String) -> Unit = { emit(it, clockMs() - clickedAt, null) }
    private var drewFeedback = false
    private var requestedHide = false
    private var observedDecrease = false

    init { mark("click") }

    fun feedbackDrawn() {
        if (!drewFeedback) { drewFeedback = true; mark("feedback_drawn") }
    }

    fun hideRequested() {
        if (!requestedHide) { requestedHide = true; mark("hide_requested") }
    }

    fun imeInsetDecreased() {
        if (requestedHide && !observedDecrease) { observedDecrease = true; mark("ime_inset_decreased") }
    }
}

internal enum class NoteHeadingInput(val diagnosticName: String) {
    Shortcut("markdown_shortcut"), ImeKey("ime_key"), ImeUtf16("ime_utf16"),
    ImeCodePoints("ime_codepoints"), HardwareKey("hardware_key"),
}

/** One main-thread journey. A submitted draw is not a measurement of display scanout. */
internal class NoteOpenTrace(
    private val clockMs: () -> Long,
    private val emit: (stage: String, elapsedMs: Long, result: String?) -> Unit,
) {
    private val clickedAt = clockMs()
    private val feedback = CompletableDeferred<Unit>()
    // Reading this state in the outer draw invalidates that draw even if AndroidView
    // updated its display list independently of the surrounding Compose content.
    private val bodyDrawn = mutableStateOf(false)
    private var terminal = false
    private var incomingRecorded = false
    private var preparing = false
    private var loadingContent = false
    private var preparedBody = false
    private var backActive = false
    private var backDrawn = false
    private var retainedSourceDrawn = false
    private var liveSourceDrawn = false

    init { mark("click") }

    private fun mark(stage: String, result: String? = null) = emit(stage, clockMs() - clickedAt, result)
    fun navigationStarted() { if (!terminal) mark("transition_start") }
    fun navigationEnded() { if (!terminal) mark("transition_end") }
    suspend fun awaitFeedback() = feedback.await()

    // These markers describe entry into the phases, not first pixels of the body.
    fun preparationStarted(): Boolean {
        if (terminal) return false
        if (!preparing) { preparing = true; mark("prepare_start") }
        return true
    }

    fun contentLoadStarted() {
        if (terminal || loadingContent) return
        loadingContent = true
        mark("content_load_start")
    }

    fun bodyPrepared() {
        if (terminal || preparedBody) return
        preparedBody = true
        mark("body_prepared")
    }

    fun backStarted(tookOverEntry: Boolean) {
        if (terminal || backActive) return
        backActive = true
        backDrawn = false
        mark("back_start", if (tookOverEntry) "entry_takeover" else "settled_page")
    }

    fun backProgressDrawn() {
        if (terminal || !backActive || backDrawn) return
        backDrawn = true
        mark("back_draw")
    }

    fun backFinished(committed: Boolean) {
        if (terminal || !backActive) return
        backActive = false
        mark(if (committed) "back_commit" else "back_cancel")
        if (committed) cancel()
    }

    // The interrupted opening can be terminal while its source-page visual
    // handoff still has milestones. Neither milestone is a successful open.
    fun returnSourceDrawn(retained: Boolean) {
        if (liveSourceDrawn) return
        if (retained) {
            if (!retainedSourceDrawn) {
                retainedSourceDrawn = true
                mark("return_source_retained_draw")
            }
        } else {
            liveSourceDrawn = true
            mark("return_source_live_draw")
        }
    }

    fun incomingRecorded() { incomingRecorded = true }

    fun surfaceDrawn(settled: Boolean) {
        if (terminal || !incomingRecorded) return
        if (!feedback.isCompleted) {
            mark("feedback_draw")
            feedback.complete(Unit)
        }
        if (bodyDrawn.value && settled && !backActive) finish("stable_draw", "ready")
    }

    fun documentDrawn() {
        if (terminal || bodyDrawn.value) return
        mark("body_draw")
        bodyDrawn.value = true
    }

    fun unavailable(reason: String) = finish("body_unavailable", reason)
    fun cancel() = finish("abandoned", "cancelled")

    private fun finish(stage: String, result: String) {
        if (terminal) return
        terminal = true
        mark(stage, result)
        if (!feedback.isCompleted) feedback.cancel()
    }
}
