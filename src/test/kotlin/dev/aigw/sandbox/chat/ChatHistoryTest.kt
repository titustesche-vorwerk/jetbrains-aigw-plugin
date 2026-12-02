package dev.aigw.sandbox.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.ZoneOffset

class ChatHistoryTest {
    private val sid = "344d89c5-b34d-4aae-a048-6df97c9dae2f"
    private val dir = "/tmp/fxws.CBXw"

    private fun fixture(name: String) = javaClass.getResource("/fixtures/chat/$name")!!.readText()

    // ---- list ----

    @Test fun projectDirNameMatchesClaudeCode() {
        assertEquals("-Users-Titus-Tesche-IdeaProjects-jetbrains-aigw-plugin", claudeProjectDirName("/Users/Titus.Tesche/IdeaProjects/jetbrains_aigw_plugin"))
        assertEquals("-tmp-fxws-CBXw", claudeProjectDirName("/tmp/fxws.CBXw"))
    }

    @Test fun parsesConversationListNewestFirst() {
        // Real LIST_CONVERSATIONS_SCRIPT output, plus a custom title, an escaped quote, an empty log and a stray file.
        val out = """
            @@ 344d89c5-b34d-4aae-a048-6df97c9dae2f 1796205993
            "lastPrompt":"Use the Write tool to create a.txt containing x, then the Edit tool"
            @@ efe897bb-d626-479f-b00a-3c7eb48efa52 1796211295
            "lastPrompt":"nice, looks like we are in the sandbox"
            "aiTitle":"Sandbox environment check"
            @@ b7dee72e-0327-455c-9dfe-38e27f73414d 1796206086
            "lastPrompt":"Say \"hi\"\nand nothing else"
            "aiTitle":"Greeting"
            "customTitle":"my rename"
            @@ c1d2218d-8cfb-4814-bc92-2460d7dc701b 1796206999
            @@ not-a-session 1796209999
            "lastPrompt":"x"
        """.trimIndent()
        val list = parseConversationList(out)
        assertEquals(listOf("efe897bb-d626-479f-b00a-3c7eb48efa52", "b7dee72e-0327-455c-9dfe-38e27f73414d", sid), list.map { it.id })
        assertEquals("Sandbox environment check", list[0].title) // AI title over the first prompt
        assertEquals("my rename", list[1].title) // a custom title over both
        assertEquals("Use the Write tool to create a.txt containing x, then the Edit tool", list[2].title)
        assertEquals(1796205993L, list[2].modifiedEpochSec)
    }

    @Test fun titleIsOneShortLine() {
        val long = "x".repeat(200)
        val list = parseConversationList("@@ $sid 1\n\"lastPrompt\":\"\\n  first line\\nsecond $long\"\n@@ efe897bb-d626-479f-b00a-3c7eb48efa52 2\n\"lastPrompt\":\"$long\"\n")
        assertEquals("first line", list.single { it.id == sid }.title)
        assertEquals(80, list.first().title.length)
    }

    @Test fun agoReadsNaturally() {
        val now = 1_800_000_000L
        assertEquals("just now", ago(now - 10, now))
        assertEquals("5 min ago", ago(now - 300, now))
        assertEquals("3 h ago", ago(now - 3 * 3600, now))
        assertEquals("yesterday", ago(now - 30 * 3600, now))
        assertEquals("4 days ago", ago(now - 4 * 86_400, now))
        assertEquals("15 Jan 2027", ago(1_800_000_000L - 0, now + 30 * 86_400, ZoneOffset.UTC))
    }

    // ---- replay ----

    @Test fun replaysRecordedLogLikeTheLiveStream() {
        val t = replayConversation(fixture("conversation.jsonl").lineSequence(), sid, dir)
        assertFalse(t.busy)
        assertEquals(sid, t.sessionId)
        val users = t.items.filterIsInstance<UserItem>()
        assertEquals(2, users.size)
        assertTrue(users[0].text.startsWith("Use the Write tool"))
        assertEquals("What color is this attached image? One word.", users[1].text)
        assertEquals(1, users[1].images.size) // the attached image; the meta "[Image: source: …]" line is left out
        val ends = t.items.filterIsInstance<TurnEndItem>()
        assertEquals(listOf(1, 2), ends.map { it.turn })
        assertEquals(listOf("a.txt", "notes.txt"), ends[0].files.map { it.path })
        assertTrue(ends.all { it.error == null && it.costUsd == null })
        assertEquals(1, t.items.filterIsInstance<ImageItem>().count { it.image != null }) // red.png from Read

        // Same session as the recorded stream: the same tools, results and replies.
        var live = reduce(Transcript(), ChatAction.UserSent("1", emptyList(), emptyList()))
        var turns = 0
        for (line in fixture("session.jsonl").lines()) for (e in parseStreamLine(line)) {
            if (e is StreamEvent.Init && turns == 1) live = reduce(live, ChatAction.UserSent("2", emptyList(), emptyList()))
            live = reduce(live, ChatAction.Stream(e, "/work/proj")) // that recording's paths were rewritten to /work/proj
            if (e is StreamEvent.Result) turns++
        }
        fun ToolItem.key() = Triple(name, summary, status)
        assertEquals(live.items.filterIsInstance<ToolItem>().map { it.key() }, t.items.filterIsInstance<ToolItem>().map { it.key() })
        assertEquals(live.items.filterIsInstance<AssistantTextItem>().map { it.text.replace("/work/proj", dir) }, t.items.filterIsInstance<AssistantTextItem>().map { it.text })
        assertEquals(live.turn, t.turn)
    }

    private fun user(text: String, extra: String = "") =
        """{"type":"user","isSidechain":false$extra,"message":{"role":"user","content":[{"type":"text","text":${com.google.gson.JsonPrimitive(text)}}]}}"""

    private fun userString(text: String) = """{"type":"user","message":{"role":"user","content":${com.google.gson.JsonPrimitive(text)}}}"""

    private fun assistant(text: String, extra: String = "") =
        """{"type":"assistant"$extra,"message":{"role":"assistant","content":[{"type":"text","text":"$text"}]}}"""

    @Test fun interruptsTaskNotificationsAndNoise() {
        val lines = listOf(
            """{"type":"queue-operation","operation":"enqueue"}""",
            user("first"),
            assistant("working"),
            user("[Request interrupted by user]"),
            userString("second"),
            assistant("sub agent text", ""","isSidechain":true"""),
            user("caveat", ""","isMeta":true"""),
            assistant("done two"),
            userString("<task-notification>\n<task-id>abc</task-id>\n</task-notification>"),
            assistant("background task finished"),
            userString("<command-name>/model</command-name>"),
            userString("<local-command-stdout>Set model</local-command-stdout>"),
            "not json",
        )
        val t = replayConversation(lines.asSequence(), sid, dir)
        assertEquals(listOf("first", "second"), t.items.filterIsInstance<UserItem>().map { it.text })
        assertEquals(listOf("working", "done two", "background task finished"), t.items.filterIsInstance<AssistantTextItem>().map { it.text })
        val ends = t.items.filterIsInstance<TurnEndItem>()
        assertEquals(listOf(1, 2, 3), ends.map { it.turn }) // the task notification turn counts, like a live one
        assertEquals(listOf("Stopped.", null, null), ends.map { it.error })
        assertFalse(t.busy)
        assertTrue(t.items.filterIsInstance<AssistantTextItem>().none { it.streaming })
    }

    @Test fun attachedFilesBecomeLabelsAgain() {
        val prepared = prepareMessage("look at these", emptyList(), null) { error("no upload") }.text +
            "\n\nAttached files:\n- src/A.kt (project file)\n- /tmp/aigw-attachments/k/2-notes_v2.txt (copied from the user's machine)"
        assertEquals("look at these" to listOf("src/A.kt", "notes_v2.txt"), splitAttachedFiles(prepared))
        assertEquals("plain" to emptyList<String>(), splitAttachedFiles("plain"))
    }

    // ---- snapshots ----

    @Test fun pairsTurnSnapshotsLikeTheLiveChat() {
        val refs = mapOf(
            "base" to "b0",
            "t1-before" to "b1", "t1-after" to "a1",
            "t2-after" to "a2", // a turn Claude started: no before-snapshot of its own
            "t3-before" to "b3", // its after-snapshot failed
            "t4-after" to "a4",
            "t10-before" to "b10", "t10-after" to "a10",
            "junk" to "x",
        )
        assertEquals(
            listOf(TurnSnapshots(1, "b1", "a1"), TurnSnapshots(2, "a1", "a2"), TurnSnapshots(4, "b3", "a4"), TurnSnapshots(10, "b10", "a10")),
            pairTurnSnapshots(refs),
        )
        assertEquals(listOf(TurnSnapshots(1, "b0", "a1")), pairTurnSnapshots(mapOf("base" to "b0", "t1-after" to "a1")))
        assertEquals(emptyList<TurnSnapshots>(), pairTurnSnapshots(mapOf("t1-after" to "a1")))
    }

    // Real output of LIST_SNAPSHOTS_SCRIPT and TURN_DIFFS_SCRIPT on a test repo.
    private val k = "11111111-2222-3333-4444-555555555555"
    private val b1 = "cb7a0f89da4e60bcda655b992be194ecdcb4bcca"
    private val a1 = "802285033098977b2a71b18d3726588ab2213f0a"
    private val a2 = "21ba0d98ca4ea971008f3e501917fbe57cdb6fab"

    @Test fun parsesSnapshotRefs() {
        val out = """
            c2ab436c6c26e6629c9db878e5c3069d55ce512a refs/aigw/chat/$k/base
            $a1 refs/aigw/chat/$k/t1-after
            $b1 refs/aigw/chat/$k/t1-before
            $a2 refs/aigw/chat/$k/t2-after
            $a2 refs/aigw/chat/other/t1-after
        """.trimIndent()
        val refs = parseSnapshotRefs(out, k)
        assertEquals(setOf("base", "t1-after", "t1-before", "t2-after"), refs.keys)
        assertEquals(b1, refs["t1-before"])
    }

    @Test fun parsesTurnDiffs() {
        val out = "@@ 1 $b1\n$a1\nM\tb.txt\nA\tc ü.txt\n@@ 2 $a1\n$a2\nD\ta.txt\n@@ 3 $a2\n$a2\n"
        val diffs = parseTurnDiffs(out)
        assertEquals(listOf(1, 2, 3), diffs.keys.toList())
        assertEquals(listOf(EditedFile("b.txt", FileStatus.MODIFIED, b1, a1), EditedFile("c ü.txt", FileStatus.ADDED, b1, a1)), diffs[1])
        assertEquals(listOf(EditedFile("a.txt", FileStatus.DELETED, a1, a2)), diffs[2])
        assertEquals(emptyList<EditedFile>(), diffs[3])
    }

    @Test fun restoredTurnFilesFillTheSidebar() {
        var t = replayConversation(fixture("conversation.jsonl").lineSequence(), sid, dir)
        t = reduce(t, ChatAction.TurnFiles(1, listOf(EditedFile("a.txt", FileStatus.ADDED, b1, a1), EditedFile("notes.txt", FileStatus.MODIFIED, b1, a1))))
        val first = t.items.filterIsInstance<TurnEndItem>().first()
        assertTrue(first.filesConfirmed)
        assertEquals(listOf("a.txt", "notes.txt"), t.sessionFiles.map { it.path })
    }

    @Test fun scriptsHaveNoTemplateLeftovers() {
        for (s in listOf(LIST_CONVERSATIONS_SCRIPT, READ_CONVERSATION_SCRIPT, PRUNE_SCRIPT, LIST_SNAPSHOTS_SCRIPT, TURN_DIFFS_SCRIPT)) {
            assertFalse(s.contains("\${'"), s)
        }
        assertTrue(READ_CONVERSATION_SCRIPT.contains("exit 3"))
    }
}
