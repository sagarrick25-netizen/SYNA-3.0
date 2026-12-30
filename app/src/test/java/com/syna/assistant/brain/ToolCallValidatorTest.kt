package com.syna.assistant.brain

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolCallValidatorTest {
    private fun declarations(): JSONArray = JSONArray().put(JSONObject()
        .put("name", "set_alarm")
        .put("description", "Set an alarm")
        .put("parameters", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("hour", JSONObject().put("type", "integer"))
                .put("minute", JSONObject().put("type", "integer"))
                .put("message", JSONObject().put("type", "string")))
            .put("required", JSONArray().put("hour").put("minute"))))

    @Test fun `valid tool call passes strict schema validation`() {
        val args = JSONObject().put("hour", 7).put("minute", 30).put("message", "Wake up")
        assertNull(ToolCallValidator.validateNameAndArguments("set_alarm", args.toString(), declarations()))
        assertNull(ToolCallValidator.validateOpenAiCall("call_1", "set_alarm", args.toString(), declarations()))
    }

    @Test fun `malformed JSON unknown fields missing fields and wrong types are rejected safely`() {
        val malformed = ToolCallValidator.validateNameAndArguments("set_alarm", "{\"hour\": 7", declarations())
        assertNotNull(malformed)
        assertEquals("malformed_arguments", malformed!!.category)
        assertFalse(malformed.safeMessage().contains("7"))

        val rawWithSecret = ToolCallValidator.validateNameAndArguments(
            "set_alarm",
            "{\"hour\":7,\"minute\":30,\"unknown\":\"sk-secret-value-123456\"}",
            declarations()
        )
        assertNotNull(rawWithSecret)
        assertEquals("unknown_argument", rawWithSecret!!.category)
        assertEquals("unknown", rawWithSecret.field)
        assertFalse("Raw argument values must never appear in safe errors", rawWithSecret.safeMessage().contains("sk-secret-value"))

        val missing = ToolCallValidator.validateArguments(
            "set_alarm", JSONObject().put("hour", 7), declarations()
        )
        assertNotNull(missing)
        assertEquals("missing_required_argument", missing!!.category)
        assertEquals("minute", missing.field)

        val wrongType = ToolCallValidator.validateArguments(
            "set_alarm", JSONObject().put("hour", "seven").put("minute", 30), declarations()
        )
        assertNotNull(wrongType)
        assertEquals("invalid_argument_type", wrongType!!.category)

        val outOfRange = ToolCallValidator.validateArguments(
            "set_alarm", JSONObject().put("hour", 24).put("minute", 30), declarations()
        )
        assertNotNull(outOfRange)
        assertEquals("invalid_argument_value", outOfRange!!.category)

        val nonObject = ToolCallValidator.validateNameAndArguments("set_alarm", "[7,30]", declarations())
        assertNotNull(nonObject)
        assertEquals("arguments_not_object", nonObject!!.category)

        val unknownTool = ToolCallValidator.validateNameAndArguments("delete_everything", "{}", declarations())
        assertNotNull(unknownTool)
        assertEquals("unknown_tool", unknownTool!!.category)

        val badId = ToolCallValidator.validateOpenAiCall("bad id!", "set_alarm", "{\"hour\":7,\"minute\":30}", declarations())
        assertNotNull(badId)
        assertEquals("invalid_tool_id", badId!!.category)
    }

    @Test fun `syntactic streamed tool call validation rejects malformed envelopes before execution`() {
        val openAiBadArgs = JSONObject().put("choices", JSONArray().put(JSONObject()
            .put("message", JSONObject().put("tool_calls", JSONArray().put(JSONObject()
                .put("id", "call_1")
                .put("function", JSONObject().put("name", "set_alarm").put("arguments", "{not-json")))))))
        val rejection = ToolCallValidator.validateSyntacticOpenAiCalls(openAiBadArgs)
        assertNotNull(rejection)
        assertEquals("malformed_arguments", rejection!!.category)

        val openAiMissingFunction = JSONObject().put("choices", JSONArray().put(JSONObject()
            .put("message", JSONObject().put("tool_calls", JSONArray().put(JSONObject().put("id", "call_1"))))))
        assertEquals("missing_tool_function",
            ToolCallValidator.validateSyntacticOpenAiCalls(openAiMissingFunction)?.category)

        val geminiBadArgs = JSONObject().put("candidates", JSONArray().put(JSONObject()
            .put("content", JSONObject().put("parts", JSONArray().put(JSONObject()
                .put("functionCall", JSONObject().put("name", "set_alarm").put("args", JSONArray())))))))
        val gemini = ToolCallValidator.validateSyntacticGeminiCalls(geminiBadArgs)
        assertNotNull(gemini)
        assertEquals("arguments_not_object", gemini!!.category)
        assertTrue(ToolCallValidator.validateSyntacticOpenAiCalls(JSONObject()).let { it == null })
    }
}
