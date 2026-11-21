package com.unarchive.android.editor.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unarchive.android.editor.native.ProjectFormatPalette
import com.unarchive.android.editor.session.*
import com.unarchive.android.ui.components.AppIcon
import com.unarchive.android.ui.components.AppIcons
import com.unarchive.android.ui.theme.LocalMotionPolicy
import kotlin.math.roundToInt

@Composable
internal fun NoteFormatPanel(state: SelectionFormatState?, message: String?, maxHeight: Dp,
    onFormat: (DocumentFormatCommand) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.surface.luminance() < .5f
    val colors = FormatPanelColors(
        group = if (dark) Color(0xFF2C2C2E) else Color(0xFFF2F4F3),
        selected = if (dark) Color(0xFF48484A) else Color.White,
        line = if (dark) Color(0xFF5C5C60) else Color(0xFFE4E8E5),
        ink = scheme.onSurface, secondary = scheme.onSurfaceVariant,
    )
    val model = state ?: SelectionFormatState(headingLevel = null)
    // Command serialization lives in the editor; it is not a disabled state.
    val ready = state != null
    BoxWithConstraints(Modifier.fillMaxWidth().heightIn(max = maxHeight).testTag("markdown-note-format-panel")) {
        val scale = LocalDensity.current.fontScale
        val sevenAcross = maxWidth >= 360.dp && scale <= 1.25f
        val fourAndTwo = maxWidth >= 328.dp
        val twoAndThree = maxWidth >= 280.dp
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FormRows((0..6).toList(), if (sevenAcross) 7 else 4, colors,
                selectedTag = model.headingLevel?.let { "heading-$it" }, name = "heading") { level ->
                val label = if (level == 0) "正文" else "标题 H$level"
                FormatChoice(label, "heading-$level", colors, ready && (level == 0 || model.canSetHeading), active = model.headingLevel == level,
                    mixed = level == 0 && model.headingMixed,
                    onClick = { onFormat(DocumentFormatCommand.SetBlockStyle(level)) }) {
                    if (level == 0) Text("正文", color = colors.ink, fontSize = 16.sp, maxLines = 1, softWrap = false)
                    else Text(buildAnnotatedString {
                        append("H")
                        withStyle(SpanStyle(fontSize = 13.sp)) { append(level.toString()) }
                    }, color = colors.ink, fontSize = 24.sp, maxLines = 1, softWrap = false)
                }
            }
            FormatGroupPair(fourAndTwo, 4f, 2f, colors, "list",
                when (model.listStyle) { DocumentListStyle.ORDERED -> "ordered-list"; DocumentListStyle.UNORDERED -> "unordered-list"; else -> null }, first = {
                val marks = listOf(Triple(InlineMark.BOLD, "粗体", AppIcons.NoteBold), Triple(InlineMark.ITALIC, "斜体", AppIcons.Italic),
                    Triple(InlineMark.STRIKE, "删除线", AppIcons.FormatStrike))
                marks.forEach { (mark, label, icon) ->
                    val coverage = model.marks[mark]
                    val available = mark != InlineMark.BOLD || model.canBold
                    FormatIconChoice(label, mark.name.lowercase(), colors, ready && available, available && coverage == FormatCoverage.ON,
                        available && coverage == FormatCoverage.MIXED, icon) { onFormat(DocumentFormatCommand.ToggleMark(mark)) }
                }
                FormatIconChoice("下划线", "underline", colors, ready && model.underline != StyleValue.Unavailable,
                    model.underline == StyleValue.Uniform(true), model.underline == StyleValue.Mixed, AppIcons.FormatUnderline) {
                    onFormat(DocumentFormatCommand.ToggleUnderline)
                }
            }, second = {
                FormatIconChoice("有序列表", "ordered-list", colors, ready, model.listStyle == DocumentListStyle.ORDERED,
                    model.listCoverage == StyleValue.Mixed, AppIcons.FormatOrdered) { onFormat(DocumentFormatCommand.SetList(DocumentListStyle.ORDERED)) }
                FormatIconChoice("无序列表", "unordered-list", colors, ready, model.listStyle == DocumentListStyle.UNORDERED,
                    model.listCoverage == StyleValue.Mixed, AppIcons.List) { onFormat(DocumentFormatCommand.SetList(DocumentListStyle.UNORDERED)) }
            })
            FormatGroupPair(twoAndThree, 2f, 3f, colors, "align",
                (model.alignment as? StyleValue.Uniform)?.value?.let { "align-${it.name.lowercase()}" }, first = {
                FormatIconChoice("增加缩进", "indent", colors, ready && model.canIndent, icon = AppIcons.FormatIndent) {
                    onFormat(DocumentFormatCommand.ChangeIndent(true))
                }
                FormatIconChoice("减少缩进", "outdent", colors, ready && model.canOutdent, icon = AppIcons.FormatOutdent) {
                    onFormat(DocumentFormatCommand.ChangeIndent(false))
                }
            }, second = {
                listOf(
                    Triple(ProjectAlignment.LEFT, "左对齐", AppIcons.FormatAlignLeft),
                    Triple(ProjectAlignment.CENTER, "居中对齐", AppIcons.FormatAlignCenter),
                    Triple(ProjectAlignment.RIGHT, "右对齐", AppIcons.FormatAlignRight),
                ).forEach { (alignment, label, icon) ->
                    FormatIconChoice(label, "align-${alignment.name.lowercase()}", colors, ready && model.alignment != StyleValue.Unavailable,
                        model.alignment == StyleValue.Uniform(alignment), model.alignment == StyleValue.Mixed, icon) {
                        onFormat(DocumentFormatCommand.SetAlignment(alignment))
                    }
                }
            })
            FormRows(listOf(null) + ProjectForeground.entries, if (sevenAcross) 7 else 4, colors,
                (model.foreground as? StyleValue.Uniform)?.let { "fg-${it.value?.name?.lowercase() ?: "default"}" }, "foreground") { color ->
                FormatChoice(color.foregroundLabel(), "fg-${color?.name?.lowercase() ?: "default"}", colors,
                    ready && model.foreground != StyleValue.Unavailable, model.foreground == StyleValue.Uniform(color),
                    mixed = color == null && model.foreground == StyleValue.Mixed,
                    onClick = { onFormat(DocumentFormatCommand.SetForeground(color)) }) {
                    Box(Modifier.then(if (color == ProjectForeground.WHITE) Modifier.clip(RoundedCornerShape(5.dp))
                        .background(Color(0xFF62676D)).padding(horizontal = 5.dp) else Modifier), contentAlignment = Alignment.Center) {
                        Text("A", color = color?.let { Color(ProjectFormatPalette.color(it, dark)) } ?: colors.ink,
                            fontSize = 25.sp, maxLines = 1, softWrap = false)
                    }
                }
            }
            FormRows(listOf(null) + ProjectHighlight.entries, if (sevenAcross) 7 else 4, colors,
                (model.highlight as? StyleValue.Uniform)?.let { "bg-${it.value?.name?.lowercase() ?: "none"}" }, "highlight") { color ->
                FormatChoice(color.highlightLabel(), "bg-${color?.name?.lowercase() ?: "none"}", colors,
                    ready && model.highlight != StyleValue.Unavailable, model.highlight == StyleValue.Uniform(color),
                    mixed = color == null && model.highlight == StyleValue.Mixed,
                    onClick = { onFormat(DocumentFormatCommand.SetHighlight(color)) }) {
                    if (color == null) Canvas(Modifier.size(26.dp).border(1.dp, colors.secondary, CircleShape)) {
                        drawLine(colors.secondary, Offset(size.width * .16f, size.height * .16f),
                            Offset(size.width * .84f, size.height * .84f), 1.dp.toPx(), StrokeCap.Round)
                    } else Box(Modifier.size(26.dp).background(Color(ProjectFormatPalette.highlight(color, dark)), CircleShape)
                        .border(1.dp, colors.line, CircleShape))
                }
            }
            message?.let { Text(it, Modifier.padding(horizontal = 4.dp).testTag("markdown-note-format-message")
                .semantics { liveRegion = LiveRegionMode.Polite }, color = scheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

private data class FormatPanelColors(val group: Color, val selected: Color, val line: Color, val ink: Color, val secondary: Color)

private class FormatThumbGeometry {
    var origin by mutableStateOf(Offset.Zero)
    val tiles = mutableStateMapOf<String, Rect>()
    val rows = mutableStateMapOf<Int, Rect>()
}

private val LocalFormatThumbGeometry = staticCompositionLocalOf<FormatThumbGeometry?> { null }

private fun LayoutCoordinates.formatBounds(): Rect {
    val origin = positionInRoot()
    return Rect(origin.x, origin.y, origin.x + size.width, origin.y + size.height)
}

/** One thumb behind the glyphs for the whole mutually exclusive group (including wrapped rows). */
@Composable
private fun FormatSlidingGroup(modifier: Modifier, name: String, selectedTag: String?, colors: FormatPanelColors,
    content: @Composable () -> Unit) {
    val geometry = remember { FormatThumbGeometry() }
    val density = LocalDensity.current
    val motion = LocalMotionPolicy.current
    Box(modifier.onGloballyPositioned { geometry.origin = it.positionInRoot() }) {
        Canvas(Modifier.matchParentSize()) {
            geometry.rows.values.forEach { bounds ->
                val box = bounds.translate(-geometry.origin)
                drawRoundRect(colors.group, box.topLeft, box.size, androidx.compose.ui.geometry.CornerRadius(11.dp.toPx()))
            }
        }
        selectedTag?.let(geometry.tiles::get)?.translate(-geometry.origin)?.let { target ->
            val x by animateFloatAsState(target.left, tween(motion.shortDurationMillis), label = "thumb-x")
            val y by animateFloatAsState(target.top, tween(motion.shortDurationMillis), label = "thumb-y")
            val w by animateFloatAsState(target.width, tween(motion.shortDurationMillis), label = "thumb-width")
            val h by animateFloatAsState(target.height, tween(motion.shortDurationMillis), label = "thumb-height")
            val shape = RoundedCornerShape(9.dp)
            Box(Modifier.absoluteOffset {
                IntOffset((if (motion.animateLayout) x else target.left).roundToInt(),
                    (if (motion.animateLayout) y else target.top).roundToInt())
            }.size(with(density) { (if (motion.animateLayout) w else target.width).toDp() },
                with(density) { (if (motion.animateLayout) h else target.height).toDp() })
                .testTag("markdown-note-format-thumb-$name").padding(1.dp).shadow(2.dp, shape)
                .background(colors.selected, shape).border(.5.dp, colors.line, shape))
        }
        CompositionLocalProvider(LocalFormatThumbGeometry provides geometry, content = content)
    }
}

@Composable
private fun FormatGroup(modifier: Modifier, colors: FormatPanelColors, rowIndex: Int = 0, content: @Composable RowScope.() -> Unit) {
    val geometry = LocalFormatThumbGeometry.current
    val surface = if (geometry == null) Modifier.clip(RoundedCornerShape(11.dp)).background(colors.group)
        else Modifier.onGloballyPositioned { geometry.rows[rowIndex] = it.formatBounds() }
    if (geometry != null) DisposableEffect(geometry, rowIndex) { onDispose { geometry.rows.remove(rowIndex) } }
    Row(modifier.then(surface).padding(2.dp), verticalAlignment = Alignment.CenterVertically, content = content)
}

@Composable
private fun FormatGroupPair(sideBySide: Boolean, leftWeight: Float, rightWeight: Float, colors: FormatPanelColors,
    name: String, selectedTag: String?, first: @Composable RowScope.() -> Unit, second: @Composable RowScope.() -> Unit) {
    val options: @Composable (Modifier) -> Unit = { modifier ->
        FormatSlidingGroup(modifier, name, selectedTag, colors) { FormatGroup(Modifier.fillMaxWidth(), colors, content = second) }
    }
    if (sideBySide) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FormatGroup(Modifier.weight(leftWeight), colors, content = first)
        options(Modifier.weight(rightWeight))
    } else Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FormatGroup(Modifier.fillMaxWidth(), colors, content = first)
        options(Modifier.fillMaxWidth())
    }
}

@Composable
private fun <T> FormRows(items: List<T>, columns: Int, colors: FormatPanelColors, selectedTag: String?, name: String,
    content: @Composable RowScope.(T) -> Unit) {
    FormatSlidingGroup(Modifier.fillMaxWidth(), name, selectedTag, colors) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items.chunked(columns).forEachIndexed { index, row ->
                FormatGroup(Modifier.fillMaxWidth(), colors, rowIndex = index) { row.forEach { content(it) } }
            }
        }
    }
}

@Composable
private fun RowScope.FormatIconChoice(label: String, tag: String, colors: FormatPanelColors, enabled: Boolean,
    active: Boolean = false, mixed: Boolean = false, icon: ImageVector, action: () -> Unit) {
    FormatChoice(label, tag, colors, enabled, active, mixed, onClick = action) {
        AppIcon(icon, modifier = Modifier.size(24.dp), tint = if (enabled) colors.ink else colors.secondary.copy(alpha = .51f))
    }
}

@Composable
private fun RowScope.FormatChoice(label: String, tag: String, colors: FormatPanelColors, enabled: Boolean,
    active: Boolean = false, mixed: Boolean = false, onClick: () -> Unit, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(9.dp)
    val geometry = LocalFormatThumbGeometry.current
    val position = if (geometry == null) Modifier else Modifier.onGloballyPositioned { geometry.tiles[tag] = it.formatBounds() }
    if (geometry != null) DisposableEffect(geometry, tag) { onDispose { geometry.tiles.remove(tag) } }
    Box(Modifier.weight(1f).heightIn(min = 50.dp).then(position).testTag("markdown-note-format-$tag")
        .semantics(mergeDescendants = true) {
            contentDescription = label
            selected = active
            stateDescription = when { mixed -> "混合"; active -> "已选中"; else -> "未选中" }
        }.clickable(enabled = enabled, role = Role.Button, interactionSource = null, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center) {
        if (active && geometry == null) Box(Modifier.matchParentSize().padding(1.dp).shadow(2.dp, shape).background(colors.selected, shape)
            .border(0.5.dp, colors.line, shape))
        Box(Modifier.padding(vertical = 2.dp), contentAlignment = Alignment.Center) { content() }
        if (mixed) Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 5.dp).size(10.dp, 2.dp)
            .background(colors.secondary, CircleShape))
    }
}

private fun ProjectForeground?.foregroundLabel() = when (this) {
    null -> "默认字色"; ProjectForeground.GRAY -> "灰色字"; ProjectForeground.RED -> "红色字"
    ProjectForeground.AMBER -> "黄橙色字"; ProjectForeground.GREEN -> "绿色字"; ProjectForeground.BLUE -> "蓝色字"
    ProjectForeground.WHITE -> "白色字"
}

private fun ProjectHighlight?.highlightLabel() = when (this) {
    null -> "无高亮"; ProjectHighlight.PINK -> "粉色高亮"; ProjectHighlight.ORANGE -> "橙色高亮"
    ProjectHighlight.YELLOW -> "黄色高亮"; ProjectHighlight.GREEN -> "绿色高亮"
    ProjectHighlight.BLUE -> "蓝色高亮"; ProjectHighlight.PURPLE -> "紫色高亮"
}
