package com.unarchive.android.editor.session

import org.junit.Assert.*
import org.junit.Test

class DividerInputTest {
    @Test fun dividerPlacesCaretOnWritableNextLineAndRedoRestoresThatCaret() {
        for ((source, selection) in listOf(
            "" to DocumentSelection(),
            "**起点**" to DocumentSelection(2),
            "起点\r\n\r\n尾段" to DocumentSelection(2),
            "前段内容\n\n尾段" to DocumentSelection(7, 2),
        )) {
            val session = DocumentSession(source)
            val result = DocumentFormatCommands.execute(session, DocumentFormatCommand.InsertDivider, selection)
            assertTrue(result.toString(), result is SessionResult.Applied)
            val text = session.projection.text
            val divider = text.indexOf('\uFFFC')
            assertTrue(divider >= 0)
            assertEquals(DocumentSelection(divider + 2), session.selection)
            assertEquals('\n', text[divider + 1])
            assertEquals('\n', text[divider + 2])
            val inserted = session.source
            val at = session.selection.anchor
            assertTrue(session.replaceProjectedRange(at, at, "跟随") is SessionResult.Applied)
            assertEquals(text.replaceRange(at, at, "跟随"), session.projection.text)
            if (source.contains("**")) assertTrue(inserted.startsWith(source))
            assertTrue(session.undo() is SessionResult.Applied)
            assertTrue(session.undo() is SessionResult.Applied)
            assertEquals(source, session.source)
            assertEquals(selection, session.selection)
            assertTrue(session.redo() is SessionResult.Applied)
            assertEquals(inserted, session.source)
            assertEquals(DocumentSelection(at), session.selection)
        }
    }

    @Test fun inputBetweenManuallyInsertedDividersCanCommitAndUndo() {
        val session = DocumentSession("起点")
        val atEnd = DocumentSelection(2)
        repeat(2) {
            val result = DocumentFormatCommands.execute(session, DocumentFormatCommand.InsertDivider, atEnd)
            assertTrue(result.toString(), result is SessionResult.Applied)
        }
        val before = session.source
        val projected = session.projection.text
        val right = projected.lastIndexOf('\uFFFC')
        assertEquals(2, projected.count { it == '\uFFFC' })
        assertEquals('\n', projected[right - 1])
        val at = right - 1
        val result = session.replaceProjectedRange(at, at, "中文")
        assertTrue(result.toString(), result is SessionResult.Applied)
        assertEquals(projected.replaceRange(at, at, "中文"), session.projection.text)
        assertEquals(session.projection.text, DocumentSession(session.source).projection.text)
        assertTrue(session.undo() is SessionResult.Applied)
        assertEquals(before, session.source)
    }

    @Test fun typingBetweenLegacyDashRulesKeepsBothRulesAndUntouchedSource() {
        for (eol in listOf("\n", "\r\n")) {
            val source = listOf("已有标题", "---", "", "---", "", "-----  ", "", "尾段", "").joinToString(eol)
            val session = DocumentSession(source)
            val before = session.projection.text
            val at = before.lastIndexOf('\uFFFC') - 1
            val result = session.replaceProjectedRange(at, at, "中文")
            assertTrue(result.toString(), result is SessionResult.Applied)
            assertEquals(before.replaceRange(at, at, "中文"), session.projection.text)
            assertEquals(session.projection.text, DocumentSession(session.source).projection.text)
            assertEquals(listOf("已有标题", "---", "", "---", "中文", "*****  ", "", "尾段", "").joinToString(eol), session.source)
            val caret = session.selection.anchor
            assertTrue(session.replaceProjectedRange(caret, caret, "续") is SessionResult.Applied)
            assertTrue(session.source.contains("中文续${eol}*****  "))
        }
    }
    @Test fun replacingTheNewlineBeforeALegacyDividerRecordsOneUndoTransaction() {
        val source = "起点\n\n---\n\n---\n\n尾段"
        val doc = DocumentSession(source)
        val text = doc.projection.text
        assertEquals(2, text.count { it == '\uFFFC' })
        val at = text.lastIndexOf('\uFFFC') - 1
        val reversed = DocumentSelection(at + 1, at)
        val result = doc.replaceProjectedRange(at, at + 1, "替换\n", selectionBefore = reversed)
        assertTrue(result.toString(), result is SessionResult.Applied)
        assertEquals("起点\n\n---\n替换\n***\n\n尾段", doc.source)
        assertEquals(text.replaceRange(at, at + 1, "替换\n"), doc.projection.text)
        assertEquals(1, doc.historyStats.undoCount)
        assertTrue(doc.undo() is SessionResult.Applied)
        assertEquals(source, doc.source)
        assertEquals(reversed, doc.selection)
    }

    @Test fun aLegacyRuleThatIsStillSeparatedIsNotRewritten() {
        val source = "起点\n\n---\n\n\n---"
        val doc = DocumentSession(source)
        val at = doc.projection.text.indexOf('\uFFFC') + 2
        val result = doc.replaceProjectedRange(at, at, "保留空白")
        assertTrue(result.toString(), result is SessionResult.Applied)
        assertEquals("起点\n\n---\n保留空白\n\n---", doc.source)
    }
}
