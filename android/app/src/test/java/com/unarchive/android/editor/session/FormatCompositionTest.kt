package com.unarchive.android.editor.session

import org.junit.Assert.*
import org.junit.Test

class FormatCompositionTest {
    private fun apply(doc: DocumentSession, command: DocumentFormatCommand, selection: DocumentSelection = doc.selection) {
        val result = DocumentFormatCommands.execute(doc, command, selection)
        assertTrue("$command: $result", result is SessionResult.Applied)
    }

    @Test fun listHeadingAndAlignmentAreIndependentInBothOrders() {
        val raw = "前段保留\n\n部分文字\n\n后段保留"
        for (level in 1..6) for (style in listOf(DocumentListStyle.ORDERED, DocumentListStyle.UNORDERED)) for (headingFirst in listOf(true, false)) {
            val doc = DocumentSession(raw)
            val start = raw.indexOf("部分文字")
            doc.updateSelection(DocumentSelection(start + 3, start + 1))
            val heading = DocumentFormatCommand.SetBlockStyle(level)
            val list = DocumentFormatCommand.SetList(style)
            apply(doc, if (headingFirst) heading else list)
            apply(doc, if (headingFirst) list else heading)
            fun verify(session: DocumentSession, listStyle: DocumentListStyle?, headingLevel: Int, alignment: ProjectAlignment) {
                val state = DocumentFormatCommands.selectionState(session, doc.selection)
                assertEquals(raw, session.projection.text)
                assertEquals(DocumentSelection(start + 3, start + 1), doc.selection)
                assertEquals(listStyle, state.listStyle)
                assertEquals(headingLevel, state.headingLevel)
                assertEquals(StyleValue.Uniform(alignment), state.alignment)
            }
            verify(doc, style, level, ProjectAlignment.LEFT)
            apply(doc, DocumentFormatCommand.SetAlignment(ProjectAlignment.CENTER))
            val tag = "<span data-unarchive-block=\"v1;align=center\"></span>"
            assertTrue(doc.source, doc.source.contains("${"#".repeat(level)} $tag"))
            verify(doc, style, level, ProjectAlignment.CENTER)
            val before = doc.source
            apply(doc, list)
            assertEquals(raw.replace("部分文字", "${"#".repeat(level)} $tag" + "部分文字"), doc.source)
            verify(doc, null, level, ProjectAlignment.CENTER)
            verify(DocumentSession(doc.source), null, level, ProjectAlignment.CENTER)
            assertTrue(doc.undo() is SessionResult.Applied)
            assertEquals(before, doc.source)
            verify(doc, style, level, ProjectAlignment.CENTER)
            assertTrue(doc.redo() is SessionResult.Applied)
            apply(doc, list)
            apply(doc, DocumentFormatCommand.SetBlockStyle(0))
            verify(doc, style, 0, ProjectAlignment.CENTER)
        }
    }

    @Test fun onlyTheTargetListItemIsAHeadingAndEscapedHashRemainsText() {
        val doc = DocumentSession("- 同项标题\n- 其他项\n- \\# 字面")
        val text = doc.projection.text
        val first = text.indexOf("同项标题")
        val other = text.indexOf("其他项")
        apply(doc, DocumentFormatCommand.SetBlockStyle(1), DocumentSelection(first + 1))
        assertEquals("- # 同项标题\n- 其他项\n- \\# 字面", doc.source)
        assertEquals(text, doc.projection.text)
        assertEquals(1, DocumentFormatCommands.selectionState(doc, doc.selection).headingLevel)
        assertEquals(0, DocumentFormatCommands.selectionState(doc, DocumentSelection(other + 1)).headingLevel)
        assertTrue(doc.projection.nodes.none { it.node.headingLevel != 0 })
    }

    @Test fun taskListAndHeadingReplaceEachOtherInOneUndoableCommand() {
        val block = "<span data-unarchive-block=\"v1;align=center;indent=1\"></span>"
        val source = "前段\r\n\r\n- [x] ${block}*项目*\r\n\r\n后段"
        val doc = DocumentSession(source)
        val visible = doc.projection.text
        val index = visible.indexOf("项目")
        val selection = DocumentSelection(index + 2, index)
        fun assertStyle(level: Int, list: DocumentListStyle?) {
            assertEquals(visible, doc.projection.text)
            assertEquals(selection, doc.selection)
            val state = DocumentFormatCommands.selectionState(doc)
            assertEquals(level, state.headingLevel)
            assertEquals(list, state.listStyle)
            assertEquals(StyleValue.Uniform(ProjectAlignment.CENTER), state.alignment)
            assertEquals(StyleValue.Uniform(1), state.indent)
            assertEquals(FormatCoverage.ON, state.marks[InlineMark.ITALIC])
        }
        val heading = DocumentFormatCommand.SetBlockStyle(3)
        val task = DocumentFormatCommand.SetList(DocumentListStyle.TASK)
        apply(doc, heading, selection)
        val headingSource = source.replace("- [x] ", "### ")
        assertEquals(headingSource, doc.source)
        assertStyle(3, null)
        assertEquals(1, doc.historyStats.undoCount)
        assertTrue(doc.undo() is SessionResult.Applied)
        assertEquals(source, doc.source)
        assertStyle(0, DocumentListStyle.TASK)
        assertTrue(doc.redo() is SessionResult.Applied)
        assertEquals(headingSource, doc.source)
        apply(doc, task)
        assertEquals(source.replace("[x]", "[ ]"), doc.source)
        assertStyle(0, DocumentListStyle.TASK)
        assertTrue(doc.undo() is SessionResult.Applied)
        assertEquals(headingSource, doc.source)
        assertTrue(doc.redo() is SessionResult.Applied)
        apply(doc, task)
        assertStyle(0, null)
    }

    @Test fun taskReplacementRemovesOnlyRealSelectedHeadingSyntaxAndPreservesCheckedItemsInMixedSelection() {
        val source = "前段\n\n1. ## *标题* ##\n\n- [x] 任务内容\n\n- \\# 字面\n\n后段"
        val doc = DocumentSession(source)
        val visible = doc.projection.text
        val selection = DocumentSelection(visible.indexOf("字面") + 2, visible.indexOf("标题"))
        apply(doc, DocumentFormatCommand.SetList(DocumentListStyle.TASK), selection)
        assertEquals("前段\n\n- [ ] *标题*\n\n- [x] 任务内容\n\n- [ ] \\# 字面\n\n后段", doc.source)
        assertEquals(visible, doc.projection.text)
        assertEquals(selection, doc.selection)
        assertEquals(1, doc.historyStats.undoCount)
        assertTrue(doc.undo() is SessionResult.Applied)
        assertEquals(source, doc.source)
    }

    @Test fun headingToTaskDoesNotTurnLiteralHashIntoAHeading() {
        val decoration = "<span data-unarchive-block=\"v1;align=right\"></span>"
        for (tag in listOf("", decoration)) {
            val doc = DocumentSession("## $tag# 字面 ##")
            assertEquals("# 字面", doc.projection.text)
            apply(doc, DocumentFormatCommand.SetList(DocumentListStyle.TASK), DocumentSelection(2))
            assertEquals("- [ ] $tag\\# 字面", doc.source)
            assertEquals("# 字面", DocumentSession(doc.source).projection.text)
            assertEquals(0, DocumentFormatCommands.selectionState(doc).headingLevel)
        }
    }

    @Test fun blockReplacementDoesNotPartiallyModifySelectionWithCode() {
        val raw = "## 标题\n\n```txt\n- [x] 示例\n```"
        val doc = DocumentSession(raw)
        val selection = DocumentSelection(doc.projection.text.length, 0)
        val result = DocumentFormatCommands.execute(doc, DocumentFormatCommand.SetList(DocumentListStyle.TASK), selection)
        assertTrue(result is SessionResult.Rejected)
        assertEquals(raw, doc.source)
        assertEquals(0, doc.historyStats.undoCount)
    }

    @Test fun oldTaskHeadingRendersAsTaskBodyWithoutRewritingItsSource() {
        val source = "- [x] ### 旧任务 ###\n- [ ] 后续"
        val doc = DocumentSession(source)
        assertEquals("旧任务\n后续", doc.projection.text)
        assertEquals(source, doc.source)
        assertEquals(0, doc.historyStats.undoCount)
        val state = DocumentFormatCommands.selectionState(doc, DocumentSelection(1))
        assertEquals(0, state.headingLevel)
        assertEquals(DocumentListStyle.TASK, state.listStyle)
        assertTrue(doc.projection.nodes.single().node.lines.first().checked)
    }

    @Test fun inlineMarksComposeWithoutAddingVisibleCharactersAndEachCanBeRemoved() {
        val u = DocumentFormatCommand.ToggleUnderline
        val s = DocumentFormatCommand.ToggleMark(InlineMark.STRIKE)
        val i = DocumentFormatCommand.ToggleMark(InlineMark.ITALIC)
        for (raw in listOf("句首部分文字句尾", "AlphaSelectedOmega", "句首，部分文字。句尾")) {
            val target = if (raw.startsWith("Alpha")) "Selected" else "部分文字"
            val a = raw.indexOf(target); val b = a + target.length
            for (selection in listOf(DocumentSelection(a, b), DocumentSelection(b, a))) {
                for (order in listOf(listOf(u, s, i), listOf(s, u, i), listOf(u, i, s), listOf(s, i, u), listOf(i, s, u))) {
                    val doc = DocumentSession(raw)
                    doc.updateSelection(selection)
                    for (command in order) apply(doc, command)
                    fun verify(sessions: DocumentSession, strike: Boolean, italic: Boolean, underline: Boolean) {
                        assertEquals(raw, sessions.projection.text)
                        assertEquals(selection, doc.selection)
                        val state = DocumentFormatCommands.selectionState(sessions, selection)
                        assertEquals(if (strike) FormatCoverage.ON else FormatCoverage.OFF, state.marks[InlineMark.STRIKE])
                        assertEquals(if (italic) FormatCoverage.ON else FormatCoverage.OFF, state.marks[InlineMark.ITALIC])
                        assertEquals(StyleValue.Uniform(underline), state.underline)
                    }
                    verify(DocumentSession(doc.source), true, true, true)
                    val complete = doc.source
                    for (remove in listOf(i, s, u)) {
                        apply(doc, remove)
                        verify(doc, remove != s, remove != i, remove != u)
                        assertTrue(doc.undo() is SessionResult.Applied)
                        assertEquals(complete, doc.source)
                        verify(doc, true, true, true)
                        assertTrue(doc.redo() is SessionResult.Applied)
                        verify(doc, remove != s, remove != i, remove != u)
                        assertTrue(doc.undo() is SessionResult.Applied)
                    }
                }
            }
        }
    }

    @Test fun aLineBreakInsideTheFallbackKeepsBothSidesEditable() {
        for (prefix in listOf("", "- ", "- [x] ")) {
            val doc = DocumentSession(prefix + "句首部分文字句尾")
            val from = doc.projection.text.indexOf("部分文字")
            val end = from + 4
            apply(doc, DocumentFormatCommand.ToggleUnderline, DocumentSelection(from, end))
            apply(doc, DocumentFormatCommand.ToggleMark(InlineMark.STRIKE))
            apply(doc, DocumentFormatCommand.ToggleMark(InlineMark.ITALIC))
            val caret = from + 2
            apply(doc, DocumentFormatCommand.Enter, DocumentSelection(caret))
            assertEquals("句首部分\n文字句尾", doc.projection.text)
            assertFalse(DocumentSession(doc.source).projection.text.contains("data-unarchive"))
            for (text in listOf("部分", "文字")) {
                val pos = doc.projection.text.indexOf(text)
                val state = DocumentFormatCommands.selectionState(doc, DocumentSelection(pos, pos + text.length))
                assertEquals(StyleValue.Uniform(true), state.underline)
                assertEquals(FormatCoverage.ON, state.marks[InlineMark.ITALIC])
                assertEquals(FormatCoverage.ON, state.marks[InlineMark.STRIKE])
            }
        }
    }

    @Test fun typingWithTheFallbackToggledOffDoesNotInsertItsDelimiters() {
        val doc = DocumentSession("句首部分文字句尾")
        val i = DocumentFormatCommand.ToggleMark(InlineMark.ITALIC)
        apply(doc, DocumentFormatCommand.ToggleMark(InlineMark.STRIKE), DocumentSelection(2, 6))
        apply(doc, i)
        val caret = DocumentSelection(4)
        assertEquals(SessionResult.Unchanged, DocumentFormatCommands.execute(doc, i, caret))
        val result = doc.replaceProjectedRange(4, 4, "新")
        assertTrue(result.toString(), result is SessionResult.Applied)
        assertEquals("句首部分新文字句尾", DocumentSession(doc.source).projection.text)
        val before = DocumentFormatCommands.selectionState(doc, DocumentSelection(2, 4))
        val typed = DocumentFormatCommands.selectionState(doc, DocumentSelection(4, 5))
        assertEquals(FormatCoverage.ON, before.marks[InlineMark.ITALIC])
        assertEquals(FormatCoverage.OFF, typed.marks[InlineMark.ITALIC])
        assertEquals(FormatCoverage.ON, typed.marks[InlineMark.STRIKE])
    }

}
