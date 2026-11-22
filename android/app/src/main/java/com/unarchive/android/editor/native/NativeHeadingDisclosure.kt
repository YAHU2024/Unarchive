package com.unarchive.android.editor.native

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred

/** Overlay in TextView's existing left gutter: no span, replacement character, or layout width. */
internal class NativeHeadingDisclosure(private val host: NativeDocumentEditText) {
    private val density = host.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(host.context).scaledTouchSlop
    private val bounds = RectF()
    private val exclusionBounds = Rect()
    private val visibleBounds = Rect()
    private val triangle = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var current: Long? = null
    private var downX = 0f
    private var downY = 0f
    private var downScroll = 0
    private var tap = false
    private var downArrow: Long? = null
    private var rotation = 90f
    private var angle = 90f
    private var intent: Pair<Long, Boolean>? = null
    private var frame: CompletableDeferred<Unit>? = null
    private var terminalDrawRecorded = false
    private var animator: ValueAnimator? = null
    private val actions = mutableMapOf<Int, Long>()
    private val actionIds = host.resources.obtainTypedArray(com.unarchive.android.R.array.heading_disclosure_actions).let { ids ->
        try { IntArray(ids.length()) { ids.getResourceId(it, 0) } } finally { ids.recycle() }
    }
    val displayedAngle: Float get() = rotation
    val motionFrame: CompletableDeferred<Unit>? get() = frame
    var duration = 180L
        set(value) {
            if (field == value) return
            field = value
            if (value == 0L) finishInvisibleMotion()
        }

    // The left gutter can overlap gesture navigation. Reserve only the visible
    // control's row, never the document edge as a whole.
    private fun updateGestureExclusion(box: RectF?) {
        if (box == null) {
            if (host.systemGestureExclusionRects.isNotEmpty()) host.systemGestureExclusionRects = emptyList()
        } else {
            box.roundOut(exclusionBounds)
            if (host.systemGestureExclusionRects.singleOrNull() != exclusionBounds) {
                host.systemGestureExclusionRects = listOf(Rect(exclusionBounds))
            }
        }
    }

    fun clear() { tap = false; downArrow = null; expose(null); actions.clear() }

    fun beginIntent(id: Long, collapse: Boolean) {
        if (current != id) return // Accessibility can act without a visible triangle.
        val superseded = frame
        intent = id to collapse
        val target = if (collapse) 0f else 90f
        frame = if (duration > 0L && ValueAnimator.areAnimatorsEnabled() && host.isAttachedToWindow &&
            host.isShown && host.windowVisibility == View.VISIBLE && rotation != target && arrowBounds() != null &&
            host.getGlobalVisibleRect(visibleBounds)) {
            CompletableDeferred()
        } else null
        terminalDrawRecorded = false
        if (frame != null) animateTo(target) else {
            angle = target
            snapRotation()
            host.invalidate()
        }
        superseded?.complete(Unit)
    }

    fun settleIntent(id: Long) {
        if (intent?.first != id) return
        intent = null
        if (current == id) animateTo(targetAngle(id))
        acknowledgeFrame()
    }

    fun finishInvisibleMotion() {
        if (animator == null && frame == null) return
        snapRotation()
        acknowledgeFrame()
        host.invalidate()
    }

    private fun snapRotation() {
        animator?.cancel(); animator = null
        rotation = angle
    }

    private fun acknowledgeFrame() {
        val pending = frame
        frame = null
        terminalDrawRecorded = false
        pending?.complete(Unit)
    }

    private fun targetAngle(id: Long) = if (host.bridge?.session?.isHeadingCollapsed(id) == true) 0f else 90f

    private fun expose(id: Long?) {
        if (current == id) return
        intent = null
        current = id
        updateGestureExclusion(arrowBounds())
        angle = id?.let(::targetAngle) ?: 90f
        snapRotation()
        acknowledgeFrame()
        host.invalidate()
    }

    private fun animateTo(target: Float) {
        if (angle == target) return
        angle = target
        startRotation(target, duration)
    }

    private fun startRotation(target: Float, millis: Long) {
        animator?.cancel(); animator = null
        if (millis == 0L || !ValueAnimator.areAnimatorsEnabled()) { rotation = target; host.invalidate(); return }
        val motion = ValueAnimator.ofFloat(rotation, target).apply {
            duration = millis
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { rotation = it.animatedValue as Float; host.invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    animator = null
                    val observed = frame ?: return
                    // If the hierarchy is clipped or drawing is suppressed, it
                    // may not call onDraw at all. Don't block the editor queue
                    // indefinitely. Allow traversals for the already-finished
                    // angle first; never time out an in-flight rotation.
                    host.postOnAnimation {
                        if (frame === observed && !terminalDrawRecorded) {
                            host.postOnAnimation { if (frame === observed && !terminalDrawRecorded) acknowledgeFrame() }
                        }
                    }
                }
            })
        }
        animator = motion
        motion.start()
    }

    /** Attach to the first visible visual line of a heading, including during scroll. */
    fun arrowBounds(): RectF? {
        val id = current ?: return null
        val bridge = host.bridge ?: return null
        val heading = bridge.visibleHeading(id)?.takeIf { bridge.session.hasHeadingSection(id) } ?: return null
        val layout = host.layout ?: return null
        if (heading.end > layout.text.length || heading.start == heading.end || host.totalPaddingLeft < 10 * density) return null
        val topLimit = host.totalPaddingTop
        val bottomLimit = host.height - host.totalPaddingBottom
        val first = maxOf(layout.getLineForOffset(heading.start), layout.getLineForVertical(host.scrollY))
        val last = layout.getLineForOffset(heading.end - 1)
        for (line in first..last) {
            val top = topLimit - host.scrollY + layout.getLineTop(line)
            val bottom = topLimit - host.scrollY + layout.getLineBottom(line)
            val center = (top + bottom) * .5f
            if (center >= bottomLimit) break
            if (center < topLimit) continue
            // Confine touch to the existing gutter and this row; never cover glyphs.
            bounds.set(0f, maxOf(top, topLimit).toFloat(), host.totalPaddingLeft.toFloat(), minOf(bottom, bottomLimit).toFloat())
            return bounds
        }
        return null
    }

    fun draw(canvas: Canvas) {
        val box = arrowBounds()
        updateGestureExclusion(box)
        if (box == null) {
            if (frame != null) {
                snapRotation()
                releaseAfterDraw()
            }
            return
        }
        if (intent == null) current?.let { animateTo(targetAngle(it)) }
        val cx = box.centerX() + host.scrollX
        val cy = box.centerY() + host.scrollY
        val radius = minOf(4f * density, box.width() * .28f, box.height() * .30f)
        paint.color = ProjectFormatPalette.strikeColor(host.ink.paper)
        triangle.rewind()
        triangle.moveTo(-radius * .65f, -radius)
        triangle.lineTo(radius, 0f)
        triangle.lineTo(-radius * .65f, radius)
        triangle.close()
        val save = canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(rotation)
        canvas.drawPath(triangle, paint)
        canvas.restoreToCount(save)
        if (rotation == angle) releaseAfterDraw()
    }

    private fun releaseAfterDraw() {
        val observed = frame ?: return
        if (terminalDrawRecorded) return
        terminalDrawRecorded = true
        // This traversal must finish recording the final angle before the main
        // thread can enter TextView's potentially expensive layout mutation.
        // The next frame callback runs outside draw, including with software drawing.
        host.postOnAnimation { if (frame === observed) acknowledgeFrame() }
    }

    /** Consume a visible arrow from DOWN; TextView must not turn a fast title → arrow tap into a selection. */
    fun touch(event: MotionEvent, allowed: Boolean, allowTitleTap: Boolean): Boolean {
        val action = event.actionMasked
        if (action != MotionEvent.ACTION_DOWN && downArrow != null) {
            when (action) {
                MotionEvent.ACTION_MOVE -> if (!nearDown(event)) tap = false
                MotionEvent.ACTION_POINTER_DOWN -> tap = false
                MotionEvent.ACTION_CANCEL -> { downArrow = null; tap = false }
                MotionEvent.ACTION_UP -> {
                    val id = downArrow
                    downArrow = null
                    if (id != null && current == id && isShortTap(event) && arrowBounds()?.contains(event.x, event.y) == true) {
                        host.bridge?.requestHeadingToggle(id)
                    }
                    tap = false
                }
            }
            return true
        }
        if (!allowed) { tap = false; downArrow = null; return false }
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                tap = true; downX = event.x; downY = event.y; downScroll = host.scrollY
                downArrow = if (arrowBounds()?.contains(downX, downY) == true) current else null
                if (downArrow != null) return true
                if (!allowTitleTap) tap = false
            }
            MotionEvent.ACTION_MOVE -> if (!nearDown(event)) tap = false
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> tap = false
            MotionEvent.ACTION_UP -> {
                val short = isShortTap(event)
                tap = false
                if (!short || !allowTitleTap) return false
                val bridge = host.bridge ?: return false
                val layout = host.layout ?: return false
                val y = (event.y + host.scrollY - host.totalPaddingTop).toInt()
                val line = if (y in 0 until layout.height) layout.getLineForVertical(y) else -1
                val heading = if (line < 0) null else bridge.headingOnLine(layout.getLineStart(line), layout.getLineEnd(line))
                if (heading != null && !bridge.editing) {
                    val x = event.x + host.scrollX - host.totalPaddingLeft
                    if (x >= layout.getLineLeft(line) && x < layout.getLineRight(line) &&
                        bridge.headingLinkAt(heading.node.id, layout.getOffsetForHorizontal(line, x))) return false
                }
                expose(heading?.node?.id)
            }
        }
        return false
    }

    private fun nearDown(event: MotionEvent) = abs(event.x - downX) <= slop && abs(event.y - downY) <= slop

    private fun isShortTap(event: MotionEvent) = tap && downScroll == host.scrollY && nearDown(event) &&
        event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()

    fun addActions(info: AccessibilityNodeInfo) {
        actions.clear()
        val bridge = host.bridge ?: return
        val layout = host.layout ?: return
        if (layout.lineCount == 0 || host.height <= host.totalPaddingTop + host.totalPaddingBottom) return
        val first = layout.getLineForVertical(host.scrollY)
        val last = layout.getLineForVertical(host.scrollY + host.height - host.totalPaddingTop - host.totalPaddingBottom - 1)
        for (line in first..last) {
            if (actions.size == actionIds.size) break
            val heading = bridge.headingOnLine(layout.getLineStart(line), layout.getLineEnd(line)) ?: continue
            val id = heading.node.id
            if (id in actions.values) continue
            val action = actionIds[actions.size]
            actions[action] = id
            val verb = if (bridge.session.isHeadingCollapsed(id)) "展开" else "折叠"
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(action, "$verb ${heading.node.text.take(60)}"))
        }
    }

    fun performAction(action: Int): Boolean {
        val id = actions[action] ?: return false
        val bridge = host.bridge ?: return false
        if (bridge.visibleHeading(id) == null) return false
        bridge.requestHeadingToggle(id)
        return true
    }
}
