package com.unarchive.android.editor.native

import android.text.SpannableString
import com.unarchive.android.editor.session.DocumentProjection
import com.unarchive.android.editor.session.SourceReplacement
import com.unarchive.android.editor.session.ProjectedNode

/** Line-aligned splice; unchanged projected regions keep their existing native spans. */
internal data class NativeProjectionPatch(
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

        fun prepareHeading(before: DocumentProjection, after: DocumentProjection, fontSize: Float,
            ink: NativeDocumentSpans.Ink): NativeProjectionPatch? {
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
            return prepareSplice(after, new, start, old.length - suffix, end, hasTail,
                suffix > 0 && hadTail && hasTail, fontSize, ink)
        }

        fun prepareEnter(before: DocumentProjection, after: DocumentProjection, source: SourceReplacement,
            fontSize: Float, ink: NativeDocumentSpans.Ink): NativeProjectionPatch? {
            val old = before.text
            val new = after.text
            val hadTail = NativeDocumentSpans.needsMeasurementTail(before)
            val hasTail = NativeDocumentSpans.needsMeasurementTail(after)
            fun shifted(a: ProjectedNode,
                b: ProjectedNode, visibleDelta: Int, sourceDelta: Int): Boolean =
                a.start + visibleDelta == b.start && a.end + visibleDelta == b.end && a.node.shifted(sourceDelta) == b.node
            val prefix = old.commonPrefixWith(new).length
            var start = new.lastIndexOf('\n', prefix - 1) + 1
            // The raw patch can change styling even if all visible glyphs are the same.
            val commonNodes = minOf(before.nodes.size, after.nodes.size)
            var left = 0
            while (left < commonNodes) {
                val a = before.nodes[left]
                val b = after.nodes[left]
                if (a.node.end > source.start || !shifted(a, b, 0, 0)) break
                left++
            }
            start = minOf(start, before.nodes.getOrNull(left)?.start ?: old.length,
                after.nodes.getOrNull(left)?.start ?: new.length)
            // Align the cut before the complete styled paragraph on both sides.
            // A block can contain several physical lines (list, quote, code).
            start = new.lastIndexOf('\n', start - 1) + 1
            start = minOf(start, before.nodes.firstOrNull { start > it.start && start < it.end }?.start ?: start,
                after.nodes.firstOrNull { start > it.start && start < it.end }?.start ?: start)
            if (start != 0 && (old.getOrNull(start - 1) != '\n' || new.getOrNull(start - 1) != '\n')) return null
            val visibleDelta = new.length - old.length
            var oldEnd = old.length
            var newEnd = new.length
            // An empty terminal ATX heading owns the private measurement cell.
            // Keep it only when the entire owning paragraph belongs to the suffix.
            if (hadTail == hasTail) {
                val suffix = old.commonSuffixWith(new).length
                var right = 0
                while (right < commonNodes - left) {
                    val a = before.nodes[before.nodes.lastIndex - right]
                    val b = after.nodes[after.nodes.lastIndex - right]
                    if (a.node.start < source.end || !shifted(a, b, visibleDelta, source.delta)) break
                    if (a.start >= start && b.start >= start && old.length - a.start <= suffix &&
                        a.start < old.length && b.start < new.length &&
                        (a.start == 0 || old[a.start - 1] == '\n') && (b.start == 0 || new[b.start - 1] == '\n')) {
                        oldEnd = a.start
                        newEnd = b.start
                    }
                    right++
                }
            }
            // Large structural edits (for example, revealing a folded section) are
            // not the local Enter path. Preserve the existing safe reconciliation.
            if (maxOf(oldEnd, newEnd) - start > 4096) return null
            val tailInSuffix = oldEnd < old.length && hadTail && hasTail
            if (hadTail && !tailInSuffix) oldEnd++
            val nativeText = if (hasTail) new + NativeDocumentBuffer.MEASUREMENT_CELL else new
            if (hasTail && !tailInSuffix) newEnd++
            return prepareSplice(after, nativeText, start, oldEnd, newEnd, hasTail, tailInSuffix, fontSize, ink)
        }

        private fun prepareSplice(after: DocumentProjection, new: String, start: Int, oldEnd: Int, end: Int,
            hasTail: Boolean, tailInSuffix: Boolean, fontSize: Float, ink: NativeDocumentSpans.Ink): NativeProjectionPatch {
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
            return NativeProjectionPatch(start, oldEnd, chunks, hasTail, tailInSuffix)
        }
    }
}
