package com.unarchive.android.editor.session

import org.junit.Assert.*
import org.junit.Test

class DocumentFormatCommandsTest {
    private fun apply(session: DocumentSession, command: DocumentFormatCommand, selection: DocumentSelection = session.selection): SessionResult {
        val result = DocumentFormatCommands.execute(session, command, selection)
        assertTrue("$command returned $result", result is SessionResult.Applied || result == SessionResult.Unchanged)
        val oracle = DocumentSession(session.source)
        assertEquals("full-parser oracle", oracle.projection.text, session.projection.text)
        assertEquals(oracle.projection.nodes.map { it.node.kind to it.node.text }, session.projection.nodes.map { it.node.kind to it.node.text })
        return result
    }

    private fun type(session: DocumentSession, text: String) {
        val caret = session.selection.anchor
        assertTrue(session.replaceProjectedRange(caret, caret, text, session.selection,
            DocumentSelection(caret + text.length)) is SessionResult.Applied)
        assertEquals(DocumentSession(session.source).projection.text, session.projection.text)
    }

    @Test fun lineEndEnterCarriesBlockStyleAndOnlyActiveCharacterStyle() {
        val session = DocumentSession("*mixed* last")
        val tail = DocumentSelection(session.projection.text.length)
        apply(session, DocumentFormatCommand.SetAlignment(ProjectAlignment.CENTER), tail)
        apply(session, DocumentFormatCommand.ChangeIndent(true), tail)
        apply(session, DocumentFormatCommand.ToggleMark(InlineMark.BOLD), tail)
        apply(session, DocumentFormatCommand.ToggleUnderline, tail)
        apply(session, DocumentFormatCommand.SetForeground(ProjectForeground.BLUE), tail)
        val old = session.source
        apply(session, DocumentFormatCommand.Enter, tail)
        assertEquals(old + "\n", session.source)
        assertEquals(tail.anchor + 1, session.selection.anchor)
        val active = DocumentFormatCommands.selectionState(session)
        assertEquals(StyleValue.Uniform(ProjectAlignment.CENTER), active.alignment)
        assertEquals(StyleValue.Uniform(1), active.indent)
        assertEquals(StyleValue.Uniform(true), active.underline)
        assertEquals(StyleValue.Uniform(ProjectForeground.BLUE), active.foreground)
        assertEquals(FormatCoverage.ON, active.marks[InlineMark.BOLD])
        assertEquals(FormatCoverage.OFF, active.marks[InlineMark.ITALIC])
        type(session, "next")
        val firstInput = session.source
        type(session, " line")
        val actual = DocumentFormatCommands.selectionState(DocumentSession(session.source),
            DocumentSelection(tail.anchor + 1, session.projection.text.length))
        assertEquals(StyleValue.Uniform(ProjectAlignment.CENTER), actual.alignment)
        assertEquals(StyleValue.Uniform(1), actual.indent)
        assertEquals(StyleValue.Uniform(true), actual.underline)
        assertEquals(StyleValue.Uniform(ProjectForeground.BLUE), actual.foreground)
        assertEquals(FormatCoverage.ON, actual.marks[InlineMark.BOLD])
        assertEquals(FormatCoverage.OFF, actual.marks[InlineMark.ITALIC])
        assertTrue(session.source.startsWith(old + "\n"))
        session.undo(); assertEquals(firstInput, session.source)
        session.undo(); assertEquals(old + "\n", session.source)
        session.undo(); assertEquals(old, session.source); assertEquals(tail, session.selection)
    }

    @Test fun checkedTaskEnterPreservesClosingLinkAndStartsUncheckedWithoutLink() {
        val original = "- [x] [**old**](https://example.com)\r\n- [ ] sibling"
        val session = DocumentSession(original)
        val tail = DocumentSelection(session.projection.text.indexOf('\n'))
        apply(session, DocumentFormatCommand.Enter, tail)
        assertEquals(original.replace("\r\n", "\r\n- [ ] \r\n"), session.source)
        assertEquals(tail.anchor + 1, session.selection.anchor)
        type(session, "new")
        assertEquals("- [x] [**old**](https://example.com)\r\n- [ ] **new**\r\n- [ ] sibling", session.source)
        val newItem = DocumentFormatCommands.selectionState(DocumentSession(session.source), DocumentSelection(4, 7))
        assertEquals(FormatCoverage.OFF, newItem.marks[InlineMark.LINK])
        assertEquals(FormatCoverage.ON, newItem.marks[InlineMark.BOLD])
    }

    @Test fun blankTaskExitAndHeadingTailClearPendingStyles() {
        val task = DocumentSession("- [x] **old**")
        apply(task, DocumentFormatCommand.Enter, DocumentSelection(3))
        assertEquals("- [x] **old**\n- [ ] ", task.source)
        apply(task, DocumentFormatCommand.Enter)
        type(task, "body")
        assertEquals("- [x] **old**\nbody", task.source)
        val heading = DocumentSession("## *title*")
        apply(heading, DocumentFormatCommand.Enter, DocumentSelection(5))
        type(heading, "body")
        assertEquals("## *title*\nbody", heading.source)
    }

    @Test fun movingFromNewCaretClearsInheritedStyle() {
        val session = DocumentSession("**first**\n\nuntouched")
        apply(session, DocumentFormatCommand.Enter, DocumentSelection(5))
        session.updateSelection(DocumentSelection(session.projection.text.length))
        type(session, " tail")
        assertTrue(session.source.endsWith("untouched tail"))
    }

    @Test fun directTaskToggleChangesOneExactMarkerWithoutBorrowingSelection() {
        val source = "# 标题\r\n\r\n- [ ] 任务甲\r\n- [X] **任务乙**\r\n\r\n> - [ ] 引用任务\r\n\r\n代码 `[x]`"
        val session = DocumentSession(source)
        val selection = DocumentSelection(session.projection.text.indexOf("代码") + 2, 0)
        session.updateSelection(selection)
        val task = checkNotNull(session.taskTargetAt(session.projection.text.indexOf("任务乙")))
        val result = apply(session, DocumentFormatCommand.ToggleTaskAt(task)) as SessionResult.Applied
        val offset = source.indexOf("[X]") + 1
        assertEquals(SourceReplacement(offset, offset + 1, " "), result.patch)
        assertEquals(source.replaceRange(offset, offset + 1, " "), session.source)
        assertEquals(selection, session.selection)
        assertTrue(session.undo() is SessionResult.Applied)
        assertEquals(source, session.source)
        assertEquals(selection, session.selection)
        assertFalse(session.canUndo)
        assertTrue(session.redo() is SessionResult.Applied)
        val quote = checkNotNull(session.taskTargetAt(session.projection.text.indexOf("引用任务")))
        apply(session, DocumentFormatCommand.ToggleTaskAt(quote))
        assertTrue(session.source.contains("> - [x] 引用任务"))
    }

    @Test fun directTaskRejectsStaleForeignOrNonTaskTargets() {
        val source = "- [ ] 第一项\n- [ ] 第二项\n\n```\n- [ ] 不是任务\n```"
        val session = DocumentSession(source)
        val task = checkNotNull(session.taskTargetAt(session.projection.text.indexOf("第二项")))
        assertNull(session.taskTargetAt(session.projection.text.indexOf("不是任务")))
        val foreign = DocumentSession(source)
        assertEquals(SessionResult.Rejected("stale-task-target"), foreign.toggleTaskAt(task))
        apply(session, DocumentFormatCommand.ReplaceSelection("新输入"), DocumentSelection(0))
        val edited = session.source
        assertEquals(SessionResult.Rejected("stale-task-target"), session.toggleTaskAt(task))
        assertEquals(edited, session.source)
    }

    @Test fun blankBodyCaretAfterEnterDoesNotShareTheMixedHeadingState() {
        val session = DocumentSession("普通正文。\n\n## 章节\n\n尾段。")
        val text = session.projection.text
        val selection = DocumentSelection(text.indexOf("章节") - 1)
        assertEquals(0, DocumentFormatCommands.selectionState(session, selection).headingLevel)
        val trailing = DocumentSession("普通正文。")
        trailing.updateSelection(DocumentSelection(trailing.projection.text.length))
        apply(trailing, DocumentFormatCommand.Enter)
        assertEquals(0, DocumentFormatCommands.selectionState(trailing).headingLevel)
        val mixed = DocumentFormatCommands.selectionState(session, DocumentSelection(1, text.indexOf("章节") + 1))
        assertNull(mixed.headingLevel)
        assertTrue(mixed.headingMixed)
        assertFalse(DocumentFormatCommands.selectionState(trailing).headingMixed)
    }

    @Test fun boldIsRejectedForCollapsedOrMixedHeadingSelectionButPreservedInSource() {
        for (level in 1..6) {
            val source = "${"#".repeat(level)} **标题**\n\n正文。"
            val session = DocumentSession(source)
            val body = session.projection.text.indexOf("正文")
            val bold = DocumentFormatCommand.ToggleMark(InlineMark.BOLD)
            for (selection in listOf(DocumentSelection(1), DocumentSelection(body + 1, 0))) {
                assertFalse(DocumentFormatCommands.selectionState(session, selection).canBold)
                assertEquals(SessionResult.Rejected("heading-bold-unavailable"), DocumentFormatCommands.execute(session, bold, selection))
                assertEquals(source, session.source)
                assertFalse(session.canUndo)
            }
            val ordinary = DocumentSelection(body, body + 2)
            assertTrue(DocumentFormatCommands.selectionState(session, ordinary).canBold)
            apply(session, bold, ordinary)
            assertTrue(session.source.endsWith("**正文**。"))
            session.undo(); assertEquals(source, session.source)
        }
    }

    @Test fun headingsOneThroughSixAndParagraphKeepTheOriginalBody() {
        val session = DocumentSession("原文\n\nuntouched **body**\r\n")
        for (level in 1..6) {
            apply(session, DocumentFormatCommand.SetBlockStyle(level), DocumentSelection(1))
            assertTrue(session.source.startsWith("#".repeat(level) + " 原文"))
            assertTrue(session.source.endsWith("untouched **body**\r\n"))
            assertEquals(level, DocumentFormatCommands.selectionState(session, DocumentSelection(1)).headingLevel)
        }
        apply(session, DocumentFormatCommand.SetBlockStyle(0), DocumentSelection(1))
        assertEquals("原文\n\nuntouched **body**\r\n", session.source)
    }

    @Test fun headingStartBackspaceKeepsTextAndInlineMarksInOneUndoableTransaction() {
        for (level in 1..6) {
            val preceding = if (level == 1) "" else "前一段。\r\n\r\n"
            val headingBody = "**合成** [链接](https://example.com) 🙂"
            val following = "\r\n\r\n后文。"
            val source = preceding + "  " + "#".repeat(level) + " " + headingBody + " ###" + following
            val session = DocumentSession(source)
            val before = session.projection.text
            val caret = DocumentSelection(before.indexOf("合成"))
            val result = apply(session, DocumentFormatCommand.Backspace, caret) as SessionResult.Applied
            assertEquals(MarkdownHeadingChange(level, 0), result.headingChange)
            assertEquals(preceding + headingBody + following, session.source)
            assertEquals(before, session.projection.text)
            assertEquals(caret, session.selection)
            assertEquals(0, DocumentFormatCommands.selectionState(session).headingLevel)
            assertEquals(FormatCoverage.ON, DocumentFormatCommands.selectionState(session).marks[InlineMark.BOLD])
            assertEquals(1, session.historyStats.undoCount)
            session.undo(); assertEquals(source, session.source); assertEquals(caret, session.selection)
            session.redo(); assertEquals(preceding + headingBody + following, session.source); assertEquals(caret, session.selection)
        }
    }

    @Test fun backspaceOfTheLastHeadingGlyphKeepsTheEmptyHeadingUntilTheNextBackspace() {
        for (next in listOf("", "\r\n下一段。")) {
            val prefix = "上段。\r\n\r\n"
            val source = "$prefix### 首$next"
            val session = DocumentSession(source)
            val start = session.projection.text.indexOf("首")
            session.updateSelection(DocumentSelection(start + 1))
            assertTrue(apply(session, DocumentFormatCommand.Backspace) is SessionResult.Applied)
            assertEquals("$prefix### $next", session.source)
            assertEquals(DocumentSelection(start), session.selection)
            assertEquals(3, DocumentFormatCommands.selectionState(session).headingLevel)
            assertTrue(apply(session, DocumentFormatCommand.Backspace) is SessionResult.Applied)
            assertEquals(prefix + next, session.source)
        }
        val cut = DocumentSession("# 首\n下段。")
        cut.updateSelection(DocumentSelection(0, 1))
        assertTrue(apply(cut, DocumentFormatCommand.Backspace) is SessionResult.Applied)
        assertEquals("\n下段。", cut.source)
    }

    @Test fun blankHeadingShortcutMapsNextInputIntoTheHeadingRatherThanBeforeTheMarker() {
        for ((before, after) in listOf("" to "", "前段。\r\n\r\n" to "", "前段。\r\n\r\n" to "\r\n\r\n后段。")) {
            val session = DocumentSession(before + after)
            val offset = before.replace("\r\n", "\n").length
            val caret = DocumentSelection(offset)
            fun input(text: String) = session.replaceProjectedRange(session.selection.anchor, session.selection.anchor, text,
                session.selection, DocumentSelection(session.selection.anchor + text.length))
            session.updateSelection(caret)
            assertTrue(input("#") is SessionResult.Applied)
            assertTrue(input(" ") is SessionResult.Applied)
            val result = apply(session, DocumentFormatCommand.ApplyShortcut) as SessionResult.Applied
            assertEquals(MarkdownHeadingChange(0, 1), result.headingChange)
            assertEquals(before + "# " + after, session.source)
            assertEquals(caret, session.selection)
            assertEquals(before.length + 2, session.projection.sourceOffset(offset))
            assertTrue(input("新标题") is SessionResult.Applied)
            assertEquals(before + "# 新标题" + after, session.source)
            assertEquals(1, DocumentFormatCommands.selectionState(session).headingLevel)
        }
    }

    @Test fun headingBackspaceDoesNotTreatBodyCodeOrEscapedTextAsHeading() {
        for (source in listOf("\\# 普通段落", "前段\n\n```md\n# 代码示例\n```", "---\ntitle: metadata\n---\n正文")) {
            val session = DocumentSession(source)
            val caret = DocumentSelection(session.projection.text.indexOf('#').coerceAtLeast(0))
            val result = apply(session, DocumentFormatCommand.Backspace, caret)
            assertNull((result as? SessionResult.Applied)?.headingChange)
        }
        val literal = DocumentSession("# > 引用符号只是标题文字")
        val visible = literal.projection.text
        apply(literal, DocumentFormatCommand.Backspace)
        assertEquals("\\> 引用符号只是标题文字", literal.source)
        assertEquals(visible, literal.projection.text)
        val code = DocumentSession("# `字面量`")
        val codeVisible = code.projection.text
        apply(code, DocumentFormatCommand.Backspace)
        assertEquals("`字面量`", code.source)
        assertEquals(codeVisible, code.projection.text)
        val empty = DocumentSession("# \n\n正文")
        apply(empty, DocumentFormatCommand.Backspace)
        assertEquals("\n\n正文", empty.source)
    }

    @Test fun generatedHeadingGapIsOnlyPresentationAndExplicitLeadingLinesRemainEditable() {
        for (eol in listOf("\n", "\r\n")) {
            val yaml = listOf("---", "title: Synthetic", "author: Example", "source: https://example.com/fixture",
                "transcribed: 2026-11-19", "timing: exact", "---", "").joinToString(eol)
            val source = yaml + eol + "# 合成标题" + eol + eol + "正文。"
            val session = DocumentSession(source)
            assertEquals("合成标题\n\n正文。", session.projection.text)
            assertEquals(source, session.source)
            val caret = DocumentSelection(0)
            assertTrue(session.replaceProjectedRange(0, 0, "新", caret, DocumentSelection(1)) is SessionResult.Applied)
            assertEquals(source.replace("# 合成", "# 新合成"), session.source)
            apply(session, DocumentFormatCommand.Backspace, DocumentSelection(1))
            assertEquals(source, session.source)
            apply(session, DocumentFormatCommand.Enter, caret)
            assertEquals("\n合成标题\n\n正文。", session.projection.text)
            assertEquals(yaml + eol + eol + "# 合成标题" + eol + eol + "正文。", session.source)
            val other = DocumentSession("---${eol}meta: authored${eol}---${eol}${eol}# 合成标题")
            assertEquals("\n合成标题", other.projection.text)
            assertTrue(other.replaceProjectedRange(0, 0, "test", caret, DocumentSelection(4)) is SessionResult.Applied)
            assertEquals("---${eol}meta: authored${eol}---${eol}test${eol}# 合成标题", other.source)
        }
        val authored = "---\ntitle: My own\nauthor: Approx\nsource: https://example.com\ntiming: exact\n---\n\n# 合成标题"
        assertEquals("\n合成标题", DocumentSession(authored).projection.text)
        val projected = authored.replace("timing: exact\n", "timing: exact\ncontent_revision: 1\nupdated: 2026-11-19\ntags: []\n")
        assertEquals("合成标题", DocumentSession(projected).projection.text)
        assertEquals("\n\n合成标题", DocumentSession("\n\n# 合成标题").projection.text)
    }

    @Test fun firstEditableGapBeforeAnyRootParsesTheCompleteEscapedInput() {
        val session = DocumentSession("\n\n\n\n# Synthetic\n\nbody")
        val caret = DocumentSelection(0)
        assertTrue(session.replaceProjectedRange(0, 0, "abc#", caret, DocumentSelection(4)) is SessionResult.Applied)
        assertEquals("abc\\#\n\n\n\n# Synthetic\n\nbody", session.source)
        assertEquals("abc#\n\n\n\nSynthetic\n\nbody", session.projection.text)
        assertEquals(DocumentSession(session.source).projection.text, session.projection.text)
    }

    @Test fun allInlineFormatsRoundTripWithOneUndoEach() {
        for (mark in listOf(InlineMark.BOLD, InlineMark.ITALIC, InlineMark.STRIKE, InlineMark.CODE)) {
            val source = "前文 chosen 后文\n\n[unused]: https://example.com"
            val session = DocumentSession(source)
            val start = session.projection.text.indexOf("chosen")
            apply(session, DocumentFormatCommand.ToggleMark(mark), DocumentSelection(start, start + 6))
            assertEquals(FormatCoverage.ON, DocumentFormatCommands.selectionState(session, DocumentSelection(start, start + 6)).marks[mark])
            assertTrue(session.source.endsWith("[unused]: https://example.com"))
            session.undo(); assertEquals(source, session.source)
        }
    }

    @Test fun mixedBoldSelectionBecomesUniformThenRemovesWithoutLosingItalic() {
        val session = DocumentSession("plain **bold** *italic* tail")
        val selection = DocumentSelection(0, session.projection.text.length)
        assertEquals(FormatCoverage.MIXED, DocumentFormatCommands.selectionState(session, selection).marks[InlineMark.BOLD])
        val before = session.projection.text
        apply(session, DocumentFormatCommand.ToggleMark(InlineMark.BOLD), selection)
        assertEquals(before, session.projection.text)
        assertEquals(FormatCoverage.ON, DocumentFormatCommands.selectionState(session, selection).marks[InlineMark.BOLD])
        apply(session, DocumentFormatCommand.ToggleMark(InlineMark.BOLD), selection)
        assertEquals("plain bold *italic* tail", session.source)
    }

    @Test fun partialBoldRemovalSplitsOnlyTheSelectedRange() {
        val session = DocumentSession("**abcdef**")
        apply(session, DocumentFormatCommand.ToggleMark(InlineMark.BOLD), DocumentSelection(2, 4))
        assertEquals("**ab**cd**ef**", session.source)
        assertEquals("abcdef", session.projection.text)
        assertEquals(FormatCoverage.OFF, DocumentFormatCommands.selectionState(session, DocumentSelection(2, 4)).marks[InlineMark.BOLD])
    }

    @Test fun caretStyleOnlyBecomesDirtyOnTheNextRealInput() {
        val session = DocumentSession("正文")
        apply(session, DocumentFormatCommand.ToggleMark(InlineMark.BOLD), DocumentSelection(1))
        assertEquals("正文", session.source); assertEquals(0L, session.version)
        assertTrue(session.replaceProjectedRange(1, 1, "新", DocumentSelection(1), DocumentSelection(2)) is SessionResult.Applied)
        assertEquals("正**新**文", session.source)
        assertEquals("正新文", session.projection.text)
        assertTrue(session.replaceProjectedRange(2, 2, "文", DocumentSelection(2), DocumentSelection(3)) is SessionResult.Applied)
        assertEquals("正**新文**文", session.source)
        session.undo()
        session.undo(); assertEquals("正文", session.source)
    }

    @Test fun caretCanDisableInheritedBoldWithoutChangingOtherText() {
        val session = DocumentSession("**粗体文字**")
        apply(session, DocumentFormatCommand.ToggleMark(InlineMark.BOLD), DocumentSelection(2))
        assertTrue(session.replaceProjectedRange(2, 2, "普通", DocumentSelection(2), DocumentSelection(4)) is SessionResult.Applied)
        assertEquals("**粗体**普通**文字**", session.source)
        assertTrue(session.replaceProjectedRange(4, 4, "内容", DocumentSelection(4), DocumentSelection(6)) is SessionResult.Applied)
        assertEquals("**粗体**普通内容**文字**", session.source)
        assertEquals("粗体普通内容文字", session.projection.text)
    }

    @Test fun caretDisablingBoldAtEitherBoundaryDoesNotCreateEmptyMarkerPairs() {
        val right = DocumentSession("**粗体**")
        apply(right, DocumentFormatCommand.ToggleMark(InlineMark.BOLD), DocumentSelection(2))
        assertTrue(right.replaceProjectedRange(2, 2, "普通", DocumentSelection(2), DocumentSelection(4)) is SessionResult.Applied)
        assertEquals("**粗体**普通", right.source)
        val left = DocumentSession("**粗体**")
        apply(left, DocumentFormatCommand.ToggleMark(InlineMark.BOLD), DocumentSelection(0))
        assertTrue(left.replaceProjectedRange(0, 0, "普通", DocumentSelection(0), DocumentSelection(2)) is SessionResult.Applied)
        assertEquals("普通**粗体**", left.source)
    }

    @Test fun sharedReferenceDefinitionIsNeverModifiedWhenOneLinkChanges() {
        val source = "[第一][shared] 与 [第二][shared]\n\n[shared]: https://example.com"
        val session = DocumentSession(source)
        assertEquals("第一 与 第二\n\n", session.projection.text)
        apply(session, DocumentFormatCommand.SetLink("https://new.example"), DocumentSelection(0, 2))
        assertTrue(session.source.startsWith("[第一](https://new.example) 与 [第二][shared]"))
        assertTrue(session.source.endsWith("[shared]: https://example.com"))
    }

    @Test fun literalInputInsideCodeDoesNotEscapeOrRunShortcuts() {
        val session = DocumentSession("```kotlin\nval x = 1\n```")
        val offset = session.projection.text.indexOf("val") + 3
        assertTrue(session.replaceProjectedRange(offset, offset, " **[x]", DocumentSelection(offset), DocumentSelection(offset + 6)) is SessionResult.Applied)
        assertTrue(session.source.contains("val **[x] x"))
        assertEquals(SessionResult.Unchanged, DocumentFormatCommands.execute(session, DocumentFormatCommand.ApplyShortcut))
    }

    @Test fun listsContinueExitAndRetainTaskTogglesInOneHistory() {
        val session = DocumentSession("first\nsecond")
        apply(session, DocumentFormatCommand.SetList(DocumentListStyle.TASK), DocumentSelection(0, session.projection.text.length))
        assertEquals("- [ ] first\n- [ ] second", session.source)
        assertEquals("first\nsecond", session.projection.text)
        apply(session, DocumentFormatCommand.ToggleTask, DocumentSelection(1))
        assertTrue(session.source.startsWith("- [x] first"))
        apply(session, DocumentFormatCommand.Enter, DocumentSelection(session.projection.text.length))
        assertTrue(session.source.endsWith("second\n- [ ] "))
        apply(session, DocumentFormatCommand.Enter, session.selection)
        assertFalse(session.source.endsWith("- [ ] "))
        session.undo(); assertTrue(session.source.endsWith("- [ ] "))
    }

    @Test fun orderedContinuationAndBackspaceAtItemStartAreStructural() {
        val session = DocumentSession("8. eighth")
        apply(session, DocumentFormatCommand.Enter, DocumentSelection(session.projection.text.length))
        assertEquals("8. eighth\n9. ", session.source)
        val second = session.projection.text.length
        apply(session, DocumentFormatCommand.Backspace, DocumentSelection(second))
        assertEquals("8. eighth\n", session.source)
    }

    @Test fun quoteAndCodeKeepTheExactUntouchedParagraphAndLanguage() {
        val session = DocumentSession("引用\r\n\r\nuntouched\r\n")
        apply(session, DocumentFormatCommand.SetQuote, DocumentSelection(1))
        assertTrue(session.source.startsWith("> 引用\r\n"))
        assertEquals("引用\n\nuntouched\n", session.projection.text)
        apply(session, DocumentFormatCommand.SetQuote, DocumentSelection(1))
        assertEquals("引用\r\n\r\nuntouched\r\n", session.source)
        apply(session, DocumentFormatCommand.SetCodeBlock, DocumentSelection(1))
        assertTrue(session.source.startsWith("```\r\n引用\r\n```"))
        assertTrue(session.source.endsWith("untouched\r\n"))
        val language = DocumentSession("```kotlin\nval x = 1\n```\n\n正文")
        val end = language.projection.text.indexOf("正文")
        language.replaceProjectedRange(end, end, "新")
        assertTrue(language.source.startsWith("```kotlin\nval x = 1\n```"))
    }

    @Test fun backspaceRemovesOneVisibleGraphemeWithoutChangingSelectionOrStructureRules() {
        for (suffix in listOf("中文", "e\u0301", "👍🏽", "👩‍💻", "🇨🇳", "1️⃣")) {
            val expected = if (suffix == "中文") "前中" else "前"
            val source = "前$suffix 后"
            val caret = DocumentSelection(1 + suffix.length)
            val session = DocumentSession(source)
            apply(session, DocumentFormatCommand.Backspace, caret)
            assertEquals("$expected 后", session.source)
            session.undo()
            assertEquals(source, session.source)
            assertEquals(caret, session.selection)
        }
        val partial = DocumentSession("前e\u0301 后")
        apply(partial, DocumentFormatCommand.Backspace, DocumentSelection(2))
        assertEquals("前 后", partial.source)
    }

    @Test fun bareDomainLinkUsesHttpsAndOneUndoWithOrWithoutSelection() {
        val source = "选择文字\n\nuntouched"
        listOf(DocumentSelection(0, 2) to "[百度](https://www.baidu.com)文字",
            DocumentSelection(4) to "选择文字[百度](https://www.baidu.com)").forEach { (selection, expected) ->
            val session = DocumentSession(source)
            apply(session, DocumentFormatCommand.SetLink("www.baidu.com", "百度"), selection)
            assertEquals("$expected\n\nuntouched", session.source)
            assertEquals(1, session.historyStats.undoCount)
            assertEquals(DocumentSelection(selection.start + 2), session.selection)
            session.undo()
            assertEquals(source, session.source)
            assertEquals(selection, session.selection)
            session.redo()
            assertEquals("$expected\n\nuntouched", session.source)
            assertEquals(DocumentSelection(selection.start + 2), session.selection)
        }
    }

    @Test fun linksUseExplicitSafePolicyAndRemovalKeepsTheLabel() {
        val session = DocumentSession("label\n\nuntouched")
        apply(session, DocumentFormatCommand.SetLink("https://example.com/path"), DocumentSelection(0, 5))
        assertTrue(session.source.startsWith("[label](https://example.com/path)"))
        assertEquals("label\n\nuntouched", session.projection.text)
        apply(session, DocumentFormatCommand.RemoveLink, DocumentSelection(2))
        assertEquals("label\n\nuntouched", session.source)
        val result = DocumentFormatCommands.execute(session, DocumentFormatCommand.SetLink("javascript:alert(1)"), DocumentSelection(0, 5))
        assertTrue(result is SessionResult.Rejected)
        assertEquals("label\n\nuntouched", session.source)
    }

    @Test fun continuousTypingMergesButSelectionAndFormattingBreakTheGroup() {
        val session = DocumentSession("")
        for (char in "abc") {
            val offset = session.projection.text.length
            session.replaceProjectedRange(offset, offset, char.toString(), DocumentSelection(offset), DocumentSelection(offset + 1))
        }
        assertEquals(1, session.historyStats.undoCount)
        session.undo(); assertEquals("", session.source)
        session.redo(); assertEquals("abc", session.source)
        session.updateSelection(DocumentSelection(0))
        session.replaceProjectedRange(0, 0, "中", DocumentSelection(0), DocumentSelection(1))
        assertEquals(2, session.historyStats.undoCount)
    }

    @Test fun atomicTablesAndImagesHaveCompleteOwnedSourceRanges() {
        val source = "| A | B |\n|---|---|\n| one | two |\n| three | four |\n\n![alt](assets/image.png)\n\n末尾"
        val session = DocumentSession(source)
        assertTrue(session.projection.nodes.any { it.node.atomic?.rows?.size == 3 })
        val image = session.projection.nodes.single { it.node.atomic?.kind == "image" }
        assertTrue(session.replaceProjectedRange(image.start, image.end, "", DocumentSelection(image.start, image.end), DocumentSelection(image.start)) is SessionResult.Applied)
        assertFalse(session.source.contains("![alt]")); assertTrue(session.source.contains("| three | four |"))
        session.undo(); assertEquals(source, session.source)
    }

    @Test fun inlineImageIsOneOwnedRangeAndDeleteUndoPreservesAdjacentText() {
        val source = "before ![替代文字](assets/image.png) after\n\nuntouched"
        val session = DocumentSession(source)
        val block = session.projection.nodes.first()
        val atom = block.node.inlineAtoms.single()
        assertEquals("image", atom.node.kind)
        assertEquals("替代文字", atom.node.text)
        assertEquals("before \uFFFC after\n\nuntouched", session.projection.text)
        val selection = DocumentSelection(block.start + atom.start, block.start + atom.end)
        assertTrue(session.replaceProjectedRange(selection.start, selection.end, "", selection, DocumentSelection(selection.start)) is SessionResult.Applied)
        assertEquals("before  after\n\nuntouched", session.source)
        session.undo(); assertEquals(source, session.source)
    }

    @Test fun shortcutTriggerAndConversionUndoTogetherAndCodeIsExcluded() {
        val session = DocumentSession("")
        assertTrue(session.replaceProjectedRange(0, 0, "#", DocumentSelection(0), DocumentSelection(1)) is SessionResult.Applied)
        assertTrue(session.replaceProjectedRange(1, 1, " ", DocumentSelection(1), DocumentSelection(2)) is SessionResult.Applied)
        apply(session, DocumentFormatCommand.ApplyShortcut)
        assertEquals("# ", session.source)
        assertEquals(1, session.historyStats.undoCount)
        session.undo(); assertEquals("", session.source)
    }

    @Test fun nestedEmptyListExitsExactlyOneLevelAndCanThenExitTheTopLevel() {
        val session = DocumentSession("- parent\n  - ")
        apply(session, DocumentFormatCommand.Enter, DocumentSelection(session.projection.text.length))
        assertEquals("- parent\n- ", session.source)
        apply(session, DocumentFormatCommand.Enter, session.selection)
        assertEquals("- parent\n", session.source)
        session.undo(); assertEquals("- parent\n- ", session.source)
        session.undo(); assertEquals("- parent\n  - ", session.source)
    }

    @Test fun nestedTaskOutdentsToTheParentOrderedMarkerAndBackspaceReducesOneQuoteLevel() {
        val ordered = DocumentSession("4. parent\n   - [ ] ")
        apply(ordered, DocumentFormatCommand.Enter, DocumentSelection(ordered.projection.text.length))
        assertEquals("4. parent\n5. ", ordered.source)
        val quote = DocumentSession("> > quoted")
        apply(quote, DocumentFormatCommand.Backspace, DocumentSelection(0))
        assertEquals("> quoted", quote.source)
        apply(quote, DocumentFormatCommand.Backspace, DocumentSelection(0))
        assertEquals("quoted", quote.source)
    }

    @Test fun backspaceAtQuotedTaskStartDropsOnlyTheTaskContainer() {
        val session = DocumentSession("> - [ ] task")
        apply(session, DocumentFormatCommand.Backspace, DocumentSelection(0))
        assertEquals("> task", session.source)
        assertEquals("task", session.projection.text)
    }
}
