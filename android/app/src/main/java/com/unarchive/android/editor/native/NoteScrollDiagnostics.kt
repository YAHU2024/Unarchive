package com.unarchive.android.editor.native

import android.os.SystemClock
import org.json.JSONObject
import java.util.UUID

internal enum class ScrollCause {
    Unattributed, BodyTouch, ReadingFling, EditingFling, BodyViewportCaretFollow, FrameworkComputeScroll, FrameworkLayout, FrameworkCaretReveal,
    FocusChange, WindowFocus, PanelRestore, Reattach, Reveal, PatchRestore, ReflowAnchor, EnterCaret, HeadingViewport,
    PatchRequestedLayout, ImageRequestedLayout, ImageLayoutCaretFollow, StyleRequestedLayout,
}

internal data class ScrollSample(
    val event: String, val cause: ScrollCause, val view: Int, val gesture: Int,
    val beforeY: Int, val afterY: Int, val viewportWidth: Int, val viewportHeight: Int,
    val layoutHeight: Int?, val topLine: Int?, val topSourceOffset: Int?,
    val selectionStart: Int, val selectionEnd: Int, val documentVersion: Long,
    val editing: Boolean, val focused: Boolean, val windowFocused: Boolean, val ime: Boolean?,
    val dx: Int? = null, val dy: Int? = null, val callSite: String? = null,
    val expectedScrollDirection: Int? = null, val stackReason: String? = null,
    val velocityY: Int? = null, val bodyViewportHeld: Boolean? = null,
) {
    fun toJson() = JSONObject().apply {
        put("event", event); put("cause", cause.name); put("view", view); put("gesture", gesture)
        put("beforeY", beforeY); put("afterY", afterY)
        put("viewportWidth", viewportWidth); put("viewportHeight", viewportHeight)
        put("layoutHeight", layoutHeight); put("topLine", topLine); put("topSourceOffset", topSourceOffset)
        put("selectionStart", selectionStart); put("selectionEnd", selectionEnd); put("documentVersion", documentVersion)
        put("editing", editing); put("focused", focused); put("windowFocused", windowFocused); put("ime", ime)
        put("dx", dx); put("dy", dy); put("callSite", callSite)
        put("expectedScrollDirection", expectedScrollDirection); put("stackReason", stackReason)
        put("velocityY", velocityY); put("bodyViewportHeld", bodyViewportHeld)
    }
}

/** UI-thread only. Keeps newest context even if the device produces more samples than expected. */
internal class ScrollCaptureBuffer<T>(private val limit: Int, val expiresAt: Long) {
    data class Entry<T>(val elapsedMs: Long, val sample: T)
    private val entries = ArrayDeque<Entry<T>>()
    var overwritten: Int = 0; private set
    fun add(now: Long, elapsedMs: Long, sample: T) {
        if (now >= expiresAt) return
        if (entries.size == limit) { entries.removeFirst(); overwritten++ }
        entries.addLast(Entry(elapsedMs, sample))
    }
    fun snapshot(): List<Entry<T>> = entries.toList()
}

/** A trace-only policy. A deliberate reversal changes expectedDirection on the next MOVE. */
internal class ScrollStackBudget(private val limit: Int = 24, private val intervalMs: Long = 180) {
    var used = 0; private set
    var throttled = 0; private set
    private var lastAt: Long? = null

    fun candidate(delta: Int, height: Int, expectedDirection: Int, localThresholdPx: Int): String? = when {
        height <= 0 || delta == 0 -> null
        expectedDirection > 0 && delta <= -localThresholdPx ||
            expectedDirection < 0 && delta >= localThresholdPx -> "opposes_body_drag"
        delta < -(height / 3) -> "large_backward"
        else -> null
    }

    fun acquire(now: Long): Boolean {
        if (used >= limit || lastAt?.let { now - it < intervalMs } == true) {
            throttled++
            return false
        }
        used++
        lastAt = now
        return true
    }
}

/** Explicitly armed from Diagnostics; no live I/O, content, paths or key text. */
internal object NoteScrollDiagnostics {
    const val captureMs = 120_000L
    private const val CAPACITY = 1_536
    private class Capture(val startElapsed: Long, val wallClock: Long) {
        val id = UUID.randomUUID().toString()
        val buffer = ScrollCaptureBuffer<ScrollSample>(CAPACITY, startElapsed + captureMs)
        val stacks = ScrollStackBudget()
        var stopped = false
    }
    private var capture: Capture? = null

    fun isRecording(): Boolean = capture?.let { !it.stopped && SystemClock.elapsedRealtime() < it.buffer.expiresAt } == true
    fun start() { capture = Capture(SystemClock.elapsedRealtime(), System.currentTimeMillis()) }
    fun stop() { capture?.stopped = true }
    fun clear() { capture = null }

    fun stackReason(delta: Int, height: Int, expectedDirection: Int, localThresholdPx: Int): String? {
        val current = capture ?: return null
        if (!isRecording()) return null
        val reason = current.stacks.candidate(delta, height, expectedDirection, localThresholdPx) ?: return null
        return reason.takeIf { current.stacks.acquire(SystemClock.elapsedRealtime()) }
    }

    fun record(sample: ScrollSample) {
        val current = capture ?: return
        if (current.stopped) return
        val now = SystemClock.elapsedRealtime()
        current.buffer.add(now, now - current.startElapsed, sample)
    }

    fun exportLines(): List<String> {
        val current = capture ?: return emptyList()
        val entries = current.buffer.snapshot()
        return buildList {
            add(JSONObject().put("schemaVersion", 1).put("eventName", "note_scroll_capture")
                .put("operationId", current.id).put("timestamp", current.wallClock)
                .put("recording", isRecording()).put("overwritten", current.buffer.overwritten)
                .put("samples", entries.size).put("stackSamples", current.stacks.used)
                .put("stackThrottled", current.stacks.throttled).toString())
            entries.forEach { (elapsed, sample) ->
                add(sample.toJson().put("schemaVersion", 1).put("eventName", "note_scroll")
                    .put("operationId", current.id).put("elapsedMs", elapsed).toString())
            }
        }
    }
}
