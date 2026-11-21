package com.unarchive.android.editor.session

data class SourceReplacement(val start: Int, val end: Int, val replacement: String) {
    val delta: Int get() = replacement.length - (end - start)
}

object SourceTransactionMapper {
    fun plainTextReplacement(projection: DocumentProjection, start: Int, end: Int, replacement: String, source: String,
        keepEmptyAtxHeading: Boolean = false): SourceReplacement? {
        if (start !in 0..projection.text.length || end !in start..projection.text.length ||
            !isUtf16Boundary(projection.text, start) || !isUtf16Boundary(projection.text, end) || !isWellFormedUtf16(replacement)) return null
        // A visual newline maps to its LF in the projection. An insertion on
        // the empty line before it must not split the authoritative CRLF pair.
        fun eolBoundary(offset: Int) = if (source.getOrNull(offset) == '\n' && source.getOrNull(offset - 1) == '\r') offset - 1 else offset
        var sourceStart = eolBoundary(projection.sourceOffset(start))
        var sourceEnd = eolBoundary(projection.sourceOffset(end, endAffinity = end > start))
        if (start == end) sourceEnd = sourceStart
        var closing = ""
        var opening = ""
        if (start < end) {
            val left = projection.nodes.firstOrNull { !it.node.hidden && start >= it.start && start < it.end }
            val right = projection.nodes.lastOrNull { !it.node.hidden && end > it.start && end <= it.end }
            projection.nodes.forEach { projected ->
                val node = projected.node
                if (node.hidden || node.synthetic) return@forEach
                // Backspacing the last title glyph leaves an empty heading. An explicit
                // selection/cut still owns the whole block, including its Markdown markers.
                val retainedHeading = node.atxBody?.takeIf { keepEmptyAtxHeading && start == projected.start && end == projected.end }
                if (start <= projected.start && end >= projected.end && projected.end > projected.start) {
                    val from = if (retainedHeading == null) 0 else maxOf(retainedHeading.start,
                        node.lines.firstOrNull()?.projectMarkerEnd ?: 0)
                    sourceStart = minOf(sourceStart, node.start + from)
                    sourceEnd = maxOf(sourceEnd, node.start + (retainedHeading?.end ?: node.raw.length))
                }
                // A selected whole styled list line may be only part of its AST root.
                // If the edit empties that line, remove the now-ownerless block marker too.
                if (retainedHeading == null && replacement.isBlank()) node.lines.forEach { line ->
                    if (line.projectMarkerEnd != null && start <= projected.start + line.start &&
                        end >= projected.start + line.end && start < projected.start + line.end) {
                        sourceStart = minOf(sourceStart, node.start + (node.atxBody?.start ?: line.contentSourceStart))
                    }
                }
                node.pairedRanges().forEach { mark ->
                    val a = projected.start + mark.start; val b = projected.start + mark.end
                    if (start <= a && end >= b && start < b && end > a) {
                        sourceStart = minOf(sourceStart, node.start + mark.sourceStart)
                        sourceEnd = maxOf(sourceEnd, node.start + mark.sourceEnd)
                    }
                }
            }
            if (left != null) {
                val localStart = start - left.start
                val localEnd = end - left.start
                val crossed = left.node.pairedRanges().filter { localStart > it.start && localStart < it.end && localEnd >= it.end }
                crossed.sortedBy { it.sourceEnd - it.sourceStart }.forEach { mark ->
                    closing += left.node.raw.substring(mark.contentEnd, mark.sourceEnd)
                    sourceEnd = maxOf(sourceEnd, left.node.start + mark.sourceEnd)
                }
                // The visible end of a paragraph precedes hidden closers. Crossing that
                // structural boundary owns the closers as well, never just half a marker.
                if (start == left.end && end > left.end) sourceStart = minOf(sourceStart, left.node.end)
            }
            if (right != null) {
                val localStart = start - right.start
                val localEnd = end - right.start
                val crossed = right.node.pairedRanges().filter { localStart <= it.start && localEnd > it.start && localEnd < it.end }
                crossed.sortedByDescending { it.sourceEnd - it.sourceStart }.forEach { mark ->
                    opening += right.node.raw.substring(mark.sourceStart, mark.contentStart)
                    sourceStart = minOf(sourceStart, right.node.start + mark.sourceStart)
                }
            }
        }
        if (!isUtf16Boundary(source, sourceStart) || !isUtf16Boundary(source, sourceEnd) || sourceStart > sourceEnd) return null
        val eol = if (source.contains("\r\n")) "\r\n" else "\n"
        val inCode = projection.nodes.any { block -> start >= block.start && end <= block.end &&
            (block.node.kind == "code_fence" || block.node.kind == "code_block" ||
                block.node.marks.any { it.kind == InlineMark.CODE && start >= block.start + it.start && end <= block.start + it.end }) }
        val escaped = buildString {
            replacement.replace("\r\n", "\n").forEach { char ->
                if (!inCode && char in "\\`*_{}[]<>#~|") append('\\')
                if (char == '\n') append(eol) else append(char)
            }
        }
        if ('\n' in escaped && start == end) {
            return lineBreakWithProjectStyle(projection, start, sourceStart, escaped)
        }
        var prefix = closing
        var suffix = opening
        if ('\n' in escaped && start < end) {
            val taggedBlock = projection.nodes.firstOrNull { start >= it.start && end <= it.end &&
                it.node.marks.any { mark -> mark.projectMarker && start > it.start + mark.start && end < it.start + mark.end } }
            val containing = projectInlineAt(projection, start, sourceStart)
            if (taggedBlock != null) {
                val node = taggedBlock.node
                val spans = node.pairedRanges().filter { sourceStart > node.start + it.contentStart && sourceEnd < node.start + it.contentEnd }
                    .sortedBy { it.sourceStart }
                prefix += spans.asReversed().joinToString("") { node.raw.substring(it.contentEnd, it.sourceEnd) }
                suffix = spans.joinToString("") { node.raw.substring(it.sourceStart, it.contentStart) } + suffix
            } else if (containing != null) {
                val (node, span) = containing
                if (sourceStart > node.start + span.contentStart && sourceEnd < node.start + span.contentEnd) {
                    prefix += node.raw.substring(span.contentEnd, span.sourceEnd)
                    suffix = node.raw.substring(span.sourceStart, span.contentStart) + suffix
                }
            }
        }
        if (start < end) {
            val left = projection.nodes.firstOrNull { !it.node.hidden && start >= it.start && start < it.end }
            val right = projection.nodes.lastOrNull { !it.node.hidden && end > it.start && end <= it.end }
            val leftCode = left?.takeIf { it.node.kind == "code_fence" || it.node.kind == "code_block" }
            val rightCode = right?.takeIf { it.node.kind == "code_fence" || it.node.kind == "code_block" }
            if (leftCode != null && rightCode != leftCode) {
                val surviving = leftCode.node.text.substring(0, start - leftCode.start)
                sourceStart = leftCode.node.start
                prefix = inlineCodeLines(surviving, eol)
            }
            if (rightCode != null && leftCode != rightCode) {
                val surviving = rightCode.node.text.substring(end - rightCode.start)
                sourceEnd = rightCode.node.end
                suffix = inlineCodeLines(surviving, eol)
            }
        }
        return SourceReplacement(sourceStart, sourceEnd, prefix + escaped + suffix)
    }

    private val dashRule = Regex(" {0,3}-{3,}[ \\t]*")

    /** Keep an existing thematic break if a plain edit above it would turn it into a Setext underline. */
    internal fun preserveFollowingDivider(projection: DocumentProjection, source: String, patch: SourceReplacement): SourceReplacement? {
        // The existing rule must start at the next physical line, or directly at the suffix
        // after an edit that supplies its own newline. Never search past the neighboring line.
        var edge = patch.end
        while (source.getOrNull(edge) == ' ' || source.getOrNull(edge) == '\t') edge++
        if (source.getOrNull(edge) == '\r' && source.getOrNull(edge + 1) == '\n') edge++
        val lineStart = if (source.getOrNull(edge) == '\n') edge + 1
            else if (patch.replacement.endsWith('\n')) patch.end else return null
        val lineEnd = source.indexOf('\n', lineStart).let { if (it < 0) source.length else it }
        val contentEnd = if (lineEnd > lineStart && source[lineEnd - 1] == '\r') lineEnd - 1 else lineEnd
        if (source.getOrNull(lineStart) !in listOf(' ', '-')) return null
        val raw = source.substring(lineStart, contentEnd)
        if (!dashRule.matches(raw)) return null
        val delimiterStart = lineStart + raw.indexOf('-')
        val divider = projection.nodes.firstOrNull { block ->
            val node = block.node
            node.atomic?.kind == "divider" && node.start in lineStart..delimiterStart && node.end <= contentEnd
        } ?: return null
        // Change only the delimiter characters; preserve blank lines, CRLF and surrounding bytes.
        val dashes = raw.dropWhile { it == ' ' }.takeWhile { it == '-' }.length
        val end = delimiterStart + dashes
        if (end > divider.node.end || end > contentEnd) return null
        return patch.copy(end = end, replacement = patch.replacement + source.substring(patch.end, delimiterStart) + "*".repeat(dashes))
    }

    /** A physical line break cannot be stored inside a single-line project span. */
    internal fun lineBreakWithProjectStyle(projection: DocumentProjection, caret: Int, offset: Int, lineBreak: String): SourceReplacement {
        val taggedBlock = projection.nodes.firstOrNull { block -> caret in block.start..block.end &&
            block.node.marks.any { it.projectMarker && caret - block.start in it.start..it.end } }
        if (taggedBlock != null) {
            val node = taggedBlock.node
            val local = caret - taggedBlock.start
            val ranges = node.pairedRanges().filter { local in it.start..it.end }.sortedBy { it.sourceStart }
            // Split from the innermost tag out, then reopen from the outside in.
            val starting = ranges.filter { it.start == local }
            val ending = ranges.filter { it.end == local }
            val active = ranges.filter { local > it.start && local < it.end }
            val at = starting.minOfOrNull { node.start + it.sourceStart }
                ?: ending.maxOfOrNull { node.start + it.sourceEnd } ?: offset
            val close = active.asReversed().joinToString("") { node.raw.substring(it.contentEnd, it.sourceEnd) }
            val open = active.joinToString("") { node.raw.substring(it.sourceStart, it.contentStart) }
            return SourceReplacement(at, at, close + lineBreak + open)
        }
        val (node, span) = projectInlineAt(projection, caret, offset) ?: return SourceReplacement(offset, offset, lineBreak)
        val position = when (offset) {
            node.start + span.contentStart -> node.start + span.sourceStart
            node.start + span.contentEnd -> node.start + span.sourceEnd
            else -> offset
        }
        val replacement = if (position != offset) lineBreak else
            node.raw.substring(span.contentEnd, span.sourceEnd) + lineBreak + node.raw.substring(span.sourceStart, span.contentStart)
        return SourceReplacement(position, position, replacement)
    }

    private fun projectInlineAt(projection: DocumentProjection, caret: Int, offset: Int): Pair<DocumentNode, ProjectInlineRange>? {
        val block = projection.nodes.firstOrNull { it.node.projectInline.isNotEmpty() && caret in it.start..it.end } ?: return null
        val local = offset - block.node.start
        return block.node.projectInline.firstOrNull { caret - block.start in it.start..it.end && local in it.contentStart..it.contentEnd }
            ?.let { block.node to it }
    }

    private fun inlineCodeLines(text: String, eol: String): String = text.split('\n').joinToString(eol) { line ->
        if (line.isEmpty()) "" else {
            val delimiter = "`".repeat((Regex("`+").findAll(line).maxOfOrNull { it.value.length } ?: 0) + 1)
            val padded = if (line.startsWith('`') || line.endsWith('`') || line.startsWith(' ') && line.endsWith(' ')) " $line " else line
            delimiter + padded + delimiter
        }
    }
}

internal fun isUtf16Boundary(text: String, offset: Int): Boolean = offset in 0..text.length &&
    !(offset > 0 && offset < text.length && text[offset - 1].isHighSurrogate() && text[offset].isLowSurrogate())

internal fun isWellFormedUtf16(text: String): Boolean {
    var index = 0
    while (index < text.length) {
        if (text[index].isLowSurrogate()) return false
        if (text[index].isHighSurrogate()) {
            if (index + 1 >= text.length || !text[index + 1].isLowSurrogate()) return false
            index++
        }
        index++
    }
    return true
}
