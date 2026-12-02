package dev.aigw.sandbox.chat

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Base64

/**
 * One thing Claude Code reported on stdout in `--output-format stream-json --verbose --include-partial-messages` mode.
 * Only top-level events are reported: anything a subagent does (non-null `parent_tool_use_id`) is dropped, because its
 * file changes still show up in the turn's snapshot diff.
 */
sealed interface StreamEvent {
    /** `system/init`, sent at the start of every turn. */
    data class Init(val sessionId: String, val model: String?) : StreamEvent

    /** A text content block started (partial messages). [index] is the block index within the API message. */
    data class TextStart(val index: Int) : StreamEvent

    data class TextDelta(val index: Int, val text: String) : StreamEvent

    /** The complete text of one assistant content block; replaces whatever was streamed for it. */
    data class AssistantText(val text: String) : StreamEvent

    data class ToolUse(val id: String, val name: String, val input: JsonObject) : StreamEvent

    data class ToolResult(val toolUseId: String, val isError: Boolean, val text: String, val images: List<ImageData>) : StreamEvent

    /** End of a turn. [totalCostUsd] is cumulative for the whole session. */
    data class Result(
        val isError: Boolean,
        val subtype: String?,
        val totalCostUsd: Double?,
        val text: String?,
        val sessionId: String?,
    ) : StreamEvent

    data class ControlResponse(val requestId: String, val success: Boolean, val response: JsonObject?, val error: String?) : StreamEvent
}

/** An image as base64 data from the stream, decoded. */
class ImageData(val mediaType: String, val bytes: ByteArray)

/** Parses one stdout line. Lines that aren't JSON (e.g. sbx messages) and events the chat doesn't use give an empty list. */
fun parseStreamLine(line: String): List<StreamEvent> {
    val trimmed = line.trim()
    if (!trimmed.startsWith("{")) return emptyList()
    val o = try {
        JsonParser.parseString(trimmed).takeIf { it.isJsonObject }?.asJsonObject
    } catch (_: Exception) {
        null
    } ?: return emptyList()
    if (o.has("parent_tool_use_id") && !o.get("parent_tool_use_id").isJsonNull) return emptyList()

    return when (o.str("type")) {
        "system" -> if (o.str("subtype") == "init") {
            listOfNotNull(o.str("session_id")?.let { StreamEvent.Init(it, o.str("model")) })
        } else {
            emptyList()
        }
        "stream_event" -> streamEvent(o.obj("event"))
        "assistant" -> o.obj("message")?.arr("content").orEmpty().mapNotNull { assistantBlock(it) }
        "user" -> o.obj("message")?.arr("content").orEmpty().mapNotNull { toolResult(it) }
        "result" -> listOf(
            StreamEvent.Result(
                isError = o.bool("is_error"),
                subtype = o.str("subtype"),
                totalCostUsd = o.get("total_cost_usd")?.takeIf { it.isJsonPrimitive }?.asDouble,
                text = o.str("result"),
                sessionId = o.str("session_id"),
            ),
        )
        "control_response" -> listOfNotNull(controlResponse(o.obj("response")))
        else -> emptyList()
    }
}

private fun streamEvent(ev: JsonObject?): List<StreamEvent> {
    ev ?: return emptyList()
    val index = ev.get("index")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
    return when (ev.str("type")) {
        "content_block_start" -> if (ev.obj("content_block")?.str("type") == "text") listOf(StreamEvent.TextStart(index)) else emptyList()
        "content_block_delta" -> {
            val d = ev.obj("delta")
            if (d?.str("type") == "text_delta") listOfNotNull(d.str("text")?.let { StreamEvent.TextDelta(index, it) }) else emptyList()
        }
        else -> emptyList()
    }
}

private fun assistantBlock(el: JsonElement): StreamEvent? {
    val b = el.takeIf { it.isJsonObject }?.asJsonObject ?: return null
    return when (b.str("type")) {
        "text" -> b.str("text")?.let { StreamEvent.AssistantText(it) }
        "tool_use" -> {
            val id = b.str("id") ?: return null
            StreamEvent.ToolUse(id, b.str("name").orEmpty(), b.obj("input") ?: JsonObject())
        }
        else -> null
    }
}

private fun toolResult(el: JsonElement): StreamEvent? {
    val b = el.takeIf { it.isJsonObject }?.asJsonObject ?: return null
    if (b.str("type") != "tool_result") return null
    val id = b.str("tool_use_id") ?: return null
    val content = b.get("content")
    val texts = mutableListOf<String>()
    val images = mutableListOf<ImageData>()
    when {
        content == null || content.isJsonNull -> Unit
        content.isJsonPrimitive -> texts += content.asString
        content.isJsonArray -> content.asJsonArray.forEach { part ->
            val p = part.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            when (p.str("type")) {
                "text" -> p.str("text")?.let { texts += it }
                "image" -> decodeImage(p.obj("source"))?.let { images += it }
            }
        }
    }
    return StreamEvent.ToolResult(id, b.bool("is_error"), texts.joinToString("\n"), images)
}

private fun decodeImage(src: JsonObject?): ImageData? {
    src ?: return null
    if (src.str("type") != "base64") return null
    val data = src.str("data") ?: return null
    return try {
        ImageData(src.str("media_type") ?: "image/png", Base64.getDecoder().decode(data))
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun controlResponse(r: JsonObject?): StreamEvent? {
    r ?: return null
    val id = r.str("request_id") ?: return null
    return StreamEvent.ControlResponse(id, r.str("subtype") == "success", r.obj("response"), r.str("error"))
}

// ---- input lines (stdin) ----

/** The stdin line for one user turn: [text] plus base64 images. */
fun userMessageLine(text: String, images: List<ImageData>): String {
    val content = JsonArray()
    if (text.isNotEmpty()) content.add(JsonObject().apply { addProperty("type", "text"); addProperty("text", text) })
    images.forEach { img ->
        content.add(JsonObject().apply {
            addProperty("type", "image")
            add("source", JsonObject().apply {
                addProperty("type", "base64")
                addProperty("media_type", img.mediaType)
                addProperty("data", Base64.getEncoder().encodeToString(img.bytes))
            })
        })
    }
    val message = JsonObject().apply { addProperty("role", "user"); add("content", content) }
    return JsonObject().apply { addProperty("type", "user"); add("message", message) }.toString()
}

/** A `control_request` line, e.g. subtype `interrupt`, `initialize`, `set_model`, `apply_flag_settings`. */
fun controlRequestLine(requestId: String, subtype: String, fill: JsonObject.() -> Unit = {}): String {
    val request = JsonObject().apply { addProperty("subtype", subtype); fill() }
    return JsonObject().apply {
        addProperty("type", "control_request")
        addProperty("request_id", requestId)
        add("request", request)
    }.toString()
}

// ---- models (initialize response) ----

/** A model Claude Code offers, from the `initialize` control response. [value] is what `set_model` takes. */
data class ModelOption(val value: String, val displayName: String, val effortLevels: List<String>)

fun parseModels(initializeResponse: JsonObject?): List<ModelOption> =
    initializeResponse?.arr("models").orEmpty().mapNotNull { el ->
        val m = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
        val value = m.str("value") ?: return@mapNotNull null
        val levels = if (m.bool("supportsEffort")) m.arr("supportedEffortLevels").orEmpty().mapNotNull { it.asStringOrNull() } else emptyList()
        ModelOption(value, m.str("displayName") ?: value, levels)
    }

// ---- Gson helpers ----

internal fun JsonObject.str(key: String): String? = get(key)?.asStringOrNull()

private fun JsonElement.asStringOrNull(): String? = takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

private fun JsonObject.bool(key: String): Boolean =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean ?: false

private fun JsonObject.obj(key: String): JsonObject? = get(key)?.takeIf { it.isJsonObject }?.asJsonObject

private fun JsonObject.arr(key: String): List<JsonElement>? = get(key)?.takeIf { it.isJsonArray }?.asJsonArray?.toList()
