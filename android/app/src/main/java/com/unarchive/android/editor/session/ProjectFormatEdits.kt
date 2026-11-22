package com.unarchive.android.editor.session

import java.util.Locale
import java.util.regex.Pattern

sealed interface StyleValue<out T> {
    data class Uniform<T>(val value: T) : StyleValue<T>
    data object Mixed : StyleValue<Nothing>
    data object Unavailable : StyleValue<Nothing>
}

internal val defaultProjectInline = ProjectInlineStyle(false, null, null)
internal val defaultProjectBlock = ProjectBlockStyle(ProjectAlignment.LEFT, 0)

/** One dialect writer for selection edits and committed input. Default values have no source syntax. */
internal object ProjectFormatWriter {
    const val CLOSE = "</span>"

    fun inlineOpen(style: ProjectInlineStyle): String = if (style == defaultProjectInline) "" else buildString {
        append("<span data-unarchive-inline=\"v1")
        if (style.underline) append(";u")
        style.foreground?.let { append(";fg=").append(it.name.lowercase(Locale.ROOT)) }
        style.highlight?.let { append(";bg=").append(it.name.lowercase(Locale.ROOT)) }
        append("\">")
    }

    fun wrap(body: String, style: ProjectInlineStyle): String = if (style == defaultProjectInline || body.isBlank()) body
        else inlineOpen(style) + body + CLOSE

    fun block(style: ProjectBlockStyle): String = if (style == defaultProjectBlock) "" else buildString {
        append("<span data-unarchive-block=\"v1")
        if (style.alignment != ProjectAlignment.LEFT) append(";align=").append(style.alignment.name.lowercase(Locale.ROOT))
        if (style.indent != 0) append(";indent=").append(style.indent)
        append("\"></span>")
    }
}

internal object ProjectFormatEdits {
    private val grapheme = Pattern.compile("\\X")
    private val paragraphKinds = setOf("paragraph", "ordered_list", "unordered_list", "block_quote")

    private data class Segment(val a: Int, val b: Int, val range: ProjectInlineRange? = null) {
        val style get() = range?.style ?: defaultProjectInline
    }
    private data class BlockTarget(val node: DocumentNode, val line: DocumentLineStyle) {
        val style get() = line.projectStyle ?: defaultProjectBlock
        val start get() = node.atxBody?.start ?: line.contentSourceStart
    }

    fun inlineValues(session: DocumentSession, selection: DocumentSelection): List<ProjectInlineStyle> {
        val projection = session.projection
        if (!isUtf16Boundary(projection.text, selection.anchor) || !isUtf16Boundary(projection.text, selection.focus)) return emptyList()
        if (selection.isCollapsed) {
            val block = caretNode(projection, selection.anchor)
            val offset = selection.anchor - (block?.start ?: selection.anchor)
            if (block != null && !inlineAllowed(block.node, offset, offset)) return emptyList()
            val pending = session.projectTypingInline.takeIf { selection == session.selection }
            return listOf(pending ?: inlineAt(projection, selection.anchor))
        }
        return collectInline(projection, selection)?.flatMap { (block, pieces) ->
            pieces.filter { meaningful(block.node.text, it.a, it.b) }.map { it.style }
        }.orEmpty()
    }

    fun blockValues(session: DocumentSession, selection: DocumentSelection): List<ProjectBlockStyle> =
        blockTargets(session.projection, selection)?.map { it.style }?.takeIf { it.isNotEmpty() }
            ?: if (selection.isCollapsed && emptyEditableLine(session.projection, selection.anchor)) {
                listOf(session.projectTypingBlock.takeIf { selection == session.selection } ?: defaultProjectBlock)
            } else emptyList()

    fun changeInline(session: DocumentSession, selection: DocumentSelection, barrier: Boolean,
        transform: (ProjectInlineStyle) -> ProjectInlineStyle): SessionResult {
        if (selection.isCollapsed) {
            val current = inlineValues(session, selection).singleOrNull() ?: return SessionResult.Rejected("project-inline-range")
            session.setProjectTypingInline(transform(current))
            return SessionResult.Unchanged
        }
        val patches = mutableListOf<SourceReplacement>()
        val targets = collectInline(session.projection, selection) ?: return SessionResult.Rejected("project-inline-range")
        val expected = targets.associate { (block, segments) ->
            block.start to segments.mapNotNull {
                if (!meaningful(block.node.text, it.a, it.b)) null else Triple(it.a, it.b, transform(it.style))
            }
        }
        if (expected.values.all { it.isEmpty() }) return SessionResult.Rejected("project-inline-range")
        for ((block, segments) in targets) {
            val node = block.node
            for (part in segments) {
                if (!meaningful(node.text, part.a, part.b)) continue
                val next = transform(part.style)
                if (next == part.style) continue
                val old = part.range
                if (old == null) {
                    val start = openAt(node, part.a)
                    val end = node.characterSources[part.b - 1] + 1
                    patches += SourceReplacement(node.start + start, node.start + end,
                        ProjectFormatWriter.wrap(node.raw.substring(start, end), next))
                } else {
                    val start = if (part.a == old.start) old.contentStart else openAt(node, part.a)
                    val end = if (part.b == old.end) old.contentEnd else openAt(node, part.b)
                    val pieces = listOf(
                        ProjectFormatWriter.wrap(node.raw.substring(old.contentStart, start), old.style),
                        ProjectFormatWriter.wrap(node.raw.substring(start, end), next),
                        ProjectFormatWriter.wrap(node.raw.substring(end, old.contentEnd), old.style),
                    )
                    patches += SourceReplacement(node.start + old.sourceStart, node.start + old.sourceEnd, pieces.joinToString(""))
                }
            }
        }
        return apply(session, patches, selection, barrier) { updated ->
            val live = hits(updated, selection).filter { it.start < it.end }.associateBy { it.start }
            expected.all { (start, ranges) ->
                val node = live[start]?.node ?: return@all ranges.isEmpty()
                ranges.all { (a, b, style) -> segments(node, a, b).all { part ->
                    !meaningful(node.text, part.a, part.b) || part.style == style
                } }
            }
        }
    }

    fun changeBlock(session: DocumentSession, selection: DocumentSelection, barrier: Boolean,
        transform: (ProjectBlockStyle) -> ProjectBlockStyle): SessionResult {
        if (selection.isCollapsed && emptyLine(session.projection.text, selection.anchor)) {
            if (!emptyEditableLine(session.projection, selection.anchor)) return SessionResult.Rejected("project-block-range")
            session.setProjectTypingBlock(transform(session.projectTypingBlock ?: defaultProjectBlock))
            return SessionResult.Unchanged
        }
        val targets = blockTargets(session.projection, selection)?.takeIf { it.isNotEmpty() }
            ?: return SessionResult.Rejected("project-block-range")
        val expected = targets.map { transform(it.style) }
        val patches = targets.zip(expected).mapNotNull { (target, next) ->
            if (target.style == next) null else SourceReplacement(target.node.start + target.start,
                target.node.start + (target.line.projectMarkerEnd ?: target.start), ProjectFormatWriter.block(next))
        }
        return apply(session, patches, selection, barrier) { updated -> blockTargets(updated, selection)?.map { it.style } == expected }
    }

    private fun apply(session: DocumentSession, patches: List<SourceReplacement>, selection: DocumentSelection, barrier: Boolean,
        stylesMatch: (DocumentProjection) -> Boolean): SessionResult {
        if (patches.isEmpty()) return SessionResult.Unchanged
        val ordered = patches.sortedBy { it.start }
        if (ordered.zipWithNext().any { (left, right) -> left.end > right.start }) return SessionResult.Rejected("project-overlap")
        val start = ordered.first().start
        val end = ordered.last().end
        val patched = buildString {
            var cursor = start
            for (piece in ordered) {
                append(session.source, cursor, piece.start)
                append(piece.replacement)
                cursor = piece.end
            }
        }
        val previous = session.projection
        return session.replaceProjectStyles(SourceReplacement(start, end, patched), selection, barrier) { updated ->
            // A decoration cannot alter the note's text or existing Markdown meaning.
            previous.text == updated.text && sameMarkdown(previous, updated) && stylesMatch(updated)
        }
    }

    private fun sameMarkdown(before: DocumentProjection, after: DocumentProjection): Boolean =
        before.nodes.size == after.nodes.size && before.nodes.indices.all { i ->
            val left = before.nodes[i].node; val right = after.nodes[i].node
            left === right || (left.kind == right.kind && left.headingLevel == right.headingLevel && left.atomic == right.atomic &&
                left.inlineAtoms.map { Triple(it.start, it.end, it.node) } == right.inlineAtoms.map { Triple(it.start, it.end, it.node) } &&
                left.marks.map { listOf(it.kind, it.start, it.end, it.destination) } == right.marks.map { listOf(it.kind, it.start, it.end, it.destination) } &&
                left.lines.map { it.copy(sourceStart = 0, contentSourceStart = 0, projectStyle = null, projectMarkerEnd = null) } ==
                    right.lines.map { it.copy(sourceStart = 0, contentSourceStart = 0, projectStyle = null, projectMarkerEnd = null) })
        }

    private fun collectInline(projection: DocumentProjection, selection: DocumentSelection): List<Pair<ProjectedNode, List<Segment>>>? {
        if (!isUtf16Boundary(projection.text, selection.start) || !isUtf16Boundary(projection.text, selection.end)) return null
        return buildList {
            for (block in hits(projection, selection)) {
                val a = maxOf(selection.start, block.start) - block.start
                val b = minOf(selection.end, block.end) - block.start
                val node = block.node
                if (!inlineAllowed(node, a, b) || !graphemeBoundary(node.text, a) || !graphemeBoundary(node.text, b)) return null
                val rows = mutableListOf<Segment>()
                var start = a
                while (start < b) {
                    val end = node.text.indexOf('\n', start).let { if (it < 0) b else minOf(it, b) }
                    rows += segments(node, start, end)
                    start = end + 1
                }
                add(block to rows)
            }
        }
    }

    private fun segments(node: DocumentNode, a: Int, b: Int): List<Segment> = buildList {
        var cursor = a
        val marks = node.projectInline
        var left = 0
        var right = marks.size
        while (left < right) {
            val mid = (left + right) ushr 1
            if (marks[mid].end <= a) left = mid + 1 else right = mid
        }
        for (index in left until marks.size) {
            val mark = marks[index]
            if (mark.start >= b) break
            if (cursor < mark.start) add(Segment(cursor, mark.start))
            val end = minOf(b, mark.end)
            add(Segment(maxOf(cursor, mark.start), end, mark))
            cursor = end
        }
        if (cursor < b) add(Segment(cursor, b))
    }

    private fun blockTargets(projection: DocumentProjection, selection: DocumentSelection): List<BlockTarget>? = buildList {
        for (block in hits(projection, selection)) {
            val node = block.node
            if (!supported(node)) return null
            val a = selection.start - block.start; val b = selection.end - block.start
            var owner: DocumentLineStyle? = null
            for (line in node.lines) {
                if (owner == null || line.listStyle != null) owner = line
                val hit = if (selection.isCollapsed) a in line.start..line.end else a < line.end && b > line.start
                if (hit && meaningful(node.text, owner.start, owner.end)) {
                    val item = BlockTarget(node, owner)
                    if (lastOrNull() != item) add(item)
                }
            }
        }
    }

    private fun hits(projection: DocumentProjection, selection: DocumentSelection): List<ProjectedNode> =
        if (selection.isCollapsed) listOfNotNull(caretNode(projection, selection.anchor)) else
            projection.nodes.filter { !it.node.hidden && selection.start < it.end && selection.end > it.start }

    private fun caretNode(projection: DocumentProjection, at: Int) = projection.nodes.firstOrNull {
        !it.node.hidden && at >= it.start && at <= it.end
    }

    private fun inlineAllowed(node: DocumentNode, a: Int, b: Int): Boolean = supported(node) &&
        node.inlineAtoms.none { if (a == b) a in it.start until it.end else a < it.end && b > it.start } &&
        node.marks.none { it.kind == InlineMark.CODE && (if (a == b) a in it.start..it.end else a < it.end && b > it.start) }

    private fun supported(node: DocumentNode) = !node.synthetic && node.atomic == null &&
        (node.kind in paragraphKinds || node.headingLevel in 1..6)

    private fun meaningful(text: String, a: Int, b: Int) = (a until b).any { !text[it].isWhitespace() }

    internal fun emptyEditableLine(projection: DocumentProjection, caret: Int) =
        emptyLine(projection.text, caret) && caretNode(projection, caret)?.node?.let(::supported) != false

    private fun emptyLine(text: String, caret: Int) = caret in 0..text.length &&
        (caret == 0 || text[caret - 1] == '\n') && (caret == text.length || text[caret] == '\n')

    private fun graphemeBoundary(text: String, offset: Int): Boolean {
        if (offset == 0 || offset == text.length || text[offset] == '\n' || text[offset - 1] == '\n') return true
        val lineStart = text.lastIndexOf('\n', offset - 1) + 1
        val lineEnd = text.indexOf('\n', offset).let { if (it < 0) text.length else it }
        val matcher = grapheme.matcher(text).region(lineStart, lineEnd)
        while (matcher.find()) if (matcher.end() >= offset) return matcher.end() == offset
        return false
    }

    private fun openAt(node: DocumentNode, offset: Int): Int {
        val raw = node.characterSources[offset]
        var first = raw
        while (first > 0 && node.raw[first - 1] == '\\') first--
        return if ((raw - first) % 2 == 1) raw - 1 else raw
    }

    internal fun inlineAt(projection: DocumentProjection, caret: Int): ProjectInlineStyle {
        val block = caretNode(projection, caret) ?: return defaultProjectInline
        val source = projection.sourceOffset(caret) - block.node.start
        return block.node.projectInline.firstOrNull { source in it.contentStart..it.contentEnd }?.style
            ?: block.node.projectInline.lastOrNull { projection.text.getOrNull(caret) == '\n' &&
                caret - block.start == it.end }?.style ?: defaultProjectInline
    }

    /** Apply a pending inline override without nesting spans or creating empty markers. */
    internal fun decorateInput(projection: DocumentProjection, caret: Int, patch: SourceReplacement,
        inline: ProjectInlineStyle?, blockStyle: ProjectBlockStyle?, visibleInput: String): Pair<SourceReplacement, Int> {
        if (patch.start != patch.end || visibleInput.isBlank() || '\n' in visibleInput) return patch to 0
        val node = caretNode(projection, caret)?.node
        val inherited = node?.projectInline?.firstOrNull { patch.start - node.start in it.contentStart..it.contentEnd }
        var prefix = ""
        var suffix = ""
        var at = patch.start
        if (inline != null && inherited?.style != inline) {
            if (inherited != null) {
                when (at - node.start) {
                    inherited.contentStart -> at = node.start + inherited.sourceStart
                    inherited.contentEnd -> at = node.start + inherited.sourceEnd
                    else -> {
                        prefix = ProjectFormatWriter.CLOSE
                        suffix = ProjectFormatWriter.inlineOpen(inherited.style)
                    }
                }
            }
            if (inline != defaultProjectInline) {
                prefix += ProjectFormatWriter.inlineOpen(inline)
                suffix = ProjectFormatWriter.CLOSE + suffix
            }
        }
        if (blockStyle != null) prefix = ProjectFormatWriter.block(blockStyle) + prefix
        return SourceReplacement(at, at, prefix + patch.replacement + suffix) to (at - patch.start + prefix.length)
    }
}
