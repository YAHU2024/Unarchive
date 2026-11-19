package com.unarchive.android.editor.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import com.unarchive.android.editor.ReadingToolsChange
import com.unarchive.android.ui.components.AppIcon
import com.unarchive.android.ui.components.AppIcons
import com.unarchive.android.ui.theme.LocalMotionPolicy
import kotlin.math.abs
import kotlin.math.acos

private val collapsedWidth = 26.dp
private val minimumActionWidth = 54.dp

/** Round left cap, cut by the physical right edge even when less than a radius is visible. */
private fun Path.readingToolsContour(size: Size) {
    val radius = size.height / 2
    if (radius <= 0 || size.width <= 0) return
    val radians = acos(((size.width - radius) / radius).coerceIn(-1f, 0f))
    val angle = radians * (180f / Math.PI.toFloat())
    val rise = radius * kotlin.math.sin(radians)
    moveTo(size.width, radius + rise)
    arcTo(Rect(0f, 0f, size.height, size.height), angle, 360f - angle * 2, forceMoveTo = false)
    lineTo(size.width, radius - rise)
}

private val readingToolsEdgeShape = GenericShape { size, _ -> readingToolsContour(size); close() }

/** One overlay/outline travels along the edge; the native body is not part of its measurement. */
@Composable
internal fun ReadingToolsTab(
    expanded: Boolean,
    keepExpanded: Boolean,
    change: ReadingToolsChange?,
    onExpand: () -> Unit,
    onCollapse: () -> Unit,
    onEdit: () -> Unit,
    onOutline: () -> Unit,
    onEditFocus: (Boolean) -> Unit,
    onOutlineFocus: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val showActions = expanded || keepExpanded
    val goal = if (showActions) 1f else 0f
    val motion = LocalMotionPolicy.current
    val fraction = if (motion.animateLayout) {
        val progress by animateFloatAsState(goal, tween(motion.shortDurationMillis, easing = FastOutSlowInEasing),
            label = "reading-tools-edge")
        progress.coerceIn(0f, 1f)
    } else goal
    val settled = fraction == goal
    val actionsInteractive = settled && showActions
    val arrowInteractive = settled && !showActions
    val labelStyle = LocalTextStyle.current.copy(fontSize = 12.sp, lineHeight = 16.sp)
    val measurer = rememberTextMeasurer(cacheSize = 2)
    val (labelWidth, labelHeight) = remember(measurer, labelStyle) {
        val sizes = listOf("编辑", "大纲").map { measurer.measure(it, style = labelStyle, maxLines = 1).size }
        sizes.maxOf { it.width } to sizes.maxOf { it.height }
    }
    val density = LocalDensity.current
    val actionWidth = maxOf(minimumActionWidth, with(density) { labelWidth.toDp() } + 8.dp)
    val width = lerp(collapsedWidth, actionWidth * 2 + 20.dp, fraction)
    val height = maxOf(62.dp, 42.dp + with(density) { labelHeight.toDp() })
    val actionsAlpha = ((fraction - .47f) / .44f).coerceIn(0f, 1f)
    val arrowAlpha = (1f - fraction / .46f).coerceIn(0f, 1f)
    val colors = MaterialTheme.colorScheme
    val light = colors.surface.luminance() > .5f
    val fill = lerp(colors.surface, colors.onSurface, if (light) .02f else .08f)
    val stroke = if (light) Color(0xFFE5E7E6) else colors.outlineVariant
    val icon = if (light) Color(0xFF2D2F2E) else colors.onSurface
    val label = if (light) Color(0xFF6D716F) else colors.onSurfaceVariant
    val arrow = if (light) Color(0xFF898D8B) else colors.onSurfaceVariant

    // The short arrow is intentionally narrower than the default touch expansion.
    // Do not create an invisible 48dp strip across the document. The expanded
    // buttons are at least 54dp wide, and touch exploration keeps both available.
    val platformView = LocalViewConfiguration.current
    val exactTouch = remember(platformView) {
        object : ViewConfiguration by platformView { override val minimumTouchTargetSize = DpSize.Zero }
    }
    val allowCollapse by rememberUpdatedState(showActions && !keepExpanded)
    val collapse by rememberUpdatedState(onCollapse)
    val startingFraction = remember(change) { fraction }
    LaunchedEffect(change, keepExpanded) {
        if (keepExpanded && change?.expanded == false) change.cancel("focus_or_accessibility")
    }
    DisposableEffect(change) { onDispose { change?.cancel("tab_hidden") } }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr, LocalViewConfiguration provides exactTouch) {
        Box(modifier.width(width).height(height)
            .shadow(8.dp, readingToolsEdgeShape, clip = false)
            .background(fill, readingToolsEdgeShape)
            .clip(readingToolsEdgeShape)
            .drawWithCache {
                // The exposed border stops at the screen edge; don't outline
                // the unseen right end or a vertical hairline would slide in.
                val path = Path().apply { readingToolsContour(size) }
                onDrawBehind { drawPath(path, stroke, style = Stroke(2.dp.toPx())) }
            }
            .testTag(if (showActions) "markdown-note-tools-expanded" else "markdown-note-tools-collapsed")
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!allowCollapse) return@awaitEachGesture
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                        if (!change.pressed || change.isConsumed || event.changes.count { it.pressed } != 1) return@awaitEachGesture
                        val dx = change.position.x - down.position.x
                        val dy = abs(change.position.y - down.position.y)
                        val slop = viewConfiguration.touchSlop
                        if (dy > slop && dy > abs(dx) || dx < -slop) return@awaitEachGesture
                        if (dx >= slop && dx > dy && allowCollapse) {
                            // Main travels child→parent. Consume only a qualified local
                            // right drag before the page-back recognizer sees it.
                            change.consume()
                            collapse()
                            return@awaitEachGesture
                        }
                    }
                }
            }.drawWithContent {
                drawContent()
                if (change?.expanded == showActions && (settled || fraction != startingFraction)) {
                    change.drawn(settled)
                }
            }) {
            if (actionsAlpha > 0f || actionsInteractive) {
                Row(Modifier.align(Alignment.CenterStart)
                    .wrapContentWidth(Alignment.Start, unbounded = true)
                    .offset(x = 13.dp).width(actionWidth * 2).fillMaxHeight().alpha(actionsAlpha),
                    verticalAlignment = Alignment.CenterVertically) {
                    ReadingToolsAction("编辑", "markdown-note-edit", AppIcons.Create, icon, label, labelStyle, actionWidth,
                        actionsInteractive, onEditFocus, onEdit)
                    ReadingToolsAction("大纲", "markdown-note-outline", AppIcons.List, icon, label, labelStyle, actionWidth,
                        actionsInteractive, onOutlineFocus, onOutline)
                }
            }
            if (arrowAlpha > 0f || arrowInteractive) {
                val actionModifier = if (arrowInteractive) Modifier.testTag("markdown-note-expand-tools")
                    .clickable(role = Role.Button, onClick = onExpand)
                    .semantics { contentDescription = "展开笔记工具" } else Modifier
                Box(Modifier.align(Alignment.CenterStart).width(collapsedWidth).fillMaxHeight()
                    .alpha(arrowAlpha).then(actionModifier), contentAlignment = Alignment.Center) {
                    AppIcon(AppIcons.Back, modifier = Modifier.offset(x = 3.dp).size(22.dp), tint = arrow)
                }
            }
        }
    }
}

@Composable
private fun ReadingToolsAction(
    text: String, tag: String, icon: ImageVector, ink: Color, label: Color, labelStyle: TextStyle, width: Dp,
    interactive: Boolean, onFocus: (Boolean) -> Unit, onClick: () -> Unit,
) {
    val actionModifier = if (interactive) Modifier.onFocusChanged { onFocus(it.hasFocus) }
        .testTag(tag).clickable(role = Role.Button, onClick = onClick) else Modifier
    Column(Modifier.width(width).fillMaxHeight().then(actionModifier),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
        AppIcon(icon, modifier = Modifier.size(26.dp), tint = ink)
        Text(text, style = labelStyle, maxLines = 1, color = label)
    }
}
