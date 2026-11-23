package com.unarchive.android.editor

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.platform.app.InstrumentationRegistry
import android.view.KeyEvent
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import com.unarchive.android.asr.TranscriptTimingAccuracy
import com.unarchive.android.card.*
import com.unarchive.android.editor.assets.*
import com.unarchive.android.editor.native.NativeDocumentEditText
import com.unarchive.android.editor.session.EditOrigin
import com.unarchive.android.editor.ui.MarkdownNoteRoute
import com.unarchive.android.log.AppLogger
import com.unarchive.android.ui.theme.UnarchiveTheme
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * Production Route + real Android codec, card/file stores and ActivityResult
 * contract return. The registry deliberately does not launch system Picker UI;
 * these tests cannot certify the device's actual media-picker interaction.
 */
class NoteImageFlowTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val root = File(context.cacheDir, "note-image-flow-${System.nanoTime()}")
    private var owner by mutableStateOf(TestOwner())
    private var mounted by mutableStateOf(true)
    private val picker = PickerRegistry()
    private lateinit var activeFixture: Fixture
    private val registryOwner = object : ActivityResultRegistryOwner { override val activityResultRegistry = picker }

    @After fun removeOnlySyntheticData() {
        rule.runOnIdle { mounted = false }
        rule.waitForIdle()
        rule.runOnIdle { owner.viewModelStore.clear() }
        check(root.canonicalPath.startsWith(context.cacheDir.canonicalPath + File.separator))
        root.deleteRecursively()
    }

    @Test fun selectedPicturesKeepTheGalleryAtTheSameHeightAndInsertInOrder() {
        val fixture = fixture(withExisting = true, additionalAssets = true)
        mount(fixture); awaitReading(); edit(); placeAtEnd()
        rule.onNodeWithTag("markdown-note-insert").performClick()
        openExistingImages(); waitThumbnail(0); waitThumbnail(1)
        val gallery = rule.onNodeWithTag("markdown-note-existing-image-gallery")
        val toolbar = rule.onNodeWithTag("markdown-note-toolbar")
        val height = gallery.fetchSemanticsNode().boundsInRoot.height
        val y = toolbar.fetchSemanticsNode().boundsInRoot.top
        val assets = fixture.formal.structuredMetadata.assets
        for (index in listOf(1, 0)) {
            rule.onNodeWithTag("markdown-note-existing-image-$index").performClick()
            rule.waitUntil(8_000) { rule.runOnIdle { vm(fixture).images?.state?.value.let {
                it is ImageImportState.Inserted && it.asset.assetId == assets[index].assetId && vm(fixture).imagePresentation == null
            } } }
            awaitOverlayGone()
            assertEquals(y, toolbar.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 2f)
            assertEquals(height, gallery.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.height, 2f)
            assertFalse(rule.runOnIdle { native().rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true })
        }
        val source = rule.runOnIdle { native().bridge!!.session.source }
        assertTrue(source.indexOf(assets[1].relativePath) in 0 until source.indexOf(assets[0].relativePath))
        screenshot("gallery-kept-after-two-inserts")
    }

    @Test fun threeWarmGalleryInsertsNeverDrawTheFullScreenScrim() {
        val fixture = fixture(withExisting = true)
        mount(fixture); awaitReading(); edit(); placeAtEnd()
        rule.onNodeWithTag("markdown-note-insert").performClick()
        openExistingImages(); waitThumbnail(0)
        val tile = rule.onNodeWithTag("markdown-note-existing-image-0")
        val gallery = rule.onNodeWithTag("markdown-note-existing-image-gallery")
        val height = gallery.fetchSemanticsNode().boundsInRoot.height
        fun insertOnce() {
            val previous = rule.runOnIdle { (vm(fixture).images?.state?.value as? ImageImportState.Inserted)?.request?.requestId }
            tile.assertIsEnabled().performClick()
            rule.waitUntil(8_000) { rule.runOnIdle {
                val current = vm(fixture).images?.state?.value as? ImageImportState.Inserted
                current != null && current.request.requestId != previous && vm(fixture).imagePresentation == null
            } }
            awaitOverlayGone()
            assertEquals(height, gallery.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.height, 2f)
            tile.assertIsEnabled()
        }
        insertOnce() // Warm the actual native bitmap cache before timing repeat use.
        val start = System.currentTimeMillis()
        repeat(3) { insertOnce() }
        fun events() = AppLogger.entries.toList().filter { it.at >= start && it.eventName == "note_image_insert" }
        rule.waitUntil(3_000) { events().count { it.stage == "feedback_release" && it.result == "ready" } == 3 }
        val traces = events().groupBy { it.operationId }.values.filter { trace -> trace.any { it.stage == "accepted" } }
        assertEquals(3, traces.size)
        for (trace in traces) {
            assertTrue(trace.any { it.stage == "bitmap_frame_submitted" })
            assertFalse("Warm insertion painted a modal: ${trace.map { it.stage to it.durationMs }}",
                trace.any { it.stage == "feedback_drawn" })
        }
        screenshot("fast-gallery-after-three")
    }

    @Test fun anAcceptedGallerySelectionHasLocalFeedbackBeforeTheModal() {
        val fixture = fixture(withExisting = true)
        val gate = CompletableDeferred<Unit>()
        val importer = object : NoteImageImporter {
            override suspend fun importImage(openStream: () -> java.io.InputStream) = fixture.importer.importImage(openStream)
            override suspend fun useExisting(assetId: String, manifest: List<CardAsset>): CardAsset {
                gate.await()
                return fixture.importer.useExisting(assetId, manifest)
            }
        }
        mount(fixture, importer); awaitReading(); edit(); placeAtEnd()
        rule.onNodeWithTag("markdown-note-insert").performClick()
        openExistingImages(); waitThumbnail(0)
        val tile = rule.onNodeWithTag("markdown-note-existing-image-0")
        try {
            tile.performClick()
            rule.waitUntil(3_000) { tile.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription) == "正在插入" }
            tile.assertIsNotEnabled()
            val op = rule.runOnIdle { checkNotNull(vm(fixture).imagePresentation) }
            assertEquals(fixture.formal.structuredMetadata.assets.first().assetId, op.galleryAssetId)
            gate.complete(Unit)
            awaitImageInserted()
            tile.assertIsEnabled()
        } finally { gate.complete(Unit) }
    }

    @Test fun albumKeepsPrimaryDockAndOneOverlayThroughImportAndDecode() = delayedImageFeedback(false)
    @Test fun reducedMotionUsesStaticOverlayAndFailedDecodeReleasesIt() = delayedImageFeedback(true)

    private fun delayedImageFeedback(reduced: Boolean) {
        val fixture = fixture()
        val importGate = CompletableDeferred<Unit>()
        val decodeGate = java.util.concurrent.CountDownLatch(1)
        val importer = object : NoteImageImporter {
            override suspend fun importImage(openStream: () -> java.io.InputStream): CardAsset {
                importGate.await()
                return fixture.importer.importImage(openStream)
            }
            override suspend fun useExisting(assetId: String, manifest: List<CardAsset>) = fixture.importer.useExisting(assetId, manifest)
        }
        mount(fixture, importer = importer, dark = reduced,
            motion = if (reduced) com.unarchive.android.ui.theme.MotionPolicy.Reduced else com.unarchive.android.ui.theme.MotionPolicy(),
            readManaged = { asset ->
                if (!decodeGate.await(20, java.util.concurrent.TimeUnit.SECONDS) || reduced) null else fixture.bytes(asset)
            })
        try {
            awaitReading(); edit(); placeAtEnd(); choosePhoto()
            val pane = rule.onNodeWithTag("markdown-note-insert-panel")
            val band = pane.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.height
            val topInset = rule.runOnIdle { native().rootWindowInsets!!.getInsets(WindowInsets.Type.statusBars()).top }
            assertTrue(topInset > 0)
            val statusBefore = screenshot(if (reduced) "dark-status-before" else "light-status-before", topInset)
            assertTrue("Status icons need a theme-appropriate background: $statusBefore",
                if (reduced) statusBefore < 96 else statusBefore > 180)
            rule.runOnIdle { picker.returnResult(fixture.inputUri) }
            val tag = "markdown-note-image-insert-overlay"
            val feedback = rule.onNodeWithTag(tag)
            rule.waitUntil(8_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            feedback.assertIsDisplayed()
            val root = rule.onNodeWithTag("markdown-note-screen").fetchSemanticsNode().boundsInRoot
            val cover = feedback.fetchSemanticsNode().boundsInRoot
            assertTrue(cover.left <= root.left && cover.top <= root.top && cover.right >= root.right && cover.bottom >= root.bottom)
            assertEquals(0f, cover.top, 1f)
            val toolbar = rule.onNodeWithTag("markdown-note-topbar").fetchSemanticsNode().boundsInRoot
            assertTrue("Only the overlay, not the controls, belongs under the status icons", toolbar.top >= topInset - 1)
            assertEquals(band, pane.fetchSemanticsNode().boundsInRoot.height, 2f)
            val operation = rule.runOnIdle { vm(fixture).imagePresentation }
            SystemClock.sleep(115) // full scrim alpha, not the initial fade-in frame
            val statusCovered = screenshot(if (reduced) "unified-dark-copy" else "unified-light-copy", topInset)
            assertTrue("Status-bar background should dim: $statusBefore -> $statusCovered", statusCovered <= statusBefore - 3)
            importGate.complete(Unit)
            awaitImageTransaction()
            val host = native()
            assertSame(operation, rule.runOnIdle { vm(fixture).imagePresentation })
            feedback.assertIsDisplayed()
            rule.onNodeWithText("正在插入图片").assertIsDisplayed()
            assertEquals(band, pane.fetchSemanticsNode().boundsInRoot.height, 2f)
            screenshot(if (reduced) "unified-dark-decode" else "unified-light-decode")
            SystemClock.sleep(125)
            screenshot(if (reduced) "unified-dark-decode-next" else "unified-light-decode-next")
            decodeGate.countDown()
            awaitImageInserted()
            rule.runOnIdle {
                val atom = host.text.getSpans(0, host.length(), com.unarchive.android.editor.native.NativeDocumentSpans.OwnedAtomic::class.java).single()
                assertTrue(if (reduced) atom.imageFailed else atom.bitmap != null && atom.bitmapDrawn)
            }
            feedback.assertDoesNotExist()
            pane.assertIsDisplayed()
            val statusAfter = screenshot(if (reduced) "unified-dark-display-error" else "unified-light-ready", topInset)
            assertEquals("Status-bar background restores with the overlay", statusBefore.toDouble(), statusAfter.toDouble(), 2.0)
        } finally { importGate.complete(Unit); decodeGate.countDown() }
    }

    @Test fun fullScreenFeedbackDoesNotPassTouchesThroughToMore() {
        val fixture = fixture()
        val gate = CompletableDeferred<Unit>()
        val importer = object : NoteImageImporter {
            override suspend fun importImage(openStream: () -> java.io.InputStream): CardAsset {
                gate.await(); return fixture.importer.importImage(openStream)
            }
            override suspend fun useExisting(assetId: String, manifest: List<CardAsset>) = fixture.importer.useExisting(assetId, manifest)
        }
        mount(fixture, importer = importer); awaitReading(); edit(); placeAtEnd(); choosePhoto()
        try {
            rule.runOnIdle { picker.returnResult(fixture.inputUri) }
            rule.waitUntil(5_000) { rule.runOnIdle { vm(fixture).images?.state?.value is ImageImportState.Copying } }
            val overlay = "markdown-note-image-insert-overlay"
            rule.waitUntil(5_000) { rule.onAllNodesWithTag(overlay).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("markdown-note-edit-more").performTouchInput { click() }
            rule.onNodeWithTag("markdown-note-more-panel").assertDoesNotExist()
            gate.complete(Unit)
            awaitImageInserted()
            rule.onNodeWithTag("markdown-note-insert-panel").assertIsDisplayed()
            rule.onNodeWithTag("markdown-note-edit-more").performClick()
            rule.onNodeWithTag("markdown-note-more-panel").assertIsDisplayed()
        } finally { gate.complete(Unit) }
    }

    @Test fun imageContractReturnUsesRealImporterAndReopenedDraftThenFormalExportKeepsManifestAndBytes() {
        val fixture = fixture()
        mount(fixture)
        awaitReading(); edit(); placeAtEnd()
        val originalHost = native()
        choosePhoto()
        rule.runOnIdle { picker.returnResult(fixture.inputUri) }
        awaitImageInserted()
        val vm = vm(fixture)
        val first = rule.runOnIdle { vm.coordinator.currentAssets.single() }
        val source = rule.runOnIdle { native().bridge!!.session.captureSnapshot().source }
        assertTrue(source.contains(first.relativePath))
        assertEquals(1, rule.runOnIdle { native().bridge!!.session.projection.nodes.count { it.node.atomic?.kind == "image" } })
        assertSame(originalHost, native())
        assertTrue(fixture.cardRepository.assetFile(fixture.card, first)!!.isFile)
        rule.runOnIdle { vm.flushBoundary() }
        rule.waitUntil(8_000) { fixture.noteRepository.loadRecoveryState(fixture.card.cardId, fixture.card.cardVersion)
            .any { it.draft?.assets?.contains(first) == true && it.draft.markdown == source } }
        rule.runOnIdle { mounted = false }; rule.waitForIdle()
        rule.runOnIdle { owner.viewModelStore.clear(); owner = TestOwner(); mounted = true }
        awaitReading()
        assertEquals(fixture.formal.markdown, fixture.noteRepository.find(fixture.card.cardId, fixture.card.cardVersion)?.markdown)
        rule.onNodeWithTag("markdown-note-recovery").performClick()
        rule.onNodeWithTag("markdown-note-restore-0").performClick(); awaitEditing()
        rule.waitUntil(8_000) { rule.runOnIdle { vm(fixture).coordinator.currentAssets == listOf(first) &&
            native().bridge!!.session.source == source } }
        rule.onNodeWithTag("markdown-note-done").performClick(); awaitReading()
        val formal = fixture.noteRepository.find(fixture.card.cardId, fixture.card.cardVersion)!!
        assertEquals(source, formal.markdown)
        assertEquals(listOf(first), formal.structuredMetadata.assets)
        val snapshot = FormalMarkdownSnapshotResolver.resolve(fixture.card, formal)
        val exported = KnowledgeCardExport.portable(snapshot.card) {
            KnowledgeCardExport.readManagedAsset(it, fixture.cardRepository.assetFile(snapshot.card, it))
        }
        assertTrue(exported.isFullyPortable)
        assertEquals(1, exported.assets.embeddedCount)
        assertTrue(exported.markdown.contains("data:image/png;base64,"))
        assertFalse(exported.markdown.contains(first.relativePath))
        assertEquals(source, fixture.noteRepository.find(fixture.card.cardId, fixture.card.cardVersion)?.markdown)
        assertEquals(1, picker.launched.get())
        assertEquals("PickVisualMedia", picker.lastContract)
    }

    @Test fun cancellingThePickerKeepsTheExactCaretSourceAndFormalRevision() {
        val fixture = fixture()
        mount(fixture); awaitReading(); edit(); placeAtEnd()
        val source = rule.runOnIdle { native().bridge!!.session.source }
        val selection = rule.runOnIdle { native().bridge!!.sourceSelection() }
        choosePhoto()
        rule.runOnIdle { picker.returnResult(null) }
        rule.waitUntil(5_000) { rule.runOnIdle { vm(fixture).images?.state?.value is ImageImportState.Cancelled } }
        assertEquals(source, rule.runOnIdle { native().bridge!!.session.source })
        assertEquals(selection, rule.runOnIdle { native().bridge!!.sourceSelection() })
        assertTrue(rule.runOnIdle { vm(fixture).coordinator.currentAssets.isEmpty() })
        rule.onNodeWithTag("markdown-note-insert-panel").assertIsDisplayed()
        rule.onNodeWithTag("markdown-note-toolbar").assertIsDisplayed()
        rule.onNodeWithTag("markdown-note-done").performClick(); awaitReading()
        assertEquals(fixture.formal.markdownRevision, fixture.noteRepository.find(fixture.card.cardId, fixture.card.cardVersion)?.markdownRevision)
    }

    @Test fun inFlightDocumentChangeRequiresPlacementAndSaveWaitsForItsResolution() {
        val fixture = fixture()
        val gate = CompletableDeferred<Unit>()
        val importer = object : NoteImageImporter {
            override suspend fun importImage(openStream: () -> java.io.InputStream): CardAsset {
                gate.await(); return fixture.importer.importImage(openStream)
            }
            override suspend fun useExisting(assetId: String, manifest: List<CardAsset>) = fixture.importer.useExisting(assetId, manifest)
        }
        mount(fixture, importer); awaitReading(); edit(); placeAtEnd()
        choosePhoto(); rule.runOnIdle { picker.returnResult(fixture.inputUri) }
        rule.waitUntil(5_000) { rule.runOnIdle { vm(fixture).images?.state?.value is ImageImportState.Copying } }
        val native = native()
        // A synthetic concurrent document transaction, not injected picker content.
        rule.runOnIdle { native.bridge!!.session.replaceSource(native.bridge!!.session.source.length,
            native.bridge!!.session.source.length, "late text\n\n", origin = EditOrigin.SOURCE); native.bridge!!.refresh() }
        val changed = rule.runOnIdle { native.bridge!!.session.source }
        gate.complete(Unit)
        rule.waitUntil(8_000) { rule.runOnIdle { vm(fixture).images?.state?.value is ImageImportState.AwaitingPlacement } }
        assertEquals(changed, rule.runOnIdle { native.bridge!!.session.source })
        rule.onNodeWithText("返回正文").performClick()
        rule.onNodeWithTag("markdown-note-done").performClick()
        rule.onNodeWithText("图片导入").assertIsDisplayed()
        assertEquals(fixture.formal.markdownRevision, fixture.noteRepository.find(fixture.card.cardId, fixture.card.cardVersion)?.markdownRevision)
        rule.onNodeWithText("插入到当前光标").performClick()
        awaitImageInserted()
        assertTrue(rule.runOnIdle { native.bridge!!.session.source.contains("late text") })
        assertTrue(rule.runOnIdle { native.bridge!!.session.source.contains("![图片](assets/") })
    }

    @Test fun undoAndRedoImageRestoreTheSourceAndAssetManifestAsOneTransaction() {
        val fixture = fixture()
        mount(fixture); awaitReading(); edit(); placeAtEnd()
        val before = rule.runOnIdle { native().bridge!!.session.source }
        choosePhoto(); rule.runOnIdle { picker.returnResult(fixture.inputUri) }; awaitImageInserted()
        val imported = rule.runOnIdle { vm(fixture).coordinator.currentAssets.single() }
        val inserted = rule.runOnIdle { native().bridge!!.session.source }
        rule.onNodeWithTag("markdown-note-undo").performClick()
        rule.waitUntil(5_000) { rule.runOnIdle { native().bridge!!.session.source == before } }
        assertTrue("Undo must restore the prior manifest while keeping the file for redo",
            rule.runOnIdle { vm(fixture).coordinator.currentAssets.isEmpty() })
        assertTrue(fixture.cardRepository.assetFile(fixture.card, imported)!!.isFile)
        rule.onNodeWithTag("markdown-note-redo").performClick()
        rule.waitUntil(5_000) { rule.runOnIdle { native().bridge!!.session.source == inserted } }
        assertEquals(listOf(imported), rule.runOnIdle { vm(fixture).coordinator.currentAssets })
    }

    @Test fun anExistingScreenshotInsertsWithoutAnotherPhysicalCopy() {
        val fixture = fixture(withExisting = true)
        mount(fixture); awaitReading(); edit(); placeAtEnd()
        val existing = fixture.formal.structuredMetadata.assets.single()
        val filesBefore = fixture.cardRepository.assetFile(fixture.card, existing)!!.parentFile!!.listFiles()!!.toSet()
        rule.onNodeWithTag("markdown-note-insert").performClick()
        openExistingImages(); waitThumbnail(0); rule.onNodeWithTag("markdown-note-existing-image-0").performClick(); awaitImageInserted()
        assertEquals(listOf(existing), rule.runOnIdle { vm(fixture).coordinator.currentAssets })
        assertTrue(rule.runOnIdle { native().bridge!!.session.source.contains(existing.relativePath) })
        assertEquals(filesBefore, fixture.cardRepository.assetFile(fixture.card, existing)!!.parentFile!!.listFiles()!!.toSet())
        assertEquals(0, picker.launched.get())
    }

    @Test fun insertionWithinAnOrdinaryParagraphCreatesARealAtomicImageInsteadOfRawMarkdownText() {
        val fixture = fixture()
        mount(fixture); awaitReading(); edit()
        rule.runOnIdle { native().bridge!!.revealSourceOffset(fixture.formal.markdown.indexOf("正文") + 1) }
        choosePhoto(); rule.runOnIdle { picker.returnResult(fixture.inputUri) }; awaitImageInserted()
        assertEquals("An image inserted at a normal writing caret must be an atomic image node", 1,
            rule.runOnIdle { native().bridge!!.session.projection.nodes.count { it.node.atomic?.kind == "image" } })
        assertFalse(rule.runOnIdle { native().text.contains("![图片]") })
    }

    @Test fun imageGalleryBackThenSelectionPreservesAnchorAndChoosesTheSecondAsset() {
        val fixture = fixture(withExisting = true, additionalAssets = true)
        mount(fixture, dark = false, motion = com.unarchive.android.ui.theme.MotionPolicy())
        awaitReading(); edit(); placeAtEnd()
        val host = native()
        val initial = rule.runOnIdle { host.bridge!!.session.captureSnapshot() }
        val toolbar = rule.onNodeWithTag("markdown-note-toolbar")
        rule.onNodeWithTag("markdown-note-insert").performClick()
        val anchored = toolbar.fetchSemanticsNode().boundsInRoot.top
        val primary = rule.onNodeWithTag("markdown-note-insert-panel")
        val height = primary.fetchSemanticsNode().boundsInRoot.height
        rule.onNodeWithText("插入已有图片 1").assertDoesNotExist()
        rule.onNodeWithText("切换任务勾选").assertDoesNotExist()
        rule.onNodeWithText("关闭").assertDoesNotExist()
        screenshot("v2-insert-with-assets")
        openExistingImages(); waitThumbnail(0); waitThumbnail(1)
        assertEquals(anchored, toolbar.fetchSemanticsNode().boundsInRoot.top, 2f)
        assertEquals(height, rule.onNodeWithTag("markdown-note-existing-image-gallery").fetchSemanticsNode().boundsInRoot.height, 2f)
        rule.onNodeWithTag("markdown-note-existing-image-2").assertIsNotEnabled()
        rule.onNodeWithText("图片不可用").assertIsDisplayed()
        screenshot("v2-existing-images")
        rule.onNodeWithTag("markdown-note-existing-image-back").performClick()
        assertEquals(height, primary.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.height, 2f)
        rule.onNodeWithTag("markdown-note-existing-image-gallery").assertDoesNotExist()
        openExistingImages()
        val back = InstrumentationRegistry.getInstrumentation()
        back.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        rule.onNodeWithTag("markdown-note-insert-panel").assertIsDisplayed()
        assertEquals(initial.selection, rule.runOnIdle { host.bridge!!.session.selection })
        assertEquals(initial.source, rule.runOnIdle { host.bridge!!.session.source })
        openExistingImages(); waitThumbnail(1)
        rule.onNodeWithTag("markdown-note-existing-image-1").performClick(); awaitImageInserted()
        val selected = fixture.formal.structuredMetadata.assets[1]
        val inserted = rule.runOnIdle { host.bridge!!.session.source }
        assertTrue(inserted.startsWith(initial.source.trimEnd()))
        assertTrue(inserted.contains(selected.relativePath))
        assertFalse(inserted.contains(fixture.formal.structuredMetadata.assets.first().relativePath))
        assertSame(host, native())
        assertEquals(initial.source, fixture.noteRepository.find(fixture.card.cardId, fixture.card.cardVersion)?.markdown)
        assertEquals(0, picker.launched.get())
        rule.onNodeWithTag("markdown-note-undo").performClick()
        rule.waitUntil(5_000) { rule.runOnIdle { host.bridge!!.session.source == initial.source } }
    }

    @Test fun thumbnailTransitionHasAnIntermediateFrameAndCanBeReversed() {
        val fixture = fixture(withExisting = true)
        mount(fixture, motion = com.unarchive.android.ui.theme.MotionPolicy())
        awaitReading(); edit()
        val host = native()
        // Test the nested animation after the edit screen's separate initial IME handoff.
        rule.waitUntil(8_000) { rule.runOnIdle { host.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true } }
        rule.onNodeWithTag("markdown-note-insert").performClick()
        rule.waitUntil(5_000) { rule.runOnIdle { host.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) != true } }
        val primary = rule.onNodeWithTag("markdown-note-insert-panel")
        val gallery = rule.onNodeWithTag("markdown-note-existing-image-gallery")
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("markdown-note-insert-panel").fetchSemanticsNodes().isNotEmpty() }
        val left = primary.fetchSemanticsNode().boundsInRoot.left
        rule.mainClock.autoAdvance = false
        try {
            openExistingImages()
            rule.mainClock.advanceTimeBy(64)
            val during = gallery.fetchSemanticsNode().boundsInRoot.left
            assertTrue("Expected an in-flight horizontal offset: $during vs $left", during > left + 1f)
            primary.assertDoesNotExist()
            screenshot("v2-gallery-inflight")
            rule.onNodeWithTag("markdown-note-existing-image-back").performClick()
            rule.mainClock.advanceTimeBy(350)
            primary.assertIsDisplayed()
            gallery.assertDoesNotExist()
        } finally {
            rule.mainClock.autoAdvance = true
        }
        assertEquals(fixture.formal.markdown, rule.runOnIdle { native().bridge!!.session.source })
    }

    @Test fun imageGalleryReducedMotionAndMenuSwitchDoNotLeaveAStalePicker() {
        val fixture = fixture(withExisting = true)
        mount(fixture, dark = true, motion = com.unarchive.android.ui.theme.MotionPolicy.Reduced)
        awaitReading(); edit()
        rule.onNodeWithTag("markdown-note-insert").performClick(); openExistingImages(); waitThumbnail(0)
        screenshot("v2-existing-images-reduced-dark")
        rule.onNodeWithTag("markdown-note-edit-more").performClick()
        rule.onNodeWithTag("markdown-note-existing-image-gallery").assertDoesNotExist()
        rule.onNodeWithTag("markdown-note-more-panel").assertIsDisplayed()
        rule.onNodeWithText("查看当前内容").assertDoesNotExist()
        rule.onNodeWithText("返回笔记库").assertDoesNotExist()
        rule.onNodeWithText("低频格式").assertDoesNotExist()
        rule.onNodeWithText("切换任务勾选").assertDoesNotExist()
        rule.onNodeWithText("关闭").assertDoesNotExist()
        rule.onNodeWithTag("markdown-note-insert").performClick()
        rule.onNodeWithTag("markdown-note-insert-panel").assertIsDisplayed()
        rule.onNodeWithTag("markdown-note-existing-image-gallery").assertDoesNotExist()
        assertEquals(fixture.formal.markdown, rule.runOnIdle { native().bridge!!.session.source })
    }

    private fun openExistingImages() = rule.onNodeWithTag("markdown-note-existing-images").performClick()
    private fun waitThumbnail(index: Int) {
        val nodes = rule.onAllNodesWithTag("markdown-note-existing-image-$index")
        rule.waitUntil(8_000) { nodes.fetchSemanticsNodes().singleOrNull()?.config?.getOrNull(SemanticsProperties.ContentDescription)
            ?.contains("插入图片 ${index + 1}") == true }
        rule.onNodeWithTag("markdown-note-existing-image-$index").assertIsEnabled()
    }
    private fun screenshot(name: String, statusInset: Int = 0): Int {
        val run = InstrumentationRegistry.getArguments().getString("noteEditorReportRun", "command-dock-v2")!!
        val directory = File(context.getExternalFilesDir(null), "note-editor-redesign/${run.replace(Regex("[^A-Za-z0-9_-]"), "_")}")
        check(directory.mkdirs() || directory.isDirectory)
        val bitmap = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        // Median of the central status-bar background; not the adaptive text/icons.
        val status = if (statusInset > 0) (bitmap.width * 4 / 10 until bitmap.width * 6 / 10 step 3)
            .map { android.graphics.Color.red(bitmap.getPixel(it, statusInset / 2)) }.sorted().let { it[it.size / 2] } else 0
        bitmap.recycle()
        return status
    }

    private fun mount(fixture: Fixture, importer: NoteImageImporter = fixture.importer,
        dark: Boolean = false, motion: com.unarchive.android.ui.theme.MotionPolicy = com.unarchive.android.ui.theme.MotionPolicy(),
        readManaged: (CardAsset) -> ByteArray? = fixture::bytes) {
        activeFixture = fixture
        rule.runOnUiThread { rule.activity.enableEdgeToEdge() }
        rule.setContent {
            UnarchiveTheme(darkTheme = dark, motionPolicy = motion) {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides registryOwner,
                    LocalViewModelStoreOwner provides owner) {
                    if (mounted) MarkdownNoteRoute(fixture.card.cardId, fixture.card.cardVersion, fixture.noteRepository,
                        onBack = {}, imageImporter = importer, readAsset = readManaged, applyPageInsets = true)
                }
            }
        }
    }
    private fun vm(fixture: Fixture): MarkdownNoteViewModel = ViewModelProvider(owner)[
        "markdown-note-${fixture.card.cardId.value}-${fixture.card.cardVersion}", MarkdownNoteViewModel::class.java]
    private fun awaitReading() = rule.waitUntil(10_000) { rule.onAllNodesWithTag("markdown-note-edit").fetchSemanticsNodes().isNotEmpty() }
    private fun awaitEditing() = rule.waitUntil(5_000) { rule.onAllNodesWithTag("markdown-note-done").fetchSemanticsNodes().isNotEmpty() }
    private fun edit() {
        rule.onNodeWithTag("markdown-note-edit").performClick(); awaitEditing()
        val (x, y) = rule.runOnIdle {
            val host = native()
            val xy = IntArray(2).also(host::getLocationOnScreen)
            (xy[0] + host.totalPaddingLeft + 2f) to (xy[1] + host.totalPaddingTop + host.layout.getLineBottom(0) / 2f)
        }
        val down = SystemClock.uptimeMillis()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
        }
        rule.waitUntil(8_000) { rule.runOnIdle { native().rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true } }
    }
    private fun choosePhoto() {
        rule.onNodeWithTag("markdown-note-insert").performClick()
        rule.onNodeWithTag("markdown-note-pick-photo").performClick()
        rule.waitUntil(5_000) { picker.requestCode != null }
    }
    private fun placeAtEnd() = rule.runOnIdle { val bridge = native().bridge!!; bridge.revealSourceOffset(bridge.session.source.length) }
    private fun awaitImageTransaction() = rule.waitUntil(10_000) {
        rule.runOnIdle { vm(activeFixture).images?.state?.value is ImageImportState.Inserted }
    }
    private fun awaitImageInserted() {
        awaitImageTransaction()
        rule.waitUntil(10_000) { rule.runOnIdle { vm(activeFixture).imagePresentation == null } }
        awaitOverlayGone()
    }
    private fun awaitOverlayGone() = rule.waitUntil(2_000) {
        rule.onAllNodesWithTag("markdown-note-image-insert-overlay").fetchSemanticsNodes().isEmpty()
    }
    private fun native(): NativeDocumentEditText = if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) nativeView()
        else rule.runOnIdle { nativeView() }
    private fun nativeView() = descendants(rule.activity.window.decorView).filterIsInstance<NativeDocumentEditText>().single()
    private fun descendants(view: View): Sequence<View> = sequence { yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index))) }
    private fun fixture(withExisting: Boolean = false, additionalAssets: Boolean = false): Fixture {
        check(root.mkdirs() || root.isDirectory)
        val input = File(root, "synthetic.png")
        val bitmap = Bitmap.createBitmap(12, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GREEN) }
        input.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }; bitmap.recycle()
        val cardRepository = FileKnowledgeCardRepository(File(root, "cards"))
        val card = cardRepository.save(KnowledgeCard(KnowledgeCardId("bilibili", "BV_IMAGE_FLOW"), "v1",
            "https://www.bilibili.com/video/BV_IMAGE_FLOW", "合成图片笔记", "synthetic", 1L,
            TranscriptTimingAccuracy.EXACT, emptyList(), analysisState = CardStageState.SKIPPED,
            screenshotsState = CardStageState.SKIPPED, createdAtEpochMs = 1L, updatedAtEpochMs = 1L,
            markdown = "# 合成图片笔记\n\n正文原样保留\n\n"))
        fun managed(name: String, bytes: ByteArray) = cardRepository.saveAsset(card.cardId, card.cardVersion, name, bytes, mimeType = "image/png")
        val assets = buildList {
            if (withExisting) add(managed("synthetic-existing", input.readBytes()))
            if (additionalAssets) {
                val extra = Bitmap.createBitmap(120, 72, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }
                val buffer = java.io.ByteArrayOutputStream()
                assertTrue(extra.compress(Bitmap.CompressFormat.PNG, 100, buffer)); extra.recycle()
                add(managed("synthetic-blue", buffer.toByteArray()))
                add(managed("synthetic-invalid", byteArrayOf(1, 2, 3, 4)))
            }
        }
        val noteRepository = FileNoteContentRepository(File(root, "notes"))
        val content = NoteContent(card.cardId, card.cardVersion, card.markdown, 0L, card.toNoteDocument().copy(assets = assets),
            createdAtEpochMs = 1L, updatedAtEpochMs = 1L)
        val formal = noteRepository.save(content).content
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", input)
        return Fixture(cardRepository, card, noteRepository, formal, uri, NoteAssetStore(cardRepository, card, root))
    }
    private data class Fixture(val cardRepository: FileKnowledgeCardRepository, val card: KnowledgeCard,
        val noteRepository: FileNoteContentRepository, val formal: NoteContent, val inputUri: Uri, val importer: NoteAssetStore) {
        fun bytes(asset: CardAsset): ByteArray? = KnowledgeCardExport.readManagedAsset(asset,
            cardRepository.assetFile(card.copy(assets = listOf(asset)), asset))
    }
    private class TestOwner : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private class PickerRegistry : ActivityResultRegistry() {
        var requestCode: Int? = null; private set
        val launched = AtomicInteger()
        var lastContract: String? = null; private set
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            check(contract is ActivityResultContracts.PickVisualMedia)
            this.requestCode = requestCode; lastContract = contract.javaClass.simpleName; launched.incrementAndGet()
        }
        fun returnResult(uri: Uri?) {
            val code = checkNotNull(requestCode); requestCode = null
            dispatchResult(code, if (uri == null) Activity.RESULT_CANCELED else Activity.RESULT_OK,
                uri?.let { Intent().setData(it) })
        }
    }
}
