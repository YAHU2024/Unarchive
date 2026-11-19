package com.unarchive.android.editor.session

import com.unarchive.android.editor.clipboard.ClipboardNormalizer
import org.junit.Assert.*
import org.junit.Test

class ProjectFormatCommandsTest {
    private fun cmd(session: DocumentSession, command: DocumentFormatCommand, selection: DocumentSelection = session.selection): SessionResult =
        DocumentFormatCommands.execute(session, command, selection)
    private fun state(session: DocumentSession, anchor: Int, focus: Int = anchor) =
        DocumentFormatCommands.selectionState(session, DocumentSelection(anchor, focus))
    private fun applied(result: SessionResult) = assertTrue(result.toString(), result is SessionResult.Applied)
    private fun style(text: String, props: String) = "<span data-unarchive-inline=\"v1;$props\">$text</span>"
    private fun block(props: String) = "<span data-unarchive-block=\"v1;$props\"></span>"
    private fun insert(session: DocumentSession, visible: String) {
        val caret = session.selection.anchor
        applied(session.replaceProjectedRange(caret, caret, visible, selectionAfter = DocumentSelection(caret + visible.length)))
    }

    @Test fun mixedUnderlineBecomesUniformAndTogglesOffWithoutRemovingColorOrMarkdown() {
        val session = DocumentSession("前**${style("甲", "u;fg=red")}乙**后")
        val reversed = DocumentSelection(3, 1)
        assertEquals(StyleValue.Mixed, state(session, 1, 3).underline)
        assertEquals(StyleValue.Mixed, state(session, 1, 3).foreground)
        applied(cmd(session, DocumentFormatCommand.ToggleUnderline, reversed))
        assertEquals(StyleValue.Uniform(true), state(session, 1, 3).underline)
        assertEquals(FormatCoverage.ON, state(session, 1, 3).marks[InlineMark.BOLD])
        assertEquals(reversed, session.selection)
        applied(cmd(session, DocumentFormatCommand.ToggleUnderline))
        assertEquals("前**${style("甲", "fg=red")}乙**后", session.source)
        assertEquals("前甲乙后", session.projection.text)
        assertEquals(2, session.historyStats.undoCount)
        applied(session.undo()); assertEquals(StyleValue.Uniform(true), state(session, 1, 3).underline)
        applied(session.redo()); assertEquals(StyleValue.Uniform(false), state(session, 1, 3).underline)
    }

    @Test fun assigningAndClearingOneChannelSplitsOnlyItsSelectedPart() {
        val session = DocumentSession("前${style("甲乙丙", "u;fg=red;bg=pink")}后")
        val middle = DocumentSelection(2, 3)
        applied(cmd(session, DocumentFormatCommand.SetForeground(ProjectForeground.BLUE), middle))
        assertEquals("前${style("甲", "u;fg=red;bg=pink")}${style("乙", "u;fg=blue;bg=pink")}${style("丙", "u;fg=red;bg=pink")}后", session.source)
        assertEquals(SessionResult.Unchanged, cmd(session, DocumentFormatCommand.SetForeground(ProjectForeground.BLUE)))
        applied(cmd(session, DocumentFormatCommand.SetHighlight(null)))
        assertEquals(StyleValue.Uniform(ProjectHighlight.PINK), state(session, 1, 2).highlight)
        assertEquals(StyleValue.Uniform(null), state(session, 2, 3).highlight)
        applied(cmd(session, DocumentFormatCommand.SetForeground(null)))
        assertEquals(StyleValue.Uniform(true), state(session, 2, 3).underline)
        assertEquals(StyleValue.Uniform(null), state(session, 2, 3).foreground)
        assertEquals(StyleValue.Mixed, state(session, 1, 4).foreground)
        assertEquals("前甲乙丙后", DocumentSession(session.source).projection.text)
    }

    @Test fun aMixedColorRangeCanBeUnifiedWithoutUnifyingItsOtherChannels() {
        val session = DocumentSession("左${style("红", "fg=red")}${style("蓝", "u;fg=blue;bg=pink")}右")
        val range = DocumentSelection(3, 1)
        assertEquals(StyleValue.Mixed, state(session, 1, 3).foreground)
        applied(cmd(session, DocumentFormatCommand.SetForeground(ProjectForeground.GREEN), range))
        val result = state(session, 1, 3)
        assertEquals(StyleValue.Uniform(ProjectForeground.GREEN), result.foreground)
        assertEquals(StyleValue.Mixed, result.highlight)
        assertEquals(StyleValue.Mixed, result.underline)
        assertEquals("左${style("红", "fg=green")}${style("蓝", "u;fg=green;bg=pink")}右", session.source)
        assertEquals(range, session.selection)
    }

    @Test fun aStylePatchUsesTheExistingHistoryBarrierAndLeavesSourceUnchangedUntilAccepted() {
        val original = "正文".repeat(50)
        val session = DocumentSession(original, historyByteBudget = 256)
        val selection = DocumentSelection(original.length, 0)
        val command = DocumentFormatCommand.SetForeground(ProjectForeground.GREEN)
        assertTrue(cmd(session, command, selection) is SessionResult.HistoryBarrierRequired)
        assertEquals(original, session.source)
        assertEquals(0L, session.version)
        assertFalse(session.canUndo)
        applied(DocumentFormatCommands.execute(session, command, selection, allowHistoryBarrier = true))
        assertEquals(original, session.projection.text)
        assertEquals(selection, session.selection)
        assertEquals(StyleValue.Uniform(ProjectForeground.GREEN), state(session, 0, original.length).foreground)
    }

    @Test fun crossParagraphSelectionRetainsExistingGfmAndExactCrlf() {
        val source = "邻段\r\n\r\n前 **合成**\r\n\r\n[链接](https://example.com) 后\r\n\r\n尾段\r\n"
        val session = DocumentSession(source)
        val a = session.projection.text.indexOf("合成"); val b = session.projection.text.indexOf("链接") + 1
        val reversed = DocumentSelection(b, a)
        applied(cmd(session, DocumentFormatCommand.SetHighlight(ProjectHighlight.YELLOW), reversed))
        assertEquals(source.replace("**合成**", "**${style("合成", "bg=yellow")}**")
            .replace("[链接]", "[${style("链", "bg=yellow")}接]"), session.source)
        assertEquals(reversed, session.selection)
        assertEquals(StyleValue.Uniform(ProjectHighlight.YELLOW), state(session, a, b).highlight)
        assertEquals(FormatCoverage.ON, state(session, b - 1, b + 1).marks[InlineMark.LINK])
        assertEquals(DocumentSession(source).projection.text, session.projection.text)
        assertEquals(1, session.diagnostics.incrementalParses)
        assertEquals(1, session.historyStats.undoCount)
    }

    @Test fun rejectsAnEntireSelectionIfItIncludesCodeMediaOrASplitGrapheme() {
        for (body in listOf("甲`code`乙", "甲 ![图](picture.png) 乙", "甲\n\n```\ncode\n```\n\n乙", "甲\n\n| 列 |\n| --- |\n| 值 |\n\n乙", "甲e\u0301乙")) {
            val session = DocumentSession(body)
            val selection = if (body.contains('\u0301')) DocumentSelection(1, 2) else DocumentSelection(0, session.projection.text.length)
            assertEquals(StyleValue.Unavailable, state(session, selection.anchor, selection.focus).foreground)
            assertTrue(cmd(session, DocumentFormatCommand.SetForeground(ProjectForeground.RED), selection) is SessionResult.Rejected)
            assertEquals(body, session.source)
            assertEquals(0, session.historyStats.undoCount)
        }
    }

    @Test fun appliesToLiteralEscapesWithoutChangingVisibleContent() {
        val session = DocumentSession("前\\*字后")
        applied(cmd(session, DocumentFormatCommand.ToggleUnderline, DocumentSelection(1, 3)))
        assertEquals("前${style("\\*字", "u")}后", session.source)
        assertEquals("前*字后", session.projection.text)
    }

    @Test fun paragraphAndListAlignmentIgnoreVisualOrSoftWrapAndKeepListPrefixes() {
        val source = "正文第一行\r\n软换行\r\n\r\n9. 甲\r\n   续行\r\n10. 乙\r\n\r\n尾段"
        val session = DocumentSession(source)
        val start = session.projection.text.indexOf("软换") + 1
        val until = session.projection.text.indexOf('乙')
        val range = DocumentSelection(start, until)
        applied(cmd(session, DocumentFormatCommand.SetAlignment(ProjectAlignment.CENTER), range))
        assertEquals("${block("align=center")}正文第一行\r\n软换行\r\n\r\n9. ${block("align=center")}甲\r\n   续行\r\n10. 乙\r\n\r\n尾段", session.source)
        assertEquals(StyleValue.Uniform(ProjectAlignment.CENTER), state(session, start, until).alignment)
        applied(cmd(session, DocumentFormatCommand.ChangeIndent(true)))
        assertEquals(2, session.projection.nodes.flatMap { it.node.lines }.count { it.projectStyle?.indent == 1 })
        assertTrue(session.source.contains("9. ${block("align=center;indent=1")}甲"))
        applied(cmd(session, DocumentFormatCommand.SetAlignment(ProjectAlignment.LEFT)))
        assertTrue(session.source.contains("9. ${block("indent=1")}甲"))
        applied(cmd(session, DocumentFormatCommand.ChangeIndent(false)))
        assertEquals(source, session.source)
        assertFalse(state(session, start, until).canOutdent)
    }

    @Test fun indentClampsEachTargetIndependentlyAndNoOpDoesNotWriteHistory() {
        val session = DocumentSession("${block("indent=4")}甲\n\n${block("indent=1")}乙")
        val range = DocumentSelection(0, session.projection.text.length)
        assertEquals(StyleValue.Mixed, state(session, range.anchor, range.focus).indent)
        applied(cmd(session, DocumentFormatCommand.ChangeIndent(true), range))
        assertEquals("${block("indent=4")}甲\n\n${block("indent=2")}乙", session.source)
        assertEquals(SessionResult.Unchanged, cmd(session, DocumentFormatCommand.ChangeIndent(true), DocumentSelection(0)))
        assertEquals(1, session.historyStats.undoCount)
    }

    @Test fun caretPreferencesAreTransientUntilTextAndSurviveConsecutiveCommits() {
        val session = DocumentSession("")
        assertEquals(SessionResult.Unchanged, cmd(session, DocumentFormatCommand.SetAlignment(ProjectAlignment.RIGHT)))
        assertEquals(SessionResult.Unchanged, cmd(session, DocumentFormatCommand.ChangeIndent(true)))
        cmd(session, DocumentFormatCommand.ToggleUnderline)
        cmd(session, DocumentFormatCommand.SetForeground(ProjectForeground.RED))
        cmd(session, DocumentFormatCommand.SetHighlight(ProjectHighlight.PINK))
        assertEquals("", session.source)
        assertFalse(session.canUndo)
        assertEquals(StyleValue.Uniform(ProjectAlignment.RIGHT), state(session, 0).alignment)
        insert(session, "汉"); insert(session, "字")
        assertEquals(block("align=right;indent=1") + style("汉字", "u;fg=red;bg=pink"), session.source)
        assertEquals("汉字", session.projection.text)
        assertEquals(StyleValue.Uniform(ProjectForeground.RED), state(session, 0, 2).foreground)
        assertEquals(DocumentSelection(2), session.selection)
    }

    @Test fun caretColorClearSplitsInheritedColorButKeepsUnderlineAndHighlight() {
        val session = DocumentSession("前${style("甲乙", "u;fg=red;bg=pink")}后")
        assertEquals(SessionResult.Unchanged, cmd(session, DocumentFormatCommand.SetForeground(null), DocumentSelection(2)))
        insert(session, "新"); insert(session, "增")
        assertEquals("前甲新增乙后", session.projection.text)
        assertEquals(StyleValue.Uniform(null), state(session, 2, 4).foreground)
        assertEquals(StyleValue.Uniform(true), state(session, 2, 4).underline)
        assertEquals(StyleValue.Uniform(ProjectHighlight.PINK), state(session, 2, 4).highlight)
        assertEquals(StyleValue.Uniform(ProjectForeground.RED), state(session, 1, 2).foreground)
        session.updateSelection(DocumentSelection(1))
        assertEquals(StyleValue.Uniform(ProjectForeground.RED), state(session, 1).foreground)
    }

    @Test fun deletingAStyledListItemBodyLeavesAnEmptyItemWithoutBareBlockMarkup() {
        val session = DocumentSession("- 甲\n- 乙")
        val last = session.projection.text.indexOf('乙')
        applied(cmd(session, DocumentFormatCommand.SetAlignment(ProjectAlignment.RIGHT), DocumentSelection(last)))
        applied(cmd(session, DocumentFormatCommand.Backspace, DocumentSelection(last, last + 1)))
        assertEquals("- 甲\n- ", session.source)
        assertEquals("甲\n", session.projection.text)
        applied(session.undo())
        assertEquals(StyleValue.Uniform(ProjectAlignment.RIGHT), state(session, last).alignment)
    }

    @Test fun formatStateUsesTheActualTypingSideAtTwoStyleBoundaries() {
        val session = DocumentSession("左${style("红", "fg=red")}右")
        assertEquals(StyleValue.Uniform(ProjectForeground.RED), state(session, 1).foreground)
        assertEquals(StyleValue.Uniform(null), state(session, 2).foreground)
        val atEnd = DocumentSession("左${style("红", "fg=red")}")
        assertEquals(StyleValue.Uniform(ProjectForeground.RED), state(atEnd, 2).foreground)
    }

    @Test fun pendingDecorationComposesWithExistingTypingMarksAndDoesNotStyleSpacesAlone() {
        val session = DocumentSession("")
        cmd(session, DocumentFormatCommand.ToggleMark(InlineMark.BOLD))
        cmd(session, DocumentFormatCommand.SetForeground(ProjectForeground.BLUE))
        insert(session, "中文"); insert(session, " 🙂")
        assertEquals("中文 🙂", session.projection.text)
        assertEquals(StyleValue.Uniform(ProjectForeground.BLUE), state(session, 0, session.projection.text.length).foreground)
        assertEquals(FormatCoverage.ON, state(session, 0, session.projection.text.length).marks[InlineMark.BOLD])
        val blank = DocumentSession("")
        cmd(blank, DocumentFormatCommand.ToggleUnderline)
        insert(blank, " ")
        assertFalse(blank.source.contains("<span"))
    }

    @Test fun partialClipboardFragmentReopensWithBalancedStyleAndDoesNotLeakTagsToPlainText() {
        val session = DocumentSession("前**${style("甲乙丙", "u;fg=red")}**后")
        val copied = ClipboardNormalizer.selection(session.source, session.projection, DocumentSelection(3, 2))
        assertEquals("乙", copied.plainText)
        val fragment = DocumentSession(copied.markdown)
        assertEquals("乙", fragment.projection.text)
        assertEquals(StyleValue.Uniform(ProjectForeground.RED), state(fragment, 0, 1).foreground)
        assertEquals(FormatCoverage.ON, state(fragment, 0, 1).marks[InlineMark.BOLD])
        val destination = DocumentSession("新的段落\n\n")
        applied(cmd(destination, DocumentFormatCommand.ReplaceSelection(copied.markdown, markdown = true), DocumentSelection(destination.projection.text.length)))
        assertTrue(destination.projection.text.endsWith("乙"))
        assertEquals(StyleValue.Uniform(true), state(destination, destination.projection.text.length - 1, destination.projection.text.length).underline)
    }
}
