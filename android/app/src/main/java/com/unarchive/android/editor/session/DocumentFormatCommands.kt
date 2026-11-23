package com.unarchive.android.editor.session

import com.unarchive.android.editor.NoteLinkPolicy

enum class DocumentListStyle { UNORDERED, ORDERED, TASK }
enum class FormatCoverage { OFF, ON, MIXED }
data class SelectionFormatState(
    val marks: Map<InlineMark, FormatCoverage> = emptyMap(),
    val headingLevel: Int? = 0, val listStyle: DocumentListStyle? = null,
    val quote: Boolean = false, val codeBlock: Boolean = false,
    val underline: StyleValue<Boolean> = StyleValue.Unavailable,
    val foreground: StyleValue<ProjectForeground?> = StyleValue.Unavailable,
    val highlight: StyleValue<ProjectHighlight?> = StyleValue.Unavailable,
    val alignment: StyleValue<ProjectAlignment> = StyleValue.Unavailable,
    val indent: StyleValue<Int> = StyleValue.Unavailable,
    val canIndent: Boolean = false, val canOutdent: Boolean = false,
    val listCoverage: StyleValue<DocumentListStyle?> = StyleValue.Unavailable,
    val headingMixed: Boolean = false,
    val canBold: Boolean = true,
)

sealed interface DocumentFormatCommand {
    data class SetBlockStyle(val level: Int) : DocumentFormatCommand
    data class ToggleMark(val mark: InlineMark) : DocumentFormatCommand
    data object ToggleUnderline : DocumentFormatCommand
    data class SetForeground(val color: ProjectForeground?) : DocumentFormatCommand
    data class SetHighlight(val color: ProjectHighlight?) : DocumentFormatCommand
    data class SetAlignment(val alignment: ProjectAlignment) : DocumentFormatCommand
    data class ChangeIndent(val increase: Boolean) : DocumentFormatCommand
    data class SetList(val style: DocumentListStyle) : DocumentFormatCommand
    data object ToggleTask : DocumentFormatCommand
    data class ToggleTaskAt(val target: DocumentTaskTarget) : DocumentFormatCommand
    data object SetQuote : DocumentFormatCommand
    data object SetCodeBlock : DocumentFormatCommand
    data object InsertDivider : DocumentFormatCommand
    data class SetLink(val destination: String, val label: String? = null) : DocumentFormatCommand
    data object RemoveLink : DocumentFormatCommand
    data object Enter : DocumentFormatCommand
    data object Backspace : DocumentFormatCommand
    data object ApplyShortcut : DocumentFormatCommand
    data class ReplaceSelection(val text: String, val markdown: Boolean = false, val origin: EditOrigin = EditOrigin.PASTE) : DocumentFormatCommand
}

/** Commands create source-range transactions; spans are a consequence of parsing the result. */
object DocumentFormatCommands {
    private val visibleGrapheme = java.util.regex.Pattern.compile("\\X")
    fun selectionState(session: DocumentSession, selection: DocumentSelection = session.selection): SelectionFormatState {
        val projected = session.projection
        val blocks = selectedNodes(projected, selection)
        val marks = InlineMark.entries.associateWith { kind ->
            if (selection.isCollapsed) {
                val explicit = session.typingMarks
                if (kind != InlineMark.LINK && explicit != null) {
                    if (kind in explicit) FormatCoverage.ON else FormatCoverage.OFF
                } else if (blocks.any { block -> block.node.marks.any { it.kind == kind && selection.anchor >= block.start + it.start && selection.anchor <= block.start + it.end } }) FormatCoverage.ON
                else FormatCoverage.OFF
            } else {
                val intervals = blocks.flatMap { block -> block.node.marks.filter { it.kind == kind }.map { block.start + it.start until block.start + it.end } }
                val ranges = visibleRanges(projected, selection)
                val length = ranges.sumOf { it.last + 1 - it.first }
                val covered = ranges.sumOf { range ->
                    (range.first..range.last).count { offset -> intervals.any { offset in it } }
                }
                when { covered == 0 -> FormatCoverage.OFF; covered == length && length > 0 -> FormatCoverage.ON; else -> FormatCoverage.MIXED }
            }
        }
        val sourceStart = projected.sourceOffset(selection.start)
        val sourceEnd = projected.sourceOffset(selection.end, selection.end > selection.start)
        val lines = selectedLines(session.source, sourceStart, sourceEnd)
        val levels = blocks.filter { it.node.atomic == null }.flatMap { headingLevels(it, selection) }.distinct()
        val lists = lines.map { parsePrefix(it.text).listStyle }.distinct()
        val inlineStyles = ProjectFormatEdits.inlineValues(session, selection)
        val blockStyles = ProjectFormatEdits.blockValues(session, selection)
        val level = levels.singleOrNull() ?: if (levels.isEmpty() && selection.isCollapsed &&
            ProjectFormatEdits.emptyEditableLine(projected, selection.anchor)) 0 else null
        return SelectionFormatState(marks, level, lists.singleOrNull(),
            lines.isNotEmpty() && lines.all { parsePrefix(it.text).quote.isNotEmpty() },
            blocks.isNotEmpty() && blocks.all { it.node.kind == "code_fence" || it.node.kind == "code_block" },
            underline = inlineStyles.styleValue { it.underline }, foreground = inlineStyles.styleValue { it.foreground },
            highlight = inlineStyles.styleValue { it.highlight }, alignment = blockStyles.styleValue { it.alignment },
            indent = blockStyles.styleValue { it.indent }, canIndent = blockStyles.any { it.indent < 4 },
            canOutdent = blockStyles.any { it.indent > 0 }, listCoverage = lists.styleValue { it },
            headingMixed = levels.size > 1, canBold = allowsBold(blocks, selection))
    }

    private inline fun <T, R> List<T>.styleValue(map: (T) -> R): StyleValue<R> {
        if (isEmpty()) return StyleValue.Unavailable
        val first = map(first())
        return if (all { map(it) == first }) StyleValue.Uniform(first) else StyleValue.Mixed
    }

    fun execute(session: DocumentSession, command: DocumentFormatCommand,
        selection: DocumentSelection = session.selection, allowHistoryBarrier: Boolean = false): SessionResult {
        if (command is DocumentFormatCommand.ToggleTaskAt) return session.toggleTaskAt(command.target)
        if (command == DocumentFormatCommand.ApplyShortcut) return executeVisible(session, command, selection, allowHistoryBarrier)
        return session.withHeadingEdits(selection) { executeVisible(session, command, it, allowHistoryBarrier) }
    }

    private fun executeVisible(session: DocumentSession, command: DocumentFormatCommand,
        selection: DocumentSelection, allowHistoryBarrier: Boolean): SessionResult {
        if (command == DocumentFormatCommand.ToggleMark(InlineMark.BOLD) &&
            !allowsBold(selectedNodes(session.projection, selection), selection)) return SessionResult.Rejected("heading-bold-unavailable")
        session.updateSelection(selection)
        if (command != DocumentFormatCommand.ApplyShortcut) session.endInputGroup()
        return when (command) {
            DocumentFormatCommand.ToggleUnderline -> {
                val current = ProjectFormatEdits.inlineValues(session, selection)
                val enabled = !current.all { it.underline }
                ProjectFormatEdits.changeInline(session, selection, allowHistoryBarrier) { it.copy(underline = enabled) }
            }
            is DocumentFormatCommand.SetForeground -> ProjectFormatEdits.changeInline(session, selection, allowHistoryBarrier) {
                it.copy(foreground = command.color)
            }
            is DocumentFormatCommand.SetHighlight -> ProjectFormatEdits.changeInline(session, selection, allowHistoryBarrier) {
                it.copy(highlight = command.color)
            }
            is DocumentFormatCommand.SetAlignment -> ProjectFormatEdits.changeBlock(session, selection, allowHistoryBarrier) {
                it.copy(alignment = command.alignment)
            }
            is DocumentFormatCommand.ChangeIndent -> ProjectFormatEdits.changeBlock(session, selection, allowHistoryBarrier) {
                it.copy(indent = (it.indent + if (command.increase) 1 else -1).coerceIn(0, 4))
            }
            is DocumentFormatCommand.ToggleMark -> toggleMark(session, selection, command.mark, allowHistoryBarrier)
            is DocumentFormatCommand.SetBlockStyle -> {
                require(command.level in 0..6)
                applyBlockFormat(session, selection, allowHistoryBarrier, BlockFormat.Heading(command.level))
            }
            is DocumentFormatCommand.SetList ->
                applyBlockFormat(session, selection, allowHistoryBarrier, BlockFormat.ListStyle(command.style))
            is DocumentFormatCommand.ToggleTaskAt -> error("Task target must bypass selection transforms")
            DocumentFormatCommand.ToggleTask -> transformLines(session, selection, allowHistoryBarrier) { line, _ ->
                val prefix = parsePrefix(line)
                if (prefix.listStyle == DocumentListStyle.TASK) line.replaceFirst(Regex("\\[([ xX])]"), if (prefix.checked) "[ ]" else "[x]")
                else line
            }
            DocumentFormatCommand.SetQuote -> {
                val remove = selectionState(session, selection).quote
                transformLines(session, selection, allowHistoryBarrier) { line, _ ->
                    if (remove) line.replaceFirst(Regex("^ {0,3}>[ \\t]?"), "") else "> $line"
                }
            }
            DocumentFormatCommand.SetCodeBlock -> setCodeBlock(session, selection, allowHistoryBarrier)
            DocumentFormatCommand.InsertDivider -> {
                val offset = session.projection.sourceOffset(selection.start)
                val source = session.source
                val adjacent = selectedNodes(session.projection, DocumentSelection(selection.start)).flatMap { block ->
                    block.node.pairedRanges().filter { block.start + it.end == selection.start }.map { block.node.start + it.sourceEnd }
                }.maxOrNull() ?: offset
                val mapped = maxOf(adjacent, offset)
                val at = if (source.getOrNull(mapped) == '\n' && source.getOrNull(mapped - 1) == '\r') mapped - 1 else mapped
                val newline = eol(source)
                val separator = newline.repeat(2)
                val prefix = if (at == 0 || source.regionMatches(at - separator.length, separator, 0, separator.length)) "" else separator
                // The first newline ends the rule; the second leaves a writable body row
                // even when the following source begins with another block/hidden marker.
                val replacement = prefix + "***" + separator
                session.replaceSource(at, at, replacement, EditOrigin.FORMAT,
                    selectionBefore = selection, allowHistoryBarrier = allowHistoryBarrier, revealHeadingEdits = false,
                    selectionAfterSourceOffset = at + prefix.length + 3 + newline.length)
            }
            is DocumentFormatCommand.SetLink -> setLink(session, selection, command, allowHistoryBarrier)
            DocumentFormatCommand.RemoveLink -> removeLink(session, selection, allowHistoryBarrier)
            DocumentFormatCommand.Enter -> enter(session, selection, allowHistoryBarrier)
            DocumentFormatCommand.Backspace -> backspace(session, selection, allowHistoryBarrier)
            DocumentFormatCommand.ApplyShortcut -> applyShortcut(session, selection, allowHistoryBarrier)
            is DocumentFormatCommand.ReplaceSelection -> {
                if (command.markdown) {
                    val start = session.projection.sourceOffset(selection.start)
                    val end = session.projection.sourceOffset(selection.end, selection.end > selection.start)
                    applyPatches(session, listOf(SourceReplacement(start, end, command.text)), selection, allowHistoryBarrier, command.origin)
                } else session.replaceProjectedRange(selection.start, selection.end, command.text, selection,
                    DocumentSelection(selection.start + command.text.length), origin = command.origin, allowHistoryBarrier = allowHistoryBarrier)
            }
        }
    }

    private fun toggleMark(session: DocumentSession, selection: DocumentSelection, kind: InlineMark, barrier: Boolean): SessionResult {
        if (kind == InlineMark.LINK) return SessionResult.Rejected("use-link-command")
        if (selection.isCollapsed) {
            val active = selectionState(session, selection).marks.filterValues { it == FormatCoverage.ON }.keys - InlineMark.LINK
            session.setTypingMarks(if (kind in active) active - kind else active + kind)
            return SessionResult.Unchanged
        }
        val before = session.projection
        val blocks = selectedNodes(before, selection).filter { it.node.atomic == null }
        val remove = selectionState(session, selection).marks[kind] == FormatCoverage.ON
        val fallback = ProjectFormatMarkup.markTags(kind)
        fun attempt(tags: Pair<String, String>?): SessionResult {
            val patches = mutableListOf<SourceReplacement>()
            for (block in blocks) {
                val a = (selection.start - block.start).coerceAtLeast(0)
                val b = (selection.end - block.start).coerceAtMost(block.node.text.length)
                if (a >= b) continue
                val marks = block.node.marks.filter { it.kind == kind && it.end > a && it.start < b }
                fun offset(local: Int, end: Boolean = false): Int = before.sourceOffset(block.start + local, end)
                if (remove) {
                    marks.forEach { mark ->
                        val start = maxOf(a, mark.start); val end = minOf(b, mark.end)
                        val opening = block.node.raw.substring(mark.sourceStart, mark.contentStart)
                        val closing = block.node.raw.substring(mark.contentEnd, mark.sourceEnd)
                        if (start == mark.start) patches += SourceReplacement(block.node.start + mark.sourceStart, block.node.start + mark.contentStart, "")
                        else patches += SourceReplacement(offset(start), offset(start), closing)
                        if (end == mark.end) patches += SourceReplacement(block.node.start + mark.contentEnd, block.node.start + mark.sourceEnd, "")
                        else patches += SourceReplacement(offset(end, true), offset(end, true), opening)
                    }
                } else {
                    val start = minOf(a, marks.minOfOrNull { it.start } ?: a)
                    val end = maxOf(b, marks.maxOfOrNull { it.end } ?: b)
                    marks.forEach { mark ->
                        patches += SourceReplacement(block.node.start + mark.sourceStart, block.node.start + mark.contentStart, "")
                        patches += SourceReplacement(block.node.start + mark.contentEnd, block.node.start + mark.sourceEnd, "")
                    }
                    val raw = session.source.substring(offset(start), offset(end, true))
                    val delimiter = delimiter(kind, raw)
                    val s = minOf(offset(start), marks.minOfOrNull { it.sourceStart + block.node.start } ?: Int.MAX_VALUE)
                    val e = maxOf(offset(end, true), marks.maxOfOrNull { it.sourceEnd + block.node.start } ?: Int.MIN_VALUE)
                    patches += SourceReplacement(s, s, tags?.first ?: delimiter)
                    patches += SourceReplacement(e, e, tags?.second ?: delimiter)
                }
            }
            return applyPatches(session, patches, selection, barrier, acceptsProjection = fallback?.let {
                { updated -> preservesInlineComposition(before, updated, selection, kind, adding = !remove) }
            })
        }
        val result = attempt(null)
        // Native Markdown is preferred. A rejected speculative parse never enters history.
        return if (!remove && fallback != null && result == SessionResult.Rejected("project-style-projection-mismatch")) {
            attempt(fallback)
        } else result
    }

    private fun preservesInlineComposition(before: DocumentProjection, after: DocumentProjection,
        selection: DocumentSelection, kind: InlineMark, adding: Boolean): Boolean {
        if (before.text != after.text || before.nodes.size != after.nodes.size) return false
        return before.nodes.zip(after.nodes).all { (old, next) ->
            if (old.start != next.start || old.end != next.end || old.node.kind != next.node.kind) return@all false
            if (old.node === next.node || old.node.shifted(next.node.start - old.node.start) == next.node) return@all true
            val otherMarks = { node: DocumentNode ->
                node.marks.filter { it.kind != kind }.map { listOf(it.kind, it.start, it.end, it.destination) }.toSet()
            }
            val decorations = { node: DocumentNode -> node.projectInline.map { Triple(it.start, it.end, it.style) } }
            if (otherMarks(old.node) != otherMarks(next.node) || decorations(old.node) != decorations(next.node) ||
                old.node.headingLevel != next.node.headingLevel || old.node.atomic != next.node.atomic ||
                old.node.lines.map { it.copy(sourceStart = 0, contentSourceStart = 0, projectMarkerEnd = null) } !=
                next.node.lines.map { it.copy(sourceStart = 0, contentSourceStart = 0, projectMarkerEnd = null) }) return@all false
            val oldMarks = old.node.marks.filter { it.kind == kind }
            val newMarks = next.node.marks.filter { it.kind == kind }
            old.node.text.indices.all { i ->
                if (old.node.text[i].isWhitespace()) true
                else {
                    val expected = if (old.start + i in selection.start until selection.end) adding
                        else oldMarks.any { i in it.start until it.end }
                    newMarks.any { i in it.start until it.end } == expected
                }
            }
        }
    }

    private fun setCodeBlock(session: DocumentSession, selection: DocumentSelection, barrier: Boolean): SessionResult {
        val blocks = selectedNodes(session.projection, selection)
        if (blocks.size == 1 && blocks.single().node.kind == "code_fence") {
            val node = blocks.single().node
            val sourceLines = node.raw.lines()
            val body = sourceLines.drop(1).dropLast(1).joinToString(eol(session.source))
            return applyPatches(session, listOf(SourceReplacement(node.start, node.end, body)), selection, barrier)
        }
        val start = session.projection.sourceOffset(selection.start)
        val end = session.projection.sourceOffset(selection.end, selection.end > selection.start)
        val lines = selectedLines(session.source, start, end)
        if (lines.isEmpty()) return SessionResult.Unchanged
        val a = lines.first().start; val b = lines.last().end
        val body = session.source.substring(a, b)
        val fence = "`".repeat(maxOf(3, Regex("`+").findAll(body).maxOfOrNull { it.value.length }?.plus(1) ?: 3))
        return applyPatches(session, listOf(SourceReplacement(a, b, fence + eol(session.source) + body + eol(session.source) + fence)), selection, barrier)
    }

    private fun setLink(session: DocumentSession, selection: DocumentSelection, command: DocumentFormatCommand.SetLink, barrier: Boolean): SessionResult {
        val destination = NoteLinkPolicy.normalizeInput(command.destination) ?: return SessionResult.Rejected("unsafe-link")
        if (command.label?.any { it.isISOControl() } == true) return SessionResult.Rejected("invalid-link-label")
        val existing = linkAt(session.projection, selection)
        if (existing != null) {
            val (block, mark) = existing
            val label = command.label ?: block.node.text.substring(mark.start, mark.end)
            return applyPatches(session, listOf(SourceReplacement(block.node.start + mark.sourceStart, block.node.start + mark.sourceEnd,
                "[${escapeLabel(label)}](${escapeDestination(destination)})")), selection, barrier,
                selectionAfter = DocumentSelection(block.start + mark.start + label.length))
        }
        val selectedText = session.projection.text.substring(selection.start, selection.end)
        if (selectedText.any { it.isISOControl() || it == '\uFFFC' }) return SessionResult.Rejected("invalid-link-range")
        val label = command.label ?: selectedText.ifEmpty { destination }
        val a = session.projection.sourceOffset(selection.start)
        val b = session.projection.sourceOffset(selection.end, selection.end > selection.start)
        return applyPatches(session, listOf(SourceReplacement(a, b, "[${escapeLabel(label)}](${escapeDestination(destination)})")),
            selection, barrier, selectionAfter = DocumentSelection(selection.start + label.length))
    }

    private fun removeLink(session: DocumentSession, selection: DocumentSelection, barrier: Boolean): SessionResult {
        val (block, mark) = linkAt(session.projection, selection) ?: return SessionResult.Unchanged
        return applyPatches(session, listOf(SourceReplacement(block.node.start + mark.sourceStart, block.node.start + mark.contentStart, ""),
            SourceReplacement(block.node.start + mark.contentEnd, block.node.start + mark.sourceEnd, "")), selection, barrier)
    }

    private fun linkAt(projection: DocumentProjection, selection: DocumentSelection): Pair<ProjectedNode, DocumentMark>? =
        selectedNodes(projection, selection).firstNotNullOfOrNull { block -> block.node.marks.firstOrNull {
            it.kind == InlineMark.LINK && selection.start >= block.start + it.start && selection.end <= block.start + it.end
        }?.let { block to it } }

    private fun enter(session: DocumentSession, selection: DocumentSelection, barrier: Boolean): SessionResult {
        if (!selection.isCollapsed) return session.replaceProjectedRange(selection.start, selection.end, "\n", selection, DocumentSelection(selection.start + 1), allowHistoryBarrier = barrier)
        if (selection.anchor == 0) headingAtCaretStart(session.projection, selection)?.let { heading ->
            val eol = eol(session.source)
            val front = session.projection.nodes.firstOrNull()?.node?.takeIf { it.kind == "front-matter" }
            // At the first glyph, Enter creates a body line above the heading,
            // rather than splitting its invisible ATX marker from the text.
            val needsSeparator = front != null && front.end == heading.node.start &&
                MarkdownDocumentParser.isGeneratedHeader(front.raw) && !front.raw.endsWith(eol + eol)
            val at = heading.node.start
            return applyPatches(session, listOf(SourceReplacement(at, at, if (needsSeparator) eol + eol else eol)),
                selection, barrier, EditOrigin.INPUT, selectionAfter = DocumentSelection(1))
        }
        val mapped = session.projection.sourceOffset(selection.anchor)
        val sourceOffset = if (session.source.getOrNull(mapped) == '\n' &&
            session.source.getOrNull(mapped - 1) == '\r') mapped - 1 else mapped
        val line = selectedLines(session.source, sourceOffset, sourceOffset).single()
        val prefix = parsePrefix(line.text)
        val projection = session.projection
        val blocks = selectedNodes(projection, selection)
        val code = blocks.any { it.node.kind == "code_fence" || it.node.kind == "code_block" }
        val logicalEnd = !code && sourceOffset <= line.end &&
            (selection.anchor == projection.text.length || projection.text[selection.anchor] == '\n') &&
            blocks.none { it.node.atomic != null }
        val continueStyle = logicalEnd && blocks.none { block -> headingLevels(block, selection).any { it > 0 } }
        val carryMarks = if (continueStyle) session.typingMarks ?: blocks.flatMap { block ->
            block.node.marks.filter { mark -> mark.kind != InlineMark.LINK &&
                selection.anchor - block.start in mark.start..mark.end }.map { it.kind }
        }.toSet() else null
        val carryInline = if (continueStyle) ProjectFormatEdits.inlineValues(session, selection).singleOrNull() else null
        val carryBlock = if (continueStyle) ProjectFormatEdits.blockValues(session, selection).singleOrNull() else null

        if (!code && (prefix.listStyle != null || prefix.quote.isNotEmpty())) {
            if (line.text.substring(prefix.contentStart).isBlank()) {
                val newPrefix = when {
                    prefix.listStyle != null && prefix.indent.isNotEmpty() -> parentListPrefix(session.source, line.start, prefix)
                    prefix.listStyle != null -> prefix.quote + prefix.indent
                    prefix.quote.isNotEmpty() -> removeQuoteLevel(prefix.quote) + prefix.indent
                    else -> ""
                }
                val result = applyPatches(session, listOf(SourceReplacement(line.start, line.start + prefix.contentStart, newPrefix)), selection, barrier, EditOrigin.INPUT)
                if (result is SessionResult.Applied) session.setEnterContinuation(null, null, null)
                return result
            }
            val continuation = prefix.quote + prefix.indent + when (prefix.listStyle) {
                DocumentListStyle.UNORDERED -> "${prefix.marker ?: "-"} "
                DocumentListStyle.ORDERED -> "${prefix.ordinal + 1}. "
                DocumentListStyle.TASK -> "- [ ] "
                null -> ""
            }
            val lineBreak = eol(session.source) + continuation
            val patch = if (logicalEnd) SourceReplacement(line.end, line.end, lineBreak)
                else SourceTransactionMapper.lineBreakWithProjectStyle(projection, selection.anchor, sourceOffset, lineBreak)
            val result = applyPatches(session, listOf(patch), selection, barrier, EditOrigin.INPUT,
                caretSource = patch.start + patch.replacement.length,
                selectionAfter = if (logicalEnd) DocumentSelection(selection.anchor + 1) else selection)
            if (result is SessionResult.Applied) session.setEnterContinuation(carryMarks, carryInline, carryBlock,
                sharesBlockWithPreviousLine = prefix.listStyle == null && line.text.isNotBlank())
            return result
        }
        val nextCaret = DocumentSelection(selection.anchor + 1)
        // A visible line end can map before hidden Markdown closers (notably links).
        // Keep every closer on the old line without copying it into the new one.
        val result = if (logicalEnd && line.end != sourceOffset) {
            applyPatches(session, listOf(SourceReplacement(line.end, line.end, eol(session.source))),
                selection, barrier, EditOrigin.INPUT, selectionAfter = nextCaret)
        } else {
            session.replaceProjectedRange(selection.start, selection.end, "\n", selection, nextCaret, allowHistoryBarrier = barrier)
        }
        if (result is SessionResult.Applied) session.setEnterContinuation(carryMarks, carryInline, carryBlock,
            sharesBlockWithPreviousLine = line.text.isNotBlank())
        return result
    }

    private fun backspace(session: DocumentSession, selection: DocumentSelection, barrier: Boolean): SessionResult {
        if (!selection.isCollapsed) return session.replaceProjectedRange(selection.start, selection.end, "", selection, DocumentSelection(selection.start), origin = EditOrigin.CUT, allowHistoryBarrier = barrier)
        // ATX syntax is hidden from the editable. At its visible start, delete
        // the structure, not the preceding newline or the first visible glyph.
        headingAtCaretStart(session.projection, selection)?.let { heading ->
            val node = heading.node
            val body = checkNotNull(node.atxBody)
            // Only escape Markdown in the body, not validated transparent style tags before it.
            val afterBlock = node.lines.firstOrNull()?.projectMarkerEnd ?: body.start
            val leadingContent = node.projectInline.firstOrNull { it.sourceStart == afterBlock }?.contentStart ?: afterBlock
            val paragraph = if (node.marks.any { it.sourceStart == body.start || it.sourceStart == leadingContent }) {
                node.raw.substring(body.start, body.end)
            } else node.raw.substring(body.start, leadingContent) + asParagraph(node.raw.substring(leadingContent, body.end))
            val result = applyPatches(session, listOf(SourceReplacement(node.start, node.end, paragraph)), selection, barrier)
            return if (result is SessionResult.Applied) result.copy(headingChange = MarkdownHeadingChange(node.headingLevel, 0)) else result
        }
        val position = session.projection.sourceOffset(selection.anchor)
        val line = selectedLines(session.source, position, position).single()
        val prefix = parsePrefix(line.text)
        if (position == line.start + prefix.contentStart && prefix.contentStart > 0) {
            val replacement = when {
                prefix.listStyle != null && prefix.indent.isNotEmpty() -> parentListPrefix(session.source, line.start, prefix)
                prefix.listStyle != null -> prefix.quote + prefix.indent
                prefix.quote.isNotEmpty() -> removeQuoteLevel(prefix.quote) + prefix.indent
                prefix.indent.isNotEmpty() -> prefix.indent.dropLast(minOf(2, prefix.indent.length))
                else -> ""
            }
            return applyPatches(session, listOf(SourceReplacement(line.start, line.start + prefix.contentStart, replacement)), selection, barrier, EditOrigin.INPUT,
                caretSource = line.start + replacement.length)
        }
        if (selection.anchor == 0) return SessionResult.Unchanged
        val text = session.projection.text
        val caret = selection.anchor
        val previous = text.offsetByCodePoints(caret, -1)
        // Ordinary uncombined ASCII and CJK retire through the existing delta
        // path without scanning a long paragraph on each repeating key.
        if (uncombinedLetterOrDigit(text[previous]) && (caret == text.length || uncombinedLetterOrDigit(text[caret]))) {
            return session.replaceProjectedRange(previous, caret, "", selection, DocumentSelection(previous), allowHistoryBarrier = barrier)
        }
        val lineStart = text.lastIndexOf('\n', previous - 1) + 1
        val lineEnd = text.indexOf('\n', previous).let { if (it < 0) text.length else it + 1 }
        val matcher = visibleGrapheme.matcher(text).region(lineStart, lineEnd)
        while (matcher.find()) {
            if (matcher.end() >= caret) {
                return session.replaceProjectedRange(matcher.start(), matcher.end(), "", selection,
                    DocumentSelection(matcher.start()), allowHistoryBarrier = barrier)
            }
        }
        return SessionResult.Rejected("invalid-grapheme-boundary")
    }

    internal fun headingAtCaretStart(projection: DocumentProjection, selection: DocumentSelection): ProjectedNode? =
        if (!selection.isCollapsed || selection.anchor > 0 && projection.text.getOrNull(selection.anchor - 1) != '\n') null
        else projection.nodes.firstOrNull {
            it.start == selection.anchor && it.node.atxBody != null && !it.node.hidden && !it.node.synthetic
        }

    private fun asParagraph(inlineSource: String): String {
        // Some literal heading text would acquire another block format after
        // removing the marker (e.g. "# > title" or "# 1. title"). Keep it visible.
        val marker = paragraphBlockMarker.find(inlineSource)?.range?.last ?: return inlineSource
        return inlineSource.substring(0, marker) + "\\" + inlineSource.substring(marker)
    }

    private val paragraphBlockMarker = Regex(
        "^(?:#{1,6}(?=[ \\t]|$)|>|[-+*](?=[ \\t]|$)|[0-9]{1,9}[.)](?=[ \\t]|$)|" +
            "-(?=(?:[ \\t]*-){2,}[ \\t]*$)|\\*(?=(?:[ \\t]*\\*){2,}[ \\t]*$)|_(?=(?:[ \\t]*_){2,}[ \\t]*$)|" +
            "`(?=``)|~(?=~~)|\\[(?=[^]]+]:)|<(?=[!/?a-zA-Z]))",
    )

    private fun uncombinedLetterOrDigit(char: Char): Boolean =
        char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in '\u4E00'..'\u9FFF'

    private fun applyShortcut(session: DocumentSession, selection: DocumentSelection, barrier: Boolean): SessionResult {
        if (!selection.isCollapsed || selectionState(session, selection).codeBlock) return SessionResult.Unchanged
        val offset = session.projection.sourceOffset(selection.anchor)
        val line = selectedLines(session.source, offset, offset).single()
        val prefix = session.source.substring(line.start, offset)
        // Native input is escaped as literal text first. Conversion is an explicit source operation.
        val unescaped = prefix.replace(Regex("\\\\([#*+\\[\\]~`>.-])"), "$1")
        if (!Regex("^(#{1,6} |[-+*] |[0-9]+\\. |[-+*] \\[ ?] |> |``` ?)$").matches(unescaped)) return SessionResult.Unchanged
        val result = applyPatches(session, listOf(SourceReplacement(line.start, offset, unescaped)), selection, barrier, EditOrigin.INPUT,
            caretSource = line.start + unescaped.length, trimEdges = false)
        val level = unescaped.takeWhile { it == '#' }.length
        return if (result is SessionResult.Applied && level > 0) result.copy(headingChange = MarkdownHeadingChange(0, level)) else result
    }

    private sealed interface BlockFormat {
        data class Heading(val level: Int) : BlockFormat
        data class ListStyle(val style: DocumentListStyle) : BlockFormat
    }

    private val headingOpening = Regex("^#{1,6}(?:[ \\t]+|$)")
    private val headingClosing = Regex("[ \\t]+#+[ \\t]*$")

    /** Apply the requested format in one patch. Compatible properties do not participate in replacement. */
    private fun applyBlockFormat(session: DocumentSession, selection: DocumentSelection, barrier: Boolean,
        format: BlockFormat): SessionResult {
        val before = session.projection
        val lines = linesAtSelection(session, selection)
        val prefixes = lines.map { parsePrefix(it.text) }
        val removeList = format is BlockFormat.ListStyle && prefixes.all { it.listStyle == format.style }
        val addingTasks = format == BlockFormat.ListStyle(DocumentListStyle.TASK) && !removeList
        val blocks = if (addingTasks || format is BlockFormat.Heading && format.level > 0) selectedNodes(before, selection) else emptyList()
        // Only remove real headings. A leading escaped hash or code is user content, not a format.
        val headingBodies = if (!addingTasks) emptyMap() else buildMap {
            blocks.forEach { block ->
                val node = block.node
                fun addBody(start: Int, markerEnd: Int?) { put(node.start + start, node.start + (markerEnd ?: start)) }
                node.atxBody?.let { addBody(it.start, node.lines.firstOrNull()?.projectMarkerEnd) }
                node.lines.filter { it.headingLevel > 0 }.forEach { addBody(it.contentSourceStart, it.projectMarkerEnd) }
            }
        }
        val openings = lines.zip(prefixes).map { (line, prefix) ->
            headingOpening.find(line.text.substring(prefix.contentStart))?.value?.length ?: 0
        }
        val replaces = lines.indices.map { index ->
            if (format is BlockFormat.Heading) format.level > 0 && prefixes[index].listStyle == DocumentListStyle.TASK
            else addingTasks && openings[index] > 0 && lines[index].start + prefixes[index].contentStart + openings[index] in headingBodies
        }
        val replacesAny = replaces.any { it }
        if (replacesAny && blocks.any { it.node.atomic != null || it.node.synthetic ||
                it.node.kind == "code_block" || it.node.kind == "code_fence" }) {
            return SessionResult.Rejected("unsupported-block-replacement")
        }
        val patches = lines.indices.mapNotNull { index ->
            val line = lines[index]
            val prefix = prefixes[index]
            // Existing separators are not paragraph targets in a replacement selection.
            if (replacesAny && line.text.isBlank()) return@mapNotNull null
            val content = line.text.substring(prefix.contentStart)
            val next = when (format) {
                is BlockFormat.Heading -> {
                    if (format.level == 0 && prefix.listStyle == DocumentListStyle.TASK) line.text
                    else {
                        val body = content.substring(openings[index])
                        val head = if (replaces[index]) prefix.quote else line.text.substring(0, prefix.contentStart)
                        head + (if (format.level == 0) "" else "#".repeat(format.level) + " ") + body
                    }
                }
                is BlockFormat.ListStyle -> {
                    val leader = if (removeList) "" else when (format.style) {
                        DocumentListStyle.UNORDERED -> "- "
                        DocumentListStyle.ORDERED -> "${index + 1}. "
                        DocumentListStyle.TASK -> "- [${if (prefix.checked) "x" else " "}] "
                    }
                    val body = if (replaces[index]) {
                        val start = openings[index]
                        val end = headingClosing.find(content)?.range?.first?.coerceAtLeast(start) ?: content.length
                        val bodyStart = line.start + prefix.contentStart + start
                        val decorationEnd = headingBodies.getValue(bodyStart) - line.start - prefix.contentStart
                        val body = content.substring(start, end)
                        val literalStart = decorationEnd - start
                        // A literal hash was inside a heading body. Don't let it become a nested
                        // heading when the original heading's prefix is replaced by the task marker.
                        if (literalStart in body.indices && headingOpening.containsMatchIn(body.substring(literalStart))) {
                            body.substring(0, literalStart) + "\\" + body.substring(literalStart)
                        } else body
                    } else content
                    if (addingTasks && prefix.listStyle == DocumentListStyle.TASK) line.text
                    else prefix.quote + prefix.indent + leader + body
                }
            }
            if (next == line.text) null else SourceReplacement(line.start, line.end, next)
        }
        val preservesText: ((DocumentProjection) -> Boolean)? = if (!replacesAny) null else { updated ->
            before.text == updated.text && blockReplacementStyles(before) == blockReplacementStyles(updated)
        }
        return applyPatches(session, patches, selection, barrier, acceptsProjection = preservesText)
    }

    private fun blockReplacementStyles(projection: DocumentProjection): List<Any> = buildList {
        projection.nodes.forEach { block ->
            val node = block.node
            val start = block.start
            node.marks.forEach { add(listOf(start + it.start, start + it.end, it.kind, it.destination)) }
            node.projectInline.forEach { add(Triple(start + it.start, start + it.end, it.style)) }
            node.lines.forEach { line -> line.projectStyle?.let { add((start + line.start) to it) } }
        }
    }

    private fun transformLines(session: DocumentSession, selection: DocumentSelection, barrier: Boolean,
        transform: (String, Int) -> String): SessionResult {
        val lines = linesAtSelection(session, selection)
        return applyPatches(session, lines.mapIndexedNotNull { index, line ->
            val next = transform(line.text, index)
            if (next == line.text) null else SourceReplacement(line.start, line.end, next)
        }, selection, barrier)
    }

    /** Transaction envelope retains unchanged inner bytes verbatim and trims equal edges. */
    private fun applyPatches(session: DocumentSession, patches: List<SourceReplacement>, selection: DocumentSelection,
        barrier: Boolean, origin: EditOrigin = EditOrigin.FORMAT, caretSource: Int? = null, trimEdges: Boolean = true,
        selectionAfter: DocumentSelection = selection,
        acceptsProjection: ((DocumentProjection) -> Boolean)? = null): SessionResult {
        if (patches.isEmpty()) return SessionResult.Unchanged
        val sorted = patches.sortedWith(compareBy<SourceReplacement> { it.start }.thenBy { it.end })
        if (sorted.zipWithNext().any { (a, b) -> a.end > b.start }) return SessionResult.Rejected("overlapping-format-ranges")
        var from = sorted.first().start
        var to = sorted.last().end
        var replacement = session.source.substring(from, to)
        // At equal boundaries insertions are applied after marker removal in reverse order.
        sorted.asReversed().forEach { patch -> replacement = replacement.replaceRange(patch.start - from, patch.end - from, patch.replacement) }
        val original = session.source.substring(from, to)
        var prefix = 0
        while (trimEdges && prefix < original.length && prefix < replacement.length && original[prefix] == replacement[prefix]) prefix++
        while (!isUtf16Boundary(original, prefix) || !isUtf16Boundary(replacement, prefix)) prefix--
        var suffix = 0
        while (trimEdges && suffix < original.length - prefix && suffix < replacement.length - prefix && original[original.length - suffix - 1] == replacement[replacement.length - suffix - 1]) suffix++
        while (!isUtf16Boundary(original, original.length - suffix) || !isUtf16Boundary(replacement, replacement.length - suffix)) suffix--
        from += prefix; to -= suffix
        replacement = replacement.substring(prefix, replacement.length - suffix)
        if (from == to && replacement.isEmpty()) return SessionResult.Unchanged
        if (acceptsProjection != null) {
            return session.replaceProjectStyles(SourceReplacement(from, to, replacement), selection, barrier, acceptsProjection)
        }
        val result = session.replaceSource(from, to, replacement, origin, selectionBefore = selection,
            selectionAfter = selectionAfter, allowHistoryBarrier = barrier, requiresFullContext = false, revealHeadingEdits = false)
        if (result is SessionResult.Applied) {
            val target = caretSource?.let { session.projection.projectedOffset(it) }
            if (target != null) {
                session.updateSelection(DocumentSelection(target))
                return result.copy(snapshot = session.captureSnapshot())
            }
        }
        return result
    }

    private fun headingLevels(block: ProjectedNode, selection: DocumentSelection): List<Int> {
        if (block.node.headingLevel > 0 || block.node.lines.none { it.headingLevel > 0 }) return listOf(block.node.headingLevel)
        return block.node.lines.filter { line ->
            val start = block.start + line.start
            val end = block.start + line.end
            if (selection.isCollapsed) selection.anchor in start..end
            else selection.end > start && selection.start < end
        }.map { it.headingLevel }
    }

    private fun allowsBold(blocks: List<ProjectedNode>, selection: DocumentSelection): Boolean =
        blocks.none { block -> !block.node.synthetic && headingLevels(block, selection).any { it > 0 } }

    private fun selectedNodes(projection: DocumentProjection, selection: DocumentSelection): List<ProjectedNode> = projection.nodes.filter {
        !it.node.hidden && if (selection.isCollapsed) selection.anchor in it.start..it.end else selection.end > it.start && selection.start < it.end
    }
    private fun visibleRanges(projection: DocumentProjection, selection: DocumentSelection): List<IntRange> = selectedNodes(projection, selection)
        .filter { it.node.atomic == null }.mapNotNull { node ->
            val start = maxOf(selection.start, node.start); val end = minOf(selection.end, node.end)
            if (start < end) start until end else null
        }
    private fun linesAtSelection(session: DocumentSession, selection: DocumentSelection): List<SourceLine> =
        selectedLines(session.source, session.projection.sourceOffset(selection.start),
            session.projection.sourceOffset(selection.end, selection.end > selection.start))

    private fun selectedLines(source: String, start: Int, end: Int): List<SourceLine> {
        val from = source.lastIndexOf('\n', (start - 1).coerceAtLeast(-1)) + 1
        val last = if (end > start && end > 0 && source[end - 1] == '\n') end - 1 else end
        val result = mutableListOf<SourceLine>()
        var cursor = from
        do {
            val newline = source.indexOf('\n', cursor).let { if (it < 0) source.length else it }
            val contentEnd = if (newline > cursor && source[newline - 1] == '\r') newline - 1 else newline
            result += SourceLine(cursor, contentEnd, source.substring(cursor, contentEnd))
            if (newline >= last || newline == source.length) break
            cursor = newline + 1
        } while (cursor <= source.length)
        return result
    }
    internal fun taskCheckOffset(line: String): Int? {
        val quote = QuotePrefix.find(line)?.value.orEmpty()
        return ListPrefix.find(line.substring(quote.length))?.groups?.get(4)?.range?.first?.plus(quote.length)
    }

    private val QuotePrefix = Regex("^(?: {0,3}>[ \t]?)+")
    private val ListPrefix = Regex("^([ \t]*)(?:([-+*])|([0-9]+)[.)])[ \t]+(?:\\[([ xX])] ?)?")

    private fun parsePrefix(line: String): Prefix {
        val quote = QuotePrefix.find(line)?.value.orEmpty()
        val rest = line.substring(quote.length)
        val list = ListPrefix.find(rest)
        val indent = list?.groups?.get(1)?.value ?: rest.takeWhile { it == ' ' || it == '\t' }
        val style = when { list == null -> null; list.groups[4] != null -> DocumentListStyle.TASK; list.groups[3] != null -> DocumentListStyle.ORDERED; else -> DocumentListStyle.UNORDERED }
        return Prefix(quote, indent, quote.length + (list?.value?.length ?: indent.length), style,
            list?.groups?.get(2)?.value, list?.groups?.get(3)?.value?.toIntOrNull() ?: 1,
            list?.groups?.get(4)?.value?.equals("x", true) == true)
    }
    private fun parentListPrefix(source: String, before: Int, current: Prefix): String {
        val parent = source.substring(0, before).lineSequence().toList().asReversed().firstNotNullOfOrNull { line ->
            parsePrefix(line.removeSuffix("\r")).takeIf { it.listStyle != null && it.indent.length < current.indent.length &&
                it.quote.count { char -> char == '>' } == current.quote.count { char -> char == '>' } }
        }
        val base = parent ?: current.copy(indent = current.indent.dropLast(minOf(2, current.indent.length)))
        val marker = when (base.listStyle) {
            DocumentListStyle.ORDERED -> "${base.ordinal + 1}. "
            DocumentListStyle.TASK -> "${base.marker ?: "-"} [ ] "
            DocumentListStyle.UNORDERED -> "${base.marker ?: "-"} "
            null -> ""
        }
        return base.quote + base.indent + marker
    }
    private fun removeQuoteLevel(quote: String): String = quote.replace(Regex(">[ \\t]*$"), "")
    private fun delimiter(mark: InlineMark, raw: String): String = when (mark) {
        InlineMark.BOLD -> "**"; InlineMark.ITALIC -> "*"; InlineMark.STRIKE -> "~~"
        InlineMark.CODE -> "`".repeat((Regex("`+").findAll(raw).maxOfOrNull { it.value.length } ?: 0) + 1)
        InlineMark.LINK -> ""
    }
    private fun eol(source: String) = if (source.contains("\r\n")) "\r\n" else "\n"
    private fun escapeLabel(text: String) = buildString {
        text.forEach { c ->
            if (c in "\\[]*_~`<&") append('\\')
            append(c)
        }
    }
    private fun escapeDestination(value: String) = value.replace(" ", "%20").replace("(", "%28").replace(")", "%29")
    private data class SourceLine(val start: Int, val end: Int, val text: String)
    private data class Prefix(val quote: String, val indent: String, val contentStart: Int, val listStyle: DocumentListStyle?, val marker: String?, val ordinal: Int, val checked: Boolean)
}
