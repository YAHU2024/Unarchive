package com.unarchive.android.editor.session

import java.util.Locale
import org.intellij.markdown.ast.ASTNode

enum class ProjectForeground { GRAY, RED, AMBER, GREEN, BLUE, WHITE }
enum class ProjectHighlight { PINK, ORANGE, YELLOW, GREEN, BLUE, PURPLE }
enum class ProjectAlignment { LEFT, CENTER, RIGHT }

data class ProjectInlineStyle(
    val underline: Boolean, val foreground: ProjectForeground?, val highlight: ProjectHighlight?,
)

data class ProjectBlockStyle(val alignment: ProjectAlignment, val indent: Int)

/** All offsets other than visible [start]/[end] are relative to the owning node's raw source. */
sealed interface DocumentPairedRange {
    val start: Int
    val end: Int
    val sourceStart: Int
    val sourceEnd: Int
    val contentStart: Int
    val contentEnd: Int
}

data class ProjectInlineRange(
    override val start: Int, override val end: Int, override val sourceStart: Int, override val sourceEnd: Int,
    override val contentStart: Int, override val contentEnd: Int, val style: ProjectInlineStyle,
) : DocumentPairedRange

internal fun DocumentNode.pairedRanges(): List<DocumentPairedRange> =
    if (projectInline.isEmpty()) marks else marks + projectInline

/** Read the v1 project dialect without feeding its spans into Markdown delimiter recognition. */
internal object ProjectFormatMarkup {
    const val STEM = "data-unarchive-"
    private val closeTag = "</span>"
    private val markOpen = Regex("""(?i)^<(em|del)(?=[\s/>])""")
    private val markClose = Regex("""(?i)</(em|del)\s*>""")

    fun markTags(kind: InlineMark): Pair<String, String>? {
        val tag = when (kind) {
            InlineMark.ITALIC -> "em"
            InlineMark.STRIKE -> "del"
            else -> return null
        }
        return "<$tag data-unarchive-mark=\"v1\">" to "</$tag>"
    }

    private val supportedMarks = listOf(InlineMark.ITALIC, InlineMark.STRIKE)
        .associateBy { checkNotNull(markTags(it)).first }
    private val spanStart = Regex("""(?i)^<span(?=[\s/>])""")
    private val spanEnd = Regex("""(?i)</span\s*>""")
    private val inline = Regex("""<span data-unarchive-inline="v1(;u)?(?:;fg=(gray|red|amber|green|blue|white))?(?:;bg=(pink|orange|yellow|green|blue|purple))?">""")
    private val block = Regex("""<span data-unarchive-block="v1(?:;align=(center|right))?(?:;indent=([1-4]))?">""")
    private val headingKinds = (1..6).map { "ATX_$it" }.toSet()
    private val rootKinds = setOf("PARAGRAPH", "BLOCK_QUOTE", "UNORDERED_LIST", "ORDERED_LIST") + headingKinds
    private val ignored = setOf("CODE_SPAN", "CODE_FENCE", "CODE_BLOCK", "HTML_BLOCK", "IMAGE", "LINK_DESTINATION", "LINK_TITLE", "LINK_LABEL")

    private data class Open(
        val start: Int, val end: Int, val inline: ProjectInlineStyle?, val block: ProjectBlockStyle?,
        var nested: Boolean,
    )
    private data class Marker(
        val start: Int, val bodyStart: Int, val bodyEnd: Int, val end: Int, val rootKind: String,
        val inline: ProjectInlineStyle?, val block: ProjectBlockStyle?, val mark: InlineMark? = null,
    )
    private data class ErasedMarker(val marker: Marker, val start: Int, val end: Int)
    private data class Placement(val nodeIndex: Int, val marker: ErasedMarker, val lineIndex: Int = -1)

    // The first AST is only a lexical/context gate. Payloads must not participate in the final AST.
    fun decode(
        raw: String, normalized: String, normalizedToRaw: List<Int>, root: ASTNode, frontEnd: Int, shift: Int,
        parseWithoutMarkup: (String) -> List<DocumentNode>,
    ): List<DocumentNode>? {
        val discovered = candidates(normalized, normalizedToRaw, root, frontEnd).sortedBy(Marker::start)
        if (discovered.isEmpty()) return null
        var retained = discovered
        // A false candidate can change a protected block in the erased AST. Revalidate the rest
        // after removal, strictly bounding speculative parses for malformed input.
        repeat(3) {
            val erased = ErasedSource(raw, retained)
            val nodes = parseWithoutMarkup(erased.text)
            val placements = erased.markers.mapNotNull { place(it, nodes, shift) }
            if (placements.size == retained.size) return rebase(raw, shift, erased, nodes, placements)
            if (placements.isEmpty()) return null
            retained = placements.map { it.marker.marker }
        }
        return null
    }

    private fun candidates(text: String, rawOffsets: List<Int>, root: ASTNode, frontEnd: Int): List<Marker> = buildList {
        fun scan(scope: ASTNode, rootKind: String) {
            val stack = ArrayDeque<Open>()
            val markStacks = mutableMapOf<String, ArrayDeque<Pair<Int, InlineMark?>>>()
            fun marker(start: Int, bodyStart: Int, bodyEnd: Int, end: Int, mark: InlineMark) =
                Marker(rawOffsets[start], rawOffsets[bodyStart], rawOffsets[bodyEnd], rawOffsets[end], rootKind.lowercase(Locale.ROOT), null, null, mark)
            fun token(node: ASTNode) {
                val kind = node.kind()
                if (kind in ignored) return
                if (kind != "HTML_TAG") {
                    node.children.forEach(::token)
                    return
                }
                val tag = text.substring(node.startOffset, node.endOffset)
                markOpen.find(tag)?.let { opening ->
                    if (!tag.endsWith("/>")) {
                        val name = opening.groupValues[1].lowercase(Locale.ROOT)
                        markStacks.getOrPut(name) { ArrayDeque() }.addLast(node.startOffset to supportedMarks[tag])
                    }
                    return
                }
                markClose.matchEntire(tag)?.let { closing ->
                    val name = closing.groupValues[1].lowercase(Locale.ROOT)
                    val (start, mark) = markStacks[name]?.removeLastOrNull() ?: return
                    val tags = mark?.let(::markTags) ?: return
                    val bodyStart = start + tags.first.length
                    if (tag == tags.second && bodyStart < node.startOffset &&
                        (bodyStart until node.startOffset).none { text[it] == '\n' }) {
                        add(marker(start, bodyStart, node.startOffset, node.endOffset, mark))
                    }
                    return
                }
                if (spanStart.containsMatchIn(tag) && !tag.endsWith("/>")) {
                    stack.lastOrNull()?.nested = true
                    val inlineValue = inline.matchEntire(tag)?.groupValues?.let { (_, under, fg, bg) ->
                        ProjectInlineStyle(under.isNotEmpty(), fg.takeIf(String::isNotEmpty)?.let { ProjectForeground.valueOf(it.uppercase(Locale.ROOT)) },
                            bg.takeIf(String::isNotEmpty)?.let { ProjectHighlight.valueOf(it.uppercase(Locale.ROOT)) })
                            .takeUnless { !it.underline && it.foreground == null && it.highlight == null }
                    }
                    val blockValue = block.matchEntire(tag)?.groupValues?.let { (_, align, indent) ->
                        ProjectBlockStyle(align.takeIf(String::isNotEmpty)?.let { ProjectAlignment.valueOf(it.uppercase(Locale.ROOT)) }
                            ?: ProjectAlignment.LEFT, indent.toIntOrNull() ?: 0)
                            .takeUnless { it.alignment == ProjectAlignment.LEFT && it.indent == 0 }
                    }
                    stack.addLast(Open(node.startOffset, node.endOffset, inlineValue, blockValue, stack.isNotEmpty()))
                    return
                }
                if (!spanEnd.matches(tag)) return
                val open = stack.removeLastOrNull() ?: return
                if (tag != closeTag || open.nested || (open.inline == null && open.block == null)) return
                if (open.block != null && open.end != node.startOffset) return
                if (open.inline != null && (open.end == node.startOffset ||
                        (open.end until node.startOffset).any { text[it] == '\n' })) return
                add(Marker(rawOffsets[open.start], rawOffsets[open.end], rawOffsets[node.startOffset],
                    rawOffsets[node.endOffset], rootKind.lowercase(Locale.ROOT), open.inline, open.block))
            }
            token(scope)
        }
        fun visit(node: ASTNode, rootKind: String) {
            when (node.kind()) {
                in ignored -> Unit
                "PARAGRAPH", "ATX_CONTENT" -> scan(node, rootKind)
                else -> node.children.forEach { visit(it, rootKind) }
            }
        }
        root.children.forEach { if (it.startOffset >= frontEnd && it.kind() in rootKinds) visit(it, it.kind()) }
    }

    private fun place(marker: ErasedMarker, nodes: List<DocumentNode>, shift: Int): Placement? {
        val global = marker.start + shift
        val index = nodes.binarySearchBy(global) { it.start }.let { if (it < 0) -it - 2 else it }
        val node = nodes.getOrNull(index) ?: return null
        val start = global - node.start
        val end = marker.end + shift - node.start
        if (node.hidden || node.atomic != null || node.kind != marker.marker.rootKind || start !in 0 until node.raw.length || end > node.raw.length) return null
        if (marker.marker.block != null) {
            // An alignment/indent marker is only valid at a real block or list-item body,
            // after any existing Markdown prefix, and must never create an empty block.
            val line = node.lines.indexOfFirst { line ->
                val contentStart = node.atxBody?.start ?: line.contentSourceStart
                contentStart == start && !line.codeBlock && (line.sourceStart == 0 || line.listStyle != null) &&
                    hasText(node, start, rawLineEnd(node.raw, line.sourceStart))
            }
            return if (line < 0) null else Placement(index, marker, line)
        }
        if (node.marks.any { it.kind == InlineMark.CODE && it.sourceStart < end && it.sourceEnd > start } ||
            node.inlineAtoms.any { it.sourceStart < end && it.sourceEnd > start }) return null
        if (!hasText(node, start, end)) return null
        return Placement(index, marker)
    }

    private fun rawLineEnd(raw: String, start: Int) = raw.indexOf('\n', start).takeIf { it >= 0 } ?: raw.length

    private fun hasText(node: DocumentNode, start: Int, end: Int): Boolean {
        val offsets = node.characterSources
        for (i in offsets.lowerBound(start) until offsets.size) {
            val offset = offsets[i]
            if (offset >= end) break
            if (!node.raw[offset].isWhitespace()) return true
        }
        return false
    }

    private fun List<Int>.lowerBound(target: Int): Int {
        var left = 0
        var right = size
        while (left < right) {
            val mid = (left + right) ushr 1
            if (this[mid] < target) left = mid + 1 else right = mid
        }
        return left
    }

    private class ErasedSource(raw: String, retained: List<Marker>) {
        private val origins = IntArray(raw.length - retained.sumOf { it.bodyStart - it.start + it.end - it.bodyEnd })
        private val rawLength = raw.length
        val markers = ArrayList<ErasedMarker>(retained.size)
        val text = buildString(origins.size) {
            fun copy(from: Int, to: Int) {
                for (i in from until to) { origins[length] = i; append(raw[i]) }
            }
            // Decorations may wrap the same characters. Remove only tag ranges, not their bodies.
            val tags = retained.flatMap { marker ->
                listOf(marker.start until marker.bodyStart, marker.bodyEnd until marker.end)
            }.filterNot { it.isEmpty() }.sortedBy { it.first }
            var last = 0
            for (tag in tags) {
                copy(last, tag.first)
                last = tag.last + 1
            }
            copy(last, raw.length)
            fun position(rawOffset: Int): Int = origins.binarySearch(rawOffset).let { if (it >= 0) it else -it - 1 }
            retained.forEach { marker -> markers += ErasedMarker(marker, position(marker.bodyStart), position(marker.bodyEnd)) }
        }
        fun before(offset: Int): Int = if (offset == 0) 0 else origins[offset - 1] + 1
        fun after(offset: Int): Int = origins.getOrNull(offset) ?: rawLength
    }

    private fun rebase(raw: String, shift: Int, erased: ErasedSource, nodes: List<DocumentNode>, placements: List<Placement>): List<DocumentNode> {
        val byNode = placements.groupBy(Placement::nodeIndex)
        return nodes.mapIndexed { index, node ->
            val base = node.start - shift
            val start = erased.before(base)
            val end = erased.after(node.end - shift)
            fun before(offset: Int) = erased.before(base + offset) - start
            fun after(offset: Int) = erased.after(base + offset) - start
            val placed = byNode[index].orEmpty()
            val lineMarkers = placed.filter { it.lineIndex >= 0 }.associate { it.lineIndex to it.marker.marker }
            node.copy(
                start = shift + start, end = shift + end, raw = raw.substring(start, end),
                characterSources = node.characterSources.map(::after),
                marks = node.marks.map {
                    it.copy(sourceStart = after(it.sourceStart), sourceEnd = before(it.sourceEnd),
                        contentStart = before(it.contentStart), contentEnd = after(it.contentEnd))
                } + placed.mapNotNull { item ->
                    val marker = item.marker.marker
                    marker.mark?.let { kind ->
                        DocumentMark(kind, node.characterSources.lowerBound(item.marker.start - base),
                            node.characterSources.lowerBound(item.marker.end - base), marker.start - start, marker.end - start,
                            marker.bodyStart - start, marker.bodyEnd - start, projectMarker = true)
                    }
                },
                lines = node.lines.mapIndexed { lineIndex, line ->
                    line.copy(sourceStart = before(line.sourceStart), contentSourceStart = before(line.contentSourceStart),
                        projectStyle = lineMarkers[lineIndex]?.block, projectMarkerEnd = lineMarkers[lineIndex]?.end?.minus(start))
                },
                inlineAtoms = node.inlineAtoms.map { it.copy(sourceStart = after(it.sourceStart), sourceEnd = before(it.sourceEnd)) },
                atxBody = node.atxBody?.let { AtxHeadingBody(before(it.start), after(it.end)) },
                projectInline = placed.mapNotNull { item ->
                    val marker = item.marker.marker
                    marker.inline?.let { style ->
                        ProjectInlineRange(node.characterSources.lowerBound(item.marker.start - base),
                            node.characterSources.lowerBound(item.marker.end - base), marker.start - start, marker.end - start,
                            marker.bodyStart - start, marker.bodyEnd - start, style)
                    }
                },
            )
        }
    }

    private fun ASTNode.kind(): String = type.toString().substringAfter(':')
}
