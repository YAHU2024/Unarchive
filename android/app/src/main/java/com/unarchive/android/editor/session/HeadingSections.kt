package com.unarchive.android.editor.session

/** Source coordinates, independent of the current layout and of synthetic reading headers. */
internal data class HeadingSection(val id: Long, val headingStart: Int, val headingEnd: Int, val end: Int, val gapEnd: Int)

/** Find each section's next heading of equal/greater rank in one pass. */
internal fun headingSections(nodes: List<DocumentNode>, sourceLength: Int): List<HeadingSection> {
    val stack = ArrayDeque<DocumentNode>()
    val sections = mutableListOf<HeadingSection>()
    var lastContentEnd = 0
    var lastNodeEnd = 0
    fun finish(heading: DocumentNode, boundary: Int) {
        if (lastContentEnd > heading.end) sections += HeadingSection(heading.id, heading.start, heading.end, boundary,
            if (boundary == sourceLength) boundary else lastNodeEnd)
    }
    for (node in nodes) {
        if (node.synthetic) continue
        if (node.hidden) { lastNodeEnd = node.end; continue }
        if (node.headingLevel in 1..6) {
            while (stack.isNotEmpty() && stack.last().headingLevel >= node.headingLevel) finish(stack.removeLast(), node.start)
            if (node.text.isNotBlank()) stack.addLast(node)
        }
        if (node.text.isNotBlank() || node.atomic != null) lastContentEnd = node.end
        lastNodeEnd = node.end
    }
    while (stack.isNotEmpty()) finish(stack.removeLast(), sourceLength)
    return sections.sortedBy { it.headingStart }
}
