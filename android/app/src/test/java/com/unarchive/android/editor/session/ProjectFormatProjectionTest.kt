package com.unarchive.android.editor.session

import com.unarchive.android.asr.TranscriptTimingAccuracy
import com.unarchive.android.card.CardStageState
import com.unarchive.android.card.FileNoteContentRepository
import com.unarchive.android.card.KnowledgeCard
import com.unarchive.android.card.KnowledgeCardId
import com.unarchive.android.card.NoteConditionalSaveResult
import com.unarchive.android.card.NoteContent
import com.unarchive.android.card.toNoteDocument
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectFormatProjectionTest {
    @get:Rule val folder = TemporaryFolder()

    private val redUnderlineOnPink = ProjectInlineStyle(true, ProjectForeground.RED, ProjectHighlight.PINK)
    private fun styled(text: String, style: String = "u;fg=red;bg=pink") =
        "<span data-unarchive-inline=\"v1;$style\">$text</span>"
    private fun block(style: String = "align=center;indent=2") = "<span data-unarchive-block=\"v1;$style\"></span>"
    private fun DocumentProjection.styles() = nodes.flatMap { it.node.projectInline }
    private fun DocumentProjection.blocks() = nodes.flatMap { it.node.lines }.mapNotNull { it.projectStyle }
    private fun DocumentProjection.compatibilitySignature() = text to nodes.map { block ->
        Triple(block.node.kind to block.node.headingLevel,
            block.node.marks.map { listOf(it.kind, it.start, it.end, it.destination) },
            block.node.lines.map { listOf(it.listStyle, it.ordinal, it.checked, it.indent, it.quoteDepth) })
    }
    private fun DocumentProjection.localSignature() = nodes.map { it.copy(node = it.node.copy(id = 0)) }
    private fun assertEquivalentAfterReparse(session: DocumentSession) {
        val fresh = DocumentSession(session.source).projection
        assertEquals(fresh.text, session.projection.text)
        assertEquals(fresh.characterSources, session.projection.characterSources)
        assertEquals(fresh.localSignature(), session.projection.localSignature())
    }

    @Test fun projectTokensAreTransparentToMarkdownEmphasisAndLinkLabels() {
        for ((plain, marked) in listOf(
            "前**合成**后" to "前**${styled("合成")}**后",
            "前*合成*后" to "前*${styled("合成")}*后",
            "前~~合成~~后" to "前~~${styled("合成")}~~后",
            "[前**合成**后](https://example.com)" to "[前**${styled("合成")}**后](https://example.com)",
            "前[链接标签](https://example.com)后" to "前[链接${styled("标签")}](https://example.com)后",
            "前**合成**后" to "前${styled("**合成**")}后",
        )) {
            val baseline = DocumentSession(plain).projection
            val actual = DocumentSession(marked).projection
            assertEquals(plain, baseline.compatibilitySignature(), actual.compatibilitySignature())
            assertEquals(redUnderlineOnPink, actual.styles().single().style)
        }
    }

    @Test fun acceptsBlockStylesOnlyAfterRealPrefixesAndKeepsStructuralSemantics() {
        val p = "###### 标题 ###\r\n\r\n9. 甲\r\n   续行\r\n10. 次项\r\n\r\n- [x] 已完成\r\n  - 子项"
        val s = "###### ${block()}标题 ###\r\n\r\n9. ${block("indent=1")}甲\r\n   续行\r\n10. 次项\r\n\r\n- [x] ${block("align=right")}已完成\r\n  - ${styled("子项", "fg=blue")}"
        val baseline = DocumentSession(p).projection
        val actual = DocumentSession(s).projection
        assertEquals(baseline.compatibilitySignature(), actual.compatibilitySignature())
        assertEquals(listOf(ProjectBlockStyle(ProjectAlignment.CENTER, 2), ProjectBlockStyle(ProjectAlignment.LEFT, 1),
            ProjectBlockStyle(ProjectAlignment.RIGHT, 0)), actual.blocks())
        assertEquals(ProjectForeground.BLUE, actual.styles().single().style.foreground)
        assertTrue(actual.nodes.any { it.node.lines.any { line -> line.checked } })
        assertTrue(actual.nodes.all { s.substring(it.node.start, it.node.end) == it.node.raw })
    }

    @Test fun protectedBlockKindsAndBareMarkersDoNotAffectAnIndependentValidParagraph() {
        for (protected in listOf("[例]: https://example.com\n\n[例]", "***", "", "- 新列表", "## 新标题", "![图](picture.png)")) {
            val unsafe = block() + protected
            val source = "$unsafe\n\n独立${styled("文字")}。"
            val actual = DocumentSession(source).projection
            assertEquals(protected, DocumentSession(unsafe).projection.text + "\n\n独立文字。", actual.text)
            assertEquals(redUnderlineOnPink, actual.styles().single().style)
            assertTrue(actual.blocks().isEmpty())
        }
    }

    @Test fun unownedAndMalformedMarkupAndLiteralCodeRemainUnderExistingMarkdownRules() {
        val samples = listOf(
            "`${styled("内容")}`", "```md\n${styled("内容")}\n```", "    ${styled("内容")}",
            "\\<span data-unarchive-inline=\"v1;u\">内容\\</span>", "<div>\n${styled("内容")}\n</div>",
            "前<span data-unarchive-inline=\"v2;u\">未知</span>后",
            "前<span data-unarchive-inline=\"v1;u\">未闭合后",
            "前<span data-unarchive-inline=\"v1;fg=invalid\">值不合法</span>后",
            "前<span data-unarchive-inline=\"v1;u\" class=\"other\">额外属性</span>后",
            "前<span data-unarchive-inline=\"v1;u\">跨行\n不闭合本行</span>后",
            "前<span class=\"outer\">${styled("普通位于内部")}</span>后",
            "前${styled("`代码`")}后",
            "---\ntitle: ${styled("在元数据里")}\n---\n正文",
        )
        for (source in samples) {
            val actual = DocumentSession(source)
            assertEquals(source, actual.source)
            assertTrue(source, actual.projection.styles().isEmpty())
            assertTrue(source, actual.projection.blocks().isEmpty())
            if (!source.startsWith("---\n")) assertTrue(source, actual.projection.text.contains("data-unarchive-inline"))
        }
    }

    @Test fun crlfUtf16RangesHaveBothAffinitiesAndNoSpuriousVisibleCharacters() {
        val selectionText = "合🙂e\u0301"
        val source = "前段\r\n\r\n甲${styled(selectionText)}乙\r\n\r\n后段"
        val session = DocumentSession(source)
        val projection = session.projection
        val text = "前段\n\n甲${selectionText}乙\n\n后段"
        assertEquals(text, projection.text)
        val start = text.indexOf(selectionText)
        val end = start + selectionText.length
        val rawStart = source.indexOf(selectionText)
        val rawEnd = rawStart + selectionText.length
        assertEquals(rawStart, projection.sourceOffset(start))
        assertEquals(rawEnd, projection.sourceOffset(end, endAffinity = true))
        assertEquals(source.indexOf('乙'), projection.sourceOffset(end))
        assertEquals(start, projection.projectedOffset(rawStart))
        assertEquals(end, projection.projectedOffset(rawEnd))
        assertEquals(text, projection.characterSources.map(source::get).joinToString(""))
        val node = projection.nodes.single { it.node.projectInline.isNotEmpty() }.node
        val style = node.projectInline.single()
        assertEquals(styled(selectionText), node.raw.substring(style.sourceStart, style.sourceEnd))
        assertEquals(selectionText, node.raw.substring(style.contentStart, style.contentEnd))
    }

    @Test fun rangeTransactionKeepsReverseSelectionAndUndoRedoKeepsExactSourceAndStyles() {
        val raw = "邻段\r\n\r\n前**合成🙂**后\r\n\r\n末段"
        val session = DocumentSession(raw)
        val start = session.projection.text.indexOf("合成🙂")
        val reversed = DocumentSelection(start + "合成🙂".length, start)
        session.updateSelection(reversed)
        val rawStart = raw.indexOf("合成🙂")
        val expected = raw.replace("合成🙂", styled("合成🙂"))
        val result = session.replaceSource(rawStart, rawStart + "合成🙂".length, styled("合成🙂"), EditOrigin.FORMAT,
            selectionAfter = reversed)
        assertTrue(result is SessionResult.Applied)
        assertEquals(expected, session.source)
        assertEquals(reversed, session.selection)
        assertEquals(FormatCoverage.ON, DocumentFormatCommands.selectionState(session).marks[InlineMark.BOLD])
        assertEquals(1, session.historyStats.undoCount)
        assertEquivalentAfterReparse(session)
        assertTrue(session.undo() is SessionResult.Applied)
        assertEquals(raw, session.source)
        assertEquals(reversed, session.selection)
        assertTrue(session.projection.styles().isEmpty())
        assertTrue(session.redo() is SessionResult.Applied)
        assertEquals(expected, session.source)
        assertEquals(reversed, session.selection)
        assertEquals(redUnderlineOnPink, session.projection.styles().single().style)
    }

    @Test fun existingBoldAndHeadingCommandsComposeWithDecorationsAndHistory() {
        val raw = "${block()}前${styled("合成")}后\r\n\r\n邻段"
        val session = DocumentSession(raw)
        val range = DocumentSelection(1, 3)
        assertTrue(DocumentFormatCommands.execute(session, DocumentFormatCommand.ToggleMark(InlineMark.BOLD), range) is SessionResult.Applied)
        assertEquals(FormatCoverage.ON, DocumentFormatCommands.selectionState(session, range).marks[InlineMark.BOLD])
        assertEquals("前合成后\n\n邻段", session.projection.text)
        assertTrue(DocumentFormatCommands.execute(session, DocumentFormatCommand.SetBlockStyle(6), range) is SessionResult.Applied)
        assertEquals(6, DocumentFormatCommands.selectionState(session, range).headingLevel)
        assertEquals(1, session.projection.blocks().size)
        assertEquals(1, session.projection.styles().size)
        assertEquals(range, session.selection)
        assertEquivalentAfterReparse(session)
        session.undo(); session.undo()
        assertEquals(raw, session.source)
    }

    @Test fun inputWithinMarkupReparsesOnlyLocalContainersAndPreservesUnchangedNodes() {
        val flanks = "邻段 **保留**。\r\n\r\n".repeat(180)
        val source = flanks + "前${styled("中文")}后\r\n\r\n" + flanks
        val session = DocumentSession(source)
        val idOfLast = session.projection.nodes.last().node.id
        val caret = session.projection.text.indexOf("中文") + 1
        val result = session.replaceProjectedRange(caret, caret, "新", DocumentSelection(caret), DocumentSelection(caret + 1))
        assertTrue(result.toString(), result is SessionResult.Applied)
        assertEquals(source.replace("中文", "中新文"), session.source)
        assertEquals(DocumentSelection(caret + 1), session.selection)
        assertEquals(redUnderlineOnPink, session.projection.styles().single().style)
        assertEquals(1L, session.diagnostics.fullParses)
        assertEquals(1L, session.diagnostics.incrementalParses)
        assertTrue(session.diagnostics.lastParsedCharacters < source.length / 10)
        assertEquals(idOfLast, session.projection.nodes.last().node.id)
        assertEquivalentAfterReparse(session)
    }

    @Test fun deletingAllOrPartOfAProjectRangeNeverExposesItsTags() {
        val raw = "前${styled("合成")}后"
        for ((end, expected) in listOf(3 to "前后", 2 to "前${styled("成")}后")) {
            val session = DocumentSession(raw)
            val selection = DocumentSelection(1, end)
            val result = DocumentFormatCommands.execute(session, DocumentFormatCommand.Backspace, selection)
            assertTrue(result.toString(), result is SessionResult.Applied)
            assertEquals(expected, session.source)
            assertEquals(DocumentSelection(1), session.selection)
            assertFalse(session.projection.text.contains("<span"))
            session.undo()
            assertEquals(raw, session.source)
            assertEquals(selection, session.selection)
        }
    }

    @Test fun enterSplitsProjectRangesWithoutChangingListSemanticsOrLeakingTags() {
        for (prefix in listOf("", "- ", "9. ")) {
            val source = "${prefix}前${styled("合成")}后\r\n"
            val session = DocumentSession(source)
            val result = DocumentFormatCommands.execute(session, DocumentFormatCommand.Enter, DocumentSelection(2))
            assertTrue(result.toString(), result is SessionResult.Applied)
            val continued = when (prefix) { "9. " -> "10. "; else -> prefix }
            assertEquals("${prefix}前${styled("合")}\r\n${continued}${styled("成")}后\r\n", session.source)
            assertEquals("前合\n成后\n", session.projection.text)
            assertEquals(2, session.projection.styles().size)
            assertEquals(DocumentSelection(3), session.selection)
            assertEquivalentAfterReparse(session)
        }
    }

    @Test fun headingDemotionPreservesLeadingProjectMarkersAndOrdinaryLiteralText() {
        for (body in listOf("${styled("合成")}后", "${block()}${styled("> 合成")}后")) {
            val session = DocumentSession("## $body")
            val initial = session.projection.text
            val result = DocumentFormatCommands.execute(session, DocumentFormatCommand.Backspace, DocumentSelection(0))
            assertTrue(result.toString(), result is SessionResult.Applied)
            assertEquals(initial, session.projection.text)
            assertEquals("paragraph", session.projection.nodes.single().node.kind)
            assertEquals(redUnderlineOnPink, session.projection.styles().single().style)
            assertEquals(if (body.startsWith(block())) 1 else 0, session.projection.blocks().size)
        }
    }

    @Test fun formalCommitThenFreshRepositoryAndSessionRestoreExactCrLfAndTypedStyles() {
        val dir = folder.newFolder()
        val repository = FileNoteContentRepository(dir)
        val plain = "###### 标题\r\n\r\n前**合成🙂**后\r\n"
        val card = KnowledgeCard(KnowledgeCardId("bilibili", "BV_FORMAT_TEST"), "v1",
            "https://www.bilibili.com/video/BV_FORMAT_TEST", "合成笔记", "作者", 1L, TranscriptTimingAccuracy.EXACT,
            emptyList(), analysisState = CardStageState.SKIPPED, screenshotsState = CardStageState.SKIPPED,
            createdAtEpochMs = 1L, updatedAtEpochMs = 1L, markdown = plain)
        val initial = NoteContent(card.cardId, card.cardVersion, card.markdown, 0L, card.toNoteDocument(),
            createdAtEpochMs = 1L, updatedAtEpochMs = 1L)
        assertTrue(repository.save(initial).isComplete)
        val session = DocumentSession(plain)
        val formatted = "###### ${block()}标题\r\n\r\n前**${styled("合成🙂")}**后\r\n"
        fun apply(command: DocumentFormatCommand, target: DocumentSelection) {
            val result = DocumentFormatCommands.execute(session, command, target)
            assertTrue(result.toString(), result is SessionResult.Applied)
        }
        apply(DocumentFormatCommand.SetAlignment(ProjectAlignment.CENTER), DocumentSelection(0))
        repeat(2) { apply(DocumentFormatCommand.ChangeIndent(true), DocumentSelection(0)) }
        val from = session.projection.text.indexOf("合成🙂")
        val target = DocumentSelection(from + "合成🙂".length, from)
        apply(DocumentFormatCommand.ToggleUnderline, target)
        apply(DocumentFormatCommand.SetForeground(ProjectForeground.RED), target)
        apply(DocumentFormatCommand.SetHighlight(ProjectHighlight.PINK), target)
        assertEquals(formatted, session.source)
        assertEquals(target, session.selection)
        assertTrue(repository.commitIfBaseMatches(initial.copy(markdown = session.source), initial.markdownRevision,
            NoteContent.markdownFingerprint(initial.markdown)) is NoteConditionalSaveResult.Committed)

        val freshRepo = FileNoteContentRepository(dir)
        val reopened = checkNotNull(freshRepo.find(card.cardId, card.cardVersion))
        assertEquals(1L, reopened.markdownRevision)
        assertEquals(formatted, reopened.markdown)
        assertEquals(plain, freshRepo.findRevision(card.cardId, card.cardVersion, 0L)?.markdown)
        val fresh = DocumentSession(reopened.markdown).projection
        assertEquals(DocumentSession(plain).projection.compatibilitySignature(), fresh.compatibilitySignature())
        assertEquals(redUnderlineOnPink, fresh.styles().single().style)
        assertEquals(ProjectBlockStyle(ProjectAlignment.CENTER, 2), fresh.blocks().single())
    }
}
