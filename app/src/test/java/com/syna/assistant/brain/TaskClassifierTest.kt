package com.syna.assistant.brain

import com.syna.assistant.config.ModelRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskClassifierTest {
    @Test fun `greetings stay in chat role`() {
        assertEquals(ModelRole.CHAT, TaskClassifier.classify("Hello SYNA").primaryRole)
    }

    @Test fun `coding request routes to heavy role`() {
        assertEquals(ModelRole.HEAVY, TaskClassifier.classify("Write Kotlin code for a parser").primaryRole)
    }

    @Test fun `device actions require tool calling`() {
        val task = TaskClassifier.classify("Turn on Wi-Fi")
        assertEquals(ModelRole.TASK, task.primaryRole)
        assertTrue("tool_calling" in task.requiredCapabilities)
    }

    @Test fun `screenshot action requires vision and tools`() {
        val task = TaskClassifier.classify("Read this screenshot and tap the Wi-Fi control")
        assertEquals(ModelRole.TASK, task.primaryRole)
        assertTrue("vision" in task.requiredCapabilities)
        assertTrue("tool_calling" in task.requiredCapabilities)
    }

    @Test fun `active screen inspection uses authorized tools instead of claiming an image`() {
        val task = TaskClassifier.classify("What is on my screen?")
        assertEquals(ModelRole.TASK, task.primaryRole)
        assertTrue("tool_calling" in task.requiredCapabilities)
        assertTrue("vision" !in task.requiredCapabilities)
    }

    @Test fun `instruction question does not become an automation action`() {
        val task = TaskClassifier.classify("How do I turn on Wi-Fi?")
        assertEquals(ModelRole.CHAT, task.primaryRole)
        assertTrue("tool_calling" !in task.requiredCapabilities)
    }

    @Test fun `image request records that image bytes are not attached`() {
        val task = TaskClassifier.classify("Describe this screenshot")
        assertTrue("vision" in task.requiredCapabilities)
        assertTrue(!task.hasImagePayload)
    }

    @Test fun `long codebase keeps long and heavy requirements`() {
        val task = TaskClassifier.classify("Analyze this large codebase and debug the crash", estimatedContextTokens = 250_000)
        assertEquals(ModelRole.LONG, task.primaryRole)
        assertTrue(ModelRole.HEAVY in task.additionalRoles)
        assertEquals(250_000, task.estimatedContextTokens)
    }
}
