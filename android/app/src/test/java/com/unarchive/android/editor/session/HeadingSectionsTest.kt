package com.unarchive.android.editor.session

import com.unarchive.android.editor.clipboard.ClipboardNormalizer
import com.unarchive.android.editor.projection.NoteNavigationIndex
import org.junit.Assert.*
import org.junit.Test

class HeadingSectionsTest {
    private fun DocumentSession.id(title: String) = navigationSnapshot().projection.nodes.single { it.node.text == title }.node.id

    @Test fun foldedSectionsHideDescendantsWithoutChangingSourceAndRestoreNestedChoices() {
        val source = "# Parent\r\n\r\nbody\r\n\r\n### Child\r\n\r\nchild content\r\n\r\n## Sibling\r\n\r\nsibling content\r\n\r\n# End\r\n\r\nend body"
        val doc = DocumentSession(source)
        val parent = doc.id("Parent"); val child = doc.id("Child")
        assertFalse(doc.isHeadingCollapsed(parent))
        assertTrue(doc.toggleHeading(child))
        assertFalse(doc.projection.text.contains("child content"))
        assertTrue(doc.toggleHeading(parent))
        assertEquals("Parent\n\nEnd\n\nend body", doc.projection.text)
        assertFalse(doc.toggleHeading(child))
        assertTrue(doc.toggleHeading(parent))
        assertTrue(doc.isHeadingCollapsed(child))
        assertTrue(doc.projection.text.contains("Child\n\nSibling"))
        assertEquals(source, doc.source)
        assertEquals(0L, doc.version)
        assertFalse(doc.canUndo)
        assertEquals(source, DocumentSession(doc.source).source)
        assertTrue(DocumentSession(doc.source).projection.text.contains("child content"))
    }

    @Test fun sectionBoundaryIgnoresListAndCodeHeadingsAndEmptySiblingsAndDoesNotLeakHiddenMarkdown() {
        val source = "# Empty sibling\n\n# A\n\n- # List heading\n\n```\n# code\n```\n\n<!-- invisible -->\n\n# B\n\nbody"
        val doc = DocumentSession(source)
        assertFalse(doc.hasHeadingSection(doc.id("Empty sibling")))
        assertTrue(doc.toggleHeading(doc.id("A")))
        assertEquals("Empty sibling\n\nA\n\nB\n\nbody", doc.projection.text)
        assertTrue(doc.toggleHeading(doc.id("B")))
        assertTrue(doc.projection.text.endsWith("B"))
    }

    @Test fun copyOfFoldedTitleIncludesNestedFormattedBodyWithoutOpeningIt() {
        val source = "# Topic\n\n**body**\n\n## Sub\n\nchild\n\n# Next\n\noutside"
        val doc = DocumentSession(source)
        val id = doc.id("Topic")
        assertTrue(doc.toggleHeading(id))
        val (full, selection) = doc.copyHeadingSelection(DocumentSelection(0, "Topic".length))
        val payload = ClipboardNormalizer.selection(doc.source, full, selection)
        assertEquals("Topic\n\nbody\n\nSub\n\nchild", payload.plainText)
        assertEquals("# Topic\n\n**body**\n\n## Sub\n\nchild", payload.markdown)
        assertTrue(doc.isHeadingCollapsed(id))
        assertFalse(payload.plainText.contains("outside"))
    }

    @Test fun revealExpandsOnlyTheNeededPathAndNavigationUsesFullDocument() {
        val source = "# A\n\n## Nested\n\nneedle\n\n# B\n\nother"
        val doc = DocumentSession(source)
        val a = doc.id("A"); val nested = doc.id("Nested"); val b = doc.id("B")
        for (id in listOf(nested, a, b)) assertTrue(doc.toggleHeading(id))
        val full = doc.navigationSnapshot()
        val index = NoteNavigationIndex(full.projection, full.version)
        assertEquals(listOf("A", "Nested", "B"), index.outline.map { it.title })
        val hit = index.find("needle").single()
        assertTrue(doc.expandFoldAtSource(source.indexOf("## Nested")))
        assertTrue(doc.isHeadingCollapsed(nested))
        assertTrue(doc.expandFoldAtSource(hit.sourceStart))
        assertTrue(doc.projection.text.contains("needle"))
        assertTrue(doc.isHeadingCollapsed(b))
        assertFalse(doc.projection.text.contains("other"))
    }

    @Test fun formattingOrReplacingFoldedHeadingOpensOnceAndDoesNotFormatItsBody() {
        val source = "# Topic\n\nbody\n\n# Other\n\nuntouched"
        val doc = DocumentSession(source)
        val topic = doc.id("Topic"); val other = doc.id("Other")
        assertTrue(doc.toggleHeading(topic)); assertTrue(doc.toggleHeading(other))
        val selection = DocumentSelection(0, 5)
        assertTrue(DocumentFormatCommands.execute(doc, DocumentFormatCommand.ToggleMark(InlineMark.ITALIC), selection) is SessionResult.Applied)
        assertEquals("# *Topic*\n\nbody\n\n# Other\n\nuntouched", doc.source)
        assertTrue(doc.projection.text.contains("body")); assertTrue(doc.isHeadingCollapsed(other))
        assertEquals(1, doc.historyStats.undoCount)
        assertTrue(doc.undo() is SessionResult.Applied)
        assertEquals(source, doc.source)
        assertTrue(doc.toggleHeading(doc.id("Topic")))
        val typed = doc.replaceProjectedRange(5, 5, "!", DocumentSelection(5))
        assertTrue(typed is SessionResult.Applied && typed.reprojected)
        assertEquals("# Topic!\n\nbody\n\n# Other\n\nuntouched", doc.source)
        assertEquals(DocumentSelection(6), doc.selection)
    }

    @Test fun selectionAcrossCollapsedBodyPerformsTheEquivalentUnfoldedEditAndCanUndoIt() {
        val source = "# A\n\nbody\n\n# B\n\nlast"
        val reference = DocumentSession(source)
        val folded = DocumentSession(source)
        assertTrue(folded.toggleHeading(folded.id("A")))
        val foldedSelection = DocumentSelection(0, folded.projection.text.indexOf("B"))
        val fullSelection = DocumentSelection(0, reference.projection.text.indexOf("B"))
        val command = DocumentFormatCommand.ReplaceSelection("", false, EditOrigin.CUT)
        assertTrue(DocumentFormatCommands.execute(reference, command, fullSelection) is SessionResult.Applied)
        assertTrue(DocumentFormatCommands.execute(folded, command, foldedSelection) is SessionResult.Applied)
        assertEquals(reference.source, folded.source)
        assertTrue(folded.undo() is SessionResult.Applied)
        assertEquals(source, folded.source)
    }

    @Test fun undoAfterAnUnrelatedFoldRestoresTheLogicalCaretAndLeavesTheFoldAlone() {
        val source = "# A\n\nbody\n\n# B\n\nlast"
        val doc = DocumentSession(source)
        val end = doc.projection.text.length
        doc.updateSelection(DocumentSelection(end))
        assertTrue(doc.replaceProjectedRange(end, end, "!") is SessionResult.Applied)
        assertTrue(doc.toggleHeading(doc.id("A")))
        assertTrue(doc.undo() is SessionResult.Applied)
        assertEquals(source, doc.source)
        assertEquals(doc.projection.text.length, doc.selection.anchor)
        assertTrue(doc.isHeadingCollapsed(doc.id("A")))
        assertTrue(doc.redo() is SessionResult.Applied)
        assertEquals(doc.projection.text.length, doc.selection.anchor)
        assertTrue(doc.isHeadingCollapsed(doc.id("A")))
    }

    @Test fun editingTitleThroughSourceAlsoRevealsOnlyItsOwnFold() {
        val source = "# A\n\nbody\n\n# B\n\nother"
        val doc = DocumentSession(source)
        assertTrue(doc.toggleHeading(doc.id("A")))
        assertTrue(doc.toggleHeading(doc.id("B")))
        assertTrue(doc.replaceSource(2, 3, "New title") is SessionResult.Applied)
        assertEquals(source.replace("# A", "# New title"), doc.source)
        assertTrue(doc.projection.text.contains("body"))
        assertFalse(doc.projection.text.contains("other"))
    }
    @Test fun preparedHeadingProjectionDoesNotOverwriteNewerInputOrMoveAChangedSelectionBack() {
        val document = DocumentSession("# 第一节\n\n正文\n\n# 第二节\n\n尾段")
        val id = document.projection.nodes.first().node.id
        val first = checkNotNull(document.prepareHeadingProjection(id, collapse = true))
        val collapsed = document.buildHeadingProjection(first)
        val latestSelection = DocumentSelection(document.projection.text.indexOf("尾段"))
        document.updateSelection(latestSelection)
        assertTrue(document.commitHeadingProjection(first, collapsed))
        assertEquals(DocumentSelection(collapsed.text.indexOf("尾段")), document.selection)
        assertEquals(0L, document.version)

        val second = checkNotNull(document.prepareHeadingProjection(id, collapse = false))
        val expanded = document.buildHeadingProjection(second)
        val end = collapsed.text.length
        assertTrue(document.replaceProjectedRange(end, end, "新增") is SessionResult.Applied)
        assertFalse(document.commitHeadingProjection(second, expanded))
        assertTrue(document.source.endsWith("尾段新增"))
        assertTrue(document.isHeadingCollapsed(id))
    }
}
