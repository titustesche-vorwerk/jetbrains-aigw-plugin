package dev.aigw.sandbox.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SnapshotsTest {
    private val c0 = "9f1134772801d15a5503ac33123fa08a1b5b8e3c"
    private val c1 = "34dc14e91a1c8ddaad30a0e75e8e6565f1cbfce4"

    @Test fun parsesCommitAndChanges() {
        // Real output of SNAPSHOT_SCRIPT (see the script test in the design notes): modified, deleted, added with a non-ASCII name.
        val out = "$c1\nM\ta.txt\nD\tk.txt\nA\tnew file ü.txt\n"
        val snap = parseSnapshotOutput(out, c0)!!
        assertEquals(c1, snap.commit)
        assertEquals(
            listOf(
                EditedFile("a.txt", FileStatus.MODIFIED, c0, c1),
                EditedFile("k.txt", FileStatus.DELETED, c0, c1),
                EditedFile("new file ü.txt", FileStatus.ADDED, c0, c1),
            ),
            snap.changes,
        )
    }

    @Test fun commitOnly() {
        val snap = parseSnapshotOutput("$c0\n", null)!!
        assertEquals(c0, snap.commit)
        assertTrue(snap.changes.isEmpty())
    }

    @Test fun rejectsGarbage() {
        assertNull(parseSnapshotOutput("fatal: not a git repository\n", null))
        assertNull(parseSnapshotOutput("", null))
    }

    @Test fun scriptUsesTempIndexAndPrivateRef() {
        assertTrue(SNAPSHOT_SCRIPT.contains("GIT_INDEX_FILE"))
        assertTrue(SNAPSHOT_SCRIPT.contains("refs/aigw/chat/\$1"))
        // No template leaked into the shell script.
        assertTrue(!SNAPSHOT_SCRIPT.contains("\${'"))
    }

    @Test fun argvForClaude() {
        val argv = claudeArgv(ClaudeLaunch("/bin/sbx", "sb", "/work/proj", model = "sonnet", effort = "high", resume = "s1", systemNote = "note"))
        assertEquals(listOf("/bin/sbx", "exec", "-i", "--no-progress", "-w", "/work/proj", "sb", "claude", "-p"), argv.take(9))
        assertTrue(argv.containsAll(listOf("--input-format", "stream-json", "--output-format", "--verbose", "--include-partial-messages")))
        assertEquals(listOf("--model", "sonnet", "--effort", "high", "--resume", "s1"), argv.takeLast(6))
        val bare = claudeArgv(ClaudeLaunch("/bin/sbx", "sb", "/w", null, "", null, "n"))
        assertTrue("--model" !in bare && "--effort" !in bare && "--resume" !in bare && "--session-id" !in bare)
        // A new conversation gets its id up front; resuming one doesn't pass it again (Claude rejects a used id).
        val fresh = claudeArgv(ClaudeLaunch("/bin/sbx", "sb", "/w", null, null, resume = null, sessionId = "id-1"))
        assertEquals(listOf("--session-id", "id-1"), fresh.takeLast(2))
        val resumed = claudeArgv(ClaudeLaunch("/bin/sbx", "sb", "/w", null, null, resume = "id-1", sessionId = "id-1"))
        assertEquals(listOf("--resume", "id-1"), resumed.takeLast(2))
        assertTrue("--session-id" !in resumed)
    }
}
