package com.unarchive.android.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.unarchive.android.asr.TranscriptTimingAccuracy
import com.unarchive.android.card.CardStageState
import com.unarchive.android.card.FileNoteContentRepository
import com.unarchive.android.card.KnowledgeCard
import com.unarchive.android.card.KnowledgeCardId
import com.unarchive.android.card.NoteContent
import com.unarchive.android.card.toNoteDocument
import com.unarchive.android.editor.native.NativeDocumentEditText
import com.unarchive.android.editor.native.NativeDocumentSpans
import com.unarchive.android.editor.native.NoteScrollDiagnostics
import com.unarchive.android.editor.ui.MarkdownNoteRoute
import com.unarchive.android.ui.theme.UnarchiveTheme
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Real reading Route, disk repository and touchscreen events; no static chrome toggles. */
class NoteReadingScrollTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val root = File(context.cacheDir, "note-reading-scroll-${System.nanoTime()}")
    private val touches = mutableListOf<Touch>()

    @After fun removeOnlyTheSyntheticFixture() {
        touches.forEach { it.up() }
        compose.runOnUiThread {
            compose.activity.viewModelStore.clear()
        }
        check(root.canonicalPath.startsWith(context.cacheDir.canonicalPath + File.separator))
        root.deleteRecursively()
    }

    @Test fun realForwardAndBackwardDragsRetainTheTabStateWithoutBodyClearance() {
        val (repository, formal) = mount()
        val host = native()
        val bridge = main { checkNotNull(host.bridge) }
        val buffer = main { host.text }
        val bounds = nativeBounds(host)
        val initialSource = main { bridge.session.source }
        val initialVersion = main { bridge.session.version }
        val initialSetCount = main { bridge.documentSetCount }
        assertFalse(main { bridge.editing })
        assertEquals(0, main { host.scrollY })
        val forward = drag(host, forward = true)
        assertTrue("A real drag must move the reading viewport", main { host.scrollY > 0 })
        assertTrue(main { bridge.state.value.touchActive })
        compose.onNodeWithTag("markdown-note-expand-tools").assertIsDisplayed()
        assertEquals("The overlay must not reserve body clearance", bounds, nativeBounds(host))
        forward.up()
        compose.waitUntil(6_000) { main { !bridge.state.value.touchActive && !bridge.state.value.scrolling } }
        compose.onNodeWithTag("markdown-note-expand-tools").assertIsDisplayed()
        compose.onNodeWithTag("markdown-note-edit").assertDoesNotExist()
        val downScroll = main { host.scrollY }
        val backward = drag(host, forward = false)
        assertTrue("Reverse real touch must scroll back", main { host.scrollY < downScroll })
        compose.onNodeWithTag("markdown-note-edit").assertIsDisplayed()
        assertEquals(bounds, nativeBounds(host))
        backward.up()
        compose.waitUntil(6_000) { main { !bridge.state.value.touchActive && !bridge.state.value.scrolling } }
        compose.onNodeWithTag("markdown-note-edit").assertIsDisplayed()
        assertSame(host, native())
        assertSame(buffer, main { host.text })
        assertEquals(initialSetCount, main { bridge.documentSetCount })
        assertEquals(initialSource, main { bridge.session.source })
        assertEquals(initialVersion, main { bridge.session.version })
        assertEquals(formal.markdown, repository.find(formal.cardId, formal.cardVersion)?.markdown)
        assertEquals(formal.markdownRevision, repository.find(formal.cardId, formal.cardVersion)?.markdownRevision)
        evidence("reading-real-scroll", JSONObject().put("touchDragForwardBackward", true)
            .put("scrollAfterForwardPx", downScroll).put("scrollAfterBackwardPx", main { host.scrollY })
            .put("keptTabStateAfterReleaseAndSettle", true).put("sameBodyBounds", true)
            .put("sameNativeEditableAndSource", true).put("nativeFlingMeasured", false))
    }

    @Test fun realReadOnlyLongPressKeepsSelectionAndMoreStillEntersEditing() {
        val (repository, formal) = mount()
        val host = native()
        val bridge = main { checkNotNull(host.bridge) }
        val buffer = main { host.text }
        val bounds = nativeBounds(host)
        val point = main {
            val offset = host.text.indexOf("English") + 3
            check(offset >= 3)
            val line = host.layout.getLineForOffset(offset)
            val xy = IntArray(2).also(host::getLocationOnScreen)
            PointF(xy[0] + host.totalPaddingLeft + host.layout.getPrimaryHorizontal(offset) - host.scrollX,
                xy[1] + host.totalPaddingTop + (host.layout.getLineTop(line) + host.layout.getLineBottom(line)) / 2f - host.scrollY)
        }
        assertTrue("Long press is derived from a visible native word", bounds.contains(point.x.toInt(), point.y.toInt()))
        val stroke = Touch(point).also(touches::add)
        try {
            SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 250L)
        } finally { stroke.up() }
        compose.waitUntil(6_000) { main { host.selectionStart >= 0 && host.selectionEnd > host.selectionStart } }
        assertFalse(main { bridge.editing })
        val selected = main { host.selectionStart to host.selectionEnd }
        assertTrue(main { host.text.substring(selected.first, selected.second).contains("English") })
        // This regression is about native selection and the More fallback.
        // The right-edge tab replaced the old edit pill's transient hide rule.
        SystemClock.sleep(400)
        assertEquals(selected, main { host.selectionStart to host.selectionEnd })
        assertEquals(bounds, nativeBounds(host))
        compose.onNodeWithTag("markdown-note-more").performClick()
        compose.onNodeWithText("编辑笔记").performScrollTo().performClick()
        compose.waitUntil(6_000) { main { bridge.editing } &&
            compose.onAllNodesWithTag("markdown-note-done").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("markdown-note-done").assertIsDisplayed()
        assertSame(host, native())
        assertSame(buffer, main { host.text })
        assertEquals(formal.markdown, main { bridge.session.source })
        assertEquals(formal.markdownRevision, repository.find(formal.cardId, formal.cardVersion)?.markdownRevision)
        evidence("reading-real-selection", JSONObject().put("selectionSetProgrammatically", false)
            .put("readOnlyLongPressSelectedText", true).put("selectionSurvivedReleaseAndSettle", true)
            .put("moreBackupEnteredEditing", true).put("sameNativeEditableAndSource", true))
    }

    @Test fun aLateWideBitmapShrinkingTheDocumentDuringARealReadingFlingKeepsEveryFrameWithinCurrentBounds() {
        val source = buildString {
            append("English reading fling begins.\n\n")
            repeat(100) { append("第${it}段 阅读惯性边界合成正文，保留全部源文。\n\n") }
            repeat(5) { append("![late-wide-$it](assets/controlled-late-wide.png)\n\n") }
            append("完整末尾END")
        }
        val card = KnowledgeCard(KnowledgeCardId("bilibili", "BV_reading_shrink"), "v1",
            "https://www.bilibili.com/video/BV_reading_shrink", "阅读边界合成标题", "合成作者", 1,
            TranscriptTimingAccuracy.EXACT, emptyList(), analysisState = CardStageState.SKIPPED,
            screenshotsState = CardStageState.SKIPPED, createdAtEpochMs = 1000, updatedAtEpochMs = 1000, markdown = source)
        val formal = NoteContent(card.cardId, card.cardVersion, source, 0, card.toNoteDocument(),
            createdAtEpochMs = 1000, updatedAtEpochMs = 1000)
        val repository = FileNoteContentRepository(root)
        assertTrue(repository.save(formal).isComplete)
        compose.setContent { UnarchiveTheme { MarkdownNoteRoute(formal.cardId, formal.cardVersion, repository, {}) } }
        compose.waitUntil(10_000) { pillPresent() }
        val host = native()
        val bridge = main { checkNotNull(host.bridge) }
        val buffer = main { host.text }
        val setCount = main { bridge.documentSetCount }
        val version = main { bridge.session.version }
        val decodeGate = CompletableDeferred<Unit>()
        val decodeRequests = AtomicInteger()
        // The production VM/Route/native scroll stays real. Only the asynchronous
        // bitmap resolver is controlled to make layout shrink deterministic.
        main {
            bridge.resolveImage = { destination, _ ->
                check(destination == "assets/controlled-late-wide.png")
                decodeRequests.incrementAndGet()
                decodeGate.await()
                Bitmap.createBitmap(1200, 40, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
            }
        }
        val originalMaximum = main { maximum(host) }
        assertTrue(originalMaximum > main { host.height * 2 })
        // Initial placement is preparation. The measured forward movement and
        // post-release inertia below come exclusively from real touch input.
        main { host.scrollTo(0, (originalMaximum - host.height * 1.2f).toInt().coerceAtLeast(0)); host.postInvalidateOnAnimation() }
        compose.waitUntil(6_000) { decodeRequests.get() > 0 }
        assertFalse(decodeGate.isCompleted)
        val releaseY = AtomicInteger(-1)
        val postReleaseMotion = AtomicInteger()
        val shrunkFrames = AtomicInteger()
        val smallestMaximum = AtomicInteger(originalMaximum)
        val boundFailure = AtomicReference<String?>()
        val previousDraw = main { bridge.onDraw }
        val listener: (Long, Long) -> Unit = { accepted, generation ->
            previousDraw?.invoke(accepted, generation)
            val y = host.scrollY
            if (releaseY.get() >= 0 && y != releaseY.get() && !decodeGate.isCompleted) {
                postReleaseMotion.incrementAndGet()
                // Complete only after a native frame proves motion after UP.
                // This resumes the waiting decoder off Main; no fake layout edit.
                decodeGate.complete(Unit)
            }
            val currentMaximum = maximum(host)
            smallestMaximum.accumulateAndGet(currentMaximum, ::minOf)
            if (currentMaximum < originalMaximum) {
                shrunkFrames.incrementAndGet()
                if (y !in 0..currentMaximum)
                    boundFailure.compareAndSet(null, "scrollY=$y exceeds current max=$currentMaximum (old=$originalMaximum)")
            }
        }
        main { bridge.onDraw = listener }
        try {
            val bounds = nativeBounds(host)
            val from = PointF(bounds.left + bounds.width() * .61f, bounds.top + bounds.height() * .76f)
            val to = PointF(from.x, bounds.top + bounds.height() * .24f)
            val before = main { host.scrollY }
            val touch = Touch(from).also(touches::add)
            repeat(8) { index ->
                SystemClock.sleep(12)
                touch.move(PointF(from.x, from.y + (to.y - from.y) * ((index + 1) / 8f)))
            }
            // Capture directly on Main without an idle wait that could age the
            // velocity history before the final real UP.
            compose.runOnUiThread { releaseY.set(host.scrollY) }
            touch.up()
            assertTrue("The real fast drag must move before UP", releaseY.get() > before)
            compose.waitUntil(8_000) { postReleaseMotion.get() > 0 && shrunkFrames.get() > 0 || boundFailure.get() != null }
            boundFailure.get()?.let { fail(it) }
            assertTrue("A real native fling must move after touch release", postReleaseMotion.get() > 0)
            assertTrue("A late bitmap must really shrink the laid out document", smallestMaximum.get() < originalMaximum)
            compose.waitUntil(8_000) { main { !bridge.state.value.scrolling && !bridge.state.value.touchActive } }
            main {
                assertTrue(host.scrollY in 0..maximum(host))
                assertFalse(host.hasSelection())
                assertTrue(host.selectionStart in 0..host.length() && host.selectionEnd in 0..host.length())
                assertSame(buffer, host.text)
                assertEquals(setCount, bridge.documentSetCount)
                assertEquals(source, bridge.session.source)
                assertEquals(version, bridge.session.version)
            }
            assertSame(host, native())
            assertEquals(source, repository.find(formal.cardId, formal.cardVersion)?.markdown)
            assertEquals(0L, repository.find(formal.cardId, formal.cardVersion)?.markdownRevision)
            evidence("reading-fling-current-bound", JSONObject().put("realTouchFling", true)
                .put("observedPostReleaseMotionBeforeDecode", true).put("originalMaximumPx", originalMaximum)
                .put("smallestMaximumPx", smallestMaximum.get()).put("framesAfterActualShrink", shrunkFrames.get())
                .put("everyShrunkFrameWithinCurrentBounds", true).put("sameNativeEditableAndSource", true)
                .put("safeCollapsedSelection", true).put("imageImportOrExportTested", false))
        } finally {
            decodeGate.complete(Unit)
            compose.runOnUiThread { if (bridge.onDraw === listener) bridge.onDraw = previousDraw }
        }
    }

    @Test fun repeatedSlowReadingDragsKeepViewportAndSelectionInPlainText() = repeatedSlowReadingDrags(withImage = false)

    @Test fun repeatedSlowFocusedReadingDragsKeepViewportAndSelectionInPlainText() =
        repeatedSlowReadingDrags(withImage = false, focusBefore = true)

    @Test fun repeatedSlowReadingDragsKeepViewportAndSelectionAcrossImageLayout() =
        repeatedSlowReadingDrags(withImage = true, focusBefore = true)

    private fun repeatedSlowReadingDrags(withImage: Boolean, focusBefore: Boolean = false) {
        val source = buildString {
            append("# 合成多轮慢拖\n\n")
            repeat(100) { index ->
                if (index == 23) {
                    append("## 滚过这一处标题\n\n")
                    if (withImage) append("![合成图片](assets/repeated-drag.png)\n\n")
                }
                append("第${index}段，这是一行用于慢拖及换手的合成文字。\n\n")
            }
        }
        mount(source)
        val host = native()
        val bridge = main { checkNotNull(host.bridge) }
        val bounds = nativeBounds(host)
        val buffer = main { host.text }
        assertEquals(0, main { host.scrollY })
        assertFalse(main { host.hasFocus() })
        if (focusBefore) {
            val point = PointF(bounds.left + bounds.width() * .24f, bounds.top + bounds.height() * .62f)
            Touch(point).also(touches::add).up()
            compose.waitUntil(5_000) { main { host.hasFocus() && host.selectionStart > 0 && host.selectionStart == host.selectionEnd } }
        }
        val initial = main { bridge.sourceSelection() }
        val decodeGate = CompletableDeferred<Unit>()
        val requests = AtomicInteger()
        val bitmap = if (withImage) Bitmap.createBitmap(480, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) } else null
        if (withImage) main {
            bridge.resolveImage = { destination, _ ->
                check(destination == "assets/repeated-drag.png")
                requests.incrementAndGet()
                decodeGate.await()
                bitmap
            }
        }
        val positions = org.json.JSONArray()
        var sawImageOnScreen = false
        var releaseDrag = -1
        val lane = if (withImage) "chart" else if (focusBefore) "focused-text" else "text"
        main { NoteScrollDiagnostics.start() }
        val exported = try {
            repeat(4) { index ->
                val startY = main { host.scrollY }
                val down = PointF(bounds.left + bounds.width() * .44f, bounds.top + bounds.height() * .84f)
                val touch = Touch(down).also(touches::add)
                repeat(28) { step ->
                    SystemClock.sleep(45)
                    val fraction = (step + 1) / 28f
                    touch.move(PointF(down.x + bounds.width() * .15f * fraction, down.y - bounds.height() * .64f * fraction))
                    if (withImage && index > 0 && requests.get() > 0 && releaseDrag < 0) {
                        val nowVisible = main {
                            val layout = host.layout
                            val atom = buffer.getSpans(0, buffer.length, NativeDocumentSpans.OwnedAtomic::class.java).single { it.node.kind == "image" }
                            val lineTop = layout.getLineTop(layout.getLineForOffset(buffer.getSpanStart(atom)))
                            lineTop + host.totalPaddingTop - host.scrollY in bounds.height() / 8 until bounds.height() * 3 / 4
                        }
                        if (nowVisible) {
                            releaseDrag = index + 1
                            decodeGate.complete(Unit)
                            capture("$lane-bitmap", bounds, requireRed = true)
                            sawImageOnScreen = true
                        }
                    }
                }
                val releaseY = main { host.scrollY }
                val before = main { bridge.sourceSelection() }
                touch.up()
                // Wait for the platform UP/focus/caret work, as in the user capture.
                SystemClock.sleep(330)
                val after = main { bridge.sourceSelection() }
                positions.put(JSONObject().put("startY", startY).put("releaseY", releaseY).put("settledY", main { host.scrollY })
                    .put("selectionBeforeUp", before.focus).put("selectionAfterUp", after.focus)
                    .put("focusAfterUp", main { host.hasFocus() }))
            }
            main { NoteScrollDiagnostics.stop(); NoteScrollDiagnostics.exportLines() }
        } finally {
            decodeGate.complete(Unit)
            val results = main { NoteScrollDiagnostics.stop(); NoteScrollDiagnostics.exportLines().also { NoteScrollDiagnostics.clear() } }
            File(evidenceFolder(), "repeated-$lane.jsonl").writeText(results.joinToString("\n"))
            File(evidenceFolder(), "repeated-$lane-positions.json").writeText(JSONObject().put("drags", positions)
                .put("requestedImage", withImage).put("imageReleaseDrag", releaseDrag).put("sawImagePixels", sawImageOnScreen).toString(2))
        }
        val events = exported.drop(1).map(::JSONObject)
        val retreats = events.filter { it.optString("event") == "scroll" && it.optInt("expectedScrollDirection") == 1 &&
            it.optInt("beforeY") - it.optInt("afterY") >= 80 }
        val selectionChanges = events.filter { it.optString("event") == "selection" }
        assertTrue("Unexpected backward scrolls: ${retreats.map { it.optInt("beforeY") to it.optInt("afterY") }}; UPs: $positions",
            retreats.isEmpty())
        assertTrue("Scrolling must not rewrite the native reading selection: $positions", selectionChanges.isEmpty())
        for (i in 0 until positions.length()) {
            val position = positions.getJSONObject(i)
            assertTrue(position.getInt("releaseY") > position.getInt("startY"))
            assertTrue(position.getInt("settledY") >= position.getInt("releaseY") - 24)
        }
        if (withImage) {
            assertTrue("Image must really publish during a later drag and appear on the physical display", releaseDrag > 1 && sawImageOnScreen)
            assertTrue(events.any { it.optString("cause") == "ImageRequestedLayout" })
        } else assertTrue(events.none { it.optString("cause") == "ImageRequestedLayout" })
        main {
            assertEquals(initial, bridge.sourceSelection())
            assertSame(buffer, host.text)
            assertEquals(source, bridge.session.source)
            assertEquals(0L, bridge.session.version)
        }
    }

    @Test fun scrollDiagnosticsCapturesSmallOpposingJumpButNotAnIntentionalFingerReversal() {
        mount()
        val host = native()
        val bounds = nativeBounds(host)
        main { NoteScrollDiagnostics.start() }
        val recorded = try {
            val down = PointF(bounds.exactCenterX().toFloat(), bounds.top + bounds.height() * .79f)
            val touch = Touch(down).also(touches::add)
            val step = bounds.height() * .06f
            for (i in 1..7) {
                SystemClock.sleep(35)
                touch.move(PointF(down.x, down.y - i * step))
            }
            main {
                val jump = bounds.height() / 5
                assertTrue(host.scrollY > jump)
                // A known programmatic control to exercise the production trace;
                // it does not stand in for the root cause of the user's jump.
                host.scrollTo(0, host.scrollY - jump)
                host.scrollTo(0, host.scrollY - jump / 2)
            }
            val beforeReverse = main { host.scrollY }
            touch.move(PointF(down.x, down.y - 4 * step))
            assertTrue("An intentional direction reversal must still scroll backward", main { host.scrollY < beforeReverse })
            touch.up()
            main { NoteScrollDiagnostics.stop(); NoteScrollDiagnostics.exportLines() }
        } finally {
            main { NoteScrollDiagnostics.stop(); NoteScrollDiagnostics.clear() }
        }
        File(evidenceFolder(), "opposing-scroll-control.jsonl").writeText(recorded.joinToString("\n"))
        val samples = recorded.drop(1).map(::JSONObject)
        val tagged = samples.filter { it.optString("stackReason") == "opposes_body_drag" }
        assertEquals(1, tagged.size)
        assertTrue(tagged.single().getString("callSite").contains("View.scrollTo"))
        assertTrue(samples.any { it.optString("cause") == "BodyTouch" && it.optInt("expectedScrollDirection") == -1 &&
            it.optInt("afterY") < it.optInt("beforeY") && !it.has("stackReason") })
        val header = JSONObject(recorded.first())
        assertEquals(1, header.getInt("stackSamples"))
        assertEquals(1, header.getInt("stackThrottled"))
    }

    @Test fun aBitmapArrivingDuringSlowReadingDragDoesNotFollowTheOffscreenSelection() = lateImageDuringSlowDrag(editing = false)

    @Test fun editingBodyFlingsAfterFastReleaseWithIme() = editingFling(ime = true)
    @Test fun editingBodyFlingsAfterFastReleaseWithoutIme() = editingFling(ime = false)
    @Test fun selectedImageAndAdjacentCaretsCanLeaveEditingViewportWithIme() = editingImageExit(ime = true)
    @Test fun selectedImageAndAdjacentCaretsCanLeaveEditingViewportWithoutIme() = editingImageExit(ime = false)

    private fun startEditing(host: NativeDocumentEditText, ime: Boolean): com.unarchive.android.editor.native.NativeEditorBridge {
        val bridge = main { checkNotNull(host.bridge) }
        compose.onNodeWithTag("markdown-note-edit").performClick()
        compose.waitUntil(8_000) { main { bridge.editing && keyboardVisible(host) } }
        if (!ime) {
            main { bridge.hideIme() }
            compose.waitUntil(8_000) { main { !keyboardVisible(host) } }
            // Framework insets can become invisible before the OEM hide animation
            // relinquishes the touch surface. Wait for the test precondition only.
            InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(350, 4_000)
        }
        compose.waitForIdle()
        return bridge
    }

    private fun keyboardVisible(host: NativeDocumentEditText) =
        host.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true

    private fun bodyPoint(host: NativeDocumentEditText, x: Float, y: Float): PointF = main {
        val at = IntArray(2).also(host::getLocationOnScreen)
        val window = compose.activity.windowManager.currentWindowMetrics.bounds
        val keyboard = host.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.ime())?.bottom ?: 0
        val usable = minOf(host.height, window.bottom - keyboard - at[1])
        check(usable > 300)
        PointF(at[0] + host.width * x, at[1] + usable * y)
    }

    private fun editingFling(ime: Boolean) {
        val (repository, note) = mount()
        val host = native()
        val bridge = startEditing(host, ime)
        val buffer = main { host.text }
        val selection = main { host.selectionStart to host.selectionEnd }
        val samples = org.json.JSONArray()
        val lane = "editing-fling-${if (ime) "ime" else "no-ime"}"
        main { NoteScrollDiagnostics.start() }
        try {
            val from = bodyPoint(host, .54f, .80f)
            val to = bodyPoint(host, .54f, .35f)
            val before = main { host.scrollY }
            val fast = Touch(from).also(touches::add)
            repeat(7) { i ->
                SystemClock.sleep(9)
                fast.move(PointF(from.x, from.y + (to.y - from.y) * (i + 1) / 7))
            }
            fun position(): Int {
                // Compose idle waits for the fling to finish. Sample on main
                // directly so the second DOWN genuinely interrupts motion.
                var y = 0
                InstrumentationRegistry.getInstrumentation().runOnMainSync { y = host.scrollY }
                return y
            }
            val released = position()
            fast.up()
            repeat(4) { SystemClock.sleep(16); samples.put(position()) }
            val interrupt = Touch(from).also(touches::add)
            val stopped = position()
            SystemClock.sleep(135)
            val still = position()
            val interrupted = main {
                NoteScrollDiagnostics.exportLines().map(::JSONObject).any {
                    it.optString("cause") == "EditingFling" && it.optString("event") == "fling_interrupted" && it.optInt("gesture") == 1
                }
            }
            interrupt.cancel()
            val slow = Touch(from).also(touches::add)
            repeat(15) { i ->
                SystemClock.sleep(23)
                slow.move(PointF(from.x, from.y + (to.y - from.y) * (i + 1) / 15))
            }
            SystemClock.sleep(175) // The finger has stopped before lift.
            val slowRelease = main { host.scrollY }
            slow.up()
            SystemClock.sleep(180)
            val slowEnd = main { host.scrollY }
            File(evidenceFolder(), "$lane.json").writeText(JSONObject().put("before", before).put("release", released)
                .put("afterRelease", samples).put("interrupt", stopped).put("afterInterrupt", still)
                .put("slowRelease", slowRelease).put("slowEnd", slowEnd).put("ime", ime).put("interruptedActiveFling", interrupted).toString(2))
            assertTrue("Drag must travel before release", released > before + 100)
            val tail = (0 until samples.length()).map(samples::getInt)
            assertTrue("No same-direction motion after release: $released → $tail", tail.last() > released + 40)
            assertTrue((listOf(released) + tail).zipWithNext().all { (a, b) -> b >= a })
            assertTrue("A second DOWN actually interrupted live inertia", interrupted)
            assertEquals("A second touch stops the fling", stopped, still)
            assertTrue(slowRelease > still + 100)
            assertEquals("A stationary lift must not coast", slowRelease, slowEnd)
            assertEquals(selection, main { host.selectionStart to host.selectionEnd })
            assertEquals(ime, main { keyboardVisible(host) })
            assertSame(buffer, main { host.text })
            assertEquals(note.markdown, main { bridge.session.source })
            assertEquals(note.markdown, repository.find(note.cardId, note.cardVersion)?.markdown)
            if (ime) {
                // Explicit typing still owns the caret after it was scrolled offscreen.
                val inserted = "继续编辑"
                main {
                    val connection = checkNotNull(host.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
                    assertTrue(connection.commitText(inserted, 1))
                }
                compose.waitUntil(6_000) { main {
                    bridge.session.source.contains(inserted) && host.scrollY == 0 && host.selectionStart > selection.first
                } }
                assertSame(buffer, main { host.text })
            } else {
                // A deliberate reveal may move the unchanged offscreen caret into view.
                main { bridge.revealSourceOffset(0) }
                compose.waitUntil(6_000) { main { host.scrollY == 0 } }
                val max = maximum(host)
                // Arrange the tail fixture; the actual transition to the bound
                // must still come from a fast drag and its inertia.
                main { host.scrollTo(0, max - 375) }
                val nearEnd = Touch(from).also(touches::add)
                repeat(5) { i ->
                    SystemClock.sleep(8)
                    nearEnd.move(PointF(from.x, from.y - 50f * (i + 1)))
                }
                val nearRelease = position()
                nearEnd.up()
                assertTrue("Fixture should leave room for inertia at UP: $nearRelease/$max", nearRelease in (max - 300) until max)
                val tailPositions = List(12) { SystemClock.sleep(16); position() }
                assertTrue("No replay beyond the document bound: $tailPositions", tailPositions.all { it in nearRelease..max })
                assertEquals("Fling settles at the document end", max, main { host.scrollY })
                evidence("editing-fling-boundary", JSONObject().put("releaseY", nearRelease).put("maximumY", max)
                    .put("postRelease", org.json.JSONArray(tailPositions)))
            }
        } finally { writeScrollTrace(lane) }
    }

    @Test fun editingImageMayFinishDecodingAfterSelectedImageLeavesViewport() = editingImageExit(ime = true, lateDecode = true)
    @Test fun editingImageMayFinishDecodingAfterDragRelease() = editingImageExit(ime = true, lateDecode = true, afterRelease = true)

    private fun editingImageExit(ime: Boolean, lateDecode: Boolean = false, afterRelease: Boolean = false) {
        val source = buildString {
            append("# 合成图片视口\n\n")
            repeat(25) { append("图前第$it 段。\n\n") }
            append("![合成图片](assets/scroll-exit.png)\n\n")
            repeat(250) { append("图后第$it 段，仅用于真实触摸上下滚动。\n\n") }
        }
        mount(source)
        val host = native()
        val bridge = startEditing(host, ime)
        val buffer = main { host.text }
        val image = Bitmap.createBitmap(600, 180, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val decodeGate = CompletableDeferred<Unit>()
        val decodeStarted = AtomicInteger()
        if (!lateDecode) decodeGate.complete(Unit)
        val atom = main {
            bridge.resolveImage = { path, _ ->
                check(path == "assets/scroll-exit.png")
                decodeStarted.incrementAndGet()
                decodeGate.await()
                image
            }
            buffer.getSpans(0, buffer.length, NativeDocumentSpans.OwnedAtomic::class.java).single { it.node.kind == "image" }
        }
        fun selectedRange() = main { host.selectionStart to host.selectionEnd }
        fun imageBottomOnMain() = host.layout.getLineBottom(host.layout.getLineForOffset(buffer.getSpanStart(atom))) + host.totalPaddingTop
        fun imageBottom() = main { imageBottomOnMain() }
        val lane = "editing-image-exit-${if (ime) "ime" else "no-ime"}" + when {
            afterRelease -> "-decoding-post-release"
            lateDecode -> "-decoding"
            else -> ""
        }
        val report = org.json.JSONArray()
        val violations = mutableListOf<String>()
        val from = bodyPoint(host, .56f, .80f)
        val to = bodyPoint(host, .56f, .19f)
        val start = main { buffer.getSpanStart(atom) }
        val end = main { buffer.getSpanEnd(atom) }
        val ranges = listOf("selected" to (start to end), "before" to (start to start), "after" to (end to end))
        (if (lateDecode) ranges.take(1) else ranges).forEach { (name, range) ->
            main {
                host.setSelection(range.first, range.second)
                host.bringPointIntoView(range.second)
                host.scrollTo(0, (imageBottomOnMain() - 360).coerceAtLeast(0))
                host.postInvalidateOnAnimation()
            }
            if (lateDecode) {
                compose.waitUntil(6_000) { decodeStarted.get() > 0 }
                assertNull(main { atom.bitmap })
            } else compose.waitUntil(6_000) { main { atom.bitmap === image } }
            compose.waitForIdle()
            main { host.scrollTo(0, imageBottomOnMain() - 360) }
            val before = main { host.scrollY }
            assertEquals(range, selectedRange())
            if (name == "selected" && !lateDecode) saveEditingViewport("$lane-before")
            var tracked = before
            val moves = org.json.JSONArray()
            val follow = org.json.JSONArray()
            var leftScreen = false
            var refreshY: Int? = null
            main { NoteScrollDiagnostics.start() }
            fun publishDecodedImage(y: Int) {
                decodeGate.complete(Unit)
                // The suspended decoder publishes via the original bridge path,
                // without injecting any direct caret-reveal calls.
                compose.waitUntil(4_000) { imageBottom() < y - 65 && main {
                    NoteScrollDiagnostics.exportLines().any { it.contains("ImageRequestedLayout") }
                } }
                refreshY = main { host.scrollY }
                if (checkNotNull(refreshY) < y - 24) violations += "$name decode after exit $y → $refreshY"
            }
            try {
                val touch = Touch(from).also(touches::add)
                repeat(24) { i ->
                    SystemClock.sleep(22)
                    touch.move(PointF(from.x, from.y + (to.y - from.y) * (i + 1) / 24))
                    val y = main { host.scrollY }
                    moves.put(y)
                    if (y < tracked - 24) violations += "$name MOVE $tracked → $y"
                    tracked = y
                    leftScreen = leftScreen || y > imageBottom() + 16
                    if (lateDecode && !afterRelease && !decodeGate.isCompleted && leftScreen) publishDecodedImage(y)
                }
                SystemClock.sleep(160)
                touch.up()
                if (afterRelease) {
                    assertTrue("Fixture must move the pending image offscreen", leftScreen)
                    publishDecodedImage(tracked)
                }
                repeat(10) { SystemClock.sleep(22); follow.put(main { host.scrollY }) }
                if ((0 until follow.length()).any { follow.getInt(it) < tracked - 24 }) violations += "$name UP $tracked → $follow"
                if (!leftScreen) violations += "$name image never left viewport ($before vs $moves, image bottom ${imageBottom()})"
                if (selectedRange() != range) violations += "$name selection moved: $range → ${selectedRange()}"
                if (main { keyboardVisible(host) } != ime) violations += "$name keyboard changed"
                if (name == "selected" && !lateDecode) saveEditingViewport("$lane-after")
            } finally {
                decodeGate.complete(Unit)
                writeScrollTrace("$lane-$name")
                report.put(JSONObject().put("range", name).put("initialScroll", before).put("moves", moves)
                    .put("postRelease", follow).put("leftScreen", leftScreen).put("imageBottom", imageBottom())
                    .put("refreshY", refreshY))
            }
        }
        File(evidenceFolder(), "$lane.json").writeText(JSONObject().put("lanes", report).put("violations", org.json.JSONArray(violations)).toString(2))
        assertEquals(source, main { bridge.session.source })
        assertSame(buffer, main { host.text })
        assertTrue(violations.joinToString("; "), violations.isEmpty())
    }

    private fun saveEditingViewport(name: String) {
        if (InstrumentationRegistry.getArguments().getString("noteEditorReportRun") == null) return
        val shot = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try { File(evidenceFolder(), "$name.png").outputStream().use { check(shot.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { shot.recycle() }
    }

    private fun writeScrollTrace(lane: String) {
        val lines = main { NoteScrollDiagnostics.stop(); NoteScrollDiagnostics.exportLines().also { NoteScrollDiagnostics.clear() } }
        File(evidenceFolder(), "$lane.jsonl").writeText(lines.joinToString("\n"))
    }

    @Test fun aBitmapArrivingDuringSlowEditingDragDoesNotFollowTheOffscreenCaret() = lateImageDuringSlowDrag(editing = true)

    private fun lateImageDuringSlowDrag(editing: Boolean) {
        val source = buildString {
            append("# 合成图文慢拖\n\n")
            repeat(28) { append("第${it}段，慢拖过程中保持正文跟手。\n\n") }
            append("## 图片附近的合成标题\n\n![合成图片](assets/drag-refresh.png)\n\n")
            repeat(35) { append("图后第${it}段，源文和选区不应该随图片刷新而改变。\n\n") }
        }
        mount(source)
        val host = native()
        val bridge = main { checkNotNull(host.bridge) }
        if (editing) {
            compose.onNodeWithTag("markdown-note-edit").performClick()
            compose.waitUntil(8_000) { main { bridge.editing && host.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true } }
        }
        val bounds = main {
            val at = IntArray(2).also(host::getLocationOnScreen)
            val window = compose.activity.windowManager.currentWindowMetrics.bounds
            val ime = host.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.ime())?.bottom ?: 0
            Rect(at[0], at[1], at[0] + host.width, minOf(at[1] + host.height, window.bottom - ime))
        }
        assertTrue("Only inject into the unobstructed document viewport", bounds.height() > 300)
        val gate = CompletableDeferred<Unit>()
        val requests = AtomicInteger()
        val bitmap = Bitmap.createBitmap(480, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val buffer = main { host.text }
        val initialSelection = main { bridge.sourceSelection() }
        val version = main { bridge.session.version }
        val startPlacement = main {
            val atom = buffer.getSpans(0, buffer.length, NativeDocumentSpans.OwnedAtomic::class.java).single { it.node.kind == "image" }
            val layout = host.layout
            val imageY = layout.getLineTop(layout.getLineForOffset(buffer.getSpanStart(atom)))
            // Fixture positioning only. Every change after DOWN is produced by real
            // input and an asynchronously published bitmap, not by test scrollTo.
            // The AndroidView can extend below the IME even when the physical
            // viewport is smaller. Place against the unobstructed screen region.
            val y = (imageY - bounds.height() * 1.24f).toInt().coerceAtLeast(0)
            host.scrollTo(0, y)
            host.postInvalidateOnAnimation()
            bridge.resolveImage = { destination, _ ->
                check(destination == "assets/drag-refresh.png")
                requests.incrementAndGet()
                gate.await()
                bitmap
            }
            y
        }
        compose.waitForIdle()
        assertTrue("Image initially below the viewport: y=$startPlacement", startPlacement > 0)
        // An overlay IME may allow an early decode request from native layout;
        // publication stays blocked until the real gesture reaches the image.
        assertFalse(gate.isCompleted)
        val lane = if (editing) "editing" else "reading"
        var before = -1
        var after = -1
        var continued = -1
        var passed = false
        main { NoteScrollDiagnostics.start() }
        try {
            val down = PointF(bounds.left + bounds.width() * .60f, bounds.top + bounds.height() * .83f)
            val touch = Touch(down).also(touches::add)
            repeat(28) { step ->
                SystemClock.sleep(48)
                touch.move(PointF(down.x, down.y - bounds.height() * .66f * (step + 1) / 28))
            }
            compose.waitUntil(6_000) { requests.get() > 0 }
            before = main { host.scrollY }
            assertTrue("Drag must reach the image ($startPlacement → $before)", before > startPlacement + bounds.height() / 2)
            assertTrue(main { bridge.state.value.touchActive && host.selectionStart == 0 && host.selectionEnd == 0 })
            main {
                val atom = buffer.getSpans(0, buffer.length, NativeDocumentSpans.OwnedAtomic::class.java).single { it.node.kind == "image" }
                val offset = buffer.getSpanStart(atom)
                val imageTop = host.layout.getLineTop(host.layout.getLineForOffset(offset)) + host.totalPaddingTop - host.scrollY
                assertTrue("Synthetic image is actually inside the unobstructed viewport: $imageTop", imageTop in 0 until bounds.height())
                assertNull(atom.bitmap)
            }
            capture("$lane-before", bounds, requireRed = false)
            gate.complete(Unit)
            compose.waitUntil(6_000) { main {
                buffer.getSpans(0, buffer.length, NativeDocumentSpans.OwnedAtomic::class.java).any { it.bitmap === bitmap }
            } }
            compose.waitForIdle()
            after = main { host.scrollY }
            assertTrue("Finger still down when image layout finishes", main { bridge.state.value.touchActive })
            capture("$lane-after", bounds, requireRed = false)
            assertTrue("Image reflow stole the browsing viewport: $before → $after", kotlin.math.abs(after - before) <= 24)
            continued = after
            for (distance in listOf(.69f, .72f, .75f)) {
                touch.move(PointF(down.x, down.y - bounds.height() * distance))
                val next = main { host.scrollY }
                assertTrue("Viewport must continue following the same finger: $continued → $next", next > continued)
                continued = next
            }
            touch.up()
            compose.waitForIdle()
            assertTrue("Release cannot pull back to the offscreen caret", main { host.scrollY >= continued - 24 })
            capture("$lane-after", bounds, requireRed = true)
            main {
                assertSame(buffer, host.text)
                assertEquals(source, bridge.session.source)
                assertEquals(version, bridge.session.version)
                assertEquals(initialSelection, bridge.sourceSelection())
            }
            passed = true
        } finally {
            gate.complete(Unit)
            val samples = main { NoteScrollDiagnostics.stop(); NoteScrollDiagnostics.exportLines().also { NoteScrollDiagnostics.clear() } }
            val folder = evidenceFolder()
            File(folder, "$lane-image-drag.jsonl").writeText(samples.joinToString("\n"))
            File(folder, "$lane-image-result.json").writeText(JSONObject().put("passed", passed).put("editing", editing)
                .put("scrollBefore", before).put("scrollAfter", after).put("scrollAfterContinuedDrag", continued)
                .put("decodeRequests", requests.get()).put("actualDevicePixelCheck", passed).toString(2))
        }
    }

    private fun capture(name: String, bounds: Rect, requireRed: Boolean) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        if (!requireRed) {
            val shot = checkNotNull(automation.takeScreenshot())
            try { File(evidenceFolder(), "$name.png").outputStream().use { check(shot.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
            finally { shot.recycle() }
            return
        }
        compose.waitUntil(6_000) {
            val shot = automation.takeScreenshot() ?: return@waitUntil false
            try {
                var red = 0
                for (y in bounds.top.coerceAtLeast(0) until minOf(bounds.bottom, shot.height) step 12) {
                    for (x in bounds.left.coerceAtLeast(0) until minOf(bounds.right, shot.width) step 12) {
                        val pixel = shot.getPixel(x, y)
                        if (Color.red(pixel) > 240 && Color.green(pixel) < 20 && Color.blue(pixel) < 20) red++
                    }
                }
                if (red > 100) {
                    File(evidenceFolder(), "$name.png").outputStream().use { check(shot.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    true
                } else false
            } finally { shot.recycle() }
        }
    }

    /** Stops with the finger down so assertions inspect actual active touch state. */
    private fun drag(host: NativeDocumentEditText, forward: Boolean): Touch {
        val bounds = nativeBounds(host)
        val from = PointF(bounds.left + bounds.width() * .73f,
            bounds.top + bounds.height() * if (forward) .72f else .32f)
        val to = PointF(from.x, bounds.top + bounds.height() * if (forward) .32f else .72f)
        return Touch(from).also(touches::add).also { stroke ->
            repeat(12) { index ->
                SystemClock.sleep(25)
                val fraction = (index + 1) / 12f
                stroke.move(PointF(from.x, from.y + (to.y - from.y) * fraction))
            }
        }
    }

    private class Touch(start: PointF) {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val down = SystemClock.uptimeMillis()
        private var current = start
        private var active = true
        init { event(MotionEvent.ACTION_DOWN) }
        fun move(point: PointF) { current = point; event(MotionEvent.ACTION_MOVE) }
        fun up() { if (active) { event(MotionEvent.ACTION_UP); active = false } }
        fun cancel() { if (active) { event(MotionEvent.ACTION_CANCEL); active = false } }
        private fun event(action: Int) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, current.x, current.y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue("Native touch must be accepted", instrumentation.uiAutomation.injectInputEvent(event, true)) }
            finally { event.recycle() }
        }
    }

    private fun mount(customSource: String? = null): Pair<FileNoteContentRepository, NoteContent> {
        val source = customSource ?: buildString {
            append("English selection begins here. 阅读状态可选中文字。\n\n")
            repeat(180) { append("第${it}段 中文阅读滚动合成正文，正文原样保留，不创建恢复稿。\n\n") }
            append("完整末尾END")
        }
        val card = KnowledgeCard(KnowledgeCardId("bilibili", "BV_reading_scroll"), "v1",
            "https://www.bilibili.com/video/BV_reading_scroll", "阅读滚动合成标题", "合成作者", 1,
            TranscriptTimingAccuracy.EXACT, emptyList(), analysisState = CardStageState.SKIPPED,
            screenshotsState = CardStageState.SKIPPED, createdAtEpochMs = 1000, updatedAtEpochMs = 1000, markdown = source)
        val formal = NoteContent(card.cardId, card.cardVersion, source, 0, card.toNoteDocument(),
            createdAtEpochMs = 1000, updatedAtEpochMs = 1000)
        val repository = FileNoteContentRepository(root)
        assertTrue(repository.save(formal).isComplete)
        compose.setContent { UnarchiveTheme { MarkdownNoteRoute(formal.cardId, formal.cardVersion, repository, {}) } }
        compose.waitUntil(10_000) { pillPresent() }
        compose.onNodeWithTag("markdown-note-edit").assertIsDisplayed()
        return repository to formal
    }

    private fun pillPresent() = compose.onAllNodesWithTag("markdown-note-edit").fetchSemanticsNodes().isNotEmpty()
    private fun native(): NativeDocumentEditText = main {
        descendants(compose.activity.window.decorView).filterIsInstance<NativeDocumentEditText>().single()
    }
    private fun nativeBounds(host: NativeDocumentEditText): Rect = main {
        Rect().also { assertTrue(host.getGlobalVisibleRect(it)); assertTrue(it.height() > 300 && it.width() > 100) }
    }
    private fun maximum(host: NativeDocumentEditText): Int =
        ((host.layout?.height ?: 0) + host.totalPaddingTop + host.totalPaddingBottom - host.height).coerceAtLeast(0)
    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
    private fun <T> main(action: () -> T): T = compose.runOnIdle(action)
    private fun evidenceFolder(): File {
        val run = InstrumentationRegistry.getArguments().getString("noteEditorReportRun", "direct")!!
            .replace(Regex("[^A-Za-z0-9_-]"), "_")
        val folder = File(context.getExternalFilesDir(null), "note-editor-redesign/$run")
        check(folder.mkdirs() || folder.isDirectory)
        return folder
    }
    private fun evidence(name: String, data: JSONObject) {
        File(evidenceFolder(), "$name.json").writeText(data.put("passed", true).put("productionRoute", "MarkdownNoteRoute").toString(2))
    }
}
