package com.unarchive.android.editor.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.Alignment
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unarchive.android.editor.*
import com.unarchive.android.editor.session.*
import com.unarchive.android.ui.components.AppIcon
import com.unarchive.android.ui.components.AppIcons
import com.unarchive.android.ui.components.UnarchiveIconButton
import com.unarchive.android.ui.components.UnarchiveTextButton
import com.unarchive.android.ui.theme.LocalMotionPolicy
import com.unarchive.android.ui.theme.LocalSemanticColors

/** The native body owns the only vertical scroll surface in either mode. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MarkdownNoteScreen(
    state: MarkdownNoteUiState,
    onIntent: (NoteEditorIntent) -> Unit,
    readingToolsExpanded: Boolean,
    onExpandReadingTools: () -> Unit,
    readingToolsChange: ReadingToolsChange? = null,
    onCollapseReadingTools: () -> Unit = {},
    imeVisible: Boolean,
    onToggleIme: () -> Unit,
    onFormat: (DocumentFormatCommand) -> Unit = {},
    formatState: SelectionFormatState? = null,
    onCopyVisibleInput: () -> Unit = {},
    dockPanel: NoteEditorPanel? = null,
    dockRequestedPanel: NoteEditorPanel? = null,
    dockAnchorPx: Int = 0,
    dockPreferredHeightPx: Int = 0,
    dockImeDisplacementPx: () -> Int = { 0 },
    dockHidden: Boolean = false,
    skipDockPanelExit: Boolean = false,
    bodyImeSpacePx: () -> Int? = { null },
    onDockBandMeasured: (imePx: Int, panelPx: Int) -> Unit = { _, _ -> },
    onDockFeedbackDraw: (() -> Unit)? = null,
    dockContent: @Composable (NoteEditorPanel, Dp) -> Unit = { _, _ -> },
    onToggleFormat: () -> Unit = { onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Formatting)) },
    loadFailureContent: (@Composable (Modifier) -> Unit)? = null,
    modifier: Modifier = Modifier,
    body: @Composable (Modifier) -> Unit,
) {
    val editing = state.mode == NoteEditorMode.Editing || state.mode == NoteEditorMode.Saving
    var editFocused by remember { mutableStateOf(false) }
    var outlineFocused by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val accessibility = remember(context) {
        context.getSystemService(android.content.Context.ACCESSIBILITY_SERVICE) as android.view.accessibility.AccessibilityManager
    }
    var touchExploration by remember(accessibility) { mutableStateOf(accessibility.isTouchExplorationEnabled) }
    DisposableEffect(accessibility) {
        val listener = android.view.accessibility.AccessibilityManager.TouchExplorationStateChangeListener { touchExploration = it }
        accessibility.addTouchExplorationStateChangeListener(listener)
        onDispose { accessibility.removeTouchExplorationStateChangeListener(listener) }
    }
    Surface(modifier.fillMaxSize().imePadding().testTag("markdown-note-screen"), color = MaterialTheme.colorScheme.surface) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val fallbackDockHeight = maxHeight * .56f
            val dockHeight = with(androidx.compose.ui.platform.LocalDensity.current) {
                dockPreferredHeightPx.takeIf { it > 0 }?.toDp()?.coerceAtMost((maxHeight - 48.dp).coerceAtLeast(0.dp))
            } ?: fallbackDockHeight
            val edge = MaterialTheme.colorScheme.onSurface.copy(alpha = .15f)
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("markdown-note-topbar")) {
                    if (!editing) {
                        // Both gutters are sized to the larger, two-action trailing group.
                        Text(state.title, Modifier.align(Alignment.Center).padding(horizontal = 104.dp)
                            .testTag("markdown-note-title"), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleMedium)
                    }
                    UnarchiveIconButton(
                        onClick = { onIntent(if (editing) NoteEditorIntent.Done else NoteEditorIntent.RequestLeave) },
                        enabled = state.mode != NoteEditorMode.Saving,
                        hapticFeedback = true,
                        modifier = Modifier.align(Alignment.CenterStart).testTag(if (editing) "markdown-note-done" else "markdown-note-back"),
                    ) {
                        AppIcon(if (editing) AppIcons.NoteDone else AppIcons.Back,
                            if (editing) "完成并保存" else "返回笔记库",
                            tint = if (editing) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                    }
                    Row(Modifier.align(Alignment.CenterEnd)) {
                        if (editing) {
                            NoteHistoryAction("撤销", "markdown-note-undo", state.canUndo && state.mode != NoteEditorMode.Saving,
                                { onIntent(NoteEditorIntent.Undo) }, icon = AppIcons.NoteUndo)
                            NoteHistoryAction("重做", "markdown-note-redo", state.canRedo && state.mode != NoteEditorMode.Saving,
                                { onIntent(NoteEditorIntent.Redo) }, icon = AppIcons.NoteRedo)
                        }
                        if (editing) NoteAction("大纲", "markdown-note-outline", state.mode == NoteEditorMode.Editing,
                            { onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Outline)) }) { AppIcon(AppIcons.NoteOutline, null) }
                        if (!editing) {
                            NoteAction("查找", "markdown-note-find", state.mode == NoteEditorMode.Reading,
                                { onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Find)) }) { AppIcon(AppIcons.Search, null) }
                            NoteAction("更多", "markdown-note-more", state.mode == NoteEditorMode.Reading,
                                { onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.More)) }) { AppIcon(AppIcons.NoteMore, null) }
                        }
                    }
                }
                state.error?.let { error ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("markdown-note-error"),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(error.message, Modifier.weight(1f), color = MaterialTheme.colorScheme.error,
                            maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                        UnarchiveTextButton(onClick = { if (error.domain == NoteErrorDomain.Input) onCopyVisibleInput() else onIntent(when (error.domain) {
                            NoteErrorDomain.Load -> NoteEditorIntent.RetryOpen
                            NoteErrorDomain.Draft -> NoteEditorIntent.RetryDraft
                            NoteErrorDomain.Recovery -> NoteEditorIntent.OpenPanel(NoteEditorPanel.Recovery)
                            else -> NoteEditorIntent.Done
                        }) }) { Text(if (error.domain == NoteErrorDomain.Input) "复制当前输入" else "重试") }
                    }
                }
                if (!editing && state.recoveryCount > 0) {
                    UnarchiveTextButton(onClick = { onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Recovery)) },
                        modifier = Modifier.padding(horizontal = 12.dp).testTag("markdown-note-recovery")) {
                        Text("有可恢复的编辑（${state.recoveryCount}）")
                    }
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when (state.mode) {
                        NoteEditorMode.Loading -> NoteLoadingIndicator(Modifier.align(Alignment.Center))
                        NoteEditorMode.LoadFailed -> if (loadFailureContent != null) loadFailureContent(Modifier.fillMaxSize())
                        else UnarchiveTextButton(
                            onClick = { onIntent(NoteEditorIntent.RetryOpen) }, modifier = Modifier.align(Alignment.Center)) { Text("重新载入") }
                        else -> body(Modifier.fillMaxSize().testTag("markdown-note-body"))
                    }
                    if (state.mode == NoteEditorMode.Reading) {
                        ReadingToolsTab(
                            expanded = readingToolsExpanded,
                            keepExpanded = editFocused || outlineFocused || touchExploration,
                            change = readingToolsChange,
                            onExpand = onExpandReadingTools,
                            onCollapse = onCollapseReadingTools,
                            onEdit = { onIntent(NoteEditorIntent.Edit) },
                            onOutline = { onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Outline)) },
                            onEditFocus = { editFocused = it },
                            onOutlineFocus = { outlineFocused = it },
                            modifier = Modifier.align(AbsoluteAlignment.BottomRight).padding(bottom = 88.dp),
                        )
                    }
                }
                if (editing) DockToolbarVisibility(!dockHidden) {
                    val tray = noteCommandTrayColor()
                    BoxWithConstraints(Modifier.fillMaxWidth().drawBehind {
                        // Trim just the visible upper edge; the first 2dp remain part of the tool hit targets.
                        val inset = 2.dp.toPx()
                        val shadow = 3.dp.toPx()
                        drawRect(tray, topLeft = Offset(0f, inset), size = Size(size.width, (size.height - inset).coerceAtLeast(0f)))
                        drawRect(Brush.verticalGradient(listOf(Color.Transparent, edge.copy(alpha = .05f)),
                            startY = inset - shadow, endY = inset), topLeft = Offset(0f, inset - shadow), size = Size(size.width, shadow))
                        drawLine(edge, Offset(0f, inset), Offset(size.width, inset), 1.dp.toPx())
                    }) {
                    val showTasks = maxWidth >= 336.dp
                    val showLists = maxWidth >= 288.dp
                    val showBold = maxWidth >= 240.dp
                    FlowRow(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("markdown-note-toolbar").then(
                        if (onDockFeedbackDraw == null) Modifier else Modifier.drawWithContent {
                            drawContent()
                            onDockFeedbackDraw()
                        }),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        maxItemsInEachRow = if (maxWidth < 192.dp) 2 else 7) {
                        val insertExpanded = dockRequestedPanel == NoteEditorPanel.Insert
                        val moreExpanded = dockRequestedPanel == NoteEditorPanel.More
                        NoteAction(if (insertExpanded) "关闭插入" else "插入",
                            "markdown-note-insert", state.mode != NoteEditorMode.Saving,
                            { onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Insert)) }, Modifier.weight(1f).semantics {
                                stateDescription = if (insertExpanded) "已展开" else "已收起"
                            }) {
                            DockToolIcon(insertExpanded, AppIcons.NoteInsert)
                        }
                        NoteAction(if (dockRequestedPanel == NoteEditorPanel.Formatting) "关闭格式" else "格式",
                            "markdown-note-format", state.mode != NoteEditorMode.Saving, onToggleFormat, Modifier.weight(1f)) {
                            DockToolIcon(dockRequestedPanel == NoteEditorPanel.Formatting, AppIcons.TextStyle)
                        }
                        val boldAvailable = formatState?.canBold != false
                        if (showBold) NoteAction("粗体", "markdown-note-bold", state.mode != NoteEditorMode.Saving && boldAvailable,
                            { onFormat(DocumentFormatCommand.ToggleMark(InlineMark.BOLD)) }, Modifier.weight(1f).semantics {
                                stateDescription = if (!boldAvailable) "标题不支持粗体" else when (formatState?.marks?.get(InlineMark.BOLD)) {
                                    FormatCoverage.ON -> "已启用"; FormatCoverage.MIXED -> "混合"; else -> "未启用"
                                }
                            }) {
                            AppIcon(AppIcons.NoteBold, null, tint = when {
                                !boldAvailable -> MaterialTheme.colorScheme.onSurface.copy(alpha = .38f)
                                formatState?.marks?.get(InlineMark.BOLD) == FormatCoverage.ON -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.onSurface
                            }) }
                        if (showLists) {
                            NoteAction("列表", "markdown-note-list", state.mode != NoteEditorMode.Saving,
                                { onFormat(DocumentFormatCommand.SetList(DocumentListStyle.UNORDERED)) }, Modifier.weight(1f)) { AppIcon(AppIcons.List, null) }
                        }
                        if (showTasks) NoteAction("任务列表", "markdown-note-task",
                            state.mode != NoteEditorMode.Saving,
                            { onFormat(DocumentFormatCommand.SetList(DocumentListStyle.TASK)) }, Modifier.weight(1f)) { AppIcon(AppIcons.NoteTask, null) }
                        NoteAction(if (moreExpanded) "关闭更多" else "更多",
                            "markdown-note-edit-more", state.mode != NoteEditorMode.Saving,
                            { onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.More)) }, Modifier.weight(1f).semantics {
                                stateDescription = if (moreExpanded) "已展开" else "已收起"
                            }) {
                            DockToolIcon(moreExpanded, AppIcons.NoteMore)
                        }
                        NoteAction(if (imeVisible) "收起键盘" else "展开键盘", "markdown-note-keyboard", state.mode != NoteEditorMode.Saving,
                            onToggleIme, Modifier.weight(1f)) { AppIcon(if (imeVisible) AppIcons.KeyboardHide else AppIcons.KeyboardShow, null) }
                    }
                    }
                    Box(Modifier.fillMaxWidth().layout { measurable, constraints ->
                        // Read the live handoff in this same IME layout pass. Even if the old panel
                        // is still composed for one frame, it is not placed and contributes no size.
                        val uncovered = bodyImeSpacePx()
                        if (uncovered != null) {
                            layout(constraints.maxWidth, uncovered.coerceIn(0, constraints.maxHeight)) { }
                        } else {
                            val panel = measurable.measure(constraints)
                            onDockBandMeasured(dockImeDisplacementPx(), panel.height)
                            layout(panel.width, panel.height) { panel.placeRelative(0, 0) }
                        }
                    }) {
                        if (!skipDockPanelExit && (dockAnchorPx > 0 || !imeVisible)) {
                            NoteDockPanel(dockPanel, dockAnchorPx, dockImeDisplacementPx, dockHeight, dockContent)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DockToolbarVisibility(visible: Boolean, content: @Composable () -> Unit) {
    val motion = LocalMotionPolicy.current
    if (motion.animateLayout) AnimatedVisibility(visible,
        enter = expandVertically(tween(motion.shortDurationMillis), expandFrom = Alignment.Bottom) +
            slideInVertically(tween(motion.shortDurationMillis)) { it },
        exit = shrinkVertically(tween(motion.shortDurationMillis), shrinkTowards = Alignment.Bottom) +
            slideOutVertically(tween(motion.shortDurationMillis)) { it }) {
        Column(content = { content() })
    } else if (visible) Column(content = { content() })
}

@Composable
private fun DockToolIcon(close: Boolean, icon: androidx.compose.ui.graphics.vector.ImageVector) {
    if (!close) AppIcon(icon, null) else {
        val dark = MaterialTheme.colorScheme.surface.luminance() < .5f
        Box(Modifier.size(24.dp).background(if (dark) Color(0xFF626266) else Color(0xFF858A89), CircleShape),
            contentAlignment = Alignment.Center) { AppIcon(AppIcons.FormatClose, tint = Color.White) }
    }
}

@Composable
private fun NoteDockPanel(panel: NoteEditorPanel?, keyboardAnchorPx: Int, imeDisplacementPx: () -> Int,
    contentLimit: Dp, content: @Composable (NoteEditorPanel, Dp) -> Unit) {
    val motion = LocalMotionPolicy.current
    if (keyboardAnchorPx > 0) {
        // The outer inset padding has already removed the IME area. Reintroduce
        // just the part of the captured band that is no longer behind the IME.
        // Read the animated inset in measurement, in the same frame as imePadding.
        val tray = Modifier.background(noteCommandTrayColor())
        Box(Modifier.fillMaxWidth().clipToBounds().then(tray).layout { measurable, constraints ->
            val full = keyboardAnchorPx
            val visible = (full - imeDisplacementPx()).coerceIn(0, constraints.maxHeight)
            val child = measurable.measure(constraints.copy(minHeight = 0, maxHeight = full))
            layout(child.width, visible) { child.placeRelative(0, 0) }
        }) {
            if (panel != null) content(panel, with(androidx.compose.ui.platform.LocalDensity.current) { keyboardAnchorPx.toDp() })
        }
    } else {
        // Keep the last panel only for the ordinary hide animation. Its actions
        // cannot survive changing the route's active dock intent.
        var last by remember { mutableStateOf(panel) }
        if (panel != null) SideEffect { last = panel }
        if (motion.animateLayout) AnimatedVisibility(panel != null,
            enter = expandVertically(animationSpec = tween(motion.standardDurationMillis), expandFrom = Alignment.Top),
            exit = shrinkVertically(animationSpec = tween(motion.shortDurationMillis), shrinkTowards = Alignment.Top)) {
            (panel ?: last)?.let { active ->
                Box(Modifier.fillMaxWidth().height(contentLimit).background(noteCommandTrayColor())) { content(active, contentLimit) }
            }
        } else panel?.let { active ->
            Box(Modifier.fillMaxWidth().height(contentLimit).background(noteCommandTrayColor())) { content(active, contentLimit) }
        }
    }
}

@Composable
private fun NoteLoadingIndicator(modifier: Modifier) {
    val indicator = modifier.size(40.dp).testTag("markdown-note-loading")
        .semantics { contentDescription = "正在加载笔记" }
    if (LocalMotionPolicy.current.animateLayout) {
        CircularProgressIndicator(modifier = indicator)
    } else {
        val color = MaterialTheme.colorScheme.primary
        Canvas(indicator.progressSemantics()) {
            val stroke = 4.dp.toPx()
            drawArc(color, -90f, 270f, useCenter = false, topLeft = Offset(stroke / 2, stroke / 2),
                size = Size(size.width - stroke, size.height - stroke), style = Stroke(stroke, cap = StrokeCap.Round))
        }
    }
}

@Composable
private fun NoteHistoryAction(label: String, tag: String, enabled: Boolean, onClick: () -> Unit,
    icon: androidx.compose.ui.graphics.vector.ImageVector) {
    val colors = LocalSemanticColors.current
    NoteAction(label, tag, enabled, onClick) {
        AppIcon(icon, tint = if (enabled) colors.ink else colors.inkMuted)
    }
}

@Composable
private fun NoteAction(label: String, tag: String, enabled: Boolean, onClick: () -> Unit,
    modifier: Modifier = Modifier, icon: @Composable () -> Unit) {
    com.unarchive.android.ui.components.CupertinoIconAction(onClick, modifier.testTag(tag), enabled, label,
        hapticFeedback = true, icon = {
            val tint = MaterialTheme.colorScheme.onSurface
            CompositionLocalProvider(LocalContentColor provides tint) { icon() }
        })
}
