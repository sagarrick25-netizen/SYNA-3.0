package com.syna.assistant.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Three-level task tier classification (NORMAL / MEDIUM / HEAVY).
 * Pure JVM - no Android dependencies.
 */
class TaskTierTest {

    private fun tier(message: String, hasImage: Boolean = false): TaskTier =
        TaskClassifier.classify(message, hasImage = hasImage).taskTier

    @Test
    fun `single phone command is NORMAL`() {
        assertEquals(TaskTier.NORMAL, tier("Turn on torch"))
        assertEquals(TaskTier.NORMAL, tier("Turn off torch"))
        assertEquals(TaskTier.NORMAL, tier("Open YouTube"))
        assertEquals(TaskTier.NORMAL, tier("Open camera"))
        assertEquals(TaskTier.NORMAL, tier("Check my current battery level"))
        assertEquals(com.syna.assistant.config.ModelRole.TASK,
            TaskClassifier.classify("Check my current battery level").primaryRole)
    }

    @Test
    fun `two-step sequence is MEDIUM`() {
        assertEquals(TaskTier.MEDIUM, tier("Open YouTube then search for cats"))
        assertEquals(TaskTier.MEDIUM, tier("Open settings and turn off wifi"))
        assertEquals(TaskTier.MEDIUM, tier("Scroll down and tap the first video"))
    }

    @Test
    fun `three or more actions is HEAVY`() {
        assertEquals(
            TaskTier.HEAVY,
            tier("Open YouTube, tap search, type cats and scroll down")
        )
    }

    @Test
    fun `conditional workflow is HEAVY`() {
        assertEquals(
            TaskTier.HEAVY,
            tier("If the battery is below 20%, open settings and enable battery saver")
        )
    }

    @Test
    fun `screen reading is at least MEDIUM`() {
        assertEquals(TaskTier.MEDIUM, tier("Read the screen and tell me what buttons are visible"))
    }

    @Test
    fun `vision plus tools plus long text is HEAVY`() {
        val message = "Look at this screenshot, find the search box on the page, " +
            "tap it, type the query, scroll the results and open the best matching item"
        assertEquals(TaskTier.HEAVY, tier(message, hasImage = true))
    }

    @Test
    fun `tier reason is populated for automation`() {
        val spec = TaskClassifier.classify("Open YouTube then search for cats")
        assertTrue(spec.tierReason.isNotBlank())
    }

    @Test
    fun `repeated operations count as distinct actions`() {
        assertEquals(TaskTier.HEAVY, tier("Open YouTube, open Settings, open Camera"))
    }

    @Test
    fun `short conditional remains heavy and simple long text stays normal tier`() {
        assertEquals(TaskTier.HEAVY, tier("If low, enable saver; else report status"))
        assertEquals(TaskTier.NORMAL, tier("Please check the current battery status and tell me if it is charging", hasImage = false))
    }

    @Test
    fun `planned-action escalation is bounded and only upward`() {
        assertEquals(TaskTier.MEDIUM, TaskTier.NORMAL.nextForPlannedActions(2))
        assertEquals(TaskTier.HEAVY, TaskTier.MEDIUM.nextForPlannedActions(4))
        assertNull(TaskTier.HEAVY.nextForPlannedActions(20))
        assertNull(TaskTier.NORMAL.nextForPlannedActions(1))
        assertNull(TaskTier.MEDIUM.nextForPlannedActions(3))
    }

    @Test
    fun `chat stays a separate role from task tiers`() {
        val chat = TaskClassifier.classify("Hello SYNA")
        assertEquals(com.syna.assistant.config.ModelRole.CHAT, chat.primaryRole)
        // Tier defaults to NORMAL and does not hijack the CHAT role.
        assertEquals(TaskTier.NORMAL, chat.taskTier)
    }
}
