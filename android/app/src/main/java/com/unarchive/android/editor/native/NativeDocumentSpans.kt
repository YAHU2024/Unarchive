package com.unarchive.android.editor.native

import android.graphics.Typeface
import android.graphics.Canvas
import android.graphics.Paint
import android.text.Editable
import android.text.Spanned
import android.text.SpannableStringBuilder
import android.text.Layout
import android.text.TextDirectionHeuristic
import android.text.TextDirectionHeuristics
import android.text.style.AlignmentSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import android.text.style.UpdateLayout
import android.text.style.LeadingMarginSpan
import android.text.style.LineBackgroundSpan
import android.text.style.QuoteSpan
import android.text.style.ReplacementSpan
import android.text.style.CharacterStyle
import android.text.TextPaint
import androidx.core.graphics.ColorUtils
import com.unarchive.android.editor.session.DocumentProjection
import com.unarchive.android.editor.session.ProjectedNode
import com.unarchive.android.editor.session.InlineMark
import com.unarchive.android.editor.session.ProjectAlignment
import com.unarchive.android.editor.session.ProjectBlockStyle
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Only these owned spans are removed; IME, selection and accessibility spans remain untouched. */
object NativeDocumentSpans {
    data class Ink(val quote: Int = 0xFF48484F.toInt(), val link: Int = 0xFF0060CF.toInt(),
        val body: Int = 0xFF202226.toInt(), val paper: Int = 0xFFFFFFFF.toInt(),
        val direction: TextDirectionHeuristic = TextDirectionHeuristics.FIRSTSTRONG_LTR,
        val typeface: Typeface? = null, val taskTouchPx: Int = 0, val taskColor: Int = link)
    private class OwnedUnderline : UnderlineSpan()
    private class OwnedForeground(color: Int) : ForegroundColorSpan(color)
    private class OwnedHighlight(color: Int) : BackgroundColorSpan(color)
    // A paragraph metric changes where lines break, not just how they draw. DynamicLayout
    // only reflows unchanged Editable text on span mutations signalled by UpdateLayout.
    private class OwnedAlignment(private val alignment: Layout.Alignment) : AlignmentSpan, UpdateLayout {
        override fun getAlignment() = alignment
    }
    private class OwnedIndent(private val width: Int) : LeadingMarginSpan, UpdateLayout {
        override fun getLeadingMargin(first: Boolean) = width
        override fun drawLeadingMargin(canvas: Canvas, paint: Paint, x: Int, dir: Int, top: Int,
            baseline: Int, bottom: Int, text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout?) = Unit
    }
    private class OwnedStyle(style: Int) : StyleSpan(style)
    private class OwnedSize(size: Float) : RelativeSizeSpan(size)
    private class OwnedStrike : StrikethroughSpan()
    private class OwnedTypeface : TypefaceSpan("monospace")
    private class OwnedLink(val color: Int) : UnderlineSpan() {
        override fun updateDrawState(paint: TextPaint) {
            super.updateDrawState(paint)
            paint.color = color
        }
    }
    private class OwnedQuoteInk(val color: Int) : CharacterStyle() {
        override fun updateDrawState(paint: TextPaint) { paint.color = color }
    }
    private class OwnedSecondary : CharacterStyle() {
        override fun updateDrawState(paint: TextPaint) { paint.alpha = (paint.alpha * 0.70f).toInt().coerceAtLeast(1) }
    }
    private fun headingScale(level: Int): Float = if (level <= 0) 1f else 1f + (7 - level.coerceIn(1, 6)) * .10f

    private class OwnedMargin(private val label: String, indent: Int, bodyPx: Float,
        extraIndent: Int, headingLevel: Int, baseTypeface: Typeface?) : LeadingMarginSpan, UpdateLayout {
        private val em = bodyPx.coerceAtLeast(1f) * headingScale(headingLevel)
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            textSize = em
            typeface = if (headingLevel > 0) Typeface.create(baseTypeface, (baseTypeface?.style ?: 0) or Typeface.BOLD)
                else baseTypeface
        }
        private val labelWidth = labelPaint.measureText(label)
        private val indentWidth = indent * bodyPx * 0.5f + extraIndent
        override fun getLeadingMargin(first: Boolean): Int = ceil(labelWidth + em * 0.75f + indentWidth).toInt()
        override fun drawLeadingMargin(canvas: Canvas, paint: Paint, x: Int, dir: Int, top: Int,
            baseline: Int, bottom: Int, text: CharSequence, start: Int, end: Int, first: Boolean, layout: android.text.Layout?) {
            if (first) {
                val left = if (dir < 0) x - indentWidth - labelWidth else x + indentWidth
                labelPaint.color = paint.color
                canvas.drawText(label, left, baseline.toFloat(), labelPaint)
            }
        }
    }
    private class OwnedQuote(fontSizePx: Float) : QuoteSpan(0xFF8A929C.toInt(),
        (fontSizePx * 0.10f).toInt().coerceAtLeast(2), (fontSizePx * 0.4f).toInt().coerceAtLeast(4)), UpdateLayout
    /** The replacement owns caret/accessibility geometry; the line callback supplies real layout width. */
    private class OwnedDivider(paper: Int) : ReplacementSpan(), LineBackgroundSpan {
        private val rulePaint = Paint().apply {
            color = if (ColorUtils.calculateLuminance(paper) < 0.5) 0xFFA0A0A0.toInt() else 0xFF818181.toInt()
        }
        init { contentDescription = "分隔线" }

        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
            fm?.let {
                it.ascent = -(paint.fontSpacing * 1.5f).toInt().coerceAtLeast(1)
                it.top = it.ascent
                it.descent = 16
                it.bottom = it.descent
            }
            return 1
        }

        override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int,
            y: Int, bottom: Int, paint: Paint) = Unit

        override fun drawBackground(canvas: Canvas, paint: Paint, left: Int, right: Int, top: Int,
            baseline: Int, bottom: Int, text: CharSequence, start: Int, end: Int, lineNumber: Int) {
            val middle = ((top + bottom) / 2f).roundToInt()
            // The old rule was a 1 physical pixel hairline. Paint an exactly 2px bar.
            canvas.drawRect(left.toFloat(), (middle - 1).toFloat(), right.toFloat(), (middle + 1).toFloat(), rulePaint)
        }
    }

    internal fun isOwned(span: Any): Boolean = span is OwnedStyle || span is OwnedSize || span is OwnedStrike ||
        span is OwnedTypeface || span is OwnedLink || span is OwnedQuoteInk || span is OwnedMargin || span is NativeTaskMargin || span is OwnedQuote || span is OwnedAtomic || span is OwnedSecondary ||
        span is OwnedDivider || span is OwnedUnderline || span is OwnedForeground || span is OwnedHighlight || span is OwnedAlignment || span is OwnedIndent

    internal fun needsMeasurementTail(projection: DocumentProjection, ink: Ink = Ink()): Boolean = projection.nodes.lastOrNull()?.let { block ->
        !block.node.hidden && ((block.start == projection.text.length && block.end == block.start && block.node.atxBody != null) ||
            (ink.taskTouchPx > 0 && block.node.lines.lastOrNull()?.let { row ->
                row.listStyle == com.unarchive.android.editor.session.DocumentListStyle.TASK &&
                    row.start == row.end && row.start + block.start == projection.text.length
            } == true))
    } == true

    internal fun preparedText(projection: DocumentProjection, fontSizePx: Float, ink: Ink): SpannableStringBuilder =
        SpannableStringBuilder(projection.text).also { apply(it, projection, fontSizePx = fontSizePx, ink = ink) }

    /** Remove old metric atoms before replacing their text, not after DynamicLayout reflow. */
    internal fun clearOwnedInRange(editable: Editable, start: Int, end: Int) {
        editable.getSpans(start.coerceIn(0, editable.length), end.coerceIn(start.coerceIn(0, editable.length), editable.length), Any::class.java)
            .filter(::isOwned).forEach(editable::removeSpan)
    }
    internal class OwnedAtomic(val node: com.unarchive.android.editor.session.DocumentAtomicNode) : ReplacementSpan() {
        var horizontalOffset = 0f
        var availableWidth = 1000
        var bitmap: android.graphics.Bitmap? = null
            set(value) { if (field !== value) bitmapDrawn = false; field = value }
        var bitmapDrawn = false; private set
        var imageFailed = false
        private var width = 0f
        private var lineHeight = 0
        private var measuredSize = -1f
        private var columnWidths = emptyList<Float>()
        init { contentDescription = node.text }
        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
            lineHeight = (paint.fontSpacing * 1.5f).toInt().coerceAtLeast(1)
            if (node.kind == "image") {
                width = availableWidth.toFloat()
                val image = bitmap
                val height = if (image != null) (image.height.toFloat() / image.width * width).toInt().coerceIn(lineHeight * 3, availableWidth * 3)
                    else (availableWidth * 0.56f).toInt().coerceAtLeast(lineHeight * 3)
                fm?.let { it.ascent = -lineHeight; it.top = it.ascent; it.descent = height - lineHeight; it.bottom = it.descent }
                return availableWidth
            }
            val rows = if (node.kind == "table") node.rows else listOf(listOf(node.text))
            if (measuredSize != paint.textSize) {
                measuredSize = paint.textSize
                columnWidths = (0 until (rows.maxOfOrNull { it.size } ?: 0)).map { column -> rows.maxOf { paint.measureText(it.getOrNull(column).orEmpty()) } + 32 }
                width = columnWidths.sum().coerceAtLeast(100f)
            }
            fm?.let { it.ascent = -lineHeight; it.top = it.ascent; it.descent = (rows.size - 1).coerceAtLeast(0) * lineHeight + 16; it.bottom = it.descent }
            return width.coerceAtMost(availableWidth.toFloat()).toInt()
        }
        override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int,
            y: Int, bottom: Int, paint: Paint) {
            val oldColor = paint.color
            if (node.kind == "image") {
                val image = bitmap
                if (image != null) {
                    canvas.drawBitmap(image, null, android.graphics.RectF(x, top.toFloat(), x + availableWidth, bottom.toFloat()), paint)
                    bitmapDrawn = true
                } else {
                    paint.alpha = 24; canvas.drawRect(x, top.toFloat(), x + availableWidth, bottom.toFloat(), paint); paint.color = oldColor
                    if (imageFailed) canvas.drawText("图片无法显示，点按查看", x + 16, y.toFloat(), paint)
                }
                return
            }
            val rows = if (node.kind == "table") node.rows else listOf(listOf(if (node.kind == "image") "▧ ${node.text}" else node.text))
            val cellWidths = columnWidths
            canvas.save()
            canvas.clipRect(x, top.toFloat(), x + width.coerceAtMost(availableWidth.toFloat()), bottom.toFloat())
            val clip = canvas.clipBounds
            val firstVisible = ((clip.top - y) / lineHeight - 1).coerceAtLeast(0)
            val lastVisible = ((clip.bottom - y) / lineHeight + 1).coerceAtMost(rows.lastIndex)
            rows.forEachIndexed { rowIndex, row ->
                if (rowIndex < firstVisible || rowIndex > lastVisible) return@forEachIndexed
                var left = x - horizontalOffset
                row.forEachIndexed { column, value ->
                    canvas.drawText(value, left + 12, y + rowIndex * lineHeight.toFloat(), paint)
                    left += cellWidths.getOrElse(column) { 100f }
                }
                if (node.kind == "table") {
                    paint.alpha = 60
                    canvas.drawLine(x, y + rowIndex * lineHeight + 10f, x + width, y + rowIndex * lineHeight + 10f, paint)
                    paint.color = oldColor
                }
            }
            canvas.restore(); paint.color = oldColor
        }
    }

    internal fun sameRenderStyle(old: Any, next: Any): Boolean = when {
        old.javaClass != next.javaClass -> false
        old is NativeTaskMargin && next is NativeTaskMargin -> old.sameStyleAs(next)
        old is OwnedAtomic && next is OwnedAtomic -> old.node == next.node
        old is OwnedStyle && next is OwnedStyle -> old.style == next.style
        old is OwnedSize && next is OwnedSize -> old.sizeChange == next.sizeChange
        old is OwnedLink && next is OwnedLink -> old.color == next.color
        old is OwnedQuoteInk && next is OwnedQuoteInk -> old.color == next.color
        old is OwnedHighlight && next is OwnedHighlight -> old.backgroundColor == next.backgroundColor
        old is OwnedForeground && next is OwnedForeground -> old.foregroundColor == next.foregroundColor
        old is OwnedAlignment && next is OwnedAlignment -> old.alignment == next.alignment
        old is OwnedUnderline || old is OwnedStrike || old is OwnedTypeface -> true
        else -> false
    }

    /** Same text/geometry is not the same styling. Keep spans in unrelated nodes (including decoded atoms). */
    internal fun styleDirtyRange(before: DocumentProjection, after: DocumentProjection): IntRange? {
        if (before.nodes.size != after.nodes.size) return null
        var start = Int.MAX_VALUE
        var end = 0
        for (i in before.nodes.indices) {
            val a = before.nodes[i]
            val b = after.nodes[i]
            if (a.start != b.start || a.end != b.end) return null
            if (a.node === b.node || a.node == b.node || a.node.shifted(b.node.start - a.node.start) == b.node) continue
            start = minOf(start, b.start)
            // Include the layout cell of a zero-width paragraph, not its neighbor.
            end = maxOf(end, maxOf(b.start + 1, b.end))
        }
        return if (start < end) start until end else null
    }

    fun apply(editable: Editable, projection: DocumentProjection, dirtyStart: Int = 0, dirtyEnd: Int = editable.length,
        fontSizePx: Float = 17f, ink: Ink = Ink(), exactBounds: Boolean = false) =
        applyNodes(editable, projection.nodes, dirtyStart, dirtyEnd, fontSizePx, ink, exactBounds)

    internal fun applyNodes(editable: Editable, nodes: List<ProjectedNode>, dirtyStart: Int, dirtyEnd: Int,
        fontSizePx: Float, ink: Ink, exactBounds: Boolean, partialTaskRows: Boolean = false) {
        val touched = nodes.filter {
            if (exactBounds) {
                if (it.start == it.end) it.start in dirtyStart until dirtyEnd else it.end > dirtyStart && it.start < dirtyEnd
            } else it.end >= dirtyStart && it.start <= dirtyEnd
        }
        val from = if (partialTaskRows) dirtyStart else touched.minOfOrNull { it.start } ?: dirtyStart.coerceIn(0, editable.length)
        val bodyEnd = if (partialTaskRows) dirtyEnd else touched.maxOfOrNull { it.end } ?: dirtyEnd.coerceIn(from, editable.length)
        // Paragraph spans own their newline. An adjacent paragraph beginning at `to` is not dirty.
        val buffer = editable as? NativeDocumentBuffer
        val to = when {
            partialTaskRows -> dirtyEnd
            editable.getOrNull(bodyEnd) == '\n' -> bodyEnd + 1
            buffer?.hasMeasurementTail == true && bodyEnd == buffer.documentLength -> editable.length
            else -> bodyEnd
        }
        editable.getSpans(from, to, Any::class.java).forEach {
            if (isOwned(it) && (!exactBounds || editable.getSpanStart(it) < to && editable.getSpanEnd(it) > from)) editable.removeSpan(it)
        }
        fun put(span: Any, start: Int, end: Int, priority: Int = 0, flags: Int = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) {
            if (partialTaskRows && (start < dirtyStart || end > dirtyEnd)) return
            if (start >= 0 && end <= editable.length && end > start)
                editable.setSpan(span, start, end, flags or (priority shl Spanned.SPAN_PRIORITY_SHIFT))
        }
        fun paragraphEnd(end: Int): Int? = when {
            editable.getOrNull(end) == '\n' -> end + 1
            end == editable.length || editable.getOrNull(end - 1) == '\n' -> end
            else -> null
        }
        fun heading(level: Int, start: Int, end: Int, atx: Boolean = false) {
            // Measure the whole editable ATX paragraph, including only its own terminator.
            // An inclusive start gives preedit/first glyph the same paint before the model
            // accepts it. The exclusive end never carries the title into the next row.
            val metricEnd = if (atx && (editable.getOrNull(end) == '\n' ||
                    (buffer?.hasMeasurementTail == true && end == buffer.documentLength))) end + 1 else end
            val flags = if (atx) Spanned.SPAN_INCLUSIVE_EXCLUSIVE else Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            put(OwnedStyle(Typeface.BOLD), start, metricEnd, flags = flags)
            put(OwnedSize(headingScale(level)), start, metricEnd, flags = flags)
        }
        touched.forEach { block ->
            if (block.node.kind == "synthetic-source-summary") {
                put(OwnedSize(0.76f), block.start, block.end)
                put(OwnedSecondary(), block.start, block.end)
            }
            block.node.atomic?.let {
                put(if (it.kind == "divider") OwnedDivider(ink.paper) else OwnedAtomic(it), block.start, block.end)
            }
            block.node.inlineAtoms.forEach { atom -> put(OwnedAtomic(atom.node), block.start + atom.start, block.start + atom.end) }
            if (block.node.headingLevel > 0) heading(block.node.headingLevel, block.start, block.end, atx = block.node.atxBody != null)
            if (block.node.kind == "code_fence" || block.node.kind == "code_block") put(OwnedTypeface(), block.start, block.end)
            var paragraphStyle: ProjectBlockStyle? = null
            block.node.lines.forEachIndexed { index, line ->
                if (index == 0 || line.listStyle != null) paragraphStyle = line.projectStyle
                val start = block.start + line.start
                val end = (block.start + line.end).coerceAtLeast(start + 1).coerceAtMost(editable.length)
                if (partialTaskRows && start !in dirtyStart until dirtyEnd) return@forEachIndexed
                if (line.headingLevel > 0) heading(line.headingLevel, start, block.start + line.end)
                val label = when (line.listStyle) {
                    com.unarchive.android.editor.session.DocumentListStyle.UNORDERED -> "•"
                    com.unarchive.android.editor.session.DocumentListStyle.ORDERED -> "${line.ordinal}."
                    com.unarchive.android.editor.session.DocumentListStyle.TASK -> if (line.checked) "☑" else "☐"
                    null -> null
                }
                val logicalEnd = block.start + line.end
                val taskTail = line.listStyle == com.unarchive.android.editor.session.DocumentListStyle.TASK &&
                    ink.taskTouchPx > 0 && buffer?.hasMeasurementTail == true && logicalEnd == buffer.documentLength
                val paragraphEnd = (if (taskTail) editable.length else paragraphEnd(logicalEnd))
                    ?.takeIf { start == 0 || editable.getOrNull(start - 1) == '\n' }
                val style = paragraphStyle.takeIf { paragraphEnd != null }
                val extraIndent = ((style?.indent ?: 0) * fontSizePx * 0.75f).toInt()
                if (label != null && paragraphEnd != null) {
                    val margin = if (line.listStyle == com.unarchive.android.editor.session.DocumentListStyle.TASK && ink.taskTouchPx > 0) {
                        NativeTaskMargin(line.checked, ink.taskTouchPx, line.indent * fontSizePx * .5f + extraIndent, ink)
                    } else OwnedMargin(label, line.indent, fontSizePx, extraIndent, line.headingLevel, ink.typeface)
                    // Keep the margin attached to the first inserted character of an
                    // empty row and to an appended character in the terminal row.
                    val flags = if (margin is NativeTaskMargin && paragraphEnd == editable.length &&
                        editable.getOrNull(paragraphEnd - 1) != '\n') Spanned.SPAN_INCLUSIVE_INCLUSIVE
                        else if (margin is NativeTaskMargin) Spanned.SPAN_INCLUSIVE_EXCLUSIVE
                        else Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    put(margin, start, paragraphEnd, flags = flags)
                }
                if (style != null && paragraphEnd != null) {
                    if (label == null && extraIndent > 0) put(OwnedIndent(extraIndent), start, paragraphEnd)
                    val rtl = ink.direction.isRtl(editable, start, paragraphEnd - start)
                    val alignment = when (style.alignment) {
                        ProjectAlignment.CENTER -> Layout.Alignment.ALIGN_CENTER
                        ProjectAlignment.LEFT -> if (rtl) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL
                        ProjectAlignment.RIGHT -> if (rtl) Layout.Alignment.ALIGN_NORMAL else Layout.Alignment.ALIGN_OPPOSITE
                    }
                    put(OwnedAlignment(alignment), start, paragraphEnd)
                }
                if (line.quoteDepth > 0) {
                    if (paragraphEnd != null) put(OwnedQuote(fontSizePx), start, paragraphEnd)
                    // Leave link ranges out of the gray span; neither span
                    // ordering nor an ordinary underline should color a link.
                    var from = start
                    block.node.marks.asSequence().filter { it.kind == InlineMark.LINK &&
                        block.start + it.start < end && block.start + it.end > start }.sortedBy { it.start }.forEach { link ->
                        put(OwnedQuoteInk(ink.quote), from, minOf(end, block.start + link.start), priority = 1)
                        from = maxOf(from, minOf(end, block.start + link.end))
                    }
                    put(OwnedQuoteInk(ink.quote), from, end, priority = 1)
                }
            }
            block.node.marks.forEach { mark ->
                val start = block.start + mark.start; val end = block.start + mark.end
                when (mark.kind) {
                    InlineMark.BOLD -> put(OwnedStyle(Typeface.BOLD), start, end)
                    InlineMark.ITALIC -> put(OwnedStyle(Typeface.ITALIC), start, end)
                    InlineMark.STRIKE -> put(OwnedStrike(), start, end)
                    InlineMark.CODE -> put(OwnedTypeface(), start, end)
                    InlineMark.LINK -> put(OwnedLink(ink.link), start, end, priority = 1)
                }
            }
            val strikes = block.node.marks.filter { it.kind == InlineMark.STRIKE }
            val inlineStyles = block.node.projectInline
            if (strikes.isNotEmpty()) {
                val gray = ProjectFormatPalette.strikeColor(ink.paper)
                // The inline palette below handles intersections (including highlight
                // backing). Paint only the gaps here, with no competing foreground spans.
                strikes.forEach { strike ->
                    var from = strike.start
                    for (range in inlineStyles) {
                        if (range.start >= strike.end) break
                        if (range.end <= from) continue
                        put(OwnedForeground(gray), block.start + from, block.start + range.start)
                        from = range.end
                    }
                    put(OwnedForeground(gray), block.start + from, block.start + strike.end)
                }
            }
            inlineStyles.forEach { range ->
                val start = block.start + range.start
                val end = block.start + range.end
                if (range.style.underline) put(OwnedUnderline(), start, end)
                // Split by inherited color so highlighting never gives quoted links the quote tint.
                val boundaries = sortedSetOf(range.start, range.end)
                val links = block.node.marks.filter { it.kind == InlineMark.LINK && it.start < range.end && it.end > range.start }
                val quotes = block.node.lines.filter { it.quoteDepth > 0 && it.start < range.end && it.end > range.start }
                links.forEach { boundaries.add(maxOf(range.start, it.start)); boundaries.add(minOf(range.end, it.end)) }
                quotes.forEach { boundaries.add(maxOf(range.start, it.start)); boundaries.add(minOf(range.end, it.end)) }
                val inlineStrikes = strikes.filter { it.start < range.end && it.end > range.start }
                inlineStrikes.forEach { boundaries.add(maxOf(range.start, it.start)); boundaries.add(minOf(range.end, it.end)) }
                boundaries.zipWithNext().forEach { (a, b) ->
                    val inherited = when {
                        links.any { a in it.start until it.end } -> ink.link
                        quotes.any { a in it.start until it.end } -> ink.quote
                        else -> ink.body
                    }
                    val colors = ProjectFormatPalette.resolve(range.style, ink, inherited,
                        struck = inlineStrikes.any { a in it.start until it.end })
                    colors.foreground?.let { put(OwnedForeground(it), a + block.start, b + block.start) }
                    colors.background?.let { put(OwnedHighlight(it), a + block.start, b + block.start) }
                }
            }
        }
    }
}
