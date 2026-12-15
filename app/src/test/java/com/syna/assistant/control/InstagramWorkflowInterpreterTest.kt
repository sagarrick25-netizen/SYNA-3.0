package com.syna.assistant.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InstagramWorkflowInterpreterTest {

    @Test
    fun `wrong foreground package is rejected`() {
        assertFalse(InstagramWorkflowInterpreter.isInstagramForeground("com.google.android.youtube"))
        assertTrue(InstagramWorkflowInterpreter.isInstagramForeground(InstagramWorkflowInterpreter.INSTAGRAM_PACKAGE))
    }

    @Test
    fun `search field discovery finds editable search box`() {
        val nodes = listOf(
            InstagramWorkflowInterpreter.UiNode(id = 1, text = "Home", clickable = true),
            InstagramWorkflowInterpreter.UiNode(
                id = 2,
                viewId = "com.instagram.android:id/action_bar_search_edit_text",
                className = "android.widget.EditText",
                editable = true
            )
        )
        val field = InstagramWorkflowInterpreter.findSearchField(nodes)
        assertNotNull(field)
        assertEquals(2, field?.id)
    }

    @Test
    fun `live search result discovery selects matching clickable result`() {
        val nodes = listOf(
            InstagramWorkflowInterpreter.UiNode(id = 1, text = "Search", editable = true),
            InstagramWorkflowInterpreter.UiNode(id = 2, text = "nasa", clickable = true),
            InstagramWorkflowInterpreter.UiNode(id = 3, text = "nasdaq", clickable = true)
        )
        val match = InstagramWorkflowInterpreter.findBestSearchResult(nodes, "nasa")
        assertNotNull(match)
        assertEquals(2, match?.id)
    }

    @Test
    fun `ambiguous search query with no clear match returns null`() {
        // When no result clearly matches, the caller must not click blindly.
        val nodes = listOf(
            InstagramWorkflowInterpreter.UiNode(id = 1, text = "Search", editable = true),
            InstagramWorkflowInterpreter.UiNode(id = 2, text = "unrelated-result", clickable = true)
        )
        val match = InstagramWorkflowInterpreter.findBestSearchResult(nodes, "totally-different-query")
        assertNull(match)
        assertNull(InstagramWorkflowInterpreter.findBestSearchResult(nodes, ""))
    }

    @Test
    fun `like button ignores unrelated text containing like`() {
        val nodes = listOf(
            InstagramWorkflowInterpreter.UiNode(id = 1, text = "Looks like a nice day", clickable = true),
            InstagramWorkflowInterpreter.UiNode(id = 2, contentDescription = "Like", clickable = true)
        )
        val btn = InstagramWorkflowInterpreter.findLikeButton(nodes)
        assertNotNull(btn)
        assertEquals(2, btn?.id)
        assertEquals(InstagramWorkflowInterpreter.LikeState.NOT_LIKED, InstagramWorkflowInterpreter.likeStateOf(btn))
    }

    @Test
    fun `already liked state is detected via Unlike or selected`() {
        val unlikeNode = InstagramWorkflowInterpreter.UiNode(id = 3, contentDescription = "Unlike", clickable = true)
        assertEquals(InstagramWorkflowInterpreter.LikeState.ALREADY_LIKED, InstagramWorkflowInterpreter.likeStateOf(unlikeNode))
        assertTrue(InstagramWorkflowInterpreter.verifyLiked(listOf(unlikeNode)))
        assertFalse(InstagramWorkflowInterpreter.verifyLiked(listOf(InstagramWorkflowInterpreter.UiNode(id = 4, contentDescription = "Like", clickable = true))))
        assertNull(InstagramWorkflowInterpreter.findLikeButton(emptyList()))
    }
}
