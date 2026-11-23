package com.unarchive.android.editor.native

import android.content.Context
import android.os.Bundle
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityEvent
import android.graphics.Canvas
import android.graphics.Rect
import android.view.WindowInsets
import android.view.View
import android.view.ViewStructure
import android.text.Editable
import android.text.InputType
import android.text.Selection
import android.text.Spanned
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.UpdateAppearance
import android.text.TextWatcher
import android.text.method.KeyListener
import android.util.AttributeSet
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.SurroundingText
import android.view.inputmethod.TextSnapshot
import android.view.inputmethod.TextAttribute
import androidx.annotation.RequiresApi
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.BaseInputConnection
import android.widget.EditText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.viewinterop.AndroidView
import com.unarchive.android.editor.NoteHeadingInput
import com.unarchive.android.editor.ReadingToolsTrigger

class NativeDocumentEditText(context: Context, attrs: AttributeSet? = null) : EditText(context, attrs) {
    internal var bridge: NativeEditorBridge? = null
    private var headingDisclosure: NativeHeadingDisclosure? = null
    private val taskTargets by lazy(LazyThreadSafetyMode.NONE) { NativeTaskTargets(this) }
    private var taskDelegatingTouch = false
    internal val taskTickMotion = NativeTaskTickMotion(this)
    internal fun taskCheckboxBounds(): List<android.graphics.RectF> = taskTargets.visible().map { it.bounds }
    internal fun reportTaskChanged(start: Int, checked: Boolean) {
        taskTickMotion.changed(start, checked)
        if (getAccessibilityNodeProvider() != null) taskTargets.reportChanged(start, checked)
    }

    override fun getAccessibilityNodeProvider(): android.view.accessibility.AccessibilityNodeProvider? =
        if (bridge?.editing == true && resumePreview == null && ink.taskTouchPx > 0) taskTargets.provider
        else super.getAccessibilityNodeProvider()

    override fun dispatchHoverEvent(event: MotionEvent): Boolean =
        (bridge?.editing == true && resumePreview == null && taskTargets.hover(event)) || super.dispatchHoverEvent(event)

    internal fun configureHeadingMotion(duration: Long) {
        (headingDisclosure ?: NativeHeadingDisclosure(this).also { headingDisclosure = it }).duration = duration
    }
    internal fun dismissHeadingDisclosure() { headingDisclosure?.clear() }
    internal fun headingTriangleBounds() = headingDisclosure?.arrowBounds()?.let { android.graphics.RectF(it) }
    internal fun headingTriangleAngle() = headingDisclosure?.displayedAngle
    internal fun beginHeadingIntent(id: Long, collapse: Boolean) { headingDisclosure?.beginIntent(id, collapse) }
    internal fun headingMotionFrame() = headingDisclosure?.motionFrame
    internal fun settleHeadingIntent(id: Long) { headingDisclosure?.settleIntent(id) }
    internal val editingKeyListener: KeyListener
    internal var ink = NativeDocumentSpans.Ink()
    internal var onDocumentDraw: (() -> Unit)? = null
    internal var onEditingBodyTap: (() -> Unit)? = null
    private var connection: InputConnection? = null
    private var extractedTextMonitor: ExtractedTextRequest? = null
    private var extractedTextUpdatePosted = false
    private var layoutTailTransition: Pair<Boolean, Boolean>? = null
    private val documentBuffer: NativeDocumentBuffer get() = text as NativeDocumentBuffer
    internal val documentLength: Int get() = (text as? NativeDocumentBuffer)?.documentLength ?: length()
    internal val hasMeasurementTail: Boolean get() = (text as? NativeDocumentBuffer)?.hasMeasurementTail == true
    internal fun documentText(): CharSequence = if (hasMeasurementTail) text.subSequence(0, documentLength) else text

    internal fun replaceLayoutText(start: Int, end: Int, value: CharSequence, withMeasurementTail: Boolean,
        stableSuffix: Boolean = false) {
        layoutTailTransition = hasMeasurementTail to withMeasurementTail
        try { documentBuffer.replaceLayoutText(start, end, value, withMeasurementTail, stableSuffix && transformationMethod == null) }
        finally { layoutTailTransition = null }
    }

    internal fun enableLocalNativeInput() {
        documentBuffer.onNativeSuffixMoved = { from: Int ->
            // TextWatcher has already shifted layout. Invalidate its cached draw
            // blocks once, after the native replacement has stopped notifying watchers.
            if (transformationMethod == null) invalidateReflowedText(from)
        }.takeIf { transformationMethod == null }
    }

    internal fun revealImageLineIfClipped(offset: Int) {
        val current = layout ?: return
        if (offset !in 0 until documentLength || bodyOwnsViewport()) return
        val line = current.getLineForOffset(offset)
        val top = current.getLineTop(line)
        val bottom = current.getLineBottom(line)
        val area = height - totalPaddingTop - totalPaddingBottom
        if (area <= 0 || (top >= scrollY && bottom <= scrollY + area)) return
        val target = (top - area / 8).coerceIn(0, bodyScrollMaximum())
        if (target != scrollY) scrollFrom(ScrollCause.Reveal, target)
    }

    internal fun invalidateAtomicPaint(span: NativeDocumentSpans.OwnedAtomic) {
        val start = text.getSpanStart(span)
        val end = text.getSpanEnd(span)
        if (start < 0 || end <= start) return
        val marker = object : CharacterStyle(), UpdateAppearance { override fun updateDrawState(tp: TextPaint) = Unit }
        text.setSpan(marker, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.removeSpan(marker)
    }

    internal fun invalidateReflowedText(start: Int) {
        // Plain View.invalidate does not discard Editor's cached text display lists.
        // A draw-only span notification invalidates all moved downstream glyphs without
        // replacing the Editable, reshaping it again, or disabling hardware rendering.
        if (start !in 0 until length()) return
        val redraw = object : CharacterStyle(), UpdateAppearance {
            override fun updateDrawState(tp: TextPaint) = Unit
        }
        text.setSpan(redraw, start, length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.removeSpan(redraw)
    }

    // Optional instrumentation observer; no content, event storage or logging in production.
    internal var onImeDeleteProtocol: ((kind: String, first: Int, second: Int, flags: Int, composing: Boolean) -> Unit)? = null
    private var touchX = 0f
    private var touchY = 0f
    private var horizontalNode: NativeDocumentSpans.OwnedAtomic? = null
    private var horizontalDrag = false
    private val bodyScroller = android.widget.OverScroller(context)
    private val touchConfiguration = android.view.ViewConfiguration.get(context)
    private var bodyVelocity: android.view.VelocityTracker? = null
    private var bodyDownX = 0f
    private var bodyDownY = 0f
    private var bodyDownScroll = 0
    private var readingDrag = false
    private var editingDragSelection: Pair<Int, Int>? = null
    // Ownership survives UP. Image metrics and TextView pre-draw can arrive
    // after the gesture; only a new editing/selection action hands it back.
    private var browsingSelection: Pair<Int, Int>? = null
    private var lastEditingMotionAt = 0L
    private var lastEditingMotionY = 0f
    private var flingInEditing = false
    private var flingDirection = 0
    private var inTextViewLayout = false
    private var readingToolsSwipeStartY = 0f
    private var readingToolsSingleFinger = false
    private val readingToolsSwipeThreshold = 24f * resources.displayMetrics.density
    private var preserveCaretOnScrollRelease = false
    private var bodyVerticalDrag = false
    private var imageReflowCaret: Int? = null
    private var inTextViewPreDraw = false
    private var traceCause = ScrollCause.Unattributed
    private var traceGesture = 0
    private var traceDownX = 0f
    private var traceDownY = 0f
    private var traceLastX = 0f
    private var traceLastY = 0f
    private var traceExpectedScroll = 0
    private val traceJumpThreshold = (40 * resources.displayMetrics.density).toInt().coerceAtLeast(1)
    private data class HeadingViewport(val offset: Int, val lineFraction: Float)
    // A fold changes presentation, not where the user asked to edit. Hold
    // against deferred TextView caret-follow until new input or navigation.
    private var headingViewportSelection: Pair<Int, Int>? = null
    private var headingViewport: HeadingViewport? = null
    private var headingViewportObserver: android.view.ViewTreeObserver? = null
    private val headingViewportListener = object : android.view.ViewTreeObserver.OnPreDrawListener {
        override fun onPreDraw(): Boolean {
            headingViewportObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
            headingViewportObserver = null
            headingViewport?.let(::applyHeadingViewport)
            headingViewport = null
            return true
        }
    }

    internal fun restoreHeadingViewport(offset: Int, lineFraction: Float) {
        clearHeadingViewport()
        if (flingDirection != 0) finishBodyFling("fling_interrupted") // Old absolute layout coordinates.
        val anchor = HeadingViewport(offset, lineFraction)
        headingViewportSelection = selectionStart to selectionEnd
        headingViewport = anchor
        applyHeadingViewport(anchor)
        headingViewportObserver = viewTreeObserver.also { it.addOnPreDrawListener(headingViewportListener) }
    }

    internal fun clearHeadingViewport() {
        headingViewportSelection = null
        headingViewport = null
        headingViewportObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(headingViewportListener)
        headingViewportObserver = null
    }

    private fun applyHeadingViewport(anchor: HeadingViewport) {
        val layout = layout ?: return
        val line = layout.getLineForOffset(anchor.offset.coerceIn(0, minOf(documentLength, layout.text.length)))
        val lineTop = layout.getLineTop(line)
        val y = (lineTop + (layout.getLineBottom(line) - lineTop) * anchor.lineFraction).toInt()
            .coerceIn(0, bodyScrollMaximum())
        if (y != scrollY) scrollFrom(ScrollCause.HeadingViewport, y)
    }

    private var panelViewport: Int? = null
    private var panelViewportFrames = 0
    private var panelViewportObserver: android.view.ViewTreeObserver? = null
    private val panelViewportListener = android.view.ViewTreeObserver.OnPreDrawListener {
        panelViewport?.let { y ->
            // A Dialog can still own window focus when its close event reaches
            // this View. Wait for that handoff before counting stable frames.
            if (hasWindowFocus()) {
                scrollFrom(ScrollCause.PanelRestore, y)
                if (--panelViewportFrames <= 0) clearPanelViewport()
                else postInvalidateOnAnimation()
            }
        }
        true
    }

    internal fun restorePanelViewport(y: Int) {
        stopBodyFling()
        clearPanelViewport()
        panelViewport = y
        panelViewportFrames = 2
        clearFocus()
        // TextView only registers its own onPreDraw for selected operations.
        // Invalidating alone therefore cannot schedule our viewport restoration.
        panelViewportObserver = viewTreeObserver.also { it.addOnPreDrawListener(panelViewportListener) }
        postInvalidateOnAnimation()
    }

    private fun clearPanelViewport() {
        panelViewport = null
        panelViewportObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(panelViewportListener)
        panelViewportObserver = null
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        withScrollCause(ScrollCause.WindowFocus) { super.onWindowFocusChanged(hasWindowFocus) }
        traceViewport("window_focus", ScrollCause.WindowFocus)
        if (!hasWindowFocus) stopBodyFling()
        if (hasWindowFocus && panelViewport != null) postInvalidateOnAnimation()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible) headingDisclosure?.finishInvisibleMotion()
    }

    override fun onDetachedFromWindow() {
        dismissHeadingDisclosure()
        clearHeadingViewport()
        imageReflowCaret = null
        browsingSelection = null
        editingDragSelection = null
        stopBodyFling()
        clearPanelViewport()
        super.onDetachedFromWindow()
    }

    init {
        setEditableFactory(NativeDocumentBuffer.Factory)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        editingKeyListener = keyListener
        gravity = Gravity.TOP or Gravity.START
        textSize = 17f
        val density = resources.displayMetrics.density
        setPadding((20 * density).toInt(), 0, (20 * density).toInt(), (12 * density).toInt())
        setSingleLine(false); setHorizontallyScrolling(false); setTextIsSelectable(true)
        isVerticalScrollBarEnabled = true
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
        // Platform history is disabled through the XML-equivalent constructor attribute below.
        customSelectionActionModeCallback = null
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                imageReflowCaret = null
                clearHeadingViewport()
                yieldEditingBrowseViewport()
                if (s != null) bridge?.beforeMutation(s, start, count)
            }
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { if (s != null) bridge?.onMutation(s, start, before, count) }
            override fun afterTextChanged(s: Editable?) {
                bridge?.scheduleDispatch()
                scheduleExtractedTextUpdate()
            }
        })
    }
    override fun setSelection(start: Int, stop: Int) = super.setSelection(start.coerceAtMost(documentLength), stop.coerceAtMost(documentLength))
    override fun setSelection(index: Int) = setSelection(index, index)

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        if (hasMeasurementTail && (selStart > documentLength || selEnd > documentLength)) {
            Selection.setSelection(text, selStart.coerceIn(0, documentLength), selEnd.coerceIn(0, documentLength))
            return
        }
        headingViewportSelection?.let { if (it.first != selStart || it.second != selEnd) clearHeadingViewport() }
        browsingSelection?.let { if (it.first != selStart || it.second != selEnd) yieldEditingBrowseViewport() }
        editingDragSelection?.let { if (it.first != selStart || it.second != selEnd) editingDragSelection = null }
        if (imageReflowCaret != selStart || selStart != selEnd) imageReflowCaret = null
        super.onSelectionChanged(selStart, selEnd)
        bridge?.noteSelection(selStart, selEnd)
        traceViewport("selection")
    }
    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        imageReflowCaret = null
        if (bridge != null) {
            clearHeadingViewport()
            yieldEditingBrowseViewport()
        }
        withScrollCause(ScrollCause.FocusChange) { super.onFocusChanged(focused, direction, previouslyFocusedRect) }
        traceViewport("view_focus", ScrollCause.FocusChange)
    }
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val before = scrollY
        inTextViewLayout = true
        try { withScrollCause(ScrollCause.FrameworkLayout) { super.onLayout(changed, left, top, right, bottom) } }
        finally { inTextViewLayout = false }
        traceViewport("layout", ScrollCause.FrameworkLayout, before)
    }
    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets =
        super.onApplyWindowInsets(insets).also { traceViewport("insets", ime = insets.isVisible(WindowInsets.Type.ime())) }

    // EditText may call overrides during construction (before a bridge is attached).
    private inline fun <T> withScrollCause(cause: ScrollCause, action: () -> T): T {
        if (bridge == null || !NoteScrollDiagnostics.isRecording()) return action()
        val previous = traceCause
        traceCause = cause
        return try { action() } finally { traceCause = previous }
    }

    internal fun scrollFrom(cause: ScrollCause, y: Int) {
        if (cause == ScrollCause.Reveal || cause == ScrollCause.PanelRestore || cause == ScrollCause.Reattach) {
            clearHeadingViewport()
            yieldEditingBrowseViewport()
        }
        if (cause != ScrollCause.ReadingFling && cause != ScrollCause.EditingFling) imageReflowCaret = null
        withScrollCause(cause) { scrollTo(0, y) }
    }

    internal fun isCaretLineVisible(currentLayout: android.text.Layout?, offset: Int): Boolean {
        if (currentLayout == null || offset !in 0..currentLayout.text.length) return false
        val line = currentLayout.getLineForOffset(offset)
        val visibleHeight = height - totalPaddingTop - totalPaddingBottom
        return visibleHeight > 0 && currentLayout.getLineBottom(line) > scrollY &&
            currentLayout.getLineTop(line) < scrollY + visibleHeight
    }

    /** A structural Enter may add a line below the old scroll limit. Do not restore an anchor that hides it. */
    internal fun keepEnterCaretVisible(anchorY: Int, offset: Int): Boolean {
        val currentLayout = layout ?: return false
        val visibleHeight = height - totalPaddingTop - totalPaddingBottom
        if (visibleHeight <= 0 || !isFocused || !isCursorVisible || bodyOwnsViewport() ||
            selectionStart != offset || selectionEnd != offset || offset !in 0..currentLayout.text.length) return false
        val line = currentLayout.getLineForOffset(offset)
        val top = currentLayout.getLineTop(line)
        val bottom = currentLayout.getLineBottom(line)
        val minY = (bottom - visibleHeight).coerceAtMost(top)
        val y = anchorY.coerceIn(minY, top).coerceIn(0, bodyScrollMaximum())
        if (y != scrollY) scrollFrom(ScrollCause.EnterCaret, y)
        return true
    }

    private fun bodyOwnsViewport(): Boolean =
        (bodyVerticalDrag && bridge?.state?.value?.touchActive == true) || !bodyScroller.isFinished

    /** A metric span refresh may queue TextView's own caret reveal on the next traversal. */
    internal fun protectImageReflowViewport() {
        val caret = selectionStart
        val currentLayout = layout ?: return
        if (!bodyOwnsViewport() || caret !in 0..length() || caret != selectionEnd || currentLayout.lineCount == 0) return
        val line = currentLayout.getLineForOffset(caret)
        val visibleHeight = height - totalPaddingTop - totalPaddingBottom
        if (visibleHeight > 0 && (currentLayout.getLineBottom(line) <= scrollY ||
                currentLayout.getLineTop(line) >= scrollY + visibleHeight)) {
            imageReflowCaret = caret
        }
    }

    override fun onPreDraw(): Boolean {
        // Always run TextView's bookkeeping (registration, layout, Editor cursors).
        inTextViewPreDraw = true
        return try { super.onPreDraw() } finally { inTextViewPreDraw = false }
    }

    override fun bringPointIntoView(offset: Int): Boolean {
        if (headingViewportSelection != null && (inTextViewLayout || inTextViewPreDraw)) return false
        val held = browsingSelection
        if ((inTextViewPreDraw || inTextViewLayout) && bridge?.editing == true && held != null &&
            held.first == selectionStart && held.second == selectionEnd && (offset == held.first || offset == held.second)) {
            traceViewport("caret_follow_suppressed", ScrollCause.BodyViewportCaretFollow)
            return false
        }
        if (inTextViewPreDraw && imageReflowCaret == offset && selectionStart == offset && selectionEnd == offset) {
            // A focused editor can ask twice: during image layout and again on
            // the next MOVE. Keep the unchanged caret from taking control until
            // this drag/fling ends; let one pending reveal drain on release.
            if (!bodyOwnsViewport()) imageReflowCaret = null
            traceViewport("caret_follow_suppressed", ScrollCause.ImageLayoutCaretFollow)
            return false
        }
        return if (inTextViewPreDraw) withScrollCause(ScrollCause.FrameworkCaretReveal) { super.bringPointIntoView(offset) }
        else super.bringPointIntoView(offset)
    }

    internal fun traceViewport(event: String, cause: ScrollCause? = null, before: Int = scrollY,
                               dx: Int? = null, dy: Int? = null, ime: Boolean? = null, velocityY: Int? = null) {
        val native = bridge ?: return
        if (!NoteScrollDiagnostics.isRecording()) return
        val currentLayout = layout
        val line = currentLayout?.takeIf { it.lineCount > 0 }
            ?.getLineForVertical((scrollY - totalPaddingTop).coerceAtLeast(0))
        val origin = cause ?: traceCause
        val direction = traceExpectedScroll.takeIf { it != 0 && native.state.value.touchActive }
            ?: flingDirection.takeIf { !bodyScroller.isFinished && it != 0 }
        val stackReason = if (event == "scroll") {
            NoteScrollDiagnostics.stackReason(scrollY - before, height, direction ?: 0, traceJumpThreshold)
        } else null
        // Only fixed code locations; no source text, offsets from arguments, or I/O.
        val stack = if (stackReason != null) {
            Throwable().stackTrace.asSequence().drop(1).take(9)
                .joinToString(";") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
        } else null
        NoteScrollDiagnostics.record(ScrollSample(event, origin, System.identityHashCode(this), traceGesture,
            before, scrollY, width, height, currentLayout?.height, line,
            line?.let { native.viewportSourceOffset(currentLayout.getLineStart(it)) }, selectionStart, selectionEnd,
            native.state.value.acceptedVersion, native.editing, hasFocus(), hasWindowFocus(),
            ime ?: rootWindowInsets?.isVisible(WindowInsets.Type.ime()), dx, dy, stack, direction, stackReason,
            velocityY, browsingSelection != null))
    }
    override fun moveCursorToVisibleOffset(): Boolean {
        // ArrowKeyMovementMethod tries to relocate the caret on the UP of a
        // body scroll. Handle drags operate in the Editor's own popup and do
        // not go through this body-release path.
        if (preserveCaretOnScrollRelease) return false
        return super.moveCursorToVisibleOffset()
    }
    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        if (t != oldt) {
            traceViewport("scroll", before = oldt)
            bridge?.noteScroll()
        }
    }
    private var resumePreview: ((Int?) -> Unit)? = null
    private var bodyTap = false
    private var bodyTapDownX = 0f
    private var bodyTapDownY = 0f
    private var wasLongClickable = true

    internal fun setQuickPreview(onResume: ((Int?) -> Unit)?) {
        val changed = (resumePreview == null) != (onResume == null)
        resumePreview = onResume
        if (!changed) return
        bodyTap = false
        if (onResume != null) {
            dismissHeadingDisclosure()
            wasLongClickable = isLongClickable
            isLongClickable = false
            showSoftInputOnFocus = false
            isCursorVisible = false
            cancelLongPress()
            clearFocus()
        } else {
            isLongClickable = wasLongClickable
            showSoftInputOnFocus = bridge?.editing == true
            isCursorVisible = bridge?.editing == true
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (hasMeasurementTail) info.text = documentText()
        if (resumePreview == null) headingDisclosure?.addActions(info)
        if (resumePreview != null) info.addAction(AccessibilityNodeInfo.AccessibilityAction(
            AccessibilityNodeInfo.ACTION_CLICK, "继续编辑笔记"))
    }

    override fun sendAccessibilityEventUnchecked(event: AccessibilityEvent) {
        // TextView populates TYPE_VIEW_TEXT_CHANGED from the raw Editable.
        val tailBefore = layoutTailTransition?.first ?: hasMeasurementTail
        val tailAfter = layoutTailTransition?.second ?: hasMeasurementTail
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            if (tailBefore) event.beforeText = event.beforeText?.let(::withoutMeasurementCell)
            if (tailBefore != tailAfter) {
                if (tailBefore) event.removedCount = (event.removedCount - 1).coerceAtLeast(0)
                else event.addedCount = (event.addedCount - 1).coerceAtLeast(0)
                if (event.removedCount == 0 && event.addedCount == 0) return
            }
        }
        if (tailAfter) {
            for (index in event.text.indices) {
                if (android.text.TextUtils.equals(event.text[index], text)) event.text[index] = withoutMeasurementCell(event.text[index])
            }
            if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED) event.itemCount = length() - 1
        }
        super.sendAccessibilityEventUnchecked(event)
    }

    override fun onProvideStructure(structure: ViewStructure) {
        super.onProvideStructure(structure)
        if (hasMeasurementTail) structure.setText(documentText(), selectionStart, selectionEnd)
    }

    override fun onProvideAutofillStructure(structure: ViewStructure, flags: Int) {
        super.onProvideAutofillStructure(structure, flags)
        if (hasMeasurementTail) structure.setText(documentText(), selectionStart, selectionEnd)
    }

    override fun getAutofillValue(): android.view.autofill.AutofillValue? {
        val value = super.getAutofillValue()
        return if (hasMeasurementTail && value?.isText == true) android.view.autofill.AutofillValue.forText(documentText()) else value
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (resumePreview == null && headingDisclosure?.performAction(action) == true) return true
        if (action == AccessibilityNodeInfo.ACTION_CLICK) resumePreview?.let { it(null); return true }
        if (action == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT.id && hasMeasurementTail &&
            isEnabled && bridge?.editing == true) {
            // TextView would replace the Editable wholesale, exposing the old private
            // cell as deleted user text. Keep the same logical replacement path as IME.
            val replacement = arguments?.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE) ?: ""
            text.replace(0, documentLength, replacement)
            setSelection(documentLength)
            return true
        }
        return super.performAccessibilityAction(action, arguments)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val resume = resumePreview
        if (action == MotionEvent.ACTION_DOWN && flingDirection != 0) stopBodyFling()
        if (action == MotionEvent.ACTION_DOWN) taskDelegatingTouch = false
        if (taskDelegatingTouch) return onDocumentTouch(event).also {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) taskDelegatingTouch = false
        }
        if (taskTargets.touch(event, !selectionGesture(event)) { down, move ->
                taskDelegatingTouch = true
                onDocumentTouch(down)
                onDocumentTouch(move)
            }) {
            bodyTap = false
            return true
        }
        if (headingDisclosure?.touch(event, resume == null && !selectionGesture(event) &&
                bridge?.hasRejectedInput == false, allowTitleTap = !hasSelection()) == true) {
            bodyTap = false
            return true
        }
        if (action == MotionEvent.ACTION_DOWN) clearHeadingViewport()
        if (resume != null || (bridge?.editing == true && onEditingBodyTap != null)) when (action) {
            MotionEvent.ACTION_DOWN -> {
                bodyTap = !selectionGesture(event)
                bodyTapDownX = event.x; bodyTapDownY = event.y
            }
            MotionEvent.ACTION_MOVE -> if (event.pointerCount != 1 ||
                kotlin.math.abs(event.x - bodyTapDownX) > touchConfiguration.scaledTouchSlop ||
                kotlin.math.abs(event.y - bodyTapDownY) > touchConfiguration.scaledTouchSlop) bodyTap = false
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> bodyTap = false
            MotionEvent.ACTION_UP -> if (bodyTap) {
                bodyTap = false
                val shortTap = event.eventTime - event.downTime < android.view.ViewConfiguration.getLongPressTimeout()
                if (resume != null) {
                    // Cancel the native gesture; the route chooses whether to use the tap or the retained caret.
                    val cancel = MotionEvent.obtain(event)
                    try { cancel.action = MotionEvent.ACTION_CANCEL; onDocumentTouch(cancel) } finally { cancel.recycle() }
                    if (shortTap && !bodyVerticalDrag && !horizontalDrag && scrollY == bodyDownScroll) {
                        resume(getOffsetForPosition(event.x, event.y).coerceIn(0, documentLength))
                    }
                    return true
                }
                // Give up the dock before TextView positions the caret and requests the IME on UP.
                if (shortTap && !selectionGesture(event) && scrollY == bodyDownScroll && !bodyVerticalDrag && !horizontalDrag &&
                    kotlin.math.abs(event.x - bodyTapDownX) <= touchConfiguration.scaledTouchSlop &&
                    kotlin.math.abs(event.y - bodyTapDownY) <= touchConfiguration.scaledTouchSlop) onEditingBodyTap?.invoke()
            }
        }
        if (!NoteScrollDiagnostics.isRecording()) return onDocumentTouch(event)
        if (action == MotionEvent.ACTION_DOWN) {
            traceGesture++
            traceDownX = event.x; traceDownY = event.y
            traceLastX = event.x; traceLastY = event.y
            traceExpectedScroll = 0
        } else if (action == MotionEvent.ACTION_MOVE && event.pointerCount == 1) {
            val dx = event.x - traceLastX; val dy = event.y - traceLastY
            val totalY = kotlin.math.abs(event.y - traceDownY)
            if (totalY > touchConfiguration.scaledTouchSlop && totalY > kotlin.math.abs(event.x - traceDownX) &&
                kotlin.math.abs(dy) > kotlin.math.abs(dx)) {
                traceExpectedScroll = if (dy < 0f) 1 else -1
            }
            traceLastX = event.x; traceLastY = event.y
        } else if (event.pointerCount != 1 || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            traceExpectedScroll = 0
        }
        val stage = when (action) {
            MotionEvent.ACTION_DOWN -> "touch_down"
            MotionEvent.ACTION_MOVE -> "touch_move"
            MotionEvent.ACTION_UP -> "touch_up"
            MotionEvent.ACTION_CANCEL -> "touch_cancel"
            else -> "touch_pointer"
        }
        traceViewport(stage, ScrollCause.BodyTouch, dx = (event.x - traceDownX).toInt(), dy = (event.y - traceDownY).toInt())
        return withScrollCause(ScrollCause.BodyTouch) { onDocumentTouch(event) }
    }

    private fun onDocumentTouch(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            imageReflowCaret = null
            bodyVerticalDrag = false
            stopBodyFling()
            val editing = bridge?.editing == true
            editingDragSelection = if (editing && !selectionGesture(event)) selectionStart to selectionEnd else null
            lastEditingMotionAt = 0L
            lastEditingMotionY = event.y
            bodyDownX = event.x; bodyDownY = event.y; bodyDownScroll = scrollY
            readingDrag = false
            readingToolsSwipeStartY = event.y
            readingToolsSingleFinger = true
            if (editingDragSelection != null || bridge?.editing == false && !hasSelection()) {
                bodyVelocity = android.view.VelocityTracker.obtain()
            }
            clearPanelViewport()
            bridge?.noteTouch(true)
            touchX = event.x; touchY = event.y; horizontalDrag = false
            val layout = layout
            val offset = if (layout == null) -1 else {
                val line = layout.getLineForVertical((event.y + scrollY - totalPaddingTop).toInt().coerceAtLeast(0))
                layout.getOffsetForHorizontal(line, event.x + scrollX - totalPaddingLeft)
            }
            horizontalNode = if (offset < 0) null else text.getSpans(offset, (offset + 1).coerceAtMost(length()), NativeDocumentSpans.OwnedAtomic::class.java)
                .firstOrNull { it.node.kind == "table" }
        }
        val verticalMove = event.actionMasked == MotionEvent.ACTION_MOVE && event.pointerCount == 1 &&
            kotlin.math.abs(event.y - bodyDownY) > touchConfiguration.scaledTouchSlop &&
            kotlin.math.abs(event.y - bodyDownY) > kotlin.math.abs(event.x - bodyDownX)
        if (verticalMove && !horizontalDrag) bodyVerticalDrag = true
        if (event.pointerCount != 1 || hasSelection()) readingToolsSingleFinger = false
        val editing = bridge?.editing == true
        // Track actual MOVE samples for editing. An UP at the same coordinates
        // can reset platform velocity after a short delivery gap. The timestamp
        // of the last movement separately rules out a stationary lift.
        if (!editing || event.actionMasked == MotionEvent.ACTION_DOWN ||
            event.actionMasked == MotionEvent.ACTION_MOVE && event.y != lastEditingMotionY) {
            bodyVelocity?.addMovement(event)
        }
        if (event.pointerCount != 1 || editing && selectionGesture(event) || !editing && hasSelection()) {
            editingDragSelection = null
            bodyVelocity?.recycle(); bodyVelocity = null
        } else if (verticalMove && !editing && bridge?.editing == false) {
            readingDrag = true
        }
        if (event.actionMasked == MotionEvent.ACTION_MOVE && horizontalNode != null) {
            val dx = event.x - touchX; val dy = event.y - touchY
            if (horizontalDrag || kotlin.math.abs(dx) > kotlin.math.abs(dy) + 12) {
                horizontalDrag = true
                editingDragSelection = null
                parent?.requestDisallowInterceptTouchEvent(true)
                horizontalNode!!.horizontalOffset = (horizontalNode!!.horizontalOffset - dx).coerceAtLeast(0f)
                touchX = event.x; touchY = event.y
                invalidate(); return true
            }
        }
        // Only real single-finger vertical body drags drive the tab. This runs
        // after a horizontal table drag can claim the event, never from scrollY.
        if (verticalMove && readingToolsSingleFinger && !horizontalDrag && bridge?.editing == false) {
            val travel = event.y - readingToolsSwipeStartY
            if (kotlin.math.abs(travel) >= readingToolsSwipeThreshold) {
                bridge?.changeReadingTools(if (travel > 0) ReadingToolsTrigger.BodyDown else ReadingToolsTrigger.BodyUp)
                readingToolsSwipeStartY = event.y
            }
        }
        if ((event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) && horizontalDrag) {
            bodyVelocity?.recycle(); bodyVelocity = null
            bridge?.noteTouch(false)
            horizontalNode = null; horizontalDrag = false; parent?.requestDisallowInterceptTouchEvent(false); return true
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            bridge?.noteTouch(false)
            if (event.actionMasked == MotionEvent.ACTION_UP && event.eventTime - event.downTime < 350 &&
                kotlin.math.abs(event.x - touchX) < 12 && kotlin.math.abs(event.y - touchY) < 12 && bridge?.editing == false) {
                val layout = layout
                if (layout != null) {
                    val line = layout.getLineForVertical((event.y + scrollY - totalPaddingTop).toInt().coerceAtLeast(0))
                    val offset = layout.getOffsetForHorizontal(line, event.x + scrollX - totalPaddingLeft)
                    bridge?.activateNodeAt(offset)
                }
            }
        }
        if (event.actionMasked == MotionEvent.ACTION_MOVE) bridge?.noteScroll()
        if (verticalMove && !horizontalDrag && editing && event.y != lastEditingMotionY) {
            editingDragSelection?.let {
                if (browsingSelection == null) {
                    browsingSelection = it
                    traceViewport("body_viewport_acquired", ScrollCause.BodyTouch)
                }
                lastEditingMotionAt = event.eventTime
                lastEditingMotionY = event.y
            }
        }
        val up = event.actionMasked == MotionEvent.ACTION_UP
        val end = up || event.actionMasked == MotionEvent.ACTION_CANCEL
        val editingBrowse = editing && editingDragSelection != null && lastEditingMotionAt != 0L
        val finishReadingDrag = !editing && readingDrag && bodyVelocity != null && !hasSelection()
        if (up && editing && !editingBrowse && scrollY == bodyDownScroll &&
            kotlin.math.abs(event.y - bodyDownY) <= touchConfiguration.scaledTouchSlop &&
            kotlin.math.abs(event.x - bodyDownX) <= touchConfiguration.scaledTouchSlop) yieldEditingBrowseViewport()
        preserveCaretOnScrollRelease = up && editing && (scrollY != bodyDownScroll || bodyVerticalDrag)
        val handled = try {
            if (up && (editingBrowse || finishReadingDrag)) {
                // Keep the real UP for velocity, but end the framework touch as
                // a drag rather than running tap/selection/IME behavior on UP.
                val cancel = MotionEvent.obtain(event)
                try {
                    cancel.action = MotionEvent.ACTION_CANCEL
                    super.onTouchEvent(cancel)
                    traceViewport(if (editing) "editing_drag_release" else "reading_drag_release", ScrollCause.BodyTouch)
                    true
                } finally { cancel.recycle() }
            } else super.onTouchEvent(event)
        } finally { preserveCaretOnScrollRelease = false }
        if (end) {
            val velocity = bodyVelocity
            bodyVelocity = null
            editingDragSelection = null
            if (velocity != null) {
                try {
                    if (up && (editingBrowse || finishReadingDrag) && scrollY != bodyDownScroll) {
                        velocity.computeCurrentVelocity(1000, touchConfiguration.scaledMaximumFlingVelocity.toFloat())
                        val speed = -velocity.yVelocity.toInt()
                        val minimum = if (editing) maxOf(touchConfiguration.scaledMinimumFlingVelocity,
                            (320 * resources.displayMetrics.density).toInt()) else touchConfiguration.scaledMinimumFlingVelocity
                        val recent = !editing || event.eventTime - lastEditingMotionAt <= 80
                        val maximum = bodyScrollMaximum()
                        val canMove = (speed > 0 && scrollY < maximum) || (speed < 0 && scrollY > 0)
                        val cause = if (editing) ScrollCause.EditingFling else ScrollCause.ReadingFling
                        if (recent && kotlin.math.abs(speed) >= minimum && canMove) {
                            flingInEditing = editing
                            flingDirection = if (speed > 0) 1 else -1
                            bodyScroller.fling(0, scrollY.coerceIn(0, maximum), 0, speed, 0, 0, 0, maximum)
                            traceViewport("fling_start", cause, velocityY = speed)
                            postInvalidateOnAnimation()
                        } else if (editing) {
                            val why = when {
                                !recent -> "fling_skipped_stationary"
                                kotlin.math.abs(speed) < minimum -> "fling_skipped_slow"
                                else -> "fling_skipped_boundary"
                            }
                            traceViewport(why, cause, velocityY = speed)
                        }
                    }
                } finally { velocity.recycle() }
            }
        }
        return handled
    }

    private fun selectionGesture(event: MotionEvent): Boolean = event.metaState and KeyEvent.META_SHIFT_ON != 0 ||
        android.text.method.MetaKeyKeyListener.getMetaState(text, KeyEvent.META_SHIFT_ON) != 0

    internal fun yieldEditingBrowseViewport() {
        if (browsingSelection != null) {
            traceViewport("body_viewport_released", ScrollCause.BodyTouch)
            browsingSelection = null
        }
        if (flingInEditing) stopBodyFling()
    }

    private fun stopBodyFling() {
        finishBodyFling("fling_interrupted")
        bodyVelocity?.recycle(); bodyVelocity = null
    }

    private fun finishBodyFling(event: String) {
        if (flingDirection != 0) traceViewport(event, if (flingInEditing) ScrollCause.EditingFling else ScrollCause.ReadingFling)
        bodyScroller.abortAnimation()
        flingDirection = 0
        flingInEditing = false
    }

    private fun bodyScrollMaximum(): Int = layout?.let {
        (it.height + totalPaddingTop + totalPaddingBottom - height).coerceAtLeast(0)
    } ?: 0

    // The document wraps. Only embedded wide content owns horizontal panning.
    // TextView's caret reveal may ask to center a line with a leading margin by scrolling the whole host.
    override fun scrollTo(x: Int, y: Int) {
        // Reading TextView can run bringTextIntoView instead of caret reveal.
        if (headingViewportSelection != null && (inTextViewLayout || inTextViewPreDraw)) return
        super.scrollTo(0, y)
    }

    override fun computeScroll() {
        withScrollCause(ScrollCause.FrameworkComputeScroll) {
            super.computeScroll()
            // Some framework implementations advance their scroller without calling scrollTo().
            if (scrollX != 0) scrollTo(0, scrollY)
        }
        if (flingDirection == 0) return
        if (bridge == null || bridge?.editing != flingInEditing || !flingInEditing && hasSelection()) {
            finishBodyFling("fling_interrupted")
            return
        }
        if (bodyScroller.computeScrollOffset()) {
            // The image/layout/IME can shorten the document during a fling.
            val y = bodyScroller.currY.coerceIn(0, bodyScrollMaximum())
            scrollFrom(if (flingInEditing) ScrollCause.EditingFling else ScrollCause.ReadingFling, y)
            if (y != bodyScroller.currY || bodyScroller.isFinished) finishBodyFling("fling_end")
            else postInvalidateOnAnimation()
        } else finishBodyFling("fling_end")
    }

    private fun withoutMeasurementCell(value: CharSequence): CharSequence =
        if (value.lastOrNull() == NativeDocumentBuffer.MEASUREMENT_CELL) value.subSequence(0, value.length - 1) else value

    private fun logicalSurroundingText(result: SurroundingText): SurroundingText {
        if (!hasMeasurementTail || result.offset < 0 || result.offset + result.text.length <= documentLength) return result
        return SurroundingText(result.text.subSequence(0, documentLength - result.offset), result.selectionStart,
            result.selectionEnd, result.offset)
    }

    private fun availableAfterSelection(): Int = (documentLength - maxOf(selectionStart, selectionEnd)).coerceAtLeast(0)

    private fun scheduleExtractedTextUpdate() {
        if (extractedTextMonitor == null || extractedTextUpdatePosted) return
        extractedTextUpdatePosted = true
        post {
            extractedTextUpdatePosted = false
            val request = extractedTextMonitor ?: return@post
            val extracted = ExtractedText()
            if (extractText(request, extracted)) context.getSystemService(InputMethodManager::class.java)
                ?.updateExtractedText(this, request.token, extracted)
        }
    }

    override fun extractText(request: ExtractedTextRequest, outText: ExtractedText): Boolean {
        if (!super.extractText(request, outText)) return false
        if (hasMeasurementTail && outText.text?.length == length()) {
            outText.text = outText.text.subSequence(0, documentLength)
        }
        return true
    }

    private val imageInputBlocked get() = bridge?.imagePresentationBlocksInput == true

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        if (imageInputBlocked && event.keyCode != KeyEvent.KEYCODE_BACK) true else super.dispatchKeyEvent(event)

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        extractedTextMonitor = null
        if (hasMeasurementTail) outAttrs.setInitialSurroundingText(documentText())
        val wrapped = object : InputConnectionWrapper(base, false) {
            override fun getTextAfterCursor(n: Int, flags: Int): CharSequence? =
                super.getTextAfterCursor(if (hasMeasurementTail) n.coerceAtMost(availableAfterSelection()) else n, flags)
            override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int): SurroundingText? =
                super.getSurroundingText(beforeLength, if (hasMeasurementTail) afterLength.coerceAtMost(availableAfterSelection())
                    else afterLength, flags)?.let(::logicalSurroundingText)
            override fun takeSnapshot(): TextSnapshot? {
                if (Build.VERSION.SDK_INT < 33) return null
                val raw = super.takeSnapshot() ?: return null
                val source = raw.surroundingText
                val logical = logicalSurroundingText(source)
                return if (source === logical) raw else TextSnapshot(logical, raw.compositionStart, raw.compositionEnd, raw.cursorCapsMode)
            }
            override fun getExtractedText(request: ExtractedTextRequest, flags: Int): ExtractedText? {
                // Platform monitoring can bypass extractText() via Editor's internal partial
                // updater. Publish logical full snapshots instead of that raw stream.
                if (connection === this && flags and InputConnection.GET_EXTRACTED_TEXT_MONITOR != 0) extractedTextMonitor = request
                return super.getExtractedText(request, flags and InputConnection.GET_EXTRACTED_TEXT_MONITOR.inv())
            }
            override fun closeConnection() {
                if (connection === this) { extractedTextMonitor = null; connection = null }
                super.closeConnection()
            }
            override fun setSelection(start: Int, end: Int): Boolean =
                !imageInputBlocked && super.setSelection(start.coerceAtMost(documentLength), end.coerceAtMost(documentLength))
            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean =
                !imageInputBlocked && super.setComposingText(text, newCursorPosition).also { bridge?.scheduleDispatch() }
            override fun setComposingRegion(start: Int, end: Int): Boolean =
                !imageInputBlocked && super.setComposingRegion(start.coerceAtMost(documentLength), end.coerceAtMost(documentLength)).also { bridge?.scheduleDispatch() }
            @RequiresApi(33)
            override fun setComposingRegion(start: Int, end: Int, textAttribute: TextAttribute?): Boolean =
                !imageInputBlocked && super.setComposingRegion(start.coerceAtMost(documentLength), end.coerceAtMost(documentLength), textAttribute)
                    .also { bridge?.scheduleDispatch() }
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (imageInputBlocked) return false
                if (text?.toString() == "\n" && bridge?.hasRejectedInput == false &&
                    BaseInputConnection.getComposingSpanStart(this@NativeDocumentEditText.text) < 0) {
                    bridge?.structuralEnter(); return true
                }
                return super.commitText(text, newCursorPosition).also { bridge?.scheduleDispatch() }
            }
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (imageInputBlocked) return false
                observeImeDelete("utf16", beforeLength, afterLength)
                if (beforeLength == 1 && afterLength == 0 && bridge?.hasRejectedInput == false &&
                    BaseInputConnection.getComposingSpanStart(this@NativeDocumentEditText.text) < 0) {
                    bridge?.structuralBackspace(NoteHeadingInput.ImeUtf16); return true
                }
                return super.deleteSurroundingText(beforeLength, afterLength)
            }
            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
                if (imageInputBlocked) return false
                observeImeDelete("codepoints", beforeLength, afterLength)
                if (beforeLength == 1 && afterLength == 0 && backspaceAtHeadingStart(NoteHeadingInput.ImeCodePoints)) return true
                return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
            }
            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (imageInputBlocked) return false
                if (event.keyCode == KeyEvent.KEYCODE_DEL) observeImeDelete("key", event.action, event.repeatCount, event.flags)
                if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_ENTER && bridge?.hasRejectedInput == false) { bridge?.structuralEnter(); return true }
                if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DEL &&
                    bridge?.hasRejectedInput == false && event.hasNoModifiers() &&
                    BaseInputConnection.getComposingSpanStart(this@NativeDocumentEditText.text) < 0) {
                    bridge?.structuralBackspace(NoteHeadingInput.ImeKey); return true
                }
                return super.sendKeyEvent(event)
            }
            override fun finishComposingText(): Boolean = super.finishComposingText().also { bridge?.scheduleDispatch() }
        }
        connection = wrapped
        return wrapped
    }
    private fun observeImeDelete(kind: String, first: Int, second: Int, flags: Int = 0) {
        onImeDeleteProtocol?.invoke(kind, first, second, flags, BaseInputConnection.getComposingSpanStart(text) >= 0)
    }
    internal fun finishCurrentComposition() { connection?.finishComposingText() }
    private fun backspaceAtHeadingStart(input: NoteHeadingInput): Boolean {
        val active = bridge ?: return false
        if (BaseInputConnection.getComposingSpanStart(text) >= 0 || !active.atHeadingStart(selectionStart, selectionEnd)) return false
        active.structuralBackspace(input)
        return true
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (bridge?.editing == true && !KeyEvent.isModifierKey(keyCode) && keyCode != KeyEvent.KEYCODE_BACK) {
            clearHeadingViewport()
            yieldEditingBrowseViewport()
        }
        if (keyCode == KeyEvent.KEYCODE_DEL && event.hasNoModifiers() && backspaceAtHeadingStart(NoteHeadingInput.HardwareKey)) return true
        return super.onKeyDown(keyCode, event)
    }
    override fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean {
        if (event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_Z) { if (event.isShiftPressed) bridge?.redo() else bridge?.undo(); return true }
        if (event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_Y) { bridge?.redo(); return true }
        return super.onKeyShortcut(keyCode, event)
    }
    override fun onTextContextMenuItem(id: Int): Boolean {
        when (id) {
            android.R.id.undo -> { bridge?.undo(); return true }; android.R.id.redo -> { bridge?.redo(); return true }
            android.R.id.copy -> { bridge?.copyToClipboard(); return true }
            android.R.id.cut -> { bridge?.copyToClipboard(cut = true); return true }
            android.R.id.paste -> { bridge?.pasteFromClipboard(); return true }
            android.R.id.pasteAsPlainText -> { bridge?.pasteFromClipboard(plainOnly = true); return true }
        }
        return super.onTextContextMenuItem(id)
    }
    override fun onDraw(canvas: Canvas) {
        bridge?.prepareDraw()
        super.onDraw(canvas)
        if (resumePreview == null) headingDisclosure?.draw(canvas)
        taskTickMotion.draw(canvas, taskTargets::checkedBounds)
        if (layout != null && width > 0 && height > 0) {
            onDocumentDraw?.let { ready -> onDocumentDraw = null; ready() }
        }
        bridge?.noteDraw(canvas)
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == 0 || h == 0) headingDisclosure?.finishInvisibleMotion()
        traceViewport("size", ScrollCause.FrameworkLayout)
        if (w != oldw) text?.getSpans(0, length(), NativeDocumentSpans.OwnedAtomic::class.java)?.forEach {
            it.availableWidth = (w - totalPaddingLeft - totalPaddingRight).coerceAtLeast(1)
        }
    }
}

@Composable
fun NativeDocumentHost(
    bridge: NativeEditorBridge,
    editing: Boolean,
    modifier: Modifier = Modifier,
    textColor: Color = Color(0xFF202226),
    backgroundColor: Color = Color.Transparent,
    quoteColor: Color = Color(0xFF48484F),
    linkColor: Color = Color(0xFF0060CF),
    onDocumentDraw: (() -> Unit)? = null,
    onEditingBodyTap: (() -> Unit)? = null,
    onResumePreview: ((Int?) -> Unit)? = null,
    hideFromAccessibility: Boolean = false,
) {
    val fontSizePx = with(LocalDensity.current) { 17.sp.toPx() }
    val taskTouchPx = with(LocalDensity.current) { 48.dp.roundToPx() }
    val motion = com.unarchive.android.ui.theme.LocalMotionPolicy.current
    val headingMotion = if (motion.animateLayout) motion.shortDurationMillis.toLong() else 0L
    val ink = NativeDocumentSpans.Ink(quoteColor.toArgb(), linkColor.toArgb(), textColor.toArgb(),
        if (backgroundColor.alpha == 1f) backgroundColor.toArgb() else 0xFFFFFFFF.toInt(),
        taskTouchPx = taskTouchPx, taskColor = (if (backgroundColor.luminance() < .5f) 0xFF6BD69B else 0xFF187346).toInt())
    AndroidView(modifier = modifier,
        factory = { context ->
            // XML is required because EditText does not expose allowUndo as a public setter.
            val parser = context.resources.getXml(com.unarchive.android.R.xml.native_document_host)
            try {
                var event = parser.eventType
                while (event != org.xmlpull.v1.XmlPullParser.START_TAG && event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) event = parser.next()
                NativeDocumentEditText(context, android.util.Xml.asAttributeSet(parser)).also { host ->
                    host.ink = ink.copy(direction = host.textDirectionHeuristic, typeface = host.typeface)
                    host.onDocumentDraw = onDocumentDraw
                    host.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, fontSizePx)
                    bridge.attach(host)
                }
            } finally { parser.close() }
        },
        onRelease = bridge::detach,
        update = { host ->
            host.importantForAccessibility = if (hideFromAccessibility) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                else View.IMPORTANT_FOR_ACCESSIBILITY_YES
            host.configureHeadingMotion(headingMotion)
            host.taskTickMotion.durationMillis = headingMotion.toInt()
            if (host.currentTextColor != textColor.toArgb()) host.setTextColor(textColor.toArgb())
            if ((host.background as? android.graphics.drawable.ColorDrawable)?.color != backgroundColor.toArgb())
                host.setBackgroundColor(backgroundColor.toArgb())
            val resolvedInk = ink.copy(direction = host.textDirectionHeuristic, typeface = host.typeface)
            if (kotlin.math.abs(host.textSize - fontSizePx) > .5f || host.ink != resolvedInk) {
                host.ink = resolvedInk
                host.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, fontSizePx)
                NativeDocumentSpans.apply(host.text, bridge.session.projection, fontSizePx = fontSizePx, ink = resolvedInk)
                host.traceViewport("request_layout", ScrollCause.StyleRequestedLayout)
                host.requestLayout(); host.invalidate()
            }
            bridge.setEditing(editing)
            host.onEditingBodyTap = onEditingBodyTap
            host.setQuickPreview(onResumePreview)
        },
    )
}
