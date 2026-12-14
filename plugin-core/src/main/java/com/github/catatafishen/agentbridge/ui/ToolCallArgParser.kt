package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.bridge.MessageFormatter
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser

/**
 * Pure parsing and extraction functions for tool-call arguments and results.
 * Extracted from the old JCEF chat panel to enable unit testing without Swing/JCEF dependencies.
 */
object ToolCallArgParser {

    private const val SLEEP_TOOL_ID = "sleep"

    /**
     * Returns `true` when [text] looks like a JSON object or array
     * (starts/ends with `{}`/`[]`).
     */
    fun isJson(text: String): Boolean =
        (text.startsWith("{") && text.endsWith("}")) || (text.startsWith("[") && text.endsWith("]"))

    /**
     * Pretty-prints a JSON string. Returns the input unchanged on parse failure.
     */
    fun prettyJson(json: String): String {
        return try {
            val el = JsonParser.parseString(json)
            GsonBuilder().setPrettyPrinting().create().toJson(el)
        } catch (_: Exception) {
            json
        }
    }

    /**
     * Extracts the optional `"title"` field from tool-call arguments JSON.
     * When present, this is used as the chip display label instead of the generic tool name.
     * Returns `null` if the field is absent, blank, or arguments are not valid JSON.
     */
    fun extractChipTitle(arguments: String?): String? {
        if (arguments.isNullOrBlank()) return null
        return try {
            val json = JsonParser.parseString(arguments)
            if (!json.isJsonObject) return null
            json.asJsonObject["title"]
                ?.takeIf { it.isJsonPrimitive }
                ?.asString
                ?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Default chip label for tools whose arguments say more than the tool name does, used when the
     * agent did not supply a `"title"`. Currently `sleep`, shown as "30s sleep".
     * Returns `null` to fall back to the tool's display name.
     */
    fun defaultChipTitle(toolId: String?, arguments: String?): String? {
        if (toolId != SLEEP_TOOL_ID || arguments.isNullOrBlank()) return null
        return try {
            val seconds = JsonParser.parseString(arguments).asJsonObject["seconds"]
                ?.takeIf { it.isJsonPrimitive }
                ?.asBigDecimal?.intValueExact()
            seconds?.let { "${it}s sleep" }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Checks common keys: `path`, `file`, `filename`, `filepath`.
     * Returns `null` if no file path is found or arguments are not valid JSON.
     */
    fun extractFilePathFromArgs(arguments: String?): String? {
        if (arguments.isNullOrBlank()) return null
        try {
            val json = JsonParser.parseString(arguments)
            if (!json.isJsonObject) return null
            val obj = json.asJsonObject
            for (key in listOf("path", "file", "filename", "filepath")) {
                if (obj.has(key) && obj[key].isJsonPrimitive) {
                    return obj[key].asString
                }
            }
        } catch (_: Exception) {
            // Ignore parse errors
        }
        return null
    }

    /**
     * Extracts the summary text from `task_complete` arguments JSON.
     * Returns the `"summary"` field if present, otherwise the raw arguments string.
     */
    fun extractTaskCompleteSummary(arguments: String?): String {
        if (arguments.isNullOrBlank()) return ""
        try {
            val json = JsonParser.parseString(arguments)
            if (json.isJsonObject) {
                val obj = json.asJsonObject
                if (obj.has("summary") && obj["summary"].isJsonPrimitive) {
                    return obj["summary"].asString
                }
            }
        } catch (_: Exception) {
            // not valid JSON — fall through to raw text
        }
        return arguments
    }

    /**
     * Extracts before/after text from tool arguments for diff viewing.
     * Supports `edit_text` (`old_str`/`new_str`).
     * Returns `null` if no diff pair is found.
     */
    fun extractDiffFromArgs(arguments: String?): Pair<String, String>? {
        if (arguments.isNullOrBlank()) return null
        return try {
            val json = JsonParser.parseString(arguments).asJsonObject
            val oldStr = json["old_str"]?.asString
            val newStr = json["new_str"]?.asString
            if (oldStr != null && newStr != null && (oldStr.isNotBlank() || newStr.isNotBlank())) {
                Pair(oldStr, newStr)
            } else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Normalizes a stored chip status string to a valid CSS class token.
     * Non-canonical values fall back to [com.github.catatafishen.agentbridge.bridge.MessageFormatter.ChipStatus.FAILED].
     */
    fun normalizeChipStatus(raw: String?): String {
        return when (raw) {
            MessageFormatter.ChipStatus.PENDING,
            MessageFormatter.ChipStatus.RUNNING,
            MessageFormatter.ChipStatus.COMPLETE,
            MessageFormatter.ChipStatus.FAILED,
            MessageFormatter.ChipStatus.DENIED,
            MessageFormatter.ChipStatus.THINKING -> raw

            null, "completed" -> MessageFormatter.ChipStatus.COMPLETE
            else -> MessageFormatter.ChipStatus.FAILED
        }
    }
}
