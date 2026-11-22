package com.unarchive.android.editor

import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput

/** Enter writing via the same body gesture as a user, before a test sets its own selection. */
internal fun ComposeContentTestRule.tapNoteBodyToStartWriting() {
    val toolbar = onAllNodesWithTag("markdown-note-toolbar")
    if (toolbar.fetchSemanticsNodes().isNotEmpty()) return
    onNodeWithTag("markdown-note-body").performTouchInput { click(center) }
    waitUntil(8_000) { toolbar.fetchSemanticsNodes().isNotEmpty() }
}
