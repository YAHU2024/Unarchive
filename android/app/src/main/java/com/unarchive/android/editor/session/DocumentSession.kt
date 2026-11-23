package com.unarchive.android.editor.session

import java.util.UUID

/** Snapshot identity of the task row hit in the rendered projection, independent of the caret. */
@ConsistentCopyVisibility
data class DocumentTaskTarget internal constructor(internal val sessionId: String, internal val version: Long,
    internal val projectedStart: Int, internal val checkOffset: Int, val checked: Boolean)

data class ImmutableDocumentSnapshot(
    val sessionId: String, val source: String, val version: Long,
    val selection: DocumentSelection, val projection: DocumentProjection,
    val canUndo: Boolean, val canRedo: Boolean,
    val activeAssetIds: Set<String> = emptySet(),
)

data class MarkdownHeadingChange(val fromLevel: Int, val toLevel: Int)

sealed interface SessionResult {
    data object Unchanged : SessionResult
    data class Applied(val snapshot: ImmutableDocumentSnapshot, val patch: SourceReplacement,
        val headingChange: MarkdownHeadingChange? = null, val reprojected: Boolean = false) : SessionResult
    data class Rejected(val reason: String) : SessionResult
    data class HistoryBarrierRequired(val retainedBytes: Long) : SessionResult
}

/** Single writer is the bridge's ordered worker. Methods are synchronized for boundary snapshots. */
class DocumentSession(initialSource: String, historyLimit: Int = 128, historyByteBudget: Long = 256 * 1024L) {
    val sessionId: String = UUID.randomUUID().toString()
    private val parser = MarkdownDocumentParser()
    private val history = DocumentHistory(historyLimit, historyByteBudget)
    var source: String = initialSource; private set
    var version: Long = 0; private set
    var selection = DocumentSelection(); private set
    private var nodes = parser.parse(initialSource)
    var projection = MarkdownDocumentParser.project(source, nodes); private set
    val diagnostics get() = parser.diagnostics
    val historyStats get() = history.stats
    val canUndo get() = history.canUndo
    val canRedo get() = history.canRedo
    var typingMarks: Set<InlineMark>? = null; private set
    private var inputGroup = 0L
    private var typingSourceOffset: Int? = null
    internal var projectTypingInline: ProjectInlineStyle? = null; private set
    internal var projectTypingBlock: ProjectBlockStyle? = null; private set
    private var sharesTypingBlockWithPreviousLine = false
    private var sections = headingSections(nodes, source.length)
    private var collapsedHeadings = emptySet<Long>()
    private var fallbackTitle: String? = null
    private var sourceSummary: String? = null
    private val assetRegistry = linkedMapOf<String, DocumentAssetReference>()
    private var activeAssets: Set<String> = emptySet()
    var assetReferenceScans: Long = 0; private set

    @Synchronized fun initializeAssets(references: List<DocumentAssetReference>, activeIds: Set<String> = references.map { it.id }.toSet()) {
        check(version == 0L && !history.canUndo && !history.canRedo) { "Initial manifest belongs to a fresh session" }
        registerAssets(references)
        require(activeIds.all(assetRegistry::containsKey)) { "Unknown active asset" }
        activeAssets = activeIds.toSet()
    }

    @Synchronized fun registerAssets(references: List<DocumentAssetReference>) {
        references.forEach { reference ->
            val previous = assetRegistry[reference.id]
            require(previous == null || previous.path == reference.path) { "Asset IDs cannot be rebound to another path" }
            assetRegistry[reference.id] = if (previous?.retainWithoutReference == true) reference.copy(retainWithoutReference = true) else reference
        }
    }

    @Synchronized fun applyAssetDelta(delta: AssetReferenceDelta, origin: EditOrigin = EditOrigin.IMAGE,
        allowHistoryBarrier: Boolean = false, expectedVersion: Long = version): SessionResult {
        if (expectedVersion != version) return SessionResult.Rejected("stale-version")
        return commit(SourceReplacement(0, 0, ""), selection, selection, origin, false, allowHistoryBarrier,
            assetDelta = delta)
    }

    @Synchronized fun restoreRecoveredSnapshot(markdown: String, activeIds: Set<String>,
        restoredSelection: DocumentSelection = DocumentSelection()): SessionResult {
        if (!isWellFormedUtf16(markdown)) return SessionResult.Rejected("unicode-boundary")
        if (!activeIds.all(assetRegistry::containsKey)) return SessionResult.Rejected("unknown-recovery-assets")
        val patch = SourceReplacement(0, source.length, markdown)
        val parsed = parser.parse(markdown, nodes, patch)
        source = markdown; nodes = parsed; activeAssets = activeIds.toSet()
        collapsedHeadings = emptySet(); sections = headingSections(nodes, source.length); clearTypingStyle()
        history.clear(); inputGroup++; rebuildProjection(); version++
        selection = DocumentSelection(restoredSelection.anchor.coerceIn(0, projection.text.length), restoredSelection.focus.coerceIn(0, projection.text.length))
        return SessionResult.Applied(captureSnapshot(), patch)
    }

    @Synchronized fun setFallbackTitle(value: String?) {
        fallbackTitle = value?.takeIf { it.isNotBlank() }
        rebuildProjection()
    }
    @Synchronized fun setSourceSummary(value: String?) {
        sourceSummary = value?.replace('\r', ' ')?.replace('\n', ' ')?.trim()?.takeIf { it.isNotEmpty() }
        rebuildProjection()
    }

    @Synchronized internal fun hasCollapsedHeadings(): Boolean = collapsedHeadings.isNotEmpty()
    @Synchronized internal fun hasHeadingSection(id: Long): Boolean = sections.any { it.id == id }
    @Synchronized internal fun isHeadingCollapsed(id: Long): Boolean = id in collapsedHeadings
    internal data class HeadingProjectionSeed(
        val before: DocumentProjection,
        val source: String,
        val nodes: List<DocumentNode>,
        val ranges: List<HeadingSection>,
        val collapsed: Set<Long>,
        val fallbackTitle: String?,
        val sourceSummary: String?,
    )

    @Synchronized internal fun prepareHeadingProjection(id: Long, collapse: Boolean): HeadingProjectionSeed? {
        if ((id in collapsedHeadings) == collapse || sections.none { it.id == id } ||
            projection.nodes.none { it.node.id == id && !it.node.hidden }) return null
        return HeadingProjectionSeed(projection, source, nodes, sections,
            if (collapse) collapsedHeadings + id else collapsedHeadings - id, fallbackTitle, sourceSummary)
    }

    // Pure calculation against an immutable checkpoint, with no monitor held during layout preparation.
    internal fun buildHeadingProjection(seed: HeadingProjectionSeed): DocumentProjection = presentedProjection(
        seed.source, seed.nodes, outerSections(seed.ranges, seed.collapsed), seed.fallbackTitle, seed.sourceSummary)

    @Synchronized internal fun commitHeadingProjection(seed: HeadingProjectionSeed, next: DocumentProjection): Boolean {
        if (projection !== seed.before) return false
        collapsedHeadings = seed.collapsed
        selection = remap(selection, projection, next)
        projection = next
        clearTypingStyle()
        return true
    }

    @Synchronized internal fun toggleHeading(id: Long): Boolean {
        val seed = prepareHeadingProjection(id, id !in collapsedHeadings) ?: return false
        return commitHeadingProjection(seed, buildHeadingProjection(seed))
    }

    @Synchronized internal fun navigationSnapshot(): ImmutableDocumentSnapshot =
        captureSnapshot().let { snapshot -> if (collapsedHeadings.isEmpty()) snapshot else snapshot.copy(projection = fullProjection()) }

    /** Copy the visible selection, including the contents owned by a selected folded title. */
    @Synchronized internal fun copyHeadingSelection(value: DocumentSelection): Pair<DocumentProjection, DocumentSelection> {
        if (value.isCollapsed || collapsedHeadings.isEmpty()) return projection to value
        val full = fullProjection()
        val mapped = remap(value, projection, full)
        val end = visibleCollapsedSections().fold(mapped.end) { end, section ->
            val heading = projection.nodes.first { it.node.id == section.id }
            if (value.start < heading.end && value.end > heading.start) maxOf(end, full.projectedOffset(section.gapEnd)) else end
        }
        return full to if (mapped.anchor <= mapped.focus) DocumentSelection(mapped.start, end) else DocumentSelection(end, mapped.start)
    }

    // Cut copies exactly what the edit removes; an inline edit selecting just the
    // heading still edits only that heading, not its entire hidden subtree.
    @Synchronized internal fun fullSelection(value: DocumentSelection): Pair<DocumentProjection, DocumentSelection> =
        if (collapsedHeadings.isEmpty()) projection to value else fullProjection().let { it to remap(value, projection, it) }

    private fun fullProjection() = MarkdownDocumentParser.project(source, nodes)

    private fun outerSections(ranges: List<HeadingSection>, ids: Set<Long>): List<HeadingSection> = buildList {
        for (section in ranges) if (section.id in ids && (lastOrNull()?.end ?: -1) <= section.headingStart) add(section)
    }
    private fun visibleCollapsedSections() = outerSections(sections, collapsedHeadings)

    private fun remap(value: DocumentSelection, from: DocumentProjection, to: DocumentProjection): DocumentSelection {
        fun offset(position: Int): Int {
            val endAffinity = !value.isCollapsed && position == value.end
            return to.projectedOffset(from.sourceOffset(position, endAffinity))
        }
        return if (from === to) value else DocumentSelection(offset(value.anchor), offset(value.focus))
    }

    /** One ordered transaction: reveal affected folds, then run the original command at remapped offsets. */
    @Synchronized internal fun <T> withHeadingEdits(value: DocumentSelection, action: (DocumentSelection) -> T): T {
        if (collapsedHeadings.isEmpty()) return action(value)
        val old = projection
        val from = old.sourceOffset(value.start)
        val to = old.sourceOffset(value.end, !value.isCollapsed)
        val opening = sections.asSequence().filter { it.id in collapsedHeadings &&
            (if (value.isCollapsed) from >= it.headingStart && from <= it.headingEnd
            else from < it.end && to > it.headingStart) }.map { it.id }.toSet()
        if (opening.isEmpty()) return action(value)
        collapsedHeadings = collapsedHeadings - opening
        rebuildProjection()
        selection = remap(selection, old, projection)
        return action(remap(value, old, projection))
    }

    @Synchronized fun expandFoldAtSource(offset: Int): Boolean = revealHeadings(sections.asSequence().filter {
        it.id in collapsedHeadings && offset >= it.headingEnd && offset < it.end
    }.map { it.id }.toSet())

    @Synchronized internal fun revealHeadings(ids: Set<Long>): Boolean {
        if (ids.none { it in collapsedHeadings }) return false
        val old = projection
        collapsedHeadings = collapsedHeadings - ids
        rebuildProjection()
        selection = remap(selection, old, projection)
        return true
    }

    private fun rebuildProjection() {
        projection = presentedProjection(source, nodes, visibleCollapsedSections())
    }
    private fun presentedProjection(source: String, nodes: List<DocumentNode>, collapsed: List<HeadingSection>,
        title: String? = fallbackTitle, summaryText: String? = sourceSummary): DocumentProjection {
        var next = MarkdownDocumentParser.project(source, nodes, collapsed)
        if (title != null && nodes.none { it.headingLevel == 1 && it.text.isNotBlank() }) {
            val node = DocumentNode(-1, 0, 0, "synthetic-title", "", title, List(title.length) { 0 }, headingLevel = 1, synthetic = true)
            val prefix = title + "\n\n"
            next = next.copy(text = prefix + next.text,
                nodes = listOf(ProjectedNode(node, 0, title.length)) + next.nodes.map { it.copy(start = it.start + prefix.length, end = it.end + prefix.length) },
                characterSources = List(prefix.length) { 0 } + next.characterSources)
        }
        summaryText?.let { summary ->
            val alreadyPresent = nodes.any { !it.synthetic && !it.hidden && it.text.trim() == summary }
            if (!alreadyPresent) {
                val heading = next.nodes.firstOrNull { it.node.headingLevel == 1 && it.node.text.isNotBlank() }
                val insertAt = heading?.end ?: 0
                val anchor = heading?.node?.end ?: 0
                val before = if (heading != null) "\n" else ""
                val after = if (next.text.getOrNull(insertAt) == '\n') "" else "\n\n"
                val inserted = before + summary + after
                val node = DocumentNode(-2, anchor, anchor, "synthetic-source-summary", "", summary,
                    List(summary.length) { 0 }, synthetic = true)
                val newNode = ProjectedNode(node, insertAt + before.length, insertAt + before.length + summary.length)
                val shifted = next.nodes.map { if (it.start >= insertAt && it !== heading) it.copy(start = it.start + inserted.length, end = it.end + inserted.length) else it }
                val position = shifted.indexOfFirst { it.start >= newNode.start }.let { if (it < 0) shifted.size else it }
                next = next.copy(text = next.text.substring(0, insertAt) + inserted + next.text.substring(insertAt),
                    nodes = shifted.toMutableList().apply { add(position, newNode) },
                    characterSources = next.characterSources.take(insertAt) + List(inserted.length) { anchor } + next.characterSources.drop(insertAt))
            }
        }
        return next
    }

    @Synchronized fun captureSnapshot() = ImmutableDocumentSnapshot(sessionId, source, version, selection, projection, canUndo, canRedo, activeAssets)
    @Synchronized fun updateSelection(value: DocumentSelection) {
        if (isUtf16Boundary(projection.text, value.anchor) && isUtf16Boundary(projection.text, value.focus)) {
            if (value != selection) { clearTypingStyle(); inputGroup++ }
            selection = value
        }
    }
    @Synchronized fun setTypingMarks(value: Set<InlineMark>?) { typingMarks = value?.minus(InlineMark.LINK); typingSourceOffset = null; inputGroup++ }
    @Synchronized internal fun setProjectTypingInline(value: ProjectInlineStyle) { projectTypingInline = value; inputGroup++ }
    @Synchronized internal fun setProjectTypingBlock(value: ProjectBlockStyle) {
        projectTypingBlock = value
        sharesTypingBlockWithPreviousLine = false
        inputGroup++
    }
    @Synchronized internal fun setEnterContinuation(marks: Set<InlineMark>?, inline: ProjectInlineStyle?, block: ProjectBlockStyle?,
        sharesBlockWithPreviousLine: Boolean = false) {
        typingMarks = marks?.takeIf { it.isNotEmpty() }
        typingSourceOffset = null
        projectTypingInline = inline?.takeUnless { it == defaultProjectInline }
        projectTypingBlock = block?.takeUnless { it == defaultProjectBlock }
        sharesTypingBlockWithPreviousLine = sharesBlockWithPreviousLine
    }
    @Synchronized fun endInputGroup() { inputGroup++ }

    private fun clearTypingStyle() {
        typingMarks = null
        typingSourceOffset = null
        clearProjectTypingStyle()
    }

    private fun clearProjectTypingStyle() {
        projectTypingInline = null
        projectTypingBlock = null
        sharesTypingBlockWithPreviousLine = false
    }

    @Synchronized fun replaceProjectedRange(
        start: Int, end: Int, replacement: String,
        selectionBefore: DocumentSelection = selection,
        selectionAfter: DocumentSelection = DocumentSelection(start + replacement.length),
        expectedVersion: Long = version,
        origin: EditOrigin = EditOrigin.INPUT,
        allowHistoryBarrier: Boolean = false,
        assetDelta: AssetReferenceDelta = AssetReferenceDelta(),
        revealHeadingEdits: Boolean = true,
    ): SessionResult {
        if (expectedVersion != version) return SessionResult.Rejected("stale-version")
        if (revealHeadingEdits && collapsedHeadings.isNotEmpty()) {
            if (start !in 0..projection.text.length || end !in start..projection.text.length) return SessionResult.Rejected("invalid-source-range")
            val old = projection
            val oldFolds = collapsedHeadings
            val oldSelection = selection
            var opened = false
            val result = withHeadingEdits(DocumentSelection(start, end)) { range ->
                opened = old !== projection
                val before = remap(selectionBefore, old, projection)
                fun after(pos: Int): Int = when {
                    pos in start..(start + replacement.length) -> range.start + pos - start
                    pos < start -> remap(DocumentSelection(pos), old, projection).anchor
                    else -> remap(DocumentSelection(pos - replacement.length + end - start), old, projection).anchor +
                        replacement.length - (range.end - range.start)
                }
                replaceProjectedRange(range.start, range.end, replacement, before,
                    DocumentSelection(after(selectionAfter.anchor), after(selectionAfter.focus)), expectedVersion, origin,
                    allowHistoryBarrier, assetDelta, revealHeadingEdits = false)
            }
            // A rejected native input remains visible for recovery. Do not
            // change its mapping underneath it by revealing the old source.
            if (opened && result !is SessionResult.Applied) {
                collapsedHeadings = oldFolds
                projection = old
                selection = oldSelection
            }
            return if (result is SessionResult.Applied && opened) result.copy(reprojected = true) else result
        }
        val keepEmptyAtxHeading = origin == EditOrigin.INPUT && selectionBefore.isCollapsed && selectionBefore.anchor == end &&
            start < end && replacement.isEmpty()
        var patch = SourceTransactionMapper.plainTextReplacement(projection, start, end, replacement, source,
            keepEmptyAtxHeading = keepEmptyAtxHeading)
            ?: return SessionResult.Rejected("invalid-source-range")
        val explicit = typingMarks.takeUnless { '\n' in replacement || '\r' in replacement }
        var nextTypingOffset: Int? = null
        if (start == end && replacement.isNotEmpty() && explicit != null) {
            typingSourceOffset?.takeIf { isUtf16Boundary(source, it) }?.let { patch = patch.copy(start = it, end = it) }
            if (typingSourceOffset == null) {
                val boundaryMarks = projection.nodes.flatMap { block -> block.node.marks.map { block to it } }
                    .filter { (block, mark) -> mark.kind !in explicit && mark.kind != InlineMark.LINK &&
                        (start == block.start + mark.start || start == block.start + mark.end) }
                val closing = boundaryMarks.filter { (block, mark) -> start == block.start + mark.end }
                val opening = boundaryMarks.filter { (block, mark) -> start == block.start + mark.start }
                val relocated = closing.maxOfOrNull { (block, mark) -> block.node.start + mark.sourceEnd }
                    ?: opening.minOfOrNull { (block, mark) -> block.node.start + mark.sourceStart }
                if (relocated != null) patch = patch.copy(start = relocated, end = relocated)
            }
            val inherited = projection.nodes.flatMap { block -> block.node.marks.filter {
                it.kind != InlineMark.LINK && start >= block.start + it.start && start <= block.start + it.end &&
                    patch.start >= block.node.start + it.contentStart && patch.start <= block.node.start + it.contentEnd
            }.map { block.node to it } }
            val inheritedKinds = inherited.map { (_, mark) -> mark.kind }.toSet()
            fun marker(mark: InlineMark): String = when (mark) { InlineMark.BOLD -> "**"; InlineMark.ITALIC -> "*"; InlineMark.STRIKE -> "~~"; InlineMark.CODE -> "`"; InlineMark.LINK -> "" }
            val removed = inherited.filter { (_, mark) -> mark.kind !in explicit }.sortedBy { (_, mark) -> mark.sourceStart }
            val added = explicit - inheritedKinds
            val close = removed.asReversed().joinToString("") { (node, mark) ->
                if (mark.projectMarker) node.raw.substring(mark.contentEnd, mark.sourceEnd) else marker(mark.kind)
            }
            val reopen = removed.joinToString("") { (node, mark) ->
                if (mark.projectMarker) node.raw.substring(mark.sourceStart, mark.contentStart) else marker(mark.kind)
            }
            val open = added.joinToString("") { marker(it) }
            nextTypingOffset = patch.start + close.length + open.length + patch.replacement.length
            patch = patch.copy(replacement = close + open + patch.replacement + added.reversed().joinToString("") { marker(it) } + reopen)
        }
        val sameCaret = selection.isCollapsed && selection.anchor == start
        val pendingInline = projectTypingInline.takeIf { sameCaret }
        val pendingBlock = projectTypingBlock.takeIf { sameCaret }
        if (start == end && (pendingInline != null || pendingBlock != null)) {
            // A single break in a body/quote stays in the same Markdown block. It already
            // renders with the previous line's block style. A list item owns its own marker.
            val blockToWrite = pendingBlock.takeUnless { sharesTypingBlockWithPreviousLine }
            val (decorated, cursorDelta) = ProjectFormatEdits.decorateInput(projection, start, patch, pendingInline, blockToWrite, replacement)
            patch = decorated
            nextTypingOffset = nextTypingOffset?.plus(cursorDelta)
        }
        val change = ProjectedChange(start, end, replacement)
        val result = when (val first = commit(patch, selectionBefore, selectionAfter, origin, false, allowHistoryBarrier, change, assetDelta)) {
            SessionResult.Rejected("projection-mismatch") -> {
                val repaired = SourceTransactionMapper.preserveFollowingDivider(projection, source, patch)
                if (repaired == null) first
                else commit(repaired, selectionBefore, selectionAfter, origin, false, allowHistoryBarrier, change, assetDelta)
            }
            else -> first
        }
        if (result is SessionResult.Applied) {
            if (explicit != null) typingSourceOffset = nextTypingOffset
            if (pendingBlock != null && (!replacement.isBlank() || '\n' in replacement)) {
                projectTypingBlock = null
                sharesTypingBlockWithPreviousLine = false
            }
            if ('\n' in replacement || '\r' in replacement) clearTypingStyle()
            else if (!sameCaret || start != end) clearProjectTypingStyle()
        }
        return result
    }

    @Synchronized fun replaceSource(
        start: Int, end: Int, replacement: String,
        origin: EditOrigin = EditOrigin.SOURCE, expectedVersion: Long = version,
        selectionBefore: DocumentSelection = selection,
        selectionAfter: DocumentSelection = selection,
        allowHistoryBarrier: Boolean = false,
        requiresFullContext: Boolean = origin == EditOrigin.SOURCE || origin == EditOrigin.AI,
        assetDelta: AssetReferenceDelta = AssetReferenceDelta(),
        revealHeadingEdits: Boolean = true,
        selectionAfterSourceOffset: Int? = null,
    ): SessionResult {
        if (expectedVersion != version) return SessionResult.Rejected("stale-version")
        val patch = SourceReplacement(start, end, replacement)
        val previous = projection
        val savedFolds = collapsedHeadings
        val savedSelection = selection
        if (revealHeadingEdits && start in 0..source.length && end in start..source.length &&
            (end - start != replacement.length || !source.regionMatches(start, replacement, 0, replacement.length))) {
            revealHeadings(sections.asSequence().filter { it.id in collapsedHeadings &&
                (if (start == end) start in it.headingStart until it.end else start < it.end && end > it.headingStart)
            }.map { it.id }.toSet())
        }
        val result = commit(patch, remap(selectionBefore, previous, projection), remap(selectionAfter, previous, projection),
            origin, requiresFullContext, allowHistoryBarrier, assetDelta = assetDelta, selectionAfterSourceOffset = selectionAfterSourceOffset)
        if (result !is SessionResult.Applied && collapsedHeadings != savedFolds) {
            collapsedHeadings = savedFolds
            projection = previous
            selection = savedSelection
        }
        return result
    }

    @Synchronized internal fun taskTargetAt(projectedStart: Int): DocumentTaskTarget? {
        val blocks = projection.nodes
        var low = 0
        var high = blocks.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (blocks[mid].start <= projectedStart) low = mid + 1 else high = mid
        }
        // A zero-length node can share a boundary with the first row of a list.
        for (i in low - 1 downTo 0) {
            val block = blocks[i]
            if (projectedStart > block.end) break
            if (block.node.hidden) continue
            val row = block.node.lines.firstOrNull { it.start + block.start == projectedStart &&
                it.listStyle == DocumentListStyle.TASK && !it.codeBlock } ?: continue
            val lineStart = block.node.start + row.sourceStart
            if (lineStart !in source.indices) return null
            val lineEnd = source.indexOf('\n', lineStart).let { if (it == -1) source.length else it }
            val shift = DocumentFormatCommands.taskCheckOffset(source.substring(lineStart, lineEnd)) ?: return null
            val offset = lineStart + shift
            val marker = source[offset]
            if (marker !in " xX" || (marker != ' ') != row.checked) return null
            return DocumentTaskTarget(sessionId, version, projectedStart, offset, row.checked)
        }
        return null
    }

    @Synchronized internal fun toggleTaskAt(target: DocumentTaskTarget): SessionResult {
        if (target.sessionId != sessionId || target.version != version || taskTargetAt(target.projectedStart) != target)
            return SessionResult.Rejected("stale-task-target")
        val selection = selection
        return commit(SourceReplacement(target.checkOffset, target.checkOffset + 1, if (target.checked) " " else "x"),
            selection, selection, EditOrigin.FORMAT, false, false,
            acceptsProjection = { it.text == projection.text })
    }

    @Synchronized internal fun replaceProjectStyles(patch: SourceReplacement, selection: DocumentSelection,
        allowHistoryBarrier: Boolean, accepts: (DocumentProjection) -> Boolean): SessionResult =
        commit(patch, selection, selection, EditOrigin.FORMAT, false, allowHistoryBarrier, acceptsProjection = accepts)

    private fun commit(patch: SourceReplacement, before: DocumentSelection, after: DocumentSelection,
        origin: EditOrigin, fullContext: Boolean, allowBarrier: Boolean, projectedChange: ProjectedChange? = null,
        assetDelta: AssetReferenceDelta = AssetReferenceDelta(),
        acceptsProjection: ((DocumentProjection) -> Boolean)? = null,
        selectionAfterSourceOffset: Int? = null): SessionResult {
        if (patch.start > patch.end || !isUtf16Boundary(source, patch.start) || !isUtf16Boundary(source, patch.end) ||
            !isWellFormedUtf16(patch.replacement)) return SessionResult.Rejected("unicode-boundary")
        val removed = source.substring(patch.start, patch.end)
        val sourceChanged = removed != patch.replacement
        if (!sourceChanged && assetDelta.add.isEmpty() && assetDelta.removeIds.isEmpty()) { updateSelection(after); return SessionResult.Unchanged }
        if (assetDelta.add.any { next -> assetRegistry[next.id]?.let { it.path != next.path } == true }) return SessionResult.Rejected("asset-id-rebound")
        if (assetDelta.removeIds.any { assetRegistry[it]?.retainWithoutReference == true }) return SessionResult.Rejected("protected-asset")
        val minimumCharge = (removed.length.toLong() + patch.replacement.length.toLong()) * 2 + 112
        if (!allowBarrier && minimumCharge > history.maximumBytes) return SessionResult.HistoryBarrierRequired(minimumCharge)
        val updated = source.replaceRange(patch.start, patch.end, patch.replacement)
        val updatedNodes = if (!sourceChanged) nodes else if (fullContext) parser.parse(updated, nodes, patch) else parser.update(updated, nodes, patch)
        val updatedSections = if (sourceChanged) headingSections(updatedNodes, updated.length) else sections
        val retained = collapsedHeadings.intersect(updatedSections.map { it.id }.toSet())
        val projected = presentedProjection(updated, updatedNodes, outerSections(updatedSections, retained))
        if (acceptsProjection?.invoke(projected) == false) return SessionResult.Rejected("project-style-projection-mismatch")
        if (projectedChange != null) {
            val change = projectedChange
            val old = projection.text
            val next = projected.text
            if (next.length != old.length - (change.end - change.start) + change.replacement.length ||
                !next.regionMatches(0, old, 0, change.start) ||
                !next.regionMatches(change.start, change.replacement, 0, change.replacement.length) ||
                !next.regionMatches(change.start + change.replacement.length, old, change.end, old.length - change.end)) {
                return SessionResult.Rejected("projection-mismatch")
            }
        }
        val reconcile = sourceChanged && touchesImageReferences(patch, removed, origin)
        val explicitAssetChange = assetDelta.add.isNotEmpty() || assetDelta.removeIds.isNotEmpty()
        val registry: Map<String, DocumentAssetReference> = if (assetDelta.add.isEmpty()) assetRegistry
            else LinkedHashMap(assetRegistry).apply { assetDelta.add.forEach { put(it.id, it) } }
        val nextAssets = if (reconcile) {
            assetReferenceScans++
            val beforePaths = referencedPaths(nodes)
            val afterPaths = referencedPaths(updatedNodes)
            activeAssets.filterTo(linkedSetOf()) { id ->
                val reference = registry[id]
                reference != null && (reference.retainWithoutReference || reference.path !in beforePaths || reference.path in afterPaths)
            }.apply { registry.values.filter { it.path in afterPaths }.forEach { add(it.id) } }
        } else if (explicitAssetChange) activeAssets.toMutableSet() else null
        if (nextAssets != null) {
            nextAssets.addAll(assetDelta.add.map { it.id }); nextAssets.removeAll(assetDelta.removeIds)
            registry.values.filter { it.retainWithoutReference && it.id in activeAssets }.forEach { nextAssets.add(it.id) }
        }
        val assetsChanged = nextAssets != null && nextAssets != activeAssets
        if (!sourceChanged && !assetsChanged) { updateSelection(after); return SessionResult.Unchanged }
        if (origin != EditOrigin.INPUT || '\n' in patch.replacement || '\n' in removed || !before.isCollapsed || assetsChanged) inputGroup++
        val historyBefore = if (collapsedHeadings.isEmpty()) before else remap(before, projection, fullProjection())
        val acceptedSelection = selectionAfterSourceOffset?.let { DocumentSelection(projected.projectedOffset(it)) } ?: after
        val historyAfter = if (retained.isEmpty()) acceptedSelection else
            remap(acceptedSelection, projected, MarkdownDocumentParser.project(updated, updatedNodes))
        val entry = HistoryEntry(patch, removed, historyBefore, historyAfter, origin, fullContext, inputGroup,
            assetIdsBefore = if (assetsChanged) activeAssets else null,
            assetIdsAfter = if (assetsChanged) nextAssets!!.toSet() else null)
        if (history.wouldExceedSingleEntry(entry) && !allowBarrier) return SessionResult.HistoryBarrierRequired(entry.byteCharge)
        if (!history.record(entry, allowBarrier)) return SessionResult.HistoryBarrierRequired(entry.byteCharge)
        if (registry !== assetRegistry) { assetRegistry.clear(); assetRegistry.putAll(registry) }
        activeAssets = if (assetsChanged) nextAssets!!.toSet() else activeAssets
        source = updated; nodes = updatedNodes; sections = updatedSections; collapsedHeadings = retained
        projection = projected; version++
        selection = acceptedSelection.copy(anchor = acceptedSelection.anchor.coerceIn(0, projected.text.length),
            focus = acceptedSelection.focus.coerceIn(0, projected.text.length))
        if (selectionAfterSourceOffset != null && selection != before) clearTypingStyle()
        return SessionResult.Applied(captureSnapshot(), patch)
    }

    @Synchronized fun undo(): SessionResult = replay(true)
    @Synchronized fun redo(): SessionResult = replay(false)
    private fun replay(undo: Boolean): SessionResult {
        inputGroup++
        val entry = (if (undo) history.peekUndo() else history.peekRedo()) ?: return SessionResult.Unchanged
        val expectedAssets = if (undo) entry.assetIdsAfter else entry.assetIdsBefore
        if (expectedAssets != null && activeAssets != expectedAssets) return SessionResult.Rejected("history-asset-mismatch")
        val expected = if (undo) entry.patch.replacement else entry.removed
        val replacement = if (undo) entry.removed else entry.patch.replacement
        val patch = SourceReplacement(entry.patch.start, entry.patch.start + expected.length, replacement)
        if (patch.end > source.length || !source.regionMatches(patch.start, expected, 0, expected.length)) return SessionResult.Rejected("history-source-mismatch")
        val updated = source.replaceRange(patch.start, patch.end, replacement)
        val parsed = if (expected == replacement) nodes else if (entry.fullContext) parser.parse(updated, nodes, patch) else parser.update(updated, nodes, patch)
        if (!(if (undo) history.commitUndo(entry) else history.commitRedo(entry))) return SessionResult.Rejected("history-changed")
        clearTypingStyle()
        source = updated; nodes = parsed
        sections = headingSections(nodes, source.length)
        collapsedHeadings = sections.filter { it.id in collapsedHeadings && (patch.start >= it.end || patch.start + replacement.length < it.headingStart) }
            .map { it.id }.toSet()
        (if (undo) entry.assetIdsBefore else entry.assetIdsAfter)?.let { activeAssets = it }
        rebuildProjection(); version++
        val target = if (undo) entry.before else entry.after
        val targetProjection = if (collapsedHeadings.isEmpty()) projection else fullProjection()
        selection = remap(DocumentSelection(target.anchor.coerceIn(0, targetProjection.text.length),
            target.focus.coerceIn(0, targetProjection.text.length)), targetProjection, projection)
        return SessionResult.Applied(captureSnapshot(), patch)
    }

    private data class ProjectedChange(val start: Int, val end: Int, val replacement: String)

    private fun referencedPaths(documentNodes: List<DocumentNode>): Set<String> = buildSet {
        documentNodes.forEach { node ->
            node.atomic?.takeIf { it.kind == "image" }?.destination?.let(::add)
            node.inlineAtoms.filter { it.node.kind == "image" }.forEach { it.node.destination?.let(::add) }
        }
    }

    private fun touchesImageReferences(patch: SourceReplacement, removed: String, origin: EditOrigin): Boolean {
        if (origin in setOf(EditOrigin.IMAGE, EditOrigin.SOURCE, EditOrigin.AI) || "![" in removed || "![" in patch.replacement) return true
        var low = 0
        var high = nodes.size
        while (low < high) { val middle = (low + high) ushr 1; if (nodes[middle].end < patch.start) low = middle + 1 else high = middle }
        var index = low
        while (index < nodes.size && nodes[index].start <= patch.end) {
            val node = nodes[index++]
            if (node.kind == "link_definition" && patch.start <= node.end && patch.end >= node.start ||
                node.atomic?.kind == "image" && patch.start <= node.end && patch.end >= node.start ||
                node.inlineAtoms.any { atom -> patch.start <= node.start + atom.sourceEnd && patch.end >= node.start + atom.sourceStart }) return true
        }
        return false
    }
}
