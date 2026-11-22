package com.unarchive.android.editor.native

import android.text.SpannableString
import com.unarchive.android.editor.session.DocumentProjection

/** Only for view-only folding, where unchanged projected regions still own their existing spans. */
internal data class NativeHeadingPatch(
    val start: Int,
    val oldEnd: Int,
    val chunks: List<CharSequence>,
    val hasTail: Boolean,
    val tailInSuffix: Boolean,
) {
    companion object {
        // Use small newline-aligned replacements so incremental layout doesn't
        // create one giant hardware drawing block for the entire section.
        private const val TARGET_BLOCK = 512

        fun prepare(before: DocumentProjection, after: DocumentProjection, fontSize: Float,
            ink: NativeDocumentSpans.Ink): NativeHeadingPatch? {
            val hadTail = NativeDocumentSpans.needsMeasurementTail(before)
            val hasTail = NativeDocumentSpans.needsMeasurementTail(after)
            fun text(p: DocumentProjection, tail: Boolean): String =
                if (tail) p.text + NativeDocumentBuffer.MEASUREMENT_CELL else p.text
            val old = text(before, hadTail)
            val new = text(after, hasTail)
            fun same(oldIndex: Int, newIndex: Int) = old[oldIndex] == new[newIndex] &&
                before.characterSources.getOrNull(oldIndex) == after.characterSources.getOrNull(newIndex)
            var start = 0
            while (start < minOf(old.length, new.length) && same(start, start)) start++
            if (start == old.length && start == new.length) return null
            // Start at a new logical line with no owning node split by the replacement.
            start = if (start == 0) 0 else new.lastIndexOf('\n', start - 1) + 1
            for (projection in listOf(before, after)) {
                val crossing = projection.nodes.firstOrNull { start > it.start && start < it.end }
                if (crossing != null) start = crossing.start
            }
            var suffix = 0
            while (suffix < minOf(old.length, new.length) - start && same(old.lastIndex - suffix, new.lastIndex - suffix)) suffix++
            // Both sides must start the common suffix at a line boundary. Include a shared
            // separator in the patch if a heading owns that separator on the other side.
            while (suffix > 0) {
                val a = old.length - suffix
                val b = new.length - suffix
                if ((a == 0 || old[a - 1] == '\n') && (b == 0 || new[b - 1] == '\n') &&
                    before.nodes.none { a > it.start && a < it.end } && after.nodes.none { b > it.start && b < it.end }) break
                suffix--
            }
            val end = new.length - suffix
            val prepared = NativeDocumentBuffer(after.text)
            if (hasTail) prepared.replaceLayoutText(after.text.length, after.text.length, NativeDocumentBuffer.MEASUREMENT_CELL.toString(), true)
            NativeDocumentSpans.apply(prepared, after, start, end, fontSize, ink, exactBounds = true)
            val chunks = buildList {
                var cursor = start
                while (cursor < end) {
                    var cut = end
                    if (end - cursor > TARGET_BLOCK) {
                        var newline = new.indexOf('\n', cursor + TARGET_BLOCK - 1)
                        while (newline >= 0 && newline + 1 < end) {
                            val boundary = newline + 1
                            // A multiline style or atom must not be clipped into two spans.
                            if (prepared.getSpans(boundary, boundary, Any::class.java).none {
                                    prepared.getSpanStart(it) < boundary && prepared.getSpanEnd(it) > boundary
                                }) { cut = boundary; break }
                            newline = new.indexOf('\n', boundary)
                        }
                    }
                    add(SpannableString(prepared.subSequence(cursor, cut)))
                    cursor = cut
                }
            }
            return NativeHeadingPatch(start, old.length - suffix, chunks, hasTail, suffix > 0 && hadTail && hasTail)
        }
    }
}
