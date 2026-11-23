package com.unarchive.android.editor

import android.os.SystemClock

/** Transient feedback for one insertion; not part of the source/asset transaction. */
internal class NoteImagePresentation(val requestId: String, val galleryAssetId: String? = null) {
    val startedAt: Long = SystemClock.uptimeMillis()
    private val emit = NoteInteractionDiagnostics.beginImagePresentation()
    private val stages = mutableSetOf<String>()
    val feedback = ImageInsertFeedbackGate(startedAt)

    fun finish(result: String) {
        feedback.finish()
        mark("feedback_release", result)
    }

    fun mark(stage: String, result: String? = null) {
        if (stages.add(stage)) emit(stage, SystemClock.uptimeMillis() - startedAt, result)
    }
}
