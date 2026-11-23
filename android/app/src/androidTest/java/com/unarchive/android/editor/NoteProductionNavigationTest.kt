package com.unarchive.android.editor

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.geometry.Offset
import com.unarchive.android.AppRoutes
import com.unarchive.android.ui.components.AutomaticMotionStatusKey
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import com.unarchive.android.UnarchiveNavigationHost
import com.unarchive.android.asr.TranscriptTimingAccuracy
import com.unarchive.android.card.*
import com.unarchive.android.editor.native.NativeDocumentEditText
import com.unarchive.android.editor.native.NoteScrollDiagnostics
import com.unarchive.android.editor.native.ScrollCause
import com.unarchive.android.log.AppLogger
import com.unarchive.android.ui.state.*
import com.unarchive.android.ui.theme.MotionPolicy
import com.unarchive.android.ui.theme.UnarchiveTheme
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** R4 public NOTE_EDITOR entry, not the retired development route or a static screen. */
class NoteProductionNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val root = File(context.cacheDir, "production-navigation-${System.nanoTime()}")

    @After fun clearSyntheticOnly() {
        compose.runOnUiThread {
            NoteScrollDiagnostics.clear()
            compose.activity.viewModelStore.clear()
        }
        check(root.canonicalPath.startsWith(context.cacheDir.canonicalPath + File.separator))
        root.deleteRecursively()
    }

    @Test fun normalNotesEntryOpensLongEditableSourceAndPersistsItAfterReturnAndReopen() {
        val source = buildString {
            append("# 生产入口长文\n\n")
            repeat(2860) { append("第${it}段，中文🙂正文必须完整可读可编辑，不能再进入旧的字符数只读分支。\n\n") }
            append("导航长文末尾END")
        }
        assertTrue(source.codePointCount(0, source.length) > 110_000)
        val fixture = fixture(source)
        val commits = mutableListOf<NoteContent>()
        mount(fixture, onCommitted = commits::add)
        openFromLibrary(fixture.document); awaitReading()
        compose.onNodeWithTag("markdown-editor-edit-tab").assertDoesNotExist()
        val native = native()
        assertTrue(main { native.text.endsWith("导航长文末尾END") })
        compose.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        assertFalse("Entering edit initially browses without a visible caret", main { native.isCursorVisible })
        compose.tapNoteBodyToStartWriting()
        val buffer = main { native.text }
        main {
            assertTrue(native.isCursorVisible)
            native.setSelection(native.length())
            assertTrue(native.onCreateInputConnection(EditorInfo())!!.commitText("，正式新增", 1))
        }
        compose.waitUntil(12_000) { main { native.bridge!!.session.source.endsWith("END，正式新增") } }
        compose.onNodeWithTag("markdown-note-done").performClick(); awaitReading()
        assertEquals(source + "，正式新增", fixture.v3.find(fixture.document.cardId, fixture.document.generation.cardVersion)?.markdown)
        assertSame(buffer, main { native.text })
        compose.waitUntil(5_000) { commits.size == 1 }
        compose.onNodeWithTag("markdown-note-back").performClick()
        compose.waitUntil(8_000) { compose.onAllNodesWithTag("notes-scroll").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(noteTag(fixture.document)).performScrollTo().performClick(); awaitReading()
        val reopened = native()
        assertEquals(source + "，正式新增", main { reopened.bridge!!.session.source })
        assertEquals(1L, fixture.v3.find(fixture.document.cardId, fixture.document.generation.cardVersion)?.markdownRevision)
    }

    @Test fun dirtyNavigationShareUsesExplicitFormalRevisionAndDestinationBackKeepsDraft() {
        val source = "# 正式标题\n\n最后正式正文"
        val fixture = fixture(source)
        val destinations = mutableListOf<DestinationEvent>()
        mount(fixture, onDestination = destinations::add)
        openFromLibrary(fixture.document); awaitReading()
        compose.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        compose.tapNoteBodyToStartWriting()
        val native = native()
        main { native.setSelection(native.length()); native.onCreateInputConnection(EditorInfo())!!.commitText("，尚未保存", 1) }
        compose.waitUntil(10_000) { main { native.bridge!!.session.source == source + "，尚未保存" } }
        val originalBridge = main { checkNotNull(native.bridge) }
        val originalSession = originalBridge.session.sessionId
        val originalSourceSelection = main { originalBridge.sourceSelection() }
        openEditMore("分享与同步")
        compose.onNodeWithText("使用上次正式版本").performClick()
        compose.waitUntil(8_000) { destinations.filterIsInstance<DestinationEvent.OpenFormal>().size == 1 }
        val oldRequest = destinations.filterIsInstance<DestinationEvent.OpenFormal>().single().request
        assertEquals(0L, oldRequest.revision)
        assertEquals(NoteContent.markdownFingerprint(source), oldRequest.sourceFingerprint)
        compose.waitUntil(8_000) { compose.onAllNodesWithTag("destination-back").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("destination-back").assertIsDisplayed()
        compose.onNodeWithTag("destination-scroll").assertIsDisplayed()
        compose.waitForIdle()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntil(8_000) { destinations.contains(DestinationEvent.Close) }
        awaitEditing()
        val returned = native()
        main {
            assertSame("Destination return must retain the opened document bridge", originalBridge, returned.bridge)
            assertEquals(originalSession, returned.bridge!!.session.sessionId)
            assertEquals(source + "，尚未保存", returned.bridge!!.session.source)
            assertEquals(originalSourceSelection, returned.bridge!!.sourceSelection())
            assertTrue(returned.selectionStart in 0..returned.length() && returned.selectionEnd in 0..returned.length())
            val viewportHeight = returned.height - returned.totalPaddingTop - returned.totalPaddingBottom
            val maximumScroll = (returned.layout.height - viewportHeight).coerceAtLeast(0)
            assertTrue("Returned viewport must stay in the complete document", returned.scrollY in 0..maximumScroll)
        }
        assertEquals(source, fixture.v3.find(fixture.document.cardId, fixture.document.generation.cardVersion)?.markdown)
        assertTrue(destinations.contains(DestinationEvent.Close))
        openEditMore("分享与同步")
        compose.onNodeWithText("保存后继续").performClick()
        compose.waitUntil(10_000) { destinations.filterIsInstance<DestinationEvent.OpenFormal>().size == 2 }
        val newRequest = destinations.filterIsInstance<DestinationEvent.OpenFormal>().last().request
        assertEquals(1L, newRequest.revision)
        assertEquals(NoteContent.markdownFingerprint(source + "，尚未保存"), newRequest.sourceFingerprint)
        assertEquals(0L, oldRequest.revision)
        assertEquals(source, NoteExternalActionCoordinator.resolve(oldRequest, fixture.v3)?.markdown)
        assertEquals(source + "，尚未保存", NoteExternalActionCoordinator.resolve(newRequest, fixture.v3)?.markdown)
    }

    @Test fun editingWithoutChangesThenRealNavigationExitAndReopenDoesNotCreateARecoveryEntry() {
        val source = "# 不修改的正式笔记\n\n正式正文"
        val fixture = fixture(source)
        mount(fixture)
        openFromLibrary(fixture.document); awaitReading()
        compose.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val native = native()
        compose.runOnIdle { native.bridge!!.hideIme() }
        compose.waitUntil(5_000) { !main { native.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true } }
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        compose.waitUntil(8_000) { compose.onAllNodesWithTag("notes-scroll").fetchSemanticsNodes().isNotEmpty() }
        // Actual Nav pop invokes Route lifecycle/onDispose flush; the terminal gate must win.
        compose.waitForIdle()
        assertTrue(fixture.v3.loadRecoveryState(fixture.document.cardId, fixture.document.generation.cardVersion).isEmpty())
        compose.onNodeWithTag(noteTag(fixture.document)).performScrollTo().performClick(); awaitReading()
        compose.onNodeWithTag("markdown-note-recovery").assertDoesNotExist()
        val reopened = native()
        assertEquals(source, main { reopened.bridge!!.session.source })
        assertEquals(0L, fixture.v3.find(fixture.document.cardId, fixture.document.generation.cardVersion)?.markdownRevision)
        assertTrue(fixture.v3.loadRecoveryState(fixture.document.cardId, fixture.document.generation.cardVersion).isEmpty())
    }

    @Test fun cleanReadingBackFollowsDragCanCancelAndRetainsLibrary() {
        val fixture = fixture("# 合成返回\n\n阅读正文不应吞掉导航进度。")
        mount(fixture, motion = MotionPolicy())
        openFromLibrary(fixture.document); awaitReading()
        val host = native()
        val body = main { host.text }
        val page = compose.onNodeWithTag("navigation-page-${AppRoutes.NOTE_EDITOR}")
        val before = page.fetchSemanticsNode().positionInRoot.x
        val root = compose.onRoot()
        try {
            val height = compose.onNodeWithTag("markdown-note-body").fetchSemanticsNode().boundsInRoot.center.y
            root.performTouchInput {
                down(Offset(width * .25f, height))
                moveTo(Offset(width * .37f, height), delayMillis = 160)
            }
            compose.waitForIdle()
            val partial = page.fetchSemanticsNode().positionInRoot.x
            root.performTouchInput { moveTo(Offset(width * .62f, height), delayMillis = 140) }
            compose.waitForIdle()
            val further = page.fetchSemanticsNode().positionInRoot.x
            assertTrue("Expected continuous progress rather than a hard cut: $before → $partial → $further", partial > before && further > partial)
        } finally {
            root.performTouchInput { cancel() }
        }
        compose.waitForIdle()
        assertEquals(before, page.fetchSemanticsNode().positionInRoot.x, 1f)
        assertSame(body, main { host.text })
        val y = compose.onNodeWithTag("markdown-note-body").fetchSemanticsNode().boundsInRoot.center.y
        root.performTouchInput { swipe(Offset(width * .24f, y), Offset(width * .66f, y), durationMillis = 420) }
        compose.waitUntil(8_000) { compose.onAllNodesWithTag("markdown-note-screen").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag(noteTag(fixture.document)).assertIsDisplayed()
    }

    @Test fun swipingRightOnReadingToolsCollapsesWithoutNavigatingAndArrowExpands() {
        val fixture = fixture("# 合成侧标签右滑\n\n" + "只有标签范围接收收起手势。\n\n".repeat(80))
        mount(fixture, motion = MotionPolicy())
        openFromLibrary(fixture.document); awaitReading()
        val original = native()
        val editable = main { original.text }
        val root = compose.onRoot()
        val bounds = compose.onNodeWithTag("markdown-note-tools-expanded").fetchSemanticsNode().boundsInRoot
        val page = compose.onNodeWithTag("navigation-page-${AppRoutes.NOTE_EDITOR}")
        val pageX = page.fetchSemanticsNode().positionInRoot.x
        val logStart = System.currentTimeMillis()
        root.performTouchInput {
            swipe(Offset(bounds.left + bounds.width * .22f, bounds.center.y),
                Offset(bounds.left + bounds.width * .76f, bounds.center.y), durationMillis = 180)
        }
        compose.onNodeWithTag("markdown-note-expand-tools").assertIsDisplayed()
        assertEquals(pageX, page.fetchSemanticsNode().positionInRoot.x, 1f)
        assertSame(original, native())
        assertSame(editable, main { original.text })
        val arrow = compose.onNodeWithTag("markdown-note-expand-tools").fetchSemanticsNode().boundsInRoot.center
        root.performTouchInput { click(arrow) }
        compose.onNodeWithTag("markdown-note-edit").assertIsDisplayed()
        fun events() = AppLogger.entries.toList().filter { it.eventName == "reading_tools" && it.at >= logStart }
        compose.waitUntil(5_000) { events().count { it.stage == "settled_draw" } == 2 }
        assertEquals(listOf("tab_right", "arrow_tap"), events().filter { it.stage == "requested" }.map { it.msg })
    }

    @Test fun loadedCoverDoesNotReloadWhenReturningToNotesDuringEntry() = exerciseSourceCoverHandoff(fromCreate = false)

    @Test fun loadedCoverDoesNotReloadWhenReturningToCreateDuringEntry() = exerciseSourceCoverHandoff(fromCreate = true)

    private fun exerciseSourceCoverHandoff(fromCreate: Boolean) {
        val source = if (fromCreate) "create" else "notes"
        val fixture = fixture("# 合成封面返回\n\n" + "这是从来源页打开的长笔记，正文与封面都仅使用合成夹具。\n\n".repeat(2850))
        val file = File(root, "return-cover.png")
        val size = 2700
        val bitmap = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val row = IntArray(size)
        val random = java.util.Random(70)
        try {
            repeat(size) { y ->
                row.indices.forEach { x -> row[x] = android.graphics.Color.rgb(235 + random.nextInt(21), random.nextInt(50), random.nextInt(50)) }
                bitmap.setPixels(row, 0, size, 0, y, size, 1)
            }
            file.outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
        val opened = java.util.concurrent.atomic.AtomicInteger()
        val watcher = object : android.os.FileObserver(file, android.os.FileObserver.OPEN) {
            override fun onEvent(event: Int, path: String?) { if (event and OPEN != 0) opened.incrementAndGet() }
        }
        val events = java.util.concurrent.CopyOnWriteArrayList<NotesEvent>()
        val since = System.currentTimeMillis()
        fun timeline() = AppLogger.entries.toList().filter { it.eventName == "note_open" && it.at >= since }
        val samples = org.json.JSONArray()
        var initialOpens = -1
        var missingCover = 0
        watcher.startWatching()
        try {
            mount(fixture, motion = MotionPolicy(), coverPath = file.absolutePath, onNotesEvent = { events.add(it) })
            val item = if (fromCreate) {
                compose.onNodeWithTag("create-screen").performScrollToNode(hasTestTag("create-latest-note"))
                compose.onNodeWithTag("create-latest-note")
            } else {
                compose.onNodeWithTag("bottom-nav-notes").performClick()
                compose.onNodeWithTag(noteTag(fixture.document)).performScrollTo()
            }
            val stableKey = "note:${fixture.document.cardId.value}:${fixture.document.generation.cardVersion}"
            val cover = compose.onNodeWithTag("$source-thumbnail-cover-$stableKey", useUnmergedTree = true)
            // Linux may coalesce two consecutive OPEN notifications. Require a
            // real initial read, then compare against that lane's observed count.
            compose.waitUntil(8_000) { cover.isDisplayed() && opened.get() > 0 }
            val beforeY = item.fetchSemanticsNode().positionInRoot.y
            val center = cover.fetchSemanticsNode().boundsInWindow.center
            assertTrue("Baseline shows the already decoded red cover on the physical screen", sourceCoverVisible(source, "before", center))
            initialOpens = opened.get()
            val status = compose.onNodeWithTag("automatic-navigation-host").fetchSemanticsNode().config[AutomaticMotionStatusKey]
            val root = compose.onRoot()
            val page = compose.onNodeWithTag("navigation-page-${AppRoutes.NOTE_EDITOR}")
            compose.mainClock.autoAdvance = false
            item.performTouchInput { click() }
            compose.waitUntil(8_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                main { status().active && status().progress in .45f..0.78f } &&
                    compose.onNodeWithTag("markdown-note-loading").isDisplayed()
            }
            val entering = page.fetchSemanticsNode().positionInRoot.x
            root.performTouchInput {
                down(Offset(width * .61f, height * .53f))
                moveBy(Offset(width * .10f, 0f), 1)
            }
            assertTrue("Test must have taken over the entrance", page.fetchSemanticsNode().positionInRoot.x > entering)
            root.performTouchInput { moveBy(Offset(width * .21f, 0f), 80); up() }
            repeat(26) { step ->
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                val motion = main { status() }
                if (motion.progress <= .004f || !motion.active) {
                    val visible = sourceCoverVisible(source, "step-$step", center, saveOnMissing = missingCover == 0)
                    if (!visible) missingCover++
                    samples.put(org.json.JSONObject().put("step", step).put("returnMotion", motion.active)
                        .put("opens", opened.get()).put("redCover", visible))
                }
            }
            compose.mainClock.autoAdvance = true
            compose.waitUntil(10_000) { item.isDisplayed() && cover.isDisplayed() }
            assertEquals("Returned to the original source card position", beforeY, item.fetchSemanticsNode().positionInRoot.y, 1f)
            assertTrue("No explicit refresh/retry action on return", events.isEmpty())
            assertTrue("Cover must be sampled across the handoff", samples.length() >= 4)
            assertEquals("Returning must reuse the decoded cover instead of opening the same local file again: $samples", initialOpens, opened.get())
            assertEquals("Source cover must not return to a placeholder between preview and live page: $samples", 0, missingCover)
            compose.waitUntil(8_000) { timeline().any { it.stage == "return_source_live_draw" } }
            val observed = timeline()
            assertEquals(1, observed.map { it.operationId }.distinct().size)
            assertEquals(1, observed.count { it.stage == "return_source_live_draw" })
            assertTrue(observed.map { it.stage }.indexOf("back_commit") in 0 until
                observed.map { it.stage }.indexOf("return_source_live_draw"))
            assertTrue("After the first live frame only the mounted page should remain", main { status().retainedFrames } <= 1)
        } finally {
            compose.mainClock.autoAdvance = true
            watcher.stopWatching()
            File(evidenceDirectory(), "$source-cover-handoff.json").writeText(org.json.JSONObject()
                .put("beforeOpens", initialOpens).put("afterOpens", opened.get()).put("missingFrames", missingCover)
                .put("notesEvents", events.size).put("frames", samples)
                .put("openingTimeline", org.json.JSONArray(timeline().map { it.toJson() })).toString(2))
        }
    }

    private fun sourceCoverVisible(source: String, label: String, center: Offset, saveOnMissing: Boolean = false): Boolean {
        val automation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation
        val bitmap = checkNotNull(automation.takeScreenshot())
        try {
            val x = center.x.toInt().coerceIn(4, bitmap.width - 5)
            val y = center.y.toInt().coerceIn(4, bitmap.height - 5)
            val red = (-4..4).count { d ->
                val pixel = bitmap.getPixel(x + d, y)
                android.graphics.Color.red(pixel) > 185 && android.graphics.Color.green(pixel) < 90 && android.graphics.Color.blue(pixel) < 90
            } >= 6
            if (label == "before" || (!red && saveOnMissing) || (red && label in listOf("step-11", "step-12"))) {
                File(evidenceDirectory(), "$source-cover-$label.png").outputStream().use {
                    check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                }
            }
            return red
        } finally { bitmap.recycle() }
    }

    @Test fun loadingBackTakesOverEntranceAtItsCurrentPositionAndCanCancel() = exerciseEntryTakeover(commit = false)

    @Test fun loadingBackCanCommitDuringEntryWithoutAnotherAutomaticExit() = exerciseEntryTakeover(commit = true)

    @Test fun closedNoteDoesNotFlashDuringEntryTakeoverHandoff() = exerciseEntryTakeover(commit = true, checkHandoffFrames = true)

    private fun exerciseEntryTakeover(commit: Boolean, checkHandoffFrames: Boolean = false) {
        val fixture = fixture("# 合成返回接管\n\n" + "正文未就绪时返回手势优先；这段合成文字不接触私人数据。\n\n".repeat(2800))
        mount(fixture, motion = MotionPolicy(), extraNotes = if (commit && !checkHandoffFrames) 22 else 0)
        compose.onNodeWithTag("bottom-nav-notes").performClick()
        val item = compose.onNodeWithTag(noteTag(fixture.document))
        if (commit && !checkHandoffFrames) compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(noteTag(fixture.document))) else item.performScrollTo()
        val libraryY = item.fetchSemanticsNode().positionInRoot.y
        val libraryPaper = if (checkHandoffFrames) captureHandoffPixel("handoff-library-reference.png") else null
        if (libraryPaper != null) {
            assertTrue("The synthetic list must have a distinctly nonwhite header: $libraryPaper", libraryPaper < 250)
        }
        val status = compose.onNodeWithTag("automatic-navigation-host").fetchSemanticsNode().config[AutomaticMotionStatusKey]
        val page = compose.onNodeWithTag("navigation-page-${AppRoutes.NOTE_EDITOR}")
        val root = compose.onRoot()
        val since = System.currentTimeMillis()
        fun events() = AppLogger.entries.toList().filter { it.eventName == "note_open" && it.at >= since }
        val positions = org.json.JSONObject()
        val visual = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("noteOpeningVisualEvidence") == "true"
        try {
            compose.mainClock.autoAdvance = false
            item.performTouchInput { click() }
            compose.waitUntil(8_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                main { status().active && status().progress in .45f..0.78f } &&
                    compose.onNodeWithTag("markdown-note-loading").isDisplayed()
            }
            val entering = page.fetchSemanticsNode().positionInRoot.x
            assertTrue(entering > 0f)
            if (visual && !commit) screenshot("note-loading-entry.png")
            root.performTouchInput { down(Offset(width * .62f, height * .52f)); moveBy(Offset(width * .10f, 0f), 1) }
            compose.waitForIdle()
            val taken = page.fetchSemanticsNode().positionInRoot.x
            assertTrue("Drag should reverse the still-running entry from its current offset: $entering → $taken", taken > entering)
            root.performTouchInput { moveBy(Offset(width * .12f, 0f), 90) }
            compose.waitForIdle()
            val further = page.fetchSemanticsNode().positionInRoot.x
            assertTrue("Second MOVE should increment the offset before release: $taken → $further", further > taken)
            positions.put("entryX", entering.toDouble()).put("firstMoveX", taken.toDouble()).put("secondMoveX", further.toDouble())
            if (visual && !commit) screenshot("note-loading-back-drag.png")
            if (commit) {
                root.performTouchInput { moveBy(Offset(width * .08f, 0f), 65); up() }
                if (libraryPaper != null) assertNoNoteFlashDuringHandoff(libraryPaper, status)
            } else {
                root.performTouchInput { cancel() }
                compose.mainClock.advanceTimeBy(48)
                compose.waitForIdle()
                val rebounding = page.fetchSemanticsNode().positionInRoot.x
                assertTrue("The canceled entry is moving back but not at rest", rebounding in 1f..<further)
                root.performTouchInput { down(Offset(width * .85f, height * .52f)); moveBy(Offset(width * .05f, 0f), 1) }
                compose.waitForIdle()
                val regrabbed = page.fetchSemanticsNode().positionInRoot.x
                assertTrue("A second drag must retarget the current rebound: $rebounding → $regrabbed", regrabbed > rebounding)
                positions.put("reboundX", rebounding.toDouble()).put("regrabX", regrabbed.toDouble())
                root.performTouchInput { up() } // Below the existing commit threshold.
            }
        } finally { compose.mainClock.autoAdvance = true }
        if (commit) {
            compose.waitUntil(10_000) { item.isDisplayed() && events().any { it.stage == "back_commit" } }
            compose.onNodeWithTag("markdown-note-screen").assertDoesNotExist()
            assertFalse(main { status().active })
            assertEquals("Return keeps the scrolled library row at the original position", libraryY,
                item.fetchSemanticsNode().positionInRoot.y, 1f)
            positions.put("listBeforeY", libraryY.toDouble()).put("listReturnedY", item.fetchSemanticsNode().positionInRoot.y.toDouble())
            assertTrue(events().none { it.stage == "body_draw" || it.stage == "stable_draw" })
        } else {
            awaitReading()
            assertEquals(0f, page.fetchSemanticsNode().positionInRoot.x, 1f)
            val host = native()
            assertEquals(fixture.v3.find(fixture.document.cardId, fixture.document.generation.cardVersion)?.markdown,
                main { host.bridge!!.session.source })
            compose.waitUntil(10_000) { events().any { it.stage == "stable_draw" } }
            if (visual) screenshot("note-loading-back-canceled.png")
        }
        val timeline = events()
        assertEquals("entry_takeover", timeline.single { it.stage == "back_start" }.result)
        assertTrue(timeline.any { it.stage == "back_draw" })
        assertTrue(timeline.any { it.stage == if (commit) "back_commit" else "back_cancel" })
        File(evidenceDirectory(), "loading-entry-back-${if (commit) "commit" else "cancel"}.json")
            .writeText(positions.put("timeline", org.json.JSONArray(timeline.map { it.toJson() })).toString(2))
    }

    // A stepped capture on the physical device: distinguish white note paper
    // from the shaded library header. The lane is left of the exiting note for
    // the entire expected return path, not just at its final idle state.
    private fun assertNoNoteFlashDuringHandoff(libraryPaper: Int,
                                                status: () -> com.unarchive.android.ui.components.AutomaticMotionStatus) {
        val frames = org.json.JSONArray()
        var flashes = 0
        var fullyRevealed = 0
        repeat(28) { index ->
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            val motion = main { status() }
            val ink = captureHandoffPixel(
                normalFrameName = if (index % 6 == 0) "handoff-$index.png" else null,
                unexpectedFrameName = if (flashes == 0) "handoff-unexpected-white.png" else null,
                limit = libraryPaper + 3,
            )
            frames.put(org.json.JSONObject().put("step", index).put("headerRed", ink)
                .put("active", motion.active).put("progress", motion.progress.toDouble()))
            if (ink > libraryPaper + 3) flashes++
            if (kotlin.math.abs(ink - libraryPaper) <= 1) fullyRevealed++
        }
        File(evidenceDirectory(), "return-handoff-frames.json").writeText(org.json.JSONObject()
            .put("libraryHeaderRed", libraryPaper).put("unexpectedFrames", flashes).put("frames", frames).toString(2))
        assertTrue("Must observe the actual library once the close is finished", fullyRevealed >= 4)
        assertEquals("Outgoing note paper reappeared in the exposed library area: $frames", 0, flashes)
    }

    private fun captureHandoffPixel(normalFrameName: String?, unexpectedFrameName: String? = null, limit: Int = 255): Int {
        val automation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation
        val bitmap = checkNotNull(automation.takeScreenshot())
        try {
            val samples = (10..25).flatMap { x -> (6..9).map { y ->
                android.graphics.Color.red(bitmap.getPixel(bitmap.width * x / 100, bitmap.height * y / 100))
            } }.sorted()
            val median = samples[samples.size / 2]
            val name = if (median > limit) unexpectedFrameName else normalFrameName
            if (name != null) File(evidenceDirectory(), name).outputStream().use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
            return median
        } finally { bitmap.recycle() }
    }

    @Test fun loadedBodyDoesNotMountMidDragAndCommittedReturnDoesNotReportSuccess() {
        val fixture = fixture("# 合成加载中返回\n\n" + "正文可并行准备；首个原生布局不能抢占手势。\n\n".repeat(3600))
        mount(fixture, motion = MotionPolicy())
        compose.onNodeWithTag("bottom-nav-notes").performClick()
        val item = compose.onNodeWithTag(noteTag(fixture.document)).performScrollTo()
        val page = compose.onNodeWithTag("navigation-page-${AppRoutes.NOTE_EDITOR}")
        val status = compose.onNodeWithTag("automatic-navigation-host").fetchSemanticsNode().config[AutomaticMotionStatusKey]
        val root = compose.onRoot()
        val since = System.currentTimeMillis()
        fun events() = AppLogger.entries.toList().filter { it.eventName == "note_open" && it.at >= since }
        try {
            compose.mainClock.autoAdvance = false
            item.performTouchInput { click() }
            compose.waitUntil(8_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                !main { status().active } && compose.onNodeWithTag("markdown-note-loading").isDisplayed()
            }
            root.performTouchInput { down(Offset(width * .24f, height * .50f)); moveBy(Offset(width * .30f, 0f), 100) }
            compose.waitUntil(18_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                val stages = events().map { it.stage }
                "back_start" in stages && "body_prepared" in stages
            }
            val before = page.fetchSemanticsNode().positionInRoot.x
            assertTrue("Already tracks before the finger lifts", before > 0f)
            compose.onNodeWithTag("markdown-note-loading").assertIsDisplayed()
            compose.onNodeWithTag("markdown-note-body").assertDoesNotExist()
            root.performTouchInput { moveBy(Offset(width * .10f, 0f), 65) }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertTrue(page.fetchSemanticsNode().positionInRoot.x > before)
            root.performTouchInput { up() }
        } finally { compose.mainClock.autoAdvance = true }
        compose.waitUntil(10_000) { item.isDisplayed() && events().any { it.stage == "abandoned" } }
        compose.onNodeWithTag("markdown-note-body").assertDoesNotExist()
        val timeline = events()
        val stages = timeline.map { it.stage }
        assertEquals(1, timeline.map { it.operationId }.distinct().size)
        assertEquals("settled_page", timeline.single { it.stage == "back_start" }.result)
        assertTrue(stages.indexOf("back_start") < stages.indexOf("body_prepared"))
        assertTrue("back_draw" in stages && "back_commit" in stages)
        assertTrue("body_draw" !in stages && "stable_draw" !in stages)
        File(evidenceDirectory(), "loading-back-ready-mid-drag.json")
            .writeText(org.json.JSONArray(timeline.map { it.toJson() }).toString(2))
    }

    @Test fun recordClickToNativeWindowDrawAndNavigationSettleSeparately() {
        val source = "# 合成打开时序\n\n" + (1..2850).joinToString("\n\n") {
            "第$it 段 中文🙂混排需要等待真实正文呈现，不能将空白或加载页面计为正文可读。"
        }
        val fixture = fixture(source)
        val presentation = FormalNotePresentation.from(checkNotNull(fixture.v3.find(
            fixture.document.cardId, fixture.document.generation.cardVersion)))
        mount(fixture, motion = MotionPolicy(), presentation = presentation)
        compose.onNodeWithTag("bottom-nav-notes").performClick()
        val item = compose.onNodeWithTag(noteTag(fixture.document)).performScrollTo()
        val status = compose.onNodeWithTag("automatic-navigation-host").fetchSemanticsNode().config[AutomaticMotionStatusKey]
        val events = org.json.JSONObject()
        val samples = org.json.JSONArray()
        val clock = android.os.SystemClock::elapsedRealtimeNanos
        val activity = compose.activity
        val window = activity.window
        val decor = window.decorView
        var startedAt = 0L
        var transitionStart = 0L
        var firstNative = 0L
        var firstIdleAfterReady = 0L
        val beforeUs = System.currentTimeMillis()
        fun logged() = AppLogger.entries.toList().filter { it.eventName == "note_open" && it.at >= beforeUs }
        val listener = android.view.ViewTreeObserver.OnDrawListener {
            if (startedAt != 0L) {
                val time = clock()
                val observed = status()
                if (transitionStart == 0L && observed.active && observed.progress > 0f) transitionStart = time
                val host = descendants(decor).filterIsInstance<NativeDocumentEditText>().firstOrNull()
                if (firstNative == 0L && host?.isShown == true && host.layout != null && host.length() > 0) firstNative = time
                if (firstIdleAfterReady == 0L && firstNative != 0L && !observed.active) firstIdleAfterReady = time
            }
        }
        val metricListener = android.view.Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
            if (startedAt != 0L) samples.put(org.json.JSONObject().put("observedNs", clock())
                .put("totalNs", metrics.getMetric(android.view.FrameMetrics.TOTAL_DURATION))
                .put("deadlineNs", metrics.getMetric(android.view.FrameMetrics.DEADLINE)).put("listenerDrops", dropped))
        }
        try {
            compose.runOnUiThread {
                decor.viewTreeObserver.addOnDrawListener(listener)
                window.addOnFrameMetricsAvailableListener(metricListener, android.os.Handler(android.os.Looper.getMainLooper()))
                startedAt = clock()
            }
            val visualEvidence = androidx.test.platform.app.InstrumentationRegistry.getArguments()
                .getString("noteOpeningVisualEvidence") == "true"
            if (visualEvidence) {
                captureOpeningEvidence(item, status, presentation.title)
            } else {
                item.performTouchInput { click() }
            }
            awaitReading()
            if (visualEvidence) {
                compose.onNodeWithTag("markdown-note-back").assertIsDisplayed()
                compose.onNodeWithTag("markdown-note-title").assertTextEquals(presentation.title)
                compose.onNodeWithTag("markdown-note-find").assertIsEnabled()
                compose.onNodeWithTag("markdown-note-more").assertIsEnabled()
                compose.onNodeWithTag("markdown-note-loading").assertDoesNotExist()
                screenshot("note-ready-frame.png")
            }
            compose.waitUntil(15_000) { main { firstNative != 0L && firstIdleAfterReady != 0L } && logged().any { it.stage == "stable_draw" } }
            val timeline = logged()
            assertEquals(1, timeline.map { it.operationId }.distinct().size)
            val byStage = timeline.associateBy { it.stage }
            val loadStages = listOf("click", "feedback_draw", "prepare_start", "content_load_start", "body_prepared", "body_draw", "stable_draw")
            assertEquals(loadStages, timeline.map { it.stage }.filter { it in loadStages })
            assertTrue(byStage.getValue("feedback_draw").durationMs!! < byStage.getValue("body_draw").durationMs!!)
            assertTrue(byStage.getValue("stable_draw").durationMs!! >= byStage.getValue("transition_end").durationMs!!)
            assertTrue(byStage.getValue("stable_draw").durationMs!! >= byStage.getValue("body_draw").durationMs!!)
            // Window OnDraw can miss intermediate render-layer movement when only a
            // graphics layer changes. Check the separate production feedback marker;
            // missing independent window samples stay null, not zero milliseconds.
            if (transitionStart != 0L) assertTrue(transitionStart < firstNative)
            events.put("productionTimeline", org.json.JSONArray(timeline.map { it.toJson() }))
            compose.runOnUiThread {
                events.put("clickNs", startedAt).put("nativePresentInWindowDrawNs", firstNative)
                    .put("firstPositiveNavigationProgressNs", transitionStart.takeIf { it > 0 } ?: org.json.JSONObject.NULL)
                    .put("firstIdleDrawAfterBodyNs", firstIdleAfterReady)
            }
        } finally {
            compose.runOnUiThread {
                decor.viewTreeObserver.removeOnDrawListener(listener)
                window.removeOnFrameMetricsAvailableListener(metricListener)
            }
            val args = androidx.test.platform.app.InstrumentationRegistry.getArguments()
            val run = args.getString("noteEditorReportRun", "direct")!!.replace(Regex("[^A-Za-z0-9_-]"), "_")
            val directory = File(context.getExternalFilesDir(null), "note-editor-redesign/$run").apply { mkdirs() }
            File(directory, "u11-open-diagnostic.json").writeText(events.put("frames", samples)
                .put("scope", "Debug full production Nav, host present during a window draw, not hardware presentation").toString(2))
        }
    }

    @Test fun reducedMotionOpensWithFeedbackBeforeBodyWithoutInventingTransition() {
        val fixture = fixture("# 合成减少动效\n\n" + "较慢正文\n\n".repeat(1200))
        mount(fixture, motion = MotionPolicy.Reduced)
        val since = System.currentTimeMillis()
        fun events() = AppLogger.entries.toList().filter { it.eventName == "note_open" && it.at >= since }
        openFromLibrary(fixture.document)
        awaitReading()
        compose.waitUntil(10_000) { events().any { it.stage == "stable_draw" } }
        assertEquals(listOf("click", "feedback_draw", "prepare_start", "content_load_start", "body_prepared", "body_draw", "stable_draw"),
            events().map { it.stage })
    }

    @Test fun firstReducedMotionLoadingFrameUsesReadingShellAndCanReturnBeforeBody() {
        val fixture = fixture("# 合成导航笔记\n\n" + "正文不得先于加载页渲染。\n\n".repeat(1800))
        mount(fixture, motion = MotionPolicy.Reduced)
        compose.onNodeWithTag("bottom-nav-notes").performClick()
        val item = compose.onNodeWithTag(noteTag(fixture.document)).performScrollTo()
        val since = System.currentTimeMillis()
        fun events() = AppLogger.entries.toList().filter { it.eventName == "note_open" && it.at >= since }
        try {
            compose.mainClock.autoAdvance = false
            item.performTouchInput { click() }
            compose.waitUntil(6_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                compose.onNodeWithTag("markdown-note-loading").isDisplayed()
            }
            assertReadingLoadingShell(fixture.document.title)
            compose.onNodeWithTag("markdown-note-loading").assert(
                SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo,
                    androidx.compose.ui.semantics.ProgressBarRangeInfo.Indeterminate))
            if (androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("noteOpeningVisualEvidence") == "true") {
                screenshot("note-opening-reduced-frame.png")
            }
            compose.onNodeWithTag("markdown-note-back").performClick()
        } finally { compose.mainClock.autoAdvance = true }
        compose.waitUntil(10_000) { item.isDisplayed() && events().any { it.stage == "abandoned" } }
        compose.onNodeWithTag("markdown-note-screen").assertDoesNotExist()
        compose.onNodeWithTag("markdown-note-body").assertDoesNotExist()
        assertEquals(1, events().map { it.operationId }.distinct().size)
        assertTrue(events().none { it.stage in listOf("body_draw", "stable_draw", "body_unavailable") })
    }

    @Test fun missingMigrationSourceShowsRetryInsideReadingShellAndCanReturn() {
        val fixture = fixture("# 合成导航笔记", saveSources = false)
        mount(fixture)
        openFromLibrary(fixture.document)
        val retry = compose.onNodeWithText("重试")
        compose.waitUntil(10_000) { retry.isDisplayed() }
        compose.onNodeWithTag("markdown-note-back").assertIsDisplayed()
        compose.onNodeWithTag("markdown-note-title").assertTextEquals(fixture.document.title)
        compose.onNodeWithTag("markdown-note-loading").assertDoesNotExist()
        compose.onNodeWithTag("markdown-note-find").assertIsNotEnabled()
        retry.performClick()
        compose.waitUntil(10_000) { retry.isDisplayed() }
        compose.onNodeWithTag("markdown-note-back").performClick()
        compose.waitUntil(10_000) { compose.onNodeWithTag(noteTag(fixture.document)).isDisplayed() }
    }

    @Test fun slowReadingAndEditingDragsDescribeTouchAndExplicitViewportChanges() {
        val source = "# 合成滚动诊断\n\n" + (1..105).joinToString("\n\n") {
            if (it == 12) "## 标题经过顶栏" else "第$it 段，仅使用合成数据验证慢拖和滚动诊断。"
        }
        val fixture = fixture(source)
        mount(fixture)
        openFromLibrary(fixture.document)
        awaitReading()
        val host = native()
        fun throughHeading() {
            val beforeSource = main { host.bridge!!.session.source }
            val titleTop = main {
                val titleOffset = host.text.indexOf("标题经过顶栏")
                check(titleOffset >= 0)
                host.layout.getLineTop(host.layout.getLineForOffset(titleOffset))
            }
            val before = main { host.scrollY }
            var after = before
            val movement = mutableListOf(before)
            repeat(5) {
                if (after > titleTop && movement.size >= 3) return@repeat
                slowPhysicalDispatch(host)
                val next = main { host.scrollY }
                movement += next
                assertTrue("Expected continued upward scroll: $movement, heading at $titleTop", next > after)
                assertEquals("Body drag must not send input to the keyboard or change source", beforeSource, main { host.bridge!!.session.source })
                after = next
            }
            assertTrue("Heading must pass the viewport top: $movement / $titleTop", before < titleTop && after > titleTop)
        }
        main { NoteScrollDiagnostics.start() }
        try {
            throughHeading()
            // Diagnostic control: exercise a known programmatic cause after the genuine view drag.
            main { host.scrollFrom(ScrollCause.Reveal, 0) }
            if (compose.onAllNodesWithTag("markdown-note-tools-collapsed").fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithTag("markdown-note-expand-tools").performClick()
            }
            compose.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
            compose.waitUntil(8_000) { main { host.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true } }
            throughHeading()
        } finally {
            val samples = main { NoteScrollDiagnostics.stop(); NoteScrollDiagnostics.exportLines() }
            File(evidenceDirectory(), "note-scroll-diagnostic.jsonl").writeText(samples.joinToString("\n"))
        }
        val exported = main { NoteScrollDiagnostics.exportLines() }
        assertTrue(exported.size <= 1537)
        val samples = exported.drop(1).map(::orgJson)
        val touchRecords = samples.filter { it.getString("cause") == "BodyTouch" }
        for (editing in listOf(false, true)) {
            val gestures = touchRecords.filter { it.getBoolean("editing") == editing }
            assertTrue(gestures.any { it.getString("event") == "touch_down" })
            assertTrue(gestures.any { it.getString("event") == "touch_up" && it.optInt("dy") < 0 })
            assertTrue(gestures.any { it.getString("event") == "scroll" && it.getInt("afterY") > it.getInt("beforeY") })
        }
        assertTrue(samples.any { it.getString("cause") == "Reveal" && it.getInt("beforeY") > 0 && it.getInt("afterY") == 0 })
        assertFalse(exported.any { "合成滚动诊断" in it || "标题经过顶栏" in it })
        main { host.scrollFrom(ScrollCause.Reveal, 10) }
        assertEquals(exported, main { NoteScrollDiagnostics.exportLines() })
    }

    private fun orgJson(line: String) = org.json.JSONObject(line)

    private fun evidenceDirectory(): File {
        val args = androidx.test.platform.app.InstrumentationRegistry.getArguments()
        val run = args.getString("noteEditorReportRun", "direct")!!.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(context.getExternalFilesDir(null), "note-editor-redesign/$run").apply { mkdirs() }
    }

    // Screenshot evidence is a separate opt-in run, not part of normal timing:
    // freezing the Compose test clock alters scheduling and is not real-time evidence.
    private fun captureOpeningEvidence(item: SemanticsNodeInteraction,
                                       status: () -> com.unarchive.android.ui.components.AutomaticMotionStatus,
                                       expectedTitle: String) {
        val previousClockMode = compose.mainClock.autoAdvance
        try {
            compose.mainClock.autoAdvance = false
            item.performTouchInput { click() }
            val placeholder = compose.onNodeWithTag("note-opening-placeholder")
            compose.waitUntil(8_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                val motion = main { status() }
                (placeholder.isDisplayed() || compose.onNodeWithTag("markdown-note-loading").isDisplayed()) &&
                    (!motion.active || motion.progress >= .65f)
            }
            screenshot("note-opening-frame.png")
            assertReadingLoadingShell(expectedTitle)
        } finally { compose.mainClock.autoAdvance = previousClockMode }
    }

    private fun assertReadingLoadingShell(expectedTitle: String) {
        compose.onNodeWithTag("markdown-note-back").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithTag("markdown-note-title").assertTextEquals(expectedTitle)
        compose.onNodeWithTag("markdown-note-find").assertIsNotEnabled()
        compose.onNodeWithTag("markdown-note-more").assertIsNotEnabled()
        compose.onNodeWithTag("markdown-note-loading").assertIsDisplayed()
        compose.onNodeWithTag("markdown-note-body").assertDoesNotExist()
        compose.onNodeWithTag("note-opening-placeholder").assertDoesNotExist()
        compose.onNodeWithText("返回").assertDoesNotExist()
        compose.onNodeWithText("正在准备笔记…").assertDoesNotExist()
    }

    private fun screenshot(name: String) {
        val automation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation
        val bitmap = checkNotNull(automation.takeScreenshot())
        try {
            File(evidenceDirectory(), name).outputStream().use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    private fun slowPhysicalDispatch(host: NativeDocumentEditText) {
        val bounds = main {
            val position = IntArray(2).also(host::getLocationOnScreen)
            // Use the physical View rectangle: getLocalVisibleRect includes the
            // EditText's own scroll offset, which is not a screen coordinate.
            val visible = android.graphics.Rect(position[0], position[1], position[0] + host.width, position[1] + host.height)
            // The screen-space bottom of an AndroidView may lie under an overlay IME.
            // Never inject touchscreen positions into the keyboard instead of the body.
            val window = compose.activity.windowManager.currentWindowMetrics.bounds
            val imeBottom = host.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.ime())?.bottom ?: 0
            visible.bottom = minOf(visible.bottom, window.bottom - imeBottom)
            check(visible.height() > window.height() / 4) { "No sufficiently visible document viewport: $visible, window=$window, imeBottom=$imeBottom" }
            visible
        }
        val automation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation
        val start = android.os.SystemClock.uptimeMillis()
        val steps = 28
        for (step in 0..steps) {
            val target = start + step * 50L
            android.os.SystemClock.sleep((target - android.os.SystemClock.uptimeMillis()).coerceAtLeast(0))
            val action = when (step) {
                0 -> android.view.MotionEvent.ACTION_DOWN
                steps -> android.view.MotionEvent.ACTION_UP
                else -> android.view.MotionEvent.ACTION_MOVE
            }
            val y = bounds.top + bounds.height() * (.83f - .66f * step / steps)
            val input = android.view.MotionEvent.obtain(start, android.os.SystemClock.uptimeMillis(), action, bounds.exactCenterX(), y, 0)
            try {
                input.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                check(automation.injectInputEvent(input, true))
            } finally { input.recycle() }
        }
    }

    private data class Fixture(val document: NoteDocument, val card: KnowledgeCard,
        val v2: FileNoteDocumentRepository, val v3: FileNoteContentRepository)
    private fun fixture(source: String, saveSources: Boolean = true): Fixture {
        val card = KnowledgeCard(KnowledgeCardId("bilibili", "BV_r4_navigation"), "r4-v1", "https://www.bilibili.com/video/BV_r4_navigation",
            "合成导航笔记", "合成作者", 10, TranscriptTimingAccuracy.EXACT, emptyList(), analysisState = CardStageState.SKIPPED,
            screenshotsState = CardStageState.SKIPPED, createdAtEpochMs = 1000, updatedAtEpochMs = 1000, markdown = "# 合成导航笔记")
        val document = card.toNoteDocument()
        val v2 = FileNoteDocumentRepository(File(root, "v2"))
        val v3 = FileNoteContentRepository(File(root, "v3"))
        if (saveSources) {
            check(v2.save(document).isComplete)
            check(v3.save(NoteContent(document.cardId, document.generation.cardVersion, source, 0, document,
                createdAtEpochMs = 1000, updatedAtEpochMs = 1000)).isComplete)
        }
        return Fixture(document, card, v2, v3)
    }
    private fun mount(fixture: Fixture, onCommitted: (NoteContent) -> Unit = {}, onDestination: (DestinationEvent) -> Unit = {}, motion: MotionPolicy = MotionPolicy.Reduced,
                      presentation: FormalNotePresentation? = null, extraNotes: Int = 0,
                      coverPath: String? = null, onNotesEvent: (NotesEvent) -> Unit = {}) {
        val document = fixture.document
        val documents = (1..extraNotes).map { index -> document.copy(
            cardId = KnowledgeCardId("bilibili", "BV_synthetic_$index"), title = "合成前置 $index",
            updatedAtEpochMs = document.updatedAtEpochMs + index,
        ) } + document
        val items = buildNotesLibraryItems(documents, listOf(fixture.card), emptyList(),
            thumbnailCandidates = coverPath?.let { mapOf((document.cardId to document.generation.cardVersion) to
                listOf(NotesThumbnailCandidate(it, NotesThumbnailKind.COVER))) }.orEmpty(),
            formalPresentations = presentation?.let { mapOf((it.cardId to it.cardVersion) to it) }.orEmpty())
        val state = UnarchiveUiState(CreateUiState("", false, "", false, 0,
            latestNoteDocument = document.takeIf { coverPath != null },
            latestNoteItem = items.firstOrNull { it.document?.cardId == document.cardId }.takeIf { coverPath != null }),
            notes = NotesUiState(documents.size, 0, listOf(document.title), noteDocuments = documents, noteCards = listOf(fixture.card),
                libraryItems = items),
            graph = GraphUiState(0), me = MeUiState(), destinations = DestinationUiState(card = fixture.card, localSaved = true))
        compose.setContent { UnarchiveTheme(motionPolicy = motion, liquidGlassEnabled = false) {
            UnarchiveNavigationHost(state, onCreateEvent = {}, onNotesEvent = onNotesEvent, onMeEvent = {},
                onDestinationEvent = onDestination, onFormalNoteCommitted = onCommitted,
                noteDocumentRepository = fixture.v2, noteContentRepository = fixture.v3,
                legacyTestContent = { _, _ -> Text("合成兼容夹具") }, legacyLogContent = { _ -> Text("合成日志") })
        } }
    }
    private fun noteTag(document: NoteDocument) = "notes-item-note:${document.cardId.value}:${document.generation.cardVersion}"
    private fun openFromLibrary(document: NoteDocument) { compose.onNodeWithTag("bottom-nav-notes").performClick(); compose.onNodeWithTag(noteTag(document)).performScrollTo().performClick() }
    private fun openEditMore(item: String) { compose.onNodeWithTag("markdown-note-edit-more").performClick(); compose.onNodeWithText(item).performScrollTo().performClick() }
    private fun awaitReading() = compose.waitUntil(30_000) { compose.onAllNodesWithTag("markdown-note-edit").fetchSemanticsNodes().isNotEmpty() }
    private fun awaitEditing() = compose.waitUntil(8_000) { compose.onAllNodesWithTag("markdown-note-done").fetchSemanticsNodes().isNotEmpty() }
    private fun native(): NativeDocumentEditText = main { descendants(compose.activity.window.decorView).filterIsInstance<NativeDocumentEditText>().single() }
    private fun descendants(view: View): Sequence<View> = sequence { yield(view); if (view is ViewGroup) repeat(view.childCount) { yieldAll(descendants(view.getChildAt(it))) } }
    private fun <T> main(block: () -> T): T = compose.runOnIdle(block)
}
