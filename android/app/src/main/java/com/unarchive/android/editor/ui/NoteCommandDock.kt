package com.unarchive.android.editor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unarchive.android.card.CardAsset
import com.unarchive.android.editor.NoteEditorIntent
import com.unarchive.android.editor.NoteEditorPanel
import com.unarchive.android.editor.session.DocumentFormatCommand
import com.unarchive.android.editor.session.DocumentListStyle
import com.unarchive.android.editor.session.FormatCoverage
import com.unarchive.android.editor.session.InlineMark
import com.unarchive.android.editor.session.SelectionFormatState
import com.unarchive.android.ui.components.AppIcon
import com.unarchive.android.ui.components.AppIcons
import com.unarchive.android.ui.components.UnarchiveTextButton

@Composable
internal fun noteCommandTrayColor(): Color = MaterialTheme.colorScheme.surface

private data class DockChoice(
    val label: String,
    val icon: ImageVector,
    val tag: String? = null,
    val detail: String? = null,
    val coverage: FormatCoverage? = null,
    val disclosure: Boolean = false,
    val action: () -> Unit,
)

@Composable
internal fun NoteInsertDock(maxHeight: Dp, imageAssets: List<CardAsset>, onPickPhoto: (() -> Unit)?,
    onOpenGallery: () -> Unit, onIntent: (NoteEditorIntent) -> Unit,
    onFormat: (DocumentFormatCommand) -> Unit, formatState: SelectionFormatState?, enabled: Boolean = true,
    restoreGalleryFocus: Boolean = false) {
    val contents = buildList {
        onPickPhoto?.let { add(DockChoice("从相册选择图片", AppIcons.NotePhoto, "markdown-note-pick-photo", action = it)) }
        if (imageAssets.isNotEmpty()) add(DockChoice("插入已有图片", AppIcons.NotePhotos, "markdown-note-existing-images",
            disclosure = true, action = onOpenGallery))
        add(DockChoice("链接", AppIcons.NoteLink) { onIntent(NoteEditorIntent.OpenPanel(NoteEditorPanel.Link)) })
        add(DockChoice("分隔线", AppIcons.NoteDivider) { onFormat(DocumentFormatCommand.InsertDivider) })
    }
    val structure = listOf(
        DockChoice("引用", AppIcons.NoteQuote) { onFormat(DocumentFormatCommand.SetQuote) },
        DockChoice("行内代码", AppIcons.NoteCode, coverage = formatState?.marks?.get(InlineMark.CODE) ?: FormatCoverage.OFF) {
            onFormat(DocumentFormatCommand.ToggleMark(InlineMark.CODE))
        },
        DockChoice("代码块", AppIcons.NoteCodeBlock) { onFormat(DocumentFormatCommand.SetCodeBlock) },
        DockChoice("任务列表", AppIcons.Task) { onFormat(DocumentFormatCommand.SetList(DocumentListStyle.TASK)) },
    )
    val galleryFocus = remember { FocusRequester() }
    LaunchedEffect(restoreGalleryFocus, enabled, imageAssets.isNotEmpty()) {
        if (restoreGalleryFocus && enabled && imageAssets.isNotEmpty()) galleryFocus.requestFocus()
    }
    CommandDock("markdown-note-insert-panel", maxHeight, listOf("插入内容" to contents, "文本结构" to structure),
        enabled, galleryFocus)
}

@Composable
internal fun NoteMoreDock(maxHeight: Dp, hasRecovery: Boolean, selectedLink: Boolean, aiStatus: String?,
    onIntent: (NoteEditorIntent) -> Unit, onPastePlain: () -> Unit, onOpenLink: () -> Unit) {
    fun open(label: String, icon: ImageVector, panel: NoteEditorPanel, detail: String? = null) =
        DockChoice(label, icon, detail = detail) { onIntent(NoteEditorIntent.OpenPanel(panel)) }
    val tools = buildList {
        add(open("修改标题", AppIcons.Create, NoteEditorPanel.Title))
        add(open("查找", AppIcons.Search, NoteEditorPanel.Find))
        add(DockChoice("粘贴为纯文本", AppIcons.NotePastePlain, action = onPastePlain))
        add(open("全文源码", AppIcons.NoteSource, NoteEditorPanel.Source))
        if (selectedLink) add(DockChoice("打开当前链接", AppIcons.NoteExternal, action = onOpenLink))
    }
    val operations = buildList {
        add(open("笔记信息", AppIcons.Info, NoteEditorPanel.Info))
        add(open("AI 整理", AppIcons.NoteAi, NoteEditorPanel.Ai, aiStatus))
        add(DockChoice("分享与同步", AppIcons.Share) { onIntent(NoteEditorIntent.RequestExternal) })
        if (hasRecovery) add(open("恢复编辑", AppIcons.NoteRecover, NoteEditorPanel.Recovery))
    }
    CommandDock("markdown-note-more-panel", maxHeight, listOf("编辑工具" to tools, "笔记操作" to operations))
}

@Composable
private fun CommandDock(tag: String, maxHeight: Dp, groups: List<Pair<String, List<DockChoice>>>,
    enabled: Boolean = true, galleryFocus: FocusRequester? = null) {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.surface.luminance() < .5f
    val tray = noteCommandTrayColor()
    val group = if (dark) Color(0xFF303238) else Color(0xFFEBEFF2)
    BoxWithConstraints(Modifier.fillMaxWidth().height(maxHeight).background(tray)
        .then(if (enabled) Modifier.testTag(tag) else Modifier.clearAndSetSemantics { hideFromAccessibility() })) {
        val columns = if (maxWidth >= 288.dp && LocalDensity.current.fontScale <= 1.3f) 2 else 1
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 11.dp, end = 11.dp, top = 9.dp, bottom = 9.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((label, actions) in groups) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(label, Modifier.padding(horizontal = 4.dp).semantics { heading() }, color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium)
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp)).background(group).padding(2.dp)) {
                        actions.chunked(columns).forEach { line ->
                            Row(Modifier.fillMaxWidth()) {
                                line.forEach { action ->
                                    val focus = if (action.disclosure && galleryFocus != null) Modifier.focusRequester(galleryFocus) else Modifier
                                    DockTile(action, Modifier.weight(1f).then(focus), enabled)
                                }
                                repeat(columns - line.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DockTile(choice: DockChoice, modifier: Modifier, enabled: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val ink = if (choice.coverage == FormatCoverage.ON) scheme.primary else scheme.onSurface
    val coverage = when (choice.coverage) {
        FormatCoverage.ON -> "已启用"
        FormatCoverage.OFF -> "未启用"
        FormatCoverage.MIXED -> "混合"
        null -> null
    }
    UnarchiveTextButton(choice.action, modifier.then(choice.tag?.let { Modifier.testTag(it) } ?: Modifier)
        .semantics { if (coverage != null) stateDescription = coverage }, enabled = enabled) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppIcon(choice.icon, modifier = Modifier.size(20.dp), tint = ink)
            Column(Modifier.weight(1f)) {
                Text(choice.label, fontSize = 14.sp, color = ink, lineHeight = 18.sp)
                val detail = choice.detail ?: coverage?.takeIf { choice.coverage != FormatCoverage.OFF }
                detail?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant) }
            }
            if (choice.disclosure) AppIcon(AppIcons.Chevron, modifier = Modifier.size(14.dp), tint = scheme.onSurfaceVariant)
        }
    }
}
