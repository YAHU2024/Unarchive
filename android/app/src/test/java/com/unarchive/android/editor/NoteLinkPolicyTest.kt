package com.unarchive.android.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class NoteLinkPolicyTest {
    @Test fun normalizesOnlyUnambiguousDomainsWithoutChangingOpeningPolicy() {
        assertEquals("https://www.baidu.com", NoteLinkPolicy.normalizeInput(" www.baidu.com "))
        assertEquals("https://example.com:8443/a?b=c#d", NoteLinkPolicy.normalizeInput("example.com:8443/a?b=c#d"))
        assertEquals("http://example.com/path", NoteLinkPolicy.normalizeInput("http://example.com/path"))
        assertEquals("#section", NoteLinkPolicy.normalizeInput("#section"))
        assertEquals("bilibili://video?bvid=BVsynthetic", NoteLinkPolicy.normalizeInput("bilibili://video?bvid=BVsynthetic"))
        assertFalse(NoteLinkPolicy.isAllowed("www.baidu.com"))
    }

    @Test fun cannotTurnUnsafeOrAmbiguousInputIntoAWebUrl() {
        listOf("", "#", "localhost", "relative/path", "//example.com", "https://", "www.bad..com",
            "javascript:alert(1)", "file:///example.com", "https://user@example.com", "example.com:99999",
            "bad domain.com", "example.com\n", "#two words", "example.com@evil.example").forEach {
            assertNull(it, NoteLinkPolicy.normalizeInput(it))
        }
    }
}
