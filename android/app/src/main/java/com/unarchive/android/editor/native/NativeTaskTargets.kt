package com.unarchive.android.editor.native

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.text.Layout
import android.text.style.LeadingMarginSpan
import android.text.style.UpdateLayout
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import com.unarchive.android.editor.session.DocumentTaskTarget
import kotlin.math.abs
import kotlin.math.ceil

/** The geometry used to draw a task is also the geometry used to hit it. */
internal class NativeTaskMargin(val checked: Boolean, private val touchPx: Int,
    private val indent: Float, private val ink: NativeDocumentSpans.Ink) : LeadingMarginSpan, UpdateLayout {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glyph = RectF()
    private val tick = Path()
    private var drawnLayout: Layout? = null
    private val drawn = RectF()

    override fun getLeadingMargin(first: Boolean): Int = ceil(indent + touchPx).toInt()

    override fun drawLeadingMargin(canvas: Canvas, paint: Paint, x: Int, dir: Int, top: Int, baseline: Int,
        bottom: Int, text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout?) {
        if (!first || layout == null) return
        val left = if (dir < 0) x - indent - touchPx else x + indent
        val midY = (top + bottom) / 2f
        drawn.set(left, maxOf(top.toFloat(), midY - touchPx / 2f), left + touchPx, minOf(bottom.toFloat(), midY + touchPx / 2f))
        drawnLayout = layout
        val midX = left + touchPx / 2f
        val radius = taskRadius(touchPx, (bottom - top).toFloat())
        glyph.set(midX - radius, midY - radius, midX + radius, midY + radius)
        this.paint.apply {
            style = if (checked) Paint.Style.FILL else Paint.Style.STROKE
            color = if (checked) ink.taskColor else ink.quote
            strokeWidth = touchPx * .03125f
        }
        canvas.drawRoundRect(glyph, radius * .4f, radius * .4f, this.paint)
        if (checked) {
            this.paint.style = Paint.Style.STROKE
            this.paint.color = ink.paper
            this.paint.strokeWidth = touchPx * .043f
            this.paint.strokeCap = Paint.Cap.ROUND
            this.paint.strokeJoin = Paint.Join.ROUND
            tick.rewind()
            tick.moveTo(midX - radius * .51f, midY)
            tick.lineTo(midX - radius * .15f, midY + radius * .35f)
            tick.lineTo(midX + radius * .51f, midY - radius * .35f)
            canvas.drawPath(tick, this.paint)
        }
    }

    fun sameStyleAs(other: NativeTaskMargin): Boolean = checked == other.checked && touchPx == other.touchPx &&
        indent == other.indent && ink == other.ink

    fun box(layout: Layout): RectF? = if (layout === drawnLayout && !drawn.isEmpty) RectF(drawn) else null
}

private fun taskRadius(touchPx: Int, linePx: Float) = minOf(touchPx * (19f / 96f), linePx * .40f)

/** Draw only the newly checked mark above TextView's cached glyph; no span or layout is changed per frame. */
internal class NativeTaskTickMotion(private val host: NativeDocumentEditText) {
    private data class Tick(val start: Int, val version: Long, val beganAt: Long)
    private var tick: Tick? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    var durationMillis = 0

    fun changed(start: Int, checked: Boolean) {
        tick = if (checked && durationMillis > 0) host.bridge?.session?.version?.let { Tick(start, it, SystemClock.uptimeMillis()) } else null
        if (tick != null) host.postInvalidateOnAnimation()
    }

    fun draw(canvas: Canvas, markerAt: (Int) -> RectF?) {
        val frame = tick ?: return
        val dt = SystemClock.uptimeMillis() - frame.beganAt
        if (dt >= durationMillis || host.bridge?.session?.version != frame.version) { tick = null; return }
        val box = markerAt(frame.start) ?: return
        // Do not animate a partly clipped hit box: the static glyph is already correct.
        val size = host.ink.taskTouchPx
        if (box.width() < size - 1f || box.height() < 4f) return
        val x = box.centerX() + host.scrollX
        val y = box.centerY() + host.scrollY
        val r = taskRadius(size, box.height())
        val t = dt.toFloat() / durationMillis
        val overshoot = if (t < .62f) {
            val u = 1f - t / .62f
            1.12f - .78f * u * u * u
        } else 1f + .12f * (1f - (t - .62f) / .38f)
        paint.style = Paint.Style.FILL
        paint.color = host.ink.taskColor
        canvas.drawRoundRect(x - r, y - r, x + r, y + r, r * .4f, r * .4f, paint)
        paint.style = Paint.Style.STROKE
        paint.color = host.ink.paper
        paint.strokeWidth = size * .043f
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        path.rewind()
        path.moveTo(x - r * .51f * overshoot, y)
        path.lineTo(x - r * .15f * overshoot, y + r * .35f * overshoot)
        path.lineTo(x + r * .51f * overshoot, y - r * .35f * overshoot)
        canvas.drawPath(path, paint)
        host.postInvalidateOnAnimation()
    }
}

/** Virtual checkboxes leave the native editable itself exposed to accessibility. */
internal class NativeTaskTargets(private val host: NativeDocumentEditText) {
    data class Marker(val start: Int, val end: Int, val bounds: RectF, val checked: Boolean) {
        val id get() = start + 1
    }
    private data class Touch(val target: DocumentTaskTarget?, val x: Float, val y: Float, val downTime: Long, val scrollY: Int)
    private var down: Touch? = null
    private var focused = View.NO_ID
    private var hovered = View.NO_ID
    private val touchSlop = ViewConfiguration.get(host.context).scaledTouchSlop
    private val accessibility = host.context.getSystemService(AccessibilityManager::class.java)

    private fun lineMarker(layout: Layout, line: Int): Marker? {
        val start = layout.getLineStart(line)
        val end = layout.getLineEnd(line).coerceAtMost(host.length())
        if (end <= start) return null
        val text = host.text ?: return null
        val span = text.getSpans(start, end, NativeTaskMargin::class.java).firstOrNull { text.getSpanStart(it) == start } ?: return null
        val box = span.box(layout) ?: return null
        if (box.top < layout.getLineTop(line) - 1 || box.bottom > layout.getLineBottom(line) + 1) return null
        box.offset((host.totalPaddingLeft - host.scrollX).toFloat(), (host.totalPaddingTop - host.scrollY).toFloat())
        if (!box.intersect(host.totalPaddingLeft.toFloat(), host.totalPaddingTop.toFloat(),
                (host.width - host.totalPaddingRight).toFloat(), (host.height - host.totalPaddingBottom).toFloat())) return null
        return Marker(start, text.getSpanEnd(span).coerceAtMost(host.documentLength), box, span.checked)
    }

    fun visible(): List<Marker> {
        val layout = host.layout ?: return emptyList()
        if (host.bridge?.editing != true || host.ink.taskTouchPx <= 0) return emptyList()
        val first = layout.getLineForVertical(host.scrollY)
        val last = layout.getLineForVertical(host.scrollY + host.height - host.totalPaddingTop - host.totalPaddingBottom - 1)
        return (first..last).mapNotNull { lineMarker(layout, it) }
    }

    fun checkedBounds(start: Int): RectF? {
        val layout = host.layout ?: return null
        return lineMarker(layout, layout.getLineForOffset(start))?.takeIf { it.start == start && it.checked }?.bounds
    }

    private fun hit(x: Float, y: Float): Marker? {
        val layout = host.layout ?: return null
        if (host.bridge?.editing != true || host.ink.taskTouchPx <= 0) return null
        val localY = y + host.scrollY - host.totalPaddingTop
        if (localY < 0 || localY >= layout.height) return null
        return lineMarker(layout, layout.getLineForVertical(localY.toInt()))?.takeIf { it.bounds.contains(x, y) }
    }

    fun touch(event: MotionEvent, allowed: Boolean, delegateDrag: (MotionEvent, MotionEvent) -> Unit): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            down = null
            if (!allowed || event.pointerCount != 1) return false
            val marker = hit(event.x, event.y) ?: return false
            down = Touch(host.bridge?.taskTargetAt(marker.start), event.x, event.y, event.downTime, host.scrollY)
            return true
        }
        val tracked = down ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> down = null
            MotionEvent.ACTION_MOVE -> if (abs(event.x - tracked.x) > touchSlop || abs(event.y - tracked.y) > touchSlop) {
                // Long press belongs to the checkbox; a proper one-finger drag still scrolls the document.
                down = null
                if (allowed && event.pointerCount == 1 && event.eventTime - tracked.downTime < ViewConfiguration.getLongPressTimeout()) {
                    val start = MotionEvent.obtain(tracked.downTime, tracked.downTime, MotionEvent.ACTION_DOWN,
                        tracked.x, tracked.y, event.metaState)
                    try { delegateDrag(start, event) } finally { start.recycle() }
                }
            }
            MotionEvent.ACTION_UP -> {
                down = null
                val target = tracked.target
                val marker = hit(event.x, event.y)
                if (allowed && target != null && marker?.start == target.projectedStart && host.scrollY == tracked.scrollY &&
                    abs(event.x - tracked.x) <= touchSlop && abs(event.y - tracked.y) <= touchSlop &&
                    event.eventTime - tracked.downTime < ViewConfiguration.getLongPressTimeout()) host.bridge?.requestTaskToggle(target)
            }
        }
        return true
    }

    fun hover(event: MotionEvent): Boolean {
        if (accessibility?.isTouchExplorationEnabled != true) return false
        val next = when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> hit(event.x, event.y)?.id ?: View.NO_ID
            MotionEvent.ACTION_HOVER_EXIT -> View.NO_ID
            else -> return false
        }
        val old = hovered
        if (old != next) {
            hovered = next
            if (next != View.NO_ID) send(next, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER)
            if (old != View.NO_ID) send(old, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT)
        }
        return old != View.NO_ID || next != View.NO_ID
    }

    val provider: AccessibilityNodeProvider = object : AccessibilityNodeProvider() {
        override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? {
            if (virtualViewId == View.NO_ID) return AccessibilityNodeInfo.obtain(host).apply {
                host.onInitializeAccessibilityNodeInfo(this)
                for (target in visible()) addChild(host, target.id)
            }
            val marker = visible().firstOrNull { it.id == virtualViewId } ?: return null
            return AccessibilityNodeInfo.obtain().apply {
                setSource(host, marker.id)
                setParent(host)
                packageName = host.context.packageName
                className = "android.widget.CheckBox"
                text = host.documentText().subSequence(marker.start, marker.end).trimEnd()
                    .ifBlank { "任务" }
                isCheckable = true
                if (Build.VERSION.SDK_INT >= 36) setChecked(if (marker.checked)
                    AccessibilityNodeInfo.CHECKED_STATE_TRUE else AccessibilityNodeInfo.CHECKED_STATE_FALSE)
                else @Suppress("DEPRECATION") run { isChecked = marker.checked }
                isEnabled = host.isEnabled
                isClickable = true
                isFocusable = true
                isVisibleToUser = host.isShown
                isAccessibilityFocused = focused == virtualViewId
                addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
                addAction(if (isAccessibilityFocused) AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS
                    else AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS)
                val rect = Rect()
                marker.bounds.roundOut(rect)
                setBoundsInParent(rect)
                val location = IntArray(2).also(host::getLocationOnScreen)
                rect.offset(location[0], location[1])
                setBoundsInScreen(rect)
            }
        }

        override fun findFocus(focus: Int): AccessibilityNodeInfo? =
            if (focus == AccessibilityNodeInfo.FOCUS_ACCESSIBILITY && focused != View.NO_ID) createAccessibilityNodeInfo(focused) else null

        override fun performAction(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
            if (virtualViewId == View.NO_ID) return host.performAccessibilityAction(action, arguments)
            if (action == AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS && focused == virtualViewId) {
                focused = View.NO_ID
                send(virtualViewId, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
                return true
            }
            val marker = visible().firstOrNull { it.id == virtualViewId } ?: return false
            return when (action) {
                AccessibilityNodeInfo.ACTION_CLICK -> {
                    val target = host.bridge?.taskTargetAt(marker.start) ?: return false
                    host.bridge?.requestTaskToggle(target)
                    true
                }
                AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> {
                    if (focused == marker.id) return false
                    val old = focused
                    focused = marker.id
                    if (old != View.NO_ID) send(old, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
                    send(marker.id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
                    true
                }
                else -> false
            }
        }
    }

    fun reportChanged(start: Int, checked: Boolean) {
        if (accessibility?.isEnabled != true) return
        host.postOnAnimation {
            val marker = visible().firstOrNull { it.start == start && it.checked == checked } ?: return@postOnAnimation
            send(marker.id, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, checked)
        }
    }

    private fun send(id: Int, type: Int, checked: Boolean? = null) {
        if (accessibility?.isEnabled != true) return
        host.parent?.requestSendAccessibilityEvent(host, AccessibilityEvent.obtain(type).apply {
            packageName = host.context.packageName
            className = "android.widget.CheckBox"
            isEnabled = host.isEnabled
            if (checked != null) { isChecked = checked; contentChangeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE }
            setSource(host, id)
        })
    }
}
