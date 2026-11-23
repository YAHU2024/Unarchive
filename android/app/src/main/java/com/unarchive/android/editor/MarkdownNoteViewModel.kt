package com.unarchive.android.editor

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.unarchive.android.card.*
import com.unarchive.android.editor.native.NativeEditorBridge
import com.unarchive.android.editor.persistence.NotePersistenceCoordinator
import com.unarchive.android.editor.projection.DocumentTitleResolver
import com.unarchive.android.editor.projection.NoteNavigationIndex
import com.unarchive.android.editor.projection.NoteFindHit
import com.unarchive.android.editor.projection.NoteOutlineEntry
import com.unarchive.android.editor.session.*
import com.unarchive.android.editor.assets.*
import com.unarchive.android.editor.ai.*
import java.io.InputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

class MarkdownNoteViewModel(private val cardId: KnowledgeCardId, private val cardVersion: String, private val repository: FileNoteContentRepository,
    private val savedState: SavedStateHandle? = null) : ViewModel() {
    var bridge: NativeEditorBridge? by mutableStateOf(null); private set
    var sourceScratch: NoteSourceScratch? by mutableStateOf(null); private set
    var linkCommandError: String? by mutableStateOf(null); private set
    var sourceError: String? by mutableStateOf(null); private set
    var sourceReadOnly by mutableStateOf(false); private set
    var confirmSourceDiscard by mutableStateOf(false); private set
    var barrierCommand: DocumentFormatCommand? by mutableStateOf(null); private set
    var sourceBarrier by mutableStateOf(false); private set
    var formatState by mutableStateOf<SelectionFormatState?>(null); private set
    internal var inlineFormatBusy by mutableStateOf(false); private set
    internal var inlineFormatMessage by mutableStateOf<String?>(null); private set
    private var inlineFormatEpoch = 0
    private var inlineFormatBarrier: Pair<DocumentFormatCommand, ImmutableDocumentSnapshot>? = null
    var images: ImageImportCoordinator? by mutableStateOf(null); private set
    var pendingPicker: ImageImportRequest? by mutableStateOf(null); private set
    private var importJob: Job? = null
    internal var imagePresentation: NoteImagePresentation? by mutableStateOf(null); private set
    internal var imagePresentationNotice: String? by mutableStateOf(null); private set
    private var imagePresentationWatchdog: Job? = null

    private fun startImagePresentation(requestId: String, galleryAssetId: String? = null) {
        if (imagePresentation?.requestId == requestId) return
        val feedback = NoteImagePresentation(requestId, galleryAssetId)
        imagePresentation = feedback
        bridge?.imagePresentationBlocksInput = true
        feedback.mark("accepted")
        imagePresentationWatchdog?.cancel()
        imagePresentationWatchdog = viewModelScope.launch {
            delay(20_000)
            // Stop blocking the editor without claiming to cancel a committed or running import.
            if (imagePresentation === feedback) {
                imagePresentationNotice = if (images?.state?.value is ImageImportState.Inserted)
                    "图片已插入，正文显示等待超时" else "图片仍在处理中"
                endImagePresentation(requestId, "wait_expired")
            }
        }
    }

    private fun endImagePresentation(requestId: String, result: String) {
        val feedback = imagePresentation?.takeIf { it.requestId == requestId } ?: return
        feedback.finish(result)
        imagePresentation = null
        bridge?.imagePresentationBlocksInput = false
        imagePresentationWatchdog?.cancel()
        imagePresentationWatchdog = null
        bridge?.stopWatchingInsertedImage(requestId)
    }

    internal fun clearImagePresentationNotice() { imagePresentationNotice = null }
    var findQuery by mutableStateOf(""); private set
    var findHits by mutableStateOf<List<NoteFindHit>>(emptyList()); private set
    var findPosition by mutableStateOf(-1); private set
    var finding by mutableStateOf(false); private set
    private var findJob: Job? = null
    private var findToken = 0L
    private var navigationIndex: NoteNavigationIndex? = null
    private var navigationSession: String? = null
    var outline by mutableStateOf<List<NoteOutlineEntry>>(emptyList()); private set
    var ai: AiProposalCoordinator? by mutableStateOf(null); private set
    var aiSavePrompt by mutableStateOf(false); private set
    var aiBarrier by mutableStateOf(false); private set
    private var generateAfterSave = false
    private val retainedAssets = linkedMapOf<String, CardAsset>()
    var activeNode: DocumentNode? by mutableStateOf(null); private set
    var openLink: String? by mutableStateOf(null); private set
    private var panelScrollY: Int? = null
    val coordinator: NoteEditorCoordinator = NoteEditorCoordinator(cardId, cardVersion, NotePersistenceCoordinator(repository), viewModelScope,
        onBlockedInputBoundary = { stage -> bridge?.noteBlockedInputBoundary(stage) },
        openDocument = { content ->
            val session = withContext(Dispatchers.Default) {
                DocumentSession(content.markdown).also { document ->
                    document.initializeAssets(content.structuredMetadata.assets.map(::assetReference))
                }
            }
            val native = NativeEditorBridge(session, viewModelScope)
            native.onAccepted = { accepted -> publish(accepted, content.structuredMetadata.title) }
            object : NoteDocumentPort {
                override fun activate() {
                    bridge?.dispose(); bridge = native
                    retainedAssets.clear(); content.structuredMetadata.assets.forEach { retainedAssets[it.assetId] = it }
                    native.onHistoryBarrier = { barrierCommand = it }
                    native.onNodeAction = { rememberPanelPosition(); activeNode = it }
                    native.onLink = { openLink = it }
                    native.setFallbackTitle(content.structuredMetadata.title)
                    native.setSourceSummary(formalSourceSummary(content))
                    rebuildNavigation(session.captureSnapshot())
                    viewModelScope.launch {
                        native.state.map { listOf(it.acceptedVersion, it.selectionAnchor.toLong(), it.selectionFocus.toLong(), it.formatGeneration) }
                            .distinctUntilChanged().collectLatest {
                                formatState = withContext(Dispatchers.Default) { DocumentFormatCommands.selectionState(session) }
                            }
                    }
                }
                override fun dispose() { native.dispose() }
                override fun displayTitle(fallback: String) = DocumentTitleResolver.resolve(session.projection, fallback)
                override suspend fun capture(): NoteEditorSnapshot? {
                    if (!native.finishInputAndAwait()) return null
                    val snapshot = session.captureSnapshot()
                    reconcileAssets(snapshot)
                    val selection = native.sourceSelection()
                    return NoteEditorSnapshot(snapshot.source, snapshot.version, selection.anchor, selection.focus)
                }
                override fun captureAccepted(): NoteEditorSnapshot {
                    val snapshot = session.captureSnapshot()
                    reconcileAssets(snapshot)
                    val (anchor, focus) = snapshot.selection
                    return NoteEditorSnapshot(snapshot.source, snapshot.version,
                        snapshot.projection.sourceOffset(anchor), snapshot.projection.sourceOffset(focus, focus > anchor))
                }
                override suspend fun restore(markdown: String, selectionStart: Int, selectionEnd: Int) {
                    restoreSnapshot(markdown, selectionStart, selectionEnd, coordinator.currentAssets)
                }
                override suspend fun restoreSnapshot(markdown: String, selectionStart: Int, selectionEnd: Int, assets: List<CardAsset>) {
                    check(native.finishInputAndAwait())
                    assets.forEach { retainedAssets[it.assetId] = it }
                    withContext(Dispatchers.Default) {
                        session.registerAssets(assets.map(::assetReference))
                        val result = session.restoreRecoveredSnapshot(markdown, assets.map { it.assetId }.toSet())
                        check(result !is SessionResult.Rejected)
                        session.updateSelection(DocumentSelection(session.projection.projectedOffset(selectionStart),
                            session.projection.projectedOffset(selectionEnd)))
                    }
                    native.refresh()
                    check(native.finishInputAndAwait())
                }
                override suspend fun markFormal(markdown: String) { check(session.source == markdown) }
            }
        })
    val state = coordinator.state
    val effects = coordinator.effects

    init { coordinator.open() }

    private fun publish(snapshot: ImmutableDocumentSnapshot, fallback: String) {
        reconcileAssets(snapshot)
        val selection = snapshot.selection
        coordinator.documentChanged(NoteEditorSnapshot(snapshot.source, snapshot.version,
            snapshot.projection.sourceOffset(selection.anchor), snapshot.projection.sourceOffset(selection.focus)),
            DocumentTitleResolver.resolve(snapshot.projection, fallback), snapshot.canUndo, snapshot.canRedo)
        images?.contextChanged(importContext())
        if (state.value.panel == NoteEditorPanel.Find && findQuery.isNotEmpty()) find(findQuery)
        else if (state.value.panel == NoteEditorPanel.Outline) rebuildNavigation(snapshot)
        coordinator.formal?.let { formal -> ai?.updateContext(AiDocumentContext(formal, snapshot.source, snapshot.version,
            coordinator.currentAssets, coordinator.recovery.isNotEmpty() || coordinator.pendingSourceEdit != null)) }
    }

    private fun rebuildNavigation(snapshot: ImmutableDocumentSnapshot) {
        val session = bridge?.session ?: return
        viewModelScope.launch {
            val index = withContext(Dispatchers.Default) {
                val full = session.navigationSnapshot()
                NoteNavigationIndex(full.projection, full.version)
            }
            if (bridge?.session?.sessionId == snapshot.sessionId && bridge?.session?.version == snapshot.version) {
                navigationIndex = index; navigationSession = snapshot.sessionId; outline = index.outline
            }
        }
    }

    private fun assetReference(asset: CardAsset) = DocumentAssetReference(asset.assetId, asset.relativePath,
        asset.kind == CardAssetKind.COVER || asset.kind == CardAssetKind.CHAPTER_SCREENSHOT)
    private fun reconcileAssets(snapshot: ImmutableDocumentSnapshot) {
        coordinator.currentAssets.forEach { retainedAssets[it.assetId] = it }
        val assets = snapshot.activeAssetIds.map { checkNotNull(retainedAssets[it]) { "Missing asset metadata in this session" } }
        if (assets != coordinator.currentAssets) coordinator.setAssets(assets)
    }

    fun find(query: String) {
        findQuery = query
        val token = ++findToken
        findJob?.cancel()
        val session = bridge?.session ?: return
        val snapshot = session.captureSnapshot()
        finding = true
        findJob = viewModelScope.launch {
            val hits = withContext(Dispatchers.Default) {
                val index = if (navigationIndex?.version == snapshot.version && navigationSession == snapshot.sessionId) navigationIndex!!
                    else session.navigationSnapshot().let { NoteNavigationIndex(it.projection, it.version) }.also {
                        navigationIndex = it; navigationSession = snapshot.sessionId
                    }
                index.find(query)
            }
            if (token != findToken || bridge?.session?.version != snapshot.version) return@launch
            findHits = hits; findPosition = if (hits.isEmpty()) -1 else 0; finding = false
            outline = navigationIndex?.outline.orEmpty()
            hits.firstOrNull()?.let { revealSourceOffset(it.sourceStart) }
        }
    }
    fun nextFind(delta: Int) {
        if (findHits.isEmpty()) return
        findPosition = Math.floorMod(findPosition + delta, findHits.size)
        revealSourceOffset(findHits[findPosition].sourceStart)
    }

    fun revealSourceOffset(offset: Int) {
        // Explicit navigation replaces the return position of an opened panel.
        panelScrollY = null
        bridge?.revealSourceOffset(offset)
    }

    fun onIntent(intent: NoteEditorIntent) {
        if (intent in setOf(NoteEditorIntent.Done, NoteEditorIntent.SaveAndLeave, NoteEditorIntent.SaveThenExternal) && images?.needsResolution == true) {
            coordinator.onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Import)); return
        }
        when (intent) {
            NoteEditorIntent.Undo -> bridge?.undo()
            NoteEditorIntent.Redo -> bridge?.redo()
            is NoteEditorIntent.OpenPanel -> {
                if (intent.panel == NoteEditorPanel.Link) clearLinkCommandError()
                // Capture the visible position before settling native input:
                // restoring an atomic caret can scroll TextView in the barrier.
                rememberPanelPosition()
                viewModelScope.launch {
                    if (bridge?.finishInputAndAwait() == false) {
                        restorePanelPosition()
                        return@launch
                    }
                    bridge?.hideIme()
                    if (intent.panel == NoteEditorPanel.Source) openSource()
                    else {
                        if (intent.panel == NoteEditorPanel.Outline) bridge?.session?.captureSnapshot()?.let(::rebuildNavigation)
                        coordinator.onIntent(intent)
                        if (intent.panel == NoteEditorPanel.Find && findQuery.isNotEmpty()) find(findQuery)
                    }
                }
            }
            NoteEditorIntent.ClosePanel -> {
                if (state.value.panel == NoteEditorPanel.Find) { findJob?.cancel(); finding = false }
                if (state.value.panel == NoteEditorPanel.Source) cancelSource()
                else { coordinator.onIntent(intent); restorePanelPosition() }
            }
            NoteEditorIntent.RequestLeave -> { generateAfterSave = false; coordinator.onIntent(intent) }
            else -> coordinator.onIntent(intent)
        }
    }

    fun configureAi(proposalRepository: MarkdownAiProposalRepository, generator: MarkdownAiProposalGenerator?,
        isManagedAssetAvailable: (CardAsset) -> Boolean) {
        if (ai != null || coordinator.formal == null) return
        val controller = AiProposalCoordinator(viewModelScope, proposalRepository, generator,
            { repository.find(cardId, cardVersion) }, { repository.findRevision(cardId, cardVersion, it) }, isManagedAssetAvailable)
        ai = controller
        viewModelScope.launch { aiContext()?.let { controller.restore(it) } }
        viewModelScope.launch { state.collect { current ->
            if (current.mode == NoteEditorMode.Editing && current.error?.domain == NoteErrorDomain.Save) generateAfterSave = false
        } }
    }

    private suspend fun aiContext(): AiDocumentContext? {
        val native = bridge ?: return null
        if (!native.finishInputAndAwait()) return null
        val formal = coordinator.formal ?: return null
        val snapshot = native.session.captureSnapshot()
        return AiDocumentContext(formal, snapshot.source, snapshot.version, coordinator.currentAssets,
            coordinator.recovery.isNotEmpty() || coordinator.pendingSourceEdit != null || images?.needsResolution == true)
    }

    fun generateAi() {
        viewModelScope.launch {
            val context = aiContext() ?: return@launch
            if (context.hasUnresolvedRecovery) { sourceError = "请先处理恢复草稿、源码暂存或图片导入"; return@launch }
            if (!context.clean) { aiSavePrompt = true; return@launch }
            ai?.generate(context)
        }
    }
    fun saveAndGenerateAi() { aiSavePrompt = false; generateAfterSave = true; onIntent(NoteEditorIntent.Done) }
    fun continueAiEditing() { aiSavePrompt = false; generateAfterSave = false }
    private fun formalSourceSummary(content: NoteContent): String {
        val author = content.structuredMetadata.source.ownerName.trim().ifEmpty { "原作者未知" }
        val saved = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
            .format(java.util.Date(content.updatedAtEpochMs))
        return "$author · $saved"
    }

    fun formalCommitted(content: NoteContent) {
        bridge?.setSourceSummary(formalSourceSummary(content))
        ai?.formalCommitted(content)
        if (generateAfterSave) {
            generateAfterSave = false
            coordinator.onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Ai))
            generateAi()
        }
    }
    fun reviewAi() {
        ai?.openReview()
        coordinator.onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.AiReview))
    }
    fun applyAi(allowBarrier: Boolean = false) {
        viewModelScope.launch {
            val context = aiContext() ?: return@launch
            val result = ai?.prepareApply(context) ?: return@launch
            if (result is AiApplyResult.Blocked) { sourceError = result.message; return@launch }
            val transaction = (result as AiApplyResult.Ready).transaction
            val native = bridge ?: return@launch
            if (!native.finishInputAndAwait()) return@launch
            val session = native.session
            if (session.version != transaction.expectedDocumentVersion ||
                NoteContent.markdownFingerprint(session.source) != transaction.expectedSourceFingerprint ||
                markdownAiAssetsFingerprint(coordinator.currentAssets) != transaction.expectedAssetsFingerprint ||
                coordinator.formal?.markdownRevision != transaction.expectedFormalRevision ||
                coordinator.recovery.isNotEmpty() || coordinator.pendingSourceEdit != null || images?.needsResolution == true) {
                sourceError = "正文已变化，候选不能应用"; return@launch
            }
            native.setEditing(false)
            val mutation = withContext(Dispatchers.Default) { session.replaceSource(0, session.source.length,
                transaction.markdown, origin = EditOrigin.AI, expectedVersion = transaction.expectedDocumentVersion,
                allowHistoryBarrier = allowBarrier) }
            when (mutation) {
                is SessionResult.HistoryBarrierRequired -> aiBarrier = true
                is SessionResult.Rejected -> sourceError = "候选应用失败，候选仍保留"
                else -> {
                    ai?.applied(transaction.proposalId); aiBarrier = false
                    native.refresh(); native.finishInputAndAwait()
                    coordinator.onIntent(NoteEditorIntent.Edit)
                    coordinator.onIntent(NoteEditorIntent.ClosePanel)
                }
            }
            native.setEditing(state.value.mode == NoteEditorMode.Editing)
        }
    }

    fun configureImages(importer: NoteImageImporter) {
        if (images != null) { restorePickerIfNeeded(); return }
        val controller = ImageImportCoordinator(importer)
        images = controller
        restorePickerIfNeeded()
        viewModelScope.launch { controller.state.collect { state ->
            if (state is ImageImportState.ReadyToInsert) insertImportedImage(state)
            else when (state) {
                is ImageImportState.Copying -> startImagePresentation(state.request.requestId)
                is ImageImportState.Failed -> {
                    endImagePresentation(state.request.requestId, "import_failed")
                    coordinator.onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Import))
                }
                is ImageImportState.AwaitingPlacement -> {
                    endImagePresentation(state.request.requestId, "needs_placement")
                    coordinator.onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Import))
                }
                is ImageImportState.Cancelled -> state.request?.let { endImagePresentation(it.requestId, "cancelled") }
                else -> Unit
            }
        } }
    }

    val savedPickerUri: String? get() = savedState?.get<String>("note-picker-uri")
    private fun restorePickerIfNeeded() {
        if (pendingPicker != null || bridge == null || images == null) return
        val values = savedState?.get<Array<String>>("note-picker") ?: return
        if (values.size != 7 || values[5] != cardId.value || values[6] != cardVersion) return
        val session = bridge!!.session
        val exact = NoteContent.markdownFingerprint(session.source) == values[1]
        val anchor = ImageImportAnchor(session.sessionId, if (exact) session.version else session.version + 1,
            values[2].toIntOrNull()?.coerceIn(0, session.source.length) ?: 0,
            values[3].toIntOrNull()?.takeIf { it >= 0 }?.coerceIn(0, session.source.length))
        pendingPicker = ImageImportRequest(values[0], anchor, values[4])
        images?.restorePending(pendingPicker!!)
    }

    fun configureAssetReader(readAsset: (CardAsset) -> ByteArray?) {
        bridge?.resolveImage = { destination, requestedWidth ->
            val asset = coordinator.currentAssets.firstOrNull { it.relativePath == destination }
            val bytes = asset?.let(readAsset)
            if (asset == null || bytes == null || bytes.isEmpty() || KnowledgeCard.sha256(bytes) != asset.sha256) null else {
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth.toLong() * bounds.outHeight > 24_000_000) null
                else {
                    var sample = 1
                    while (bounds.outWidth / sample > requestedWidth.coerceAtLeast(1) * 2 ||
                        (bounds.outWidth.toLong() / sample) * (bounds.outHeight / sample) > 2_000_000) sample *= 2
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                        android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
                }
            }
        }
    }
    private fun rememberPanelPosition() {
        if (panelScrollY == null) panelScrollY = bridge?.view?.scrollY
        bridge?.view?.clearFocus()
    }
    private fun restorePanelPosition() {
        val y = panelScrollY ?: return
        panelScrollY = null
        bridge?.view?.let { host -> host.post { host.restorePanelViewport(y) } }
    }
    fun closeNode() { activeNode = null; restorePanelPosition() }
    fun consumeLink() { openLink = null }
    fun selectedLink(): String? {
        val native = bridge ?: return null
        val snapshot = native.session.captureSnapshot()
        return snapshot.projection.nodes.firstNotNullOfOrNull { block ->
            block.node.marks.firstOrNull { it.kind == InlineMark.LINK &&
                snapshot.selection.focus >= block.start + it.start && snapshot.selection.focus <= block.start + it.end }?.destination
        }
    }
    fun openSelectedLink() { selectedLink()?.let { openLink = it } }
    fun openSelectedNode() {
        // Moving from More to the node panel is one panel journey. Keep its
        // original viewport until the final panel closes, without an interim
        // restore followed by a new capture of TextView's focus scroll.
        rememberPanelPosition()
        activeNode = bridge?.nodeAtSelection()
        coordinator.onIntent(NoteEditorIntent.ClosePanel)
    }
    fun renameTitle(title: String) {
        val text = title.replace('\n', ' ').replace('\r', ' ').trim()
        if (text.isEmpty()) return
        viewModelScope.launch {
            if (!coordinator.enterEditing()) return@launch
            val native = bridge ?: return@launch
            if (!native.finishInputAndAwait()) return@launch
            val session = native.session
            val heading = session.projection.nodes.firstOrNull { it.node.headingLevel == 1 && !it.node.synthetic }?.node
            val frontMatter = session.projection.nodes.firstOrNull { it.node.kind == "front-matter" }?.node
            val at = heading?.start ?: frontMatter?.end ?: 0
            val eol = if (session.source.contains("\r\n")) "\r\n" else "\n"
            val needsLineBreak = heading == null && at > 0 && session.source[at - 1] != '\n'
            val replacement = (if (needsLineBreak) eol + eol else "") + "# $text" + if (heading == null) eol + eol else ""
            val result = withContext(Dispatchers.Default) { session.replaceSource(at, heading?.end ?: at, replacement, origin = EditOrigin.FORMAT) }
            if (result is SessionResult.Applied) {
                native.refresh(); native.finishInputAndAwait()
                coordinator.onIntent(NoteEditorIntent.Edit); coordinator.onIntent(NoteEditorIntent.ClosePanel)
            }
        }
    }
    fun nodeSource() { activeNode?.let { openSource(it.start, it.end) }; activeNode = null }
    fun deleteSelectedNode() {
        val node = activeNode ?: bridge?.nodeAtSelection() ?: return
        viewModelScope.launch {
            if (!coordinator.enterEditing()) return@launch
            val native = bridge ?: return@launch
            if (!native.finishInputAndAwait()) return@launch
            val result = withContext(Dispatchers.Default) { native.session.replaceSource(node.start, node.end, "", origin = EditOrigin.CUT) }
            if (result is SessionResult.Applied) {
                native.refresh(); native.finishInputAndAwait()
                coordinator.onIntent(NoteEditorIntent.Edit)
            }
            activeNode = null
        }
    }

    private fun importContext(): ImageImportContext {
        val session = checkNotNull(bridge).session
        return ImageImportContext(session.sessionId, session.version, session.source.length)
    }

    fun beginImagePick(replaceStart: Int? = null, replaceEnd: Int? = null, keepDock: Boolean = false,
        then: (ImageImportRequest) -> Boolean) {
        viewModelScope.launch {
            if (coordinator.recovery.isNotEmpty()) {
                coordinator.onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Recovery)); return@launch
            }
            val native = bridge ?: return@launch
            if (!native.finishInputAndAwait()) return@launch
            val controller = images ?: return@launch
            if (controller.needsResolution || imagePresentation != null || state.value.mode != NoteEditorMode.Editing ||
                (keepDock && state.value.panel != NoteEditorPanel.Insert)) return@launch
            val session = native.session
            val offset = replaceStart ?: native.sourceSelection().focus
            val request = controller.beginPick(ImageImportAnchor(session.sessionId, session.version, offset, replaceEnd))
            pendingPicker = request
            coordinator.flushDraft()
            savedState?.set("note-picker", arrayOf(request.requestId, NoteContent.markdownFingerprint(session.source),
                offset.toString(), (replaceEnd ?: -1).toString(), request.alt, cardId.value, cardVersion))
            if (!keepDock) {
                coordinator.onIntent(NoteEditorIntent.ClosePanel)
                native.hideIme()
            }
            if (!then(request)) {
                pendingPicker = null
                controller.cancel(request.requestId)
                savedState?.remove<Array<String>>("note-picker"); savedState?.remove<String>("note-picker-uri")
            }
        }
    }

    fun pickerResult(openStream: (() -> InputStream)?, uri: String? = null) {
        if (uri != null) savedState?.set("note-picker-uri", uri)
        if (openStream == null) { savedState?.remove<Array<String>>("note-picker"); savedState?.remove<String>("note-picker-uri") }
        restorePickerIfNeeded()
        val request = pendingPicker ?: return
        pendingPicker = null
        if (openStream != null) startImagePresentation(request.requestId)
        importJob = viewModelScope.launch { images?.pickerResult(request.requestId, openStream, ::importContext) }
    }

    fun existingImage(assetId: String, isStillSelecting: () -> Boolean) {
        beginImagePick(keepDock = true) { request ->
            if (!isStillSelecting()) return@beginImagePick false
            pendingPicker = null
            startImagePresentation(request.requestId, galleryAssetId = assetId)
            importJob = viewModelScope.launch { images?.selectExisting(request.requestId, assetId,
                coordinator.currentAssets, ::importContext) }
            true
        }
    }

    private suspend fun insertImportedImage(ready: ImageImportState.ReadyToInsert) {
        val requestId = ready.request.requestId
        val feedback = imagePresentation?.takeIf { it.requestId == requestId }
        feedback?.mark("asset_ready")
        val native = bridge ?: run { endImagePresentation(requestId, "editor_unavailable"); return }
        if (!native.finishInputAndAwait()) {
            images?.requirePlacement(ready.request.requestId)
            return
        }
        val session = native.session
        images?.contextChanged(importContext())
        if (images?.state?.value !is ImageImportState.ReadyToInsert) return
        // The overlay owns input without toggling native reading/editing modes,
        // which would synchronously rebuild the projection and reconfigure the IME.
        val beforeProjection = session.projection
        val anchor = ready.request.anchor
        // Images occupy a complete source node; boundary newlines share the same undo transaction.
        val source = session.source
        val separator = if ("\r\n" in source) "\r\n\r\n" else "\n\n"
        val prefix = if (anchor.sourceOffset > 0 && !source.regionMatches(anchor.sourceOffset - separator.length, separator, 0, separator.length)) separator else ""
        val end = anchor.replaceEnd ?: anchor.sourceOffset
        val suffix = if (end < source.length && !source.startsWith(separator, end)) separator else ""
        val markdown = prefix + "![${ready.request.alt.replace("]", "\\]")}](${ready.asset.relativePath})" + suffix
        val imageStart = anchor.sourceOffset + prefix.length
        // Cache metadata without publishing it as active. If a lifecycle/UI callback
        // publishes the committed session before this continuation, it can reconcile it.
        retainedAssets[ready.asset.assetId] = ready.asset
        val result = withContext(Dispatchers.Default) {
            session.replaceSource(anchor.sourceOffset, anchor.replaceEnd ?: anchor.sourceOffset, markdown,
                origin = EditOrigin.IMAGE, expectedVersion = anchor.documentVersion,
                assetDelta = AssetReferenceDelta(add = listOf(assetReference(ready.asset))),
                selectionAfterSourceOffset = if (anchor.replaceEnd == null) anchor.sourceOffset + markdown.length else null)
        }
        when (result) {
            is SessionResult.HistoryBarrierRequired, is SessionResult.Rejected -> {
                images?.requirePlacement(ready.request.requestId)
                sourceError = if (result is SessionResult.HistoryBarrierRequired) "图片插入超过撤销容量，请重新选择位置后处理"
                    else "图片落点已变化，请选择插入位置"
            }
            else -> {
                coordinator.setAssets((coordinator.currentAssets + ready.asset).distinctBy { it.assetId })
                // The next native publish sees an advanced document version. Mark
                // this request committed first, or it would be mistaken for a moved anchor.
                images?.markInserted(ready.request.requestId)
                savedState?.remove<Array<String>>("note-picker"); savedState?.remove<String>("note-picker-uri")
                feedback?.mark("source_committed")
                if (feedback != null && imagePresentation === feedback) {
                    native.watchInsertedImage(requestId, session.version, imageStart, ready.asset.relativePath,
                        onDrawn = { feedback.mark("bitmap_drawn") }, onResult = { rendered ->
                            if (imagePresentation === feedback) {
                                if (rendered) feedback.mark("bitmap_frame_submitted")
                                else imagePresentationNotice = "图片已插入，但暂时无法显示"
                                endImagePresentation(requestId, if (rendered) "ready" else "display_failed")
                            }
                        })
                }
                native.refreshImage(beforeProjection, result as? SessionResult.Applied)
                if (native.finishInputAndAwait()) feedback?.mark("native_applied")
                else {
                    imagePresentationNotice = "图片已插入，但暂时无法显示"
                    endImagePresentation(requestId, "native_apply_failed")
                }
                // Do not dismiss whatever Dock/layer the user has left open.
                if (state.value.panel == NoteEditorPanel.Import) coordinator.onIntent(NoteEditorIntent.ClosePanel)
                if (state.value.mode == NoteEditorMode.Editing) native.revealInsertedImage(imageStart)
            }
        }
    }

    fun placeImportedHere() {
        val waiting = images?.state?.value as? ImageImportState.AwaitingPlacement ?: return
        viewModelScope.launch {
            if (coordinator.recovery.isNotEmpty()) {
                coordinator.onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Recovery)); return@launch
            }
            val native = bridge ?: return@launch
            if (!native.finishInputAndAwait()) return@launch
            val session = native.session
            startImagePresentation(waiting.request.requestId)
            images?.placeAt(waiting.request.requestId,
                ImageImportAnchor(session.sessionId, session.version, native.sourceSelection().focus), session.source.length)
        }
    }
    fun retryImport() {
        val failed = images?.state?.value as? ImageImportState.Failed ?: return
        startImagePresentation(failed.request.requestId)
        importJob = viewModelScope.launch { images?.retry(::importContext) }
    }
    fun cancelImport() {
        imagePresentation?.let { endImagePresentation(it.requestId, "cancelled") }
        images?.cancel(); pendingPicker = null
        savedState?.remove<Array<String>>("note-picker"); savedState?.remove<String>("note-picker-uri")
        coordinator.onIntent(NoteEditorIntent.ClosePanel)
    }

    internal fun openDockPanel(panel: NoteEditorPanel): Boolean {
        val current = state.value
        if (current.mode != NoteEditorMode.Editing || (current.panel != NoteEditorPanel.None && !current.panel.isEditorDockPanel())) return false
        closeDockPanel()
        coordinator.onIntent(NoteEditorIntent.OpenPanel(panel))
        return true
    }

    internal fun closeDockPanel() {
        inlineFormatEpoch++
        inlineFormatBusy = false
        inlineFormatMessage = null
        if (inlineFormatBarrier != null) cancelBarrier()
        if (state.value.panel.isEditorDockPanel()) coordinator.onIntent(NoteEditorIntent.ClosePanel)
    }

    internal fun formatFromInlinePanel(command: DocumentFormatCommand) {
        if (inlineFormatBusy || barrierCommand != null || state.value.panel != NoteEditorPanel.Formatting) return
        val target = bridge?.session?.captureSnapshot() ?: return
        runInlineFormat(command, target, allowBarrier = false)
    }

    private fun runInlineFormat(command: DocumentFormatCommand, target: ImmutableDocumentSnapshot, allowBarrier: Boolean) {
        val native = bridge ?: return
        val epoch = inlineFormatEpoch
        if (state.value.panel != NoteEditorPanel.Formatting || state.value.mode != NoteEditorMode.Editing ||
            target.sessionId != native.session.sessionId) return
        inlineFormatBusy = true
        inlineFormatMessage = null
        viewModelScope.launch {
            try {
                val result = native.executeFormatPanelCommand(command, target, allowBarrier)
                if (epoch != inlineFormatEpoch || state.value.panel != NoteEditorPanel.Formatting) return@launch
                when (result) {
                    is SessionResult.HistoryBarrierRequired -> {
                        inlineFormatBarrier = command to target
                        barrierCommand = command
                    }
                    is SessionResult.Rejected -> inlineFormatMessage = when (result.reason) {
                        "stale-format-target" -> "选区已变化，请重新选择后再应用格式"
                        "unaccepted-input" -> "输入尚未同步，请先处理当前输入"
                        else -> "当前范围无法应用此格式，原文未修改"
                    }
                    else -> Unit
                }
            } finally {
                if (epoch == inlineFormatEpoch) inlineFormatBusy = false
            }
        }
    }

    fun format(command: DocumentFormatCommand, allowBarrier: Boolean = false) {
        viewModelScope.launch {
            if (!coordinator.enterEditing()) return@launch
            val isLink = command is DocumentFormatCommand.SetLink || command == DocumentFormatCommand.RemoveLink
            if (isLink) clearLinkCommandError()
            when (val result = bridge?.executeCommand(command, allowBarrier)) {
                is SessionResult.HistoryBarrierRequired -> barrierCommand = command
                is SessionResult.Rejected, null -> {
                    barrierCommand = null
                    if (isLink) linkCommandError = when (result?.reason) {
                        "unsafe-link" -> "请输入有效网址，原文未修改"
                        "invalid-link-label" -> "链接文字须为单行文字"
                        else -> "无法在当前选区应用链接，原文和输入仍保留"
                    } else sourceError = "当前范围无法应用此操作，原文仍保留"
                }
                else -> { barrierCommand = null; coordinator.onIntent(NoteEditorIntent.ClosePanel) }
            }
        }
    }

    fun clearLinkCommandError() { linkCommandError = null }

    fun cancelBarrier() { barrierCommand = null; inlineFormatBarrier = null; sourceBarrier = false; aiBarrier = false }
    fun acceptBarrier() {
        inlineFormatBarrier?.let { (command, target) ->
            cancelBarrier()
            runInlineFormat(command, target, allowBarrier = true)
            return
        }
        barrierCommand?.let { format(it, true) }
        if (sourceBarrier) applySource(true)
        if (aiBarrier) applyAi(true)
    }

    fun openSource(start: Int = 0, end: Int? = null) {
        viewModelScope.launch {
            if (coordinator.recovery.isNotEmpty()) { coordinator.enterEditing(); return@launch }
            val native = bridge ?: return@launch
            if (!native.finishInputAndAwait()) return@launch
            rememberPanelPosition()
            val snapshot = native.session.captureSnapshot()
            val pending = coordinator.pendingSourceEdit
            if (pending != null) {
                val validRange = pending.sourceStart >= 0 && pending.sourceEnd <= snapshot.source.length
                val original = if (validRange) snapshot.source.substring(pending.sourceStart, pending.sourceEnd) else ""
                sourceReadOnly = !validRange || NoteContent.markdownFingerprint(original) != pending.originalRangeFingerprint ||
                    NoteContent.markdownFingerprint(snapshot.source) != pending.baseContentFingerprint
                sourceScratch = NoteSourceScratch(pending.sourceStart, pending.sourceEnd, original, pending.text,
                    pending.baseContentFingerprint, snapshot.version)
                sourceError = if (sourceReadOnly) "源码暂存的基版已变化，仅可查看和复制" else null
                coordinator.onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Source))
                return@launch
            }
            val safeEnd = (end ?: snapshot.source.length).coerceIn(start, snapshot.source.length)
            val text = snapshot.source.substring(start, safeEnd)
            sourceScratch = NoteSourceScratch(start, safeEnd, text, text,
                NoteContent.markdownFingerprint(snapshot.source), snapshot.version)
            sourceError = null
            sourceReadOnly = false
            coordinator.onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Source))
            native.hideIme()
        }
    }

    fun sourceChanged(text: String) {
        if (sourceReadOnly) return
        if (!coordinator.enterEditing()) return
        val scratch = sourceScratch?.copy(text = text) ?: return
        sourceScratch = scratch
        coordinator.setPendingSourceEdit(if (scratch.changed) PendingNoteSourceEdit(scratch.start, scratch.end,
            NoteContent.markdownFingerprint(scratch.original), scratch.baseSourceFingerprint, text) else null)
    }

    fun applySource(allowBarrier: Boolean = false) {
        if (sourceReadOnly) return
        val scratch = sourceScratch ?: return
        viewModelScope.launch {
            if (!coordinator.enterEditing()) return@launch
            val native = bridge ?: return@launch
            if (!native.finishInputAndAwait()) return@launch
            val snapshot = native.session.captureSnapshot()
            if (snapshot.version != scratch.documentVersion || NoteContent.markdownFingerprint(snapshot.source) != scratch.baseSourceFingerprint) {
                sourceError = "正文已变化，此源码暂存仅可复制；请重新打开源码后应用"
                return@launch
            }
            when (withContext(Dispatchers.Default) { native.session.replaceSource(scratch.start, scratch.end, scratch.text,
                allowHistoryBarrier = allowBarrier) }) {
                is SessionResult.HistoryBarrierRequired -> sourceBarrier = true
                is SessionResult.Rejected -> sourceError = "源码无法应用，暂存内容仍保留"
                else -> {
                    coordinator.setPendingSourceEdit(null)
                    sourceScratch = null; sourceBarrier = false; sourceError = null
                    native.refresh()
                    native.finishInputAndAwait()
                    coordinator.onIntent(NoteEditorIntent.Edit)
                    coordinator.onIntent(NoteEditorIntent.ClosePanel)
                }
            }
        }
    }

    fun cancelSource(force: Boolean = false) {
        if (sourceScratch?.changed == true && !force) { confirmSourceDiscard = true; return }
        viewModelScope.launch {
            coordinator.setPendingSourceEdit(null)
            coordinator.flushDraft()
            if (state.value.error?.domain == NoteErrorDomain.Draft) {
                sourceScratch?.let { sourceChanged(it.text) }
                return@launch
            }
            sourceScratch = null; confirmSourceDiscard = false; sourceError = null
            bridge?.session?.captureSnapshot()?.let { publish(it, coordinator.formal?.structuredMetadata?.title ?: "笔记") }
            coordinator.onIntent(NoteEditorIntent.ClosePanel)
            restorePanelPosition()
        }
    }

    fun continueSource() { confirmSourceDiscard = false }

    fun flushBoundary() { viewModelScope.launch { coordinator.flushDraft() } }
    override fun onCleared() { coordinator.close(); ai?.close(); bridge?.dispose() }
}
