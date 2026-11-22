package com.unarchive.android.editor.native

import android.text.Editable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.sp
import android.view.inputmethod.EditorInfo
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.test.junit4.createComposeRule
import com.unarchive.android.editor.session.DocumentSession
import com.unarchive.android.editor.session.DocumentSelection
import com.unarchive.android.editor.session.DocumentFormatCommands
import com.unarchive.android.editor.session.DocumentFormatCommand
import com.unarchive.android.editor.session.DocumentListStyle
import com.unarchive.android.editor.session.InlineMark
import com.unarchive.android.editor.session.SessionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import com.unarchive.android.editor.clipboard.ClipboardNormalizer
import com.unarchive.android.editor.clipboard.fromClipData
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class NativeDocumentHostTest {
    @get:Rule val compose = createComposeRule()
    private val commands = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @After fun stopCommandScope() { commands.cancel() }

    private fun command(bridge: NativeEditorBridge, value: DocumentFormatCommand): SessionResult {
        val answer = AtomicReference<SessionResult?>()
        val error = AtomicReference<Throwable?>()
        commands.launch { try { answer.set(bridge.executeCommand(value)) } catch (failure: Throwable) { error.set(failure) } }
        compose.waitUntil(12_000) { answer.get() != null || error.get() != null }
        error.get()?.let { throw AssertionError("Native command failed", it) }
        return checkNotNull(answer.get())
    }

    @Test fun taskRowsKeepUnrelatedNativeSpansAcrossRapidInputAndStructuralEnter() {
        val source = buildString {
            repeat(160) { append("- [${if (it == 0) "x" else " "}] Task-$it\n") }
            append("- [ ] ")
        }
        val session = DocumentSession(source)
        lateinit var bridge: NativeEditorBridge
        compose.setContent {
            val scope = rememberCoroutineScope()
            bridge = androidx.compose.runtime.remember { NativeEditorBridge(session, scope) }
            NativeDocumentHost(bridge, true, Modifier.fillMaxSize())
        }
        compose.waitForIdle()
        val host = compose.runOnIdle { bridge.view!! }
        val buffer = compose.runOnIdle { host.text }
        fun marginAt(offset: Int) = host.text.getSpans(offset, offset + 1, NativeTaskMargin::class.java)
            .single { host.text.getSpanStart(it) == offset }
        val head = compose.runOnIdle { marginAt(0) }
        val tailRow = compose.runOnIdle { marginAt(host.text.indexOf("Task-159")) }
        val end = compose.runOnIdle { host.documentLength }
        compose.runOnIdle {
            host.setSelection(end)
            val input = checkNotNull(host.onCreateInputConnection(EditorInfo()))
            assertTrue(input.commitText("填", 1))
            // First insertion must keep the provisional empty-row marker attached.
            assertNotNull(marginAt(end))
            assertTrue(input.commitText("写", 1))
        }
        compose.waitUntil(10_000) { bridge.state.value.acceptedVersion == session.version &&
            !bridge.state.value.pending && session.source == source + "填写" }
        compose.runOnIdle { assertTrue(!host.hasMeasurementTail); assertNotNull(marginAt(end)) }
        assertTrue(command(bridge, DocumentFormatCommand.Enter) is SessionResult.Applied)
        compose.runOnIdle {
            assertTrue(host.hasMeasurementTail)
            assertEquals(source + "填写\n- [ ] ", session.source)
            assertSame(buffer, host.text)
            assertSame(head, marginAt(0)); assertTrue(head.checked)
            assertSame(tailRow, marginAt(host.text.indexOf("Task-159")))
            assertFalse(marginAt(end).checked)
            assertFalse(marginAt(end + "填写\n".length).checked)
            // Compare positions and visual metrics against an independent full render.
            val full = NativeDocumentBuffer(session.projection.text)
            full.replaceLayoutText(full.length, full.length, NativeDocumentBuffer.MEASUREMENT_CELL.toString(), true)
            NativeDocumentSpans.apply(full, session.projection, fontSizePx = host.textSize, ink = host.ink)
            fun markers(text: Editable) = text.getSpans(0, text.length, NativeTaskMargin::class.java)
                .map { listOf(text.getSpanStart(it), text.getSpanEnd(it), text.getSpanFlags(it), it.checked) }
            assertEquals(markers(full), markers(host.text))
        }
        compose.runOnIdle { bridge.undo() }
        compose.waitUntil(10_000) { session.source == source + "填写" }
        compose.runOnIdle { assertSame(buffer, host.text); assertSame(head, marginAt(0)) }
    }

    @Test fun structuralChangesAtBlankRowDoNotRecreateLaterSpans() {
        val source = "Top\n\n\nLater paragraph with **bold** text."
        val session = DocumentSession(source)
        lateinit var bridge: NativeEditorBridge
        compose.setContent {
            val scope = rememberCoroutineScope()
            bridge = androidx.compose.runtime.remember { NativeEditorBridge(session, scope) }
            NativeDocumentHost(bridge, true, Modifier.fillMaxSize())
        }
        compose.waitForIdle()
        val host = compose.runOnIdle { bridge.view!! }
        val buffer = compose.runOnIdle { host.text }
        fun suffixSpan() = host.text.getSpans(host.text.indexOf("bold"), host.text.indexOf("bold") + 4, android.text.style.StyleSpan::class.java).single()
        val original = compose.runOnIdle { host.setSelection(5); suffixSpan() }
        assertTrue(command(bridge, DocumentFormatCommand.SetList(DocumentListStyle.TASK)) is SessionResult.Applied)
        compose.runOnIdle {
            assertTrue(host.text.getSpans(5, 6, NativeTaskMargin::class.java).any { host.text.getSpanStart(it) == 5 })
            assertSame(original, suffixSpan()); assertSame(buffer, host.text)
            host.setSelection(0)
        }
        for (level in listOf(3, 0)) {
            assertTrue(command(bridge, DocumentFormatCommand.SetBlockStyle(level)) is SessionResult.Applied)
            compose.runOnIdle {
                assertEquals(level != 0, host.text.getSpans(0, 3, android.text.style.RelativeSizeSpan::class.java).isNotEmpty())
                assertSame(original, suffixSpan()); assertSame(buffer, host.text)
            }
        }
    }

    @Test fun nativeEditsAndModeChangesKeepOneEditableAndOriginalSource() {
        val session = DocumentSession("# 标题\n\n中文正文😀\n\n末尾")
        lateinit var bridge: NativeEditorBridge
        compose.setContent {
            val scope = rememberCoroutineScope()
            bridge = androidx.compose.runtime.remember { NativeEditorBridge(session, scope) }
            NativeDocumentHost(bridge, false, Modifier.fillMaxSize())
        }
        compose.waitForIdle()
        var buffer: Any? = null
        compose.runOnIdle {
            buffer = bridge.view!!.text
            bridge.setEditing(true)
            val native = bridge.view!!
            val offset = native.text.indexOf("正文")
            native.setSelection(offset)
            native.text.insert(offset, "真实")
        }
        compose.waitUntil(10_000) { session.source.contains("真实正文") }
        compose.runOnIdle {
            assertSame(buffer, bridge.view!!.text)
            bridge.setEditing(false); bridge.setEditing(true)
            assertSame(buffer, bridge.view!!.text)
            assertEquals(1, bridge.documentSetCount)
            bridge.undo()
        }
        compose.waitUntil(10_000) { session.source == "# 标题\n\n中文正文😀\n\n末尾" }
    }

    @Test fun batchedFoldKeepsOneEditableWithTheSameOwnedSpansAsAFreshLayout() {
        val source = "# 标题\n\n## 长章\n\n" + (0 until 150).joinToString("\n") {
            "第$it 段 [时间戳](https://example.com/?t=$it) 正文**粗体**和*斜体*。"
        } + "\n\n## 下一章\n\n> 保留格式\n\n## "
        val session = DocumentSession(source)
        lateinit var bridge: NativeEditorBridge
        compose.setContent {
            val scope = rememberCoroutineScope()
            bridge = androidx.compose.runtime.remember { NativeEditorBridge(session, scope) }
            NativeDocumentHost(bridge, true, Modifier.fillMaxSize())
        }
        compose.waitForIdle()
        val id = session.projection.nodes.single { it.node.text == "长章" }.node.id
        val (host, identity) = compose.runOnIdle { bridge.view!! to bridge.view!!.text }
        fun spans(text: Editable) = text.getSpans(0, text.length, Any::class.java)
            .filter(NativeDocumentSpans::isOwned).groupingBy {
                listOf(it.javaClass.name, text.getSpanStart(it), text.getSpanEnd(it), text.getSpanFlags(it))
            }.eachCount()
        for (collapse in listOf(true, false)) {
            compose.runOnIdle { bridge.requestHeadingToggle(id) }
            compose.waitUntil(8000) { compose.runOnIdle { session.isHeadingCollapsed(id) == collapse } }
            compose.runOnIdle {
                val projection = session.projection
                val fresh = NativeDocumentBuffer(projection.text)
                val tail = NativeDocumentSpans.needsMeasurementTail(projection)
                if (tail) fresh.replaceLayoutText(fresh.length, fresh.length, NativeDocumentBuffer.MEASUREMENT_CELL.toString(), true)
                NativeDocumentSpans.apply(fresh, projection, fontSizePx = host.textSize, ink = host.ink)
                assertSame(identity, host.text)
                assertEquals(projection.text, host.documentText().toString())
                val expected = spans(fresh)
                val actual = spans(host.text)
                assertTrue("missing: " + expected.keys.minus(actual.keys).take(8) + "; extra: " + actual.keys.minus(expected.keys).take(8), expected == actual)
                assertEquals(source, session.source)
                assertEquals(0L, session.version)
            }
        }
    }

    @Test fun enterChangesOnlyLocalSpansAndMatchesFreshLayoutForEachStructuralCase() {
        val source = "# 标题开头\n\n正文结尾\n\n## 标题结尾\n\n1. 列表正文\n\n- [x] 任务正文\n\n- \n\n> 引用正文\n\n**粗体选择** 和 *保留斜体*\n\n" +
            "独立保留的[链接](https://example.org)和**样式**。\n\n## "
        val session = DocumentSession(source)
        lateinit var bridge: NativeEditorBridge
        compose.setContent {
            val scope = rememberCoroutineScope()
            bridge = androidx.compose.runtime.remember { NativeEditorBridge(session, scope) }
            NativeDocumentHost(bridge, true, Modifier.fillMaxSize())
        }
        val (host, editable) = compose.runOnIdle { bridge.view!! to bridge.view!!.text }
        fun owned(text: Editable) = text.getSpans(0, text.length, Any::class.java).filter(NativeDocumentSpans::isOwned)
        fun spans(text: Editable) = owned(text).groupingBy {
            listOf(it.javaClass.name, text.getSpanStart(it), text.getSpanEnd(it), text.getSpanFlags(it))
        }.eachCount()
        for (name in listOf("标题开头", "正文结尾", "标题结尾", "列表正文", "任务正文", "引用正文", "粗体选择", "EOF")) {
            val (selection, preserved) = compose.runOnIdle {
                val start = if (name == "EOF") host.documentLength else editable.indexOf(name)
                val end = if (name == "EOF") start else start + name.length
                val anchor = if (name == "标题开头" || name == "粗体选择") start else end
                val focus = if (name == "标题开头") start else end
                host.setSelection(anchor, focus)
                val stableOffset = editable.indexOf("链接")
                DocumentSelection(anchor, focus) to
                    owned(editable).filter { editable.getSpanStart(it) == stableOffset || editable.getSpanEnd(it) == stableOffset + 2 }
            }
            val oracle = DocumentSession(source)
            val desired = DocumentFormatCommands.execute(oracle, DocumentFormatCommand.Enter, selection)
                as SessionResult.Applied
            assertTrue("Expected an actual untouched link span", preserved.isNotEmpty())
            assertTrue("$name: Enter not accepted", command(bridge, DocumentFormatCommand.Enter) is SessionResult.Applied)
            compose.runOnIdle {
                val projection = session.projection
                val fresh = NativeDocumentBuffer(projection.text)
                if (NativeDocumentSpans.needsMeasurementTail(projection)) {
                    fresh.replaceLayoutText(fresh.length, fresh.length, NativeDocumentBuffer.MEASUREMENT_CELL.toString(), true)
                }
                NativeDocumentSpans.apply(fresh, projection, fontSizePx = host.textSize, ink = host.ink)
                assertSame(editable, host.text)
                assertEquals(name, desired.snapshot.source, session.source)
                assertEquals(name, desired.snapshot.projection.text, host.documentText().toString())
                assertEquals(name, desired.snapshot.selection.focus, host.selectionEnd)
                assertEquals(name, spans(fresh), spans(editable))
                val actual = host.layout
                val remeasured = android.text.StaticLayout.Builder.obtain(fresh, 0, fresh.length, host.paint, actual.width)
                    .setAlignment(actual.alignment).setTextDirection(host.textDirectionHeuristic)
                    .setIncludePad(host.includeFontPadding).setLineSpacing(host.lineSpacingExtra, host.lineSpacingMultiplier)
                    .setBreakStrategy(host.breakStrategy).setHyphenationFrequency(host.hyphenationFrequency).build()
                assertEquals("$name: line count", remeasured.lineCount, actual.lineCount)
                for (line in 0 until actual.lineCount) {
                    assertEquals("$name: line $line start", remeasured.getLineStart(line), actual.getLineStart(line))
                    assertEquals("$name: line $line width", remeasured.getLineWidth(line), actual.getLineWidth(line), 1f)
                }
                assertTrue("$name: unaffected spans must retain their identity", preserved.all { editable.getSpanStart(it) >= 0 })
                bridge.undo()
            }
            compose.waitUntil(10_000) { compose.runOnIdle { session.source == source } }
        }
    }

    @Test fun nativeComposingProtocolCommitsAsOneOwnedTransaction() {
        val session = DocumentSession("正文")
        lateinit var bridge: NativeEditorBridge
        compose.setContent {
            val scope = rememberCoroutineScope()
            bridge = androidx.compose.runtime.remember { NativeEditorBridge(session, scope) }
            NativeDocumentHost(bridge, true, Modifier.fillMaxSize())
        }
        compose.waitForIdle()
        compose.runOnIdle {
            val host = bridge.view!!
            host.setSelection(1)
            val connection = host.onCreateInputConnection(EditorInfo())!!
            connection.setComposingText("zhong", 1)
        }
        compose.waitForIdle()
        assertEquals("正文", session.source)
        compose.runOnIdle {
            val connection = bridge.view!!.onCreateInputConnection(EditorInfo())!!
            connection.commitText("中", 1)
            connection.finishComposingText()
        }
        // Source and version are published under the session lock. A naked source read
        // can see the new text while the worker is still finishing the same transaction.
        compose.waitUntil(10_000) { session.captureSnapshot().source == "正中文" }
        assertEquals(1L, session.captureSnapshot().version)
        compose.runOnIdle { bridge.undo() }
        compose.waitUntil(10_000) { session.source == "正文" }
    }

    @Test fun formatListEnterAndNativeClipboardRemainInOneBufferAndUndoHistory() {
        val session = DocumentSession("first\nsecond")
        lateinit var bridge: NativeEditorBridge
        compose.setContent {
            val scope = rememberCoroutineScope()
            bridge = androidx.compose.runtime.remember { NativeEditorBridge(session, scope) }
            NativeDocumentHost(bridge, true, Modifier.fillMaxSize())
        }
        compose.waitForIdle()
        lateinit var buffer: Editable
        compose.runOnIdle { buffer = bridge.view!!.text; bridge.view!!.setSelection(0, 5) }
        assertTrue(command(bridge, DocumentFormatCommand.ToggleMark(InlineMark.BOLD)) is SessionResult.Applied)
        assertEquals("**first**\nsecond", session.source)
        compose.runOnIdle { assertSame(buffer, bridge.view!!.text); bridge.view!!.setSelection(0, bridge.view!!.length()) }
        assertTrue(command(bridge, DocumentFormatCommand.SetList(DocumentListStyle.TASK)) is SessionResult.Applied)
        assertEquals("- [ ] **first**\n- [ ] second", session.source)
        compose.runOnIdle { bridge.view!!.setSelection(bridge.view!!.length()) }
        assertTrue(command(bridge, DocumentFormatCommand.Enter) is SessionResult.Applied)
        assertTrue(session.source.endsWith("\n- [ ] "))
        compose.runOnIdle { bridge.undo() }
        compose.waitUntil(10_000) { session.source == "- [ ] **first**\n- [ ] second" }
        compose.runOnIdle { assertSame(buffer, bridge.view!!.text); assertEquals(1, bridge.documentSetCount) }
    }

    @Test fun foldedCutContinuesInOneTransactionAndIsUndoable() {
        val source = "summary\n\n## transcript\n\nbody one\n\nbody two\n\n## next\n\ntail"
        val session = DocumentSession(source)
        assertTrue(session.toggleHeading(session.projection.nodes.single { it.node.text == "transcript" }.node.id))
        lateinit var bridge: NativeEditorBridge
        compose.setContent {
            val scope = rememberCoroutineScope()
            bridge = androidx.compose.runtime.remember { NativeEditorBridge(session, scope) }
            NativeDocumentHost(bridge, true, Modifier.fillMaxSize())
        }
        compose.waitForIdle()
        compose.runOnIdle {
            val native = bridge.view!!
            native.setSelection(native.text.indexOf("transcript"), native.text.indexOf("next"))
        }
        assertTrue(command(bridge, DocumentFormatCommand.ReplaceSelection("", false, com.unarchive.android.editor.session.EditOrigin.CUT)) is SessionResult.Applied)
        assertFalse(session.source.contains("body two"))
        compose.runOnIdle { bridge.undo() }
        compose.waitUntil(10_000) { session.source == source }
        compose.runOnIdle {
            val native = bridge.view!!
            assertEquals(native.length(), native.layout.getLineEnd(native.layout.lineCount - 1))
            assertEquals(native.text.toString(), native.layout.text.toString())
            assertTrue(native.layout.getPrimaryHorizontal(native.selectionEnd).isFinite())
        }
    }

    @Test fun spannedPlainClipboardKeepsBasicBoldAndLinkThroughWhitelist() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val text = android.text.SpannableString("中文粗体链接").apply {
            setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 2, 4, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(android.text.style.URLSpan("https://example.com"), 4, 6, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val clip = android.content.ClipData.newPlainText("合成Spanned", text)
        val payload = ClipboardNormalizer.fromClipData(context, clip)
        assertTrue(payload.markdown.contains("**粗体**"))
        assertTrue(payload.markdown.contains("[链接](https://example.com)"))
        assertEquals("中文粗体链接", ClipboardNormalizer.fromClipData(context, clip, plainOnly = true).plainText)
    }

    @Test fun caretAtAtomicStartChoosesImageAndAdjacentParagraphDoesNotWin() {
        val session = DocumentSession("paragraph\n\n![图](assets/one.png)\n\nnext")
        lateinit var bridge: NativeEditorBridge
        compose.setContent {
            val scope = rememberCoroutineScope()
            bridge = androidx.compose.runtime.remember { NativeEditorBridge(session, scope) }
            NativeDocumentHost(bridge, true, Modifier.fillMaxSize())
        }
        compose.waitForIdle()
        val image = session.projection.nodes.single { it.node.atomic?.kind == "image" }
        compose.runOnIdle {
            bridge.view!!.setSelection(image.start)
            assertEquals("image", bridge.nodeAtSelection()?.atomic?.kind)
            bridge.view!!.setSelection(image.end + 2)
            assertEquals("next", bridge.nodeAtSelection()?.text)
        }
    }

    @Test fun readingHardwareAndContextHistoryCutPasteCannotMutateFormalSession() {
        val source = "reading remains formal"
        val session = DocumentSession(source)
        lateinit var bridge: NativeEditorBridge
        compose.setContent {
            val scope = rememberCoroutineScope()
            bridge = androidx.compose.runtime.remember { NativeEditorBridge(session, scope) }
            NativeDocumentHost(bridge, true, Modifier.fillMaxSize())
        }
        compose.waitForIdle()
        compose.runOnIdle { bridge.view!!.setSelection(bridge.view!!.length()) }
        assertTrue(command(bridge, DocumentFormatCommand.ReplaceSelection(" edited")) is SessionResult.Applied)
        val edited = session.source
        compose.runOnIdle {
            bridge.setEditing(false)
            val host = bridge.view!!
            host.setSelection(0, 7)
            val ctrlZ = android.view.KeyEvent(0, 0, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_Z, 0, android.view.KeyEvent.META_CTRL_ON)
            host.onKeyShortcut(android.view.KeyEvent.KEYCODE_Z, ctrlZ)
            host.onTextContextMenuItem(android.R.id.undo)
            host.onTextContextMenuItem(android.R.id.redo)
            host.onTextContextMenuItem(android.R.id.cut)
            host.onTextContextMenuItem(android.R.id.paste)
        }
        compose.waitForIdle()
        assertEquals(edited, session.source)
        assertTrue(command(bridge, DocumentFormatCommand.ReplaceSelection("bad")) is SessionResult.Rejected)
        assertEquals(edited, session.source)
    }

    @Test fun listLeadingMarginScalesFromTheNativeFontMetricsAtLargeText() {
        val session = DocumentSession("12345. ordered item\n\n- [ ] task item")
        lateinit var bridge: NativeEditorBridge
        compose.setContent {
            val scope = rememberCoroutineScope()
            bridge = androidx.compose.runtime.remember { NativeEditorBridge(session, scope) }
            NativeDocumentHost(bridge, true, Modifier.fillMaxSize())
        }
        compose.waitForIdle()
        compose.runOnIdle {
            val host = bridge.view!!
            host.textSize = 34f
            NativeDocumentSpans.apply(host.text, session.projection, fontSizePx = host.textSize)
            val spans = host.text.getSpans(0, host.length(), android.text.style.LeadingMarginSpan::class.java)
            assertTrue(spans.isNotEmpty())
            val labelWidth = host.paint.measureText("12345.")
            assertTrue("Label and gap must fit inside margin", spans.first().getLeadingMargin(true) > labelWidth + host.textSize * 0.5f)
        }
    }

    @Test fun queuedDomainFailureCompletesTheCallerAndDoesNotHangTheNextCommand() {
        val session = DocumentSession("正文仍保留")
        lateinit var bridge: NativeEditorBridge
        compose.setContent {
            val scope = rememberCoroutineScope()
            bridge = androidx.compose.runtime.remember { NativeEditorBridge(session, scope) }
            NativeDocumentHost(bridge, true, Modifier.fillMaxSize())
        }
        compose.waitForIdle()
        assertTrue(command(bridge, DocumentFormatCommand.SetBlockStyle(7)) is SessionResult.Rejected)
        assertTrue(command(bridge, DocumentFormatCommand.ReplaceSelection("不应应用")) is SessionResult.Rejected)
        assertEquals("正文仍保留", session.source)
        assertNotNull(bridge.state.value.error)
    }

    @Test fun mixedCrossParagraphNativeCutUndoRestoresOriginalNonZeroSelectionAcrossRepeatedModeUpdates() {
        val source = "prefix one **bold**\n\n# heading\n\ntail"
        val session = DocumentSession(source)
        lateinit var bridge: NativeEditorBridge
        compose.setContent {
            val scope = rememberCoroutineScope()
            bridge = androidx.compose.runtime.remember { NativeEditorBridge(session, scope) }
            NativeDocumentHost(bridge, true, Modifier.fillMaxSize())
        }
        compose.waitForIdle()
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
        val previousClip = compose.runOnIdle { clipboard.primaryClip }
        val start = session.projection.text.indexOf("bold") + 1
        val end = session.projection.text.indexOf("heading") + 2
        val buffer = compose.runOnIdle { bridge.view!!.text }
        try {
            compose.runOnIdle {
                bridge.view!!.setSelection(start, end)
                repeat(4) { bridge.setEditing(true) }
                assertEquals(start, bridge.view!!.selectionStart)
                assertEquals(end, bridge.view!!.selectionEnd)
                assertTrue(bridge.view!!.onTextContextMenuItem(android.R.id.cut))
            }
            compose.waitUntil(10_000) { session.source != source }
            assertEquals("prefix one **b**ading\n\ntail", session.source)
            compose.runOnIdle { bridge.undo() }
            compose.waitUntil(10_000) { session.source == source }
            compose.runOnIdle {
                repeat(4) { bridge.setEditing(true) }
                assertEquals(start, bridge.view!!.selectionStart)
                assertEquals(end, bridge.view!!.selectionEnd)
                assertSame(buffer, bridge.view!!.text)
            }
        } finally { compose.runOnIdle { previousClip?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip() } }
    }

    @Test fun readingSourceSummaryAndModeSwitchKeepBodyAnchorSourceAndOneEditable() {
        val source = "# 真实标题\n\n原文正文\n\n末尾"
        val session = DocumentSession(source)
        lateinit var bridge: NativeEditorBridge
        var editing by androidx.compose.runtime.mutableStateOf(false)
        compose.setContent {
            val scope = rememberCoroutineScope()
            bridge = androidx.compose.runtime.remember { NativeEditorBridge(session, scope) }
            NativeDocumentHost(bridge, editing, Modifier.fillMaxSize())
        }
        compose.waitForIdle()
        val buffer = compose.runOnIdle { bridge.view!!.text }
        val sourceBody = source.indexOf("原文正文")
        compose.runOnIdle {
            bridge.setSourceSummary("合成作者 · 哔哩哔哩 · 10 秒")
            assertTrue(bridge.view!!.text.toString().startsWith("真实标题\n合成作者 · 哔哩哔哩 · 10 秒\n\n"))
            val body = bridge.view!!.text.indexOf("原文正文")
            bridge.view!!.setSelection(body)
            assertEquals(sourceBody, bridge.sourceSelection().focus)
            editing = true
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertFalse(bridge.view!!.text.contains("合成作者"))
            assertEquals(sourceBody, bridge.sourceSelection().focus)
            assertEquals(source, session.source); assertEquals(0L, session.version)
            assertSame(buffer, bridge.view!!.text)
            editing = false
        }
        compose.waitForIdle()
        compose.runOnIdle { assertTrue(bridge.view!!.text.contains("合成作者")); assertSame(buffer, bridge.view!!.text) }
    }

    @Test fun assigningImageReaderAfterTheFirstDrawDecodesAndDrawsPixelsFromTheBitmap() {
        val session = DocumentSession("# image\n\n![synthetic](assets/late.png)\n\nend")
        lateinit var bridge: NativeEditorBridge
        val decoded = java.util.concurrent.atomic.AtomicInteger()
        compose.setContent {
            // The bridge accepts an arbitrary owning scope; its UI work must still
            // return to Main even when that scope defaults to a background dispatcher.
            val scope = rememberCoroutineScope { Dispatchers.Default }
            bridge = androidx.compose.runtime.remember { NativeEditorBridge(session, scope) }
            NativeDocumentHost(bridge, false, Modifier.fillMaxSize())
        }
        compose.waitForIdle()
        val buffer = compose.runOnIdle { bridge.view!!.text }
        commands.launch(Dispatchers.Default) {
            bridge.resolveImage = { _, _ ->
                decoded.incrementAndGet()
                android.graphics.Bitmap.createBitmap(16, 8, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.RED) }
            }
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle { bridge.view!!.text.getSpans(0, bridge.view!!.length(), NativeDocumentSpans.OwnedAtomic::class.java)
                .any { it.node.kind == "image" && it.bitmap != null } }
        }
        compose.runOnIdle {
            val host = bridge.view!!
            val span = host.text.getSpans(0, host.length(), NativeDocumentSpans.OwnedAtomic::class.java).single { it.node.kind == "image" }
            val bitmap = checkNotNull(span.bitmap)
            assertEquals(android.graphics.Color.RED, bitmap.getPixel(0, 0))
            val actual = android.graphics.Bitmap.createBitmap(host.width, host.height, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                host.draw(android.graphics.Canvas(actual))
                var redPixels = 0
                val pixels = IntArray(actual.width * actual.height)
                actual.getPixels(pixels, 0, actual.width, 0, 0, actual.width, actual.height)
                pixels.forEach { if (android.graphics.Color.red(it) > 240 && android.graphics.Color.green(it) < 20 && android.graphics.Color.blue(it) < 20) redPixels++ }
                assertTrue("Must draw decoded red image pixels, not just a placeholder", redPixels > 500)
            } finally { actual.recycle() }
            assertTrue(decoded.get() >= 1); assertSame(buffer, host.text); assertEquals(1, bridge.documentSetCount)
        }
        compose.runOnIdle { bridge.view!!.postInvalidateOnAnimation() }
        compose.waitUntil(10_000) {
            val bounds = compose.runOnIdle { android.graphics.Rect().also { bridge.view!!.getGlobalVisibleRect(it) } }
            val screenshot = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            if (screenshot == null) false else try {
                val left = bounds.left.coerceIn(0, screenshot.width)
                val right = bounds.right.coerceIn(left, screenshot.width)
                val top = bounds.top.coerceIn(0, screenshot.height)
                val bottom = bounds.bottom.coerceIn(top, screenshot.height)
                var redScreenPixels = 0
                var y = top
                while (y < bottom) {
                    var x = left
                    while (x < right) {
                        val pixel = screenshot.getPixel(x, y)
                        if (android.graphics.Color.red(pixel) > 240 && android.graphics.Color.green(pixel) < 20 && android.graphics.Color.blue(pixel) < 20) redScreenPixels++
                        x += 2
                    }
                    y += 2
                }
                // This is the composed hardware screen, not the earlier software host.draw.
                redScreenPixels > 500
            } finally { screenshot.recycle() }
        }
    }

    @Test fun composeTwoTimesTextUsesPlatformSpConversionAndLargerListMarginInTheSameBuffer() {
        val session = DocumentSession("123. ordered\n\n- [ ] task")
        lateinit var bridge: NativeEditorBridge
        var scale by androidx.compose.runtime.mutableFloatStateOf(1f)
        var expectedSizePx = 0f
        compose.setContent {
            val density = androidx.compose.ui.platform.LocalDensity.current
            val scope = rememberCoroutineScope()
            bridge = androidx.compose.runtime.remember { NativeEditorBridge(session, scope) }
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density, scale)) {
                expectedSizePx = with(androidx.compose.ui.platform.LocalDensity.current) { 17.sp.toPx() }
                NativeDocumentHost(bridge, true, Modifier.fillMaxSize())
            }
        }
        compose.waitForIdle()
        val initialSize = compose.runOnIdle { bridge.view!!.textSize }
        val initialMargin = compose.runOnIdle { bridge.view!!.text.getSpans(0, bridge.view!!.length(), android.text.style.LeadingMarginSpan::class.java).first().getLeadingMargin(true) }
        val buffer = compose.runOnIdle { bridge.view!!.text }
        compose.runOnIdle { scale = 2f }
        compose.waitForIdle()
        compose.runOnIdle {
            val host = bridge.view!!
            assertEquals(expectedSizePx, host.textSize, 0.5f)
            assertTrue("Platform-scaled font must grow", host.textSize > initialSize)
            val largeMargin = host.text.getSpans(0, host.length(), android.text.style.LeadingMarginSpan::class.java).first().getLeadingMargin(true)
            assertTrue("Native margin must grow with its actual scaled font", largeMargin > initialMargin)
            assertEquals(host.textSize / initialSize, largeMargin.toFloat() / initialMargin, 0.10f)
            assertSame(buffer, host.text); assertEquals(1, bridge.documentSetCount)
        }
    }
}
