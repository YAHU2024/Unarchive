package com.unarchive.android.editor.session

import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser

/** All offsets in the owned model are UTF-16 offsets. No Android/Compose types live here. */
data class DocumentSelection(val anchor: Int = 0, val focus: Int = anchor) {
    val start: Int get() = minOf(anchor, focus)
    val end: Int get() = maxOf(anchor, focus)
    val isCollapsed: Boolean get() = anchor == focus
}

enum class InlineMark { BOLD, ITALIC, STRIKE, CODE, LINK }

data class DocumentLineStyle(
    val start: Int, val end: Int, val sourceStart: Int,
    val contentSourceStart: Int = sourceStart,
    val listStyle: DocumentListStyle? = null, val ordinal: Int = 1, val checked: Boolean = false,
    val indent: Int = 0, val quoteDepth: Int = 0, val codeBlock: Boolean = false,
    val projectStyle: ProjectBlockStyle? = null,
    val projectMarkerEnd: Int? = null,
    val headingLevel: Int = 0,
)

data class DocumentAtomicNode(val kind: String, val text: String, val destination: String? = null,
    val rows: List<List<String>> = emptyList())
data class DocumentInlineAtom(val start: Int, val end: Int, val sourceStart: Int, val sourceEnd: Int, val node: DocumentAtomicNode)

data class DocumentMark(
    val kind: InlineMark, override val start: Int, override val end: Int,
    override val sourceStart: Int, override val sourceEnd: Int, override val contentStart: Int, override val contentEnd: Int,
    val destination: String? = null,
    val projectMarker: Boolean = false,
) : DocumentPairedRange

/** Source-relative bounds of the inline body of a real ATX heading. */
data class AtxHeadingBody(val start: Int, val end: Int)

data class DocumentNode(
    val id: Long,
    val start: Int,
    val end: Int,
    val kind: String,
    val raw: String,
    val text: String,
    /** Relative to [start], so untouched nodes can move without copying their maps. */
    val characterSources: List<Int>,
    val headingLevel: Int = 0,
    val marks: List<DocumentMark> = emptyList(),
    val hidden: Boolean = false,
    val lines: List<DocumentLineStyle> = emptyList(),
    val atomic: DocumentAtomicNode? = null,
    val synthetic: Boolean = false,
    val inlineAtoms: List<DocumentInlineAtom> = emptyList(),
    val atxBody: AtxHeadingBody? = null,
    val projectInline: List<ProjectInlineRange> = emptyList(),
) {
    fun shifted(delta: Int): DocumentNode = if (delta == 0) this else copy(start = start + delta, end = end + delta)
}

data class ProjectedNode(val node: DocumentNode, val start: Int, val end: Int)

data class DocumentProjection(
    val text: String,
    val nodes: List<ProjectedNode>,
    val characterSources: List<Int>,
    val sourceLength: Int,
) {
    fun sourceOffset(offset: Int, endAffinity: Boolean = false): Int {
        val safe = offset.coerceIn(0, text.length)
        // Nodes are ordered and may share a boundary (hidden or empty rows).
        // Start with the earliest end at this offset to retain the original affinity.
        var low = 0
        var high = nodes.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (nodes[mid].end < safe) low = mid + 1 else high = mid
        }
        var node: ProjectedNode? = null
        while (low < nodes.size && nodes[low].start <= safe) {
            val candidate = nodes[low++]
            if (!candidate.node.hidden) { node = candidate; break }
        }
        val emptyHeading = node?.node?.atxBody
        if (!endAffinity && emptyHeading != null && node.start == node.end) {
            return node.node.start + emptyHeading.start
        }
        if (node != null && node.node.characterSources.isNotEmpty()) {
            val local = safe - node.start
            if (endAffinity && local == 0) return node.node.start
            if (node.node.atomic != null) return if (local == 0 && !endAffinity) node.node.start else node.node.end
            node.node.inlineAtoms.firstOrNull { local == it.start || local == it.end && endAffinity }?.let {
                return node.node.start + if (local == it.end) it.sourceEnd else it.sourceStart
            }
            node.node.lines.lastOrNull { it.start == local && it.end == local }?.let { return node.node.start + it.contentSourceStart }
            return if (local == node.node.characterSources.size || (endAffinity && local > 0)) {
                node.node.start + node.node.characterSources[local - 1] + 1
            } else node.node.start + node.node.characterSources[local]
        }
        if (safe == text.length) return characterSources.lastOrNull()?.plus(1) ?: sourceLength
        return characterSources[safe]
    }

    fun projectedOffset(sourceOffset: Int): Int {
        if (characterSources.isEmpty()) return 0
        var low = 0
        var high = characterSources.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (characterSources[middle] < sourceOffset) low = middle + 1 else high = middle
        }
        return low
    }
}

data class DocumentParseDiagnostics(
    val fullParses: Long = 0, val incrementalParses: Long = 0,
    val parsedCharacters: Long = 0, val lastParsedCharacters: Int = 0,
    val lastFallbackReason: String? = null,
)

/** AST parsing is a projection only: raw source slices remain the persistence authority. */
class MarkdownDocumentParser {
    private var nextId = 1L
    private var referenceDefinitions = emptyMap<String, String>()
    var diagnostics = DocumentParseDiagnostics()
        private set

    fun parse(source: String, previous: List<DocumentNode> = emptyList(), patch: SourceReplacement? = null): List<DocumentNode> {
        referenceDefinitions = Regex("(?m)^ {0,3}\\[([^]]+)]:[ \\t]*<?([^\\s>]+)>?.*$").findAll(source)
            .associate { it.groupValues[1].trim().lowercase() to it.groupValues[2] }
        val parsed = parseRaw(source, 0)
        diagnostics = diagnostics.copy(fullParses = diagnostics.fullParses + 1,
            parsedCharacters = diagnostics.parsedCharacters + source.length,
            lastParsedCharacters = source.length, lastFallbackReason = if (patch == null) "initial-load" else "explicit-source")
        return bind(parsed, previous, patch)
    }

    fun update(source: String, previous: List<DocumentNode>, patch: SourceReplacement): List<DocumentNode> {
        // Separating blank lines are not AST nodes, but ordinary input there belongs to
        // the adjacent container window. Never classify a mapped gap as a whole-document edit.
        val first = previous.indexOfLast { it.start <= patch.start }.coerceAtLeast(0)
        val last = previous.indexOfFirst { it.end >= patch.end }.let { if (it < 0) previous.lastIndex else it }.coerceAtLeast(first)
        if (first < 0 || last < first || previous.subList(first, last + 1).any { it.hidden || it.kind !in LOCAL_KINDS }) {
            return parse(source, previous, patch)
        }
        // Complete root containers plus neighbors. A new fence/definition requires full context.
        if (patch.replacement.contains("```") || patch.replacement.contains("~~~") ||
            patch.replacement.contains("<!--") || Regex("(?m)^ {0,3}\\[[^]]+]:").containsMatchIn(patch.replacement)) {
            return parse(source, previous, patch)
        }
        val from = (first - 1).coerceAtLeast(0)
        val to = (last + 1).coerceAtMost(previous.lastIndex)
        // Leading gaps are not AST roots. If this window owns the first
        // root, start before the patch, not in the middle of new input.
        val start = if (from == 0) 0 else previous[from].start
        val oldEnd = if (to < previous.lastIndex) previous[to + 1].start else source.length - patch.delta
        val end = oldEnd + patch.delta
        if (start !in 0..end || end > source.length) return parse(source, previous, patch)
        val parsed = parseRaw(source.substring(start, end), start)
        val rebound = bind(parsed, previous.subList(from, to + 1), patch)
        diagnostics = diagnostics.copy(incrementalParses = diagnostics.incrementalParses + 1,
            parsedCharacters = diagnostics.parsedCharacters + end - start,
            lastParsedCharacters = end - start, lastFallbackReason = null)
        return buildList {
            addAll(previous.subList(0, from)); addAll(rebound)
            previous.subList(to + 1, previous.size).forEach { add(it.shifted(patch.delta)) }
        }
    }

    private fun bind(nodes: List<DocumentNode>, previous: List<DocumentNode>, patch: SourceReplacement?): List<DocumentNode> {
        val consumed = mutableSetOf<Long>()
        return nodes.map { node ->
            val old = previous.firstOrNull { prior ->
                prior.id !in consumed && prior.kind == node.kind && prior.raw == node.raw &&
                    (prior.start == node.start || patch != null && prior.start >= patch.end && prior.start + patch.delta == node.start)
            } ?: previous.firstOrNull { prior ->
                patch != null && prior.id !in consumed && prior.start == node.start && prior.start <= patch.start && prior.end >= patch.end
            }
            val id = old?.id ?: nextId++
            consumed += id
            node.copy(id = id)
        }
    }

    private fun parseRaw(raw: String, shift: Int, readProjectMarkup: Boolean = true): List<DocumentNode> {
        if (raw.isEmpty()) return listOf(DocumentNode(0, shift, shift, "paragraph", "", "", emptyList()))
        val normalized = StringBuilder()
        val sourceOffsets = ArrayList<Int>(raw.length + 1)
        var cursor = 0
        while (cursor < raw.length) {
            sourceOffsets += cursor
            if (raw[cursor] == '\r' && raw.getOrNull(cursor + 1) == '\n') { normalized.append('\n'); cursor += 2 }
            else normalized.append(raw[cursor++])
        }
        sourceOffsets += raw.length
        val markdown = normalized.toString()
        val frontEnd = if (shift == 0 && markdown.startsWith("---\n")) {
            frontMatterDelimiter.findAll(markdown).drop(1).firstOrNull()?.let { close ->
                // The closing line's EOL belongs to metadata, never to an editable line.
                val lineEnd = close.range.last + 1
                val afterCloser = lineEnd + if (markdown.getOrNull(lineEnd) == '\n') 1 else 0
                // Both project generators emit exactly one separator blank. Keep
                // additional author-created lines and any gaps in other Markdown.
                afterCloser + if (markdown.getOrNull(afterCloser) == '\n' &&
                    isGeneratedHeader(markdown.substring(0, lineEnd))) 1 else 0
            } ?: markdown.length
        } else 0
        val root = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(markdown as CharSequence)
        if (readProjectMarkup && markdown.contains(ProjectFormatMarkup.STEM)) {
            ProjectFormatMarkup.decode(raw, markdown, sourceOffsets, root, frontEnd, shift) {
                parseRaw(it, shift, readProjectMarkup = false)
            }?.let { return it }
        }
        val definitions = referenceDefinitions
        val result = mutableListOf<DocumentNode>()
        if (frontEnd > 0) {
            val end = sourceOffsets[frontEnd]
            result += DocumentNode(0, shift, shift + end, "front-matter", raw.substring(0, end), "", emptyList(), hidden = true)
        }
        root.children.filter { it.endOffset > frontEnd && it.startOffset >= frontEnd && it.type.toString() != "Markdown:EOL" && it.endOffset > it.startOffset }
            .forEach { ast ->
                val start = sourceOffsets[ast.startOffset]
                val end = sourceOffsets[ast.endOffset]
                val slice = raw.substring(start, end)
                val kind = ast.type.toString().removePrefix("Markdown:").lowercase()
                if (kind == "link_definition") {
                    result += DocumentNode(0, shift + start, shift + end, kind, slice, "", emptyList(), hidden = true)
                    return@forEach
                }
                val hidden = BooleanArray(slice.length)
                val markRanges = mutableListOf<RawMark>()
                val rawAtoms = mutableListOf<RawAtomic>()
                val level = kind.takeIf { it.startsWith("atx_") }?.removePrefix("atx_")?.toIntOrNull() ?: 0
                val headingBody = if (level == 0) null else atxOpening.find(slice)?.let { opening ->
                    val startOfBody = opening.range.last + 1
                    val endOfBody = atxClosing.find(slice)?.range?.first?.coerceAtLeast(startOfBody) ?: slice.length
                    hidden.fill(true, 0, startOfBody)
                    hidden.fill(true, endOfBody, slice.length)
                    AtxHeadingBody(startOfBody, endOfBody)
                }
                fun hide(from: Int, to: Int) { for (index in from.coerceAtLeast(0) until to.coerceAtMost(hidden.size)) hidden[index] = true }
                // A LIST_ITEM can contain an ATX heading without making its list a document heading.
                val nestedHeadings = mutableMapOf<Int, Pair<Int, Int>>()
                ast.walk().forEach { child ->
                    val type = child.type.toString().removePrefix("Markdown:")
                    val a = sourceOffsets[child.startOffset] - start
                    val b = sourceOffsets[child.endOffset] - start
                    if (a < 0 || b > slice.length) return@forEach
                    val token = slice.substring(a, b)
                    if (level == 0 && type.startsWith("ATX_")) {
                        val nestedLevel = type.removePrefix("ATX_").toIntOrNull()
                        if (nestedLevel in 1..6) nestedHeadings[a] = checkNotNull(nestedLevel) to b
                    }
                    val mark = when (type) { "STRONG" -> InlineMark.BOLD; "EMPH" -> InlineMark.ITALIC; "STRIKETHROUGH" -> InlineMark.STRIKE; "CODE_SPAN" -> InlineMark.CODE; else -> null }
                    if (mark != null && token.length > 1) {
                        val delimiter = if (mark == InlineMark.BOLD || mark == InlineMark.STRIKE) 2 else if (mark == InlineMark.CODE) token.takeWhile { it == '`' }.length else 1
                        if (delimiter * 2 <= token.length) {
                            hide(a, a + delimiter); hide(b - delimiter, b)
                            markRanges += RawMark(mark, a, b, a + delimiter, b - delimiter)
                        }
                    }
                    if (type == "ESCAPED_CHAR" && token.startsWith("\\")) hide(a, a + 1)
                    // Preserve the complete label while the URL remains in the authoritative source.
                    if (type == "INLINE_LINK" && token.startsWith("[")) {
                        val close = token.indexOf("](")
                        if (close >= 1 && token.endsWith(")")) {
                            hide(a, a + 1); hide(a + close, b)
                            markRanges += RawMark(InlineMark.LINK, a, b, a + 1, a + close,
                                token.substring(close + 2, token.length - 1).substringBefore(" \"").trim('<', '>'))
                        }
                    }
                    if ((type == "FULL_REFERENCE_LINK" || type == "SHORT_REFERENCE_LINK") && token.startsWith("[")) {
                        val labelEnd = token.indexOf(']')
                        if (labelEnd > 0) {
                            val label = token.substring(1, labelEnd)
                            val reference = token.substring(labelEnd + 1).removePrefix("[").removeSuffix("]").ifBlank { label }
                            val destination = definitions[reference.trim().lowercase()]
                            if (destination != null) {
                                hide(a, a + 1); hide(a + labelEnd, b)
                                markRanges += RawMark(InlineMark.LINK, a, b, a + 1, a + labelEnd, destination)
                            }
                        }
                    }
                    if (type == "IMAGE" && token.startsWith("![")) {
                        val image = Regex("^!\\[([^]]*)]\\(([^\\s)]+)(?:[ \\t]+\"[^\"]*\")?\\)$").matchEntire(token)
                        val referenceImage = Regex("^!\\[([^]]*)](?:\\[([^]]*)])?$").matchEntire(token)
                        val destination = image?.groupValues?.get(2) ?: referenceImage?.let { reference ->
                            definitions[reference.groupValues[2].ifBlank { reference.groupValues[1] }.lowercase()]
                        }
                        if (destination != null) {
                            val alt = image?.groupValues?.get(1) ?: referenceImage!!.groupValues[1]
                            rawAtoms += RawAtomic(a, b, DocumentAtomicNode("image", alt.ifBlank { "图片" }, destination))
                            hide(a, b)
                        }
                    }
                }
                if (kind != "code_fence" && kind != "code_block") {
                    // IntelliJ represents several escaped punctuation tokens as TEXT leaves.
                    // Remove exactly the escape byte, retaining a precise source map.
                    Regex("\\\\[\\\\`*_{}\\[\\]()#+.!<>|~-]").findAll(slice).forEach { escaped ->
                        val position = escaped.range.first
                        if (markRanges.none { it.kind == InlineMark.CODE && position >= it.contentStart && position < it.contentEnd }) hide(position, position + 1)
                    }
                }
                val rawLines = mutableListOf<RawLine>()
                var lineStart = 0
                slice.split('\n').forEach { lineWithCr ->
                    val line = lineWithCr.removeSuffix("\r")
                    var prefixEnd = 0
                    var quoteDepth = 0
                    if (kind == "block_quote") {
                        val quote = Regex("^(?: {0,3}>[ \\t]?)+").find(line)
                        if (quote != null) {
                            prefixEnd = quote.value.length; quoteDepth = quote.value.count { it == '>' }
                            hide(lineStart, lineStart + prefixEnd)
                        }
                    }
                    val rest = line.substring(prefixEnd)
                    val list = Regex("^([ \\t]*)(?:([-+*])|([0-9]+)[.)])[ \\t]+(?:\\[([ xX])] ?)?").find(rest)
                        ?.takeIf { kind == "unordered_list" || kind == "ordered_list" || kind == "block_quote" }
                    val listStyle = list?.let {
                        if (it.groups[4] != null) DocumentListStyle.TASK else if (it.groups[3] != null) DocumentListStyle.ORDERED else DocumentListStyle.UNORDERED
                    }
                    if (list != null) {
                        hide(lineStart + prefixEnd, lineStart + prefixEnd + list.value.length)
                        prefixEnd += list.value.length
                    }
                    val headingStart = lineStart + prefixEnd
                    val nestedHeading = if (list != null) nestedHeadings[headingStart] else null
                    var itemHeadingLevel = 0
                    nestedHeading?.let { (itemLevel, headingEnd) ->
                        val heading = slice.substring(headingStart, headingEnd)
                        atxOpening.find(heading)?.let { opening ->
                            val bodyStart = opening.range.last + 1
                            val bodyEnd = atxClosing.find(heading)?.range?.first?.coerceAtLeast(bodyStart) ?: heading.length
                            hide(headingStart, headingStart + bodyStart)
                            hide(headingStart + bodyEnd, headingEnd)
                            prefixEnd += bodyStart
                            // Older notes can contain a heading inside a task item. Keep its
                            // source byte-for-byte, but project it as task body, not a heading.
                            if (listStyle != DocumentListStyle.TASK) itemHeadingLevel = itemLevel
                        }
                    }
                    if (kind == "code_block") {
                        val indent = if (line.startsWith('\t')) 1 else line.takeWhile { it == ' ' }.length.coerceAtMost(4)
                        hide(lineStart, lineStart + indent); prefixEnd += indent
                    }
                    if ((kind == "code_fence") && Regex("^ {0,3}(`{3,}|~{3,}).*$").matches(line) &&
                        (lineStart == 0 || lineStart + line.length >= slice.trimEnd().length)) {
                        hide(lineStart, (lineStart + lineWithCr.length + 1).coerceAtMost(slice.length))
                    } else rawLines += RawLine(lineStart, lineStart + line.length, lineStart + prefixEnd,
                        listStyle, list?.groups?.get(3)?.value?.toIntOrNull() ?: 1,
                        list?.groups?.get(4)?.value?.equals("x", true) == true,
                        list?.groups?.get(1)?.value?.replace("\t", "    ")?.length ?: 0,
                        quoteDepth, kind == "code_fence" || kind == "code_block", itemHeadingLevel)
                    lineStart += lineWithCr.length + 1
                }
                val visible = StringBuilder()
                val offsets = mutableListOf<Int>()
                slice.forEachIndexed { index, char ->
                    if (rawAtoms.any { it.start == index }) { visible.append('\uFFFC'); offsets += index }
                    if (!hidden[index] && !(char == '\r' && slice.getOrNull(index + 1) == '\n')) {
                        visible.append(char); offsets += index
                    }
                }
                val marks = markRanges.map { mark -> DocumentMark(mark.kind,
                    offsets.count { it < mark.contentStart }, offsets.count { it < mark.contentEnd },
                    mark.start, mark.end, mark.contentStart, mark.contentEnd, mark.destination) }
                val lines = rawLines.map { line -> DocumentLineStyle(offsets.count { it < line.contentStart },
                    offsets.count { it < line.end }, line.start, line.contentStart, line.style, line.ordinal, line.checked,
                    line.indent, line.quoteDepth, line.codeBlock, headingLevel = line.headingLevel) }
                val image = Regex("^!\\[([^]]*)]\\(([^\\s)]+)(?:[ \\t]+\"[^\"]*\")?\\)[ \\t]*$").matchEntire(slice)
                val referenceImage = Regex("^!\\[([^]]*)]\\[([^]]*)][ \\t]*$").matchEntire(slice)
                val table = kind.contains("table")
                val rule = kind == "horizontal_rule"
                val atomic = when {
                    image != null -> DocumentAtomicNode("image", image.groupValues[1].ifBlank { "图片" }, image.groupValues[2])
                    referenceImage != null && definitions.containsKey(referenceImage.groupValues[2].ifBlank { referenceImage.groupValues[1] }.lowercase()) ->
                        DocumentAtomicNode("image", referenceImage.groupValues[1].ifBlank { "图片" },
                            definitions[referenceImage.groupValues[2].ifBlank { referenceImage.groupValues[1] }.lowercase()])
                    table -> {
                        val rows = slice.lines().filterNot { Regex("^[ \\t|:-]+$").matches(it) }.map { row ->
                            row.trim().trim('|').split(Regex("(?<!\\\\)\\|")).map { it.trim().replace("\\|", "|") }
                        }
                        DocumentAtomicNode("table", rows.joinToString("\n") { it.joinToString("\t") }, rows = rows)
                    }
                    rule -> DocumentAtomicNode("divider", "分隔线")
                    else -> null
                }
                result += DocumentNode(0, shift + start, shift + end, kind, slice,
                    if (atomic == null) visible.toString() else "\uFFFC",
                    if (atomic == null) offsets else listOf(0), level, if (atomic == null) marks else emptyList(),
                    lines = if (atomic == null) lines else emptyList(), atomic = atomic, atxBody = headingBody)
                    .let { node -> if (atomic == null) node.copy(inlineAtoms = rawAtoms.mapNotNull { rawAtom ->
                        val position = offsets.indexOf(rawAtom.start)
                        if (position < 0) null else DocumentInlineAtom(position, position + 1, rawAtom.start, rawAtom.end, rawAtom.node)
                    }) else node }
            }
        if (result.isEmpty()) result += DocumentNode(0, shift, shift + raw.length, "paragraph", raw, markdown, sourceOffsets.dropLast(1))
        return result
    }

    companion object {
        private val frontMatterDelimiter = Regex("(?m)^(---|\\.\\.\\.)[ \\t]*$")
        private val generatedLegacyHeader = listOf("title", "author", "source", "transcribed", "timing")
        private val generatedProjectedHeader = listOf("title", "author", "source", "timing", "content_revision", "updated", "tags")
        internal fun isGeneratedHeader(raw: String): Boolean {
            val lines = raw.lineSequence().iterator()
            if (!lines.hasNext() || lines.next() != "---") return false
            val keys = mutableListOf<String>()
            while (lines.hasNext()) {
                val line = lines.next()
                if (line == "---") return keys == generatedLegacyHeader || keys == generatedProjectedHeader
                val delimiter = line.indexOf(": ")
                if (delimiter <= 0 || keys.size >= generatedProjectedHeader.size) return false
                val key = line.substring(0, delimiter)
                if (key == "timing" && line.substring(delimiter + 2).let { it != "exact" && it != "estimated" }) return false
                keys += key
            }
            return false
        }

        private val atxOpening = Regex("^ {0,3}#{1,6}(?:[ \\t]+|$)")
        private val atxClosing = Regex("[ \\t]+#+[ \\t]*$")
        private val LOCAL_KINDS = setOf("paragraph", "atx_1", "atx_2", "atx_3", "atx_4", "atx_5", "atx_6",
            "unordered_list", "ordered_list", "block_quote")

        fun project(source: String, nodes: List<DocumentNode>): DocumentProjection = project(source, nodes, emptyList())

        internal fun project(source: String, nodes: List<DocumentNode>, collapsed: List<HeadingSection>): DocumentProjection {
            val text = StringBuilder()
            // Projection is rebuilt when Markdown changes. Retain packed offsets
            // instead of allocating one boxed Integer for almost every character.
            var sourceOffsets = IntArray(source.length)
            var offsetCount = 0
            fun offset(value: Int) {
                if (offsetCount == sourceOffsets.size) sourceOffsets = sourceOffsets.copyOf((offsetCount * 2).coerceAtLeast(8))
                sourceOffsets[offsetCount++] = value
            }
            val projected = ArrayList<ProjectedNode>(nodes.size)
            var prior = 0
            var fold = 0
            fun gap(until: Int) {
                for (index in prior until until) {
                    if (!(source[index] == '\r' && source.getOrNull(index + 1) == '\n')) {
                        text.append(source[index]); offset(index)
                    }
                }
            }
            for (node in nodes) {
                while (fold < collapsed.size && node.start >= collapsed[fold].end) fold++
                val hidden = collapsed.getOrNull(fold)
                if (hidden != null && node.start >= hidden.headingEnd) {
                    prior = hidden.gapEnd
                    continue
                }
                gap(node.start)
                val start = text.length
                if (!node.hidden) {
                    text.append(node.text)
                    node.characterSources.forEach { offset(it + node.start) }
                }
                projected += ProjectedNode(node, start, text.length)
                prior = node.end
            }
            gap(source.length)
            val packedOffsets = sourceOffsets
            val count = offsetCount
            val offsets = object : AbstractList<Int>(), RandomAccess {
                override val size = count
                override fun get(index: Int): Int {
                    if (index !in indices) throw IndexOutOfBoundsException("$index / $size")
                    return packedOffsets[index]
                }
            }
            return DocumentProjection(text.toString(), projected, offsets, source.length)
        }
    }
}

private data class RawMark(val kind: InlineMark, val start: Int, val end: Int, val contentStart: Int, val contentEnd: Int, val destination: String? = null)
private data class RawLine(val start: Int, val end: Int, val contentStart: Int, val style: DocumentListStyle?,
    val ordinal: Int, val checked: Boolean, val indent: Int, val quoteDepth: Int, val codeBlock: Boolean, val headingLevel: Int)
private data class RawAtomic(val start: Int, val end: Int, val node: DocumentAtomicNode)
private fun ASTNode.walk(): Sequence<ASTNode> = sequence { yield(this@walk); children.forEach { yieldAll(it.walk()) } }
