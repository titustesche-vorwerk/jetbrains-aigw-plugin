package dev.aigw.sandbox.chat

import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Parsing of Claude Code stream-json output, from a session recorded with Claude Code 2.1.334 (paths anonymized). */
class StreamJsonTest {
    private val lines = javaClass.getResource("/fixtures/chat/session.jsonl")!!.readText().lines().filter { it.isNotBlank() }
    private val events = lines.flatMap { parseStreamLine(it) }

    @Test fun initCarriesSessionAndModel() {
        val init = events.filterIsInstance<StreamEvent.Init>()
        assertEquals(2, init.size) // one per turn
        assertEquals("344d89c5-b34d-4aae-a048-6df97c9dae2f", init[0].sessionId)
        assertEquals("claude-haiku-5-5", init[0].model)
    }

    @Test fun toolCallsInOrder() {
        val tools = events.filterIsInstance<StreamEvent.ToolUse>()
        assertEquals(listOf("Write", "Read", "Read", "Edit"), tools.map { it.name })
        assertEquals("/work/proj/a.txt", tools[0].input.get("file_path").asString)
    }

    @Test fun imageToolResultIsDecoded() {
        val results = events.filterIsInstance<StreamEvent.ToolResult>()
        val image = results.single { it.images.isNotEmpty() }.images.single()
        assertEquals("image/png", image.mediaType)
        assertEquals(0x89.toByte(), image.bytes[0]) // PNG signature
        assertTrue(results.none { it.isError })
    }

    @Test fun textStreamsAndCompletes() {
        assertTrue(events.any { it is StreamEvent.TextStart })
        val streamed = events.filterIsInstance<StreamEvent.TextDelta>().joinToString("") { it.text }
        val full = events.filterIsInstance<StreamEvent.AssistantText>().joinToString("") { it.text }
        assertEquals(full, streamed)
    }

    @Test fun resultsHaveCumulativeCost() {
        val results = events.filterIsInstance<StreamEvent.Result>()
        assertEquals(2, results.size)
        assertFalse(results[0].isError)
        assertTrue(results[1].totalCostUsd!! > results[0].totalCostUsd!!)
    }

    @Test fun ignoresNonJsonAndSubagentEvents() {
        assertEquals(emptyList<StreamEvent>(), parseStreamLine("Starting sandbox…"))
        assertEquals(emptyList<StreamEvent>(), parseStreamLine("{not json"))
        val sub = """{"type":"assistant","parent_tool_use_id":"toolu_1","message":{"content":[{"type":"text","text":"hi"}]}}"""
        assertEquals(emptyList<StreamEvent>(), parseStreamLine(sub))
    }

    @Test fun controlResponse() {
        val ok = parseStreamLine("""{"type":"control_response","response":{"subtype":"success","request_id":"r1","response":{"model":"x"}}}""").single()
        assertEquals(StreamEvent.ControlResponse("r1", true, JsonParser.parseString("""{"model":"x"}""").asJsonObject, null), ok)
        val err = parseStreamLine("""{"type":"control_response","response":{"subtype":"error","request_id":"r2","error":"nope"}}""").single()
        assertEquals("nope", (err as StreamEvent.ControlResponse).error)
        assertFalse(err.success)
    }

    @Test fun modelsFromInitialize() {
        val response = JsonParser.parseString(
            """{"models":[
              {"value":"default","displayName":"Default (recommended)","supportsEffort":true,"supportedEffortLevels":["low","high"]},
              {"value":"claude-haiku-5-5","displayName":"Claude Haiku 5.5","supportsEffort":false}
            ]}""",
        ).asJsonObject
        assertEquals(
            listOf(
                ModelOption("default", "Default (recommended)", listOf("low", "high")),
                ModelOption("claude-haiku-5-5", "Claude Haiku 5.5", emptyList()),
            ),
            parseModels(response),
        )
    }

    @Test fun userMessageWithImage() {
        val line = userMessageLine("What is this?", listOf(ImageData("image/png", byteArrayOf(1, 2, 3))))
        val o = JsonParser.parseString(line).asJsonObject
        assertEquals("user", o.get("type").asString)
        val content = o.getAsJsonObject("message").getAsJsonArray("content")
        assertEquals("What is this?", content[0].asJsonObject.get("text").asString)
        val source = content[1].asJsonObject.getAsJsonObject("source")
        assertEquals("AQID", source.get("data").asString)
        assertEquals("image/png", source.get("media_type").asString)
    }

    @Test fun controlRequest() {
        val o = JsonParser.parseString(controlRequestLine("r9", "set_model") { addProperty("model", "sonnet") }).asJsonObject
        assertEquals("control_request", o.get("type").asString)
        assertEquals("r9", o.get("request_id").asString)
        assertEquals("set_model", o.getAsJsonObject("request").get("subtype").asString)
        assertEquals("sonnet", o.getAsJsonObject("request").get("model").asString)
    }
}
