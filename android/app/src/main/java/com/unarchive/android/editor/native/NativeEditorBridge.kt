package com.unarchive.android.editor.native

import android.content.Context
import android.content.ClipboardManager
import android.os.Trace
import android.text.Selection
import android.view.WindowInsets
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import com.unarchive.android.editor.NoteInteractionDiagnostics
import com.unarchive.android.editor.NoteHeadingInput
import com.unarchive.android.editor.ReadingToolsChange
import com.unarchive.android.editor.ReadingToolsTrigger
import com.unarchive.android.editor.session.DocumentProjection
import com.unarchive.android.editor.session.DocumentSelection
import com.unarchive.android.editor.session.DocumentTaskTarget
import com.unarchive.android.editor.session.DocumentSession
import com.unarchive.android.editor.session.HeadingSection
import com.unarchive.android.editor.session.ImmutableDocumentSnapshot
import com.unarchive.android.editor.session.SessionResult
import com.unarchive.android.editor.session.DocumentFormatCommand
import com.unarchive.android.editor.session.DocumentFormatCommands
import com.unarchive.android.editor.session.EditOrigin
import com.unarchive.android.editor.session.DocumentNode
import com.unarchive.android.editor.clipboard.ClipboardNormalizer
import com.unarchive.android.editor.clipboard.ClipboardPayload
import com.unarchive.android.editor.clipboard.fromClipData
import com.unarchive.android.editor.clipboard.toClipData
import com.unarchive.android.editor.clipboard.validatedInternalFragment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class NativeBridgeState(
    val acceptedVersion: Long = 0, val bufferGeneration: Long = 0,
    val dirtyBuffer: Boolean = false, val pending: Boolean = false,
    val error: String? = null, val scrolling: Boolean = false, val selecting: Boolean = false,
    val canUndo: Boolean = false, val canRedo: Boolean = false,
    val selectionAnchor: Int = 0, val selectionFocus: Int = 0,
    val touchActive: Boolean = false,
    val readingToolsChange: ReadingToolsChange? = null,
    val formatGeneration: Long = 0,
)

/** Main-thread native protocol, one ordered worker, small deltas and explicit barriers. */
class NativeEditorBridge(val session: DocumentSession, private val scope: CoroutineScope) {
    private val mutableState = MutableStateFlow(NativeBridgeState(acceptedVersion = session.version))
    internal val state: StateFlow<NativeBridgeState> = mutableState
    private val mutableImeHideRequests = MutableStateFlow(0L)
    internal val imeHideRequests: StateFlow<Long> = mutableImeHideRequests
    var onAccepted: ((ImmutableDocumentSnapshot) -> Unit)? = null
    var onDraw: ((version: Long, generation: Long) -> Unit)? = null
    var onLink: ((String) -> Unit)? = null
    var onHistoryBarrier: ((DocumentFormatCommand) -> Unit)? = null
    var onNodeAction: ((DocumentNode) -> Unit)? = null
    var resolveImage: (suspend (destination: String, requestedWidthPx: Int) -> android.graphics.Bitmap?)? = null
        set(value) {
            field = value
            scope.launch(Dispatchers.Main.immediate) {
                if (disposed || resolveImage !== value) return@launch
                view?.let { host ->
                    host.text.getSpans(0, host.length(), NativeDocumentSpans.OwnedAtomic::class.java).forEach { it.imageFailed = false }
                    host.invalidate()
                }
            }
        }
    var view: NativeDocumentEditText? = null; private set
    var documentSetCount: Int = 0; private set
    var editing: Boolean = false; private set
    internal var imagePresentationBlocksInput = false
    private var suppress = false
    private var disposed = false
    private var lastGeneration = 0L
    private var generation = 0L
    private var pending: PendingMutation? = null
    private var dispatchPosted = false
    private var settleJob: Job? = null
    private var selection = session.selection
    private var configuredEditing: Boolean? = null
    private var savedScroll = 0
    private var savedNativeText: String? = null
    private var displayedProjection = session.projection
    private var displayedSource = session.source
    private val headingIntents = mutableMapOf<Long, HeadingIntent>()

    private data class HeadingIntent(val host: NativeDocumentEditText, val id: Long, val collapse: Boolean)
    private var displayFallbackTitle: String? = null
    private var displaySourceSummary: String? = null
    private val imageCache = object : android.util.LruCache<String, android.graphics.Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap): Int = value.allocationByteCount
    }
    private val requestedImages = mutableSetOf<String>()
    private class InsertedImageWatch(val requestId: String, val version: Long, val offset: Int, val destination: String,
        val onDrawn: () -> Unit, val onResult: (Boolean) -> Unit) {
        var queuedFrame = false
    }
    private var insertedImageWatch: InsertedImageWatch? = null
    private var imageDecodeTraceId = 0
    private var visibleImageSpans = emptyList<NativeDocumentSpans.OwnedAtomic>()
    private val imageSemaphore = kotlinx.coroutines.sync.Semaphore(2)
    private val commandMutex = Mutex()
    private var workerFailure: Throwable? = null
    private var inputTrace: ((String, Long?, String?) -> Unit)? = null
    private val inputBoundaries = mutableSetOf<String>()
    // Use native text operations while correcting an unaccepted edit, rather
    // than sending commands that require an already synchronized session.
    internal val hasRejectedInput: Boolean get() = inputTrace != null
    private val queue = Channel<Work>(Channel.UNLIMITED)
    private val worker = scope.launch(Dispatchers.Main.immediate) {
        for (work in queue) {
            try { when (work) {
                is Work.Input -> accept(work)
                is Work.Barrier -> work.answer.complete(workerFailure == null && !hasRejectedInput && lastGeneration == generation && pending == null)
                is Work.Replay -> replay(work.undo)
                is Work.ToggleHeading -> applyHeadingIntent(work.intent)
                is Work.Refresh -> refreshProjection()
                is Work.RefreshImage -> {
                    val host = view
                    val font = host?.textSize
                    val ink = host?.ink
                    val result = work.result
                    val before = work.before
                    val generationBefore = generation
                    val prepared = if (result != null && font != null && ink != null && displayedProjection === before &&
                        session.version == result.snapshot.version && pending == null && !session.hasCollapsedHeadings()) {
                        withContext(Dispatchers.Default) {
                            NativeProjectionPatch.prepareLocal(before, result.snapshot.projection, result.patch, font, ink)
                        }?.takeIf { view === host && host.textSize == font && host.ink == ink && generation == generationBefore &&
                            displayedProjection === before && session.version == result.snapshot.version && pending == null }
                    } else null
                    traceEnter("NoteImage.apply") { refreshProjection(preparedPatch = prepared) }
                }
                is Work.Command -> {
                    if (workerFailure != null) { work.answer.complete(SessionResult.Rejected("native-worker-failed")); continue }
                    if (!editing) { work.answer.complete(SessionResult.Rejected("read-only")); continue }
                    val beforeProjection = session.projection
                    val enter = work.command == DocumentFormatCommand.Enter
                    val host = view
                    val font = host?.textSize
                    val ink = host?.ink
                    val inputGeneration = generation
                    val canPrepareLocal = font != null && ink != null && !session.hasCollapsedHeadings() &&
                        displayedProjection === beforeProjection && lastGeneration == inputGeneration && pending == null
                    val (result, splice) = withContext(Dispatchers.Default) {
                        fun execute() = DocumentFormatCommands.execute(session, work.command, work.selection, work.allowBarrier)
                        val result = when {
                            work.targetVersion != null && (session.version != work.targetVersion || session.selection != work.selection) ->
                                SessionResult.Rejected("stale-format-target")
                            enter -> traceEnter("NoteEnter.model", ::execute)
                            else -> execute()
                        }
                        val splice = if (canPrepareLocal && result is SessionResult.Applied)
                            traceEnter(if (enter) "NoteEnter.prepare" else "NoteEdit.prepare") {
                            NativeProjectionPatch.prepareLocal(beforeProjection, result.snapshot.projection, result.patch,
                                checkNotNull(font), checkNotNull(ink))
                        } else null
                        result to splice
                    }
                    when (result) {
                        is SessionResult.Applied -> {
                            val prepared = splice?.takeIf { view === host && host?.textSize == font && host?.ink == ink &&
                                displayedProjection === beforeProjection && generation == inputGeneration && pending == null }
                            traceEnter(if (enter) "NoteEnter.native" else "NoteEdit.native") {
                                refreshProjection(result.snapshot, preparedPatch = prepared,
                                    followEnterCaret = (enter && work.selection.isCollapsed) || work.command == DocumentFormatCommand.InsertDivider)
                            }
                            val trigger = work.headingInput
                            if (trigger != null) result.headingChange?.let { NoteInteractionDiagnostics.headingChanged(it, trigger) }
                        }
                        SessionResult.Unchanged -> refreshProjection()
                        else -> if (session.projection !== beforeProjection) refreshProjection()
                    }
                    if (result is SessionResult.HistoryBarrierRequired && work.targetVersion == null) onHistoryBarrier?.invoke(work.command)
                    work.answer.complete(result)
                }
            } } catch (error: kotlinx.coroutines.CancellationException) {
                when (work) { is Work.Command -> work.answer.cancel(error); is Work.Barrier -> work.answer.cancel(error); else -> Unit }
                throw error
            } catch (error: Exception) {
                // A queued caller always receives a terminal result. The error remains visible
                // and future source mutations are blocked; never leave a suspended save hanging.
                workerFailure = error
                rejectInput("worker-exception", "编辑事务未完成，当前可见输入仍保留，请复制后恢复")
                when (work) {
                    is Work.Command -> work.answer.complete(SessionResult.Rejected("native-worker-failed:${error::class.java.simpleName}"))
                    is Work.Barrier -> work.answer.complete(false)
                    else -> Unit
                }
            }
        }
    }

    internal fun attach(nativeView: NativeDocumentEditText) {
        if (view === nativeView) return
        check(view == null) { "One document bridge can own only one native host" }
        view = nativeView; nativeView.bridge = this
        suppress = true
        try {
            val projection = session.projection
            val restored = savedNativeText
            if (restored == null || restored == projection.text) {
                nativeView.setText(NativeDocumentSpans.preparedText(projection, nativeView.textSize, nativeView.ink))
            } else {
                nativeView.setText(restored)
                NativeDocumentSpans.apply(nativeView.text, projection, fontSizePx = nativeView.textSize, ink = nativeView.ink)
            }
            documentSetCount++
            displayedProjection = projection
            displayedSource = session.source
            setEditing(editing)
            if ((restored == null || restored == projection.text) && NativeDocumentSpans.needsMeasurementTail(projection, nativeView.ink)) {
                nativeView.replaceLayoutText(projection.text.length, projection.text.length, NativeDocumentBuffer.MEASUREMENT_CELL.toString(), true)
                NativeDocumentSpans.apply(nativeView.text, projection, projection.text.length, projection.text.length,
                    fontSizePx = nativeView.textSize, ink = nativeView.ink)
            }
            // Native mode configuration can reset TextView selection. Reattach the
            // remembered source session's selection after those one-time setters.
            nativeView.setSelection(selection.anchor.coerceIn(0, nativeView.documentLength), selection.focus.coerceIn(0, nativeView.documentLength))
            nativeView.post { nativeView.scrollFrom(ScrollCause.Reattach, savedScroll) }
        } finally { suppress = false }
    }

    internal fun detach(nativeView: NativeDocumentEditText) {
        if (view !== nativeView) return
        cancelHeadingIntents()
        flushPending()
        savedNativeText = nativeView.documentText().toString()
        savedScroll = nativeView.scrollY
        selection = nativeSelection(nativeView) ?: selection
        nativeView.bridge = null; view = null
        configuredEditing = null
    }

    fun setEditing(value: Boolean) {
        val changed = editing != value
        // Saving may ask for reading configuration before its input barrier
        // answers. Never replace unaccepted native text with the old projection.
        if (changed && !value && (lastGeneration != generation || hasRejectedInput)) return
        // AndroidView.update runs on every accepted version/selection state. Reassigning
        // keyListener/TextIsSelectable there resets framework selection/action mode.
        if (!changed && configuredEditing == value) return
        if (changed) {
            cancelHeadingIntents()
            val sourceSelection = sourceSelection()
            session.setFallbackTitle(if (value) null else displayFallbackTitle)
            session.setSourceSummary(if (value) null else displaySourceSummary)
            session.updateSelection(DocumentSelection(session.projection.projectedOffset(sourceSelection.anchor), session.projection.projectedOffset(sourceSelection.focus)))
        }
        editing = value
        view?.let { host ->
            host.keyListener = if (value) host.editingKeyListener else null
            host.isCursorVisible = value
            host.showSoftInputOnFocus = value
            host.setTextIsSelectable(true)
            host.isFocusableInTouchMode = true
            host.enableLocalNativeInput()
            configuredEditing = value
        }
        if (!value) hideIme()
        if (changed) {
            view?.dismissHeadingDisclosure()
            view?.clearHeadingViewport()
            view?.yieldEditingBrowseViewport()
            if (view != null) refreshProjection()
        }
    }

    fun setFallbackTitle(title: String?) {
        displayFallbackTitle = title
        if (!editing) { session.setFallbackTitle(title); refreshProjection() }
    }
    fun setSourceSummary(summary: String?) {
        displaySourceSummary = summary
        if (!editing) {
            val oldSelection = sourceSelection()
            session.setSourceSummary(summary)
            session.updateSelection(DocumentSelection(session.projection.projectedOffset(oldSelection.anchor),
                session.projection.projectedOffset(oldSelection.focus)))
            refreshProjection()
        }
    }
    internal fun visibleHeading(id: Long) = displayedProjection.nodes.firstOrNull { it.node.id == id }

    internal fun headingOnLine(start: Int, end: Int) = displayedProjection.nodes.firstOrNull {
        it.end > start && it.start < end && it.node.headingLevel in 1..6 && !it.node.synthetic && !it.node.hidden &&
            session.hasHeadingSection(it.node.id)
    }

    internal fun headingLinkAt(id: Long, offset: Int): Boolean = visibleHeading(id)?.let { heading ->
        heading.node.marks.any { it.kind == com.unarchive.android.editor.session.InlineMark.LINK &&
            offset - heading.start in it.start until it.end }
    } == true

    internal fun taskTargetAt(projectedStart: Int): DocumentTaskTarget? {
        if (!editing || hasRejectedInput || workerFailure != null || pending != null ||
            generation != lastGeneration || displayedProjection !== session.projection) return null
        return session.taskTargetAt(projectedStart)
    }

    internal fun requestTaskToggle(target: DocumentTaskTarget) {
        scope.launch(Dispatchers.Main.immediate) {
            val result = executeCommand(DocumentFormatCommand.ToggleTaskAt(target))
            if (result is SessionResult.Applied) view?.reportTaskChanged(target.projectedStart, !target.checked)
        }
    }

    internal fun requestHeadingToggle(id: Long) {
        val host = view ?: return
        if (hasRejectedInput || workerFailure != null || !session.hasHeadingSection(id) || visibleHeading(id) == null) return
        // Supersede before releasing the preceding feedback-frame waiter.
        val collapse = !(headingIntents.remove(id)?.collapse ?: session.isHeadingCollapsed(id))
        val intent = HeadingIntent(host, id, collapse)
        headingIntents[id] = intent
        host.beginHeadingIntent(id, collapse)
        scope.launch(Dispatchers.Main.immediate) {
            if (!finishInputAndAwait() || !queue.trySend(Work.ToggleHeading(intent)).isSuccess) settleHeadingIntent(intent)
        }
    }

    private suspend fun applyHeadingIntent(intent: HeadingIntent) {
        fun valid() = view === intent.host && headingIntents[intent.id] === intent &&
            lastGeneration == generation && pending == null && !hasRejectedInput && workerFailure == null
        try {
            if (!valid()) return
            val checkpoint = generation
            val seed = session.prepareHeadingProjection(intent.id, intent.collapse) ?: return
            val host = intent.host
            val fontSize = host.textSize
            val ink = host.ink
            val (next, patch) = withContext(Dispatchers.Default) {
                Trace.beginSection("NoteHeading.prepare")
                try {
                    val next = session.buildHeadingProjection(seed)
                    next to NativeProjectionPatch.prepareHeading(seed.before, next, fontSize, ink)
                } finally { Trace.endSection() }
            }
            // Preparation overlaps rotation. Every fold commit shares this TextView,
            // so it must not interrupt even a newer triangle's visible movement.
            while (valid()) (host.headingMotionFrame() ?: break).await()
            if (!valid() || generation != checkpoint || host.textSize != fontSize || host.ink != ink ||
                displayedProjection !== seed.before || !session.commitHeadingProjection(seed, next)) return
            Trace.beginSection("NoteHeading.commit")
            try {
                val collapsed = if (intent.collapse) seed.ranges.firstOrNull { it.id == intent.id } else null
                refreshProjection(notifyAccepted = false, preparedPatch = patch, sectionToggle = true, collapsedSection = collapsed)
            } finally { Trace.endSection() }
        } finally {
            settleHeadingIntent(intent)
        }
    }

    private inline fun <T> traceEnter(name: String, work: () -> T): T {
        Trace.beginSection(name)
        return try { work() } finally { Trace.endSection() }
    }

    private fun settleHeadingIntent(intent: HeadingIntent) {
        if (headingIntents[intent.id] !== intent) return
        headingIntents.remove(intent.id)
        intent.host.settleHeadingIntent(intent.id)
    }

    private fun cancelHeadingIntents() {
        val cancelled = headingIntents.values.toList()
        headingIntents.clear()
        cancelled.forEach { it.host.settleHeadingIntent(it.id) }
    }

    fun nodeAtSelection(): DocumentNode? {
        val eligible = session.projection.nodes.filter { !it.node.hidden && !it.node.synthetic }
        fun overlaps(start: Int, end: Int): Boolean = if (selection.isCollapsed) selection.anchor >= start && selection.anchor < end
            else selection.start < end && selection.end > start
        val block = eligible.firstOrNull { it.node.atomic != null && overlaps(it.start, it.end) }
            ?: eligible.firstOrNull { overlaps(it.start, it.end) }
            ?: eligible.lastOrNull { selection.isCollapsed && selection.anchor == it.end }
            ?: return null
        val atom = block.node.inlineAtoms.firstOrNull { overlaps(block.start + it.start, block.start + it.end) }
        return if (atom != null) inlineImageNode(block.node, atom) else block.node
    }
    private fun inlineImageNode(block: DocumentNode, atom: com.unarchive.android.editor.session.DocumentInlineAtom): DocumentNode =
        DocumentNode(-(block.id * 100_000 + atom.start), block.start + atom.sourceStart, block.start + atom.sourceEnd,
            "image", block.raw.substring(atom.sourceStart, atom.sourceEnd), "\uFFFC", listOf(0), atomic = atom.node)

    internal fun activateNodeAt(projectedOffset: Int) {
        val block = session.projection.nodes.firstOrNull { it.node.atomic != null && projectedOffset in it.start..it.end }
            ?: session.projection.nodes.firstOrNull { projectedOffset in it.start until it.end } ?: return
        if (!editing) {
            val inline = block.node.inlineAtoms.firstOrNull { projectedOffset in (block.start + it.start)..(block.start + it.end) }
            if (inline != null) onNodeAction?.invoke(inlineImageNode(block.node, inline))
            else if (block.node.atomic != null) onNodeAction?.invoke(block.node)
            else if (block.node.kind == "code_fence" || block.node.kind == "code_block") onNodeAction?.invoke(block.node)
            else block.node.marks.firstOrNull { it.kind == com.unarchive.android.editor.session.InlineMark.LINK &&
                projectedOffset >= block.start + it.start && projectedOffset < block.start + it.end }?.destination?.let { onLink?.invoke(it) }
        }
    }

    /** Tools call this before reading source. Native composition must finish before the barrier. */
    suspend fun finishInputAndAwait(): Boolean {
        if (disposed || !worker.isActive) return false
        withContext(Dispatchers.Main.immediate) {
            view?.let { host ->
                // Only finish an actual composition. Some OEM connections normalize the
                // selection even on a redundant finish call with no composing text.
                if (BaseInputConnection.getComposingSpanStart(host.text) >= 0) {
                    host.finishCurrentComposition()
                    BaseInputConnection.removeComposingSpans(host.text)
                }
            }
            flushPending()
        }
        val answer = CompletableDeferred<Boolean>()
        if (!queue.trySend(Work.Barrier(answer)).isSuccess) return false
        return answer.await()
    }

    fun undo() { if (editing) scope.launch { if (editing && finishInputAndAwait()) queue.send(Work.Replay(true)) } }
    fun redo() { if (editing) scope.launch { if (editing && finishInputAndAwait()) queue.send(Work.Replay(false)) } }
    /** Call after an external session transaction performed behind finishInputAndAwait. */
    fun refresh() { queue.trySend(Work.Refresh) }
    internal fun refreshImage(before: DocumentProjection, result: SessionResult.Applied?) {
        queue.trySend(Work.RefreshImage(before, result))
    }

    suspend fun executeCommand(command: DocumentFormatCommand, allowHistoryBarrier: Boolean = false): SessionResult =
        executeAtSelection(command, allowHistoryBarrier, null)

    internal suspend fun executeFormatPanelCommand(command: DocumentFormatCommand, target: ImmutableDocumentSnapshot,
        allowHistoryBarrier: Boolean): SessionResult = executeAtSelection(command, allowHistoryBarrier, target.selection, targetVersion = target.version)

    private suspend fun executeAtSelection(command: DocumentFormatCommand, allowHistoryBarrier: Boolean,
        intendedSelection: DocumentSelection?, headingInput: NoteHeadingInput? = null, targetVersion: Long? = null): SessionResult = commandMutex.withLock {
        if (disposed || !worker.isActive) return@withLock SessionResult.Rejected("native-worker-closed")
        if (!editing) return@withLock SessionResult.Rejected("read-only")
        if (!finishInputAndAwait()) return@withLock SessionResult.Rejected("unaccepted-input")
        val answer = CompletableDeferred<SessionResult>()
        queue.send(Work.Command(command, intendedSelection ?: selection, allowHistoryBarrier, answer, headingInput, targetVersion))
        answer.await()
    }

    suspend fun pasteText(text: String, markdown: Boolean = false, allowHistoryBarrier: Boolean = false): SessionResult =
        executeCommand(DocumentFormatCommand.ReplaceSelection(text, markdown, EditOrigin.PASTE), allowHistoryBarrier)

    fun copySelection(): ClipboardPayload = clipboardPayload(selection)

    private fun clipboardPayload(value: DocumentSelection, cut: Boolean = false): ClipboardPayload = synchronized(session) {
        val (projection, selected) = if (cut) session.fullSelection(value) else session.copyHeadingSelection(value)
        ClipboardNormalizer.selection(session.source, projection, selected)
    }

    internal fun copyToClipboard(cut: Boolean = false) {
        if (cut && !editing) return
        // ActionMode may close and collapse native selection before its asynchronous worker
        // resumes. The copy/cut command must own the actual selected range at activation.
        val selected = view?.let(::nativeSelection) ?: selection
        val capturedGeneration = generation
        scope.launch(Dispatchers.Main.immediate) {
            if (!finishInputAndAwait()) return@launch
            if (capturedGeneration != generation) { fail("选区内容已变化，请重新选择后复制"); return@launch }
            val payload = clipboardPayload(selected, cut)
            val host = view ?: return@launch
            val clipboard = host.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(payload.toClipData(session.sessionId))
            if (cut) executeAtSelection(DocumentFormatCommand.ReplaceSelection("", false, EditOrigin.CUT), false, selected)
        }
    }

    internal fun pasteFromClipboard(plainOnly: Boolean = false) {
        if (!editing) return
        val host = view ?: return
        val clipboard = host.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip ?: return
        scope.launch {
            if (!finishInputAndAwait()) return@launch
            val baseVersion = session.version
            val baseSelection = selection
            val payload = withContext(Dispatchers.Default) {
                if (!plainOnly) ClipboardNormalizer.validatedInternalFragment(clip, session.sessionId)
                    ?: ClipboardNormalizer.fromClipData(host.context, clip)
                else ClipboardNormalizer.fromClipData(host.context, clip, true)
            }
            if (session.version != baseVersion || selection != baseSelection) {
                fail("粘贴位置已变化，请重新粘贴")
                return@launch
            }
            if (plainOnly) pasteText(payload.plainText) else pasteText(payload.markdown, markdown = true)
        }
    }

    internal fun structuralEnter() { scope.launch { executeCommand(DocumentFormatCommand.Enter) } }
    internal fun structuralBackspace(input: NoteHeadingInput) { scope.launch {
        executeAtSelection(DocumentFormatCommand.Backspace, false, null, input)
    } }

    internal fun atHeadingStart(anchor: Int, focus: Int): Boolean = editing && !hasRejectedInput && pending == null && lastGeneration == generation &&
        DocumentFormatCommands.headingAtCaretStart(displayedProjection, DocumentSelection(anchor, focus)) != null

    internal fun showIme(previewSelection: DocumentSelection? = null, canShow: () -> Boolean = { true }) {
        if (!editing || !canShow()) return
        view?.let { host ->
            // TextView can move the caret to its last touch when it regains focus.
            // A preview-resume tap is not a caret placement or a range collapse.
            if (previewSelection == null) host.requestFocus()
            else {
                val anchor = previewSelection.anchor.coerceIn(0, host.documentLength)
                val focus = previewSelection.focus.coerceIn(0, host.documentLength)
                val wasSuppressed = suppress
                suppress = true
                try {
                    host.requestFocus()
                    host.setSelection(anchor, focus)
                } finally { suppress = wasSuppressed }
                noteSelection(anchor, focus)
            }
            host.post {
                if (view === host && editing && !disposed && canShow()) {
                    inputManager(host.context).showSoftInput(host, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
    }
    fun hideIme(useInsetsController: Boolean = false) {
        val host = view ?: return
        // Notify the page before an app-initiated hide can produce the same insets as Back.
        mutableImeHideRequests.value++
        val controller = if (useInsetsController) host.windowInsetsController else null
        if (controller != null) controller.hide(WindowInsets.Type.ime())
        else inputManager(host.context).hideSoftInputFromWindow(host.windowToken, 0)
    }

    fun revealSourceOffset(offset: Int) {
        cancelHeadingIntents()
        if (session.expandFoldAtSource(offset)) refreshProjection(notifyAccepted = false)
        view?.let { host ->
            val projected = session.projection.projectedOffset(offset).coerceIn(0, host.documentLength)
            host.setSelection(projected)
            host.post {
                val layout = host.layout ?: return@post
                val y = layout.getLineTop(layout.getLineForOffset(projected))
                host.scrollFrom(ScrollCause.Reveal, (y - host.height / 3).coerceAtLeast(0))
                noteScroll()
            }
        }
    }

    internal fun revealInsertedImage(sourceOffset: Int) {
        val host = view ?: return
        val version = session.version
        host.postOnAnimation {
            if (view !== host || version != session.version || !editing || state.value.touchActive) return@postOnAnimation
            val at = displayedProjection.projectedOffset(sourceOffset)
            host.revealImageLineIfClipped(at)
        }
    }

    // Approximate top source anchor for trace only. Avoid walking every node on each move.
    internal fun viewportSourceOffset(offset: Int): Int? = displayedProjection.characterSources.getOrNull(offset)

    fun sourceSelection(): DocumentSelection {
        fun sourceOffset(value: Int, endAffinity: Boolean): Int {
            val projection = session.projection
            projection.nodes.firstOrNull { it.node.synthetic && value in it.start..it.end }?.let { return it.node.start }
            return projection.sourceOffset(value, endAffinity)
        }
        return DocumentSelection(sourceOffset(selection.anchor, false), sourceOffset(selection.focus, selection.focus > selection.anchor))
    }

    internal fun beforeMutation(text: CharSequence, start: Int, count: Int) {
        if (suppress || disposed) return
        if (pending == null) {
            pending = PendingMutation(start, text.subSequence(start, start + count).toString(), "",
                DocumentSelection(view?.selectionStart?.coerceAtLeast(0) ?: start, view?.selectionEnd?.coerceAtLeast(0) ?: start), generation)
        } else {
            val old = checkNotNull(pending)
            val currentEnd = old.start + old.inserted.length
            val left = minOf(old.start, start)
            val right = maxOf(currentEnd, start + count)
            val prefix = text.subSequence(left, old.start).toString()
            val suffix = text.subSequence(currentEnd, right).toString()
            old.removed = prefix + old.removed + suffix
            old.inserted = prefix + old.inserted + suffix
            old.start = left
        }
    }

    internal fun onMutation(text: CharSequence, start: Int, before: Int, count: Int) {
        if (suppress || disposed) return
        val active = pending ?: return
        val local = start - active.start
        // The first before callback starts with an empty replacement, unlike subsequent edits.
        val existingEnd = (local + before).coerceAtMost(active.inserted.length)
        active.inserted = active.inserted.replaceRange(local.coerceAtMost(active.inserted.length), existingEnd,
            text.subSequence(start, start + count).toString())
        generation++
        mutableState.value = mutableState.value.copy(bufferGeneration = generation, dirtyBuffer = true, pending = true)
        scheduleDispatch()
    }

    internal fun scheduleDispatch() {
        val host = view ?: return
        if (dispatchPosted || suppress) return
        dispatchPosted = true
        host.post {
            dispatchPosted = false
            if (view !== host || suppress) return@post
            val composing = BaseInputConnection.getComposingSpanStart(host.text) >= 0
            if (!composing) flushPending()
            nativeSelection(host)?.let { noteSelection(it.anchor, it.focus) }
        }
    }

    private fun flushPending() {
        val mutation = pending ?: return
        val host = view
        if (host != null && BaseInputConnection.getComposingSpanStart(host.text) >= 0) return
        pending = null
        val after = host?.let(::nativeSelection) ?: selection
        queue.trySend(Work.Input(mutation.start, mutation.removed, mutation.inserted, mutation.before, after, mutation.fromGeneration, generation))
    }

    private suspend fun accept(input: Work.Input) {
        if (input.fromGeneration != lastGeneration) {
            // Resume only at an exact accepted checkpoint; reinterpreting a
            // skipped range could rewrite hidden Markdown or asset references.
            val visible = view?.documentText() ?: savedNativeText
            if (workerFailure == null && input.toGeneration == generation && pending == null &&
                android.text.TextUtils.equals(visible, session.projection.text)) {
                lastGeneration = generation
                val host = view
                session.updateSelection(host?.let(::nativeSelection) ?: input.after)
                inputTrace?.invoke("recovered", null, "accepted_projection")
                inputTrace = null
                inputBoundaries.clear()
                mutableState.value = mutableState.value.copy(dirtyBuffer = false, pending = false, error = null)
                refreshProjection()
            } else {
                if (!hasRejectedInput) rejectInput("generation-gap", "输入尚未同步，可复制或删除未同步内容")
                else mutableState.value = mutableState.value.copy(pending = pending != null || generation != input.toGeneration)
            }
            return
        }
        val oldProjection = session.projection
        if (input.start + input.removed.length > oldProjection.text.length ||
            !oldProjection.text.regionMatches(input.start, input.removed, 0, input.removed.length)) {
            rejectInput("input-range", "输入范围已变化，可复制或删除未同步内容")
            return
        }
        fun applyInput() = session.replaceProjectedRange(input.start, input.start + input.removed.length,
            input.inserted, input.before, input.after)
        val hostBefore = view
        val font = hostBefore?.textSize
        val ink = hostBefore?.ink
        val baseDisplayed = displayedProjection
        val baseSource = displayedSource
        // Accepted input can reveal hidden text. Do not allow a second native
        // mutation in obsolete coordinates while the fold is being reconciled.
        val folded = session.hasCollapsedHeadings()
        val (result, styledWindow) = if (folded) applyInput() to null else withContext(Dispatchers.Default) {
            val result = traceEnter("NoteInput.model", ::applyInput)
            val window = if (font != null && ink != null && result is SessionResult.Applied && !result.reprojected)
                traceEnter("NoteInput.prepare") {
                    val patch = if (baseDisplayed === oldProjection) result.patch
                        else NativeProjectionPatch.spanningSourceEdit(baseSource, result.snapshot.source)
                    NativeProjectionPatch.prepareLocal(baseDisplayed, result.snapshot.projection, patch, font, ink)
                } else null
            result to window
        }
        when (result) {
            is SessionResult.Rejected -> rejectInput(result.reason, "无法映射输入：${result.reason}")
            is SessionResult.HistoryBarrierRequired -> rejectInput("history-limit", "本次修改超过撤销容量，可复制当前输入")
            else -> {
                lastGeneration = input.toGeneration
                val snapshot = (result as? SessionResult.Applied)?.snapshot ?: session.captureSnapshot()
                mutableState.value = mutableState.value.copy(acceptedVersion = snapshot.version,
                    dirtyBuffer = lastGeneration != generation, pending = lastGeneration != generation,
                    error = null, canUndo = snapshot.canUndo, canRedo = snapshot.canRedo)
                val host = view
                val settled = host != null && lastGeneration == generation && pending == null
                val reprojected = (result as? SessionResult.Applied)?.reprojected == true
                val local = styledWindow?.takeIf { settled && !reprojected && host === hostBefore && host.ink == ink && host.textSize == font }
                if (host != null && settled && local != null) {
                    traceEnter("NoteInput.native") { reconcileNativeInput(host, local) }
                    displayedProjection = snapshot.projection
                    displayedSource = snapshot.source
                    host.invalidate()
                    onAccepted?.invoke(snapshot)
                } else if (host != null && settled && (reprojected ||
                        host.hasMeasurementTail != NativeDocumentSpans.needsMeasurementTail(snapshot.projection, host.ink))) {
                    refreshProjection(snapshot)
                } else {
                    if (host != null && settled && (result is SessionResult.Applied || baseDisplayed !== oldProjection)) {
                        // Coalesced generations may have changed more than the final input's range.
                        val heightBefore = host.layout?.height
                        if (baseDisplayed === oldProjection) NativeDocumentSpans.apply(host.text, snapshot.projection, input.start,
                            input.start + input.inserted.length, fontSizePx = host.textSize, ink = host.ink)
                        else NativeDocumentSpans.apply(host.text, snapshot.projection, fontSizePx = host.textSize, ink = host.ink)
                        if (heightBefore != host.layout?.height) host.invalidateReflowedText(if (baseDisplayed === oldProjection) input.start else 0)
                        displayedProjection = snapshot.projection
                        displayedSource = snapshot.source
                        host.invalidate()
                    }
                    onAccepted?.invoke(snapshot)
                }
                if (lastGeneration == generation && input.inserted.endsWith(' ') && pending == null) {
                    val shortcut = withContext(Dispatchers.Default) { DocumentFormatCommands.execute(session, DocumentFormatCommand.ApplyShortcut, session.selection) }
                    if (shortcut is SessionResult.Applied) {
                        refreshProjection(shortcut.snapshot)
                        shortcut.headingChange?.let { NoteInteractionDiagnostics.headingChanged(it, NoteHeadingInput.Shortcut) }
                    }
                }
            }
        }
    }

    private fun reconcileNativeInput(host: NativeDocumentEditText, patch: NativeProjectionPatch) {
        val text = host.text
        val heightBefore = host.layout?.height
        val previouslySuppressed = suppress
        suppress = true
        host.beginBatchEdit()
        try {
            // The input is already in Editable. Only the private EOF cell may
            // change; writing native text back here would reset IME bookkeeping.
            if (patch.hasTail != host.hasMeasurementTail) {
                val end = host.documentLength
                val tail = if (patch.hasTail) NativeDocumentBuffer.MEASUREMENT_CELL.toString() else ""
                host.replaceLayoutText(end, text.length, tail, patch.hasTail)
            }
            val kept = text.getSpans(patch.start, patch.newEnd, Any::class.java).filter {
                NativeDocumentSpans.isOwned(it) && text.getSpanStart(it) < patch.newEnd && text.getSpanEnd(it) > patch.start
            }.toMutableList()
            val additions = mutableListOf<Triple<Any, IntRange, Int>>()
            var offset = patch.start
            for (chunk in patch.chunks) {
                val styled = chunk as? android.text.Spanned ?: continue
                styled.getSpans(0, chunk.length, Any::class.java).forEach { next ->
                    val a = offset + styled.getSpanStart(next)
                    val b = offset + styled.getSpanEnd(next)
                    val flags = styled.getSpanFlags(next)
                    val same = kept.indexOfFirst { old -> text.getSpanStart(old) == a && text.getSpanEnd(old) == b &&
                        text.getSpanFlags(old) == flags && NativeDocumentSpans.sameRenderStyle(old, next) }
                    if (same >= 0) kept.removeAt(same) else additions += Triple(next, a until b, flags)
                }
                offset += chunk.length
            }
            kept.forEach(text::removeSpan)
            additions.forEach { (span, range, flags) -> text.setSpan(span, range.first, range.last + 1, flags) }
        } finally { host.endBatchEdit(); suppress = previouslySuppressed }
        if (!previouslySuppressed && heightBefore != host.layout?.height) host.invalidateReflowedText(patch.start)
    }

    private suspend fun replay(undo: Boolean) {
        if (!editing) return
        val before = session.projection
        val host = view
        val font = host?.textSize
        val ink = host?.ink
        val baseGeneration = generation
        val local = font != null && ink != null && !session.hasCollapsedHeadings() &&
            displayedProjection === before && lastGeneration == baseGeneration && pending == null
        val (result, patch) = withContext(Dispatchers.Default) {
            val result = if (undo) session.undo() else session.redo()
            val patch = if (local && result is SessionResult.Applied)
                NativeProjectionPatch.prepareLocal(before, result.snapshot.projection, result.patch, checkNotNull(font), checkNotNull(ink))
            else null
            result to patch
        }
        if (result is SessionResult.Rejected) { fail(result.reason); return }
        val prepared = patch?.takeIf { view === host && host?.ink == ink && host?.textSize == font &&
            displayedProjection === before && generation == baseGeneration && pending == null }
        refreshProjection((result as? SessionResult.Applied)?.snapshot ?: session.captureSnapshot(), preparedPatch = prepared)
    }

    private fun refreshProjection(snapshot: ImmutableDocumentSnapshot = session.captureSnapshot(), notifyAccepted: Boolean = true,
        preparedPatch: NativeProjectionPatch? = null, sectionToggle: Boolean = false, collapsedSection: HeadingSection? = null,
        followEnterCaret: Boolean = false) {
        if (hasRejectedInput) return
        view?.let { host ->
            if (snapshot.projection !== displayedProjection || nativeSelection(host) != snapshot.selection ||
                host.hasMeasurementTail != NativeDocumentSpans.needsMeasurementTail(snapshot.projection, host.ink)) {
                patchNative(host, snapshot.projection, snapshot.selection, preserveScroll = true,
                    preparedPatch = preparedPatch, sectionToggle = sectionToggle, collapsedSection = collapsedSection,
                    followEnterCaret = followEnterCaret)
            }
        }
        displayedSource = snapshot.source
        savedNativeText = snapshot.projection.text
        mutableState.value = mutableState.value.copy(acceptedVersion = snapshot.version, canUndo = snapshot.canUndo, canRedo = snapshot.canRedo,
            selectionAnchor = snapshot.selection.anchor, selectionFocus = snapshot.selection.focus,
            formatGeneration = mutableState.value.formatGeneration + 1, error = null)
        if (notifyAccepted) onAccepted?.invoke(snapshot)
    }

    private fun patchNative(host: NativeDocumentEditText, nextProjection: DocumentProjection, targetSelection: DocumentSelection,
        preserveScroll: Boolean, preparedPatch: NativeProjectionPatch? = null, sectionToggle: Boolean = false,
        collapsedSection: HeadingSection? = null, followEnterCaret: Boolean = false) {
        host.clearHeadingViewport()
        val hasTail = NativeDocumentSpans.needsMeasurementTail(nextProjection, host.ink)
        val target = if (hasTail) nextProjection.text + NativeDocumentBuffer.MEASUREMENT_CELL else nextProjection.text
        val current = host.text
        val layoutBefore = host.layout
        val heightBefore = layoutBefore?.height
        val keepEnterCaret = followEnterCaret && targetSelection.isCollapsed && host.isFocused &&
            host.isCursorVisible && !mutableState.value.touchActive && host.isCaretLineVisible(layoutBefore, host.selectionEnd)
        val visibleLine = layoutBefore?.getLineForVertical(host.scrollY.coerceAtLeast(0)) ?: 0
        val visibleOffset = layoutBefore?.getLineStart(visibleLine)?.coerceIn(0, displayedProjection.text.length) ?: 0
        val sourceAnchor = displayedProjection.sourceOffset(visibleOffset)
        val oldNode = displayedProjection.nodes.firstOrNull { visibleOffset in it.start..it.end && !it.node.hidden && !it.node.synthetic }
        val relativeSource = sourceAnchor - (oldNode?.node?.start ?: 0)
        val lineFraction = if (layoutBefore == null) 0f else {
            val height = (layoutBefore.getLineBottom(visibleLine) - layoutBefore.getLineTop(visibleLine)).coerceAtLeast(1)
            (host.scrollY - layoutBefore.getLineTop(visibleLine)).toFloat() / height
        }
        var prefix = 0
        var suffix = 0
        if (preparedPatch != null) {
            prefix = preparedPatch.start
            suffix = current.length - preparedPatch.oldEnd
        } else {
            while (prefix < current.length && prefix < target.length && current[prefix] == target[prefix]) prefix++
            while (suffix < current.length - prefix && suffix < target.length - prefix && current[current.length - suffix - 1] == target[target.length - suffix - 1]) suffix++
        }
        val y = host.scrollY
        val oldEnd = current.length - suffix
        val newEnd = target.length - suffix
        val sameVisibleText = prefix == current.length && prefix == target.length && host.hasMeasurementTail == hasTail
        val styleDirty = if (sameVisibleText) NativeDocumentSpans.styleDirtyRange(displayedProjection, nextProjection) else null
        suppress = true
        host.beginBatchEdit()
        try {
            if (preparedPatch != null) {
                if (displayedProjection.text == nextProjection.text && !sectionToggle) {
                    reconcileNativeInput(host, preparedPatch)
                } else applyNativeProjectionPatch(host, preparedPatch, clearAllLocalSpans = !sectionToggle)
            } else if (!sameVisibleText) {
                // A former one-character ReplacementSpan must never cover expanded paragraphs
                // while DynamicLayout processes the replacement. Clear it before text surgery.
                NativeDocumentSpans.clearOwnedInRange(current, prefix, current.length - suffix)
                host.replaceLayoutText(prefix, oldEnd, target.substring(prefix, newEnd), hasTail)
            }
            if (styleDirty != null) {
                NativeDocumentSpans.apply(current, nextProjection, styleDirty.first, styleDirty.last + 1,
                    fontSizePx = host.textSize, ink = host.ink, exactBounds = true)
            } else if (preparedPatch == null && (!sameVisibleText || displayedProjection !== nextProjection)) {
                NativeDocumentSpans.apply(current, nextProjection, fontSizePx = host.textSize, ink = host.ink)
            }
            if (nativeSelection(host) != targetSelection || host.selectionStart > host.documentLength || host.selectionEnd > host.documentLength) {
                host.setSelection(targetSelection.anchor.coerceIn(0, host.documentLength), targetSelection.focus.coerceIn(0, host.documentLength))
            }
            if (heightBefore != host.layout?.height || preparedPatch != null && !sectionToggle) {
                host.invalidateReflowedText(styleDirty?.first ?: prefix)
            }
            selection = targetSelection
            if (preserveScroll && (!sectionToggle || preparedPatch == null)) host.scrollFrom(ScrollCause.PatchRestore, y)
        } finally { host.endBatchEdit(); suppress = false }
        if (keepEnterCaret) host.keepEnterCaretVisible(y, targetSelection.focus)
        host.traceViewport("request_layout", ScrollCause.PatchRequestedLayout)
        host.requestLayout()
        host.invalidate()
        displayedProjection = session.projection
        val appliedProjection = session.projection
        if (preserveScroll && sectionToggle && preparedPatch != null) {
            val hiddenAnchor = collapsedSection?.takeIf { sourceAnchor in it.headingEnd until it.gapEnd }
            val owner = hiddenAnchor?.let { section -> nextProjection.nodes.firstOrNull { it.node.id == section.id } }
            val offset = when {
                owner != null -> owner.start
                visibleOffset < preparedPatch.start -> visibleOffset // Unchanged prefix (including synthetic headings).
                else -> nextProjection.projectedOffset(sourceAnchor)
            }
            host.restoreHeadingViewport(offset, if (owner == null) lineFraction else 0f)
        } else if (preserveScroll) host.post {
            if (view !== host || session.projection !== appliedProjection || mutableState.value.touchActive) return@post
            val layout = host.layout ?: return@post
            val rebound = oldNode?.node?.id?.let { id -> session.projection.nodes.firstOrNull { it.node.id == id } }
            val anchoredSource = rebound?.let { (it.node.start + relativeSource).coerceIn(it.node.start, it.node.end) } ?: sourceAnchor.coerceIn(0, session.source.length)
            val offset = (if (sameVisibleText) visibleOffset else session.projection.projectedOffset(anchoredSource)).coerceIn(0, host.documentLength)
            val line = layout.getLineForOffset(offset)
            val height = (layout.getLineBottom(line) - layout.getLineTop(line)).coerceAtLeast(1)
            val anchorY = (layout.getLineTop(line) + height * lineFraction).toInt().coerceAtLeast(0)
            if (!keepEnterCaret || !host.keepEnterCaretVisible(anchorY, targetSelection.focus)) {
                host.scrollFrom(ScrollCause.ReflowAnchor, anchorY)
            }
        }
    }

    // Some OEM TextViews return sorted endpoints even when the Selection spans retain
    // anchor/focus. The post-composition callback must not overwrite that direction.
    private fun nativeSelection(host: NativeDocumentEditText): DocumentSelection? {
        val anchor = Selection.getSelectionStart(host.text)
        val focus = Selection.getSelectionEnd(host.text)
        if (anchor < 0 || focus < 0) return null
        val reported = DocumentSelection(anchor.coerceAtMost(host.documentLength), focus.coerceAtMost(host.documentLength))
        // Neither OEM endpoint accessor can be assumed to preserve direction. A background
        // read of the same selected range isn't an explicit anchor/focus change.
        return if (reported.start == selection.start && reported.end == selection.end) selection else reported
    }

    private fun applyNativeProjectionPatch(host: NativeDocumentEditText, patch: NativeProjectionPatch, clearAllLocalSpans: Boolean) {
        val text = host.text
        // Removal/truncation may overlap an old atomic span. Leave unchanged
        // adjacent spans (including decoded images) in the existing Editable.
        if (patch.oldEnd > patch.start) {
            text.getSpans(patch.start, patch.oldEnd, Any::class.java).forEach {
                val start = text.getSpanStart(it)
                val end = text.getSpanEnd(it)
                val flags = text.getSpanFlags(it) and android.text.Spanned.SPAN_POINT_MARK_MASK
                if (NativeDocumentSpans.isOwned(it) && start < patch.oldEnd && end > patch.start &&
                    (clearAllLocalSpans || it is android.text.style.ReplacementSpan || flags != android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE ||
                        start < patch.start || end > patch.oldEnd)) text.removeSpan(it)
            }
        }
        // Inclusive-start heading metrics at the suffix edge would otherwise
        // bleed backward over each newly inserted chunk. Re-anchor just those spans.
        data class EdgeSpan(val span: Any, val end: Int, val flags: Int)
        val suffixEdge = if (patch.chunks.isEmpty()) emptyList() else
            text.getSpans(patch.oldEnd, patch.oldEnd, Any::class.java).mapNotNull { span ->
                val flags = text.getSpanFlags(span)
                val end = text.getSpanEnd(span)
                if (NativeDocumentSpans.isOwned(span) && text.getSpanStart(span) == patch.oldEnd && end > patch.oldEnd &&
                    (flags and android.text.Spanned.SPAN_POINT_MARK_MASK == android.text.Spanned.SPAN_INCLUSIVE_EXCLUSIVE ||
                        flags and android.text.Spanned.SPAN_POINT_MARK_MASK == android.text.Spanned.SPAN_INCLUSIVE_INCLUSIVE)) {
                    EdgeSpan(span, end, flags).also { text.removeSpan(span) }
                } else null
            }
        val first = patch.chunks.firstOrNull() ?: ""
        val suffixTail = patch.tailInSuffix
        // A verified local splice preserves complete, unchanged suffix paragraphs.
        val stableSuffix = clearAllLocalSpans && patch.oldEnd < host.documentLength
        host.replaceLayoutText(patch.start, patch.oldEnd, first, suffixTail || patch.chunks.size <= 1 && patch.hasTail,
            stableSuffix = stableSuffix)
        var offset = patch.start + first.length
        for (i in 1 until patch.chunks.size) {
            val chunk = patch.chunks[i]
            host.replaceLayoutText(offset, offset, chunk, suffixTail || i == patch.chunks.lastIndex && patch.hasTail,
                stableSuffix = stableSuffix)
            offset += chunk.length
        }
        for (span in suffixEdge) text.setSpan(span.span, offset, offset + span.end - patch.oldEnd, span.flags)
    }

    internal fun noteSelection(start: Int, end: Int) {
        if (start < 0 || end < 0 || suppress) return
        selection = DocumentSelection(start, end)
        // Format controls observe the published endpoints and read the accepted session off-main.
        // Update the session first, otherwise a fast observer can compute the previous selection.
        if (generation == lastGeneration) session.updateSelection(selection)
        mutableState.value = mutableState.value.copy(selecting = start != end, selectionAnchor = start, selectionFocus = end)
    }
    internal fun clearReadingSelection() {
        if (!editing) view?.let { host ->
            host.setSelection(host.selectionEnd.coerceIn(0, host.documentLength))
            host.clearFocus()
        }
    }
    internal fun changeReadingTools(trigger: ReadingToolsTrigger) {
        val current = mutableState.value
        if (editing || (current.readingToolsChange?.expanded ?: true) == trigger.expanded) return
        current.readingToolsChange?.cancel("superseded")
        mutableState.value = current.copy(readingToolsChange = NoteInteractionDiagnostics.beginReadingTools(trigger))
    }
    internal fun noteScroll() {
        mutableState.value = mutableState.value.copy(scrolling = true)
        settleJob?.cancel()
        settleJob = scope.launch { delay(300); if (!mutableState.value.touchActive) mutableState.value = mutableState.value.copy(scrolling = false) }
    }
    internal fun noteTouch(active: Boolean) {
        mutableState.value = mutableState.value.copy(touchActive = active)
        if (active) settleJob?.cancel() else noteScroll()
    }
    /** Apply cache before TextView draws; after-draw only reports the accepted frame. */
    internal fun prepareDraw() { updateVisibleImages() }
    internal fun watchInsertedImage(requestId: String, version: Long, sourceOffset: Int, destination: String,
        onDrawn: () -> Unit, onResult: (Boolean) -> Unit) {
        insertedImageWatch = InsertedImageWatch(requestId, version, sourceOffset, destination, onDrawn, onResult)
    }

    internal fun stopWatchingInsertedImage(requestId: String) {
        if (insertedImageWatch?.requestId == requestId) insertedImageWatch = null
    }

    private fun displayedImage(host: NativeDocumentEditText, watch: InsertedImageWatch): NativeDocumentSpans.OwnedAtomic? {
        if (view !== host || !host.hasWindowFocus() || session.version != watch.version ||
            displayedProjection !== session.projection) return null
        // Source offset disambiguates repeated insertions referencing the same asset or bitmap.
        val at = displayedProjection.projectedOffset(watch.offset)
        val span = visibleImageSpans.firstOrNull { host.text.getSpanStart(it) == at && it.node.destination == watch.destination }
            ?: return null
        val layout = host.layout ?: return null
        val line = layout.getLineForOffset(at)
        val height = host.height - host.totalPaddingTop - host.totalPaddingBottom
        return span.takeIf { height > 0 && layout.getLineBottom(line) > host.scrollY && layout.getLineTop(line) < host.scrollY + height }
    }

    internal fun noteDraw(canvas: android.graphics.Canvas) {
        onDraw?.invoke(mutableState.value.acceptedVersion, generation)
        val host = view ?: return
        val watch = insertedImageWatch ?: return
        if (watch.queuedFrame) return
        val span = displayedImage(host, watch) ?: return
        if (!span.imageFailed && (span.bitmap == null || !span.bitmapDrawn)) return
        watch.queuedFrame = true
        val completed = Runnable {
            if (insertedImageWatch === watch) {
                watch.queuedFrame = false
                if (displayedImage(host, watch) === span) {
                    if (span.imageFailed) watch.onResult(false)
                    else if (span.bitmap != null && span.bitmapDrawn) watch.onResult(true)
                }
            }
        }
        if (!span.imageFailed) watch.onDrawn()
        if (span.imageFailed || !canvas.isHardwareAccelerated || !host.viewTreeObserver.isAlive) host.post(completed)
        else {
            // Schedule a traversal containing the recorded bitmap, even if this draw's
            // frame callback snapshot was taken before TextView's display list recorded it.
            host.viewTreeObserver.registerFrameCommitCallback { host.post(completed) }
            host.postInvalidateOnAnimation()
        }
    }

    private fun publishImage(host: NativeDocumentEditText, span: NativeDocumentSpans.OwnedAtomic, image: android.graphics.Bitmap) {
        if (span.bitmap === image) return
        val text = host.text
        val start = text.getSpanStart(span)
        val end = text.getSpanEnd(span)
        if (start < 0 || end <= start) return
        val flags = text.getSpanFlags(span)
        host.protectImageReflowViewport()
        span.bitmap = image
        // TextView's hardware text render nodes cache ReplacementSpan.draw results.
        // Mutating a plain Kotlin bitmap field + View.invalidate leaves that display
        // list valid. A bounded span notification invalidates text/metric caches too.
        host.beginBatchEdit()
        try {
            text.removeSpan(span)
            text.setSpan(span, start, end, flags)
        } finally { host.endBatchEdit() }
        host.traceViewport("request_layout", ScrollCause.ImageRequestedLayout)
        host.requestLayout()
        host.postInvalidateOnAnimation()
    }
    private fun updateVisibleImages() {
        val host = view ?: return
        val resolver = resolveImage ?: run { visibleImageSpans = emptyList(); return }
        val layout = host.layout ?: run { visibleImageSpans = emptyList(); return }
        val startLine = layout.getLineForVertical(host.scrollY.coerceAtLeast(0))
        val endLine = layout.getLineForVertical((host.scrollY + host.height).coerceAtLeast(0))
        val visibleStart = layout.getLineStart(startLine); val visibleEnd = layout.getLineEnd(endLine)
        val visible = host.text.getSpans(visibleStart, visibleEnd, NativeDocumentSpans.OwnedAtomic::class.java).filter { it.node.kind == "image" }
        for (span in visibleImageSpans) if (span !in visible) {
            span.bitmap = null
        }
        visibleImageSpans = visible
        val width = (host.width - host.totalPaddingLeft - host.totalPaddingRight).coerceAtLeast(1)
        visible.forEach { span ->
            span.availableWidth = width
            val destination = span.node.destination ?: return@forEach
            val key = "$destination@$width"
            val cached = imageCache.get(key)
            if (cached != null) { publishImage(host, span, cached); return@forEach }
            if (span.imageFailed) return@forEach
            if (!requestedImages.add(key)) return@forEach
            val traceId = ++imageDecodeTraceId
            val token = session.sessionId
            scope.launch(Dispatchers.Main.immediate) {
                val image = try {
                    imageSemaphore.acquire()
                    try {
                        Trace.beginAsyncSection("NoteImage.decode", traceId)
                        try { withContext(Dispatchers.IO) { resolver(destination, width) } }
                        finally { Trace.endAsyncSection("NoteImage.decode", traceId) }
                    }
                    finally { imageSemaphore.release() }
                }
                catch (error: kotlinx.coroutines.CancellationException) { throw error }
                catch (_: Exception) { null }
                finally { requestedImages.remove(key) }
                if (disposed || session.sessionId != token || resolveImage !== resolver) return@launch
                if (image != null && image.allocationByteCount <= 12 * 1024 * 1024) {
                    imageCache.put(key, image)
                    if (view === host) {
                        visibleImageSpans.asSequence().filter { it.node.destination == destination && it.availableWidth == width }
                            .forEach { publishImage(host, it, image) }
                        host.postInvalidateOnAnimation()
                    }
                } else if (view === host) {
                    visibleImageSpans.asSequence().filter { it.node.destination == destination && it.availableWidth == width }
                        .forEach { failed ->
                            failed.imageFailed = true
                            host.invalidateAtomicPaint(failed)
                        }
                    host.postInvalidateOnAnimation()
                }
            }
        }
    }
    internal fun noteBlockedInputBoundary(stage: String) {
        if (inputBoundaries.add(stage)) inputTrace?.invoke(stage, null, "accepted_generation=$lastGeneration;buffer_generation=$generation")
    }

    private fun rejectInput(reason: String, message: String) {
        if (inputTrace == null) {
            inputBoundaries.clear()
            inputTrace = NoteInteractionDiagnostics.beginRejectedInput().also {
                it("rejected", null, "$reason;accepted_generation=$lastGeneration;buffer_generation=$generation")
            }
        }
        fail(message)
    }
    private fun fail(message: String) { mutableState.value = mutableState.value.copy(error = message, pending = false) }
    fun dispose() {
        cancelHeadingIntents()
        disposed = true; settleJob?.cancel(); queue.close(); worker.cancel()
        while (true) {
            val pendingWork = queue.tryReceive().getOrNull() ?: break
            when (pendingWork) {
                is Work.Command -> pendingWork.answer.complete(SessionResult.Rejected("native-worker-closed"))
                is Work.Barrier -> pendingWork.answer.complete(false)
                else -> Unit
            }
        }
        imageCache.evictAll(); view?.bridge = null; view = null
    }
    private fun inputManager(context: Context) = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager

    private data class PendingMutation(var start: Int, var removed: String, var inserted: String,
        val before: DocumentSelection, val fromGeneration: Long)
    private sealed interface Work {
        data class Input(val start: Int, val removed: String, val inserted: String,
            val before: DocumentSelection, val after: DocumentSelection,
            val fromGeneration: Long, val toGeneration: Long) : Work
        data class Barrier(val answer: CompletableDeferred<Boolean>) : Work
        data class Replay(val undo: Boolean) : Work
        data class ToggleHeading(val intent: HeadingIntent) : Work
        data object Refresh : Work
        data class RefreshImage(val before: DocumentProjection, val result: SessionResult.Applied?) : Work
        data class Command(val command: DocumentFormatCommand, val selection: DocumentSelection,
            val allowBarrier: Boolean, val answer: CompletableDeferred<SessionResult>, val headingInput: NoteHeadingInput?,
            val targetVersion: Long?) : Work
    }
}
