package com.syna.assistant.control

/**
 * Pure Kotlin accessibility-tree interpreter for Instagram (`com.instagram.android`).
 *
 * Handles foreground verification, live-filtered search field/result discovery,
 * and safe Like-button identification and post-click state verification.
 */
object InstagramWorkflowInterpreter {

    const val INSTAGRAM_PACKAGE = "com.instagram.android"

    data class UiNode(
        val id: Int,
        val text: String = "",
        val contentDescription: String = "",
        val viewId: String = "",
        val className: String = "",
        val clickable: Boolean = false,
        val editable: Boolean = false,
        val selected: Boolean = false
    ) {
        val label: String
            get() = contentDescription.trim().ifEmpty { text.trim() }
    }

    enum class LikeState {
        NOT_LIKED,
        ALREADY_LIKED,
        UNKNOWN
    }

    fun isInstagramForeground(foregroundPackage: String?): Boolean =
        foregroundPackage.equals(INSTAGRAM_PACKAGE, ignoreCase = true)

    fun findSearchField(nodes: List<UiNode>): UiNode? =
        nodes.firstOrNull { node ->
            node.editable ||
                node.viewId.contains("search_edit_text", ignoreCase = true) ||
                (node.className.contains("EditText", ignoreCase = true) &&
                    (node.label.contains("Search", ignoreCase = true) ||
                        node.viewId.contains("search", ignoreCase = true)))
        }

    fun findSearchTabOrButton(nodes: List<UiNode>): UiNode? =
        nodes.firstOrNull { node ->
            node.clickable && (
                node.contentDescription.equals("Search and explore", ignoreCase = true) ||
                    node.contentDescription.equals("Search", ignoreCase = true) ||
                    node.viewId.contains("search_tab", ignoreCase = true)
                )
        }

    /**
     * Finds the best matching live search result for [query].
     * Returns null if no unambiguous match is present yet.
     */
    fun findBestSearchResult(nodes: List<UiNode>, query: String): UiNode? {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return null
        val candidates = nodes.filter { node ->
            !node.editable &&
                node.clickable &&
                node.label.isNotBlank() &&
                !node.label.equals("Search", ignoreCase = true)
        }
        return candidates.firstOrNull { it.label.equals(q, ignoreCase = true) }
            ?: candidates.firstOrNull { it.label.lowercase().startsWith(q) }
            ?: candidates.firstOrNull { it.label.lowercase().contains(q) }
    }

    /**
     * Finds the post Like/Unlike control using accessibility semantics rather than
     * loose substring matching on arbitrary text.
     */
    fun findLikeButton(nodes: List<UiNode>): UiNode? =
        nodes.firstOrNull { node ->
            val desc = node.contentDescription.trim()
            val byDesc = desc.equals("Like", ignoreCase = true) ||
                desc.equals("Unlike", ignoreCase = true) ||
                desc.equals("Liked", ignoreCase = true)
            val byViewId = node.viewId.contains("row_feed_button_like", ignoreCase = true)
            node.clickable && (byDesc || byViewId)
        }

    fun likeStateOf(node: UiNode?): LikeState {
        if (node == null) return LikeState.UNKNOWN
        val desc = node.contentDescription.trim()
        if (desc.equals("Unlike", ignoreCase = true) ||
            desc.equals("Liked", ignoreCase = true) ||
            node.selected
        ) {
            return LikeState.ALREADY_LIKED
        }
        if (desc.equals("Like", ignoreCase = true)) {
            return LikeState.NOT_LIKED
        }
        return LikeState.UNKNOWN
    }

    fun verifyLiked(nodes: List<UiNode>): Boolean =
        likeStateOf(findLikeButton(nodes)) == LikeState.ALREADY_LIKED
}
