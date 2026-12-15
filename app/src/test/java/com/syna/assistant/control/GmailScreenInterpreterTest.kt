package com.syna.assistant.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GmailScreenInterpreterTest {

    @Test
    fun `non-gmail foreground package returns NOT_GMAIL`() {
        val result = GmailScreenInterpreter.interpret("com.android.chrome", emptyList())
        assertEquals(GmailScreenInterpreter.ScreenState.NOT_GMAIL, result.state)
        assertFalse(result.hasReadableContent)
    }

    @Test
    fun `empty accessibility tree returns UNSUPPORTED without fabricated content`() {
        val result = GmailScreenInterpreter.interpret(GmailScreenInterpreter.GMAIL_PACKAGE, emptyList())
        assertEquals(GmailScreenInterpreter.ScreenState.UNSUPPORTED, result.state)
        assertNull(result.sender)
        assertNull(result.subject)
        assertNull(result.messageBody)
        assertTrue(result.messageItems.isEmpty())
    }

    @Test
    fun `login screen is classified as LOGIN_REQUIRED`() {
        val nodes = listOf(
            GmailScreenInterpreter.ScreenNode(text = "Welcome to Gmail"),
            GmailScreenInterpreter.ScreenNode(text = "Sign in", clickable = true)
        )
        val result = GmailScreenInterpreter.interpret(GmailScreenInterpreter.GMAIL_PACKAGE, nodes)
        assertEquals(GmailScreenInterpreter.ScreenState.LOGIN_REQUIRED, result.state)
    }

    @Test
    fun `loading screen is classified as LOADING`() {
        val nodes = listOf(
            GmailScreenInterpreter.ScreenNode(viewId = "com.google.android.gm:id/loading_progress")
        )
        val result = GmailScreenInterpreter.interpret(GmailScreenInterpreter.GMAIL_PACKAGE, nodes)
        assertEquals(GmailScreenInterpreter.ScreenState.LOADING, result.state)
    }

    @Test
    fun `inbox screen extracts only visible conversation items`() {
        val nodes = listOf(
            GmailScreenInterpreter.ScreenNode(text = "Inbox"),
            GmailScreenInterpreter.ScreenNode(
                viewId = "com.google.android.gm:id/conversation_list_item",
                text = "Alice — Project update — 10:30 AM",
                clickable = true
            )
        )
        val result = GmailScreenInterpreter.interpret(GmailScreenInterpreter.GMAIL_PACKAGE, nodes)
        assertEquals(GmailScreenInterpreter.ScreenState.INBOX, result.state)
        assertEquals(listOf("Alice — Project update — 10:30 AM"), result.messageItems)
    }

    @Test
    fun `open email extracts sender subject and body`() {
        val nodes = listOf(
            GmailScreenInterpreter.ScreenNode(viewId = "com.google.android.gm:id/subject", text = "Weekly Sync"),
            GmailScreenInterpreter.ScreenNode(viewId = "com.google.android.gm:id/sender_name", text = "Bob"),
            GmailScreenInterpreter.ScreenNode(viewId = "com.google.android.gm:id/message_body", text = "See you at 3pm.")
        )
        val result = GmailScreenInterpreter.interpret(GmailScreenInterpreter.GMAIL_PACKAGE, nodes)
        assertEquals(GmailScreenInterpreter.ScreenState.EMAIL_OPEN, result.state)
        assertEquals("Bob", result.sender)
        assertEquals("Weekly Sync", result.subject)
        assertEquals("See you at 3pm.", result.messageBody)
    }

    @Test
    fun `permission dialog is classified`() {
        val nodes = listOf(
            GmailScreenInterpreter.ScreenNode(text = "Allow Gmail to access your contacts?"),
            GmailScreenInterpreter.ScreenNode(text = "Permission required", clickable = true)
        )
        val result = GmailScreenInterpreter.interpret(GmailScreenInterpreter.GMAIL_PACKAGE, nodes)
        assertEquals(GmailScreenInterpreter.ScreenState.PERMISSION_REQUIRED, result.state)
    }

    @Test
    fun `message list without inbox label is classified`() {
        val nodes = listOf(
            GmailScreenInterpreter.ScreenNode(
                viewId = "com.google.android.gm:id/thread_item",
                text = "Carol — Invoice — 9:15 AM",
                clickable = true
            )
        )
        val result = GmailScreenInterpreter.interpret(GmailScreenInterpreter.GMAIL_PACKAGE, nodes)
        assertEquals(GmailScreenInterpreter.ScreenState.MESSAGE_LIST, result.state)
        assertEquals(listOf("Carol — Invoice — 9:15 AM"), result.messageItems)
    }
}
