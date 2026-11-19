package com.unarchive.android.editor

internal enum class ReadingToolsTrigger(val expanded: Boolean, val diagnosticName: String) {
    BodyUp(false, "body_up"), BodyDown(true, "body_down"), TabRight(false, "tab_right"), ArrowTap(true, "arrow_tap"),
}

/** One accepted target change; logging is low-frequency and the sink does no drawing-thread I/O. */
internal class ReadingToolsChange(
    trigger: ReadingToolsTrigger,
    private val clockMs: () -> Long,
    private val emit: (stage: String, elapsedMs: Long, result: String?) -> Unit,
) {
    val expanded = trigger.expanded
    private val start = clockMs()
    private val target = if (expanded) "expanded" else "collapsed"
    private var hasFeedback = false
    private var finished = false

    init { emit("requested", 0, target) }

    fun drawn(settled: Boolean) {
        if (finished) return
        val elapsed = clockMs() - start
        if (!hasFeedback) {
            hasFeedback = true
            emit("feedback_draw", elapsed, target)
        }
        if (settled) {
            finished = true
            emit("settled_draw", elapsed, target)
        }
    }

    fun cancel(reason: String) {
        if (finished) return
        finished = true
        emit("cancelled", clockMs() - start, reason)
    }
}
