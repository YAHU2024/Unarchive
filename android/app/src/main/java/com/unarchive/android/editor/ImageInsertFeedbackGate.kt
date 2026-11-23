package com.unarchive.android.editor

/** Main-thread presentation policy; a timer firing is not proof that anything was displayed. */
internal class ImageInsertFeedbackGate(private val startedAt: Long) {
    private var finished = false
    var hasDrawn = false
        private set

    fun remainingMs(now: Long) = (SHOW_AFTER_MS - (now - startedAt)).coerceAtLeast(0L)

    fun shouldShow(now: Long) = !finished && remainingMs(now) == 0L

    fun beginDraw(now: Long): Boolean {
        if (!hasDrawn && !shouldShow(now)) return false
        hasDrawn = true
        return true
    }

    fun finish() { finished = true }

    private companion object { const val SHOW_AFTER_MS = 400L }
}
