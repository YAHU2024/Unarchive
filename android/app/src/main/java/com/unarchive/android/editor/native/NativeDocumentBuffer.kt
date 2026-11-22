package com.unarchive.android.editor.native

import android.text.Editable
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.SpanWatcher

/** An empty final visual line has no character for DynamicLayout to measure. Its one
 * zero-width layout cell is private to the native host, after all document offsets. */
internal class NativeDocumentBuffer(source: CharSequence) : SpannableStringBuilder(source) {
    var hasMeasurementTail = false
        private set
    val documentLength: Int get() = length - if (hasMeasurementTail) 1 else 0

    // IME, accessibility, hardware keys and selection replacements all go through
    // Editable. Keep the cell outside their mutation ranges even during composition.
    var onNativeSuffixMoved: ((Int) -> Unit)? = null

    override fun replace(start: Int, end: Int, source: CharSequence, tbstart: Int, tbend: Int): SpannableStringBuilder {
        val a = if (hasMeasurementTail) start.coerceAtMost(documentLength) else start
        val b = if (hasMeasurementTail) end.coerceAtMost(documentLength) else end
        val delta = tbend - tbstart - (b - a)
        // This is still the provisional native buffer, not the accepted Markdown.
        // A single physical row edit leaves the rows after its existing newline intact.
        // Composition spans, selection, and unknown watchers are not filtered.
        val callback = onNativeSuffixMoved
        var boundary = b
        val eligible = callback != null && suffixShift == null && delta != 0 && a in 0..b && b < documentLength &&
            (a until b).none { this[it] == '\n' || this[it] == '\r' } &&
            (tbstart until tbend).none { source[it] == '\n' || source[it] == '\r' }
        if (eligible) while (boundary < documentLength && this[boundary] != '\n') boundary++
        val shift = if (eligible && boundary + 1 < documentLength) SuffixShift(boundary + 1, null) else null
        if (shift != null) suffixShift = shift
        val oldLength = length
        try { return super.replace(a, b, source, tbstart, tbend) }
        finally {
            if (shift != null) {
                suffixShift = null
                if (oldLength != length) callback?.invoke(a)
            }
        }
    }

    fun replaceLayoutText(start: Int, end: Int, replacement: CharSequence, withMeasurementTail: Boolean,
        stableSuffix: Boolean = false) {
        // Only a caller that has proved a complete, unchanged paragraph suffix
        // can use this. TextWatcher reflow already translates its layout offsets.
        val delta = replacement.length - (end - start)
        val shift = if (stableSuffix && delta != 0 && suffixShift == null) SuffixShift(end, delta) else null
        if (shift != null) suffixShift = shift
        try {
            super.replace(start, end, replacement, 0, replacement.length)
            hasMeasurementTail = withMeasurementTail
        } finally {
            if (shift != null) suffixShift = null
        }
    }

    private var suffixShift: SuffixShift? = null

    override fun <T : Any?> getSpans(start: Int, end: Int, kind: Class<T>?): Array<T> {
        val spans = super.getSpans(start, end, kind)
        val shift = suffixShift ?: return spans
        if (kind != SpanWatcher::class.java) return spans
        for (i in spans.indices) {
            val watcher = spans[i] as SpanWatcher
            // AOSP sends one change callback per moved span *after*
            // onTextChanged has already reflowed the splice. Filter just those
            // duplicate requests. The host then invalidates moved draw blocks once;
            // selection, composing spans and third-party watchers are untouched.
            // Unknown platform watcher implementations get normal notifications.
            if (watcher.javaClass.name == "android.text.DynamicLayout\$ChangeWatcher" ||
                watcher.javaClass.name == "android.widget.TextView\$ChangeWatcher") {
                @Suppress("UNCHECKED_CAST")
                val wrapped = shift.wrap(watcher) as T
                spans[i] = wrapped
            }
        }
        return spans
    }

    private class SuffixShift(val oldEnd: Int, val delta: Int?) {
        private val adapters = mutableMapOf<SpanWatcher, SpanWatcher>()

        fun wrap(downstream: SpanWatcher): SpanWatcher = adapters.getOrPut(downstream) {
            object : SpanWatcher by downstream {
                override fun onSpanChanged(text: Spannable, what: Any, oldStart: Int, oldEnd: Int, start: Int, end: Int) {
                    val moved = start - oldStart
                    if (NativeDocumentSpans.isOwned(what) && oldStart >= this@SuffixShift.oldEnd && moved != 0 &&
                        (delta == null || moved == delta) && end - oldEnd == moved) return
                    downstream.onSpanChanged(text, what, oldStart, oldEnd, start, end)
                }
            }
        }
    }

    companion object {
        const val MEASUREMENT_CELL = '\u200B'
        val Factory = object : Editable.Factory() {
            override fun newEditable(source: CharSequence): Editable = NativeDocumentBuffer(source)
        }
    }
}
