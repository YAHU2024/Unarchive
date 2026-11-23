package com.unarchive.android.editor

import android.content.Context
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import android.os.Build
import android.os.Debug
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.KeyEvent
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets as ComposeInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.unarchive.android.asr.TranscriptTimingAccuracy
import com.unarchive.android.card.CardStageState
import com.unarchive.android.card.FileNoteContentRepository
import com.unarchive.android.card.KnowledgeCard
import com.unarchive.android.card.KnowledgeCardId
import com.unarchive.android.card.NoteContent
import com.unarchive.android.card.NoteContentAtomicWriter
import com.unarchive.android.card.NoteContentMigration
import com.unarchive.android.card.NoteContentMigrationDecision
import com.unarchive.android.card.NoteDraftState
import com.unarchive.android.card.PendingNoteSourceEdit
import com.unarchive.android.editor.native.NativeDocumentEditText
import com.unarchive.android.editor.session.DocumentFormatCommand
import com.unarchive.android.editor.session.DocumentListStyle
import com.unarchive.android.editor.session.InlineMark
import com.unarchive.android.editor.session.ProjectAlignment
import com.unarchive.android.editor.session.ProjectForeground
import com.unarchive.android.editor.session.ProjectHighlight
import com.unarchive.android.editor.session.SessionResult
import com.unarchive.android.editor.ui.MarkdownNoteRoute
import com.unarchive.android.ui.theme.UnarchiveTheme
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import com.unarchive.android.log.AppLogger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Exercises the new production Route, native host, session and real file repository. */
class MarkdownNoteUiTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val testRoot = File(context.cacheDir, "note-redesign-ui-${System.nanoTime()}")

    @After fun cleanOnlyTheSyntheticRepository() {
        composeRule.runOnUiThread { composeRule.activity.viewModelStore.clear() }
        check(testRoot.canonicalPath.startsWith(context.cacheDir.canonicalPath + File.separator))
        testRoot.deleteRecursively()
    }

    @Test fun p0GeneratedHeadingHasNoSystemGapInEitherModeAndPreservesFormalSource() {
        val source = p0GeneratedSource()
        val (repository, formal) = repository(source)
        mount(repository, formal, fontScale = 1f, darkTheme = false); awaitReading()
        val host = native()
        assertTrue(onMain { host.text.startsWith("合成大标题") })
        val editable = onMain { host.text }
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        assertTrue(onMain { host.text.startsWith("合成大标题") })
        assertSame(editable, onMain { host.text })
        commitAt(host, 0, "新")
        awaitSource(host, source.replace("# 合成", "# 新合成"))
        composeRule.onNodeWithTag("markdown-note-undo").performClick(); awaitSource(host, source)
        onMain {
            host.setSelection(0)
            checkNotNull(host.onCreateInputConnection(EditorInfo())).commitText("\n", 1)
        }
        val deliberate = source.replace("\n\n#", "\n\n\n#")
        awaitSource(host, deliberate)
        composeRule.waitUntil(4_000) { onMain { host.text.startsWith("\n合成大标题") } }
        composeRule.onNodeWithTag("markdown-note-done").performClick(); awaitReading()
        assertEquals(deliberate, repository.find(formal.cardId, formal.cardVersion)?.markdown)
        assertTrue(onMain { host.text.startsWith("\n合成大标题") })
    }

    @Test fun p0GeneratedHeadingVisualEvidence() {
        val (repository, formal) = repository(p0GeneratedSource())
        mount(repository, formal, fontScale = 1f, darkTheme = false); awaitReading()
        val host = native()
        screenshot("p0-reading")
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        composeRule.waitUntil(6_000) { onMain { host.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true } }
        onMain { host.bridge!!.hideIme() }
        composeRule.waitUntil(6_000) { onMain { host.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == false } }
        screenshot("p0-editing")
    }

    @Test fun p0RejectedInputCanBeCorrectedOrExplicitlyLeftWithoutLosingAcceptedDraft() {
        val source = p0GeneratedSource()
        val accepted = source + "甲"
        val (repository, formal) = repository(source)
        var left = 0
        var copied: AnnotatedString? = null
        val fixtureClipboard = object : androidx.compose.ui.platform.ClipboardManager {
            override fun setText(annotatedString: AnnotatedString) { copied = annotatedString }
            override fun getText() = copied
        }
        mount(repository, formal, onBack = { left++ }, fixtureClipboard = fixtureClipboard); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val host = native()
        val editable = onMain { host.text }
        val started = System.currentTimeMillis()
        commitAt(host, onMain { host.length() }, "甲"); awaitSource(host, accepted)
        val body = onMain { host.text.indexOf("这是") }
        fun provokeRejection() {
            commitAt(host, body, "- ") // Literal edit would become a Markdown list; strict projection rejects it.
            composeRule.waitUntil(6_000) { onMain { host.bridge!!.state.value.error?.contains("projection-mismatch") == true } }
        }
        fun waitDialog() = composeRule.waitUntil(6_000) {
            composeRule.onAllNodesWithTag("markdown-note-continue-unaccepted").fetchSemanticsNodes().isNotEmpty()
        }
        provokeRejection()
        composeRule.onNodeWithTag("markdown-note-done").performClick(); waitDialog()
        assertEquals(0, left)
        assertSame(editable, onMain { host.text })
        assertTrue(onMain { host.text.contains("- 这是") })
        assertEquals(source, repository.find(formal.cardId, formal.cardVersion)?.markdown)
        screenshot("p0-input-blocked")
        composeRule.onNodeWithTag("markdown-note-copy-unaccepted").performClick()
        assertEquals(onMain { host.text.toString() }, onMain { copied?.text })
        composeRule.onNodeWithTag("markdown-note-continue-unaccepted").performClick()
        repeat(2) { onMain {
            assertTrue(checkNotNull(host.onCreateInputConnection(EditorInfo())).deleteSurroundingText(1, 0))
        } }
        composeRule.waitUntil(6_000) { onMain { host.bridge!!.state.value.error == null } }
        assertEquals(accepted, onMain { host.bridge!!.session.source })
        commitAt(host, onMain { host.length() }, "乙"); awaitSource(host, accepted + "乙")
        provokeRejection()
        fun systemBack() = InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        showKeyboard(host, body + 2)
        systemBack()
        composeRule.waitUntil(6_000) { onMain { host.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == false } }
        systemBack(); waitDialog()
        systemBack() // Dialog dismissal must not implicitly discard.
        composeRule.waitUntil(6_000) { composeRule.onAllNodesWithTag("markdown-note-continue-unaccepted").fetchSemanticsNodes().isEmpty() }
        systemBack(); waitDialog()
        assertEquals(0, left)
        assertTrue(onMain { host.text.contains("- 这是") })
        composeRule.onNodeWithTag("markdown-note-discard-unaccepted").performClick()
        composeRule.waitUntil(6_000) { left == 1 }
        assertEquals(source, repository.find(formal.cardId, formal.cardVersion)?.markdown)
        assertEquals(accepted + "乙", repository.loadRecoveryState(formal.cardId, formal.cardVersion).single().draft?.markdown)
        fun operations() = onMain { AppLogger.entries.filter { it.at >= started && it.eventName == "note_input" }.groupBy { it.operationId } }
        composeRule.waitUntil(6_000) { operations().values.flatten().any { it.stage == "leave_keep_draft" } }
        val cycles = operations().values.toList()
        assertEquals(listOf(listOf("rejected", "save", "recovered"), listOf("rejected", "leave", "leave_keep_draft")),
            cycles.map { cycle -> cycle.map { it.stage } })
        val safe = Regex("(?:projection-mismatch;)?accepted_generation=\\d+;buffer_generation=\\d+")
        assertTrue(cycles.flatten().all { it.result?.let(safe::matches) == true || it.result == "accepted_projection" })
        writeEvidence("p0-input-diagnostics", JSONObject().put("cycles", JSONArray(cycles.map { entries ->
            JSONArray(entries.map { it.toJson() })
        })))
    }

    private fun p0GeneratedSource() = "---\ntitle: 合成大标题\nauthor: 合成测试作者\nsource: https://example.com/fixture\ntranscribed: 2026-11-19\ntiming: exact\n---\n\n" +
        "# 合成大标题\n\n这是用于定位首行和比较两态的合成正文。"

    @Test fun baiduBackspaceAtRealHeadingStartDemotesAndUndoRestores() {
        assertEquals("com.baidu.input_oppo/.ImeService", Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD))
        assertEquals(1080, context.resources.displayMetrics.widthPixels)
        val source = "# 合成标题\n\n原始正文未改变。"
        val (repository, formal) = repository(source)
        mount(repository, formal, darkTheme = false); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val host = native()
        showKeyboard(host, 0)
        val editable = onMain { host.text }
        val events = JSONArray()
        onMain { host.onImeDeleteProtocol = { kind, first, second, flags, composing ->
            events.put(JSONObject().put("kind", kind).put("first", first).put("second", second)
                .put("flags", flags).put("composing", composing))
        } }
        try {
            val started = System.currentTimeMillis()
            screenshot("d11-baidu-heading-start")
            val key = PointF(975f, 2040f) // PHQ110 known full-pinyin delete key.
            holdBaiduKey(key, 45) { }
            composeRule.waitUntil(4_000) { onMain { events.length() > 0 } }
            val demoted = source.removePrefix("# ")
            try { awaitSource(host, demoted) }
            finally {
                File(evidenceDirectory(), "d11-baidu-heading-trace.json").writeText(onMain {
                    JSONObject().put("protocol", events).put("source", host.bridge!!.session.source)
                        .put("anchor", host.selectionStart).put("focus", host.selectionEnd).toString(2)
                })
            }
            assertEquals(0, onMain { host.selectionStart })
            assertEquals(0, onMain { host.selectionEnd })
            assertSame(editable, onMain { host.text })
            assertEquals(0, onMain { host.bridge!!.session.projection.nodes.first().node.headingLevel })
            screenshot("d11-baidu-demoted")
            captureHeadingDiagnostic(started, "ime_key", "h1->h0")
            composeRule.onNodeWithTag("markdown-note-undo").performClick()
            awaitSource(host, source)
            assertEquals(0, onMain { host.selectionStart })
            assertEquals(1, onMain { host.bridge!!.session.projection.nodes.first().node.headingLevel })
            screenshot("d11-baidu-undone")
            composeRule.onNodeWithTag("markdown-note-redo").performClick()
            awaitSource(host, demoted)
            commitAt(host, 0, "新")
            awaitSource(host, "新$demoted")
            holdBaiduKey(key, 45) { }
            awaitSource(host, demoted)
            assertEquals(source, repository.find(formal.cardId, formal.cardVersion)?.markdown)
        } finally { onMain { host.onImeDeleteProtocol = null } }
    }

    @Test fun typingMarkdownHeadingMarkerOnEmptyLineCreatesRealHeading() {
        val (repository, formal) = repository("首段。\n\n")
        mount(repository, formal); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val host = native()
        val editable = onMain { host.text }
        val started = System.currentTimeMillis()
        commitAt(host, editable.length, "#")
        awaitSource(host, "首段。\n\n\\#")
        commitAt(host, onMain { host.length() }, " ")
        awaitSource(host, "首段。\n\n# ")
        composeRule.waitUntil(6_000) { onMain { host.bridge!!.session.projection.nodes.last().node.headingLevel == 1 } }
        composeRule.waitUntil(6_000) { onMain { host.documentText().toString() == "首段。\n\n" && host.selectionEnd == host.documentLength } }
        commitAt(host, onMain { host.selectionEnd }, "新标题")
        awaitSource(host, "首段。\n\n# 新标题")
        assertEquals(1, onMain { host.bridge!!.session.projection.nodes.last().node.headingLevel })
        assertEquals(onMain { host.length() }, onMain { host.selectionEnd })
        assertSame(editable, onMain { host.text })
        captureHeadingDiagnostic(started, "markdown_shortcut", "h0->h1")
    }

    @Test fun emptyHeadingSetsCaretAndReflowsNextParagraphOnTheFirstFrame() = emptyHeadingGeometry(1, 1f, true)
    @Test fun emptyHeadingAtEofReservesRealHeadingGeometry() = emptyHeadingGeometry(1, 1f, false)
    @Test fun emptyHeadingAtTwoTimesKeepsTheNextParagraphAtBodySize() = emptyHeadingGeometry(3, 2f, true)
    @Test fun emptyHeadingEofAtTwoTimesKeepsItsOwnHeadingLevel() = emptyHeadingGeometry(6, 2f, false)

    private fun emptyHeadingGeometry(level: Int, scale: Float, middle: Boolean) {
        resizeForIme()
        val prefix = "上段。\n\n"
        val next = if (middle) "\n下一段正文。" else ""
        val at = prefix.length
        val marker = "#".repeat(level)
        val emptySource = "$prefix$marker $next"
        val filledSource = "$prefix$marker 首$next"
        val (repository, formal) = repository(prefix + next)
        mount(repository, formal, darkTheme = false, fontScale = scale); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val host = native()
        waitForFormatKeyboard(host, true)
        val editable = onMain { host.text }
        data class Row(val height: Int, val descent: Int, val cursor: Int, val following: Int, val followingHeight: Int)
        fun row(): Row {
            val layout = host.layout
            val line = layout.getLineForOffset(at)
            val path = android.graphics.Path()
            layout.getCursorPath(at, path, host.text)
            val bounds = android.graphics.RectF().also { path.computeBounds(it, true) }
            val following = if (middle) layout.getLineForOffset(host.text.indexOf("下一段正文")) else -1
            return Row(layout.getLineBottom(line) - layout.getLineTop(line), layout.getLineDescent(line), bounds.height().toInt(),
                if (middle) layout.getLineTop(following) else -1,
                if (middle) layout.getLineBottom(following) - layout.getLineTop(following) else -1)
        }
        // Confirm screen ink (not just Layout) has moved. Sample to the right of the one-glyph
        // title and short upper paragraph. The same body's pixels must translate by its Layout delta.
        fun nextInkY(): Int {
            val area = onMain {
                val layout = host.layout
                val line = layout.getLineForOffset(host.text.indexOf("下一段正文"))
                val pos = IntArray(2).also(host::getLocationOnScreen)
                val x = pos[0] + host.totalPaddingLeft
                val y = pos[1] + host.totalPaddingTop - host.scrollY + layout.getLineTop(line)
                Rect(x + (host.textSize * 3.2).toInt(), y - (host.textSize * 1.2).toInt(),
                    x + (host.textSize * 4.7).toInt(), y + host.textSize.toInt())
            }
            val bitmap = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
            try {
                for (y in area.top until area.bottom) for (x in area.left until area.right) {
                    val color = bitmap.getPixel(x, y)
                    if (android.graphics.Color.red(color) < 100 && android.graphics.Color.green(color) < 100 &&
                        android.graphics.Color.blue(color) < 100) return y
                }
                error("No ink in the following paragraph at $area")
            } finally { bitmap.recycle() }
        }
        val id = "empty-heading-h$level-${if (middle) "middle" else "eof"}-${scale.toInt()}x"
        var firstEmpty: Row? = null
        var firstFilled: Row? = null
        val listener = android.view.ViewTreeObserver.OnPreDrawListener {
            val source = host.bridge!!.session.source
            if (source == emptySource && host.selectionEnd == at && firstEmpty == null) firstEmpty = row()
            if (source == filledSource && host.selectionEnd == at + 1 && firstFilled == null) firstFilled = row()
            true
        }
        onMain { host.setSelection(at); host.viewTreeObserver.addOnPreDrawListener(listener) }
        try {
            val blank = onMain { row() }
            val blankInk = if (middle) nextInkY() else -1
            commitAt(host, at, marker)
            awaitSource(host, prefix + marker.map { "\\$it" }.joinToString("") + next)
            assertEquals(blank.height, onMain { row().height })
            commitAt(host, at + level, " ")
            awaitSource(host, emptySource)
            composeRule.waitUntil(5_000) { onMain { firstEmpty != null } }
            val empty = onMain { checkNotNull(firstEmpty) }
            val emptyInk = if (middle) nextInkY() else -1
            screenshot("$id-empty")
            commitAt(host, at, "首")
            awaitSource(host, filledSource)
            composeRule.waitUntil(5_000) { onMain { firstFilled != null } }
            val filled = onMain { checkNotNull(firstFilled) }
            val filledInk = if (middle) nextInkY() else -1
            screenshot("$id-filled")
            assertTrue("The empty heading must be taller on its first frame: $blank → $empty", empty.height > blank.height)
            assertTrue("The empty heading caret must grow: $blank → $empty", empty.cursor > blank.cursor)
            assertEquals("Adding the first glyph must not reflow the title or the following paragraph", empty, filled)
            assertEquals("First glyph layout must already be stable", filled, onMain { row() })
            assertSame(editable, onMain { host.text })
            if (middle) {
                assertEquals(blank.followingHeight, empty.followingHeight)
                assertEquals(empty.height - blank.height, empty.following - blank.following)
                assertEquals("The next paragraph must actually move on screen", empty.following - blank.following, emptyInk - blankInk)
                assertEquals("The next paragraph must stay there when the first glyph arrives", emptyInk, filledInk)
            }
            writeEvidence(id, JSONObject().put("blank", blank.toString()).put("firstEmpty", empty.toString())
                .put("firstFilled", filled.toString()).put("screenInkY", JSONArray(listOf(blankInk, emptyInk, filledInk))))
        } finally { onMain { host.viewTreeObserver.removeOnPreDrawListener(listener) } }
    }

    @Test fun emptyHeadingAtDocumentEndKeepsImeSelectionHistoryAndSavedSourceLogical() {
        resizeForIme()
        val prefix = "保留\u200B。\n\n" // A legitimate user character must not be stripped with the layout cell.
        val empty = "$prefix# "
        val (repository, formal) = repository(prefix)
        mount(repository, formal); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val host = native()
        waitForFormatKeyboard(host, true)
        val at = prefix.length
        val buffer = onMain { host.text }
        commitAt(host, at, "#"); awaitSource(host, "$prefix\\#")
        commitAt(host, at + 1, " "); awaitSource(host, empty)
        composeRule.waitUntil(5_000) { onMain { host.hasMeasurementTail && host.selectionEnd == at } }
        onMain {
            assertEquals(prefix, host.documentText().toString())
            val attributes = EditorInfo()
            val ime = checkNotNull(host.onCreateInputConnection(attributes))
            assertEquals(prefix, attributes.getInitialTextBeforeCursor(100, 0).toString())
            assertEquals("", attributes.getInitialTextAfterCursor(100, 0).toString())
            assertEquals(prefix, ime.getTextBeforeCursor(100, 0).toString())
            assertEquals("", ime.getTextAfterCursor(100, 0).toString())
            assertEquals(prefix, ime.getSurroundingText(100, 100, 0)?.text.toString())
            if (Build.VERSION.SDK_INT >= 33) ime.takeSnapshot()?.let { assertEquals(prefix, it.surroundingText.text.toString()) }
            val request = android.view.inputmethod.ExtractedTextRequest()
            assertEquals(prefix, ime.getExtractedText(request, android.view.inputmethod.InputConnection.GET_EXTRACTED_TEXT_MONITOR)?.text.toString())
            assertEquals(prefix, host.createAccessibilityNodeInfo().text.toString())
            assertTrue(ime.setSelection(0, host.length()))
            assertEquals(at, host.selectionEnd)
            assertEquals(prefix, ime.getSelectedText(0).toString())
            assertTrue(ime.setSelection(at, at))
            assertTrue(ime.deleteSurroundingText(0, 1)) // forward-delete cannot consume the layout cell
            assertTrue(host.hasMeasurementTail)
            assertEquals(prefix, host.documentText().toString())
            assertTrue(ime.setComposingText("ni", 1))
        }
        assertEquals(empty, onMain { host.bridge!!.session.source })
        onMain {
            assertEquals("${prefix}ni", host.documentText().toString())
            assertTrue(android.view.inputmethod.BaseInputConnection.getComposingSpanStart(host.text) >= 0)
            assertTrue(checkNotNull(host.onCreateInputConnection(EditorInfo())).commitText("首", 1))
        }
        awaitSource(host, "${empty}首")
        onMain { assertFalse(host.hasMeasurementTail); assertEquals(at + 1, host.selectionEnd) }
        fun key(text: String) = onMain { assertTrue(checkNotNull(host.onCreateInputConnection(EditorInfo())).commitText(text, 1)) }
        fun backspace() = onMain { assertTrue(checkNotNull(host.onCreateInputConnection(EditorInfo())).deleteSurroundingText(1, 0)) }
        backspace(); awaitSource(host, empty)
        onMain { assertTrue(host.hasMeasurementTail); assertEquals(at, host.selectionEnd) }
        backspace(); awaitSource(host, prefix)
        onMain { assertFalse(host.hasMeasurementTail); assertEquals(at, host.selectionEnd) }
        composeRule.onNodeWithTag("markdown-note-undo").performClick(); awaitSource(host, empty)
        onMain { assertTrue(host.hasMeasurementTail) }
        composeRule.onNodeWithTag("markdown-note-redo").performClick(); awaitSource(host, prefix)
        onMain { assertFalse(host.hasMeasurementTail) }
        composeRule.onNodeWithTag("markdown-note-undo").performClick(); awaitSource(host, empty)
        key("\n"); awaitSource(host, "$empty\n")
        onMain {
            assertFalse(host.hasMeasurementTail)
            assertEquals("$prefix\n", host.documentText().toString())
            assertEquals(at + 1, host.selectionEnd)
            assertSame(buffer, host.text)
        }
        composeRule.onNodeWithTag("markdown-note-undo").performClick(); awaitSource(host, empty)
        composeRule.onNodeWithTag("markdown-note-done").performClick(); awaitReading()
        assertEquals(empty, repository.find(formal.cardId, formal.cardVersion)?.markdown)
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val reopened = native()
        onMain {
            assertTrue(reopened.hasMeasurementTail)
            assertEquals(prefix, reopened.documentText().toString())
            assertEquals(empty, reopened.bridge!!.session.source)
        }
    }

    @Test fun wholeNoteCanBeAnEmptyHeadingWithoutAnExtraRow() {
        val (repository, formal) = repository("# ")
        mount(repository, formal, fontScale = 1f); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val host = native()
        onMain {
            assertTrue(host.hasMeasurementTail)
            assertEquals("", host.documentText().toString())
            assertEquals(1, host.layout.lineCount)
            assertEquals(0, host.selectionEnd)
            assertTrue(host.layout.height > host.paint.fontMetricsInt.bottom - host.paint.fontMetricsInt.top)
        }
        val buffer = onMain { host.text }
        onMain {
            val nodeInfo = android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT
            val args = android.os.Bundle().apply {
                putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "首")
            }
            assertTrue(host.performAccessibilityAction(nodeInfo.id, args))
        }
        awaitSource(host, "# 首")
        onMain {
            assertFalse(host.hasMeasurementTail)
            assertEquals("首", host.documentText().toString())
            assertEquals(1, host.layout.lineCount)
            assertSame(buffer, host.text)
        }
    }

    @Test fun baiduCandidateKeepsEofHeadingGeometryDuringComposition() {
        assumeTrue("Baidu full-pinyin QWERTY key positions for PHQ110",
            Build.MODEL == "PHQ110" && context.resources.displayMetrics.widthPixels == 1080 &&
                onMain { composeRule.activity.windowManager.currentWindowMetrics.bounds.height() == 2412 } &&
                Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) == "com.baidu.input_oppo/.ImeService")
        resizeForIme()
        val prefix = "上段。\n\n"
        val (repository, formal) = repository(prefix)
        mount(repository, formal, fontScale = 1f, darkTheme = false); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val host = native()
        waitForFormatKeyboard(host, true)
        val at = prefix.length
        commitAt(host, at, "#"); awaitSource(host, "$prefix\\#")
        commitAt(host, at + 1, " "); awaitSource(host, "$prefix# ")
        fun titleHeight() = onMain { host.layout.let { it.getLineBottom(it.getLineForOffset(at)) - it.getLineTop(it.getLineForOffset(at)) } }
        val height = titleHeight()
        withBaiduPinyinKeys { tap ->
            screenshot("baidu-heading-empty")
            tap(746f, 2030f); tap(797f, 1720f)
            // This Baidu build keeps pinyin in the candidate window, not in Editable.
            screenshot("baidu-heading-preedit")
            assertEquals("$prefix# ", onMain { host.bridge!!.session.source })
            assertEquals(height, titleHeight())
            tap(80f, 1580f)
            awaitSource(host, "$prefix# 你")
            assertEquals(height, titleHeight())
            onMain { assertFalse(host.hasMeasurementTail); assertEquals(at + 1, host.selectionEnd) }
            screenshot("baidu-heading-committed")
        }
    }

    /** The real-key fixtures are pinned to the known Baidu board at 1080×2412. */
    private fun withBaiduPinyinKeys(block: ((Float, Float) -> Unit) -> Unit) {
        fun tap(x: Float, y: Float) {
            val key = PointF(x, y)
            gesture(key, key, 45)
            SystemClock.sleep(110)
        }
        fun isEnglish(): Boolean {
            val bitmap = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
            try {
                fun darkPixels(left: Int, top: Int, right: Int, bottom: Int): Int {
                    var count = 0
                    for (y in top until bottom) for (x in left until right) {
                        val color = bitmap.getPixel(x, y)
                        if (android.graphics.Color.red(color) < 64 && android.graphics.Color.green(color) < 64 &&
                            android.graphics.Color.blue(color) < 64) count++
                    }
                    return count
                }
                // The active half of the 中/英 key is black; the inactive half is gray.
                val chinese = darkPixels(795, 2140, 839, 2190)
                val english = darkPixels(834, 2184, 875, 2227)
                check(kotlin.math.abs(chinese - english) >= 100) { "Unsupported Baidu language-toggle layout" }
                return english > chinese
            } finally { bitmap.recycle() }
        }
        SystemClock.sleep(350)
        val restoreEnglish = isEnglish()
        if (restoreEnglish) tap(833f, 2190f)
        try {
            check(!isEnglish()) { "Baidu keyboard did not switch to Chinese" }
            block(::tap)
        } finally {
            if (restoreEnglish && !isEnglish()) tap(833f, 2190f)
        }
    }

    private fun captureHeadingDiagnostic(started: Long, trigger: String, transition: String) {
        fun event() = onMain { AppLogger.entries.lastOrNull {
            it.at >= started && it.eventName == "note_heading" && it.tag == "NoteHeading" &&
                it.msg == trigger && it.stage == "applied" && it.result == transition
        } }
        composeRule.waitUntil(5_000) { event() != null }
        File(evidenceDirectory(), "d11-heading-$trigger.json").writeText(checkNotNull(event()).toJson().toString(2))
    }

    @Test fun codePointAndHardwareBackspaceDemoteOnlyAtARealHeadingStart() {
        val source = "首段。\n\n## 中间 **标题**\n\n尾段。"
        val demoted = source.replace("## ", "")
        val (repository, formal) = repository(source)
        mount(repository, formal); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val host = native()
        val caret = onMain { host.text.indexOf("中间") }
        onMain {
            host.setSelection(caret)
            assertTrue(checkNotNull(host.onCreateInputConnection(EditorInfo())).deleteSurroundingTextInCodePoints(1, 0))
        }
        awaitSource(host, demoted)
        assertEquals(caret, onMain { host.selectionStart })
        composeRule.onNodeWithTag("markdown-note-undo").performClick()
        awaitSource(host, source)
        onMain { assertTrue(host.onKeyDown(KeyEvent.KEYCODE_DEL, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))) }
        awaitSource(host, demoted)
        assertEquals(caret, onMain { host.selectionStart })
    }

    @Test fun editingTopBarHistoryStatesLight() = captureEditingTopBar(false)
    @Test fun editingTopBarHistoryStatesDark() = captureEditingTopBar(true)

    private fun captureEditingTopBar(dark: Boolean) {
        val (repository, formal) = repository("# 合成标题\n\n相同的笔记用于比较顶栏。")
        mount(repository, formal, fontScale = 1f, darkTheme = dark); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val host = native()
        composeRule.waitUntil(6_000) { onMain { host.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true } }
        onMain { host.bridge!!.hideIme() }
        composeRule.waitUntil(6_000) { onMain { host.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == false } }
        val undo = composeRule.onNodeWithTag("markdown-note-undo")
        val redo = composeRule.onNodeWithTag("markdown-note-redo")
        val mode = if (dark) "dark" else "light"
        undo.assertIsNotEnabled(); redo.assertIsNotEnabled()
        screenshot("d11-$mode-neither")
        val original = formal.markdown
        commitAt(host, onMain { host.length() }, "甲")
        awaitSource(host, original + "甲")
        undo.assertIsEnabled(); redo.assertIsNotEnabled()
        screenshot("d11-$mode-undo")
        undo.performClick(); awaitSource(host, original)
        undo.assertIsNotEnabled(); redo.assertIsEnabled()
        screenshot("d11-$mode-redo")
        redo.performClick(); awaitSource(host, original + "甲")
        undo.assertIsEnabled(); redo.assertIsNotEnabled()
        composeRule.onNodeWithTag("markdown-note-done").performClick()
        awaitReading()
        assertEquals(original + "甲", repository.find(formal.cardId, formal.cardVersion)?.markdown)
    }

    @Test fun readEditBlueCheckReadCommitsExactSourceWithOneNativeBuffer() {
        val source = "# 正式标题\r\n\r\n第一段保留 **加粗**。\r\n\r\n正文末尾"
        val (repository, formal) = repository(source)
        val committed = mutableListOf<NoteContent>()
        mount(repository, formal, onFormalCommitted = committed::add)
        awaitReading()
        val native = native()
        val editable = onMain { native.text }
        onMain { assertFalse(native.isCursorVisible) }
        composeRule.onNodeWithTag("markdown-note-edit").performClick()
        awaitEditing()
        commitAt(native, onMain { native.length() }, "，新增中文🙂")
        awaitSource(native, source + "，新增中文🙂")
        composeRule.onNodeWithTag("markdown-note-done").performClick()
        awaitReading()
        val saved = checkNotNull(repository.find(formal.cardId, formal.cardVersion))
        assertEquals(source + "，新增中文🙂", saved.markdown)
        assertEquals(formal.markdownRevision + 1, saved.markdownRevision)
        assertEquals(source, repository.findRevision(formal.cardId, formal.cardVersion, formal.markdownRevision)?.markdown)
        assertSame(native, native())
        assertSame(editable, onMain { native.text })
        composeRule.runOnIdle { assertEquals(1, committed.size) }
        writeEvidence("r1-save-loop", JSONObject().put("sameNativeView", true).put("sameEditable", true)
            .put("formalRevision", saved.markdownRevision).put("exactUntouchedSource", true))
    }

    @Test fun unchangedBlueCheckReturnsToReadingWithoutCreatingARevision() {
        val (repository, formal) = repository("普通正文")
        mount(repository, formal)
        awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick()
        awaitEditing()
        composeRule.onNodeWithTag("markdown-note-done").performClick()
        awaitReading()
        assertEquals(formal.markdownRevision, repository.find(formal.cardId, formal.cardVersion)?.markdownRevision)
        assertEquals(1, repository.listVersions(formal.cardId).size)
        assertEquals(formal.updatedAtEpochMs, repository.find(formal.cardId, formal.cardVersion)?.updatedAtEpochMs)
    }

    @Test fun firstFormalH1ControlsTheAppBarWithoutRewritingTheSource() {
        val source = "# 原文完整标题\n\n正文\n\n# 保留的另一个标题"
        val (repository, formal) = repository(source)
        mount(repository, formal)
        awaitReading()
        composeRule.onNodeWithTag("markdown-note-title").assertIsDisplayed()
        composeRule.onNodeWithText("原文完整标题").assertIsDisplayed()
        assertEquals(source, repository.find(formal.cardId, formal.cardVersion)?.markdown)
        val native = native()
        assertTrue(onMain { native.text.contains("保留的另一个标题") })
    }

    @Test fun clearingPlainBodyPublishesAnEmptyV3InsteadOfRestoringLegacyText() {
        val (repository, formal) = repository("可以清空的正文")
        mount(repository, formal)
        awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick()
        awaitEditing()
        val native = native()
        onMain {
            native.setSelection(0, native.length())
            val connection = checkNotNull(native.onCreateInputConnection(EditorInfo()))
            assertTrue(connection.commitText("", 1))
        }
        awaitSource(native, "")
        composeRule.onNodeWithTag("markdown-note-done").performClick()
        awaitReading()
        val saved = checkNotNull(repository.find(formal.cardId, formal.cardVersion))
        assertEquals("", saved.markdown)
        assertEquals(formal.markdownRevision + 1, saved.markdownRevision)
    }

    @Test fun formalReadDoesNotApplyARecoveryDraftUntilTheUserRestoresIt() {
        val (repository, formal) = repository("正式正文")
        repository.saveDraft(formal, NoteDraftState("待恢复正文", formal.markdownRevision,
            NoteContent.markdownFingerprint("待恢复正文"), formal.updatedAtEpochMs + 1))
        mount(repository, formal)
        awaitReading()
        val native = native()
        assertTrue(onMain { native.text.endsWith("正式正文") })
        assertEquals("正式正文", onMain { native.bridge!!.session.source })
        assertEquals("正式正文", repository.find(formal.cardId, formal.cardVersion)?.markdown)
        composeRule.onNodeWithTag("markdown-note-recovery").performClick()
        composeRule.onNodeWithTag("markdown-note-restore-0").performClick()
        awaitEditing()
        awaitSource(native, "待恢复正文")
        assertEquals("正式正文", repository.find(formal.cardId, formal.cardVersion)?.markdown)
        composeRule.onNodeWithTag("markdown-note-done").performClick()
        awaitReading()
        assertEquals("待恢复正文", repository.find(formal.cardId, formal.cardVersion)?.markdown)
        assertTrue(repository.loadRecoveryState(formal.cardId, formal.cardVersion).isEmpty())
    }

    @Test fun saveFailureKeepsNativeInputAndRetryCommitsOnce() {
        val failing = AtomicBoolean(false)
        val writer = NoteContentAtomicWriter { target, bytes ->
            if (failing.get() && target.name == "note.md") throw IOException("synthetic failure")
            check(target.parentFile?.mkdirs() == true || target.parentFile?.isDirectory == true)
            target.writeBytes(bytes)
        }
        val (repository, formal) = repository("保存前正文", writer)
        mount(repository, formal)
        awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick()
        awaitEditing()
        val native = native()
        val editable = onMain { native.text }
        commitAt(native, onMain { native.length() }, "，保留修改")
        awaitSource(native, "保存前正文，保留修改")
        failing.set(true)
        composeRule.onNodeWithTag("markdown-note-done").performClick()
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithTag("markdown-note-error").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag("markdown-note-done").assertIsDisplayed()
        assertEquals(formal.markdownRevision, repository.find(formal.cardId, formal.cardVersion)?.markdownRevision)
        assertEquals("保存前正文，保留修改", onMain { native.text.toString() })
        assertSame(editable, onMain { native.text })
        failing.set(false)
        composeRule.onNodeWithTag("markdown-note-done").performClick()
        awaitReading()
        assertEquals(formal.markdownRevision + 1, repository.find(formal.cardId, formal.cardVersion)?.markdownRevision)
    }

    @Test fun leavingImmediatelyFlushesDraftAndContinueKeepsTheSameBuffer() {
        val (repository, formal) = repository("快速离开正文")
        var left = 0
        mount(repository, formal, onBack = { left++ })
        awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick()
        awaitEditing()
        val native = native()
        onMain { native.bridge!!.hideIme() }; waitForFormatKeyboard(native, false)
        commitAt(native, onMain { native.length() }, "新输入")
        // System Back is the edit-mode leave entry; exercise it before the draft debounce.
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        composeRule.waitUntil(8_000) { composeRule.onAllNodesWithTag("markdown-note-save-leave").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag("markdown-note-save-leave").assertIsDisplayed()
        composeRule.waitUntil(5_000) { repository.loadRecoveryState(formal.cardId, formal.cardVersion).isNotEmpty() }
        assertEquals("快速离开正文新输入", repository.loadRecoveryState(formal.cardId, formal.cardVersion).single().draft?.markdown)
        composeRule.onNodeWithText("继续编辑").performClick()
        assertSame(native, native())
        composeRule.runOnIdle { assertEquals(0, left) }
    }

    @Test fun savingThenEditingAndUndoKeepsOneBufferAndCreatesANewerFormalRevision() {
        val source = "正式原文"
        val (repository, formal) = repository(source)
        mount(repository, formal)
        awaitReading()
        val native = native()
        val editable = onMain { native.text }
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        commitAt(native, source.length, "一次修改")
        awaitSource(native, source + "一次修改")
        composeRule.onNodeWithTag("markdown-note-done").performClick(); awaitReading()
        assertEquals(1L, repository.find(formal.cardId, formal.cardVersion)?.markdownRevision)
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        composeRule.onNodeWithTag("markdown-note-undo").performClick(); awaitSource(native, source)
        composeRule.onNodeWithTag("markdown-note-done").performClick(); awaitReading()
        assertEquals(source, repository.find(formal.cardId, formal.cardVersion)?.markdown)
        assertEquals(2L, repository.find(formal.cardId, formal.cardVersion)?.markdownRevision)
        assertSame(editable, onMain { native.text })
    }

    @Test fun sourceCancelIsIsolatedAndSourceApplyIsOneUndoableSessionTransaction() {
        val source = "原文不变"
        val (repository, formal) = repository(source)
        mount(repository, formal)
        awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val native = native()
        openSourceFromMore()
        replaceSourcePanel("未应用 **暂存**")
        assertEquals(source, onMain { native.bridge!!.session.source })
        assertEquals(source, repository.find(formal.cardId, formal.cardVersion)?.markdown)
        composeRule.onNodeWithText("取消").performClick()
        composeRule.onNodeWithText("放弃面板修改").performClick()
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithTag("markdown-note-source-panel").fetchSemanticsNodes().isEmpty() }
        assertEquals(source, onMain { native.bridge!!.session.source })
        openSourceFromMore()
        replaceSourcePanel("# 新标题\r\n\r\n完整 **正文**")
        composeRule.onNodeWithTag("markdown-note-apply-source").performClick()
        awaitSource(native, "# 新标题\r\n\r\n完整 **正文**")
        assertEquals(formal.markdownRevision, repository.find(formal.cardId, formal.cardVersion)?.markdownRevision)
        composeRule.onNodeWithTag("markdown-note-undo").performClick(); awaitSource(native, source)
        composeRule.onNodeWithTag("markdown-note-redo").performClick()
        awaitSource(native, "# 新标题\r\n\r\n完整 **正文**")
    }

    @Test fun persistedUnappliedSourceScratchRemainsReviewableAfterFreshViewModelRestore() {
        val source = "正式正文"
        val text = "恢复的未应用源码 **尾部END"
        val (repository, formal) = repository(source)
        val scratch = PendingNoteSourceEdit(0, source.length, NoteContent.markdownFingerprint(source),
            NoteContent.markdownFingerprint(source), text)
        repository.saveDraft(formal, NoteDraftState(source, formal.markdownRevision, NoteContent.markdownFingerprint(source),
            formal.updatedAtEpochMs + 1, pendingSourceEdit = scratch))
        mount(repository, formal)
        awaitReading()
        composeRule.onNodeWithTag("markdown-note-recovery").performClick()
        composeRule.onNodeWithTag("markdown-note-restore-0").performClick(); awaitEditing()
        openSourceFromMore()
        sourcePanelView().check(androidx.test.espresso.assertion.ViewAssertions.matches(
            androidx.test.espresso.matcher.ViewMatchers.withText(text)))
        assertEquals(source, repository.find(formal.cardId, formal.cardVersion)?.markdown)
    }

    @Test fun formatPanelAppliesAllGroupsAndKeepsCurrentSelectionAndToolbar() {
        resizeForIme()
        val source = "**苹果**香蕉\n\n旁段。"
        val (repository, formal) = repository(source)
        mount(repository, formal, darkTheme = false, fontScale = 1f); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val host = native()
        waitForFormatKeyboard(host, true)
        onMain { host.bridge!!.hideIme() }; waitForFormatKeyboard(host, false)
        onMain { host.setSelection(4, 0) }
        val initial = onMain { host.bridge!!.session.selection }
        val editable = onMain { host.text }
        composeRule.onNodeWithTag("markdown-note-format").performClick(); awaitFormatPanel(true)
        fun selected(tag: String) = formatControl(tag).assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(
            androidx.compose.ui.semantics.SemanticsProperties.Selected, true))
        fun apply(tag: String, sourceCheck: (String) -> Boolean) {
            var applied = false
            formatControl(tag).performScrollTo().assertIsEnabled().performClick()
            composeRule.waitUntil(6_000) { onMain { sourceCheck(host.bridge!!.session.source).also { applied = it } } }
            assertTrue(applied)
            awaitFormatPanel(true)
            assertSame(editable, onMain { host.text })
        }
        composeRule.waitUntil(4_000) { formatControl("bold").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription] == "混合" }
        screenshot("format-panel-light-default-mixed")
        apply("bold") { it.startsWith("**苹果香蕉**") }; selected("bold")
        apply("italic") { it.substringBefore('\n').count { c -> c == '*' } > 4 }; selected("italic")
        apply("strike") { "~~" in it }; selected("strike")
        apply("underline") { ";u" in it }; selected("underline")
        apply("fg-red") { ";fg=red" in it }; selected("fg-red")
        apply("bg-pink") { ";bg=pink" in it }; selected("bg-pink")
        assertEquals(initial, onMain { host.bridge!!.session.selection })
        screenshot("format-panel-light-multi-selected")
        apply("fg-default") { ";fg=red" !in it && ";bg=pink" in it }; selected("fg-default")
        apply("bg-none") { ";bg=pink" !in it }; selected("bg-none")
        for (level in 1..6) {
            apply("heading-$level") { it.startsWith("#".repeat(level) + " ") }; selected("heading-$level")
        }
        apply("heading-0") { !it.startsWith("#") }; selected("heading-0")
        apply("align-center") { "align=center" in it }; selected("align-center")
        apply("align-right") { "align=right" in it }; selected("align-right")
        apply("indent") { "indent=1" in it }
        apply("outdent") { "indent=" !in it }
        apply("align-left") { "unarchive-block" !in it }; selected("align-left")
        apply("ordered-list") { it.startsWith("1. ") }; selected("ordered-list")
        apply("unordered-list") { it.startsWith("- ") }; selected("unordered-list")
        val finalSource = onMain { host.bridge!!.session.source }
        assertTrue(finalSource.endsWith("\n\n旁段。"))
        composeRule.onNodeWithTag("markdown-note-format").performClick(); awaitFormatPanel(false)
        waitForFormatKeyboard(host, false)
        composeRule.onNodeWithTag("markdown-note-done").performClick(); awaitReading()
        composeRule.waitUntil(5_000) { repository.find(formal.cardId, formal.cardVersion)?.markdown == finalSource }
        writeEvidence("format-panel-commands", JSONObject().put("H1ThroughH6", true).put("allFormatGroups", true)
            .put("keptReverseSelectionForInlineStyles", true).put("sameEditable", true).put("savedExactSource", true))
    }

    @Test fun editorDockKeepsToolbarAnchoredAcrossRealImeAndDirectPanelSwitches() {
        onMain { composeRule.activity.enableEdgeToEdge() }
        resizeForIme()
        val source = "编辑格式，保留正文。"
        val (repository, formal) = repository(source)
        var leaves = 0
        mount(repository, formal, onBack = { leaves++ }, darkTheme = false, fontScale = 1f, appInsets = true); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val host = native()
        waitForFormatKeyboard(host, true)
        onMain { host.setSelection(4, 2) }
        val selection = onMain { host.bridge!!.session.selection }
        val toolbar = composeRule.onNodeWithTag("markdown-note-toolbar")
        val format = composeRule.onNodeWithTag("markdown-note-format")
        val insert = composeRule.onNodeWithTag("markdown-note-insert")
        val more = composeRule.onNodeWithTag("markdown-note-edit-more")
        val before = toolbar.fetchSemanticsNode().boundsInRoot
        val samples = JSONArray()
        val frameSamples = mutableListOf<Int>()
        fun bodyBottom(): Int = IntArray(2).also(host::getLocationOnScreen)[1] + host.height
        val anchorBottom = onMain { bodyBottom() }
        val listener = android.view.ViewTreeObserver.OnPreDrawListener {
            frameSamples += bodyBottom()
            true
        }
        screenshot("dock-keyboard-before")
        fun anchored(stage: String) {
            val current = toolbar.fetchSemanticsNode().boundsInRoot
            samples.put(JSONObject().put("stage", stage).put("y", current.top.toDouble()).put("height", current.height.toDouble()))
            assertTrue("$stage: $before -> $current", kotlin.math.abs(current.top - before.top) <= 2f)
            assertEquals(before.height, current.height, 1f)
        }
        var panelHeight: Float? = null
        fun assertPane(tag: String, stage: String) {
            waitForFormatKeyboard(host, false)
            val pane = composeRule.onNodeWithTag(tag)
            try {
                composeRule.waitUntil(4_000) {
                    composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().singleOrNull()?.boundsInRoot?.height?.let { it > 1f } == true
                }
            } catch (failure: Throwable) {
                screenshot("dock-$stage-not-displayed")
                throw failure
            }
            val node = pane.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            anchored(stage)
            assertEquals(before.bottom, node.top, 2f)
            panelHeight?.let { assertEquals("$stage height", it, node.height, 2f) }
            panelHeight = node.height
            samples.optJSONObject(samples.length() - 1)?.put("panelHeightPx", node.height.toDouble())
        }
        onMain { host.viewTreeObserver.addOnPreDrawListener(listener) }
        try {
            format.performClick(); assertPane("markdown-note-format-panel", "format")
            screenshot("dock-format-anchored")
            assertEquals(selection, onMain { host.bridge!!.session.selection })
            insert.performClick(); assertPane("markdown-note-insert-panel", "insert")
            screenshot("dock-insert-anchored")
            more.performClick(); assertPane("markdown-note-more-panel", "more")
            screenshot("dock-more-anchored")
            more.performClick(); waitForFormatKeyboard(host, true); anchored("close-restored")
            screenshot("dock-keyboard-restored")
            format.performClick(); assertPane("markdown-note-format-panel", "format-again")
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            waitForFormatKeyboard(host, true); anchored("back-restored")
        } finally { onMain { host.viewTreeObserver.removeOnPreDrawListener(listener) } }
        val frameDrift = frameSamples.maxOf { kotlin.math.abs(it - anchorBottom) }
        writeEvidence("dock-ime-pre-draw", JSONObject().put("frameSamples", JSONArray(frameSamples))
            .put("anchorBodyBottomPx", anchorBottom).put("maxDriftPx", frameDrift))
        assertTrue("IMEs must produce intermediate frames", frameSamples.size >= 8)
        assertTrue("Measured toolbar boundary drift: $frameDrift px ($frameSamples)", frameDrift <= 3)
        // Enter with the physical IME closed without requesting the app's preview mode.
        onMain { host.bridge!!.hideIme() }; waitForFormatKeyboard(host, false)
        val requestFormat = format.fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        val requestMore = more.fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        onMain { requestFormat(); requestMore() }
        composeRule.onNodeWithTag("markdown-note-more-panel").assertIsDisplayed()
        more.performClick(); waitForFormatKeyboard(host, false)
        composeRule.onNodeWithTag("markdown-note-more-panel").assertDoesNotExist()
        assertEquals(source, onMain { host.bridge!!.session.source })
        assertEquals(selection, onMain { host.bridge!!.session.selection })
        assertEquals(0, leaves)
        writeEvidence("dock-anchored-ime", JSONObject().put("initialY", before.top.toDouble()).put("samples", samples)
            .put("directSwitchAndRetainedSelection", true).put("originalHiddenStaysHidden", true))
    }

    @Test fun firstEditStartsWithoutKeyboardAndFirstBodyTapPlacesCaretAtTheTap() {
        onMain { composeRule.activity.enableEdgeToEdge() }
        resizeForIme()
        val source = "opening paragraph\n\nTap this exact word\n\nlast paragraph"
        val (repository, formal) = repository(source)
        mount(repository, formal, fontScale = 1f, appInsets = true); awaitReading()
        val host = native()
        val originalScroll = onMain { host.scrollY }
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val toolbar = composeRule.onNodeWithTag("markdown-note-toolbar")
        toolbar.assertDoesNotExist()
        waitForFormatKeyboard(host, false)
        assertFalse(onMain { host.isCursorVisible })
        assertEquals(originalScroll, onMain { host.scrollY })
        screenshot("followup-first-edit-browse")
        val at = source.indexOf("exact") + 2
        val tap = pointAt(host, at)
        gesture(tap, tap, 45)
        waitForFormatKeyboard(host, true)
        toolbar.assertIsDisplayed()
        assertTrue(onMain { host.isCursorVisible })
        assertEquals(at, onMain { host.selectionEnd })
        assertEquals(at, onMain { host.bridge!!.session.selection.focus })
        assertEquals(source, repository.find(formal.cardId, formal.cardVersion)?.markdown)
        screenshot("followup-first-edit-tap")
    }

    @Test fun quickPreviewKeepsTheEditorAndResumesOnlyFromBodyTaps() {
        onMain { composeRule.activity.enableEdgeToEdge() }
        resizeForIme()
        val source = "合成正文，用于快速预览。"
        val (repository, formal) = repository(source)
        mount(repository, formal, darkTheme = false, fontScale = 1f, appInsets = true); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val host = native()
        val buffer = onMain { host.text }
        val keyboard = composeRule.onNodeWithTag("markdown-note-keyboard")
        val toolbar = composeRule.onNodeWithTag("markdown-note-toolbar")
        waitForFormatKeyboard(host, true)
        onMain { host.setSelection(2) }
        fun preview() {
            keyboard.performClick(); waitForFormatKeyboard(host, false)
            toolbar.assertDoesNotExist()
            assertFalse(onMain { host.isCursorVisible })
            composeRule.onNodeWithTag("markdown-note-done").assertIsDisplayed()
        }
        preview()
        val text = pointAt(host, 2)
        screenshot("dock-quick-preview")
        val blank = onMain {
            val xy = IntArray(2).also(host::getLocationOnScreen)
            PointF(xy[0] + host.width / 2f, xy[1] + host.height / 2f)
        }
        gesture(blank, PointF(blank.x, blank.y - 260), 220)
        gesture(text, text, ViewConfiguration.getLongPressTimeout().toLong() + 110)
        toolbar.assertDoesNotExist()
        waitForFormatKeyboard(host, false)
        gesture(text, text, 45)
        waitForFormatKeyboard(host, true); toolbar.assertIsDisplayed()
        assertTrue(onMain { host.isCursorVisible })
        assertEquals(2, onMain { host.bridge!!.session.selection.focus })
        screenshot("dock-quick-preview-resumed")
        preview()
        gesture(blank, blank, 45)
        waitForFormatKeyboard(host, true); toolbar.assertIsDisplayed()
        assertSame(buffer, onMain { host.text })
        assertEquals(source, onMain { host.bridge!!.session.source })
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        waitForFormatKeyboard(host, false)
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithTag("markdown-note-toolbar").fetchSemanticsNodes().isEmpty() }
        assertFalse(onMain { host.isCursorVisible })
        composeRule.onNodeWithTag("markdown-note-done").assertIsDisplayed()
        writeEvidence("dock-quick-preview", JSONObject().put("realTouchTextAndBlank", true)
            .put("swipeAndLongPressIgnored", true).put("sameBufferAndCaret", true).put("systemBackEntersPreview", true))
    }

    @Test fun panelToBodyKeepsTheToolbarOnOnePathAcrossRealImeFrames() = verifyPanelToBodyMotion(reduced = false)

    @Test fun reducedMotionKeepsTheSamePanelToBodyGeometry() = verifyPanelToBodyMotion(reduced = true)

    private fun verifyPanelToBodyMotion(reduced: Boolean) {
        onMain { composeRule.activity.enableEdgeToEdge() }
        resizeForIme()
        val source = "合成正文，验证编辑栏位置与键盘逐帧交接。"
        val (repository, formal) = repository(source)
        val mode = if (reduced) "reduced" else "full"
        val motion = if (reduced) com.unarchive.android.ui.theme.MotionPolicy.Reduced else null
        mount(repository, formal, darkTheme = false, fontScale = 1f, appInsets = true, motion = motion); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val host = native()
        val bridge = onMain { checkNotNull(host.bridge) }
        val buffer = onMain { host.text }
        val toolbar = composeRule.onNodeWithTag("markdown-note-toolbar")
        val rows = JSONArray()
        val failures = mutableListOf<String>()
        val tools = listOf(Triple("format", "markdown-note-format", "格式"),
            Triple("insert", "markdown-note-insert", "插入"), Triple("more", "markdown-note-edit-more", "更多"))
        val xy = IntArray(2)
        fun bodyBottom(): Int { host.getLocationOnScreen(xy); return xy[1] + host.height }
        waitForFormatKeyboard(host, true)
        val normal = onMain { bodyBottom() }
        for (fromIme in listOf(true, false)) for ((tool, tag, label) in tools) {
            if (!fromIme) {
                onMain { bridge.hideIme() }; waitForFormatKeyboard(host, false)
                composeRule.waitUntil(5_000) { onMain { bodyBottom() > normal + 240 } }
            }
            val action = composeRule.onNodeWithTag(tag)
            val pane = composeRule.onNodeWithTag("markdown-note-$tool-panel")
            action.performClick(); waitForFormatKeyboard(host, false)
            pane.assertIsDisplayed()
            val thickness = toolbar.fetchSemanticsNode().boundsInRoot.height
            val start = onMain { bodyBottom() }
            if (tool == "insert" && !fromIme) screenshot("dock-body-handoff-panel-$mode")
            val frames = mutableListOf<Int>()
            val listener = android.view.ViewTreeObserver.OnPreDrawListener { frames += bodyBottom(); true }
            val point = pointAt(host, 5)
            onMain { host.viewTreeObserver.addOnPreDrawListener(listener) }
            try {
                gesture(point, point, 45)
                waitForFormatKeyboard(host, true)
                pane.assertDoesNotExist()
                assertEquals(listOf(label), action.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription])
                assertEquals(thickness, toolbar.fetchSemanticsNode().boundsInRoot.height, 1f)
            } finally { onMain { host.viewTreeObserver.removeOnPreDrawListener(listener) } }
            val end = onMain { bodyBottom() }
            assertEquals("$tool final position", normal.toDouble(), end.toDouble(), 3.0)
            assertTrue("$tool should produce intermediate frames: $frames", frames.size >= 4)
            val min = minOf(start, end)
            val max = maxOf(start, end)
            val drift = frames.maxOf { maxOf(min - it, it - max, 0) }
            val reversals = (listOf(start) + frames + end).zipWithNext().maxOf { (a, b) ->
                if (start > end) (b - a).coerceAtLeast(0) else (a - b).coerceAtLeast(0)
            }
            rows.put(JSONObject().put("tool", tool).put("fromIme", fromIme).put("startPx", start).put("endPx", end)
                .put("maxOutsidePx", drift).put("maxReverseStepPx", reversals).put("bodyBottomFramesPx", JSONArray(frames)))
            if (drift > 3 || reversals > 3) failures += "$tool/$fromIme: outside=$drift, reverse=$reversals"
            if (max - min > 6 && frames.none { it in (min + 3)..(max - 3) }) {
                failures += "$tool/$fromIme: missing real IME transition frames"
            }
            if (tool == "insert" && !fromIme) screenshot("dock-body-handoff-final-$mode")
            assertSame(buffer, onMain { host.text })
            assertEquals(source, onMain { bridge.session.source })
        }
        File(evidenceDirectory(), "dock-body-handoff-frames-$mode.json").writeText(rows.toString(2))
        assertTrue(failures.joinToString(), failures.isEmpty())
    }

    @Test fun bodyTapsTakeOverAllDockPanelsWithoutCoveringTheEditor() {
        onMain { composeRule.activity.enableEdgeToEdge() }
        resizeForIme()
        val source = "合成正文，用于面板和键盘交接验证。"
        val (repository, formal) = repository(source)
        mount(repository, formal, darkTheme = false, fontScale = 1f, appInsets = true); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val host = native()
        val bridge = onMain { checkNotNull(host.bridge) }
        val buffer = onMain { host.text }
        waitForFormatKeyboard(host, true)
        val normalBodyHeight = onMain { host.height }
        val rows = JSONArray()
        val imeType = WindowInsets.Type.ime()
        var imeBefore = 0
        val tapAt = AtomicLong()
        var firstDownMs: Long? = null
        var interruptHideAt: Pair<java.util.concurrent.CountDownLatch, Int>? = null
        val decor = composeRule.activity.window.decorView
        val insetsProbe = object : android.view.WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            override fun onProgress(insets: WindowInsets, running: List<android.view.WindowInsetsAnimation>): WindowInsets {
                val at = tapAt.get()
                val imeBand = insets.getInsets(imeType).bottom
                if (at != 0L && firstDownMs == null && running.any { it.typeMask and imeType != 0 } &&
                    imeBand in 1 until imeBefore) firstDownMs = SystemClock.uptimeMillis() - at
                interruptHideAt?.let { (start, fullHeight) ->
                    if (imeBand in 1 until fullHeight) start.countDown()
                }
                return insets
            }
        }
        onMain { decor.setWindowInsetsAnimationCallback(insetsProbe) }
        val baseline = InstrumentationRegistry.getArguments().getString("dockBaseline") == "true"
        try {
            val tools = listOf(Triple("format", "markdown-note-format", "格式"),
                Triple("insert", "markdown-note-insert", "插入"), Triple("more", "markdown-note-edit-more", "更多"))
            for (withKeyboard in listOf(true, false)) for ((tool, tag, label) in tools) {
                fun opened() = composeRule.onAllNodesWithTag("markdown-note-$tool-panel").fetchSemanticsNodes()
                    .any { it.boundsInRoot.height > 1f }
                val action = composeRule.onNodeWithTag(tag)
                if (withKeyboard) onMain { bridge.showIme() } else onMain { bridge.hideIme() }
                waitForFormatKeyboard(host, withKeyboard)
                if (!withKeyboard) composeRule.waitUntil(5_000) { onMain { host.height > normalBodyHeight + 240 } }
                val startedAt = System.currentTimeMillis()
                val bounds = action.fetchSemanticsNode().boundsInWindow
                val center = PointF(bounds.center.x, bounds.center.y)
                onMain { imeBefore = host.rootWindowInsets!!.getInsets(imeType).bottom; tapAt.set(0L); firstDownMs = null }
                gesture(center, center, 45, onUp = { up ->
                    android.util.Log.i("NoteDockDevice", "click fromIme=$withKeyboard tool=$tool")
                    if (withKeyboard) tapAt.set(up)
                })
                waitForFormatKeyboard(host, false)
                composeRule.waitUntil(6_000) { opened() }
                val firstDown = onMain { firstDownMs }
                val point = if (withKeyboard) pointAt(host, 5) else onMain {
                    val xy = IntArray(2).also(host::getLocationOnScreen)
                    PointF(xy[0] + host.width / 2f, xy[1] + host.height * .6f)
                }
                gesture(point, point, 45)
                waitForFormatKeyboard(host, true)
                composeRule.waitForIdle()
                val labelAfter = action.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription]
                val panelAfter = opened()
                val height = onMain { host.height }
                rows.put(JSONObject().put("tool", tool).put("fromIme", withKeyboard)
                    .put("firstAnimatedImeDecreaseMs", firstDown ?: JSONObject.NULL)
                    .put("panelStillVisible", panelAfter).put("toolbarLabel", labelAfter.joinToString())
                    .put("bodyHeightPx", height).put("normalBodyHeightPx", normalBodyHeight))
                if (tool == "format" && withKeyboard || tool == "more" && !withKeyboard) {
                    screenshot("dock-body-input-$tool-$withKeyboard")
                }
                if (!baseline) {
                    fun stages() = AppLogger.entries.filter { it.at >= startedAt && it.eventName == "note_dock" && it.msg == tool }
                        .associate { it.stage to it.durationMs }
                    composeRule.waitUntil(4_000) { stages().containsKey("feedback_drawn") }
                    val measured = stages()
                    assertEquals(withKeyboard, measured.containsKey("hide_requested"))
                    rows.getJSONObject(rows.length() - 1).put("appClickToFeedbackDrawMs", measured["feedback_drawn"] ?: JSONObject.NULL)
                        .put("appClickToHideRequestMs", measured["hide_requested"] ?: JSONObject.NULL)
                    assertFalse("$tool without dismissing focus must yield the bottom space", panelAfter)
                    assertEquals(listOf(label), labelAfter)
                    assertTrue("Body height after $tool: $height vs $normalBodyHeight", height >= normalBodyHeight - 3)
                } else if (labelAfter != listOf(label)) {
                    action.performClick()
                    composeRule.waitUntil(5_000) { !opened() }
                }
                assertSame(buffer, onMain { host.text })
                assertEquals(source, onMain { bridge.session.source })
            }
            File(evidenceDirectory(), "dock-body-input.json").writeText(rows.toString(2))
            if (baseline) assertTrue("Original bug was not observed", (0 until rows.length()).any {
                rows.getJSONObject(it).let { row -> row.getBoolean("panelStillVisible") || row.getString("toolbarLabel").startsWith("关闭") }
            })
            if (!baseline) {
                // An IME show request that did not originate in the body still cannot leave a panel behind.
                onMain { bridge.hideIme() }; waitForFormatKeyboard(host, false)
                composeRule.onNodeWithTag("markdown-note-format").performClick(); awaitFormatPanel(true)
                onMain { bridge.showIme() }
                waitForFormatKeyboard(host, true); awaitFormatPanel(false)

                // Tap through the real touch path on an intermediate IME frame, before settling.
                val partial = java.util.concurrent.CountDownLatch(1)
                val point = pointAt(host, 3)
                val format = composeRule.onNodeWithTag("markdown-note-format")
                val open = format.fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
                onMain { interruptHideAt = partial to host.rootWindowInsets!!.getInsets(imeType).bottom; open() }
                assertTrue("Did not observe an intermediate hide frame", partial.await(5, java.util.concurrent.TimeUnit.SECONDS))
                gesture(point, point, 0)
                waitForFormatKeyboard(host, true); awaitFormatPanel(false)
                assertEquals(listOf("格式"), format.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription])
                assertSame(buffer, onMain { host.text })
                assertEquals(source, onMain { bridge.session.source })
                screenshot("dock-body-input-interrupted-hide")
                InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                waitForFormatKeyboard(host, false)
                composeRule.waitUntil(5_000) {
                    composeRule.onAllNodesWithTag("markdown-note-toolbar").fetchSemanticsNodes().isEmpty()
                }
                assertFalse(onMain { host.isCursorVisible })
                writeEvidence("dock-body-input-interrupted-hide", JSONObject().put("tapAfterIntermediateImeFrame", true)
                    .put("nextSystemBackEntersPreview", true))
            }
        } finally { onMain { decor.setWindowInsetsAnimationCallback(null) } }
    }

    @Test fun baiduOwnHideAndSystemBackEnterPreviewWithoutLeavingTheDraft() {
        val ime = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        assumeTrue(Build.MODEL == "PHQ110" && ime == "com.baidu.input_oppo/.ImeService")
        onMain { composeRule.activity.enableEdgeToEdge() }
        resizeForIme()
        val source = "合成正文，用于输入法收起验证。"
        val (repository, formal) = repository(source)
        val left = java.util.concurrent.atomic.AtomicInteger()
        mount(repository, formal, onBack = { left.incrementAndGet() }, darkTheme = false, fontScale = 1f, appInsets = true)
        awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val host = native()
        val bridge = onMain { checkNotNull(host.bridge) }
        val buffer = onMain { host.text }
        val toolbar = composeRule.onNodeWithTag("markdown-note-toolbar")
        waitForFormatKeyboard(host, true)
        onMain { host.setSelection(3) }
        val bounds = screenshot("dock-external-before")
        assumeTrue("Baidu button coordinates recorded for portrait PHQ110", bounds == (1080 to 2412))
        fun assertPreview(trigger: String) {
            waitForFormatKeyboard(host, false)
            composeRule.waitUntil(5_000) { composeRule.onAllNodesWithTag("markdown-note-toolbar").fetchSemanticsNodes().isEmpty() }
            assertFalse(onMain { host.isCursorVisible })
            assertEquals(0, left.get())
            composeRule.onNodeWithTag("markdown-note-done").assertIsDisplayed()
            awaitFormatPanel(false)
            screenshot("dock-external-preview-$trigger")
        }
        fun assertRestored() {
            waitForFormatKeyboard(host, true); toolbar.assertIsDisplayed()
            assertTrue(onMain { host.isCursorVisible })
            assertSame(buffer, onMain { host.text })
            assertEquals(source, onMain { bridge.session.source })
            assertEquals(3, onMain { bridge.session.selection.focus })
            assertEquals(formal.markdownRevision, repository.find(formal.cardId, formal.cardVersion)?.markdownRevision)
            awaitFormatPanel(false)
        }
        val keyboardTop = onMain { bounds.second - host.rootWindowInsets!!.getInsets(WindowInsets.Type.ime()).bottom }
        val button = PointF(957f, keyboardTop + 77f)
        gesture(button, button, 45)
        assertPreview("baidu")
        val text = pointAt(host, 3)
        gesture(text, text, 45)
        assertRestored()
        screenshot("dock-external-resumed")

        fun back() = InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        back(); assertPreview("back")
        val blank = onMain {
            val xy = IntArray(2).also(host::getLocationOnScreen)
            PointF(xy[0] + host.width / 2f, xy[1] + host.height / 2f)
        }
        gesture(blank, blank, 45)
        assertRestored()

        // A deep dialog owns its keyboard hide; dismissing it doesn't create a preview.
        composeRule.onNodeWithTag("markdown-note-outline").performClick()
        composeRule.onNodeWithText("暂无标题").assertIsDisplayed()
        waitForFormatKeyboard(host, false)
        composeRule.onNodeWithText("关闭").performClick()
        toolbar.assertIsDisplayed()
        assertTrue(onMain { host.isCursorVisible })
        onMain { bridge.showIme() }; waitForFormatKeyboard(host, true)
        back(); assertPreview("back-before-leave")
        back(); composeRule.waitUntil(5_000) { left.get() == 1 }
        writeEvidence("dock-external-preview", JSONObject().put("baiduOwnHide", true).put("systemBack", true)
            .put("realTouchTextAndBlank", true).put("sameEditableSourceCaretAndFormalRevision", true)
            .put("outlineNotPreview", true).put("followingBackLeavesEditor", true))
    }

    @Test fun taskCheckboxTouchTargetsOneRowPreservesCaretAndUndoThenSaves() {
        resizeForIme()
        val source = "# 周会准备\n\n- [ ] 核对材料清单\n- [X] 发送会议纪要\n\n普通段落"
        val (repository, formal) = repository(source)
        mount(repository, formal, darkTheme = false); awaitReading()
        val readingHost = native()
        assertTrue(onMain { readingHost.taskCheckboxBounds().isEmpty() })
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val host = native()
        waitForFormatKeyboard(host, true)
        onMain { host.setSelection(host.text.indexOf("普通段落") + 2) }
        val sampled = onMain { host.bridge!!.session.selection }
        val editable = onMain { host.text }
        composeRule.waitUntil(5_000) { onMain { host.taskCheckboxBounds().size == 2 } }
        screenshot("v2-task-before")
        fun tap(index: Int, hold: Long = 0) {
            val point = taskCheckboxPoint(host, index)
            gesture(point, point, 40, hold)
        }
        val marker = taskCheckboxPoint(host, 1)
        gesture(marker, PointF(marker.x, marker.y + 60), 180)
        assertEquals(source, onMain { host.bridge!!.session.source })
        tap(1, 650)
        assertEquals(source, onMain { host.bridge!!.session.source })
        tap(1)
        val unchecked = source.replace("[X] 发送", "[ ] 发送")
        awaitSource(host, unchecked)
        assertEquals(sampled, onMain { host.bridge!!.session.selection })
        waitForFormatKeyboard(host, true)
        composeRule.waitUntil(5_000) { onMain {
            val id = host.text.indexOf("发送会议纪要") + 1
            host.accessibilityNodeProvider?.createAccessibilityNodeInfo(id)?.isChecked == false
        } }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        screenshot("v2-task-unchecked")
        assertSame(editable, onMain { host.text })
        assertEquals(source, repository.find(formal.cardId, formal.cardVersion)?.markdown)
        composeRule.onNodeWithTag("markdown-note-undo").performClick(); awaitSource(host, source)
        composeRule.onNodeWithTag("markdown-note-redo").performClick(); awaitSource(host, unchecked)
        assertEquals(sampled, onMain { host.bridge!!.session.selection })
        assertEquals(2, onMain {
            val provider = checkNotNull(host.accessibilityNodeProvider)
            provider.createAccessibilityNodeInfo(View.NO_ID)?.childCount
        })
        val providerResult = onMain {
            val taskId = host.text.indexOf("发送会议纪要") + 1
            val provider = checkNotNull(host.accessibilityNodeProvider)
            val info = checkNotNull(provider.createAccessibilityNodeInfo(taskId))
            assertEquals("android.widget.CheckBox", info.className.toString())
            assertEquals("发送会议纪要", info.text.toString())
            assertTrue(info.isCheckable); assertFalse(info.isChecked)
            provider.performAction(taskId, android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null)
        }
        assertTrue(providerResult)
        val checked = unchecked.replace("[ ] 发送", "[x] 发送")
        awaitSource(host, checked)
        composeRule.waitUntil(5_000) { onMain {
            val id = host.text.indexOf("发送会议纪要") + 1
            host.accessibilityNodeProvider?.createAccessibilityNodeInfo(id)?.isChecked == true
        } }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        screenshot("v2-task-after")
        composeRule.onNodeWithTag("markdown-note-done").performClick(); awaitReading()
        assertEquals(checked, repository.find(formal.cardId, formal.cardVersion)?.markdown)
        assertTrue(onMain { host.taskCheckboxBounds().isEmpty() })
    }

    @Test fun readingAndEditingShareTaskPaintButReadingCannotToggle() = compareReadEditTasks(false)

    @Test fun darkReadingAndEditingShareTaskPaintAtTwoTimesText() = compareReadEditTasks(true)

    private fun compareReadEditTasks(dark: Boolean) {
        val source = "# Task style sample\n\n- [x] 已完成\n- [ ] 未完成\n\n普通段落"
        val (repository, formal) = repository(source)
        mount(repository, formal, darkTheme = dark, fontScale = if (dark) 2f else 1f); awaitReading()
        val host = native()
        fun taskOffsets() = listOf(host.text.indexOf("已完成"), host.text.indexOf("未完成"))
        val (editable, readMargins) = onMain {
            host.text to taskOffsets().map { at -> host.text.getSpans(at, at + 1,
                com.unarchive.android.editor.native.NativeTaskMargin::class.java).single() }
        }
        val check = onMain {
            val bounds = checkNotNull(readMargins[0].box(host.layout))
            val xy = IntArray(2).also(host::getLocationOnScreen)
            PointF(xy[0] + host.totalPaddingLeft + bounds.centerX() - host.scrollX,
                xy[1] + host.totalPaddingTop + bounds.centerY() - host.scrollY)
        }
        gesture(check, check, 45)
        assertEquals(source, onMain { host.bridge!!.session.source })
        assertTrue(onMain { host.taskCheckboxBounds().isEmpty() })
        screenshot(if (dark) "tasks-reading-dark-2x" else "tasks-reading-light")
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        assertSame(editable, onMain { host.text })
        onMain {
            val margins = taskOffsets().map { at -> host.text.getSpans(at, at + 1,
                com.unarchive.android.editor.native.NativeTaskMargin::class.java).single() }
            assertEquals(listOf(true, false), margins.map { it.checked })
            assertTrue(readMargins.zip(margins).all { (a, b) -> a.sameStyleAs(b) })
        }
        assertTrue(onMain { host.taskCheckboxBounds().size == 2 })
        screenshot(if (dark) "tasks-editing-dark-2x" else "tasks-editing-light")
    }

    @Test fun taskMatchesBodyLineHeightAndCanBeCheckedWithoutWakingTheIme() {
        resizeForIme()
        val source = "same letters\n\n- [ ] same letters\n- [ ] same letters\n\nsame letters"
        val (repository, formal) = repository(source)
        mount(repository, formal, darkTheme = false, fontScale = 1f); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val host = native()
        val marker = taskCheckboxPoint(host, 0)
        val heights = onMain {
            val layout = host.layout
            Regex("same letters").findAll(host.text).map {
                val line = layout.getLineForOffset(it.range.first)
                layout.getLineBottom(line) - layout.getLineTop(line)
            }.toList()
        }
        assertEquals(4, heights.size)
        assertTrue("Task lines must not expand body leading: $heights", heights.drop(1).take(2).all { it <= heights.first() + 1 })
        val before = onMain { host.taskCheckboxBounds() }
        assertTrue(before[0].bottom <= before[1].top)
        gesture(marker, marker, 40)
        awaitSource(host, source.replaceFirst("[ ]", "[x]"))
        waitForFormatKeyboard(host, false)
        composeRule.onNodeWithTag("markdown-note-toolbar").assertDoesNotExist()
        assertFalse(onMain { host.isCursorVisible })
        assertEquals(before, onMain { host.taskCheckboxBounds() })
        screenshot("followup-tasks-no-ime")
    }

    @Test fun taskCheckboxKeepsFirstLineGeometryForWrappedAndEmptyTerminalRows() {
        resizeForIme()
        val wrapped = "这是会换行的任务正文，".repeat(8)
        val source = "- [ ] $wrapped\n- [ ] "
        val (repository, formal) = repository(source)
        mount(repository, formal, darkTheme = true, fontScale = 2f, widthDp = 320); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val host = native()
        onMain { host.bridge!!.hideIme() }; waitForFormatKeyboard(host, false)
        val checkbox = taskCheckboxPoint(host, 0)
        assertTrue(onMain { host.layout.lineCount > 2 })
        val old = onMain { host.bridge!!.session.selection }
        gesture(checkbox, checkbox, 40)
        val firstChecked = source.replaceFirst("[ ]", "[x]")
        awaitSource(host, firstChecked)
        assertEquals(old, onMain { host.bridge!!.session.selection })
        val terminal = taskCheckboxPoint(host, 1)
        gesture(terminal, terminal, 40)
        val bothChecked = firstChecked.removeSuffix("[ ] ") + "[x] "
        awaitSource(host, bothChecked)
        assertEquals(bothChecked, onMain { host.bridge!!.session.source })
        screenshot("v2-task-dark-large-wrapped")
    }

    private fun taskCheckboxPoint(host: NativeDocumentEditText, index: Int): PointF {
        composeRule.waitUntil(5_000) { onMain { host.taskCheckboxBounds().size > index } }
        return onMain {
            val bounds = host.taskCheckboxBounds()[index]
            val location = IntArray(2).also(host::getLocationOnScreen)
            PointF(bounds.centerX() + location[0], bounds.centerY() + location[1])
        }
    }

    @Test fun formatPanelLargeDarkNarrowShowsAllControlsAndInsertKeepsMovedCommands() {
        resizeForIme()
        val source = "- [ ] 测试项目\n\n普通正文"
        val (repository, formal) = repository(source)
        mount(repository, formal, darkTheme = true, fontScale = 2f, widthDp = 300); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val host = native()
        waitForFormatKeyboard(host, true)
        composeRule.onNodeWithTag("markdown-note-format").performClick(); awaitFormatPanel(true)
        waitForFormatKeyboard(host, false)
        composeRule.onNodeWithTag("markdown-note-task").assertDoesNotExist()
        formatControl("heading-6").performScrollTo().assertIsDisplayed()
        screenshot("format-panel-dark-2x-narrow")
        formatControl("bg-purple").performScrollTo().assertIsDisplayed()
        screenshot("format-panel-dark-2x-palette-end")
        composeRule.onNodeWithText("切换任务勾选").assertDoesNotExist()
        val checkbox = taskCheckboxPoint(host, 0)
        gesture(checkbox, checkbox, 40); awaitSource(host, "- [x] 测试项目\n\n普通正文")
        fun menuItem(label: String) {
            composeRule.onNodeWithTag("markdown-note-insert").performClick()
            awaitFormatPanel(false)
            composeRule.onNodeWithText(label).performScrollTo().assertIsDisplayed().performClick()
        }
        onMain { host.setSelection(host.text.indexOf("普通")) }
        menuItem("任务列表"); awaitSource(host, "- [x] 测试项目\n\n- [ ] 普通正文")
        composeRule.onNodeWithTag("markdown-note-undo").performClick(); awaitSource(host, "- [x] 测试项目\n\n普通正文")
        onMain { host.setSelection(host.text.indexOf("普通")) }
        menuItem("引用"); awaitSource(host, "- [x] 测试项目\n\n> 普通正文")
        composeRule.onNodeWithTag("markdown-note-undo").performClick(); awaitSource(host, "- [x] 测试项目\n\n普通正文")
        val at = onMain { host.text.indexOf("普通") }
        onMain { host.setSelection(at, at + 4) }
        menuItem("行内代码"); awaitSource(host, "- [x] 测试项目\n\n`普通正文`")
        composeRule.onNodeWithTag("markdown-note-undo").performClick(); awaitSource(host, "- [x] 测试项目\n\n普通正文")
        onMain { host.setSelection(at, at + 4) }
        menuItem("代码块")
        composeRule.waitUntil(5_000) { onMain { host.bridge!!.session.source.contains("```\n普通正文\n```") } }
        writeEvidence("format-panel-narrow-more", JSONObject().put("widthDp", 300).put("fontScale", 2)
            .put("dark", true).put("heading6AndPaletteEndReachable", true).put("movedCommands", 4).put("taskFallback", true))
    }

    @Test fun narrowInsertMenuCanReplaceHeadingWithTask() {
        resizeForIme()
        val source = "# 合成标题\n\n## 目标段落 ##\n\n邻段"
        val (repository, formal) = repository(source)
        mount(repository, formal, darkTheme = true, fontScale = 2f, widthDp = 300); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val host = native()
        waitForFormatKeyboard(host, true)
        onMain { host.setSelection(host.text.indexOf("目标段落") + 1) }
        composeRule.onNodeWithTag("markdown-note-task").assertDoesNotExist()
        composeRule.onNodeWithTag("markdown-note-insert").performClick()
        val task = composeRule.onNodeWithText("任务列表")
        task.performScrollTo().assertIsEnabled()
        screenshot("v2-format-replacement-narrow-insert")
        task.performClick()
        val changed = source.replace("## 目标段落 ##", "- [ ] 目标段落")
        awaitSource(host, changed)
        composeRule.onNodeWithTag("markdown-note-undo").performClick(); awaitSource(host, source)
        composeRule.onNodeWithTag("markdown-note-redo").performClick(); awaitSource(host, changed)
        assertTrue(onMain { host.text.contains("目标段落") && !host.text.contains("##") })
    }

    @Test fun formatPanelHeadingBoldBlankAndSharedHeadingSizes() {
        onMain { composeRule.activity.enableEdgeToEdge() }
        resizeForIme()
        val source = (1..6).joinToString("\n\n") { "${"#".repeat(it)} **同一段字**" } + "\n\n普通段落。"
        val (repository, formal) = repository(source)
        mount(repository, formal, darkTheme = false, fontScale = 1f, appInsets = true); awaitReading()
        val host = native()
        fun sizes(): List<Float> = onMain {
            val snapshot = host.bridge!!.session.captureSnapshot()
            snapshot.projection.nodes.filter { it.node.headingLevel in 1..6 }.map { block ->
                host.text.getSpans(block.start, block.end, android.text.style.RelativeSizeSpan::class.java).single().sizeChange
            }
        }
        val reading = sizes()
        assertEquals(6, reading.size)
        assertTrue(reading.zipWithNext().all { (a, b) -> kotlin.math.abs(a - b - .10f) < .001f })
        assertTrue(reading.last() >= 1f)
        screenshot("format-typography-read")
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        waitForFormatKeyboard(host, true)
        onMain { host.bridge!!.hideIme() }; waitForFormatKeyboard(host, false)
        assertEquals(reading, sizes())
        screenshot("format-typography-edit")
        fun choose(start: Int, end: Int = start) = onMain { host.setSelection(start, end) }
        val title = onMain { host.text.indexOf("同一段字") }
        val paragraph = onMain { host.text.indexOf("普通段落") }
        val toolBold = composeRule.onNodeWithTag("markdown-note-bold")
        val format = composeRule.onNodeWithTag("markdown-note-format")
        choose(title + 1)
        format.performClick(); awaitFormatPanel(true)
        toolBold.assertIsNotEnabled(); formatControl("bold").assertIsNotEnabled()
        screenshot("format-heading-bold-disabled")
        choose(title + 1, paragraph + 1)
        toolBold.assertIsNotEnabled(); formatControl("bold").assertIsNotEnabled()
        val selection = onMain { host.bridge!!.session.selection }
        assertFalse(selection.isCollapsed)
        choose(paragraph + 1)
        toolBold.assertIsEnabled(); formatControl("bold").assertIsEnabled()
        format.performClick(); awaitFormatPanel(false)
        commitAt(host, onMain { host.length() }, "\n")
        awaitSource(host, "$source\n")
        format.performClick(); awaitFormatPanel(true)
        val body = formatControl("heading-0")
        composeRule.waitUntil(4_000) { body.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Selected] }
        assertEquals("已选中", body.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription])
        screenshot("format-blank-paragraph-thumb")
        awaitSource(host, "$source\n")
        writeEvidence("format-heading-and-blank", JSONObject().put("headingScales", JSONArray(reading))
            .put("readAndEditShareScales", true).put("titleAndMixedBoldDisabled", true).put("blankAfterEnterSelectsParagraph", true))
    }

    @Test fun formatPanelPendingStylesApplyOnRealBaiduCandidateOnlyAfterCommit() {
        assumeTrue("Physical key coordinates are for PHQ110 with Baidu full-pinyin QWERTY at 1080×2412",
            Build.MODEL == "PHQ110" && context.resources.displayMetrics.widthPixels == 1080 &&
                onMain { composeRule.activity.windowManager.currentWindowMetrics.bounds.height() == 2412 } &&
                Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) == "com.baidu.input_oppo/.ImeService")
        resizeForIme()
        val source = "前后\n\n邻段。"
        val (repository, formal) = repository(source)
        mount(repository, formal, darkTheme = false, fontScale = 1f); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val host = native()
        waitForFormatKeyboard(host, true)
        onMain { host.setSelection(1) }
        composeRule.onNodeWithTag("markdown-note-format").performClick(); awaitFormatPanel(true)
        for (tag in listOf("underline", "fg-red", "bg-pink")) {
            val control = formatControl(tag)
            control.performScrollTo().assertIsEnabled().performClick()
            composeRule.waitUntil(4_000) {
                control.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Selected]
            }
        }
        awaitSource(host, source)
        composeRule.onNodeWithTag("markdown-note-keyboard").performClick()
        awaitFormatPanel(false); waitForFormatKeyboard(host, true)
        // Real OEM keyboard and candidate strip (no test InputConnection injection).
        val expected = "前<span data-unarchive-inline=\"v1;u;fg=red;bg=pink\">你</span>后\n\n邻段。"
        withBaiduPinyinKeys { tap ->
            tap(746f, 2030f); tap(797f, 1720f)
            awaitSource(host, source)
            screenshot("format-panel-baidu-preedit")
            tap(80f, 1580f)
            awaitSource(host, expected)
            screenshot("format-panel-baidu-committed")
        }
        assertEquals("前你后\n\n邻段。", onMain { host.text.toString() })
        val there = pointAt(host, onMain { host.text.indexOf("邻") + 1 })
        gesture(there, there, 45)
        composeRule.waitUntil(4_000) { onMain { host.bridge!!.session.selection.focus >= host.text.indexOf("邻") } }
        composeRule.onNodeWithTag("markdown-note-format").performClick(); awaitFormatPanel(true)
        val defaultColor = formatControl("fg-default")
        defaultColor.performScrollTo()
        composeRule.waitUntil(4_000) { defaultColor.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Selected] }
        awaitSource(host, expected)
        writeEvidence("format-panel-baidu", JSONObject().put("noEmptyStyleMarkup", true)
            .put("realChineseCandidate", true).put("exactStyledCommit", true).put("clearedOnCaretMove", true))
    }

    @Test fun realBaiduEnterAndCandidateInheritThePreviousLineStyle() {
        assumeTrue("PHQ110 and Baidu QWERTY at 1080x2412",
            Build.MODEL == "PHQ110" && context.resources.displayMetrics.widthPixels == 1080 &&
                onMain { composeRule.activity.windowManager.currentWindowMetrics.bounds.height() == 2412 } &&
                Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) == "com.baidu.input_oppo/.ImeService")
        resizeForIme()
        val source = "<span data-unarchive-block=\"v1;align=center;indent=1\"></span>" +
            "<span data-unarchive-inline=\"v1;u;fg=blue\">**previous**</span>"
        val (repository, formal) = repository(source)
        mount(repository, formal, darkTheme = false, fontScale = 1f); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val host = native()
        tapToStartWriting(onMain { host.documentLength })
        val ink = onMain { host.layout.getParagraphAlignment(0) }
        val expected = source + "\n<span data-unarchive-inline=\"v1;u;fg=blue\">**" + "\u4f60" + "**</span>"
        withBaiduPinyinKeys { tap ->
            tap(975f, 2190f)
            awaitSource(host, source + "\n")
            tap(746f, 2030f); tap(797f, 1720f)
            awaitSource(host, source + "\n")
            tap(80f, 1580f)
            awaitSource(host, expected)
        }
        assertEquals(10, onMain { host.selectionEnd })
        assertEquals(ink, onMain { host.layout.getParagraphAlignment(1) })
        assertEquals(source, repository.find(formal.cardId, formal.cardVersion)?.markdown)
        screenshot("followup-baidu-enter-styled-candidate")
    }

    private fun formatControl(tag: String) = composeRule.onNodeWithTag("markdown-note-format-$tag")

    private fun awaitFormatPanel(open: Boolean) = composeRule.waitUntil(6_000) {
        composeRule.onAllNodesWithTag("markdown-note-format-panel").fetchSemanticsNodes().isNotEmpty() == open
    }

    private fun waitForFormatKeyboard(host: NativeDocumentEditText, visible: Boolean) = composeRule.waitUntil(8_000) {
        onMain {
            val insets = host.rootWindowInsets ?: return@onMain false
            val type = WindowInsets.Type.ime()
            insets.isVisible(type) == visible && (insets.getInsets(type).bottom > 0) == visible
        }
    }

    @Test fun centeringAListHeadingDoesNotShiftAdjacentParagraphs() {
        onMain { composeRule.activity.enableEdgeToEdge() }
        resizeForIme()
        val (repository, formal) = repository("# 合成测试标题\n\n前段左边缘，保持不动。\n\n## 中间\n\n后段左边缘，保持不动。")
        mount(repository, formal, darkTheme = false, fontScale = 1f, appInsets = true); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val host = native()
        waitForFormatKeyboard(host, true)
        val bridge = onMain { checkNotNull(host.bridge) }
        onMain { host.setSelection(host.text.indexOf("中间") + 1) }
        val list = DocumentFormatCommand.SetList(DocumentListStyle.UNORDERED)
        assertTrue(kotlinx.coroutines.runBlocking { bridge.executeCommand(list) } is SessionResult.Applied)
        composeRule.onNodeWithTag("markdown-note-format").performClick(); awaitFormatPanel(true)
        waitForFormatKeyboard(host, false)
        fun geometry(): List<Float> {
            val layout = checkNotNull(host.layout)
            val location = IntArray(2).also(host::getLocationOnScreen)
            fun physicalLeft(text: String) = location[0] + host.totalPaddingLeft - host.scrollX +
                layout.getLineLeft(layout.getLineForOffset(host.text.indexOf(text)))
            return listOf(host.scrollX.toFloat(), location[0].toFloat(), physicalLeft("前段"), physicalLeft("中间"), physicalLeft("后段"))
        }
        val samples = mutableListOf<List<Float>>()
        screenshot("format-composition-center-before")
        val before = onMain { geometry() }
        val listener = android.view.ViewTreeObserver.OnPreDrawListener { samples.add(geometry()); true }
        onMain { host.viewTreeObserver.addOnPreDrawListener(listener) }
        try {
            formatControl("align-center").performClick()
            composeRule.waitUntil(5_000) { onMain { samples.any { it[3] > before[3] + 1f } } }
            InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(250, 4_000)
            screenshot("format-composition-center-after")
        } finally { onMain { host.viewTreeObserver.removeOnPreDrawListener(listener) } }
        val after = onMain { geometry() }
        File(evidenceDirectory(), "format-composition-center-geometry.json").writeText(JSONObject()
            .put("axes", "scrollX, viewX, beforeItemX, centeredItemX, afterItemX")
            .put("before", org.json.JSONArray(before)).put("after", org.json.JSONArray(after))
            .put("frames", org.json.JSONArray(samples.map { org.json.JSONArray(it) })).toString(2))
        assertTrue("the target should move toward the center: $before → $after", after[3] > before[3] + 1f)
        for (sample in samples + listOf(after)) for (index in listOf(0, 1, 2, 4)) {
            assertEquals("unrelated horizontal position index=$index, $before → $sample", before[index], sample[index], 1f)
        }
    }

    @Test fun composedBlockAndInlineFormatsSurviveFormalSaveAndReenteringTheEditor() {
        val raw = "# 合成测试标题\n\n中间标题\n\n句首部分文字句尾"
        val (repository, formal) = repository(raw)
        mount(repository, formal, darkTheme = false, fontScale = 1f); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val host = native()
        val bridge = onMain { checkNotNull(host.bridge) }
        val editable = onMain { host.text }
        val visible = onMain { host.text.toString() }
        fun select(text: String, range: Boolean = false) = onMain {
            val start = host.text.indexOf(text)
            if (range) host.setSelection(start, start + text.length) else host.setSelection(start + 1)
        }
        fun apply(command: DocumentFormatCommand) {
            val result = kotlinx.coroutines.runBlocking { bridge.executeCommand(command) }
            assertTrue(result.toString(), result is SessionResult.Applied)
            composeRule.waitForIdle()
            onMain { assertSame(editable, host.text); assertEquals(visible, host.text.toString()) }
        }
        fun assertRendered(target: NativeDocumentEditText, reading: Boolean = false) = onMain {
            val actual = target.text.toString()
            assertFalse(actual.contains("data-unarchive-"))
            // Only the read route includes generated author/date metadata. Assert the body
            // from its next physical line, so a leaked prefix cannot be sliced away.
            if (reading) {
                val bodyLine = actual.lineSequence().indexOf("中间标题")
                assertTrue(bodyLine >= 1)
                assertEquals(visible.substringAfter("\n\n"), actual.lineSequence().drop(bodyLine).joinToString("\n"))
                assertEquals("合成测试标题", actual.lineSequence().first())
            } else assertEquals(visible, actual)
            val title = target.text.indexOf("中间标题")
            val titleEnd = title + "中间标题".length
            val start = target.text.indexOf("部分文字")
            val end = start + "部分文字".length
            val align = target.text.getSpans(title, titleEnd, android.text.style.AlignmentSpan::class.java).single()
            assertEquals(android.text.Layout.Alignment.ALIGN_CENTER, align.alignment)
            assertEquals(1.4f, target.text.getSpans(title, titleEnd, android.text.style.RelativeSizeSpan::class.java).single().sizeChange, .001f)
            assertEquals(1, target.text.getSpans(start, end, android.text.style.UnderlineSpan::class.java).size)
            assertEquals(1, target.text.getSpans(start, end, android.text.style.StrikethroughSpan::class.java).size)
            assertEquals(android.graphics.Typeface.ITALIC, target.text.getSpans(start, end, android.text.style.StyleSpan::class.java).single().style)
        }
        select("中间标题")
        apply(DocumentFormatCommand.SetBlockStyle(3))
        val list = DocumentFormatCommand.SetList(DocumentListStyle.ORDERED)
        apply(list)
        apply(DocumentFormatCommand.SetAlignment(ProjectAlignment.CENTER))
        apply(list)
        select("部分文字", range = true)
        apply(DocumentFormatCommand.ToggleUnderline)
        apply(DocumentFormatCommand.ToggleMark(InlineMark.STRIKE))
        apply(DocumentFormatCommand.ToggleMark(InlineMark.ITALIC))
        assertRendered(host)
        composeRule.onNodeWithTag("markdown-note-done").performClick(); awaitReading()
        assertRendered(native(), reading = true)
        val saved = repository.find(formal.cardId, formal.cardVersion)!!.markdown
        assertTrue(saved.contains("### <span data-unarchive-block=\"v1;align=center\"></span>中间标题"))
        assertTrue(saved.contains("<em data-unarchive-mark=\"v1\">部分文字</em>"))
        screenshot("format-composition-formal-reading")
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        assertRendered(native())
    }

    @Test fun strikeGraysOnlyItsRangeAndRemovingItRestoresSavedForeground() {
        val source = "对照正文。\n\n本色<span data-unarchive-inline=\"v1;u;fg=red;bg=pink\">选中彩字</span>尾字。"
        val visible = "对照正文。\n\n本色选中彩字尾字。"
        val printable = "本色选中彩字"
        val (repository, formal) = repository(source)
        mount(repository, formal, darkTheme = false, fontScale = 1f); awaitReading()
        val palette = com.unarchive.android.editor.native.ProjectFormatPalette
        val gray = palette.color(ProjectForeground.GRAY, darkPaper = false)
        val red = palette.color(ProjectForeground.RED, darkPaper = false)
        val pink = palette.highlight(ProjectHighlight.PINK, darkPaper = false)
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val host = native()
        onMain { host.bridge!!.hideIme() }
        waitForFormatKeyboard(host, false)
        val editable = onMain { host.text }
        assertTrue(nativeDrawCount(host, red) > 20)
        assertEquals(0, nativeDrawCount(host, gray))
        screenshot("strike-light-before")
        fun toggleStrike(target: NativeDocumentEditText) {
            onMain { val start = target.text.indexOf(printable); target.setSelection(start, start + printable.length) }
            composeRule.onNodeWithTag("markdown-note-format").performClick(); awaitFormatPanel(true)
            formatControl("strike").performClick()
            composeRule.onNodeWithTag("markdown-note-format").performClick(); awaitFormatPanel(false)
            onMain { target.setSelection(target.text.indexOf("尾字")) }
        }
        fun assertStruck(target: NativeDocumentEditText, reading: Boolean = false) {
            onMain {
                // Reading prepends the generated header; compare the exact body in both modes.
                val actual = target.text.toString()
                assertEquals(visible, if (reading) actual.substringAfter("\n\n") else actual)
                val start = target.text.indexOf(printable)
                val end = start + printable.length
                val spans = target.text.getSpans(start, end, android.text.style.StrikethroughSpan::class.java)
                assertEquals(start to end, spans.map { target.text.getSpanStart(it) to target.text.getSpanEnd(it) }.single())
                assertTrue(target.text.getSpans(end, target.length(), android.text.style.ForegroundColorSpan::class.java).isEmpty())
            }
            assertTrue("struck foreground must actually draw in gray", nativeDrawCount(target, gray) > 20)
            assertEquals("explicit red must not override strike gray", 0, nativeDrawCount(target, red))
            assertTrue("existing highlight must stay visible", nativeDrawCount(target, pink) > 80)
        }
        toggleStrike(host)
        assertStruck(host)
        assertSame(editable, onMain { host.text })
        screenshot("strike-light-applied")
        composeRule.onNodeWithTag("markdown-note-done").performClick(); awaitReading()
        assertStruck(native(), reading = true)
        val saved = repository.find(formal.cardId, formal.cardVersion)!!.markdown
        assertTrue(saved.contains(";u;fg=red;bg=pink"))
        assertFalse(saved.contains("fg=gray"))
        screenshot("strike-light-reading")
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val reopened = native()
        toggleStrike(reopened)
        assertEquals(0, nativeDrawCount(reopened, gray))
        assertTrue(nativeDrawCount(reopened, red) > 20)
        assertTrue(nativeDrawCount(reopened, pink) > 80)
        assertEquals(visible, onMain { reopened.text.toString() })
        screenshot("strike-light-removed")
    }

    @Test fun existingStrikeIsReadableOnDarkPaperAndKeepsItalicAndHighlightAtTwoTimes() {
        val source = "对照正文。\n\n~~已有删除~~ 未变。\n\n<del data-unarchive-mark=\"v1\"><em data-unarchive-mark=\"v1\"><span data-unarchive-inline=\"v1;u;fg=white;bg=purple\">组合文字</span></em></del>"
        val (repository, formal) = repository(source)
        mount(repository, formal, darkTheme = true, fontScale = 2f); awaitReading()
        val host = native()
        val palette = com.unarchive.android.editor.native.ProjectFormatPalette
        val gray = palette.color(ProjectForeground.GRAY, darkPaper = true)
        val purple = palette.highlight(ProjectHighlight.PURPLE, darkPaper = true)
        onMain {
            val start = host.text.indexOf("组合文字")
            val end = start + "组合文字".length
            assertTrue(start >= 0)
            assertTrue(host.text.getSpans(start, end, android.text.style.StyleSpan::class.java).any { it.style == android.graphics.Typeface.ITALIC })
            assertTrue(host.text.getSpans(start, end, android.text.style.StrikethroughSpan::class.java).isNotEmpty())
            assertTrue(host.text.getSpans(start, end, android.text.style.UnderlineSpan::class.java).isNotEmpty())
            val foreground = host.text.getSpans(start, end, android.text.style.ForegroundColorSpan::class.java).single()
            assertEquals(gray, foreground.foregroundColor)
            for (surface in listOf(host.ink.paper, purple)) assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(gray, surface) >= 4.5)
        }
        assertTrue(nativeDrawCount(host, gray) > 20)
        assertTrue(nativeDrawCount(host, purple) > 80)
        assertEquals(source, repository.find(formal.cardId, formal.cardVersion)!!.markdown)
        screenshot("strike-dark-reading-2x")
    }

    @Test fun projectFormatStyleOnlyUpdatesRealRoutePixelsAndKeepsTheEditable() {
        val source = "邻段 **固定粗体**。\n\n待选格式文字。\n\n末段。"
        val (repository, formal) = repository(source)
        mount(repository, formal, darkTheme = false, fontScale = 1f); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val host = native()
        val bridge = onMain { checkNotNull(host.bridge) }
        onMain { bridge.hideIme() }
        composeRule.waitUntil(5_000) { onMain { host.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) != true } }
        val editable = onMain { host.text }
        val visible = onMain { host.text.toString() }
        val bold = onMain { host.text.getSpans(0, host.length(), android.text.style.StyleSpan::class.java).single() }
        val start = visible.indexOf("格式文字")
        val end = start + "格式文字".length
        val palette = com.unarchive.android.editor.native.ProjectFormatPalette
        val pink = palette.highlight(ProjectHighlight.PINK, darkPaper = false)
        val red = palette.color(ProjectForeground.RED, darkPaper = false)
        assertEquals(0, nativeDrawCount(host, pink)); screenshot("format-render-edit-before")
        // OEM TextView getters can return normalized endpoints even while the selection-change
        // callback delivers a reversed anchor/focus. Assert both surfaces separately.
        val activation = onMain {
            host.setSelection(end, start)
            val nativeRange = host.selectionStart to host.selectionEnd
            assertEquals(start, minOf(nativeRange.first, nativeRange.second))
            assertEquals(end, maxOf(nativeRange.first, nativeRange.second))
            val selection = bridge.session.selection
            assertEquals(end, selection.anchor); assertEquals(start, selection.focus)
            selection to nativeRange
        }
        fun pixels(color: Int): Int = nativeDrawCount(host, color)
        fun apply(value: DocumentFormatCommand) {
            val result = kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(10_000) { bridge.executeCommand(value) } }
            assertTrue(result.toString(), result is SessionResult.Applied)
            composeRule.waitForIdle()
            onMain {
                assertSame(editable, host.text)
                assertEquals(visible, host.text.toString())
                assertEquals("session selection after $value", activation.first.anchor, bridge.session.selection.anchor)
                assertEquals("session focus after $value", activation.first.focus, bridge.session.selection.focus)
                assertEquals("native selection after $value", activation.second.first, host.selectionStart)
                assertEquals("native focus after $value", activation.second.second, host.selectionEnd)
                assertSame(bold, host.text.getSpans(0, host.length(), android.text.style.StyleSpan::class.java).single())
                assertEquals(1, bridge.documentSetCount)
            }
        }
        apply(DocumentFormatCommand.ToggleUnderline)
        apply(DocumentFormatCommand.SetForeground(ProjectForeground.RED))
        apply(DocumentFormatCommand.SetHighlight(ProjectHighlight.PINK))
        onMain {
            assertEquals(1, host.text.getSpans(start, end, android.text.style.UnderlineSpan::class.java).size)
            assertEquals(start, host.text.getSpanStart(host.text.getSpans(start, end, android.text.style.ForegroundColorSpan::class.java).single()))
        }
        // A selected range has a system selection overlay. Confirm the underlying draw after deselecting.
        onMain { host.setSelection(end) }
        val painted = pixels(pink)
        val foregroundPainted = pixels(red)
        assertTrue("highlight must actually draw, pixels=$painted", painted > 80)
        assertTrue("foreground must actually draw, pixels=$foregroundPainted", foregroundPainted > 20)
        screenshot("format-render-edit-applied")
        composeRule.onNodeWithTag("markdown-note-undo").performClick()
        composeRule.waitUntil(5_000) { onMain { host.text.getSpans(start, end, android.text.style.BackgroundColorSpan::class.java).isEmpty() } }
        onMain { host.setSelection(end) }
        assertEquals(0, pixels(pink))
        composeRule.onNodeWithTag("markdown-note-redo").performClick()
        composeRule.waitUntil(5_000) { onMain { host.text.getSpans(start, end, android.text.style.BackgroundColorSpan::class.java).size == 1 } }
        composeRule.onNodeWithTag("markdown-note-done").performClick(); awaitReading()
        assertTrue(pixels(pink) > 80)
        assertTrue(repository.find(formal.cardId, formal.cardVersion)!!.markdown.contains(";u;fg=red;bg=pink"))
        screenshot("format-render-reading-saved")
        writeEvidence("format-render-style-refresh", JSONObject().put("sameEditable", true).put("activationAnchor", activation.first.anchor)
            .put("activationFocus", activation.first.focus).put("unchangedSiblingSpan", true).put("highlightDrawPixels", painted)
            .put("foregroundDrawPixels", foregroundPainted).put("undoRemovedPixels", true)
            .put("sameVisibleText", true).put("formalCommit", true))
    }

    @Test fun projectFormatParagraphsAndColorsRenderInDarkAtTwoTimesText() {
        val layoutTag = "<span data-unarchive-block=\"v1;align=right;indent=2\"></span>"
        val centered = "<span data-unarchive-block=\"v1;align=center\"></span>"
        val lead = "<span data-unarchive-block=\"v1;indent=2\"></span>"
        val inline = "<span data-unarchive-inline=\"v1;u;fg=white;bg=purple\">色彩</span>"
        val source = "${layoutTag}右侧\n续行\n\n${centered}居中\n\n${layoutTag}עברית\n\n- $lead$inline\n- 对照"
        val (repository, formal) = repository(source)
        mount(repository, formal, darkTheme = true, fontScale = 2f); awaitReading()
        val host = native()
        screenshot("format-render-reading-dark-2x")
        val positions = onMain {
            val layout = checkNotNull(host.layout)
            fun line(text: String) = layout.getLineForOffset(host.text.indexOf(text))
            val right = line("右侧"); val soft = line("续行"); val center = line("居中"); val rtl = line("עברית")
            assertTrue("right and soft line reach the physical right", layout.getLineRight(right) >= layout.width - 2 && layout.getLineRight(soft) >= layout.width - 2)
            assertEquals(layout.width / 2f, (layout.getLineLeft(center) + layout.getLineRight(center)) / 2f, 2f)
            assertEquals(-1, layout.getParagraphDirection(rtl))
            assertTrue("RTL text physically right, excluding its RTL leading margin", layout.getLineRight(rtl) > layout.width * .7f)
            val list = line("色彩"); val control = line("对照")
            val listLeft = layout.getPrimaryHorizontal(layout.getLineStart(list))
            val controlLeft = layout.getPrimaryHorizontal(layout.getLineStart(control))
            assertTrue("extra indentation leaves room for label: $listLeft vs $controlLeft, font=${host.textSize}",
                listLeft > controlLeft + host.textSize)
            val index = host.text.indexOf("色彩")
            val fg = host.text.getSpans(index, index + 2, android.text.style.ForegroundColorSpan::class.java).single().foregroundColor
            val bg = host.text.getSpans(index, index + 2, android.text.style.BackgroundColorSpan::class.java).single().backgroundColor
            assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(fg, bg) >= 4.5)
            assertEquals(0xFFFFFFFF.toInt(), fg)
            listOf(listLeft, controlLeft, host.textSize)
        }
        val bg = com.unarchive.android.editor.native.ProjectFormatPalette.highlight(ProjectHighlight.PURPLE, darkPaper = true)
        assertTrue(nativeDrawCount(host, bg) > 80)
        assertEquals(source, repository.find(formal.cardId, formal.cardVersion)!!.markdown)
        writeEvidence("format-render-paragraphs", JSONObject().put("fontScale", 2.0).put("dark", true)
            .put("rtlPhysicalRight", true).put("continuationAligned", true).put("listIndentLeft", positions[0])
            .put("controlListLeft", positions[1]).put("fontPx", positions[2]))
    }

    private fun nativeDrawCount(host: NativeDocumentEditText, color: Int): Int = onMain {
        val bitmap = Bitmap.createBitmap(host.width, host.height, Bitmap.Config.ARGB_8888)
        try {
            host.draw(android.graphics.Canvas(bitmap))
            val row = IntArray(bitmap.width)
            var matches = 0
            for (y in 0 until bitmap.height) {
                bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
                matches += row.count { it == color }
            }
            matches
        } finally { bitmap.recycle() }
    }

    @Test fun selectedBoldAndLinkAreRealSourceTransactionsAndUndoOneAtATime() {
        val source = "选择格式文字"
        val (repository, formal) = repository(source)
        mount(repository, formal); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val native = native()
        onMain { native.setSelection(0, 2) }
        composeRule.onNodeWithTag("markdown-note-bold").performClick()
        awaitSource(native, "**选择**格式文字")
        composeRule.onNodeWithTag("markdown-note-undo").performClick(); awaitSource(native, source)
        onMain { native.setSelection(0, 2) }
        composeRule.onNodeWithTag("markdown-note-insert").performClick()
        composeRule.onNodeWithText("链接").performClick()
        composeRule.onNodeWithText("网址").performTextInput("https://example.com/notes")
        composeRule.onNodeWithText("应用").performClick()
        awaitSource(native, "[选择](https://example.com/notes)格式文字")
        composeRule.onNodeWithTag("markdown-note-undo").performClick(); awaitSource(native, source)
        assertEquals(formal.markdownRevision, repository.find(formal.cardId, formal.cardVersion)?.markdownRevision)
    }

    @Test fun bareDomainFieldsRetainInputOnFailureThenInsertUndoAndSave() {
        val source = "开始选择文字"
        val (repository, formal) = repository(source)
        mount(repository, formal); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val native = native()
        fun openLinkAt(start: Int, end: Int) {
            onMain { native.setSelection(start, end) }
            composeRule.onNodeWithTag("markdown-note-insert").performClick()
            composeRule.onNodeWithText("链接").performClick()
        }
        openLinkAt(2, 4)
        val label = composeRule.onNodeWithTag("markdown-note-link-label")
        val url = composeRule.onNodeWithTag("markdown-note-link-url")
        label.performTextInput("百度")
        url.performTextInput("invalid address")
        composeRule.onNodeWithText("应用").performClick()
        composeRule.onNodeWithText("请输入有效网址，例如 https://example.com").assertIsDisplayed()
        label.assertTextContains("百度"); url.assertTextContains("invalid address")
        awaitSource(native, source)
        screenshot("u04-invalid-url")
        url.performTextReplacement("www.baidu.com")
        composeRule.onNodeWithText("将使用 https://www.baidu.com").assertIsDisplayed()
        screenshot("u04-normalized-url")
        composeRule.onNodeWithText("应用").performClick()
        awaitSource(native, "开始[百度](https://www.baidu.com)文字")
        composeRule.onNodeWithTag("markdown-note-undo").performClick(); awaitSource(native, source)
        openLinkAt(2, 2)
        label.performTextInput("百度")
        url.performTextInput("www.baidu.com")
        composeRule.onNodeWithText("应用").performClick()
        val expected = "开始[百度](https://www.baidu.com)选择文字"
        awaitSource(native, expected)
        composeRule.onNodeWithTag("markdown-note-done").performClick(); awaitReading()
        assertEquals(expected, repository.find(formal.cardId, formal.cardVersion)?.markdown)
    }

    @Test fun u01OrdinaryEditDragKeepsCaretAndSourceAndAllowsOffscreen() {
        resizeForIme()
        val source = (1..160).joinToString("\n\n") { "第${it}段　只用于检查浏览时的原光标和正文位置。" }
        val (repository, formal) = repository(source)
        mount(repository, formal); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val host = native()
        showKeyboard(host, 2)
        val samples = JSONArray()
        val violations = mutableListOf<String>()
        for (ime in listOf(true, false)) {
            if (!ime) {
                onMain { host.bridge!!.hideIme() }
                composeRule.waitUntil(5_000) { onMain { host.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == false } }
            }
            onMain { host.setSelection(2); host.scrollTo(0, 0) }
            composeRule.waitForIdle()
            val before = onMain { Triple(host.selectionStart, host.selectionEnd, host.scrollY) }
            val pos = onMain {
                val xy = IntArray(2).also(host::getLocationOnScreen)
                PointF(xy[0] + host.width * .65f, xy[1] + host.height * .75f) to
                    PointF(xy[0] + host.width * .65f, xy[1] + host.height * .25f)
            }
            assertTrue("Touch must begin above the keyboard", pos.first.y < onMain {
                val insets = host.rootWindowInsets
                val screenBottom = composeRule.activity.windowManager.currentWindowMetrics.bounds.bottom
                screenBottom - (insets?.getInsets(WindowInsets.Type.ime())?.bottom ?: 0)
            })
            gesture(pos.first, pos.second, 420)
            composeRule.waitForIdle()
            val after = onMain { Triple(host.selectionStart, host.selectionEnd, host.scrollY) }
            samples.put(JSONObject().put("ime", ime).put("before", before.toString()).put("after", after.toString()))
            if (before.first != after.first || before.second != after.second) violations.add("ime=$ime caret $before -> $after")
            if (after.third <= before.third || onMain { offsetVisible(host, 2) }) violations.add("ime=$ime did not scroll past caret")
            assertEquals(source, onMain { host.bridge!!.session.source })
        }
        val evidence = JSONObject().put("samples", samples).put("violations", JSONArray(violations))
        if (violations.isEmpty()) writeEvidence("u01-native-touch", evidence)
        else File(evidenceDirectory(), "u01-native-touch-failure.json").writeText(evidence.toString(2))
        assertTrue(violations.joinToString(), violations.isEmpty())
    }

    @Test fun deleteKeyProtocolRemovesWholeGraphemeThenUndoesOnce() {
        val source = "此处👩‍💻后面"
        val (repository, formal) = repository(source)
        mount(repository, formal); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val host = native()
        onMain {
            host.setSelection(source.indexOf("后"))
            val connection = checkNotNull(host.onCreateInputConnection(EditorInfo()))
            assertTrue(connection.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DEL)))
            connection.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DEL))
        }
        awaitSource(host, "此处后面")
        composeRule.onNodeWithTag("markdown-note-undo").performClick()
        awaitSource(host, source)
    }

    @Test fun u14BaiduDeleteProtocolDiagnosticDoesNotCountAsAcceptance() {
        assertEquals("com.baidu.input_oppo/.ImeService", Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD))
        assertEquals(1080, context.resources.displayMetrics.widthPixels)
        val source = "合成退格测试".repeat(160)
        val (repository, formal) = repository(source)
        mount(repository, formal); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val host = native()
        showKeyboard(host, 10)
        val events = JSONArray()
        val actions = JSONArray()
        onMain {
            host.onImeDeleteProtocol = { kind, first, second, flags, composing -> events.put(JSONObject()
                .put("atUptimeMs", SystemClock.uptimeMillis()).put("kind", kind).put("first", first)
                .put("second", second).put("flags", flags).put("composing", composing)) }
        }
        val key = PointF(975f, 2040f) // Previously observed PHQ110 full-pinyin surface.
        screenshot("u14-synthetic-baidu-keyboard")
        fun sample(name: String, durationMs: Long, count: Int = 1) {
            onMain { host.setSelection(host.length()) }
            val before = onMain { host.bridge!!.session.source.length }
            val start = SystemClock.uptimeMillis()
            var release = start
            repeat(count) { holdBaiduKey(key, durationMs) { release = it } }
            val atRelease = onMain { host.bridge!!.session.source.length }
            SystemClock.sleep(350) // Observe any queued work after release; diagnostic, not a behavior fix.
            val stable = onMain { host.bridge!!.session.source.length }
            actions.put(JSONObject().put("action", name).put("startWindowMs", start).put("releaseMs", release)
                .put("before", before).put("firstAfterIdle", atRelease).put("afterAdditional350Ms", stable))
        }
        try {
            sample("tap", 45); sample("rapid taps", 45, 6)
            sample("hold 1s", 1_000); sample("hold 3s", 3_000); sample("hold 8s", 8_000)
        } finally {
            onMain { host.onImeDeleteProtocol = null }
            File(evidenceDirectory(), "u14-baidu-delete-diagnostic.json").writeText(JSONObject()
                .put("actions", actions).put("events", events).put("acceptance", false)
                .put("scope", "Synthetic fixture; diagnostic only, no source/IME content logged").toString(2))
        }
        assertTrue("No delete protocol captured; verify real IME keyboard mapping", events.length() > 0)
    }

    private fun holdBaiduKey(point: PointF, durationMs: Long, releasing: (Long) -> Unit) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val down = SystemClock.uptimeMillis()
        fun inject(action: Int, now: Long) {
            val event = MotionEvent.obtain(down, now, action, point.x, point.y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(automation.injectInputEvent(event, false)) } finally { event.recycle() }
        }
        inject(MotionEvent.ACTION_DOWN, down)
        SystemClock.sleep((down + durationMs - SystemClock.uptimeMillis()).coerceAtLeast(0))
        val release = SystemClock.uptimeMillis()
        releasing(release)
        inject(MotionEvent.ACTION_UP, release)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    @Test fun ordinaryListMarkersKeepHeadingSizeAndTaskAndHeadingReplaceEachOther() {
        val source = "# 合成列表标题\n\n- ## 无序标题\n- 无序正文\n\n1. ## 有序标题\n2. 有序正文\n\n- [x] 任务正文"
        val (repository, formal) = repository(source)
        mount(repository, formal, fontScale = 1f); awaitReading()
        val host = native()
        fun margin(label: String): Int = onMain {
            val pos = host.text.indexOf(label)
            host.text.getSpans(pos, pos + 1, android.text.style.LeadingMarginSpan::class.java).single().getLeadingMargin(true)
        }
        for (label in listOf("无序", "有序")) {
            assertTrue(margin("${label}标题") > margin("${label}正文"))
        }
        screenshot("body-edge-list-heading-typography")
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        fun select(text: String) = onMain { host.setSelection(host.text.indexOf(text) + 1) }
        select("任务正文")
        val editable = onMain { host.text }
        val caret = onMain { host.selectionStart }
        val format = composeRule.onNodeWithTag("markdown-note-format")
        val task = composeRule.onNodeWithTag("markdown-note-task")
        val undo = composeRule.onNodeWithTag("markdown-note-undo")
        val redo = composeRule.onNodeWithTag("markdown-note-redo")
        format.performClick(); awaitFormatPanel(true)
        formatControl("heading-3").assertIsEnabled()
        screenshot("format-replacement-task-before")
        formatControl("heading-3").performClick()
        val asHeading = source.replace("- [x] 任务正文", "### 任务正文")
        awaitSource(host, asHeading)
        composeRule.waitUntil(4_000) {
            formatControl("heading-3").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Selected]
        }
        onMain { assertSame(editable, host.text); assertEquals(caret, host.selectionStart) }
        task.assertIsEnabled()
        screenshot("format-replacement-heading-after")
        undo.performClick(); awaitSource(host, source)
        redo.performClick(); awaitSource(host, asHeading)
        task.performClick()
        val asTask = source.replace("[x]", "[ ]")
        awaitSource(host, asTask)
        screenshot("format-replacement-task-after")
        undo.performClick(); awaitSource(host, asHeading)
        redo.performClick(); awaitSource(host, asTask)
        onMain { assertSame(editable, host.text); assertEquals(caret, host.selectionStart) }
        composeRule.onNodeWithTag("markdown-note-done").performClick(); awaitReading()
        assertEquals(asTask, repository.find(formal.cardId, formal.cardVersion)!!.markdown)
    }

    @Test fun dividerDockPlacesVisibleCaretOnNextLineAndImmediateTypingStaysBelowRule() {
        resizeForIme()
        val source = "# 分隔线位置\n\n前段内容\n\n后段内容"
        val (repository, formal) = repository(source)
        mount(repository, formal, fontScale = 1f); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val host = native()
        tapToStartWriting(onMain { host.text.indexOf("前段内容") + 4 })
        composeRule.onNodeWithTag("markdown-note-insert").performClick()
        composeRule.onNodeWithText("分隔线").performScrollTo().performClick()
        composeRule.waitUntil(5_000) { onMain { host.text.indexOf('\uFFFC') >= 0 } }
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithTag("markdown-note-insert-panel").fetchSemanticsNodes().isEmpty() }
        waitForFormatKeyboard(host, true)
        val caret = onMain {
            val rule = host.text.indexOf('\uFFFC')
            val next = host.selectionEnd
            assertEquals(rule + 2, next)
            assertEquals(host.layout.getLineForOffset(rule) + 1, host.layout.getLineForOffset(next))
            assertTrue("divider row must remain visible in this short note", offsetVisible(host, rule))
            assertTrue(offsetVisible(host, next)); assertTrue(host.isCursorVisible)
            next
        }
        screenshot("divider-next-line-caret")
        val inserted = onMain { host.bridge!!.session.source }
        commitAt(host, caret, "继续")
        val raw = inserted.indexOf("***") + 4
        awaitSource(host, inserted.replaceRange(raw, raw, "继续"))
    }

    @Test fun insertingTwoDividersAndTypingBetweenThemKeepsTheToolbarUsable() {
        val source = "# 合成分隔线\n\n起点"
        val (repository, formal) = repository(source)
        mount(repository, formal, fontScale = 1f); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val host = native()
        repeat(2) { index ->
            onMain { host.setSelection(host.text.indexOf("起点") + 2) }
            composeRule.onNodeWithTag("markdown-note-insert").performClick()
            composeRule.onNodeWithText("分隔线").performScrollTo().performClick()
            composeRule.waitUntil(5_000) { onMain { host.text.count { it == '\uFFFC' } == index + 1 } }
            composeRule.waitUntil(5_000) { composeRule.onAllNodesWithTag("markdown-note-insert-panel").fetchSemanticsNodes().isEmpty() }
        }
        val original = onMain { host.bridge!!.session.source }
        val at = onMain { host.text.lastIndexOf('\uFFFC') - 1 }
        commitAt(host, at, "分隔线之间")
        composeRule.waitUntil(5_000) { onMain { host.bridge!!.session.source.contains("分隔线之间") } }
        commitAt(host, at + "分隔线之间".length, "继续")
        val lastRule = original.lastIndexOf("***")
        assertTrue(lastRule > 0 && original[lastRule - 1] == '\n')
        val written = original.replaceRange(lastRule - 1, lastRule - 1, "分隔线之间继续")
        awaitSource(host, written)
        onMain {
            assertFalse(host.bridge!!.hasRejectedInput)
            assertEquals(2, host.text.count { it == '\uFFFC' })
            host.bridge!!.hideIme()
        }
        waitForFormatKeyboard(host, false)
        composeRule.onNodeWithTag("markdown-note-format").performClick(); awaitFormatPanel(true)
        formatControl("align-center").assertIsEnabled().performClick()
        composeRule.waitUntil(5_000) { onMain { host.bridge!!.session.source.contains("align=center") } }
        composeRule.onNodeWithTag("markdown-note-undo").performClick(); awaitSource(host, written)
        // Sample both physical rules with the full body viewport, not under the format Dock.
        composeRule.onNodeWithTag("markdown-note-format").performClick(); awaitFormatPanel(false)
        assertDividerPixels(host, 0xFF818181.toInt())
        screenshot("divider-edit-between")
        composeRule.onNodeWithTag("markdown-note-done").performClick(); awaitReading()
        assertEquals(written, repository.find(formal.cardId, formal.cardVersion)!!.markdown)
        assertDividerPixels(native(), 0xFF818181.toInt())
        screenshot("divider-read-between")
    }

    @Test fun legacyDashDividersAcceptInputAndFillNarrowDarkContentWidth() {
        val source = "# 合成暗色分隔线\n\n---\n\n---\n\n尾段"
        val (repository, formal) = repository(source)
        mount(repository, formal, darkTheme = true, fontScale = 2f, widthDp = 280); awaitReading()
        val host = native()
        assertDividerPixels(host, 0xFFA0A0A0.toInt())
        screenshot("divider-dark-legacy-before")
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val at = onMain { host.text.lastIndexOf('\uFFFC') - 1 }
        commitAt(host, at, "中间")
        awaitSource(host, source.replace("---\n\n---", "---\n中间\n***"))
        onMain { assertFalse(host.bridge!!.hasRejectedInput); host.bridge!!.hideIme() }
        waitForFormatKeyboard(host, false)
        assertDividerPixels(host, 0xFFA0A0A0.toInt())
        screenshot("divider-dark-legacy-after")
        composeRule.onNodeWithTag("markdown-note-undo").performClick(); awaitSource(host, source)
    }

    private fun assertDividerPixels(host: NativeDocumentEditText, expected: Int) = onMain {
        val layout = checkNotNull(host.layout)
        val editable = host.text
        val offsets = editable.indices.filter { editable[it] == '\uFFFC' }
        assertEquals(2, offsets.size)
        val bitmap = Bitmap.createBitmap(host.width, host.height, Bitmap.Config.ARGB_8888)
        try {
            host.draw(android.graphics.Canvas(bitmap))
            val left = host.totalPaddingLeft
            val right = left + layout.width
            for (offset in offsets) {
                val line = layout.getLineForOffset(offset)
                val rowStart = host.totalPaddingTop + layout.getLineTop(line) - host.scrollY
                val rowEnd = host.totalPaddingTop + layout.getLineBottom(line) - host.scrollY
                assertTrue("divider row must be visible in test: $rowStart..$rowEnd, height=${host.height}",
                    rowStart >= 0 && rowEnd <= host.height)
                val rows = (rowStart until rowEnd).filter { bitmap.getPixel((left + right) / 2, it) == expected }
                assertEquals("painted bar thickness", 2, rows.size)
                for (row in rows) {
                    assertTrue("full layout width of neutral gray", (left until right).all { bitmap.getPixel(it, row) == expected })
                    assertNotEquals("left padding must not be painted", expected, bitmap.getPixel(left - 1, row))
                    assertNotEquals("right padding must not be painted", expected, bitmap.getPixel(right, row))
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun liveTaskListReflowsWrappedBodyWithinBothEdges() = liveParagraphGeometry(1f, null)

    @Test fun liveParagraphMarginsReflowAtTwoTimesTextInNarrowBody() = liveParagraphGeometry(2f, 280)

    private fun liveParagraphGeometry(scale: Float, widthDp: Int?) {
        val paragraph = "中英文排版与行尾测试English and punctuation，右侧不能裁掉这一整行的文字。".repeat(4)
        val source = "# 合成测试标题\n\n前段。\n\n$paragraph\n\n后段。"
        val (repository, formal) = repository(source)
        mount(repository, formal, fontScale = scale, widthDp = widthDp); awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        tapToStartWriting()
        val host = native()
        val bridge = onMain { checkNotNull(host.bridge) }
        onMain { bridge.hideIme() }
        waitForFormatKeyboard(host, false)
        val editable = onMain { host.text }
        val before = onMain { host.text.toString() }
        val start = before.indexOf(paragraph)
        val end = start + paragraph.length
        onMain { host.setSelection(start + 1) }
        val evidence = JSONArray()
        val failures = mutableListOf<String>()
        fun capture(state: String) {
            composeRule.waitForIdle()
            InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(200, 4000)
            val sample = onMain {
                assertSame(editable, host.text)
                assertEquals(before, host.text.toString())
                val layout = checkNotNull(host.layout)
                val spans = host.text.getSpans(start, end, android.text.style.LeadingMarginSpan::class.java)
                val margin = spans.sumOf { it.getLeadingMargin(true) }
                val rows = JSONArray()
                val fresh = com.unarchive.android.editor.native.NativeDocumentSpans.preparedText(bridge.session.projection,
                    host.textSize, host.ink)
                val cold = android.text.DynamicLayout.Builder.obtain(fresh, host.paint, layout.width)
                    .setTextDirection(host.textDirectionHeuristic).setBreakStrategy(host.breakStrategy)
                    .setHyphenationFrequency(host.hyphenationFrequency).build()
                fun breaks(value: android.text.Layout) = (value.getLineForOffset(start)..value.getLineForOffset(end))
                    .map { value.getLineVisibleEnd(it) - start }
                if (breaks(cold) != breaks(layout)) failures += "$state live breaks=${breaks(layout)}, fresh=${breaks(cold)}"
                for (line in layout.getLineForOffset(start)..layout.getLineForOffset(end)) {
                    val left = layout.getLineLeft(line)
                    val right = layout.getLineRight(line)
                    val visibleEnd = layout.getLineVisibleEnd(line)
                    rows.put(JSONObject().put("start", layout.getLineStart(line) - start).put("end", visibleEnd - start)
                        .put("left", left.toDouble()).put("right", right.toDouble()))
                    if (left < -1 || right > layout.width + 1) failures += "$state line=$line [$left,$right] width=${layout.width} margin=$margin"
                }
                if (host.scrollX != 0) failures += "$state scrollX=${host.scrollX}"
                JSONObject().put("state", state).put("width", layout.width).put("scrollX", host.scrollX).put("margin", margin)
                    .put("lines", rows)
            }
            evidence.put(sample)
            screenshot("body-edge-${scale}x-$state")
        }
        fun apply(command: DocumentFormatCommand) {
            val result = kotlinx.coroutines.runBlocking { bridge.executeCommand(command) }
            assertTrue(result.toString(), result is SessionResult.Applied)
        }
        capture("before")
        apply(DocumentFormatCommand.SetList(DocumentListStyle.TASK))
        capture("task")
        apply(DocumentFormatCommand.ChangeIndent(true))
        capture("indent")
        apply(DocumentFormatCommand.SetAlignment(ProjectAlignment.CENTER))
        capture("center")
        apply(DocumentFormatCommand.SetAlignment(ProjectAlignment.RIGHT))
        capture("right")
        for (i in 0..3) {
            composeRule.onNodeWithTag("markdown-note-undo").performClick()
            composeRule.waitForIdle()
        }
        awaitSource(host, source)
        capture("undo")
        apply(DocumentFormatCommand.SetQuote)
        capture("quote")
        File(evidenceDirectory(), "body-edge-${scale}x.json").writeText(JSONObject().put("samples", evidence)
            .put("outOfBounds", JSONArray(failures)).toString(2))
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test fun u15CaptureStyledLineEndsAcrossModeAndKeyboardGeometry() = captureLineEnds(1f)
    @Test fun u15CaptureStyledLineEndsAtTwoTimesText() = captureLineEnds(2f)

    private fun captureLineEnds(scale: Float) {
        resizeForIme()
        val mixed = "中文排版句尾，English fjiW 字形收尾。"
        val source = "# 合成行尾诊断\n\n" + listOf(mixed.repeat(4), "**${mixed.repeat(4)}**", "*${mixed.repeat(4)}*",
            "> ${mixed.repeat(4)}", "- [${mixed.repeat(4)}](https://example.com)").joinToString("\n\n")
        val (repository, formal) = repository(source)
        mount(repository, formal, fontScale = scale); awaitReading()
        val host = native()
        val measurements = JSONArray()
        fun capture(state: String) {
            composeRule.waitForIdle()
            measurements.put(onMain {
                val layout = host.layout
                val visible = JSONArray()
                val first = layout.getLineForVertical(host.scrollY)
                val last = layout.getLineForVertical(host.scrollY + host.height - host.totalPaddingTop)
                for (line in first..last) {
                    val end = layout.getLineVisibleEnd(line)
                    if (layout.getLineStart(line) >= end) continue
                    val glyph = Character.codePointBefore(host.text, end)
                    val glyphStart = end - Character.charCount(glyph)
                    val styledPaint = android.text.TextPaint(host.paint)
                    host.text.getSpans(glyphStart, end, android.text.style.MetricAffectingSpan::class.java)
                        .forEach { it.updateMeasureState(styledPaint) }
                    val bounds = android.graphics.Rect()
                    styledPaint.getTextBounds(host.text.substring(glyphStart, end), 0, end - glyphStart, bounds)
                    visible.put(JSONObject().put("line", line).put("tail", glyph).put("x", layout.getPrimaryHorizontal(glyphStart))
                        .put("lineRight", layout.getLineRight(line)).put("glyphInkRightApprox", bounds.right)
                        .put("baseline", layout.getLineBaseline(line)))
                }
                JSONObject().put("state", state).put("width", host.width).put("layoutWidth", layout.width)
                    .put("padLeft", host.totalPaddingLeft).put("padRight", host.totalPaddingRight)
                    .put("scrollY", host.scrollY).put("textPx", host.paint.textSize).put("lines", visible)
            })
            InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(250, 4000)
            screenshot("u15-${scale}x-$state")
        }
        capture("reading")
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        showKeyboard(host, 2)
        capture("editing-ime")
        val editable = onMain { host.text }
        onMain { host.bridge!!.hideIme() }
        composeRule.waitUntil(5_000) { onMain { host.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == false } }
        capture("editing-no-ime")
        assertSame(editable, onMain { host.text })
        assertEquals(source, onMain { host.bridge!!.session.source })
        File(evidenceDirectory(), "u15-${scale}x-line-end-diagnostic.json").writeText(JSONObject().put("measurements", measurements)
            .put("scope", "Geometry and screen samples; isolated glyph ink is approximate for contextual shaping").toString(2))
    }

    private fun resizeForIme() = onMain {
        @Suppress("DEPRECATION")
        composeRule.activity.window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }

    @Test fun readingSideToolsCollapseRemainCollapsedAndExpandWithoutChangingBodyBounds() {
        val source = "# 合成侧栏检查\n\n## 可定位的合成章节\n\n" + (1..45).joinToString("\n\n") { "第${it}段　正文滚动不会被侧栏重新排版。" }
        val (repository, formal) = repository(source)
        mount(repository, formal); awaitReading()
        val host = native()
        fun verticalSwipe(up: Boolean, nearRight: Boolean = false) {
            val arrow = if (nearRight) composeRule.onNodeWithTag("markdown-note-tools-collapsed")
                .fetchSemanticsNode().boundsInRoot else null
            val body = composeRule.onNodeWithTag("markdown-note-body").fetchSemanticsNode().boundsInRoot
            val (bottom, top) = onMain {
                val point = IntArray(2).also(host::getLocationOnScreen)
                // Four dp outside the visible cap, at its exact height. This is
                // inside a default 48dp invisible expansion or the old tab width.
                val x = point[0] + (arrow?.let { it.left - body.left - 4f * host.resources.displayMetrics.density }
                    ?: (host.width * .55f))
                val y = point[1] + (arrow?.let { it.center.y - body.top } ?: (host.height * .72f))
                PointF(x, y) to PointF(x, point[1] + host.height * .34f)
            }
            if (up) gesture(bottom, top, 420) else gesture(top, bottom, 420)
        }
        fun geometry() = onMain { listOf(host.width, host.height, host.layout.width, host.layout.lineCount) }
        val before = geometry()
        composeRule.onNodeWithTag("markdown-note-find").assertIsDisplayed()
        composeRule.onNodeWithTag("markdown-note-outline").assertIsDisplayed()
        screenshot("u07-light-expanded")
        verticalSwipe(up = true)
        composeRule.onNodeWithTag("markdown-note-expand-tools").assertIsDisplayed()
        composeRule.onNodeWithTag("markdown-note-edit").assertDoesNotExist()
        composeRule.onNodeWithTag("markdown-note-outline").assertDoesNotExist()
        assertEquals(before, geometry())
        val at = onMain { host.scrollY }
        assertTrue(at > 0)
        // Start inside the former expanded width, but outside the visible arrow.
        verticalSwipe(up = true, nearRight = true)
        composeRule.onNodeWithTag("markdown-note-expand-tools").assertIsDisplayed()
        assertTrue(onMain { host.scrollY } > at)
        screenshot("u07-light-collapsed")
        verticalSwipe(up = false)
        composeRule.onNodeWithTag("markdown-note-edit").assertIsDisplayed()
        assertEquals(before, geometry())
        verticalSwipe(up = true)
        composeRule.onNodeWithTag("markdown-note-expand-tools").performClick()
        composeRule.onNodeWithTag("markdown-note-edit").assertIsDisplayed()
        composeRule.onNodeWithTag("markdown-note-outline").performClick()
        composeRule.onNodeWithText("可定位的合成章节").assertIsDisplayed()
        composeRule.onNodeWithText("关闭").performClick()
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        composeRule.onNodeWithTag("markdown-note-tools-expanded").assertDoesNotExist()
        composeRule.onNodeWithTag("markdown-note-expand-tools").assertDoesNotExist()
        composeRule.onNodeWithTag("markdown-note-outline").assertIsDisplayed()
        assertEquals(source, onMain { host.bridge!!.session.source })
    }

    @Test fun readingSideToolsAnimateBothWaysOnTheSameRightEdge() = exerciseSideToolsMotion(reduced = false)

    @Test fun reducedReadingSideToolsUseOnlyTheTwoEndpoints() = exerciseSideToolsMotion(reduced = true)

    @Test fun darkLargeTextSideToolsShowBothLegibleStates() = exerciseSideToolsMotion(reduced = false, dark = true, scale = 2f)

    private fun exerciseSideToolsMotion(reduced: Boolean, dark: Boolean = false, scale: Float = 1f) {
        val source = "# 合成侧标签对照\n\n" + ("阅读覆盖层不改变正文宽度或行数。\n\n".repeat(115))
        val (repository, formal) = repository(source)
        mount(repository, formal, fontScale = scale, motion = if (reduced)
            com.unarchive.android.ui.theme.MotionPolicy.Reduced else com.unarchive.android.ui.theme.MotionPolicy(),
            darkTheme = dark)
        awaitReading()
        val host = native()
        val editable = onMain { host.text }
        val body = composeRule.onNodeWithTag("markdown-note-body").fetchSemanticsNode().boundsInRoot
        val before = composeRule.onNodeWithTag("markdown-note-tools-expanded").fetchSemanticsNode().boundsInRoot
        val args = InstrumentationRegistry.getArguments()
        val suffix = if (reduced) "reduced" else if (dark) "dark-2x" else "light"
        val logStart = System.currentTimeMillis()
        fun bounds() = listOf("expanded", "collapsed").flatMap {
            composeRule.onAllNodesWithTag("markdown-note-tools-$it").fetchSemanticsNodes()
        }.single().boundsInRoot
        fun captureMotion(label: String, move: () -> Unit): List<androidx.compose.ui.geometry.Rect> {
            composeRule.mainClock.autoAdvance = false
            try {
                move()
                return List(17) { frame ->
                    composeRule.mainClock.advanceTimeByFrame()
                    composeRule.waitForIdle()
                    bounds().also {
                        if (suffix == "light" && args.getString("noteEditorReportRun") != null && frame in listOf(4, 7, 10, 16)) {
                            screenshot("d09-$label-frame-$frame")
                        }
                    }
                }
            } finally { composeRule.mainClock.autoAdvance = true }
        }
        val (low, high) = onMain {
            val origin = IntArray(2).also(host::getLocationOnScreen)
            val x = origin[0] + host.width * .48f
            PointF(x, origin[1] + host.height * .65f) to PointF(x, origin[1] + host.height * .39f)
        }
        screenshot("d09-$suffix-expanded")
        if (dark) {
            val labels = listOf("编辑", "大纲").map { label ->
                val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                val textNode = composeRule.onNodeWithText(label, useUnmergedTree = true)
                textNode.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val layout = layouts.single()
                val box = textNode.fetchSemanticsNode().boundsInRoot
                val glyphs = label.indices.map { layout.getBoundingBox(it) }
                val details = JSONObject().put("label", label).put("allocatedWidth", box.width)
                    .put("allocatedHeight", box.height).put("paragraphWidth", layout.multiParagraph.width)
                    .put("layoutResultWidth", layout.size.width).put("lineRight", layout.getLineRight(0))
                    .put("reportedWidthOverflow", layout.didOverflowWidth).put("glyphs", JSONArray(glyphs.map { it.toString() }))
                // The semantics layout can be rebuilt at the entire maximum
                // paragraph width, not the measured width of the text node.
                // Check the two actual glyph positions and visible line end.
                assertEquals(1, layout.lineCount)
                assertEquals(label.length, layout.getLineEnd(0, visibleEnd = true))
                assertFalse(layout.isLineEllipsized(0))
                assertTrue("2x glyphs must fit inside the drawn node: $details", glyphs.all {
                    it.width > 0 && it.left >= -1 && it.right <= box.width + 1 && it.top >= -1 && it.bottom <= box.height + 1
                })
                details
            }
            File(evidenceDirectory(), "d09-dark-2x-label-geometry.json").writeText(JSONArray(labels).toString(2))
        }
        val collapse = captureMotion("collapse") { gesture(low, high, 340, holdAtEndMs = 90) }
        composeRule.onNodeWithTag("markdown-note-expand-tools").assertIsDisplayed()
        val collapsed = bounds()
        screenshot("d09-$suffix-collapsed")
        val expand = captureMotion("expand") { gesture(high, low, 340, holdAtEndMs = 90) }
        composeRule.onNodeWithTag("markdown-note-edit").assertIsDisplayed()
        assertEquals(before.width, bounds().width, 1f)
        val report = JSONObject().put("expandedPx", before.width).put("collapsedPx", collapsed.width)
            .put("expandedHeightPx", before.height).put("collapsedHeightPx", collapsed.height)
            .put("rightPx", before.right).put("collapsePx", JSONArray(collapse.map { it.width }))
            .put("expandPx", JSONArray(expand.map { it.width }))
        File(evidenceDirectory(), "d09-$suffix-motion.json").writeText(report.toString(2))
        assertEquals(body, composeRule.onNodeWithTag("markdown-note-body").fetchSemanticsNode().boundsInRoot)
        assertSame(editable, onMain { host.text })
        assertEquals(source, onMain { host.bridge!!.session.source })
        assertTrue("Collapsed exposes a narrow segment, not a second full button", collapsed.width < before.width * .30f)
        assertEquals(before.height, collapsed.height, 1f)
        assertTrue((collapse + expand).all { kotlin.math.abs(it.right - before.right) <= 1f })
        fun intermediate(frames: List<androidx.compose.ui.geometry.Rect>) = frames.map { it.width }
            .filter { it > collapsed.width + 1 && it < before.width - 1 }.distinct()
        if (reduced) {
            assertTrue(intermediate(collapse).isEmpty() && intermediate(expand).isEmpty())
            assertEquals(collapsed.width, collapse.first().width, 1f)
            assertEquals(before.width, expand.first().width, 1f)
        } else {
            assertTrue("Expected real intermediate collapse widths: $report", intermediate(collapse).size >= 3)
            assertTrue("Expected real intermediate expansion widths: $report", intermediate(expand).size >= 3)
            assertTrue(collapse.zipWithNext().all { (a, b) -> a.width >= b.width })
            assertTrue(expand.zipWithNext().all { (a, b) -> a.width <= b.width })
        }
        fun events() = com.unarchive.android.log.AppLogger.entries.toList().filter {
            it.eventName == "reading_tools" && it.at >= logStart
        }
        composeRule.waitUntil(5_000) { events().count { it.stage == "settled_draw" } == 2 }
        val journeys = events().groupBy { it.operationId }
        assertEquals(2, journeys.size)
        assertEquals(setOf("body_up", "body_down"), journeys.values.map { it.first().msg }.toSet())
        journeys.values.forEach {
            assertEquals(listOf("requested", "feedback_draw", "settled_draw"), it.map { event -> event.stage })
            assertEquals(if (it.first().msg == "body_up") "collapsed" else "expanded", it.first().result)
        }
        File(evidenceDirectory(), "d09-$suffix-diagnostics.json").writeText(JSONArray(events().map { it.toJson() }).toString(2))
        if (!dark && !reduced) {
            // Reverse the target before the first collapse can finish. Start the
            // new tween at the actual displayed width, not either endpoint.
            val settleCount = events().count { it.stage == "settled_draw" }
            val reversal = composeRule.mainClock.run {
                autoAdvance = false
                try {
                    gesture(low, high, 280, holdAtEndMs = 90)
                    repeat(5) { advanceTimeByFrame(); composeRule.waitForIdle() }
                    val inFlight = bounds().width
                    assertTrue(inFlight in (collapsed.width + 2)..(before.width - 2))
                    gesture(high, low, 280, holdAtEndMs = 90)
                    List(17) { advanceTimeByFrame(); composeRule.waitForIdle(); bounds().width }.also { widths ->
                        assertTrue("Reversal should continue from the drawn width, not snap: $inFlight to $widths",
                            kotlin.math.abs(widths.first() - inFlight) < (before.width - collapsed.width) * .25f)
                        assertTrue(widths.last() >= before.width - 1 && widths.zipWithNext().all { (a, b) -> a <= b + 1 })
                    }
                } finally { autoAdvance = true }
            }
            composeRule.waitUntil(5_000) { events().count { it.stage == "settled_draw" } == settleCount + 1 }
            assertEquals("superseded", events().single { it.stage == "cancelled" }.result)
            File(evidenceDirectory(), "d09-reversal.json").writeText(JSONObject()
                .put("expandAfterInterruptionPx", JSONArray(reversal)).put("events", JSONArray(events().map { it.toJson() })).toString(2))
        }
    }

    @Test fun sourceAuthorAndTimestampFollowOnlyFormalSave() {
        val source = "# 合成正式版本\n\n段落内容。"
        val clock = AtomicLong(1_000L)
        val (repository, formal) = repository(source, nowEpochMs = clock::get)
        mount(repository, formal); awaitReading()
        val host = native()
        fun metadata(note: NoteContent) = "合成测试作者 · " + java.text.DateFormat.getDateTimeInstance(
            java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(note.updatedAtEpochMs))
        composeRule.waitUntil(5_000) { onMain { host.text.contains(metadata(formal)) } }
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        assertFalse(onMain { host.text.contains("合成测试作者") })
        onMain { host.append("新") }
        awaitSource(host, source + "新")
        assertEquals(formal.updatedAtEpochMs, repository.find(formal.cardId, formal.cardVersion)?.updatedAtEpochMs)
        clock.addAndGet(86_400_000L)
        composeRule.onNodeWithTag("markdown-note-done").performClick(); awaitReading()
        val committed = checkNotNull(repository.find(formal.cardId, formal.cardVersion))
        assertTrue(committed.updatedAtEpochMs > formal.updatedAtEpochMs)
        composeRule.waitUntil(5_000) { onMain { host.text.contains(metadata(committed)) } }
        assertFalse(onMain { host.text.contains(metadata(formal)) })
    }

    @Test fun chineseInputConnectionCompositionStaysTransientUntilCommit() {
        val (repository, formal) = repository("中文协议：")
        mount(repository, formal)
        awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick()
        awaitEditing()
        val native = native()
        val connection = onMain {
            native.setSelection(native.length())
            checkNotNull(native.onCreateInputConnection(EditorInfo()))
        }
        onMain { assertTrue(connection.setComposingText("zhong", 1)) }
        composeRule.waitForIdle()
        assertEquals(formal.markdown, onMain { native.bridge!!.session.captureSnapshot().source })
        onMain { assertTrue(connection.setComposingText("中文", 1)); assertTrue(connection.finishComposingText()) }
        awaitSource(native, "中文协议：中文")
        composeRule.onNodeWithTag("markdown-note-done").performClick()
        awaitReading()
        assertEquals("中文协议：中文", repository.find(formal.cardId, formal.cardVersion)?.markdown)
        writeEvidence("r1-ime-protocol", JSONObject().put("compositionTransient", true)
            .put("scope", "production host InputConnection protocol; vendor candidate touches require a separate test"))
    }

    @Test fun longProductionRouteKeepsHeadMiddleTailEditableAndRecordsDebugBaseline() {
        val source = longFixture()
        assertTrue(source.codePointCount(0, source.length) >= 110_000)
        val (repository, formal) = repository(source)
        val openedAt = SystemClock.elapsedRealtime()
        mount(repository, formal)
        awaitReading(30_000)
        val readableMs = SystemClock.elapsedRealtime() - openedAt
        val native = native()
        val editable = onMain { native.text }
        assertTrue(onMain { native.text.endsWith("长文最后一行END") })
        val editStart = SystemClock.elapsedRealtime()
        composeRule.onNodeWithTag("markdown-note-edit").performClick()
        awaitEditing()
        val switchMs = SystemClock.elapsedRealtime() - editStart
        val fullParsesBefore = onMain { native.bridge!!.session.diagnostics.fullParses }
        val samples = JSONArray()
        for (name in listOf("head", "middle", "tail")) {
            val offset = onMain { when (name) {
                "head" -> 0
                "middle" -> native.text.indexOf('\n', native.length() / 2) + 1
                else -> native.length()
            } }
            val drawnVersion = AtomicLong(-1)
            onMain { native.bridge!!.onDraw = { version, _ -> drawnVersion.set(version) } }
            val previousVersion = onMain { native.bridge!!.session.version }
            val at = SystemClock.elapsedRealtime()
            commitAt(native, offset, "中")
            composeRule.waitUntil(15_000) { onMain { native.bridge!!.session.version > previousVersion } }
            val acceptedMs = SystemClock.elapsedRealtime() - at
            onMain { native.postInvalidateOnAnimation() }
            composeRule.waitUntil(15_000) { drawnVersion.get() > previousVersion }
            samples.put(JSONObject().put("position", name).put("inputToAcceptedMs", acceptedMs)
                .put("inputToObservedDrawMs", SystemClock.elapsedRealtime() - at))
        }
        assertEquals(fullParsesBefore, onMain { native.bridge!!.session.diagnostics.fullParses })
        assertSame(editable, onMain { native.text })
        assertTrue(onMain { native.text.endsWith("长文最后一行END中") })
        composeRule.onNodeWithTag("markdown-note-done").performClick()
        awaitReading(30_000)
        val saved = checkNotNull(repository.find(formal.cardId, formal.cardVersion))
        assertTrue(saved.markdown.endsWith("长文最后一行END中"))
        assertSame(editable, onMain { native.text })
        writeEvidence("r1-long-debug-baseline", JSONObject().put("sourceCodePoints", source.codePointCount(0, source.length))
            .put("routeMountToReadableMs", readableMs).put("readingToEditingMs", switchMs).put("samples", samples)
            .put("sameEditable", true).put("normalInputFullParses", 0).put("pssKbAfterSave", Debug.getPss())
            .put("scope", "Debug production Route synthetic baseline; not Release/R8 or physical keyboard latency"))
    }

    @Test fun realLongPressAndHandleDragCrossParagraphsAndAutoScrollBeforeCutUndo() {
        val source = buildString {
            append("English selection begins here. 中文选区验证。\n\n")
            repeat(240) { append("段落 $it 连续选择不会拆开宿主，向下拖动可越过最初视口。\n\n") }
            append("真实拖柄末尾END")
        }
        val (repository, formal) = repository(source)
        mount(repository, formal)
        awaitReading()
        composeRule.onNodeWithTag("markdown-note-edit").performClick()
        awaitEditing()
        val native = native()
        val editable = onMain { native.text }
        val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
        val previousClip = onMain { clipboard.primaryClip }
        try {
            showKeyboard(native, source.indexOf("English") + 2)
            val word = pointAt(native, source.indexOf("English") + 3)
            gesture(word, word, ViewConfiguration.getLongPressTimeout() + 250L)
            composeRule.waitUntil(5_000) { onMain { native.selectionEnd > native.selectionStart } }
            SystemClock.sleep(350)
            val initialStart = onMain { native.selectionStart }
            val initialEnd = onMain { native.selectionEnd }
            assertTrue(source.substring(initialStart, initialEnd).contains("English"))
            screenshot("r1-handles-01-longpress")
            gesture(endHandlePoint(native), pointAt(native, source.indexOf("段落 3") + 3), 750)
            composeRule.waitUntil(5_000) { onMain { native.selectionEnd > initialEnd } }
            assertEquals(initialStart, onMain { native.selectionStart })
            assertTrue(source.substring(initialStart, onMain { native.selectionEnd }).contains('\n'))
            screenshot("r1-handles-02-cross-paragraph")
            val oldScroll = onMain { native.scrollY }
            val viewportEnd = onMain {
                native.layout.getLineEnd(native.layout.getLineForVertical(native.scrollY + native.height - native.totalPaddingBottom - 1))
            }
            val bounds = onMain { Rect().also { native.getGlobalVisibleRect(it) } }
            val edge = PointF(bounds.centerX().toFloat(), bounds.bottom + onMain { native.lineHeight }.toFloat() * 2)
            gesture(endHandlePoint(native), edge, 650, holdAtEndMs = 1_600)
            composeRule.waitUntil(7_000) { onMain { native.scrollY > oldScroll && native.selectionEnd > viewportEnd } }
            val selectionStart = onMain { native.selectionStart }
            val selectionEnd = onMain { native.selectionEnd }
            assertEquals(initialStart, selectionStart)
            assertEquals(source, onMain { native.bridge!!.session.captureSnapshot().source })
            screenshot("r1-handles-03-auto-scroll")
            // No setSelection constructs this range. Only the long press and real handle touch events do.
            val selected = source.substring(selectionStart, selectionEnd)
            onMain { assertTrue(native.onTextContextMenuItem(android.R.id.cut)) }
            awaitSource(native, source.removeRange(selectionStart, selectionEnd))
            assertEquals(selected, onMain { clipboard.primaryClip!!.getItemAt(0).coerceToText(context).toString() })
            composeRule.onNodeWithTag("markdown-note-undo").performClick()
            awaitSource(native, source)
            assertEquals(selectionStart, onMain { native.selectionStart })
            assertEquals(selectionEnd, onMain { native.selectionEnd })
            assertSame(editable, onMain { native.text })
            writeEvidence("r1-real-handles", JSONObject().put("selectionSetProgrammatically", false)
                .put("crossedParagraphs", true).put("autoScrolled", true).put("selectedUtf16Units", selected.length)
                .put("exactCutUndoAndSelection", true).put("sameEditable", true))
        } finally {
            onMain { if (previousClip != null) clipboard.setPrimaryClip(previousClip) else clipboard.clearPrimaryClip() }
        }
    }

    @Test fun nativeEditingPerformanceOnRealBaiduKeysAndToolbar() {
        assumeTrue("Opt-in PHQ110 input and format benchmark", InstrumentationRegistry.getArguments().getString("nativeEditBenchmark") == "true")
        assertEquals("PHQ110", Build.MODEL)
        assertEquals("com.baidu.input_oppo/.ImeService", Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD))
        assertEquals(1080, context.resources.displayMetrics.widthPixels)
        resizeForIme()
        val source = buildString {
            append("# Synthetic benchmark\n\nOpening probe\n\n\n")
            repeat(120) { append("## Section $it\n\n**Bold**、*italic*、~~strike~~ and [link](https://example.org), sample $it.\n\n") }
            append("Middle probe\n\n")
            repeat(85) { append("- [${if (it == 84) "x" else " "}] Task $it\n") }
            append("- [ ] ")
        }
        val (repository, formal) = repository(source)
        mount(repository, formal, fontScale = 1f, darkTheme = false); awaitReading(30_000)
        composeRule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val host = native()
        val bridge = onMain { host.bridge!! }
        val editable = onMain { host.text }
        tapToStartWriting(onMain { host.text.indexOf("Opening probe") + "Opening probe".length })
        val rows = JSONArray()
        var expected = source
        fun moveTo(offset: Int) {
            val at = onMain { bridge.session.projection.projectedOffset(offset) }
            onMain { bridge.revealSourceOffset(offset) }
            composeRule.waitUntil(5_000) { onMain { host.selectionEnd == at && offsetVisible(host, at) } }
        }
        fun timed(label: String, draws: () -> Boolean, action: ((Long) -> Unit) -> Unit) {
            val firstPaint = AtomicLong(0)
            val acceptedPaint = AtomicLong(0)
            val version = onMain { bridge.session.version }
            val oldCallback = onMain {
                val prior = bridge.onDraw
                bridge.onDraw = { v, g ->
                    prior?.invoke(v, g)
                    if (draws()) {
                        val now = SystemClock.uptimeMillis()
                        firstPaint.compareAndSet(0, now)
                        if (v > version) acceptedPaint.compareAndSet(0, now)
                    }
                }
                prior
            }
            var started = 0L
            try {
                action { started = it }
                awaitSource(host, expected)
                composeRule.waitUntil(8_000) { firstPaint.get() > 0 && acceptedPaint.get() > 0 }
                rows.put(JSONObject().put("step", label).put("firstDrawMs", firstPaint.get() - started)
                    .put("acceptedDrawMs", acceptedPaint.get() - started))
                assertSame(editable, onMain { host.text })
            } finally { onMain { bridge.onDraw = oldCallback } }
        }
        fun tool(tag: String, callback: (Long) -> Unit) {
            val click = composeRule.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
            onMain { callback(SystemClock.uptimeMillis()); click() }
        }
        try {
            withBaiduPinyinKeys { tap ->
                for (label in listOf("Opening probe", "Middle probe", "Task 84")) {
                    val raw = expected.indexOf(label) + label.length
                    moveTo(raw)
                    val at = onMain { host.selectionEnd }
                    tap(746f, 2030f); tap(797f, 1720f)
                    expected = expected.replaceRange(raw, raw, "你")
                    timed("type:$label", { host.text.getOrNull(at) == '你' && host.selectionEnd == at + 1 }) { begin ->
                        val key = PointF(80f, 1580f); gesture(key, key, 45, onUp = begin)
                    }
                    expected = expected.removeRange(raw, raw + 1)
                    timed("delete:$label", { host.text.getOrNull(at) != '你' && host.selectionEnd == at }) { begin ->
                        val key = PointF(975f, 2040f); gesture(key, key, 45, onUp = begin)
                    }
                }
                moveTo(expected.length)
                val caret = onMain { host.selectionEnd }
                tap(746f, 2030f); tap(797f, 1720f)
                expected += "你"
                timed("type:blank-task", { host.text.getOrNull(caret) == '你' && host.selectionEnd == caret + 1 }) { begin ->
                    val key = PointF(80f, 1580f); gesture(key, key, 45, onUp = begin)
                }
                expected += "\n- [ ] "
                timed("enter:task", {
                    host.selectionEnd == caret + 2 && host.text.getOrNull(caret + 1) == '\n' &&
                        host.text.getSpans(caret + 2, caret + 3, com.unarchive.android.editor.native.NativeTaskMargin::class.java)
                            .any { host.text.getSpanStart(it) == caret + 2 && !it.checked }
                }) { begin -> val key = PointF(975f, 2190f); gesture(key, key, 45, onUp = begin) }
            }
            val blank = expected.indexOf("Opening probe") + "Opening probe".length + 2
            moveTo(blank)
            val blankAt = onMain { host.selectionEnd }
            expected = expected.replaceRange(blank, blank, "- [ ] ")
            timed("format:blank-task", { host.text.getSpans(blankAt, blankAt + 1, com.unarchive.android.editor.native.NativeTaskMargin::class.java)
                .any { host.text.getSpanStart(it) == blankAt } }) { begin -> tool("markdown-note-task", begin) }
            val heading = expected.indexOf("Middle probe")
            moveTo(heading)
            val at = onMain { host.selectionEnd }
            composeRule.onNodeWithTag("markdown-note-format").performClick(); awaitFormatPanel(true)
            expected = expected.replaceRange(heading, heading, "### ")
            fun sizeSpan() = host.text.getSpans(at, at + 1, android.text.style.RelativeSizeSpan::class.java).isNotEmpty()
            timed("format:body-to-heading", { sizeSpan() }) { begin -> tool("markdown-note-format-heading-3", begin) }
            expected = expected.removeRange(heading, heading + 4)
            timed("format:heading-to-body", { !sizeSpan() }) { begin -> tool("markdown-note-format-heading-0", begin) }
            assertEquals(source, repository.find(formal.cardId, formal.cardVersion)?.markdown)
            val args = InstrumentationRegistry.getArguments()
            for ((key, column) in listOf("nativeEditMaxFirstDrawMs" to "firstDrawMs", "nativeEditMaxAcceptedDrawMs" to "acceptedDrawMs")) {
                val budget = args.getString(key)?.toLong() ?: continue
                val slowest = (0 until rows.length()).map(rows::getJSONObject).maxBy { it.getLong(column) }
                assertTrue("${slowest.getString("step")} $column: ${slowest.getLong(column)} ms exceeds $budget ms",
                    slowest.getLong(column) <= budget)
            }
        } finally {
            writeEvidence("native-edit-performance", JSONObject().put("samples", rows)
                .put("scope", "Baidu physical key ACTION_UP / toolbar semantics action to native correct and accepted draw"))
        }
    }

    @Test fun baiduLineEndEnterDrawsNewCaretInLongStyledNote() {
        assumeTrue("Opt-in physical keyboard benchmark", InstrumentationRegistry.getArguments().getString("imeEnterBenchmark") == "true")
        assertEquals("PHQ110", Build.MODEL)
        assertEquals("com.baidu.input_oppo/.ImeService", Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD))
        assertEquals(1080, context.resources.displayMetrics.widthPixels)
        assertEquals(2412, onMain { composeRule.activity.windowManager.currentWindowMetrics.bounds.height() })
        resizeForIme()
        val source = buildString {
            append("# 合成回车验收\n\n首部正文尾\n\n")
            repeat(160) { i ->
                if (i == 80) append("中部正文尾\n\n")
                append("## 样本$i\n\n**粗体**、*斜体*、~~删除~~和[链接](https://example.org)，用于合成回车验收。\n\n")
            }
            append("末部正文尾")
        }
        val (repository, formal) = repository(source)
        mount(repository, formal)
        awaitReading(30_000)
        composeRule.onNodeWithTag("markdown-note-edit").performClick()
        awaitEditing()
        val host = native()
        val bridge = onMain { host.bridge!! }
        val editable = onMain { host.text }
        val rows = org.json.JSONArray()
        var expected = source
        showKeyboard(host, onMain { editable.indexOf("首部正文尾") + "首部正文尾".length })
        screenshot("enter-baidu-keyboard")
        try {
            for (label in listOf("首部正文尾", "中部正文尾", "末部正文尾")) repeat(2) { pass ->
                val atSource = expected.indexOf(label) + label.length + pass
                val at = onMain { bridge.session.projection.projectedOffset(atSource) }
                onMain { bridge.revealSourceOffset(atSource) }
                composeRule.waitUntil(5_000) { onMain { host.selectionEnd == at && offsetVisible(host, at) } }
                val version = onMain { bridge.session.version }
                val firstDraw = java.util.concurrent.atomic.AtomicLong(0)
                val prior = onMain {
                    val callback = bridge.onDraw
                    bridge.onDraw = { accepted, generation ->
                        callback?.invoke(accepted, generation)
                        val layout = host.layout
                        if (accepted == version + 1 && host.selectionEnd == at + 1 && host.text[at] == '\n' &&
                            layout.getLineForOffset(at + 1) > layout.getLineForOffset(at) && offsetVisible(host, at + 1)) {
                            firstDraw.compareAndSet(0, SystemClock.uptimeMillis())
                        }
                    }
                    callback
                }
                try {
                    var up = 0L
                    gesture(PointF(975f, 2190f), PointF(975f, 2190f), 45, onUp = { up = it })
                    expected = expected.replaceRange(atSource, atSource, "\n")
                    awaitSource(host, expected)
                    composeRule.waitUntil(8_000) { firstDraw.get() > 0 }
                    val elapsed = firstDraw.get() - up
                    rows.put(JSONObject().put("location", label.take(1)).put("pass", pass).put("upMs", up)
                        .put("firstDrawMs", firstDraw.get()).put("upToDrawMs", elapsed))
                    assertSame(editable, onMain { host.text })
                    assertEquals(at + 1, onMain { host.selectionEnd })
                } finally { onMain { bridge.onDraw = prior } }
            }
            screenshot("enter-baidu-new-row")
            InstrumentationRegistry.getArguments().getString("imeEnterMaxFirstDrawMs")?.toLong()?.let { budget ->
                val worst = (0 until rows.length()).maxOf { rows.getJSONObject(it).getLong("upToDrawMs") }
                assertTrue("Real keyboard Enter worst sample $worst ms exceeds $budget ms", worst <= budget)
            }
        } finally {
            writeEvidence("ime-enter-first-draw", JSONObject().put("samples", rows)
                .put("scope", "PHQ110 physical Baidu Enter touch, ACTION_UP to first correct native draw"))
        }
    }

    @Test fun baiduRealTouchCandidatesAtLongDocumentHeadMiddleTailPreserveExactSource() {
        assertEquals("Bounded observed touch map requires PHQ110", "PHQ110", Build.MODEL)
        assertEquals("Bounded observed touch map requires Baidu full-pinyin QWERTY", "com.baidu.input_oppo/.ImeService",
            Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD))
        assertEquals(1080, context.resources.displayMetrics.widthPixels)
        assertEquals(2412, onMain { composeRule.activity.windowManager.currentWindowMetrics.bounds.height() })
        resizeForIme()
        val source = longFixture()
        val (repository, formal) = repository(source)
        mount(repository, formal)
        awaitReading(30_000)
        composeRule.onNodeWithTag("markdown-note-edit").performClick()
        awaitEditing()
        val native = native()
        val editable = onMain { native.text }
        showKeyboard(native, source.indexOf("第0段"))
        screenshot("r1-vendor-initial-keyboard")
        if (InstrumentationRegistry.getArguments().getString("baiduSwitchKnownEnglish") == "true") {
            // Only opt in after the physical English QWERTY layout is verified.
            gesture(PointF(831f, 2190f), PointF(831f, 2190f), 45)
            screenshot("r1-vendor-chinese-layout")
        }
        var expected = source
        var commits = 0
        val samples = JSONArray()
        fun typeCandidate(pinyin: String, chinese: String, location: String) {
            val caret = onMain { native.selectionEnd }
            assertEquals(caret, onMain { native.selectionStart })
            val sourceAt = onMain { native.bridge!!.sourceSelection().focus }
            pinyin.forEach(::tapBaiduKey)
            SystemClock.sleep(100)
            val accepted = onMain { native.bridge!!.session.captureSnapshot().source }
            if (expected != accepted) {
                screenshot("r1-vendor-preedit-failure")
                val changedAt = expected.zip(accepted).indexOfFirst { it.first != it.second }
                File(evidenceDirectory(), "r1-vendor-preedit-failure.json").writeText(JSONObject()
                    .put("location", location).put("priorCommits", commits).put("firstDifference", changedAt)
                    .put("sourceUtf16Delta", accepted.length - expected.length).toString(2))
            }
            assertTrue("Vendor preedit must not reach source", expected == accepted)
            val before = SystemClock.elapsedRealtime()
            gesture(PointF(100f, 1580f), PointF(100f, 1580f), 45)
            expected = expected.replaceRange(sourceAt, sourceAt, chinese)
            awaitSource(native, expected)
            assertTrue("Native text must match the source after every candidate", expected == onMain { native.text.toString() })
            assertEquals(caret + chinese.length, onMain { native.selectionEnd })
            commits++
            samples.put(JSONObject().put("position", location).put("touchCandidateToAcceptedMs", SystemClock.elapsedRealtime() - before))
        }
        for (location in listOf("head", "middle", "tail")) {
            val marker = when (location) { "head" -> "第0段"; "middle" -> "第1430段"; else -> "长文最后一行END" }
            val at = onMain { native.text.indexOf(marker) }
            assertTrue(at >= 0)
            // Initial caret placement only. All pinyin, candidate, backspace and Enter input uses real touches.
            onMain { native.bridge!!.revealSourceOffset(at) }
            composeRule.waitUntil(5_000) { onMain { native.selectionEnd == at && offsetVisible(native, at) } }
            repeat(8) { index ->
                if (index % 2 == 0) typeCandidate("nihao", "你好", location)
                else typeCandidate("zhongwen", "中文", location)
            }
            screenshot("r1-vendor-$location-committed")
        }
        repeat(2) {
            val at = onMain { native.bridge!!.sourceSelection().focus }
            gesture(PointF(975f, 2040f), PointF(975f, 2040f), 45)
            expected = expected.removeRange(at - 1, at)
            awaitSource(native, expected)
        }
        val enterAt = onMain { native.bridge!!.sourceSelection().focus }
        gesture(PointF(975f, 2190f), PointF(975f, 2190f), 45)
        expected = expected.replaceRange(enterAt, enterAt, "\n")
        awaitSource(native, expected)
        typeCandidate("nihao", "你好", "tail-after-enter")
        assertSame(editable, onMain { native.text })
        composeRule.onNodeWithTag("markdown-note-done").performClick()
        awaitReading(30_000)
        assertTrue("The exact vendor-written source must be formally committed", expected == repository.find(formal.cardId, formal.cardVersion)?.markdown)
        writeEvidence("r1-vendor-long", JSONObject().put("touchCandidateCommits", commits).put("backspaceEdits", 2)
            .put("enterEdits", 1).put("sourceExactAfterEveryCommit", true).put("sameEditable", true).put("samples", samples)
            .put("scope", "PHQ110 Baidu observed full-pinyin touch map; no text injection; not sustained human writing acceptance"))
    }

    private fun mount(repository: FileNoteContentRepository, formal: NoteContent, onBack: () -> Unit = {},
        onFormalCommitted: (NoteContent) -> Unit = {}, fontScale: Float? = null,
        motion: com.unarchive.android.ui.theme.MotionPolicy? = null, darkTheme: Boolean? = null,
        fixtureClipboard: androidx.compose.ui.platform.ClipboardManager? = null, widthDp: Int? = null, appInsets: Boolean = false) {
        composeRule.setContent {
            val density = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
                androidx.compose.ui.unit.Density(density.density, fontScale ?: density.fontScale)) {
                UnarchiveTheme(darkTheme = darkTheme ?: androidx.compose.foundation.isSystemInDarkTheme(),
                    motionPolicy = motion ?: com.unarchive.android.ui.theme.rememberSystemMotionPolicy()) {
                    val clipboard = fixtureClipboard ?: LocalClipboardManager.current
                    CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                        val route: @androidx.compose.runtime.Composable () -> Unit = {
                            MarkdownNoteRoute(formal.cardId, formal.cardVersion, repository, onBack, onFormalCommitted)
                        }
                        when {
                            // Mirror the app's navigation shell for the edge-to-edge IME test.
                            appInsets -> Box(Modifier.fillMaxSize().windowInsetsPadding(ComposeInsets.safeDrawing).imePadding()) { route() }
                            widthDp != null -> Box(Modifier.width(widthDp.dp)) { route() }
                            else -> route()
                        }
                    }
                }
            }
        }
    }

    private fun awaitReading(timeout: Long = 8_000) {
        composeRule.waitUntil(timeout) { composeRule.onAllNodesWithTag("markdown-note-edit").fetchSemanticsNodes().isNotEmpty() }
    }
    private fun openSourceFromMore() {
        composeRule.onNodeWithTag("markdown-note-edit-more").performClick()
        composeRule.onNodeWithText("全文源码").performScrollTo().performClick()
        composeRule.onNodeWithTag("markdown-note-source-panel").assertIsDisplayed()
    }
    private fun sourcePanelView() = androidx.test.espresso.Espresso.onView(org.hamcrest.Matchers.allOf(
        androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom(android.widget.EditText::class.java),
        org.hamcrest.Matchers.not(androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom(NativeDocumentEditText::class.java)),
    ))
    private fun replaceSourcePanel(text: String) {
        sourcePanelView().perform(androidx.test.espresso.action.ViewActions.replaceText(text))
        composeRule.waitForIdle()
    }
    private fun awaitEditing() {
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithTag("markdown-note-done").fetchSemanticsNodes().isNotEmpty() }
    }
    private fun native(): NativeDocumentEditText = onMain {
        descendants(composeRule.activity.window.decorView).filterIsInstance<NativeDocumentEditText>().single()
    }
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
    private fun <T> onMain(action: () -> T): T = composeRule.runOnIdle(action)
    private fun commitAt(native: NativeDocumentEditText, offset: Int, value: String) = onMain {
        native.setSelection(offset)
        native.requestFocus()
        assertTrue(checkNotNull(native.onCreateInputConnection(EditorInfo())).commitText(value, 1))
    }
    private fun awaitSource(native: NativeDocumentEditText, source: String) {
        composeRule.waitUntil(10_000) { onMain { native.bridge!!.session.captureSnapshot().source == source } }
    }
    private fun longFixture(): String = buildString {
        append("生产长文验收\n\n")
        repeat(2_860) { index -> append("第${index}段。中文🙂连续阅读编辑的合成正文，用于首中尾输入与完整末尾验证。\n\n") }
        append("长文最后一行END")
    }
    private fun tapToStartWriting(offset: Int = 0) {
        val host = native()
        val point = pointAt(host, offset)
        gesture(point, point, 45)
        waitForFormatKeyboard(host, true)
    }
    private fun showKeyboard(native: NativeDocumentEditText, offset: Int) {
        val point = pointAt(native, offset)
        gesture(point, point, 45)
        onMain { context.getSystemService(InputMethodManager::class.java).showSoftInput(native, InputMethodManager.SHOW_IMPLICIT) }
        composeRule.waitUntil(5_000) { onMain { native.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true } }
        SystemClock.sleep(300)
    }
    private fun pointAt(native: NativeDocumentEditText, offset: Int): PointF = onMain {
        val xy = IntArray(2).also(native::getLocationOnScreen)
        val line = native.layout.getLineForOffset(offset)
        PointF(xy[0] + native.totalPaddingLeft + native.layout.getPrimaryHorizontal(offset) - native.scrollX,
            xy[1] + native.totalPaddingTop + (native.layout.getLineTop(line) + native.layout.getLineBottom(line)) / 2f - native.scrollY)
    }
    private fun endHandlePoint(native: NativeDocumentEditText): PointF = onMain {
        val xy = IntArray(2).also(native::getLocationOnScreen)
        val end = native.selectionEnd
        val line = native.layout.getLineForOffset(end)
        val thumb = 10f * context.resources.displayMetrics.density
        PointF(xy[0] + native.layout.getPrimaryHorizontal(end) + native.totalPaddingLeft - native.scrollX + thumb,
            xy[1] + native.layout.getLineBottom(line) + native.totalPaddingTop - native.scrollY + thumb)
    }
    private fun offsetVisible(native: NativeDocumentEditText, offset: Int): Boolean {
        val line = native.layout.getLineForOffset(offset)
        val top = native.layout.getLineTop(line)
        val bottom = native.layout.getLineBottom(line)
        return top >= native.scrollY && bottom <= native.scrollY + native.height - native.totalPaddingTop - native.totalPaddingBottom
    }
    private fun tapBaiduKey(letter: Char) {
        val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
        val row = rows.indexOfFirst { letter in it }
        check(row >= 0)
        val column = rows[row].indexOf(letter)
        val point = PointF(listOf(80f, 132f, 234f)[row] + 102.5f * column, listOf(1730f, 1880f, 2040f)[row])
        gesture(point, point, 45)
        SystemClock.sleep(55)
    }
    private fun gesture(from: PointF, to: PointF, durationMs: Long, holdAtEndMs: Long = 0, onUp: ((Long) -> Unit)? = null) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val down = SystemClock.uptimeMillis()
        fun event(action: Int, x: Float, y: Float) {
            val motion = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            motion.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(instrumentation.uiAutomation.injectInputEvent(motion, true)) } finally { motion.recycle() }
        }
        event(MotionEvent.ACTION_DOWN, from.x, from.y)
        val steps = maxOf(1, (durationMs / 25).toInt())
        repeat(steps) { step ->
            SystemClock.sleep(durationMs / steps)
            val fraction = (step + 1).toFloat() / steps
            event(MotionEvent.ACTION_MOVE, from.x + (to.x - from.x) * fraction, from.y + (to.y - from.y) * fraction)
        }
        repeat((holdAtEndMs / 30).toInt()) { SystemClock.sleep(30); event(MotionEvent.ACTION_MOVE, to.x, to.y) }
        onUp?.invoke(SystemClock.uptimeMillis())
        event(MotionEvent.ACTION_UP, to.x, to.y)
        instrumentation.waitForIdleSync()
    }
    private fun screenshot(name: String): Pair<Int, Int> {
        val bitmap = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        File(evidenceDirectory(), "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val size = bitmap.width to bitmap.height
        bitmap.recycle()
        return size
    }
    private fun repository(source: String, writer: NoteContentAtomicWriter? = null,
        nowEpochMs: () -> Long = System::currentTimeMillis): Pair<FileNoteContentRepository, NoteContent> {
        val card = KnowledgeCard(
            cardId = KnowledgeCardId("bilibili", "BV_redesign_synthetic"), cardVersion = "v1",
            canonicalUrl = "https://www.bilibili.com/video/BV_redesign_synthetic", title = "合成测试标题",
            ownerName = "合成测试作者", videoDurationSeconds = 10, timingAccuracy = TranscriptTimingAccuracy.EXACT,
            transcript = emptyList(), analysisState = CardStageState.SKIPPED, screenshotsState = CardStageState.SKIPPED,
            createdAtEpochMs = 1_000, updatedAtEpochMs = 1_000, markdown = "# 合成测试标题",
        )
        val content = when (val migration = NoteContentMigration.fromKnowledgeCard(card)) {
            is NoteContentMigrationDecision.Ready -> migration.content
            is NoteContentMigrationDecision.Conflict -> NoteContentMigration.resolveConflict(migration, migration.generatedMarkdown).content
        }.copy(markdown = source, lastKnownGoodMarkdown = source)
        val repository = if (writer == null) FileNoteContentRepository(testRoot, nowEpochMs = nowEpochMs)
            else FileNoteContentRepository(testRoot, writer, nowEpochMs)
        val saved = repository.save(content)
        assertTrue(saved.isComplete)
        assertNotNull(repository.find(content.cardId, content.cardVersion))
        return repository to saved.content
    }

    private fun writeEvidence(name: String, values: JSONObject) {
        File(evidenceDirectory(), "$name.json").writeText(values.put("passed", true).put("productionRoute", "MarkdownNoteRoute").toString(2))
    }
    private fun evidenceDirectory(): File {
        val arguments = InstrumentationRegistry.getArguments()
        val run = arguments.getString("noteEditorReportRun", "direct")!!.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val directory = File(context.getExternalFilesDir(null), "note-editor-redesign/$run")
        check(directory.mkdirs() || directory.isDirectory)
        return directory
    }
}
