package com.syna.assistant.brain

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.floor

/**
 * Strict, bounded validation for model-proposed tool calls.
 *
 * Schemas are derived from [ToolRegistry.getGeminiFunctionDeclarations] so the
 * advertised tool contract and the validation contract cannot drift apart.
 * Error messages name only the tool/field and failure category; raw argument
 * values are never copied into logs or user-facing errors.
 */
internal object ToolCallValidator {
    const val MAX_ARGUMENTS_CHARS = 32_768
    private const val MAX_TOOL_NAME_CHARS = 80
    private const val MAX_TOOL_ID_CHARS = 160
    private const val MAX_STRING_VALUE = 8_000

    private val toolNamePattern = Regex("[A-Za-z][A-Za-z0-9_]{0,79}")
    private val fieldNamePattern = Regex("[A-Za-z_][A-Za-z0-9_]{0,63}")
    private val idPattern = Regex("[A-Za-z0-9_.:\\-]{1,160}")

    data class Rejection(val category: String, val tool: String, val field: String, val detail: String) {
        fun safeMessage(): String =
            "Tool call rejected ($category${if (tool.isNotBlank()) " for tool $tool" else ""}${if (field.isNotBlank()) " field $field" else ""}): $detail"
    }

    private data class Schema(val properties: Map<String, String>, val required: Set<String>)

    private val enumValues = mapOf(
        "open_settings_panel.panel" to setOf("wifi", "bluetooth", "accessibility", "sound", "display", "notifications", "general"),
        "swipe_screen.direction" to setOf("up", "down", "left", "right"),
        "system_navigation.action" to setOf("back", "home", "recents", "notifications", "quick_settings"),
        "gmail_search.mailbox" to setOf("inbox", "sent", "drafts", "trash", "spam", "all", "starred", "important"),
        "gmail_modify_message.action" to setOf("archive", "mark_read", "mark_unread", "star", "unstar"),
        "gmail_reply_draft.mode" to setOf("reply", "reply_all", "forward"),
        "youtube_search.type" to setOf("video", "channel", "playlist"),
        "youtube_search.order" to setOf("date", "-date", "viewCount", "-viewCount", "rating", "-rating", "relevance", "-relevance", "title", "-title", "videoCount", "-videoCount"),
        "youtube_search.video_duration" to setOf("short", "medium", "long", "any"),
        "youtube_search.channel_type" to setOf("any", "video", "channel", "playlist"),
        "youtube_comments.order" to setOf("relevance", "time")
    )

    private val integerRanges = mapOf(
        "set_alarm.hour" to 0..23,
        "set_alarm.minute" to 0..59,
        "save_memory.importance" to 1..10,
        "gmail_search.max_results" to 1..25,
        "gmail_list_drafts.max_results" to 1..25,
        "youtube_search.max_results" to 1..25,
        "youtube_comments.max_results" to 1..25,
        "youtube_analytics_report.max_results" to 1..200,
        "youtube_reporting_types.max_results" to 1..100,
        "youtube_reporting_jobs.max_results" to 1..100,
        "youtube_reporting_reports.max_results" to 1..100,
        "youtube_reporting_download.max_rows" to 1..500
    )

    fun validateToolId(id: String?): Rejection? {
        val clean = id?.trim().orEmpty()
        if (clean.isEmpty()) return Rejection("missing_tool_id", "", "id", "tool call id is required")
        if (clean.length > MAX_TOOL_ID_CHARS || !idPattern.matches(clean)) {
            return Rejection("invalid_tool_id", "", "id", "tool call id has an unsupported format")
        }
        return null
    }

    fun validateOpenAiCall(
        id: String?,
        name: String?,
        rawArguments: String?,
        declarations: JSONArray
    ): Rejection? {
        validateToolId(id)?.let { return it }
        return validateNameAndArguments(name, rawArguments, declarations)
    }

    fun validateGeminiCall(name: String?, args: JSONObject?, declarations: JSONArray): Rejection? {
        val cleanName = name?.trim().orEmpty()
        validateName(cleanName, declarations)?.let { return it }
        if (args == null) {
            // Gemini may omit args for no-argument tools; validateArguments treats
            // that as an empty object and rejects it only if required fields exist.
            return validateArguments(cleanName, JSONObject(), declarations)
        }
        if (args.length() > 200) return Rejection("arguments_too_large", cleanName, "", "too many argument fields")
        return validateArguments(cleanName, args, declarations)
    }

    fun validateNameAndArguments(name: String?, rawArguments: String?, declarations: JSONArray): Rejection? {
        val cleanName = name?.trim().orEmpty()
        validateName(cleanName, declarations)?.let { return it }
        val (parsed, parseError) = parseArgumentsObject(cleanName, rawArguments)
        if (parsed == null) return parseError
        return validateArguments(cleanName, parsed, declarations)
    }

    /**
     * Schema-independent structural validation for streamed/assembled provider
     * payloads before they are handed to a tool loop.
     */
    fun validateSyntacticOpenAiCalls(response: JSONObject): Rejection? {
        val choices = response.optJSONArray("choices") ?: return null
        for (i in 0 until choices.length()) {
            val message = choices.optJSONObject(i)?.optJSONObject("message") ?: continue
            val calls = message.optJSONArray("tool_calls") ?: continue
            for (j in 0 until calls.length()) {
                val call = calls.optJSONObject(j)
                    ?: return Rejection("malformed_tool_call", "", "", "tool call entry is not an object")
                val fn = call.optJSONObject("function")
                    ?: return Rejection("missing_tool_function", "", "", "tool call function is required")
                validateToolId(call.optString("id"))?.let { return it }
                val name = fn.optString("name").trim()
                validateSyntacticName(name)?.let { return it }
                val rawArgs = when {
                    fn.has("arguments") && fn.opt("arguments") is String -> fn.optString("arguments")
                    else -> null
                }
                val (_, parseError) = parseArgumentsObject(name, rawArgs)
                if (parseError != null) return parseError
            }
        }
        return null
    }

    fun validateSyntacticGeminiCalls(response: JSONObject): Rejection? {
        val candidates = response.optJSONArray("candidates") ?: return null
        for (i in 0 until candidates.length()) {
            val parts = candidates.optJSONObject(i)?.optJSONObject("content")?.optJSONArray("parts") ?: continue
            for (j in 0 until parts.length()) {
                val part = parts.optJSONObject(j) ?: continue
                if (!part.has("functionCall")) continue
                val fc = part.optJSONObject("functionCall")
                    ?: return Rejection("malformed_tool_call", "", "", "functionCall is not an object")
                val name = fc.optString("name").trim()
                validateSyntacticName(name)?.let { return it }
                if (fc.has("args") && !fc.isNull("args") && fc.opt("args") !is JSONObject) {
                    return Rejection("arguments_not_object", name, "args", "arguments must be a JSON object")
                }
                val args = fc.optJSONObject("args") ?: JSONObject()
                if (args.length() > 200) return Rejection("arguments_too_large", name, "", "too many argument fields")
            }
        }
        return null
    }

    private fun validateSyntacticName(cleanName: String): Rejection? {
        if (cleanName.isEmpty()) return Rejection("missing_tool_name", "", "name", "tool name is required")
        if (cleanName.length > MAX_TOOL_NAME_CHARS || !toolNamePattern.matches(cleanName)) {
            return Rejection("invalid_tool_name", cleanName.take(40), "name", "tool name has an unsupported format")
        }
        return null
    }

    private fun parseArgumentsObject(cleanName: String, rawArguments: String?): Pair<JSONObject?, Rejection?> {
        val raw = rawArguments?.trim().orEmpty()
        if (raw.isEmpty()) {
            return null to Rejection("missing_arguments", cleanName, "arguments", "arguments JSON object is required")
        }
        if (raw.length > MAX_ARGUMENTS_CHARS) {
            return null to Rejection("arguments_too_large", cleanName, "arguments", "arguments exceed the size limit")
        }
        if (!raw.startsWith("{")) {
            return null to Rejection("arguments_not_object", cleanName, "arguments", "arguments must be a JSON object")
        }
        if (!raw.endsWith("}")) {
            return null to Rejection("malformed_arguments", cleanName, "arguments", "arguments are not valid JSON")
        }
        val parsed = runCatching { JSONObject(raw) }.getOrNull()
        if (parsed == null) {
            return null to Rejection("malformed_arguments", cleanName, "arguments", "arguments are not valid JSON")
        }
        return parsed to null
    }

    fun validateName(name: String?, declarations: JSONArray): Rejection? {
        val clean = name?.trim().orEmpty()
        if (clean.isEmpty()) return Rejection("missing_tool_name", "", "name", "tool name is required")
        if (clean.length > MAX_TOOL_NAME_CHARS || !toolNamePattern.matches(clean)) {
            return Rejection("invalid_tool_name", clean.take(40), "name", "tool name has an unsupported format")
        }
        if (clean !in schemas(declarations)) {
            return Rejection("unknown_tool", clean, "name", "tool is not advertised by the enabled tool registry")
        }
        return null
    }

    fun validateArguments(name: String, args: JSONObject, declarations: JSONArray): Rejection? {
        val schema = schemas(declarations)[name]
            ?: return Rejection("unknown_tool", name, "name", "tool is not advertised by the enabled tool registry")
        if (args.length() > 200) return Rejection("arguments_too_large", name, "", "too many argument fields")
        val keys = args.keys()
        val present = linkedSetOf<String>()
        while (keys.hasNext()) {
            val field = keys.next()
            if (!fieldNamePattern.matches(field) || field !in schema.properties) {
                return Rejection("unknown_argument", name, field.take(64), "argument is not declared for this tool")
            }
            if (!args.isNull(field)) {
                present += field
                val expected = schema.properties[field].orEmpty()
                val value = args.opt(field)
                validateType(name, field, expected, value)?.let { return it }
            }
        }
        for (required in schema.required) {
            if (required !in present) {
                return Rejection("missing_required_argument", name, required, "required argument is missing or null")
            }
            val value = args.opt(required)
            if (value is String && value.isBlank()) {
                return Rejection("invalid_argument_value", name, required, "required string argument is blank")
            }
        }
        return null
    }

    private fun validateType(name: String, field: String, expected: String, value: Any?): Rejection? {
        if (value == null || value == JSONObject.NULL) return null
        val severityPrefix = "$name.$field"
        when (expected) {
            "string" -> {
                if (value !is String) return Rejection("invalid_argument_type", name, field, "expected string")
                if (value.length > MAX_STRING_VALUE) return Rejection("invalid_argument_value", name, field, "string exceeds length limit")
                val allowed = enumValues[severityPrefix]
                if (allowed != null && allowed.none { it.equals(value, ignoreCase = true) }) {
                    return Rejection("invalid_argument_value", name, field, "value is not one of the supported options")
                }
            }
            "boolean" -> if (value !is Boolean) {
                return Rejection("invalid_argument_type", name, field, "expected boolean")
            }
            "integer" -> {
                val number = when (value) {
                    is Number -> value.toDouble()
                    else -> return Rejection("invalid_argument_type", name, field, "expected integer")
                }
                if (!number.isFinite() || number != floor(number) || number < Int.MIN_VALUE || number > Int.MAX_VALUE) {
                    return Rejection("invalid_argument_type", name, field, "expected integer")
                }
                val range = integerRanges[severityPrefix]
                if (range != null && number.toInt() !in range) {
                    return Rejection("invalid_argument_value", name, field, "integer is outside the supported range")
                }
            }
            "number" -> {
                val number = when (value) {
                    is Number -> value.toDouble()
                    else -> return Rejection("invalid_argument_type", name, field, "expected number")
                }
                if (!number.isFinite()) return Rejection("invalid_argument_value", name, field, "number must be finite")
                if (severityPrefix == "tap_coordinates.x" || severityPrefix == "tap_coordinates.y") {
                    if (number < 0.0) return Rejection("invalid_argument_value", name, field, "coordinate cannot be negative")
                }
            }
            "object", "array" -> {
                if (expected == "object" && value !is JSONObject) return Rejection("invalid_argument_type", name, field, "expected object")
                if (expected == "array" && value !is JSONArray) return Rejection("invalid_argument_type", name, field, "expected array")
            }
            else -> return Rejection("invalid_argument_type", name, field, "unsupported schema type")
        }
        return null
    }

    private fun schemas(declarations: JSONArray): Map<String, Schema> {
        val out = LinkedHashMap<String, Schema>()
        for (i in 0 until declarations.length()) {
            val declaration = declarations.optJSONObject(i) ?: continue
            val name = declaration.optString("name").trim()
            if (name.isEmpty()) continue
            val parameters = declaration.optJSONObject("parameters") ?: JSONObject()
            val propsObj = parameters.optJSONObject("properties") ?: JSONObject()
            val properties = LinkedHashMap<String, String>()
            val propKeys = propsObj.keys()
            while (propKeys.hasNext()) {
                val key = propKeys.next()
                val prop = propsObj.optJSONObject(key) ?: continue
                properties[key] = prop.optString("type", "string")
            }
            val required = LinkedHashSet<String>()
            val requiredArr = parameters.optJSONArray("required") ?: JSONArray()
            for (j in 0 until requiredArr.length()) required += requiredArr.optString(j)
            out[name] = Schema(properties, required)
        }
        return out
    }
}
