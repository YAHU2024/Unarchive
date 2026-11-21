package com.unarchive.android.editor.native

import android.text.Editable
import android.text.SpannableStringBuilder

/** An empty final visual line has no character for DynamicLayout to measure. Its one
 * zero-width layout cell is private to the native host, after all document offsets. */
internal class NativeDocumentBuffer(source: CharSequence) : SpannableStringBuilder(source) {
    var hasMeasurementTail = false
        private set
    val documentLength: Int get() = length - if (hasMeasurementTail) 1 else 0

    // IME, accessibility, hardware keys and selection replacements all go through
    // Editable. Keep the cell outside their mutation ranges even during composition.
    override fun replace(start: Int, end: Int, source: CharSequence, tbstart: Int, tbend: Int): SpannableStringBuilder =
        super.replace(if (hasMeasurementTail) start.coerceAtMost(documentLength) else start,
            if (hasMeasurementTail) end.coerceAtMost(documentLength) else end, source, tbstart, tbend)

    fun replaceLayoutText(start: Int, end: Int, replacement: CharSequence, withMeasurementTail: Boolean) {
        super.replace(start, end, replacement, 0, replacement.length)
        hasMeasurementTail = withMeasurementTail
    }

    companion object {
        const val MEASUREMENT_CELL = '\u200B'
        val Factory = object : Editable.Factory() {
            override fun newEditable(source: CharSequence): Editable = NativeDocumentBuffer(source)
        }
    }
}
