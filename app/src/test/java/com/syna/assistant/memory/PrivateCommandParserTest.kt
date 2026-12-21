package com.syna.assistant.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateCommandParserTest {
    @Test fun `parses explicit store find and get commands`() {
        assertEquals(PrivateCommand.Store("Buy milk"), PrivateCommandParser.parse("/private store Buy milk"))
        assertEquals(PrivateCommand.Find("project alpha"), PrivateCommandParser.parse("/private find project alpha"))
        assertEquals(PrivateCommand.Get("123e4567-e89b-12d3-a456-426614174000"),
            PrivateCommandParser.parse("/private get 123e4567-e89b-12d3-a456-426614174000"))
    }

    @Test fun `explicit commands with missing arguments parse to empty arguments`() {
        assertEquals(PrivateCommand.Store(""), PrivateCommandParser.parse("/private store"))
        assertEquals(PrivateCommand.Find(""), PrivateCommandParser.parse("/private find"))
        assertEquals(PrivateCommand.Get(""), PrivateCommandParser.parse("/private get"))
    }

    @Test fun `store preserves multiline content and is case insensitive`() {
        val command = PrivateCommandParser.parse("/PRIVATE STORE line one\nline two\nline three")
        assertTrue(command is PrivateCommand.Store)
        assertEquals("line one\nline two\nline three", (command as PrivateCommand.Store).content)
    }

    @Test fun `bare private command reports status`() {
        assertEquals(PrivateCommand.Status, PrivateCommandParser.parse("/private"))
        assertEquals(PrivateCommand.Status, PrivateCommandParser.parse("  /private   "))
    }

    @Test fun `unknown verbs remain backward compatible as legacy text`() {
        assertEquals(PrivateCommand.Legacy("remember my locker code"), PrivateCommandParser.parse("/private remember my locker code"))
        assertEquals(PrivateCommand.Legacy("where is my passport"), PrivateCommandParser.parse("/private where is my passport"))
        assertNull(PrivateCommandParser.parse("normal chat message"))
        assertNull(PrivateCommandParser.parse("/privately something"))
    }

    @Test fun `legacy remember wording only matches explicit remember prefix`() {
        assertEquals("my locker code", PrivateCommandParser.legacyRememberContent("please remember: my locker code"))
        assertEquals("is private", PrivateCommandParser.legacyRememberContent("REMEMBER THIS is private"))
        assertNull(PrivateCommandParser.legacyRememberContent("where is my passport"))
        assertEquals("", PrivateCommandParser.legacyRememberContent("remember"))
    }
}
