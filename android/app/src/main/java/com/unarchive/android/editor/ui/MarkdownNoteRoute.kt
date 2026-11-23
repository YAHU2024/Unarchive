package com.unarchive.android.editor.ui

import android.os.SystemClock
import android.view.View
import android.view.WindowInsets as NativeWindowInsets
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.AlertDialog
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.unarchive.android.card.*
import com.unarchive.android.editor.*
import com.unarchive.android.editor.native.NativeDocumentHost
import com.unarchive.android.editor.session.DocumentSelection
import com.unarchive.android.ui.components.UnarchiveTextButton
import com.unarchive.android.editor.clipboard.fromClipData
import com.unarchive.android.editor.assets.NoteImageImporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

@Composable
internal fun MarkdownNoteMigrationRoute(document: NoteDocument, repository: FileNoteContentRepository,
    documentRepository: NoteDocumentRepository, onBack: () -> Unit, onFormalCommitted: (NoteContent) -> Unit = {},
    onOpenExternal: (FormalOperationRequest) -> Unit = {}, imageImporter: NoteImageImporter? = null,
    aiRepository: MarkdownAiProposalRepository? = null, aiGenerator: MarkdownAiProposalGenerator? = null,
    isManagedAssetAvailable: (CardAsset) -> Boolean = { false }, readAsset: (CardAsset) -> ByteArray? = { null },
    openTrace: NoteOpenTrace? = null, openingTitle: String = document.title,
    deferInitialBody: () -> Boolean = { false }) {
    // The destination can remain composed briefly on exit even after the current trace is cleared.
    val entryTrace = remember { openTrace }
    var canLoad by remember { mutableStateOf(entryTrace == null) }
    LaunchedEffect(entryTrace) {
        if (entryTrace != null) {
            entryTrace.awaitFeedback()
            // Leave the submitted feedback frame alone before mounting the expensive body.
            withFrameNanos { }
            canLoad = entryTrace.preparationStarted()
        }
    }
    val migration = if (canLoad) viewModel<MarkdownEditorMigrationViewModel>(
        key = "markdown-note-migration-${document.cardId.value}-${document.generation.cardVersion}",
        factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T =
                MarkdownEditorMigrationViewModel(document, NoteContentSynchronizer(repository, documentRepository)) as T
        }) else null
    val state = migration?.uiState?.collectAsStateWithLifecycle()?.value ?: MarkdownEditorMigrationUiState.Loading
    LaunchedEffect(state, entryTrace) {
        when (state) {
            MarkdownEditorMigrationUiState.Ready -> entryTrace?.contentLoadStarted()
            is MarkdownEditorMigrationUiState.Failed -> entryTrace?.unavailable("migration_failed")
            is MarkdownEditorMigrationUiState.Conflict -> entryTrace?.unavailable("migration_conflict")
            else -> Unit
        }
    }
    MarkdownNoteRoute(document.cardId, document.generation.cardVersion, repository, onBack, onFormalCommitted,
        onOpenExternal, imageImporter, aiRepository, aiGenerator, isManagedAssetAvailable, readAsset,
        navOwnsCleanBack = true, openTrace = entryTrace, preparation = state, openingTitle = openingTitle,
        onMigrationEvent = { migration?.onEvent(it) }, deferInitialBody = deferInitialBody, applyPageInsets = true)
}

@Composable
private fun NotePreparationIssue(current: MarkdownEditorMigrationUiState, onEvent: (MarkdownEditorMigrationEvent) -> Unit,
                                 modifier: Modifier) {
    Column(modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
        Text(when (current) {
            is MarkdownEditorMigrationUiState.Conflict -> "原文与结构化笔记存在差异，请选择保留版本"
            else -> "迁移未完成，原笔记仍保留"
        })
        if (current is MarkdownEditorMigrationUiState.Conflict) {
            NoteContentMigrationChoice.entries.forEach { choice ->
                UnarchiveTextButton(onClick = { onEvent(MarkdownEditorMigrationEvent.Resolve(choice)) }) {
                    Text(if (choice == NoteContentMigrationChoice.KEEP_LEGACY_MARKDOWN) "保留原 Markdown" else "使用结构化笔记") }
            }
            androidx.compose.foundation.text.selection.SelectionContainer { Text(current.legacyMarkdown) }
        }
        if (current is MarkdownEditorMigrationUiState.Failed) {
            Text(current.message)
            current.legacyMarkdown?.let { androidx.compose.foundation.text.selection.SelectionContainer { Text(it) } }
            UnarchiveTextButton(onClick = { onEvent(MarkdownEditorMigrationEvent.Retry) }) { Text("重试") }
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun MarkdownNoteRoute(cardId: KnowledgeCardId, cardVersion: String, repository: FileNoteContentRepository,
    onBack: () -> Unit, onFormalCommitted: (NoteContent) -> Unit = {}, onOpenExternal: (FormalOperationRequest) -> Unit = {},
    imageImporter: NoteImageImporter? = null, aiRepository: MarkdownAiProposalRepository? = null,
    aiGenerator: MarkdownAiProposalGenerator? = null, isManagedAssetAvailable: (CardAsset) -> Boolean = { false },
    readAsset: (CardAsset) -> ByteArray? = { null }, navOwnsCleanBack: Boolean = false,
    openTrace: NoteOpenTrace? = null,
    preparation: MarkdownEditorMigrationUiState = MarkdownEditorMigrationUiState.Ready,
    openingTitle: String = "笔记", onMigrationEvent: (MarkdownEditorMigrationEvent) -> Unit = {},
    deferInitialBody: () -> Boolean = { false }, applyPageInsets: Boolean = false) {
    val vm = if (preparation == MarkdownEditorMigrationUiState.Ready) viewModel<MarkdownNoteViewModel>(key = "markdown-note-${cardId.value}-$cardVersion",
        factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T =
                MarkdownNoteViewModel(cardId, cardVersion, repository) as T
            @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
                MarkdownNoteViewModel(cardId, cardVersion, repository, runCatching { extras.createSavedStateHandle() }.getOrNull()) as T
        }) else null
    val loaded = vm?.state?.collectAsStateWithLifecycle()?.value
    val bridge = vm?.bridge
    // Repository/projection work progresses independently. Defer only the expensive
    // first Native layout while a right drag owns the page; never detach a live body.
    var bodyAdmitted by remember(bridge) { mutableStateOf(false) }
    val waitingToMount = !bodyAdmitted && loaded?.mode == NoteEditorMode.Reading && deferInitialBody()
    if (!bodyAdmitted && bridge != null && loaded?.mode == NoteEditorMode.Reading && !waitingToMount) {
        SideEffect { bodyAdmitted = true }
    }
    LaunchedEffect(loaded?.mode, openTrace) {
        if (loaded?.mode == NoteEditorMode.Reading) openTrace?.bodyPrepared()
        if (loaded?.mode == NoteEditorMode.LoadFailed) openTrace?.unavailable("load_failed")
    }
    val migrationIssue = preparation is MarkdownEditorMigrationUiState.Conflict || preparation is MarkdownEditorMigrationUiState.Failed
    val state = when {
        migrationIssue -> MarkdownNoteUiState(mode = NoteEditorMode.LoadFailed, title = openingTitle)
        loaded == null || loaded.mode == NoteEditorMode.Loading || waitingToMount -> MarkdownNoteUiState(title = openingTitle)
        loaded.mode == NoteEditorMode.LoadFailed -> loaded.copy(title = openingTitle)
        else -> loaded
    }
    val nativeState = bridge?.state?.collectAsStateWithLifecycle()?.value
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val windowInfo = LocalWindowInfo.current
    val imeHideRequests = bridge?.imeHideRequests?.collectAsState()
    val imeVisible = WindowInsets.isImeVisible
    val density = LocalDensity.current
    val ime = WindowInsets.ime
    val imeTarget = WindowInsets.imeAnimationTarget
    val latestImeVisible by rememberUpdatedState(imeVisible)
    val imeType = NativeWindowInsets.Type.ime()
    fun keyboardPresent(): Boolean {
        val root = bridge?.view?.rootWindowInsets
        return latestImeVisible || ime.getBottom(density) > 0 || root?.isVisible(imeType) == true ||
            (root?.getInsets(imeType)?.bottom ?: 0) > 0
    }
    val navigationBars = WindowInsets.navigationBars
    val cutout = WindowInsets.displayCutout
    fun imeBandPx(insets: WindowInsets): Int = (insets.getBottom(density) -
        maxOf(navigationBars.getBottom(density), cutout.getBottom(density))).coerceAtLeast(0)
    fun animatedImeBandPx(): Int = imeBandPx(ime)
    fun captureImeBandPx(): Int {
        val root = bridge?.view?.rootWindowInsets
        val native = (root?.getInsets(imeType)?.bottom ?: 0) -
            (root?.getInsets(NativeWindowInsets.Type.navigationBars() or NativeWindowInsets.Type.displayCutout())?.bottom ?: 0)
        return maxOf(animatedImeBandPx(), native, 0)
    }
    val configuration = LocalConfiguration.current
    // IME animation does not change the window configuration. Resize/rotation does, so do not
    // reuse a portrait/split-window keyboard size for a different viewport.
    var lastImeBandPx by remember(configuration.screenWidthDp, configuration.screenHeightDp, density.density) { mutableIntStateOf(0) }
    LaunchedEffect(bridge, configuration.screenWidthDp, configuration.screenHeightDp, density) {
        snapshotFlow { Triple(latestImeVisible, animatedImeBandPx(), imeBandPx(imeTarget)) }.collect { (visible, animated, target) ->
            if (visible && animated > 0 && animated == target && vm?.state?.value?.panel == NoteEditorPanel.None) lastImeBandPx = animated
        }
    }
    var dock by remember(bridge) { mutableStateOf<NoteDock>(NoteDock.Idle) }
    val dockScope = rememberCoroutineScope()
    val dockBand = remember(bridge) { MeasuredDockBand() }
    val bodyIme = dock as? NoteDock.BodyIme
    fun bodyImeSpacePx(): Int? = (dock as? NoteDock.BodyIme)?.placement?.uncoveredPx(
        animatedImeBandPx(), imeBandPx(imeTarget),
    )
    var skipDockPanelExit by remember(bridge) { mutableStateOf(false) }
    val dockState = dock
    val request = dockState as? NoteDock.Panel
    val restoring = dockState as? NoteDock.Restore
    val preview = dockState as? NoteDock.Preview
    val previewActive = preview?.active == true
    val currentPanel = state.panel.takeIf { request != null && it.isEditorDockPanel() }
    val bodyEditing by rememberUpdatedState(state.mode == NoteEditorMode.Editing && state.panel == NoteEditorPanel.None)
    fun editorOwnsIme(): Boolean = vm?.state?.value?.let {
        it.mode == NoteEditorMode.Editing && it.panel == NoteEditorPanel.None
    } == true && lifecycle.currentState == Lifecycle.State.RESUMED &&
        bridge?.view?.let { it.hasWindowFocus() && it.isFocused } == true
    fun canTrackImeDismissal() = dock == NoteDock.Idle || (dock as? NoteDock.BodyIme)?.showing == true
    val externalDismissal = remember(bridge) { ExternalImeDismissal(bridge?.imeHideRequests?.value ?: 0) }
    LaunchedEffect(bridge, vm, lifecycle, windowInfo, density) {
        if (bridge == null || imeHideRequests == null) return@LaunchedEffect
        snapshotFlow {
            ExternalImeDismissal.Sample(
                canTrack = canTrackImeDismissal() && bodyEditing && lifecycleState == Lifecycle.State.RESUMED && windowInfo.isWindowFocused,
                targetVisible = latestImeVisible,
                insetRemaining = ime.getBottom(density) > 0,
                appHideRequest = imeHideRequests.value,
            )
        }.collect { sample ->
            // Use live VM/focus and request ownership as well: Compose may still observe the old frame.
            if (externalDismissal.observe(sample.copy(
                    canTrack = sample.canTrack && canTrackImeDismissal() && editorOwnsIme(),
                    targetVisible = bridge.view?.rootWindowInsets?.isVisible(imeType) ?: sample.targetVisible,
                    appHideRequest = bridge.imeHideRequests.value,
                ))) dock = NoteDock.Preview(hideIme = false)
        }
    }
    fun endDock(restore: Boolean, forceKeyboard: Boolean = false) {
        val opened = dock as? NoteDock.Panel
        val anchorPx = opened?.anchorPx ?: (dock as? NoteDock.Restore)?.anchorPx ?: 0
        val leavingPanel = vm?.state?.value?.panel?.takeIf { it.isEditorDockPanel() }
        dock = if (restore && (forceKeyboard || anchorPx > 0)) NoteDock.Restore(anchorPx, leavingPanel) else NoteDock.Idle
        if (opened != null) {
            opened.openingJob?.cancel()
            vm?.closeDockPanel()
        }
    }
    fun yieldDockToBodyInput() {
        val current = dock
        if (current !is NoteDock.Panel && current !is NoteDock.Restore && !(current is NoteDock.Preview && !current.active)) return
        // The native tap owns the IME show; never queue a second, restoring show.
        bridge?.imeHideRequests?.value?.let(externalDismissal::takeBackFromDock)
        skipDockPanelExit = true
        val preserveBand = when (current) {
            is NoteDock.Panel -> dockBand.panelPx > 0 || current.anchorPx > 0
            is NoteDock.Restore -> current.anchorPx > 0
            else -> false
        }
        if (preserveBand) {
            // Keep the occupied band, not the outgoing panel. The native tap still owns the IME show.
            val start = dockBand.imePx + dockBand.panelPx
            dock = NoteDock.BodyIme(DockBodyImePlacement(start, dockBand.imePx))
            if (current is NoteDock.Panel) {
                current.openingJob?.cancel()
                vm?.closeDockPanel()
            }
        } else endDock(false)
    }
    fun toggleDockPanel(panel: NoteEditorPanel) {
        if (vm == null || bridge == null || vm.state.value.mode != NoteEditorMode.Editing || dock is NoteDock.Preview) return
        val opened = dock as? NoteDock.Panel
        if (opened?.target == panel) endDock(true)
        else if (opened != null || vm.state.value.panel == NoteEditorPanel.None) {
            val anchor = opened?.anchorPx ?: (dock as? NoteDock.Restore)?.anchorPx?.takeIf { it > 0 }
                ?: bodyImeSpacePx()?.let { it + animatedImeBandPx() } ?: captureImeBandPx()
            val measured = opened?.preferredHeightPx ?: anchor.takeIf { it > 0 } ?: lastImeBandPx
            val opening = NoteDock.Panel(panel, anchor, keyboardPresent(), animatedImeBandPx(), measured)
            opened?.openingJob?.cancel()
            skipDockPanelExit = false
            dock = opening
            // The click can submit feedback and start the input barrier immediately;
            // neither the controller request nor the barrier needs a Compose frame.
            opening.openingJob = dockScope.launch(Dispatchers.Main.immediate) {
                if (!bridge.finishInputAndAwait() || dock !== opening || vm.state.value.mode != NoteEditorMode.Editing) {
                    if (dock === opening) endDock(false)
                    return@launch
                }
                if (!vm.openDockPanel(panel)) { endDock(false); return@launch }
                opening.opened = true
                if (!keyboardPresent()) return@launch
                val host = bridge.view
                opening.trace.hideRequested()
                bridge.hideIme(useInsetsController = true)
                if (host?.awaitNativeFrames { !keyboardPresent() } != true && dock === opening) {
                    host?.let { Toast.makeText(it.context, "键盘尚未收起，请再试一次", Toast.LENGTH_SHORT).show() }
                    endDock(false)
                }
            }
        }
    }
    LaunchedEffect(request) {
        if (request == null) return@LaunchedEffect
        // Also catch shows not initiated by a body tap (e.g. a system/editor action).
        // The original keyboard remaining visible during a pending hide is not a new show.
        snapshotFlow { latestImeVisible to animatedImeBandPx() }.collect { (visible, band) ->
            if (dock === request) {
                if (band < request.initialImeBandPx) request.trace.imeInsetDecreased()
                if (request.imeHandoff.returningToInput(visible, band)) yieldDockToBodyInput()
            }
        }
    }
    LaunchedEffect(state.mode, state.panel, request, request?.opened) {
        val live = vm?.state?.value
        // StateFlow collection can still hold the previous panel for one composition.
        if (request != null && dock === request && (live?.mode != NoteEditorMode.Editing ||
                (request.opened && live.panel != request.target))) endDock(false)
    }
    LaunchedEffect(bodyIme, bridge) {
        if (bodyIme == null || bridge == null) return@LaunchedEffect
        bridge.view?.awaitNativeFrames {
            val animated = animatedImeBandPx()
            val target = imeBandPx(imeTarget)
            val visible = bridge.view?.rootWindowInsets?.isVisible(imeType) == true
            if (visible && target > 0 && (animated > bodyIme.placement.startImePx || animated == target)) bodyIme.showing = true
            visible && target > 0 && animated == target
        }
        if (dock === bodyIme) dock = NoteDock.Idle
    }
    LaunchedEffect(restoring, bridge) {
        if (restoring == null || bridge == null) return@LaunchedEffect
        withFrameNanos { }
        val previewSelection = restoring.caret?.takeIf { it.version == bridge.session.version }?.selection
        bridge.showIme(previewSelection) { dock === restoring && vm.state.value.let {
            it.mode == NoteEditorMode.Editing && it.panel == NoteEditorPanel.None
        } }
        bridge.view?.awaitNativeFrames {
            if (restoring.anchorPx > 0) animatedImeBandPx() >= restoring.anchorPx - 1 else keyboardPresent()
        }
        if (dock === restoring) {
            externalDismissal.takeBackFromDock(bridge.imeHideRequests.value)
            dock = NoteDock.Idle
        }
    }
    LaunchedEffect(preview, bridge) {
        if (preview == null || bridge == null || preview.placeAtTap) return@LaunchedEffect
        if (!bridge.finishInputAndAwait() || dock !== preview || vm.state.value.let {
                it.mode != NoteEditorMode.Editing || it.panel != NoteEditorPanel.None
            } || (!preview.hideIme && (!editorOwnsIme() || keyboardPresent()))) {
            if (dock === preview) endDock(false)
            return@LaunchedEffect
        }
        preview.caret = PreviewCaret(bridge.session.version, bridge.session.selection)
        preview.active = true
        if (preview.hideIme) {
            val host = bridge.view
            bridge.hideIme(useInsetsController = true)
            if (host?.awaitNativeFrames { !keyboardPresent() } != true && dock === preview) endDock(false)
        }
    }
    fun dispatch(intent: NoteEditorIntent) {
        if (intent == NoteEditorIntent.Edit && vm?.state?.value?.mode == NoteEditorMode.Reading) {
            vm.onIntent(intent)
            if (vm.state.value.mode == NoteEditorMode.Editing && vm.state.value.panel == NoteEditorPanel.None) {
                dock = NoteDock.Preview(hideIme = false, placeAtTap = true)
            }
            return
        }
        if (intent is NoteEditorIntent.OpenPanel && intent.panel.isEditorDockPanel() && state.mode == NoteEditorMode.Editing) {
            toggleDockPanel(intent.panel)
            return
        }
        if (intent == NoteEditorIntent.ClosePanel && dock is NoteDock.Panel) {
            endDock(true)
            return
        }
        if (intent is NoteEditorIntent.OpenPanel || intent == NoteEditorIntent.Done || intent == NoteEditorIntent.RequestLeave) endDock(false)
        if (intent == NoteEditorIntent.RequestLeave && (vm == null || state.mode == NoteEditorMode.Loading)) {
            openTrace?.cancel()
            onBack()
        } else vm?.onIntent(intent)
    }
    val latestBack by rememberUpdatedState(onBack)
    val clipboard = LocalClipboardManager.current
    val copyInput: () -> Unit = {
        bridge?.view?.let { host ->
            val editable = host.text
            val builder = StringBuilder(host.documentText())
            editable.getSpans(0, host.documentLength, com.unarchive.android.editor.native.NativeDocumentSpans.OwnedAtomic::class.java)
                .sortedByDescending { editable.getSpanStart(it) }.forEach { span ->
                    val from = editable.getSpanStart(span); val end = editable.getSpanEnd(span)
                    if (from >= 0 && end <= builder.length) builder.replace(from, end, span.node.text)
                }
            clipboard.setText(AnnotatedString(builder.toString().replace("\uFFFC", "")))
        }
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        (dock as? NoteDock.Panel)?.pickerInFlight = false
        vm?.pickerResult(uri?.let { selected -> {
            // The importer opens this supplier on its IO dispatcher.
            val resolver = context.contentResolver
            runCatching { resolver.takePersistableUriPermission(selected, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            checkNotNull(resolver.openInputStream(selected))
        } }, uri?.toString())
    }
    val imageState = vm?.images?.state?.collectAsStateWithLifecycle()?.value
    val imagePresentation = vm?.imagePresentation
    val pageInsets = if (applyPageInsets) Modifier.windowInsetsPadding(WindowInsets.safeDrawing).imePadding() else Modifier
    // Give the transparent system bars a theme-matched base, independent of the window's default color.
    val pageBackdrop = if (applyPageInsets) Modifier.background(MaterialTheme.colorScheme.surface) else Modifier
    Box(Modifier.fillMaxSize().then(pageBackdrop).onPreviewKeyEvent { imagePresentation != null }) {
    MarkdownNoteScreen(if (nativeState?.error != null) state.copy(error = NoteEditorError(NoteErrorDomain.Input, nativeState.error!!)) else state,
        onIntent = ::dispatch,
        readingToolsExpanded = nativeState?.readingToolsChange?.expanded ?: true,
        readingToolsChange = nativeState?.readingToolsChange,
        onExpandReadingTools = { bridge?.changeReadingTools(ReadingToolsTrigger.ArrowTap) },
        onCollapseReadingTools = { bridge?.changeReadingTools(ReadingToolsTrigger.TabRight) },
        imeVisible = imeVisible || captureImeBandPx() > 0, onToggleIme = {
            if (dock is NoteDock.Panel) endDock(true, forceKeyboard = true)
            else if (dock !is NoteDock.Preview && (dock !is NoteDock.BodyIme || keyboardPresent())) {
                dock = if (keyboardPresent()) NoteDock.Preview() else NoteDock.Restore(0, null)
            }
        },
        dockPanel = currentPanel ?: restoring?.previousPanel,
        dockRequestedPanel = request?.target,
        dockAnchorPx = request?.anchorPx ?: restoring?.anchorPx ?: 0,
        dockPreferredHeightPx = request?.preferredHeightPx ?: 0,
        dockImeDisplacementPx = ::animatedImeBandPx,
        skipDockPanelExit = skipDockPanelExit,
        bodyImeSpacePx = ::bodyImeSpacePx,
        onDockBandMeasured = { imePx, panelPx -> dockBand.imePx = imePx; dockBand.panelPx = panelPx },
        onDockFeedbackDraw = request?.trace?.let { it::feedbackDrawn },
        dockHidden = previewActive,
        dockContent = { panel, maxHeight ->
            if (vm != null) when (panel) {
                NoteEditorPanel.Formatting -> NoteFormatPanel(vm.formatState, vm.inlineFormatMessage, maxHeight) {
                    if ((dock as? NoteDock.Panel)?.target == panel) vm.formatFromInlinePanel(it)
                }
                NoteEditorPanel.More, NoteEditorPanel.Insert -> {
                    fun act(action: () -> Unit) {
                        if ((dock as? NoteDock.Panel)?.target != panel || vm.state.value.panel != panel) return
                        endDock(false)
                        action()
                    }
                    val onPanelIntent: (NoteEditorIntent) -> Unit = { intent ->
                        if ((dock as? NoteDock.Panel)?.target == panel && vm.state.value.panel == panel) dispatch(intent)
                    }
                    val onFormat: (com.unarchive.android.editor.session.DocumentFormatCommand) -> Unit = { command ->
                        if (command == com.unarchive.android.editor.session.DocumentFormatCommand.InsertDivider &&
                            (dock as? NoteDock.Panel)?.target == panel && vm.state.value.panel == panel) {
                            endDock(true)
                            vm.format(command)
                        } else act { vm.format(command) }
                    }
                    if (panel == NoteEditorPanel.More) NoteMoreDock(maxHeight, vm.coordinator.recovery.isNotEmpty(),
                        vm.selectedLink() != null, vm.ai?.state?.collectAsStateWithLifecycle()?.value?.shortStatus,
                        onPanelIntent, onPastePlain = { act { bridge?.pasteFromClipboard(true) } },
                        onOpenLink = { act(vm::openSelectedLink) })
                    else {
                        val insertRequest = (dock as? NoteDock.Panel)?.takeIf { it.target == NoteEditorPanel.Insert }
                        val images = if (vm.images == null) emptyList() else vm.coordinator.currentAssets.filter {
                            it.mimeType == "image/png" || it.mimeType == "image/jpeg"
                        }
                        val showGallery = insertRequest?.gallery == true && images.isNotEmpty()
                        LaunchedEffect(insertRequest, images.isEmpty()) {
                            if (insertRequest != null && images.isEmpty()) insertRequest.gallery = false
                        }
                        fun onInsertPrimary(action: () -> Unit) {
                            if (insertRequest != null && dock === insertRequest && !insertRequest.gallery &&
                                vm.state.value.panel == NoteEditorPanel.Insert) action()
                        }
                        NoteImageDockTransition(showGallery) { gallery, target ->
                            if (gallery) NoteExistingImageDock(maxHeight, images, readAsset, enabled = target,
                                pendingAssetId = imagePresentation?.galleryAssetId,
                                onBack = { if (insertRequest != null && dock === insertRequest) insertRequest.gallery = false },
                                onSelect = { id ->
                                    if (insertRequest != null && dock === insertRequest && insertRequest.gallery)
                                        vm.existingImage(id) { dock === insertRequest && insertRequest.gallery }
                                })
                            else NoteInsertDock(maxHeight, images, if (vm.images != null) ({ onInsertPrimary {
                                vm.beginImagePick(keepDock = true) {
                                    val activeInsert = insertRequest ?: return@beginImagePick false
                                    if (dock !== activeInsert || activeInsert.gallery) return@beginImagePick false
                                    activeInsert.pickerInFlight = true
                                    launchNotePhotoPicker(picker).also { if (!it) activeInsert.pickerInFlight = false }
                                }
                            } }) else null, onOpenGallery = {
                                onInsertPrimary {
                                    if (insertRequest != null && images.isNotEmpty()) {
                                        insertRequest.visitedGallery = true
                                        insertRequest.gallery = true
                                    }
                                }
                            }, { intent -> onInsertPrimary { onPanelIntent(intent) } },
                                { command -> onInsertPrimary { onFormat(command) } }, vm.formatState, enabled = target,
                                restoreGalleryFocus = insertRequest?.visitedGallery == true)
                        }
                    }
                }
                else -> Unit
            }
        },
        onToggleFormat = { toggleDockPanel(NoteEditorPanel.Formatting) },
        onFormat = { command ->
            if (currentPanel == NoteEditorPanel.Formatting) vm?.formatFromInlinePanel(command)
            else if (dock !is NoteDock.Preview) {
                if (dock is NoteDock.Panel) endDock(false)
                vm?.format(command)
            }
        },
        onCopyVisibleInput = copyInput,
        formatState = vm?.formatState,
        loadFailureContent = if (migrationIssue) {
            { modifier -> NotePreparationIssue(preparation, onMigrationEvent, modifier) }
        } else null,
        modifier = pageInsets.then(if (imagePresentation != null) Modifier.semantics { hideFromAccessibility() } else Modifier)) { modifier ->
        if (bridge != null) NativeDocumentHost(bridge, state.mode == NoteEditorMode.Editing && state.panel != NoteEditorPanel.Source, modifier,
            textColor = MaterialTheme.colorScheme.onSurface, backgroundColor = MaterialTheme.colorScheme.surface,
            quoteColor = MaterialTheme.colorScheme.onSurfaceVariant, linkColor = MaterialTheme.colorScheme.primary,
            onDocumentDraw = openTrace?.let { it::documentDrawn },
            onEditingBodyTap = ::yieldDockToBodyInput,
            onResumePreview = if (previewActive) ({ clickedOffset ->
                if (dock === preview) {
                    val caret = if (preview.placeAtTap) PreviewCaret(bridge.session.version,
                        DocumentSelection(clickedOffset ?: bridge.session.selection.focus)) else preview.caret
                    dock = NoteDock.Restore(0, null, caret)
                }
            }) else null, hideFromAccessibility = imagePresentation != null)
    }
    NoteImageInsertOverlay(imagePresentation)
    }
    if (vm == null) return
    val presentationNotice = vm.imagePresentationNotice
    LaunchedEffect(presentationNotice) {
        if (presentationNotice != null) {
            Toast.makeText(context, presentationNotice, Toast.LENGTH_SHORT).show()
            vm.clearImagePresentationNotice()
        }
    }

    val latestCommitted by rememberUpdatedState(onFormalCommitted)
    val latestExternal by rememberUpdatedState(onOpenExternal)
    LaunchedEffect(vm, imageImporter, bridge) {
        imageImporter?.let(vm::configureImages)
        vm.savedPickerUri?.let { savedUri ->
            vm.pickerResult({ checkNotNull(context.contentResolver.openInputStream(android.net.Uri.parse(savedUri))) })
        }
    }
    LaunchedEffect(vm, bridge) { vm.configureAssetReader(readAsset) }
    LaunchedEffect(vm, bridge, aiRepository, state.formalRevision) {
        aiRepository?.let { vm.configureAi(it, aiGenerator, isManagedAssetAvailable) }
    }
    val aiState = vm.ai?.state?.collectAsStateWithLifecycle()?.value
    LaunchedEffect(vm.openLink) {
        val destination = vm.openLink ?: return@LaunchedEffect
        try {
            if (destination.startsWith("#")) {
                bridge?.session?.captureSnapshot()?.let { snapshot ->
                    val title = destination.removePrefix("#").replace('-', ' ')
                    snapshot.projection.nodes.firstOrNull { it.node.text.equals(title, true) }?.let { bridge?.revealSourceOffset(it.node.start) }
                }
            } else if (NoteLinkPolicy.isAllowed(destination)) {
                context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(destination)))
            }
        } catch (_: android.content.ActivityNotFoundException) { android.widget.Toast.makeText(context, "没有可打开此链接的应用", android.widget.Toast.LENGTH_SHORT).show() }
        finally { vm.consumeLink() }
    }
    LaunchedEffect(state.mode, bridge) {
        if (state.mode == NoteEditorMode.Editing && dock == NoteDock.Idle) bridge?.showIme {
            dock == NoteDock.Idle && vm.state.value.mode == NoteEditorMode.Editing && vm.state.value.panel == NoteEditorPanel.None
        }
    }
    LaunchedEffect(vm) {
        vm.effects.collect { effect -> when (effect) {
            NoteEditorEffect.Leave -> latestBack()
            is NoteEditorEffect.FormalCommitted -> { vm.formalCommitted(effect.content); latestCommitted(effect.content) }
            is NoteEditorEffect.CopyText -> clipboard.setText(AnnotatedString(effect.text))
            is NoteEditorEffect.OpenExternal -> latestExternal(effect.request)
        } }
    }
    DisposableEffect(vm, lifecycle, externalDismissal) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_PAUSE) {
                externalDismissal.disarm()
                if ((dock as? NoteDock.Panel)?.pickerInFlight != true) endDock(false)
                vm.flushBoundary()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); vm.closeDockPanel(); vm.flushBoundary() }
    }
    // The outer NavHost must receive both progress and completion for a clean
    // reading page. Local IME, selection and unsaved edits retain first refusal.
    val localBack = imeVisible || state.panel != NoteEditorPanel.None || (state.mode != NoteEditorMode.Reading && state.mode != NoteEditorMode.Loading) ||
        state.dirty || nativeState?.selecting == true
    BackHandler(enabled = imagePresentation != null || !navOwnsCleanBack || localBack) {
        when {
            imagePresentation != null -> Unit
            (dock as? NoteDock.Panel)?.gallery == true -> (dock as? NoteDock.Panel)?.gallery = false
            dock is NoteDock.Panel -> endDock(true)
            (dock as? NoteDock.Preview)?.let { !it.active || keyboardPresent() } == true -> Unit
            keyboardPresent() && editorOwnsIme() -> dock = NoteDock.Preview()
            dock is NoteDock.Restore || dock is NoteDock.BodyIme -> { endDock(false); bridge?.hideIme() }
            keyboardPresent() -> bridge?.hideIme()
            state.mode == NoteEditorMode.Loading -> { openTrace?.cancel(); latestBack() }
            state.panel != NoteEditorPanel.None -> vm.onIntent(NoteEditorIntent.ClosePanel)
            state.mode == NoteEditorMode.Reading && nativeState?.selecting == true -> bridge?.clearReadingSelection()
            else -> vm.onIntent(NoteEditorIntent.RequestLeave)
        }
    }
    val headings = vm.outline.map { "  ".repeat((it.level - 1).coerceAtLeast(0)) + it.title to it.sourceOffset }
    NoteEditorPanels(state, vm.coordinator.formal, vm.coordinator.recovery, headings,
        onReveal = vm::revealSourceOffset, onIntent = { if (it == NoteEditorIntent.Edit) dispatch(it) else vm.onIntent(it) },
        onFormat = { vm.format(it) },
        importState = imageState, onPlaceImport = vm::placeImportedHere, onRetryImport = vm::retryImport, onCancelImport = vm::cancelImport,
        aiStatus = aiState?.shortStatus, onSelectedNode = vm::openSelectedNode,
        selectedLink = if (state.panel == NoteEditorPanel.More || state.panel == NoteEditorPanel.Link) vm.selectedLink() else null,
        onOpenLink = { vm.openSelectedLink(); vm.onIntent(NoteEditorIntent.ClosePanel) },
        linkCommandError = vm.linkCommandError, onLinkInputChange = vm::clearLinkCommandError, onCopyVisibleInput = copyInput)
    if (state.panel == NoteEditorPanel.Ai) AlertDialog(onDismissRequest = { vm.onIntent(NoteEditorIntent.ClosePanel) },
        title = { Text("AI 整理") }, text = { Column {
            Text(aiState?.shortStatus ?: "根据最后正式保存的正文生成候选")
            aiState?.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (aiState?.proposal != null) UnarchiveTextButton(onClick = vm::reviewAi) { Text("查看候选") }
            UnarchiveTextButton(onClick = vm::generateAi,
                enabled = vm.ai != null && aiState?.activity != com.unarchive.android.editor.ai.AiProposalActivity.RUNNING) { Text("生成候选") }
        } }, confirmButton = { UnarchiveTextButton(onClick = { vm.onIntent(NoteEditorIntent.ClosePanel) }) { Text("关闭") } })
    if (state.panel == NoteEditorPanel.AiReview && aiState != null) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { vm.onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Ai)) },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
            AiReviewScreen(aiState, onBack = { vm.onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Ai)) },
                onApply = { vm.applyAi() }, onReject = { vm.ai?.reject() }, onRegenerate = {
                    vm.onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Ai)); vm.generateAi()
                })
        }
    }
    if (vm.aiSavePrompt) AlertDialog(onDismissRequest = vm::continueAiEditing,
        title = { Text("保存后生成候选？") }, text = { Text("AI 整理使用正式保存的正文。") },
        confirmButton = { UnarchiveTextButton(onClick = vm::saveAndGenerateAi) { Text("保存并生成") } },
        dismissButton = { UnarchiveTextButton(onClick = vm::continueAiEditing) { Text("继续编辑") } })
    vm.activeNode?.let { node -> NoteNodePanel(node, state.mode == NoteEditorMode.Editing,
        vm::closeNode, vm::nodeSource, vm::deleteSelectedNode,
        onReplace = if (node.atomic?.kind == "image" && vm.images != null) { {
            vm.closeNode(); vm.beginImagePick(node.start, node.end) { launchNotePhotoPicker(picker) }
        } } else null,
        onCopy = { clipboard.setText(AnnotatedString(bridge?.session?.source?.substring(node.start, node.end).orEmpty())) },
        resolveImage = bridge?.resolveImage) }
    if (state.panel == NoteEditorPanel.Find) AlertDialog(onDismissRequest = { vm.onIntent(NoteEditorIntent.ClosePanel) },
        title = { Text("查找") }, text = { Column {
            androidx.compose.material3.OutlinedTextField(vm.findQuery, vm::find, label = { Text("在正文中查找") }, singleLine = true)
            Text(if (vm.finding) "正在查找…" else if (vm.findHits.isEmpty()) "无结果" else "${vm.findPosition + 1} / ${vm.findHits.size}")
            androidx.compose.foundation.layout.Row {
                UnarchiveTextButton(onClick = { vm.nextFind(-1) }, enabled = vm.findHits.isNotEmpty()) { Text("上一个") }
                UnarchiveTextButton(onClick = { vm.nextFind(1) }, enabled = vm.findHits.isNotEmpty()) { Text("下一个") }
            }
        } }, confirmButton = { UnarchiveTextButton(onClick = { vm.onIntent(NoteEditorIntent.ClosePanel) }) { Text("关闭") } })
    if (state.panel == NoteEditorPanel.Title) {
        var title by remember { mutableStateOf(state.title) }
        AlertDialog(onDismissRequest = { vm.onIntent(NoteEditorIntent.ClosePanel) }, title = { Text("修改标题") },
            text = { androidx.compose.material3.OutlinedTextField(title, { title = it }, singleLine = true, label = { Text("标题") }) },
            confirmButton = { UnarchiveTextButton(onClick = { vm.renameTitle(title) }, enabled = title.isNotBlank()) { Text("应用到草稿") } },
            dismissButton = { UnarchiveTextButton(onClick = { vm.onIntent(NoteEditorIntent.ClosePanel) }) { Text("取消") } })
    }
    (state.panel as? NoteEditorPanel.RecoveryReview)?.let { panel ->
        vm.coordinator.recovery.getOrNull(panel.index)?.let { candidate ->
            val text = candidate.draft?.let { draft -> draft.markdown +
                draft.pendingSourceEdit?.let { "\n\n—— 未应用的源码暂存 ——\n${it.text}" }.orEmpty() } ?: candidate.rawRecovery
            NoteRecoveryReview(text,
                onBack = { vm.onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Recovery)) },
                onCopy = { clipboard.setText(AnnotatedString(text)) })
        }
    }
    if (state.panel == NoteEditorPanel.Source) vm.sourceScratch?.let { scratch ->
        NoteSourcePanel(scratch, vm::sourceChanged, { vm.applySource() }, { vm.cancelSource() },
            { clipboard.setText(AnnotatedString(scratch.text)) }, vm.sourceReadOnly, vm.sourceError)
    }
    if (vm.confirmSourceDiscard) AlertDialog(onDismissRequest = vm::continueSource, title = { Text("放弃源码面板修改？") },
        text = { Text("未应用的源码修改尚未加入正文。") },
        confirmButton = { UnarchiveTextButton(onClick = { vm.cancelSource(true) }) { Text("放弃面板修改") } },
        dismissButton = { UnarchiveTextButton(onClick = vm::continueSource) { Text("继续编辑") } })
    if (vm.barrierCommand != null || vm.sourceBarrier || vm.aiBarrier) AlertDialog(onDismissRequest = vm::cancelBarrier,
        title = { Text("本次修改超过撤销容量") }, text = { Text("继续将清空此前的撤销记录。") },
        confirmButton = { UnarchiveTextButton(onClick = vm::acceptBarrier) { Text("继续并清空历史") } },
        dismissButton = { UnarchiveTextButton(onClick = vm::cancelBarrier) { Text("取消") } })
    if (state.panel != NoteEditorPanel.Source) vm.sourceError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

private fun launchNotePhotoPicker(picker: androidx.activity.result.ActivityResultLauncher<PickVisualMediaRequest>): Boolean =
    try {
        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        true
    } catch (_: android.content.ActivityNotFoundException) { false }

private sealed interface NoteDock {
    data object Idle : NoteDock
    class Panel(val target: NoteEditorPanel, val anchorPx: Int, imePresent: Boolean, val initialImeBandPx: Int,
        val preferredHeightPx: Int) : NoteDock {
        val imeHandoff = DockImeHandoff(imePresent, initialImeBandPx)
        val trace = NoteInteractionDiagnostics.beginDockPanel(target)
        var opened by mutableStateOf(false)
        var gallery by mutableStateOf(false)
        var visitedGallery = false
        var pickerInFlight = false
        var openingJob: Job? = null
    }
    class BodyIme(val placement: DockBodyImePlacement) : NoteDock {
        var showing by mutableStateOf(false)
    }
    class Restore(val anchorPx: Int, val previousPanel: NoteEditorPanel?, val caret: PreviewCaret? = null) : NoteDock
    class Preview(val hideIme: Boolean = true, val placeAtTap: Boolean = false) : NoteDock {
        var active by mutableStateOf(placeAtTap)
        var caret: PreviewCaret? = null
    }
}

/** Last measured bottom band, read on the main thread before a native body tap releases the dock. */
private class MeasuredDockBand(var imePx: Int = 0, var panelPx: Int = 0)

private data class PreviewCaret(val version: Long, val selection: DocumentSelection)

/** Observe the same (native) frame clock as the IME, not Compose's animation/test clock. */
private suspend fun View.awaitNativeFrames(settled: () -> Boolean): Boolean {
    val deadline = SystemClock.uptimeMillis() + 2_000
    var stableFrames = 0
    while (isAttachedToWindow && SystemClock.uptimeMillis() < deadline) {
        suspendCancellableCoroutine<Unit> { wait ->
            val frame = Runnable { wait.resume(Unit) }
            postOnAnimation(frame)
            wait.invokeOnCancellation { removeCallbacks(frame) }
        }
        stableFrames = if (settled()) stableFrames + 1 else 0
        if (stableFrames == 2) return true
    }
    return false
}
