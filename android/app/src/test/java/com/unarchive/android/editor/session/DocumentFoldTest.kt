package com.unarchive.android.editor.session

import org.junit.Assert.*
import org.junit.Test

class DocumentFoldTest {
    @Test fun missingH1GetsAnUnpersistedReadingHeadingOnly() {
        val session = DocumentSession("原始正文")
        session.setFallbackTitle("来源标题")
        assertEquals("来源标题\n\n原始正文", session.projection.text)
        assertTrue(session.projection.nodes.first().node.synthetic)
        assertEquals("原始正文", session.source); assertEquals(0L, session.version)
        session.setFallbackTitle(null)
        assertEquals("原始正文", session.projection.text)
    }

    @Test fun sourceSummaryAppearsAfterTheRealHeadingWithoutChangingSourceOrHistory() {
        val source = "# 完整标题\n\n正文 **粗体**\n\n末尾"
        val session = DocumentSession(source)
        session.setSourceSummary("作者 · 哔哩哔哩 · 10 秒")
        assertEquals("# 完整标题\n\n正文 **粗体**\n\n末尾", session.source)
        assertTrue(session.projection.text.startsWith("完整标题\n作者 · 哔哩哔哩 · 10 秒\n\n正文"))
        val synthetic = session.projection.nodes.single { it.node.kind == "synthetic-source-summary" }
        assertTrue(synthetic.node.synthetic)
        assertEquals(0L, session.version); assertFalse(session.canUndo)
        val bodyOffset = source.indexOf("正文")
        assertEquals(bodyOffset, session.projection.sourceOffset(session.projection.projectedOffset(bodyOffset)))
        session.setSourceSummary(null)
        assertEquals("完整标题\n\n正文 粗体\n\n末尾", session.projection.text)
    }

    @Test fun sourceSummaryFollowsFallbackHeadingAndDoesNotDuplicateRealSourceLine() {
        val session = DocumentSession("正文")
        session.setFallbackTitle("来源标题"); session.setSourceSummary("作者 · 10 秒")
        assertEquals("来源标题\n作者 · 10 秒\n\n正文", session.projection.text)
        val existing = DocumentSession("# 标题\n\n作者 · 10 秒\n\n正文")
        existing.setSourceSummary("作者 · 10 秒")
        assertEquals(1, Regex("作者 · 10 秒").findAll(existing.projection.text).count())
        assertTrue(existing.projection.nodes.none { it.node.kind == "synthetic-source-summary" })
    }
}
