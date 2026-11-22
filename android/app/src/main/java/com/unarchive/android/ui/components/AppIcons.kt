package com.unarchive.android.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** Selected Lucide 0.468.0 paths, licensed under ISC; see assets/licenses/Lucide.txt. */
internal object AppIcons {
    val Create = icon("pencil", "M21.174 6.812a1 1 0 0 0-3.986-3.987L3.842 16.174a2 2 0 0 0-.5.83l-1.321 4.352a.5.5 0 0 0 .623.622l4.353-1.32a2 2 0 0 0 .83-.497z", "m15 5 4 4")
    val Notes = icon("notebook-text", "M2 6h4M2 10h4M2 14h4M2 18h4", "M6 2h12a2 2 0 0 1 2 2v16a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2z", "M9.5 8h5M9.5 12H16M9.5 16H14")
    val Graph = icon("network", "M17 16h4a1 1 0 0 1 1 1v4a1 1 0 0 1-1 1h-4a1 1 0 0 1-1-1v-4a1 1 0 0 1 1-1z", "M3 16h4a1 1 0 0 1 1 1v4a1 1 0 0 1-1 1H3a1 1 0 0 1-1-1v-4a1 1 0 0 1 1-1z", "M10 2h4a1 1 0 0 1 1 1v4a1 1 0 0 1-1 1h-4a1 1 0 0 1-1-1V3a1 1 0 0 1 1-1z", "M5 16v-3a1 1 0 0 1 1-1h12a1 1 0 0 1 1 1v3M12 12V8")
    val Me = icon("user-round", "M17 8a5 5 0 1 1-10 0a5 5 0 1 1 10 0", "M20 21a8 8 0 0 0-16 0")
    val Add = icon("plus", "M12 5v14M5 12h14")
    val GraphNodes = icon("graph-nodes", "M8 6a3 3 0 1 1-6 0a3 3 0 1 1 6 0", "M22 12a3 3 0 1 1-6 0a3 3 0 1 1 6 0", "M10 20a3 3 0 1 1-6 0a3 3 0 1 1 6 0", "m8 7 8 4M7 9v8M10 19l7-5")
    val Appearance = icon("sun", "M16 12a4 4 0 1 1-8 0a4 4 0 1 1 8 0", "M12 2v2M12 20v2M2 12h2M20 12h2M4.93 4.93l1.42 1.42M17.65 17.65l1.42 1.42M4.93 19.07l1.42-1.42M17.65 6.35l1.42-1.42")
    val Shield = icon("shield-check", "M12 22s8-4 8-11V5l-8-3-8 3v6c0 7 8 11 8 11", "m9 12 2 2 4-4")
    val Settings = icon("sliders-horizontal", "M3 4h7M14 4h7M3 12h3M10 12h11M3 20h11M18 20h3M10 2v4M6 10v4M14 18v4")
    val Tools = icon("wrench", "M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.77-3.77a6 6 0 0 1-7.94 7.94l-6.91 6.91a2.12 2.12 0 0 1-3-3l6.91-6.91a6 6 0 0 1 7.94-7.94z")
    val Back = icon("chevron-left", "m15 18-6-6 6-6", autoMirror = true)
    val Chevron = icon("chevron-right", "m9 18 6-6-6-6", autoMirror = true)
    val Check = icon("check", "M20 6 9 17l-5-5")
    val Info = icon("info", "M22 12a10 10 0 1 1-20 0a10 10 0 1 1 20 0", "M12 16v-4M12 8h.01")
    val Refresh = icon("refresh-cw", "M3 12a9 9 0 0 1 9-9 9.75 9.75 0 0 1 6.74 2.74L21 8M21 3v5h-5", "M21 12a9 9 0 0 1-9 9 9.75 9.75 0 0 1-6.74-2.74L3 16M8 16H3v5")
    val More = icon("ellipsis", "M5 12h.01M12 12h.01M19 12h.01")
    val Folder = icon("folder", "M3 6a2 2 0 0 1 2-2h5l2 2h7a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z")
    val Share = icon("share-2", "M21 5a3 3 0 1 1-6 0a3 3 0 1 1 6 0", "M9 12a3 3 0 1 1-6 0a3 3 0 1 1 6 0", "M21 19a3 3 0 1 1-6 0a3 3 0 1 1 6 0", "m8.59 13.51 6.83 3.98m-.01-10.98-6.82 3.98")
    val Undo = icon("undo-2", "M3 7v6h6", "M21 17a9 9 0 0 0-15.5-6.5L3 13")
    val Redo = icon("redo-2", "M21 7v6h-6", "M3 17a9 9 0 0 1 15.5-6.5L21 13")
    val Outline = icon("list-tree", "M21 12h-8M21 6H8M21 18h-8M3 6v12h5")
    val Bold = icon("bold", "M6 12h9a4 4 0 0 1 0 8H6z", "M6 4h8a4 4 0 0 1 0 8H6z")
    val Italic = icon("italic", "M19 4h-9M14 20H5M15 4 9 20")
    val List = icon("list", "M8 6h13M8 12h13M8 18h13M3 6h.01M3 12h.01M3 18h.01")
    val Task = icon("list-todo", "M13 5h8M13 12h8M13 19h8M3 10h4v4H3zM3 17h4v4H3z", "m3 3 2 2 4-4")
    val FormatClose = icon("format-close", "m6 6 12 12m0-12-12 12", strokeWidth = 2.5f)
    val FormatStrike = icon("format-strike", "M17 6c0-2-2-3-5-3s-5 1-5 4c0 2 2 3 5 4s5 2 5 5c0 3-2 5-5 5s-5-2-5-4M4 12h16")
    val FormatUnderline = icon("format-underline", "M6 4v8a6 6 0 0 0 12 0V4M4 21h16")
    val FormatOrdered = icon("format-ordered", "m3 6 2-2v6M9 5h12M9 12h12M9 19h12M3 15c2-2 4 0 2 2l-2 2v1h3", strokeWidth = 1.8f)
    val FormatIndent = icon("format-indent", "M3 4h18M3 20h18M10 9h11M10 15h11M3 9l3 3-3 3z")
    val FormatOutdent = icon("format-outdent", "M3 4h18M3 20h18M10 9h11M10 15h11M6 9l-3 3 3 3z")
    val FormatAlignLeft = icon("format-align-left", "M3 4h12M3 9h18M3 15h12M3 20h18")
    val FormatAlignCenter = icon("format-align-center", "M7 4h10M3 9h18M7 15h10M3 20h18")
    val FormatAlignRight = icon("format-align-right", "M9 4h12M3 9h18M9 15h12M3 20h18")
    val TextStyle = icon("type", "M4 7V4h16v3M9 20h6M12 4v16")
    // A single 24dp optical grid, including the chevron, rather than a nested icon.
    val KeyboardHide = icon("keyboard-hide", "M4 3h16a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1z", "M7 7h.01M11 7h.01M15 7h.01M17 7h.01M7 11h10m-9 8 4 3 4-3")
    val KeyboardShow = icon("keyboard", "M4 5h16a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V7a2 2 0 0 1 2-2z", "M6 9h.01M10 9h.01M14 9h.01M18 9h.01M6 13h.01M10 13h.01M14 13h.01M18 13h.01M8 16h8")

    // Note-specific refinements match the pinned v4 Lucide SVG paths.
    val NoteInsert = icon("circle-plus", "M22 12a10 10 0 1 1-20 0a10 10 0 1 1 20 0", "M8 12h8M12 8v8")
    // Optical weight on the blue diagonal; match neighboring toolbar symbols
    // without changing the shared check or the note button's viewport.
    val NoteDone = icon("note-done", "M20 6 9 17l-5-5", strokeWidth = 2.5f)
    val NoteUndo = icon("undo", "M9 14 4 9l5-5", "M4 9h10.5a5.5 5.5 0 0 1 5.5 5.5a5.5 5.5 0 0 1-5.5 5.5H11")
    val NoteRedo = icon("redo", "m15 14 5-5-5-5", "M20 9H9.5A5.5 5.5 0 0 0 4 14.5A5.5 5.5 0 0 0 9.5 20H13")
    val NoteOutline = icon("list-tree", "M21 12h-8M21 6H8M21 18h-8", "M3 6v4c0 1.1.9 2 2 2h3M3 10v6c0 1.1.9 2 2 2h3")
    val NoteBold = icon("note-bold", "M6 12h9a4 4 0 0 1 0 8H7a1 1 0 0 1-1-1V5a1 1 0 0 1 1-1h7a4 4 0 0 1 0 8")
    val NoteTask = icon("square-check", "M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z", "m9 12 2 2 4-4")
    val NoteMore = icon("note-ellipsis", "M13 12a1 1 0 1 1-2 0a1 1 0 1 1 2 0M20 12a1 1 0 1 1-2 0a1 1 0 1 1 2 0M6 12a1 1 0 1 1-2 0a1 1 0 1 1 2 0")
    val Search = icon("search", "M21 21l-4.35-4.35", "M19 11a8 8 0 1 1-16 0a8 8 0 1 1 16 0")

    // Editor command dock v2. Existing general-purpose paths above stay shared.
    val NotePhoto = icon("image", "M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z", "M11 9a2 2 0 1 1-4 0a2 2 0 1 1 4 0", "m21 15-3.086-3.086a2 2 0 0 0-2.828 0L6 21")
    val NotePhotos = icon("note-images", "M9 3h10a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H9a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z", "M17 21H5a2 2 0 0 1-2-2V7m4 7 4-4 3 3 2-2 5 4M16 7h.01")
    val NoteLink = icon("link", "M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71", "M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71")
    val NoteDivider = icon("note-divider", "M3 12h18")
    val NoteQuote = icon("note-quote", "M4 19V14c0-4 2-7 6-8M4 14h5v5zm11 5v-5c0-4 2-7 6-8m-6 8h5v5z")
    val NoteCode = icon("note-code", "m8 6-6 6 6 6m8-12 6 6-6 6")
    val NoteCodeBlock = icon("note-code-block", "M4.5 4h15a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2h-15a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2z", "m9.5 9-3 3 3 3m5-6 3 3-3 3")
    val NotePastePlain = icon("note-paste-plain", "M9 2.5h6a1 1 0 0 1 1 1v2a1 1 0 0 1-1 1H9a1 1 0 0 1-1-1v-2a1 1 0 0 1 1-1z", "M8 4.5H6a2 2 0 0 0-2 2v13a2 2 0 0 0 2 2v0h12a2 2 0 0 0 2-2v-13a2 2 0 0 0-2-2h-2m-8 7h8m-8 5h6")
    val NoteSource = icon("note-source", "M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8zm0 0v6h6M10 12l-2 2 2 2m4-4 2 2-2 2")
    val NoteAi = icon("note-ai", "M9.5 3 11 8l5 1.5-5 1.5-1.5 5L8 11l-5-1.5L8 8zm8 10 1 3.5 3.5 1-3.5 1-1 3.5-1-3.5-3.5-1 3.5-1zM19 3v4m-2-2h4")
    val NoteExternal = icon("note-open-link", "M13 4h7v7m0-7-9 9m8 1v5a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1h5")
    val NoteRecover = icon("note-recover", "M3 12a9 9 0 1 1 2.6 6.4M3 12V6m0 6h6m3-5v5l3 2")

    private fun icon(name: String, vararg paths: String, autoMirror: Boolean = false, strokeWidth: Float = 2f): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = autoMirror).apply {
            paths.forEach { data ->
                addPath(
                    pathData = addPathNodes(data), pathFillType = PathFillType.NonZero,
                    stroke = SolidColor(Color.Black), strokeLineWidth = strokeWidth,
                    strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
                )
            }
        }.build()
}
