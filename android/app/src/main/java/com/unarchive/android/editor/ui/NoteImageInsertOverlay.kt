package com.unarchive.android.editor.ui

import android.graphics.drawable.Animatable
import android.os.SystemClock
import android.widget.ImageView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.unarchive.android.R
import com.unarchive.android.editor.NoteImagePresentation
import com.unarchive.android.ui.theme.LocalMotionPolicy
import kotlinx.coroutines.delay

private val blockEditorPointer = Modifier.pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
    }
}

/** Does not take window focus or drive editor composition on animation ticks. */
@Composable
internal fun NoteImageInsertOverlay(presentation: NoteImagePresentation?) {
    val animate = LocalMotionPolicy.current.animateLayout
    var show by remember(presentation) { mutableStateOf(false) }
    LaunchedEffect(presentation) {
        if (presentation != null) {
            delay(presentation.feedback.remainingMs(SystemClock.uptimeMillis()))
            show = presentation.feedback.shouldShow(SystemClock.uptimeMillis())
        }
    }
    if (presentation != null && !show) Box(Modifier.fillMaxSize().then(blockEditorPointer))
    AnimatedVisibility(presentation != null && show, enter = if (animate) fadeIn(tween(95)) else EnterTransition.None,
        exit = if (animate) fadeOut(tween(140)) else ExitTransition.None) {
        // Keep the previous operation associated with its disappearing draw/lifetime.
        val operation = remember { presentation }
        DisposableEffect(operation) {
            onDispose { if (operation?.feedback?.hasDrawn == true) operation.mark("feedback_removed") }
        }
        Box(Modifier.fillMaxSize().then(blockEditorPointer)
            .testTag("markdown-note-image-insert-overlay")
            .drawWithContent {
                // Work may have finished after the threshold but before this first draw.
                if (operation?.feedback?.beginDraw(SystemClock.uptimeMillis()) == true) {
                    drawContent()
                    operation.mark("feedback_drawn")
                }
            }
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = .30f)),
            contentAlignment = Alignment.Center) {
            Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.semantics { paneTitle = "图片插入"; liveRegion = LiveRegionMode.Polite }) {
                Column(Modifier.padding(horizontal = 24.dp, vertical = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = .15f)
                    val accent = MaterialTheme.colorScheme.primary.toArgb()
                    Box(Modifier.size(30.dp)) {
                        Canvas(Modifier.matchParentSize()) {
                            val stroke = Stroke(2.4.dp.toPx())
                            drawCircle(track, radius = (size.minDimension - stroke.width) / 2f, style = stroke)
                        }
                        // RenderThread animates only the vector; the editor does not
                        // consume a Compose frame or rebuild its display list for each tick.
                        key(animate) {
                            AndroidView(factory = { context -> ImageView(context).apply {
                                importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                                setImageResource(if (animate) R.drawable.note_image_insert_spinner else R.drawable.note_image_insert_ring)
                                (drawable as? Animatable)?.start()
                            } }, modifier = Modifier.matchParentSize(), onReset = null,
                                onRelease = { (it.drawable as? Animatable)?.stop() }, update = { it.drawable?.setTint(accent) })
                        }
                    }
                    Text("正在插入图片", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}
