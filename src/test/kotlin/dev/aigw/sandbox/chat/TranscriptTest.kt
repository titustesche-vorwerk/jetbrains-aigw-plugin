package dev.aigw.sandbox.chat

import com.google.gson.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TranscriptTest {
    private val dir = "/work/proj"

    private fun replayFixture(): Transcript {
        val lines = javaClass.getResource("/fixtures/chat/session.jsonl")!!.readText().lines().filter { it.isNotBlank() }
        var t = reduce(Transcript(), ChatAction.UserSent("do the three things", emptyList(), emptyList()))
        var turns = 0
        for (line in lines) for (e in parseStreamLine(line)) {
            if (e is StreamEvent.Init && turns == 1) t = reduce(t, ChatAction.UserSent("what color?", emptyList(), emptyList()))
            t = reduce(t, ChatAction.Stream(e, dir))
            if (e is StreamEvent.Result) turns++
        }
        return t
    }

    @Test fun replayBuildsTwoTurns() {
        val t = replayFixture()
        assertFalse(t.busy)
        assertEquals("344d89c5-b34d-4aae-a048-6df97c9dae2f", t.sessionId)
        val ends = t.items.filterIsInstance<TurnEndItem>()
        assertEquals(listOf(1, 2), ends.map { it.turn })
        // Write + Edit of the first turn, before any snapshot confirmed them.
        assertEquals(listOf("a.txt", "notes.txt"), ends[0].files.map { it.path })
        assertTrue(ends[0].files.all { it.status == FileStatus.PENDING })
        assertEquals(emptyList<EditedFile>(), ends[1].files)
        // Per-turn cost is the difference of the cumulative totals.
        assertTrue(ends[1].costUsd!! < ends[0].costUsd!!)
    }

    @Test fun replayHasToolsImageAndFinalText() {
        val t = replayFixture()
        val tools = t.items.filterIsInstance<ToolItem>()
        assertEquals(listOf("Write", "Read", "Read", "Edit"), tools.map { it.name })
        assertTrue(tools.all { it.status == ToolStatus.DONE })
        assertEquals("a.txt", tools[0].summary)
        assertEquals(1, t.items.filterIsInstance<ImageItem>().count { it.image != null })
        val texts = t.items.filterIsInstance<AssistantTextItem>()
        assertTrue(texts.none { it.streaming })
        assertEquals("Red.", texts.last().text)
    }

    @Test fun streamedTextIsReplacedByTheFullBlock() {
        var t = reduce(Transcript(), ChatAction.UserSent("hi", emptyList(), emptyList()))
        t = reduce(t, ChatAction.Stream(StreamEvent.TextStart(0), dir))
        t = reduce(t, ChatAction.Stream(StreamEvent.TextDelta(0, "Hel"), dir))
        t = reduce(t, ChatAction.Stream(StreamEvent.TextDelta(0, "lo"), dir))
        assertEquals("Hello", (t.items.last() as AssistantTextItem).text)
        assertTrue((t.items.last() as AssistantTextItem).streaming)
        t = reduce(t, ChatAction.Stream(StreamEvent.AssistantText("Hello!"), dir))
        val text = t.items.filterIsInstance<AssistantTextItem>().single()
        assertEquals("Hello!", text.text)
        assertFalse(text.streaming)
    }

    @Test fun unsolicitedTurnGetsItsOwnNumber() {
        var t = reduce(Transcript(), ChatAction.UserSent("hi", emptyList(), emptyList()))
        t = reduce(t, ChatAction.Stream(StreamEvent.Init("s", "m"), dir))
        t = reduce(t, ChatAction.Stream(StreamEvent.Result(false, "success", 0.1, "ok", "s"), dir))
        assertEquals(1, t.turn)
        // A background task finished: Claude starts a turn on its own.
        t = reduce(t, ChatAction.Stream(StreamEvent.Init("s", "m"), dir))
        assertTrue(t.busy)
        assertEquals(2, t.turn)
    }

    @Test fun markdownImagesBecomeImageItems() {
        var t = reduce(Transcript(), ChatAction.UserSent("screenshot please", emptyList(), emptyList()))
        t = reduce(t, ChatAction.Stream(StreamEvent.AssistantText("Here:\n\n![shot](/tmp/shot.png)\n\nDone."), dir))
        val img = t.items.filterIsInstance<ImageItem>().single()
        assertEquals("/tmp/shot.png", img.sandboxPath)
        assertNull(img.image)
        t = reduce(t, ChatAction.ImageLoaded(img.id, ImageData("image/png", byteArrayOf(1)), null))
        assertEquals(1, t.items.filterIsInstance<ImageItem>().single().image!!.bytes.size)
        assertEquals("Here:\n\nDone.", stripMarkdownImages("Here:\n\n![shot](/tmp/shot.png)\n\nDone."))
        // Relative paths and URLs are left to the Markdown renderer.
        assertEquals(emptyList<String>(), markdownImagePaths("![a](img.png) ![b](https://x/y.png)"))
    }

    @Test fun turnFilesConfirmAndMergeIntoSession() {
        var t = reduce(Transcript(), ChatAction.UserSent("go", emptyList(), emptyList()))
        t = reduce(t, ChatAction.Stream(StreamEvent.Result(false, "success", 0.1, "", "s"), dir))
        val turn1 = listOf(EditedFile("a.txt", FileStatus.ADDED, "b0", "b1"), EditedFile("k.txt", FileStatus.MODIFIED, "b0", "b1"))
        t = reduce(t, ChatAction.TurnFiles(1, turn1))
        val end = t.items.filterIsInstance<TurnEndItem>().single()
        assertTrue(end.filesConfirmed)
        assertEquals(turn1, end.files)
        assertEquals(turn1, t.sessionFiles)
    }

    @Test fun failedSnapshotKeepsPendingFiles() {
        var t = reduce(Transcript(), ChatAction.UserSent("go", emptyList(), emptyList()))
        val input = JsonObject().apply { addProperty("file_path", "$dir/src/A.kt") }
        t = reduce(t, ChatAction.Stream(StreamEvent.ToolUse("t1", "Edit", input), dir))
        t = reduce(t, ChatAction.Stream(StreamEvent.Result(false, "success", 0.1, "", "s"), dir))
        t = reduce(t, ChatAction.TurnFiles(1, null))
        val end = t.items.filterIsInstance<TurnEndItem>().single()
        assertFalse(end.filesConfirmed)
        assertEquals(listOf("src/A.kt"), end.files.map { it.path })
    }

    @Test fun sessionMergeKeepsFirstBeforeAndNetStatus() {
        val s1 = listOf(EditedFile("new.txt", FileStatus.ADDED, "s0", "s1"), EditedFile("m.txt", FileStatus.MODIFIED, "s0", "s1"))
        val s2 = listOf(
            EditedFile("new.txt", FileStatus.MODIFIED, "s1", "s2"),
            EditedFile("m.txt", FileStatus.DELETED, "s1", "s2"),
            EditedFile("z.txt", FileStatus.ADDED, "s1", "s2"),
        )
        assertEquals(
            listOf(
                EditedFile("m.txt", FileStatus.DELETED, "s0", "s2"),
                EditedFile("new.txt", FileStatus.ADDED, "s0", "s2"),
                EditedFile("z.txt", FileStatus.ADDED, "s1", "s2"),
            ),
            mergeSessionFiles(s1, s2),
        )
        // Added, then deleted again: nothing left to show.
        assertEquals(emptyList<EditedFile>(), mergeSessionFiles(listOf(EditedFile("t", FileStatus.ADDED, "a", "b")), listOf(EditedFile("t", FileStatus.DELETED, "b", "c"))))
        // Deleted, then added back: a modification of the original.
        assertEquals(
            listOf(EditedFile("t", FileStatus.MODIFIED, "a", "c")),
            mergeSessionFiles(listOf(EditedFile("t", FileStatus.DELETED, "a", "b")), listOf(EditedFile("t", FileStatus.ADDED, "b", "c"))),
        )
    }

    @Test fun stoppedTurnSaysStopped() {
        var t = reduce(Transcript(), ChatAction.UserSent("long essay", emptyList(), emptyList()))
        t = reduce(t, ChatAction.StopRequested)
        assertEquals("Stopping…", t.status)
        // What Claude Code reports after an interrupt request.
        t = reduce(t, ChatAction.Stream(StreamEvent.Result(true, "error_during_execution", 0.01, null, "s"), dir))
        assertEquals("Stopped.", t.items.filterIsInstance<TurnEndItem>().single().error)
        assertFalse(t.stopRequested)
        // A later failure is reported as such.
        t = reduce(t, ChatAction.UserSent("again", emptyList(), emptyList()))
        t = reduce(t, ChatAction.Stream(StreamEvent.Result(true, "error_max_turns", 0.02, null, "s"), dir))
        assertEquals("error_max_turns", t.items.filterIsInstance<TurnEndItem>().last().error)
    }

    @Test fun processEndClearsBusyWithNotice() {
        var t = reduce(Transcript(), ChatAction.UserSent("go", emptyList(), emptyList()))
        t = reduce(t, ChatAction.ProcessEnded("Claude stopped (exit code 1)."))
        assertFalse(t.busy)
        assertTrue((t.items.last() as NoticeItem).isError)
    }

    @Test fun toolSummaries() {
        fun input(vararg kv: Pair<String, String>) = JsonObject().apply { kv.forEach { addProperty(it.first, it.second) } }
        assertEquals("./gradlew test  — Run tests", toolSummary("Bash", input("command" to "./gradlew test", "description" to "Run tests"), dir))
        assertEquals("src/A.kt", toolSummary("Read", input("file_path" to "$dir/src/A.kt"), dir))
        assertEquals("/etc/hosts", toolSummary("Read", input("file_path" to "/etc/hosts"), dir))
        assertEquals("first line", toolSummary("Bash", input("command" to "first line\nsecond"), dir))
        assertEquals(160, toolSummary("Grep", input("pattern" to "x".repeat(300)), dir).length)
    }
}
