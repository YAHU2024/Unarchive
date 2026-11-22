package com.unarchive.android.editor.native

import android.text.SpannableString
import com.unarchive.android.editor.session.DocumentProjection
import com.unarchive.android.editor.session.SourceReplacement
import com.unarchive.android.editor.session.ProjectedNode
import com.unarchive.android.editor.session.DocumentLineStyle
import com.unarchive.android.editor.session.DocumentListStyle

/** Line-aligned splice; unchanged projected regions keep their existing native spans. */
internal data class NativeProjectionPatch(
    val start: Int,
    val oldEnd: Int,
    val chunks: List<CharSequence>,
    val hasTail: Boolean,
    val tailInSuffix: Boolean,
) {
    val newEnd: Int get() = start + chunks.sumOf { it.length }

    companion object {
        // Use small newline-aligned replacements so incremental layout doesn't
        // create one giant hardware drawing block for the entire section.
        private const val TARGET_BLOCK = 512

        fun prepareHeading(before: DocumentProjection, after: DocumentProjection, fontSize: Float,
            ink: NativeDocumentSpans.Ink): NativeProjectionPatch? {
            val hadTail = NativeDocumentSpans.needsMeasurementTail(before, ink)
            val hasTail = NativeDocumentSpans.needsMeasurementTail(after, ink)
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

        /** Build an exact replacement of the affected visual paragraphs, not of the whole document. */
        fun prepareLocal(before: DocumentProjection, after: DocumentProjection, source: SourceReplacement,
            fontSize: Float, ink: NativeDocumentSpans.Ink): NativeProjectionPatch? {
            val old = before.text
            val new = after.text
            val hadTail = NativeDocumentSpans.needsMeasurementTail(before, ink)
            val hasTail = NativeDocumentSpans.needsMeasurementTail(after, ink)
            fun shifted(a: ProjectedNode,
                b: ProjectedNode, visibleDelta: Int, sourceDelta: Int): Boolean =
                a.start + visibleDelta == b.start && a.end + visibleDelta == b.end && a.node.shifted(sourceDelta) == b.node
            val prefix = matchingPrefix(old, new)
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
                val suffix = matchingSuffix(old, new)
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
            val taskRows = plainTaskRows(before, after, start, oldEnd, newEnd, prefix, matchingSuffix(old, new), hadTail == hasTail)
            if (taskRows != null) {
                start = taskRows.start
                oldEnd = taskRows.oldEnd
                newEnd = taskRows.newEnd
            }
            // Large edits outside the proved local range retain the safe reconciliation.
            if (maxOf(oldEnd, newEnd) - start > 4096) return null
            val tailInSuffix = oldEnd < old.length && hadTail && hasTail
            if (hadTail && !tailInSuffix) oldEnd++
            if (hasTail && !tailInSuffix) newEnd++
            return prepareSplice(after, new, start, oldEnd, newEnd, hasTail, tailInSuffix, fontSize, ink,
                bounded = true, partialTaskRows = taskRows != null)
        }

        /** The last styled buffer may lag queued native input. Bound the old-to-new change, not just the last key. */
        fun spanningSourceEdit(old: String, new: String): SourceReplacement {
            val prefix = matchingPrefix(old, new)
            val suffix = minOf(matchingSuffix(old, new), minOf(old.length, new.length) - prefix)
            return SourceReplacement(prefix, old.length - suffix, new.substring(prefix, new.length - suffix))
        }

        private fun matchingPrefix(a: String, b: String): Int {
            var count = 0
            while (count < minOf(a.length, b.length) && a[count] == b[count]) count++
            return count
        }

        private fun matchingSuffix(a: String, b: String): Int {
            var count = 0
            while (count < minOf(a.length, b.length) && a[a.lastIndex - count] == b[b.lastIndex - count]) count++
            return count
        }

        private data class TaskWindow(val start: Int, val oldEnd: Int, val newEnd: Int)

        // Markdown parses an entire flat task list as a single node. Its independent
        // plain rows still own separate native margins. Prove unchanged boundary
        // rows, including their text/checkbox, before retaining their installed spans.
        private fun plainTaskRows(before: DocumentProjection, after: DocumentProjection, start: Int,
            oldEnd: Int, newEnd: Int, prefix: Int, suffix: Int, sameTail: Boolean): TaskWindow? {
            fun group(projection: DocumentProjection, end: Int): ProjectedNode? = projection.nodes.firstOrNull {
                it.start == start && it.end <= end && (it.end until end).all { at -> projection.text[at] == '\n' }
            }?.takeIf { block ->
                val node = block.node
                node.kind == "unordered_list" && node.marks.isEmpty() && node.projectInline.isEmpty() && node.inlineAtoms.isEmpty() &&
                    node.lines.isNotEmpty() && node.lines.withIndex().all { (index, row) ->
                        row.listStyle == DocumentListStyle.TASK && row.headingLevel == 0 && !row.codeBlock &&
                            row.quoteDepth == 0 && row.indent == 0 && row.projectStyle == null &&
                            row.start == if (index == 0) 0 else node.lines[index - 1].end + 1
                    }
            }
            val a = group(before, oldEnd) ?: return null
            val b = group(after, newEnd) ?: return null
            val rowsA = a.node.lines
            val rowsB = b.node.lines
            fun start(row: DocumentLineStyle) = start + row.start
            fun sameStyle(a: DocumentLineStyle, b: DocumentLineStyle) = a.checked == b.checked && a.end - a.start == b.end - b.start
            var left = 0
            // Do not trim through the changed source row even when visible text is unchanged.
            while (left < minOf(rowsA.lastIndex, rowsB.lastIndex)) {
                val old = rowsA[left]; val next = rowsB[left]
                if (!sameStyle(old, next) || old.start != next.start || start + old.end + 1 > prefix) break
                left++
            }
            var right = 0
            var stopA = oldEnd
            var stopB = newEnd
            if (sameTail) while (right < minOf(rowsA.lastIndex - left, rowsB.lastIndex - left)) {
                val old = rowsA[rowsA.lastIndex - right]; val next = rowsB[rowsB.lastIndex - right]
                val oldAt = start(old); val newAt = start(next)
                // The final zero-width row shares the logical document end with the private cell.
                // Leave that cell in the dirty window if the row is empty.
                if (!sameStyle(old, next) || oldAt == before.text.length || newAt == after.text.length ||
                    before.text.length - oldAt > suffix || before.text.length - oldAt != after.text.length - newAt) break
                stopA = oldAt; stopB = newAt; right++
            }
            return TaskWindow(start(rowsB[left]), stopA, stopB)
        }

        private fun prepareSplice(after: DocumentProjection, new: String, start: Int, oldEnd: Int, end: Int,
            hasTail: Boolean, tailInSuffix: Boolean, fontSize: Float, ink: NativeDocumentSpans.Ink,
            bounded: Boolean = false, partialTaskRows: Boolean = false): NativeProjectionPatch {
            // Keep one character of context on either side for start-of-paragraph
            // and terminator checks. Never create a document-size scratch Editable
            // for a short local edit, nor copy the following text into the splice.
            val origin = if (bounded) (start - 1).coerceAtLeast(0) else 0
            val logicalEnd = if (bounded) minOf(end + 1, after.text.length) else after.text.length
            val prepared = NativeDocumentBuffer(after.text.substring(origin, logicalEnd))
            if (hasTail && (!bounded || end + 1 > after.text.length))
                prepared.replaceLayoutText(prepared.length, prepared.length, NativeDocumentBuffer.MEASUREMENT_CELL.toString(), true)
            val nodes = if (!bounded) after.nodes else after.nodes.asSequence().filter {
                if (it.start == it.end) it.start in start until end else it.end > start && it.start < end
            }.map { it.copy(start = it.start - origin, end = it.end - origin) }.toList()
            NativeDocumentSpans.applyNodes(prepared, nodes, start - origin, end - origin, fontSize, ink,
                exactBounds = true, partialTaskRows = partialTaskRows)
            val chunks = buildList {
                var cursor = start
                while (cursor < end) {
                    var cut = end
                    if (end - cursor > TARGET_BLOCK) {
                        var newline = new.indexOf('\n', cursor + TARGET_BLOCK - 1)
                        while (newline >= 0 && newline + 1 < end) {
                            val boundary = newline + 1
                            // A multiline style or atom must not be clipped into two spans.
                            val localBoundary = boundary - origin
                            if (prepared.getSpans(localBoundary, localBoundary, Any::class.java).none {
                                    prepared.getSpanStart(it) < localBoundary && prepared.getSpanEnd(it) > localBoundary
                                }) { cut = boundary; break }
                            newline = new.indexOf('\n', boundary)
                        }
                    }
                    add(SpannableString(prepared.subSequence(cursor - origin, cut - origin)))
                    cursor = cut
                }
            }
            return NativeProjectionPatch(start, oldEnd, chunks, hasTail, tailInSuffix)
        }
    }
}
