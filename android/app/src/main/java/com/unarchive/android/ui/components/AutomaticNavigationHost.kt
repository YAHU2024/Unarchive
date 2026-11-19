package com.unarchive.android.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.unarchive.android.editor.LocalNoteOpenEntry
import com.unarchive.android.editor.NoteOpenEntry
import com.unarchive.android.editor.NoteOpenTrace
import com.unarchive.android.ui.theme.LocalMotionPolicy
import kotlinx.coroutines.CompletableDeferred

internal val LocalAutomaticNavigation = staticCompositionLocalOf<AutomaticNavigationState?> { null }
internal val LocalAutomaticMotionObservation = staticCompositionLocalOf<((String, Boolean) -> Unit)?> { null }
internal data class AutomaticMotionStatus(val active: Boolean, val prepared: Boolean,
    val forward: Boolean, val progress: Float, val retainedFrames: Int)
internal val AutomaticMotionStatusKey = SemanticsPropertyKey<() -> AutomaticMotionStatus>("AutomaticMotionStatus")

internal class AutomaticPageFrame(val layer: GraphicsLayer) {
    var recorded = false
    var mounted = true
    var exitedAtTakeoverEndpoint by mutableStateOf(false)
}

internal class PreparedAutomaticMotion(
    val targetId: String,
    val sourceId: String?,
    val source: AutomaticPageFrame,
    val forward: Boolean,
    val durationMillis: Int,
    val openTrace: NoteOpenTrace?,
) {
    val ready = CompletableDeferred<Unit>()
    val progress = Animatable(0f)
    var prepared by mutableStateOf(false)
    var active by mutableStateOf(true)
    var takeoverStart: Float? by mutableStateOf(null)
    var takeoverProgress by mutableFloatStateOf(0f)
    val fraction: Float get() = if (takeoverStart == null) progress.value else takeoverProgress
}

internal class ReturnSourceHandoff(val id: String, val frame: AutomaticPageFrame, val trace: NoteOpenTrace?) {
    val liveDraw = CompletableDeferred<Unit>()
}

/** Keeps mounted frames and at most the source retained for the current transition/handoff. */
internal class AutomaticNavigationState(private val graphics: GraphicsContext) {
    private val frames = mutableMapOf<String, AutomaticPageFrame>()
    private var currentId: String? = null
    private var previousIds = emptyList<String>()
    private var previousMain = false
    fun status() = motion?.let {
        AutomaticMotionStatus(it.active, it.prepared, it.forward, it.fraction, frames.size)
    } ?: AutomaticMotionStatus(false, false, true, 1f, frames.size)
    var motion by mutableStateOf<PreparedAutomaticMotion?>(null)
        private set

    var returnHandoff by mutableStateOf<ReturnSourceHandoff?>(null)
        private set

    fun prepare(id: String?, ids: List<String>, main: Boolean, interactive: Boolean,
                animate: Boolean, enterMillis: Int, exitMillis: Int, openTrace: NoteOpenTrace?): PreparedAutomaticMotion? {
        if (id == currentId) return motion
        returnHandoff?.let(::finishHandoff)
        val source = frames[currentId]
        motion?.let { previous ->
            // A committed takeover already put this note fully off-screen. NavHost
            // can keep composing the popped entry while it swaps its content. Keep
            // the terminal pose on the frame (not on the now-finished motion), so
            // that retained entry can never flash at x=0 or seed another exit.
            if (previous.targetId == currentId && previous.takeoverStart != null && previous.fraction == 0f &&
                currentId !in ids) {
                source?.exitedAtTakeoverEndpoint = true
                if (id != null && id == previous.sourceId && previous.source.recorded) {
                    // The exact list/Create frame is already visible at the gesture
                    // endpoint. Don't replace it with bare host background while
                    // NavHost recomposes and records the live source page.
                    returnHandoff = ReturnSourceHandoff(id, previous.source, previous.openTrace)
                }
            }
            finish(previous)
        }
        motion = if (id != null && source?.recorded == true && !source.exitedAtTakeoverEndpoint &&
            animate && !interactive && !(main && previousMain)) {
            PreparedAutomaticMotion(id, currentId, source, id !in previousIds,
                if (id !in previousIds) enterMillis else exitMillis, openTrace).also { prepared ->
                // A zero-progress system gesture may already have rendered the target.
                if (frames[id]?.let { it.mounted && it.recorded } == true) prepared.ready.complete(Unit)
            }
        } else null
        currentId = id
        previousIds = ids
        previousMain = main
        return motion
    }

    fun takeOverForwardEntry(targetId: String): AutomaticEntryBackMotion? {
        val segment = motion?.takeIf { it.active && it.prepared && it.forward && it.targetId == targetId &&
            it.takeoverStart == null && it.fraction > 0f } ?: return null
        val entered = segment.fraction
        segment.takeoverProgress = entered
        segment.takeoverStart = entered
        return object : AutomaticEntryBackMotion {
            override val initialProgress = 1f - entered
            override fun seek(backProgress: Float) { segment.takeoverProgress = 1f - backProgress }
            override fun release() { if (segment.active) finish(segment) }
        }
    }

    fun frame(id: String): AutomaticPageFrame = frames.getOrPut(id) {
        AutomaticPageFrame(graphics.createGraphicsLayer())
    }.also { it.mounted = true }

    fun unmount(id: String) {
        frames[id]?.let {
            it.mounted = false
            if ((motion?.active != true || motion?.source !== it) && returnHandoff?.frame !== it) release(id)
        }
    }

    fun finish(segment: PreparedAutomaticMotion) {
        segment.active = false
        frames.entries.filter { !it.value.mounted && it.value === segment.source && returnHandoff?.frame !== it.value }
            .map { it.key }.forEach(::release)
    }

    fun finishHandoff(handoff: ReturnSourceHandoff) {
        if (returnHandoff !== handoff) return
        returnHandoff = null
        if (!handoff.frame.mounted && frames[handoff.id] === handoff.frame) release(handoff.id)
    }

    private fun release(id: String) { frames.remove(id)?.let { graphics.releaseGraphicsLayer(it.layer) } }
    fun dispose() { frames.keys.toList().forEach(::release) }
}

@Composable
internal fun AutomaticNavigationHost(
    entryId: String?,
    backStackIds: List<String>,
    main: Boolean,
    interactive: Boolean,
    noteOpen: NoteOpenEntry? = null,
    contentBack: ContentBackGestureController? = null,
    content: @Composable () -> Unit,
) {
    val graphics = LocalGraphicsContext.current
    val state = remember(graphics) { AutomaticNavigationState(graphics) }
    val policy = LocalMotionPolicy.current
    val observeMotion = LocalAutomaticMotionObservation.current
    val opening = noteOpen?.takeIf { it.entryId == entryId }
    // Plan before composing NavHost's target, so the outgoing frame covers preparation.
    val segment = state.prepare(entryId, backStackIds, main, interactive, policy.animateLayout,
        policy.automaticPageEnterDurationMillis, policy.automaticPageExitDurationMillis, opening?.trace)
    val returnHandoff = state.returnHandoff
    LaunchedEffect(returnHandoff) {
        if (returnHandoff != null) {
            returnHandoff.liveDraw.await()
            state.finishHandoff(returnHandoff)
        }
    }
    val canTakeOverNoteEntry = contentBack != null && opening != null && segment?.forward == true &&
        segment.targetId == opening.entryId
    SideEffect {
        contentBack?.canStartAtCurrentFrame = {
            val running = state.motion
            // Don't start a separate preview behind the library before entry has any
            // visible pixels. After that, capture the very same frame translation.
            !(canTakeOverNoteEntry && running?.active == true) || (running.prepared && running.fraction > 0f)
        }
        contentBack?.takeOverEntry = { opening?.let { state.takeOverForwardEntry(it.entryId) } }
        contentBack?.onStarted = { opening?.trace?.backStarted(it) }
        contentBack?.onFinished = { opening?.trace?.backFinished(it) }
    }
    DisposableEffect(contentBack) {
        onDispose {
            contentBack?.canStartAtCurrentFrame = null
            contentBack?.takeOverEntry = null
            contentBack?.onStarted = null
            contentBack?.onFinished = null
        }
    }
    LaunchedEffect(segment, segment?.takeoverStart) {
        if (segment != null && segment.takeoverStart == null) {
            val alreadyDrawn = segment.ready.isCompleted
            segment.ready.await()
            // A real first draw, rather than a fixed delay or a layout callback, opens
            // the gate. Reset the animation clock after that expensive frame completes.
            if (!alreadyDrawn) withFrameNanos { }
            segment.prepared = true
            // A cold target also needs its zero-progress layer transform applied.
            // System preparation has already drawn that page before confirmation.
            if (!alreadyDrawn) withFrameNanos { }
            opening?.trace?.navigationStarted()
            observeMotion?.invoke("start", segment.forward)
            segment.progress.animateTo(1f, tween(segment.durationMillis, easing = FastOutSlowInEasing))
            if (segment.takeoverStart != null) return@LaunchedEffect
            state.finish(segment)
            opening?.trace?.navigationEnded()
            observeMotion?.invoke("end", segment.forward)
            if (observeMotion != null) {
                withFrameNanos { }
                withFrameNanos { }
                observeMotion("settled", segment.forward)
            }
        }
    }
    DisposableEffect(state) { onDispose { state.dispose() } }
    CompositionLocalProvider(LocalAutomaticNavigation provides state, LocalNoteOpenEntry provides opening) {
        Box(Modifier.fillMaxSize().testTag("automatic-navigation-host")
            .semantics { this[AutomaticMotionStatusKey] = { state.status() } }
            .pointerInput(segment, canTakeOverNoteEntry) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        // Underlying target controls must not accept taps through the
                        // outgoing drawing while preparation/automatic movement runs.
                        if (segment?.active == true && !canTakeOverNoteEntry) event.changes.forEach { it.consume() }
                    }
                }
            }.drawWithCache {
            val shadowWidth = 24.dp.toPx()
            val shadow = Brush.horizontalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.18f)),
                startX = -shadowWidth, endX = 0f)
            onDrawWithContent {
                val running = segment?.takeIf { it.active }
                if (running == null) {
                    drawContent()
                    if (returnHandoff != null && !returnHandoff.liveDraw.isCompleted) {
                        drawLayer(returnHandoff.frame.layer)
                        returnHandoff.trace?.returnSourceDrawn(retained = true)
                    }
                    opening?.trace?.surfaceDrawn(settled = !interactive)
                } else if (!running.prepared) {
                    // Build/draw the incoming page underneath a stable outgoing frame.
                    drawContent()
                    drawLayer(running.source.layer)
                } else {
                    val progress = running.fraction
                    val edge = if (running.forward) size.width * (1f - progress) else size.width * progress
                    if (running.forward) {
                        translate(left = -size.width * policy.secondaryPageParallaxFraction * progress) {
                            drawLayer(running.source.layer)
                            drawRect(Color.Black.copy(alpha = 0.10f * progress))
                        }
                        drawContent()
                    } else {
                        drawContent()
                        drawRect(Color.Black.copy(alpha = 0.10f * (1f - progress)))
                        translate(left = edge) { drawLayer(running.source.layer) }
                    }
                    translate(left = edge) {
                        drawRect(shadow, Offset(-shadowWidth, 0f), Size(shadowWidth, size.height),
                            alpha = NavigationDepthPolicy.shadowAlpha(edge, size.width))
                    }
                    // The cached target drawn under the outgoing page is not feedback.
                    // Count only a nonzero part of the incoming surface exposed by motion.
                    if (size.width - edge >= 1f && running.forward) opening?.trace?.surfaceDrawn(settled = false)
                    running.takeoverStart?.let { start ->
                        if (kotlin.math.abs(start - progress) * size.width >= 1f) opening?.trace?.backProgressDrawn()
                    }
                }
            }
        }) {
            content()
            // Keep the target's controls protected during entry without consuming the
            // stream before the stationary parent recognizer can see a right drag.
            if (canTakeOverNoteEntry && segment?.active == true) NoteEntryTouchShield()
        }
    }
}

@Composable
private fun BoxScope.NoteEntryTouchShield() {
    Box(Modifier.matchParentSize().pointerInput(Unit) {
        awaitPointerEventScope { while (true) awaitPointerEvent() }
    })
}

/** Capture at rest; automatic movement only updates the render layer's transform. */
@Composable
internal fun Modifier.preparedAutomaticPage(entryId: String): Modifier {
    val state = LocalAutomaticNavigation.current ?: return this
    val frame = remember(state, entryId) { state.frame(entryId) }
    val segment = state.motion?.takeIf { it.targetId == entryId }
    val handoff = state.returnHandoff?.takeIf { it.id == entryId }
    val parallax = LocalMotionPolicy.current.secondaryPageParallaxFraction
    DisposableEffect(state, entryId) { onDispose { state.unmount(entryId) } }
    return this.graphicsLayer {
        translationX = when {
            frame.exitedAtTakeoverEndpoint -> size.width
            segment?.active == true && segment.prepared -> if (segment.forward) {
                size.width * (1f - segment.fraction)
            } else -size.width * parallax * (1f - segment.fraction)
            else -> 0f
        }
    }.drawWithCache {
        onDrawWithContent {
            if (frame.exitedAtTakeoverEndpoint) return@onDrawWithContent
            frame.layer.record { this@onDrawWithContent.drawContent() }
            frame.recorded = true
            drawLayer(frame.layer)
            if (handoff?.liveDraw?.complete(Unit) == true) handoff.trace?.returnSourceDrawn(retained = false)
            if (segment?.active == true) segment.ready.complete(Unit)
        }
    }
}
