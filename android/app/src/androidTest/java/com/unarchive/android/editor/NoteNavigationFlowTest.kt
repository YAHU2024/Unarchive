package com.unarchive.android.editor

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import androidx.test.core.app.ApplicationProvider
import com.unarchive.android.asr.TranscriptSegment
import com.unarchive.android.asr.TranscriptTimingAccuracy
import com.unarchive.android.card.*
import com.unarchive.android.editor.native.NativeDocumentEditText
import com.unarchive.android.editor.native.NoteScrollDiagnostics
import com.unarchive.android.editor.ui.MarkdownNoteRoute
import com.unarchive.android.ui.theme.MotionPolicy
import com.unarchive.android.ui.theme.UnarchiveTheme
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Every case mounts the production Route/ViewModel/Native host with its real file store. */
class NoteNavigationFlowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val root = File(context.cacheDir, "note-navigation-synthetic-${System.nanoTime()}")
    private var savedClipboard: ClipData? = null
    private var clipboardWasSaved = false
    private var expectedNativeTextSizePx = 0f
    private var baseNativeTextSizePx = 0f

    @After fun restoreClipboardAndRemoveOnlySyntheticFiles() {
        compose.runOnUiThread {
            if (clipboardWasSaved) {
                val manager = context.getSystemService(ClipboardManager::class.java)
                savedClipboard?.let(manager::setPrimaryClip) ?: manager.clearPrimaryClip()
            }
            compose.activity.viewModelStore.clear()
        }
        check(root.canonicalPath.startsWith(context.cacheDir.canonicalPath + File.separator))
        root.deleteRecursively()
    }

    @Test fun outlineFindCountPreviousNextAndNoResultKeepFormalSourceUntouched() {
        val source = buildString {
            append("# 总览\n\n## 第一章\n\nneedle 首处\n\n")
            repeat(35) { append("普通段落 $it 用于真实纵向滚动定位。\n\n") }
            append("### 第二章\n\nneedle 末处\n\n最后一行")
        }
        val (repository, formal) = repository(source)
        mount(repository, formal); awaitReading()
        val native = native()
        val buffer = main { native.text }
        compose.onNodeWithTag("markdown-note-outline").performClick()
        compose.onNodeWithText("第二章").performScrollTo().performClick()
        compose.waitUntil(5_000) { main { native.scrollY > 0 } }
        assertTrue(main { visible(native, native.text.indexOf("第二章")) })
        openMore("查找")
        compose.onNodeWithText("在正文中查找").performTextInput("needle")
        compose.waitUntil(8_000) { compose.onAllNodesWithText("1 / 2").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("下一个").performClick()
        compose.onNodeWithText("2 / 2").assertIsDisplayed()
        compose.onNodeWithText("上一个").performClick()
        compose.onNodeWithText("1 / 2").assertIsDisplayed()
        compose.onNodeWithText("在正文中查找").performTextReplacement("不存在的词")
        compose.waitUntil(8_000) { compose.onAllNodesWithText("无结果").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("关闭").performClick(); awaitReading()
        assertEquals(source, main { native.bridge!!.session.source })
        assertEquals(formal.markdownRevision, repository.find(formal.cardId, formal.cardVersion)?.markdownRevision)
        assertSame(buffer, main { native.text })
    }

    @Test fun transcriptStartsExpandedAndSearchOpensTheSameHeadingFoldWithoutDirtying() {
        val metadata = card(withTranscript = true).toNoteDocument()
        val source = NoteMarkdownProjection.render(metadata)
        val (repository, formal) = repository(source, metadata)
        mount(repository, formal); awaitReading()
        val native = native()
        assertTrue(main { native.text.contains("转录命中词") })
        assertNull(main { native.headingTriangleBounds() })
        val id = headingId(native, "转录全文")
        tapHeading(native, "转录全文")
        tapTriangle(native)
        compose.waitUntil(5_000) { main { native.bridge!!.session.isHeadingCollapsed(id) && !native.text.contains("转录命中词") } }
        assertTrue(main { native.text.contains("转录全文") })
        openMore("查找")
        compose.onNodeWithText("在正文中查找").performTextInput("转录命中词")
        compose.waitUntil(8_000) { compose.onAllNodesWithText("1 / 1").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("关闭").performClick()
        compose.waitUntil(5_000) { main { native.text.contains("转录命中词") } }
        assertFalse(main { native.bridge!!.session.isHeadingCollapsed(id) })
        tapHeading(native, "转录全文"); tapTriangle(native)
        compose.waitUntil(5_000) { main { native.bridge!!.session.isHeadingCollapsed(id) } }
        compose.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing(); awaitNativeEditing(native)
        assertTrue(main { native.bridge!!.session.isHeadingCollapsed(id) })
        assertFalse(main { native.text.contains("转录命中词") })
        assertEquals(0L, main { native.bridge!!.session.version })
        assertEquals(source, repository.find(formal.cardId, formal.cardVersion)?.markdown)
    }

    @Test fun transcriptExpansionAndSubsequentBoundaryScrollingHaveSeparateFrameSamples() {
        val segments = (0 until 400).map { index -> TranscriptSegment(index * 5_000L, (index + 1) * 5_000L,
            "第${index}段合成转录，正文展开后从前置摘要滚过转录开头。") }
        val metadata = card().copy(transcript = segments, videoDurationSeconds = 2_000).toNoteDocument()
        val source = NoteMarkdownProjection.render(metadata)
        val (repository, formal) = repository(source, metadata)
        mount(repository, formal); awaitReading()
        val host = native()
        val body = main { host.text }
        val id = headingId(host, "转录全文")
        tapHeading(host, "转录全文")
        tapTriangle(host)
        compose.waitUntil(5_000) { main { host.bridge!!.session.isHeadingCollapsed(id) && !host.text.contains("第399段合成转录") } }
        val coords = main { IntArray(2).also(host::getLocationOnScreen) }
        val width = main { host.width.toFloat() }
        val height = main { host.height.toFloat() }
        val samples = org.json.JSONArray()
        val clock = android.os.SystemClock::elapsedRealtimeNanos
        var phase = "expand"
        val metrics = android.view.Window.OnFrameMetricsAvailableListener { _, frame, drop ->
            samples.put(org.json.JSONObject().put("phase", phase).put("observedNs", clock())
                .put("totalNs", frame.getMetric(android.view.FrameMetrics.TOTAL_DURATION))
                .put("deadlineNs", frame.getMetric(android.view.FrameMetrics.DEADLINE)).put("dropped", drop))
        }
        val window = compose.activity.window
        val root = compose.onRoot()
        try {
            compose.runOnUiThread { window.addOnFrameMetricsAvailableListener(metrics, android.os.Handler(android.os.Looper.getMainLooper())) }
            val start = clock()
            tapTriangle(host)
            compose.waitUntil(10_000) { main { !host.bridge!!.session.isHeadingCollapsed(id) && host.text.contains("第399段合成转录") } }
            val visibleInBuffer = clock()
            compose.waitForIdle()
            compose.runOnUiThread { phase = "boundary-scroll" }
            val before = main { host.scrollY }
            val boundary = main {
                val offset = host.text.indexOf("转录全文")
                host.layout.getLineTop(host.layout.getLineForOffset(offset))
            }
            assertTrue("Start should be at or above the transcript boundary", before <= boundary)
            repeat(3) {
                root.performTouchInput {
                    swipe(androidx.compose.ui.geometry.Offset(coords[0] + width * .50f, coords[1] + height * .79f),
                        androidx.compose.ui.geometry.Offset(coords[0] + width * .50f, coords[1] + height * .20f), 480)
                }
            }
            compose.waitForIdle()
            val after = main { host.scrollY }
            assertTrue("Viewport must cross the actual transcript boundary: $before/$boundary/$after", after > boundary)
            assertSame(body, main { host.text })
            assertEquals(source, main { host.bridge!!.session.source })
            val args = androidx.test.platform.app.InstrumentationRegistry.getArguments()
            val run = args.getString("noteEditorReportRun", "direct")!!.replace(Regex("[^A-Za-z0-9_-]"), "_")
            val directory = File(context.getExternalFilesDir(null), "note-editor-redesign/$run").apply { mkdirs() }
            val report = main {
                // Listener and serialization use the same Main looper.
                org.json.JSONObject().put("expandToObservedBufferNs", visibleInBuffer - start).put("before", before).put("boundary", boundary)
                    .put("after", after).put("frames", samples).put("scope", "Debug; window frame observations, synthetic transcript").toString(2)
            }
            File(directory, "u03-transcript-diagnostic.json").writeText(report)
        } finally { compose.runOnUiThread { window.removeOnFrameMetricsAvailableListener(metrics) } }
    }

    @Test fun longTranscriptMotionFinishesBeforeCommitAndCollapseKeepsOneViewport() {
        val capture = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("headingStabilityScreens") == "true"
        val segments = (0 until 400).map { i -> TranscriptSegment(i * 5_000L, (i + 1) * 5_000L,
            "合成转录第${i}段。用来观察三角旋转和折叠时正文所在的位置。") }
        val metadata = card(withTranscript = true).copy(transcript = segments).toNoteDocument()
        val formatted = NoteMarkdownProjection.render(metadata)
        val transcript = formatted.substring(formatted.indexOf("## 转录全文"))
        val prefix = "# 主标题\n\n" + (1..55).joinToString("\n\n") { "正文定位第${it}行。" } + "\n\n"
        // Leave the collapsed arrow above the OS navigation gesture area while
        // still making the final document shorter than the pre-collapse viewport.
        val source = prefix + transcript.trimEnd() + "\n\n## 后续章节\n\n尾部第1行。\n\n尾部第2行。\n\n尾部第3行。"
        val (repository, formal) = repository(source, metadata)
        mount(repository, formal); awaitReading()
        val host = native()
        val bridge = main { host.bridge!! }
        val buffer = main { host.text }
        val id = headingId(host, "转录全文")
        main {
            val line = host.layout.getLineForOffset(host.text.indexOf("转录全文"))
            host.scrollTo(0, host.layout.getLineTop(line) - host.height / 3)
        }
        tapHeading(host, "转录全文")
        val evidence = org.json.JSONArray()
        data class Draw(val at: Long, val angle: Float?, val collapsed: Boolean, val scroll: Int, val max: Int,
                        val topSource: Int?, val height: Int)
        data class FoldRun(val collapse: Boolean, val before: Int, val draws: List<Draw>)
        val runs = mutableListOf<FoldRun>()
        val previous = main {
            NoteScrollDiagnostics.start()
            bridge.onDraw
        }
        try {
            if (capture) captureHeading("transcript-viewport-expanded-before")
            repeat(4) { step ->
                val collapse = step % 2 == 0
                val observed = mutableListOf<Draw>()
                main {
                    bridge.onDraw = { version, generation ->
                        previous?.invoke(version, generation)
                        val layout = host.layout
                        val scroll = host.scrollY
                        observed += Draw(android.os.SystemClock.elapsedRealtimeNanos(), host.headingTriangleAngle(),
                            bridge.session.isHeadingCollapsed(id), scroll,
                            (layout.height + host.totalPaddingTop + host.totalPaddingBottom - host.height).coerceAtLeast(0),
                            bridge.viewportSourceOffset(layout.getLineStart(layout.getLineForVertical(scroll))), layout.height)
                    }
                }
                val before = main { host.scrollY }
                try {
                    tapTriangle(host)
                    compose.waitUntil(10_000) { main { observed.any { it.collapsed == collapse } } }
                    // Include a clean traversal after the first new-body draw.
                    val drained = java.util.concurrent.CountDownLatch(1)
                    main { host.postOnAnimation { host.invalidate(); host.postOnAnimation { drained.countDown() } } }
                    assertTrue(drained.await(3, java.util.concurrent.TimeUnit.SECONDS))
                } finally {
                    val draws = main { observed.toList() }
                    runs += FoldRun(collapse, before, draws)
                    val frames = org.json.JSONArray()
                    draws.forEach { f -> frames.put(org.json.JSONObject().put("ns", f.at).put("angle", f.angle)
                        .put("collapsed", f.collapsed).put("scroll", f.scroll).put("max", f.max)
                        .put("topSource", f.topSource).put("layoutHeight", f.height)) }
                    evidence.put(org.json.JSONObject().put("collapse", collapse).put("before", before).put("draws", frames))
                }
                if (capture && step == 0) captureHeading("transcript-viewport-collapsed")
                if (capture && step == 3) captureHeading("transcript-viewport-expanded-after")
            }
        } finally {
            val scroll = main {
                bridge.onDraw = previous
                NoteScrollDiagnostics.stop()
                NoteScrollDiagnostics.exportLines().also { NoteScrollDiagnostics.clear() }
            }
            val run = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("noteEditorReportRun", "direct")!!
                .replace(Regex("[^A-Za-z0-9_-]"), "_")
            val folder = File(context.getExternalFilesDir(null), "note-editor-redesign/$run").apply { mkdirs() }
            File(folder, "transcript-fold-draws.json").writeText(evidence.toString(2))
            File(folder, "transcript-fold-scroll.jsonl").writeText(scroll.joinToString("\n"))
        }
        for ((step, run) in runs.withIndex()) {
            val (collapse, before, frames) = run
            val start = if (collapse) 90f else 0f
            val target = if (collapse) 0f else 90f
            val old = frames.takeWhile { it.collapsed != collapse }
            val updated = frames.drop(old.size)
            assertTrue("New projection must not paint an invalid or transient scroll position: $updated",
                updated.isNotEmpty() && updated.all { it.scroll in 0..it.max && it.scroll == updated.first().scroll })
            if (step == 0) assertTrue("Must exercise a real viewport clamp", before > updated.first().max)
            assertEquals("Keep the previous top line when possible, otherwise clamp once to the new end",
                before.coerceIn(0, updated.first().max), updated.first().scroll)
            if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                assertTrue("Old body must paint the moving arrow and its terminal frame before commit: $frames",
                    old.any { it.angle != null && it.angle != start && it.angle != target } && old.lastOrNull()?.angle == target)
            }
            assertTrue("New body must not resume the completed rotation: $updated", updated.all { it.angle == target })
        }
        assertSame(buffer, main { host.text })
        assertEquals(source, main { bridge.session.source })
        assertEquals(0L, main { bridge.session.version })
    }

    @Test fun handwrittenTranscriptHeadingUsesTheSameGenericToggle() {
        val metadata = card(withTranscript = true).toNoteDocument()
        val source = "# 用户笔记\n\n## 转录全文\n\n同名章节属于用户手写，必须完整显示。"
        val (repository, formal) = repository(source, metadata)
        mount(repository, formal); awaitReading()
        val native = native()
        assertTrue(main { native.text.contains("同名章节属于用户手写") })
        tapHeading(native, "转录全文")
        tapTriangle(native)
        compose.waitUntil(5_000) { main { !native.text.contains("同名章节属于用户手写") } }
        assertEquals(source, repository.find(formal.cardId, formal.cardVersion)?.markdown)
    }

    @Test fun gutterTapKeepsBodyWidthAndSharesStateAcrossReadEditAndSave() {
        val source = "# 主标题\n\n## 第一节\n\n隐藏正文。\n\n## 另一节\n\n尾段。"
        val (repository, formal) = repository(source)
        val visible = androidx.compose.runtime.mutableStateOf(true)
        mount(repository, formal, fontScale = 2f, reduced = true, visible = { visible.value }); awaitReading()
        val host = native()
        val buffer = main { host.text }
        val id = headingId(host, "第一节")
        fun geometry() = main {
            val line = host.layout.getLineForOffset(host.text.indexOf("第一节"))
            listOf(host.layout.width.toFloat(), host.layout.getLineLeft(line), host.layout.getLineRight(line),
                host.layout.getLineTop(line).toFloat())
        }
        val before = geometry()
        assertNull(main { host.headingTriangleBounds() })
        captureHeading("heading-read-initial")
        tapHeading(host, "第一节", inRemainder = true)
        assertEquals(before, geometry())
        assertTrue(main { host.headingTriangleBounds()!!.right <= host.totalPaddingLeft })
        captureHeading("heading-read-expanded")
        tapTriangle(host)
        compose.waitUntil(5_000) { main { host.bridge!!.session.isHeadingCollapsed(id) && !host.text.contains("隐藏正文") } }
        assertEquals(before, geometry())
        compose.waitUntil(5_000) { main { host.headingTriangleAngle() == 0f } }
        captureHeading("heading-read-collapsed")
        tapHeading(host, "尾段。")
        assertNull(main { host.headingTriangleBounds() })
        assertFalse(main { host.text.contains("隐藏正文") })
        compose.onNodeWithTag("markdown-note-edit").performClick()
        awaitEditing(); awaitNativeEditing(host)
        compose.onNodeWithTag("markdown-note-done").assertIsDisplayed()
        assertTrue(main { host.bridge!!.session.isHeadingCollapsed(id) })
        assertFalse(main { host.text.contains("隐藏正文") })
        assertSame(buffer, main { host.text })
        main {
            val at = host.text.indexOf("第一节")
            host.setSelection(at, at + 3)
            assertEquals("第一节\n\n隐藏正文。", host.bridge!!.copySelection().plainText)
            savedClipboard = context.getSystemService(ClipboardManager::class.java).primaryClip
            clipboardWasSaved = true
            assertTrue(host.onTextContextMenuItem(android.R.id.copy))
        }
        compose.waitUntil(5_000) { main { context.getSystemService(ClipboardManager::class.java).primaryClip
            ?.getItemAt(0)?.text?.toString() == "第一节\n\n隐藏正文。" } }
        assertTrue(main { host.bridge!!.session.isHeadingCollapsed(id) })
        compose.onNodeWithTag("markdown-note-done").performClick(); awaitReading()
        assertEquals(source, repository.find(formal.cardId, formal.cardVersion)?.markdown)
        assertEquals(formal.markdownRevision, repository.find(formal.cardId, formal.cardVersion)?.markdownRevision)
        assertTrue(main { host.bridge!!.session.isHeadingCollapsed(id) })
        main { visible.value = false }; compose.waitForIdle()
        main { compose.activity.viewModelStore.clear(); visible.value = true }; awaitReading()
        val reopened = native()
        assertTrue(main { reopened.text.contains("隐藏正文。") })
        val reopenedId = headingId(reopened, "第一节")
        assertFalse(main { reopened.bridge!!.session.isHeadingCollapsed(reopenedId) })
        assertNull(main { reopened.headingTriangleBounds() })
    }

    @Test fun editingCollapsedTitleImmediatelyExpandsAndAppliesFormatOnce() {
        val source = "# 主标题\n\n## 第一节\n\n隐藏正文。\n\n## 另一节\n\n尾段。"
        val (repository, formal) = repository(source)
        mount(repository, formal); awaitReading()
        compose.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        compose.tapNoteBodyToStartWriting()
        val host = native()
        awaitNativeEditing(host)
        val id = headingId(host, "第一节")
        main { host.bridge!!.hideIme() }
        tapHeading(host, "第一节")
        // The title can open the IME. Wait for its viewport to settle before
        // computing the coordinate and sending the gutter gesture.
        main { host.bridge!!.hideIme() }
        compose.waitUntil(5_000) { main { host.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == false } }
        tapTriangle(host)
        compose.waitUntil(5_000) { main { host.bridge!!.session.isHeadingCollapsed(id) } }
        assertFalse(main { host.text.contains("隐藏正文") })
        captureHeading("heading-edit-collapsed")
        main { val at = host.text.indexOf("第一节"); host.setSelection(at, at + 3) }
        compose.onNodeWithTag("markdown-note-format").performClick()
        compose.onNodeWithTag("markdown-note-format-italic").performClick()
        compose.waitUntil(5_000) { main { host.text.contains("隐藏正文") && host.bridge!!.session.source.contains("## *第一节*") } }
        assertEquals(source.replace("## 第一节", "## *第一节*"), main { host.bridge!!.session.source })
        assertEquals(1, main { host.bridge!!.session.historyStats.undoCount })
        assertFalse(main { host.bridge!!.session.isHeadingCollapsed(id) })
        compose.waitUntil(5_000) { main { host.headingTriangleAngle() == 90f } }
        captureHeading("heading-edit-after-format")
    }

    @Test fun darkTwoTimesHeadingCanCollapseAccessiblyAndRepeatedNativeInputOpensIt() {
        val source = "# 主标题\n\n## 第一节\n\n隐藏正文。"
        val (repository, formal) = repository(source)
        mount(repository, formal, dark = true, fontScale = 2f, reduced = true); awaitReading()
        val host = native()
        val id = headingId(host, "第一节")
        fun action(label: String) = main {
            host.createAccessibilityNodeInfo().actionList.single { it.label?.toString() == label }.id
        }
        val collapse = action("折叠 第一节")
        main { assertTrue(host.performAccessibilityAction(collapse, null)) }
        compose.waitUntil(5_000) { main { host.bridge!!.session.isHeadingCollapsed(id) } }
        assertEquals(collapse, action("展开 第一节"))
        tapHeading(host, "第一节")
        captureHeading("heading-read-dark-collapsed")
        compose.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing(); awaitNativeEditing(host)
        val end = main { host.text.indexOf("第一节") + "第一节".length }
        main { host.setSelection(end); host.text.insert(end, "甲"); host.setSelection(end + 1) }
        compose.waitUntil(5_000) { main { host.text.contains("隐藏正文。") && host.bridge!!.session.source.contains("第一节甲") } }
        main { host.text.insert(end + 1, "乙"); host.setSelection(end + 2) }
        compose.waitUntil(5_000) { main { host.bridge!!.session.source == source.replace("第一节", "第一节甲乙") } }
        assertFalse(main { host.bridge!!.session.isHeadingCollapsed(id) })
        assertFalse(main { host.bridge!!.hasRejectedInput })
    }

    @Test fun headingRotationFinishesBeforeTheBodyChanges() {
        org.junit.Assume.assumeTrue(android.animation.ValueAnimator.areAnimatorsEnabled())
        val source = "# 主标题\n\n## 第一节\n\n需要折叠的正文。\n\n## 另一节\n\n尾段。"
        val (repository, formal) = repository(source)
        mount(repository, formal); awaitReading()
        val host = native()
        val buffer = main { host.text }
        val id = headingId(host, "第一节")
        tapHeading(host, "第一节")
        val motionEvidence = org.json.JSONArray()
        for (collapse in listOf(true, false)) {
            val start = if (collapse) 90f else 0f
            val end = if (collapse) 0f else 90f
            val frames = mutableListOf<Triple<Long, Float, Boolean>>()
            val previous = main {
                val bridge = host.bridge!!
                val callback = bridge.onDraw
                bridge.onDraw = { version, generation ->
                    callback?.invoke(version, generation)
                    host.headingTriangleAngle()?.let { angle -> frames += Triple(android.os.SystemClock.elapsedRealtimeNanos(),
                        angle, !host.text.contains("需要折叠的正文")) }
                }
                callback
            }
            try {
                tapTriangle(host)
                compose.waitUntil(5_000) { main { frames.any { it.second == end && it.third == collapse } } }
                val observed = main { frames.toList() }
                val moving = observed.indexOfFirst { it.second != start }
                val effective = observed.indexOfFirst { it.third == collapse }
                val stopped = observed.indexOfFirst { it.second == end }
                assertTrue("Arrow must visibly move while old body is still painted: $observed", moving in 0 until effective)
                assertTrue("Terminal angle must be painted with the old body first: $observed", stopped in moving until effective)
                motionEvidence.put(org.json.JSONObject().put("collapse", collapse)
                    .put("bodyAfterMotionMs", (observed[effective].first - observed[moving].first) / 1e6)
                    .put("bodyAfterMotionEndMs", (observed[effective].first - observed[stopped].first) / 1e6))
            } finally { main { host.bridge!!.onDraw = previous } }
        }
        assertSame(buffer, main { host.text })
        assertEquals(source, main { host.bridge!!.session.source })
        assertFalse(main { host.bridge!!.session.isHeadingCollapsed(id) })
        assertEquals(0L, main { host.bridge!!.session.version })
        val run = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("noteEditorReportRun", "direct")!!
            .replace(Regex("[^A-Za-z0-9_-]"), "_")
        val folder = File(context.getExternalFilesDir(null), "note-editor-redesign/$run").apply { mkdirs() }
        File(folder, "heading-motion-order.json").writeText(motionEvidence.toString(2))
    }

    @Test fun secondFoldRequestBeforeTheFirstCommitKeepsTheFinalRequestedState() {
        val source = "# 主标题\n\n## 第一节\n\n需要保留的正文。"
        val (repository, formal) = repository(source)
        mount(repository, formal); awaitReading()
        val host = native()
        tapHeading(host, "第一节")
        val bridge = main { host.bridge!! }
        val id = headingId(host, "第一节")
        val projected = main { bridge.session.projection }
        main { bridge.requestHeadingToggle(id); bridge.requestHeadingToggle(id) }
        // A single UI turn delivers both intents; the obsolete first request must not commit.
        compose.waitForIdle()
        compose.waitUntil(5_000) { main { host.headingTriangleAngle() == 90f } }
        assertFalse(main { bridge.session.isHeadingCollapsed(id) })
        assertSame(projected, main { bridge.session.projection })
        assertTrue(main { host.text.contains("需要保留的正文") })
    }

    @Test fun transcriptBoundaryPerformanceEvidence() {
        val args = androidx.test.platform.app.InstrumentationRegistry.getArguments()
        val run = args.getString("headingBoundaryReport")
        org.junit.Assume.assumeTrue("Opt-in same-device boundary benchmark", !run.isNullOrBlank())
        val segments = (0 until 400).map { index -> TranscriptSegment(index * 5_000L, (index + 1) * 5_000L,
            "样本$index，此处为合成转录，用来记录滚动经过标题开头时的原生绘制。") }
        val metadata = card().copy(transcript = segments, videoDurationSeconds = 2_000).toNoteDocument()
        val raw = NoteMarkdownProjection.render(metadata)
        val at = raw.indexOf("## 转录全文")
        val prefix = raw.substring(0, at) + (0..38).joinToString("\n\n") { "章节前置样本" + it } + "\n\n"
        val source = prefix + raw.substring(at)
        val (repository, formal) = repository(source, metadata)
        mount(repository, formal); awaitReading()
        val host = native()
        // Expand while the target is still off-screen; recording the new display
        // list must not be held until it becomes one enormous scrolling draw.
        val id = headingId(host, "转录全文")
        repeat(2) { n ->
            main { host.bridge!!.requestHeadingToggle(id) }
            compose.waitUntil(12_000) { main { host.bridge!!.session.isHeadingCollapsed(id) == (n == 0) } }
            compose.waitForIdle()
        }
        val position = main {
            val title = host.text.indexOf("转录全文")
            val hit = host.text.indexOf("样本1，", title)
            val layout = host.layout
            check(hit >= 0)
            intArrayOf(layout.getLineTop(layout.getLineForOffset(title)), layout.getLineTop(layout.getLineForOffset(hit)),
                host.height - host.totalPaddingTop - host.totalPaddingBottom, host.width)
        }
        val address = main { IntArray(2).also(host::getLocationOnScreen) }
        val counts = main {
            val snapshot = host.bridge!!.session.captureSnapshot()
            val node = snapshot.projection.nodes.first { it.node.text.contains("样本0，") }
            intArrayOf(node.node.text.length, node.node.marks.size, snapshot.projection.nodes.size)
        }
        val metrics = java.util.Collections.synchronizedList(mutableListOf<LongArray>())
        val crossings = mutableListOf<LongArray>()
        val phase = java.util.concurrent.atomic.AtomicInteger(-1)
        val handler = android.os.HandlerThread("UAFrameSamples").apply { start() }
        val listener = android.view.Window.OnFrameMetricsAvailableListener { _, frame, dropped ->
            metrics.add(longArrayOf(phase.get().toLong(), frame.getMetric(android.view.FrameMetrics.INTENDED_VSYNC_TIMESTAMP),
                frame.getMetric(android.view.FrameMetrics.TOTAL_DURATION), frame.getMetric(android.view.FrameMetrics.DRAW_DURATION),
                frame.getMetric(android.view.FrameMetrics.LAYOUT_MEASURE_DURATION), frame.getMetric(android.view.FrameMetrics.DEADLINE), dropped.toLong()))
        }
        val window = compose.activity.window
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        try {
            main { window.addOnFrameMetricsAvailableListener(listener, android.os.Handler(handler.looper)) }
            for ((pass, threshold) in listOf(position[1] - position[2], position[1] - position[2], position[1], position[1]).withIndex()) {
                main { host.scrollTo(0, (threshold - 450).coerceAtLeast(0)) }
                android.os.SystemClock.sleep(450)
                main {
                    host.setOnScrollChangeListener { _, _, y, _, oldY ->
                        if (oldY < threshold && y >= threshold && phase.get() == pass) {
                            crossings.add(longArrayOf(pass.toLong(), android.os.SystemClock.elapsedRealtimeNanos(), y.toLong()))
                            android.os.Trace.beginSection("UA-transcript-cross:" + pass)
                            android.os.Trace.endSection()
                        }
                    }
                }
                phase.set(pass)
                val down = android.os.SystemClock.uptimeMillis()
                val x = address[0] + position[3] * .5f
                val start = address[1] + minOf( position[2] * .82f, 1500f)
                fun send(action: Int, y: Float) {
                    val event = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action, x, y, 0)
                    event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                    try { check(instrumentation.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
                }
                send(android.view.MotionEvent.ACTION_DOWN, start)
                for (i in 1..36) {
                    android.os.SystemClock.sleep(17)
                    send(android.view.MotionEvent.ACTION_MOVE, start - i * 22f)
                }
                android.os.SystemClock.sleep(120)
                send(android.view.MotionEvent.ACTION_UP, start - 36 * 22f)
                android.os.SystemClock.sleep(170)
                phase.set(-1)
            }
            assertTrue("At least one bottom-edge and one top-edge crossing needed: " + crossings.map { it[0] },
                crossings.any { it[0] < 2 } && crossings.any { it[0] >= 2 })
            val folder = File(context.getExternalFilesDir(null), "note-editor-redesign/" +
                checkNotNull(run).replace(Regex("[^A-Za-z0-9_-]"), "_")).apply { mkdirs() }
            val frames = synchronized(metrics) { metrics.toList() }
            val out = org.json.JSONObject().put("geometry", org.json.JSONArray(position.toList()))
                .put("nodeCharsMarksNodeCount", org.json.JSONArray(counts.toList()))
                .put("crossings", org.json.JSONArray(crossings.map { org.json.JSONArray(it.toList()) }))
                .put("frames", org.json.JSONArray(frames.map { org.json.JSONArray(it.toList()) }))
            File(folder, "heading-boundary-frames.json").writeText(out.toString())
            args.getString("headingMaxBoundaryDrawMs")?.toLong()?.let { budget ->
                val entering = crossings.filter { it[0] < 2 }
                val windowFrames = frames.filter { frame -> entering.any { it[0] == frame[0] &&
                    frame[1] - it[1] in -25_000_000L..85_000_000L } }
                assertTrue("Missing frames at the transcript entry", windowFrames.isNotEmpty())
                val worstMs = windowFrames.maxOf { it[3] } / 1e6
                assertTrue("Boundary draw $worstMs ms exceeds the replay budget $budget ms", worstMs < budget)
            }
        } finally {
            main { host.setOnScrollChangeListener(null); window.removeOnFrameMetricsAvailableListener(listener) }
            handler.quitSafely()
        }
    }


    private fun captureHeading(name: String) {
        val run = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("noteEditorReportRun", "direct")!!
            .replace(Regex("[^A-Za-z0-9_-]"), "_")
        val folder = File(context.getExternalFilesDir(null), "note-editor-redesign/$run").apply { mkdirs() }
        val image = checkNotNull(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try { File(folder, "$name.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
        finally { image.recycle() }
    }

    private fun headingId(host: NativeDocumentEditText, title: String): Long = main {
        host.bridge!!.session.navigationSnapshot().projection.nodes.single { it.node.text == title }.node.id
    }

    private fun tapHeading(host: NativeDocumentEditText, title: String, inRemainder: Boolean = false) {
        val position = main {
            val at = host.text.indexOf(title)
            check(at >= 0) { "Heading is not visible" }
            val line = host.layout.getLineForOffset(at)
            val x = if (inRemainder) host.width * .65f else host.totalPaddingLeft + host.layout.getPrimaryHorizontal(at) + 6f
            val y = host.totalPaddingTop - host.scrollY + (host.layout.getLineTop(line) + host.layout.getLineBottom(line)) / 2f
            check(y in 0f..host.height.toFloat()) { "Title is outside the viewport" }
            x to y
        }
        tapInHost(host, position.first, position.second)
    }

    private fun tapTriangle(host: NativeDocumentEditText) {
        compose.waitUntil(5_000) { main { host.headingTriangleBounds() != null } }
        // Allow ViewRoot to publish the new system-gesture exclusion rectangle.
        val traversal = java.util.concurrent.CountDownLatch(1)
        main { host.postOnAnimation { host.postOnAnimation { traversal.countDown() } } }
        assertTrue(traversal.await(2, java.util.concurrent.TimeUnit.SECONDS))
        val (x, y) = main {
            val bounds = checkNotNull(host.headingTriangleBounds())
            val where = IntArray(2).also(host::getLocationOnScreen)
            where[0] + bounds.centerX() to where[1] + bounds.centerY()
        }
        tapOnScreen(x, y)
    }

    private fun tapInHost(host: NativeDocumentEditText, x: Float, y: Float) {
        val where = main { IntArray(2).also(host::getLocationOnScreen) }
        tapOnScreen(where[0] + x, where[1] + y)
    }

    private fun tapOnScreen(x: Float, y: Float) {
        val clock = android.os.SystemClock.uptimeMillis()
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
            val event = android.view.MotionEvent.obtain(clock, android.os.SystemClock.uptimeMillis(), action,
                x, y, 0).apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
            try { assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
            if (action == android.view.MotionEvent.ACTION_DOWN) android.os.SystemClock.sleep(40)
        }
        compose.waitForIdle()
    }

    @Test fun wideTableHasAllCellsAndNodeSourceCancelReturnsToTheSameNativePosition() {
        val table = buildString {
            append("|A|B|C|D|E|F|G|H|\n|---|---|---|---|---|---|---|---|\n")
            repeat(14) { row -> append("|r${row}a|r${row}b|r${row}c|r${row}d|r${row}e|r${row}f|r${row}g|").append(if (row == 13) "LAST-CELL" else "r${row}h").append("|\n") }
        }.trimEnd()
        val source = "# 宽表\n\n$table\n\n末尾"
        val (repository, formal) = repository(source)
        mount(repository, formal); awaitReading()
        val native = native()
        val tableSourceStart = source.indexOf(table)
        main {
            val bridge = native.bridge!!
            val node = bridge.session.projection.nodes.single { it.node.atomic?.kind == "table" }
            assertEquals(tableSourceStart, node.node.start)
            val projected = bridge.session.projection.projectedOffset(tableSourceStart)
            assertTrue(projected in node.start until node.end)
            native.setSelection(projected)
            assertEquals("table", bridge.nodeAtSelection()?.atomic?.kind)
        }
        // Let TextView finish its own selection bring-into-view before recording
        // the viewport which the user actually has when opening a panel.
        compose.waitForIdle()
        android.os.SystemClock.sleep(150)
        val scrollBefore = main { native.scrollY }
        openMore("查看当前内容")
        compose.waitUntil(8_000) { compose.onAllNodesWithText("LAST-CELL").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("LAST-CELL").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("查看源码").performClick()
        compose.onNodeWithTag("markdown-note-source-panel").assertIsDisplayed()
        androidx.test.espresso.Espresso.onView(org.hamcrest.Matchers.allOf(
            androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom(android.widget.EditText::class.java),
            org.hamcrest.Matchers.not(androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom(NativeDocumentEditText::class.java)),
        )).check(androidx.test.espresso.assertion.ViewAssertions.matches(androidx.test.espresso.matcher.ViewMatchers.withText(table)))
        compose.onNodeWithText("取消").performClick(); awaitReading()
        assertEquals(source, main { native.bridge!!.session.source })
        try {
            compose.waitUntil(8_000) { main { kotlin.math.abs(native.scrollY - scrollBefore) <= native.lineHeight } }
        } catch (error: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("Viewport expected=$scrollBefore actual=${main { native.scrollY }} lineHeight=${main { native.lineHeight }}", error)
        }
        assertTrue("Panel return viewport expected=$scrollBefore actual=${main { native.scrollY }}",
            main { kotlin.math.abs(native.scrollY - scrollBefore) <= native.lineHeight })
        assertEquals(formal.markdownRevision, repository.find(formal.cardId, formal.cardVersion)?.markdownRevision)
    }

    @Test fun nativeHtmlPasteAndPlainPasteEachUndoOnceAndRestoreSystemClipboard() {
        val source = "# 粘贴\n\n起点\n\n"
        val (repository, formal) = repository(source)
        mount(repository, formal); awaitReading()
        compose.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        compose.tapNoteBodyToStartWriting()
        val native = native()
        val buffer = main { native.text }
        awaitNativeEditing(native)
        main { native.requestFocus(); native.bridge!!.hideIme() }
        compose.waitUntil(8_000) { main { native.hasWindowFocus() && native.isFocused } }
        main {
            val manager = context.getSystemService(ClipboardManager::class.java)
            savedClipboard = manager.primaryClip; clipboardWasSaved = true
            val html = "<h2>粘贴标题</h2><p><strong>粗体</strong> <a href='https://example.com'>链接</a></p><script>不能执行</script>"
            manager.setPrimaryClip(ClipData.newHtmlText("合成HTML", "粘贴标题\n粗体 链接", html))
            assertEquals(html, manager.primaryClip?.getItemAt(0)?.htmlText)
            native.setSelection(native.bridge!!.session.projection.projectedOffset(source.length))
            assertTrue(native.onTextContextMenuItem(android.R.id.paste))
        }
        compose.waitUntil(10_000) { main { native.bridge!!.session.source.contains("**粗体**") } }
        assertTrue(main { native.bridge!!.session.source.contains("[链接](https://example.com)") })
        assertFalse(main { native.bridge!!.session.source.contains("不能执行") })
        compose.onNodeWithTag("markdown-note-undo").performClick()
        compose.waitUntil(8_000) { main { native.bridge!!.session.source == source } }
        main {
            val manager = context.getSystemService(ClipboardManager::class.java)
            manager.setPrimaryClip(ClipData.newPlainText("合成纯文本", "# **literal** 😀"))
            assertEquals("# **literal** 😀", manager.primaryClip?.getItemAt(0)?.text?.toString())
            native.setSelection(native.bridge!!.session.projection.projectedOffset(source.length))
        }
        compose.onNodeWithTag("markdown-note-edit-more").performClick()
        compose.onNodeWithText("粘贴为纯文本").performScrollTo().performClick()
        compose.waitUntil(8_000) { main { native.text.endsWith("# **literal** 😀") } }
        assertEquals(source + "\\# \\*\\*literal\\*\\* 😀", main { native.bridge!!.session.source })
        compose.onNodeWithTag("markdown-note-undo").performClick()
        compose.waitUntil(8_000) { main { native.bridge!!.session.source == source } }
        assertSame(buffer, main { native.text })
        assertEquals(source, repository.find(formal.cardId, formal.cardVersion)?.markdown)
    }

    @Test fun lightProductionRouteAtTwoTimesTextAndReducedMotionKeepsNamedEqualTargets() = verifyGeometry(dark = false)
    @Test fun darkProductionRouteAtTwoTimesTextAndReducedMotionKeepsNamedEqualTargets() = verifyGeometry(dark = true)

    private fun verifyGeometry(dark: Boolean) {
        val (repository, formal) = repository("# 这是用于整屏居中省略验证的很长标题，正文仍完整\n\n完整正文")
        mount(repository, formal, dark, fontScale = 2f, reduced = true); awaitReading()
        val screen = compose.onNodeWithTag("markdown-note-screen").fetchSemanticsNode().boundsInRoot
        val title = compose.onNodeWithTag("markdown-note-title").fetchSemanticsNode().boundsInRoot
        assertTrue(kotlin.math.abs(screen.center.x - title.center.x) <= 1f)
        compose.onNodeWithContentDescription("更多").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        compose.tapNoteBodyToStartWriting()
        val native = native()
        awaitNativeEditing(native)
        main { native.bridge!!.hideIme() }
        compose.onNodeWithContentDescription("完成并保存").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithContentDescription("撤销").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithContentDescription("重做").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithContentDescription("大纲").assertIsDisplayed().assertIsEnabled()
        val toolbar = compose.onNodeWithTag("markdown-note-toolbar").fetchSemanticsNode().boundsInRoot
        val tags = listOf("markdown-note-insert", "markdown-note-format", "markdown-note-bold", "markdown-note-list",
            "markdown-note-task", "markdown-note-edit-more", "markdown-note-keyboard")
            .filter { compose.onAllNodesWithTag(it).fetchSemanticsNodes().isNotEmpty() }
        val widthDp = toolbar.width / compose.density.density
        val expectedTags = buildList {
            if (widthDp >= 192f) add("markdown-note-insert")
            add("markdown-note-format")
            if (widthDp >= 240f) add("markdown-note-bold")
            if (widthDp >= 288f) add("markdown-note-list")
            if (widthDp >= 336f) add("markdown-note-task")
            add("markdown-note-edit-more"); add("markdown-note-keyboard")
        }
        assertEquals(expectedTags, tags)
        compose.onNodeWithTag("markdown-note-italic").assertDoesNotExist()
        val targets = tags.map { compose.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot }
        val minimum = with(compose.density) { 48f * density }
        assertTrue(targets.size >= 3)
        targets.forEach { assertTrue(it.width + 1 >= minimum && it.height + 1 >= minimum); assertTrue(it.left >= toolbar.left - 1 && it.right <= toolbar.right + 1) }
        assertTrue(targets.maxOf { it.width } - targets.minOf { it.width } <= 1f)
        assertTrue(targets.zipWithNext().all { (left, right) -> left.right <= right.left + 1f })
        assertTrue(kotlin.math.abs(targets.last().right - toolbar.right) <= 1f)
        assertEquals(expectedNativeTextSizePx, main { native.textSize }, 0.5f)
        assertTrue(expectedNativeTextSizePx > baseNativeTextSizePx)
        compose.onNodeWithTag("markdown-note-format").performClick()
        compose.onNodeWithTag("markdown-note-format-italic").performScrollTo().assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("markdown-note-format").performClick()
        assertEquals(formal.markdown, repository.find(formal.cardId, formal.cardVersion)?.markdown)
    }

    private fun mount(repository: FileNoteContentRepository, formal: NoteContent, dark: Boolean = false, fontScale: Float = 1f, reduced: Boolean = false, visible: () -> Boolean = { true }) {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                val scaledSize = with(LocalDensity.current) { 17.sp.toPx() }
                val originalSize = with(Density(density.density, fontScale = 1f)) { 17.sp.toPx() }
                SideEffect { expectedNativeTextSizePx = scaledSize; baseNativeTextSizePx = originalSize }
                UnarchiveTheme(darkTheme = dark, motionPolicy = if (reduced) MotionPolicy.Reduced else MotionPolicy()) {
                    if (visible()) MarkdownNoteRoute(formal.cardId, formal.cardVersion, repository, onBack = {})
                }
            }
        }
    }
    private fun awaitReading() { compose.waitUntil(12_000) { compose.onAllNodesWithTag("markdown-note-edit").fetchSemanticsNodes().isNotEmpty() } }
    private fun awaitEditing() { compose.waitUntil(8_000) { compose.onAllNodesWithTag("markdown-note-done").fetchSemanticsNodes().isNotEmpty() } }
    private fun awaitNativeEditing(native: NativeDocumentEditText) = compose.waitUntil(8_000) {
        main { native.bridge?.let { it.editing && native.text.toString() == it.session.projection.text && !it.state.value.pending && !it.state.value.dirtyBuffer } == true }
    }
    private fun openMore(item: String) { compose.onNodeWithTag("markdown-note-more").performClick(); compose.onNodeWithText(item).performScrollTo().performClick() }
    private fun native(): NativeDocumentEditText = main { descendants(compose.activity.window.decorView).filterIsInstance<NativeDocumentEditText>().single() }
    private fun descendants(view: View): Sequence<View> = sequence { yield(view); if (view is ViewGroup) repeat(view.childCount) { yieldAll(descendants(view.getChildAt(it))) } }
    private fun <T> main(action: () -> T): T = compose.runOnIdle(action)
    private fun visible(native: NativeDocumentEditText, offset: Int): Boolean {
        val line = native.layout.getLineForOffset(offset)
        return native.layout.getLineBottom(line) > native.scrollY && native.layout.getLineTop(line) < native.scrollY + native.height
    }
    private fun repository(source: String, metadata: NoteDocument = card().toNoteDocument()): Pair<FileNoteContentRepository, NoteContent> {
        val content = NoteContent(metadata.cardId, metadata.generation.cardVersion, source, 0, metadata,
            createdAtEpochMs = 1_000, updatedAtEpochMs = 1_000)
        val repository = FileNoteContentRepository(root)
        assertTrue(repository.save(content).isComplete)
        return repository to checkNotNull(repository.find(content.cardId, content.cardVersion))
    }
    private fun card(withTranscript: Boolean = false) = KnowledgeCard(
        cardId = KnowledgeCardId("bilibili", "BV_navigation_synthetic"), cardVersion = "v1",
        canonicalUrl = "https://www.bilibili.com/video/BV_navigation_synthetic", title = "合成导航夹具",
        ownerName = "合成作者", videoDurationSeconds = 10, timingAccuracy = TranscriptTimingAccuracy.EXACT,
        transcript = if (withTranscript) listOf(TranscriptSegment(0, 5_000, "第一段转录"), TranscriptSegment(5_000, 10_000, "转录命中词完整保留")) else emptyList(),
        analysisState = CardStageState.SKIPPED, screenshotsState = CardStageState.SKIPPED,
        createdAtEpochMs = 1_000, updatedAtEpochMs = 1_000, markdown = "# 合成导航夹具",
    )
}
