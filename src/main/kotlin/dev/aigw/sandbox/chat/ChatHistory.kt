package dev.aigw.sandbox.chat

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64

/**
 * Earlier conversations, read from the logs Claude Code keeps in the sandbox:
 * `${CLAUDE_CONFIG_DIR:-~/.claude}/projects/<project dir name>/<session id>.jsonl`. Nothing is stored on the host
 * besides the id of the open conversation.
 */
data class ConversationInfo(val id: String, val title: String, val modifiedEpochSec: Long)

private val SESSION_ID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

fun isSessionId(s: String?): Boolean = s != null && SESSION_ID.matches(s)

/** Claude Code's folder for [dir] under `projects/`: every character but a letter or digit becomes `-`. */
fun claudeProjectDirName(dir: String): String = dir.replace(Regex("[^A-Za-z0-9]"), "-")

/**
 * `$1` = project dir name. Per log: `@@ <id> <mtime>`, then its first prompt and its latest custom/AI title as the raw
 * JSON members. grep instead of reading whole logs: they also hold every API request and get large.
 */
internal const val LIST_CONVERSATIONS_SCRIPT = """d="${'$'}{CLAUDE_CONFIG_DIR:-${'$'}HOME/.claude}/projects/${'$'}1"
[ -d "${'$'}d" ] || exit 0
for f in "${'$'}d"/*.jsonl; do
  [ -f "${'$'}f" ] || continue
  printf '@@ %s %s\n' "${'$'}(basename "${'$'}f" .jsonl)" "${'$'}(stat -c %Y "${'$'}f")"
  grep -E -o -m 1 '"lastPrompt":"([^"\\]|\\.)*"' "${'$'}f" | head -n 1
  grep -E -o '"aiTitle":"([^"\\]|\\.)*"' "${'$'}f" | tail -n 1
  grep -E -o '"customTitle":"([^"\\]|\\.)*"' "${'$'}f" | tail -n 1
done
exit 0
"""

/** `$1` = project dir name, `$2` = session id. Prints the log's message lines; exit 3 if there is no such log. */
internal const val READ_CONVERSATION_SCRIPT = """base="${'$'}{CLAUDE_CONFIG_DIR:-${'$'}HOME/.claude}/projects"
f="${'$'}base/${'$'}1/${'$'}2.jsonl"
[ -f "${'$'}f" ] || f=${'$'}(ls "${'$'}base"/*/"${'$'}2.jsonl" 2>/dev/null | head -n 1)
[ -n "${'$'}f" ] && [ -f "${'$'}f" ] || exit 3
grep -E '"type":"(user|assistant)"' "${'$'}f"
exit 0
"""

/** Parses [LIST_CONVERSATIONS_SCRIPT] output, newest first. Logs without a prompt (nothing was ever sent) are left out. */
fun parseConversationList(stdout: String): List<ConversationInfo> {
    val out = mutableListOf<ConversationInfo>()
    var id: String? = null
    var mtime = 0L
    var prompt: String? = null
    var aiTitle: String? = null
    var customTitle: String? = null
    fun flush() {
        val title = customTitle ?: aiTitle ?: prompt
        if (id != null && !title.isNullOrBlank()) out += ConversationInfo(id!!, oneLine(title), mtime)
        id = null; prompt = null; aiTitle = null; customTitle = null
    }
    for (line in stdout.lineSequence()) {
        if (line.startsWith("@@ ")) {
            flush()
            val parts = line.removePrefix("@@ ").trim().split(' ')
            id = parts.getOrNull(0)?.takeIf(::isSessionId)
            mtime = parts.getOrNull(1)?.toLongOrNull() ?: 0L
            continue
        }
        val member = runCatching { JsonParser.parseString("{$line}").asJsonObject }.getOrNull() ?: continue
        member.str("lastPrompt")?.let { prompt = it }
        member.str("aiTitle")?.let { aiTitle = it }
        member.str("customTitle")?.let { customTitle = it }
    }
    flush()
    return out.sortedByDescending { it.modifiedEpochSec }
}

private fun oneLine(s: String): String {
    val line = s.trim().lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim()
    return if (line.length > 80) line.take(79) + "…" else line
}

/** "just now", "5 min ago", "3 h ago", "yesterday", "4 days ago", else the date. */
fun ago(epochSec: Long, nowEpochSec: Long = Instant.now().epochSecond, zone: ZoneId = ZoneId.systemDefault()): String {
    val d = (nowEpochSec - epochSec).coerceAtLeast(0)
    return when {
        d < 60 -> "just now"
        d < 3600 -> "${d / 60} min ago"
        d < 86_400 -> "${d / 3600} h ago"
        d < 2 * 86_400 -> "yesterday"
        d < 7 * 86_400 -> "${d / 86_400} days ago"
        else -> DateTimeFormatter.ofPattern("d MMM yyyy").withZone(zone).format(Instant.ofEpochSecond(epochSec))
    }
}

// ---- replay ----

private const val INTERRUPTED = "[Request interrupted by user"
private const val TASK_NOTIFICATION = "<task-notification>"

/** User lines that aren't prompts: output of slash commands and the like. */
private val NOT_A_PROMPT = listOf("<command-name>", "<command-message>", "<local-command-", "<system-reminder>", "<bash-")

/**
 * Rebuilds the chat of a saved conversation from its log [lines], through [reduce] as if it were streamed, so it looks
 * the same as a live one and its turns are numbered the same way. Costs aren't in the log; edited files come from the
 * Write/Edit calls (their diffs are added with [ChatAction.TurnFiles] from the conversation's snapshots).
 */
fun replayConversation(lines: Sequence<String>, sessionId: String, projectDir: String?): Transcript {
    var t = Transcript()
    fun apply(a: ChatAction) {
        t = reduce(t, a)
    }
    fun endTurn(error: Boolean = false) {
        if (!t.busy) return
        if (error) apply(ChatAction.StopRequested)
        apply(ChatAction.Stream(StreamEvent.Result(error, null, null, null, sessionId), projectDir))
    }
    for (line in lines) {
        val o = runCatching { JsonParser.parseString(line.trim()).takeIf { it.isJsonObject }?.asJsonObject }.getOrNull() ?: continue
        if (o.flag("isSidechain") || o.flag("isMeta")) continue
        when (o.str("type")) {
            "assistant" -> {
                if (!t.busy) apply(ChatAction.Stream(StreamEvent.Init(sessionId, null), projectDir))
                parseStreamLine(line).forEach { apply(ChatAction.Stream(it, projectDir)) }
            }
            "user" -> {
                parseStreamLine(line).forEach { apply(ChatAction.Stream(it, projectDir)) } // tool results
                val prompt = userPrompt(o) ?: continue
                when {
                    prompt.text.startsWith(INTERRUPTED) -> endTurn(error = true)
                    prompt.text.startsWith(TASK_NOTIFICATION) -> {
                        endTurn()
                        apply(ChatAction.Stream(StreamEvent.Init(sessionId, null), projectDir)) // a turn Claude started
                    }
                    NOT_A_PROMPT.any { prompt.text.startsWith(it) } -> Unit
                    else -> {
                        endTurn()
                        val (text, labels) = splitAttachedFiles(prompt.text)
                        apply(ChatAction.UserSent(text, labels, prompt.images))
                    }
                }
            }
        }
    }
    endTurn()
    return t.copy(sessionId = sessionId)
}

private class Prompt(val text: String, val images: List<ImageData>)

/** The text and images of a user line, or null if it only carries tool results. */
private fun userPrompt(o: JsonObject): Prompt? {
    val content = o.getAsJsonObject("message")?.get("content") ?: return null
    if (content.isJsonPrimitive) return Prompt(content.asString.trim(), emptyList())
    if (!content.isJsonArray) return null
    val texts = mutableListOf<String>()
    val images = mutableListOf<ImageData>()
    for (part in content.asJsonArray) {
        val p = part.takeIf { it.isJsonObject }?.asJsonObject ?: continue
        when (p.str("type")) {
            "text" -> p.str("text")?.let { texts += it }
            "image" -> p.getAsJsonObject("source")?.let { src ->
                val data = src.str("data") ?: return@let
                runCatching { Base64.getDecoder().decode(data) }.getOrNull()?.let { images += ImageData(src.str("media_type") ?: "image/png", it) }
            }
        }
    }
    if (texts.isEmpty() && images.isEmpty()) return null
    return Prompt(texts.joinToString("\n").trim(), images)
}

/** Undoes what [prepareMessage] appends: the prompt without its "Attached files:" list, and that list's labels. */
internal fun splitAttachedFiles(text: String): Pair<String, List<String>> {
    val marker = "\n\nAttached files:\n"
    val at = text.lastIndexOf(marker)
    if (at < 0) return text to emptyList()
    val labels = text.substring(at + marker.length).lines().mapNotNull { line ->
        val ref = line.removePrefix("- ").takeIf { line.startsWith("- ") } ?: return@mapNotNull null
        val path = ref.substringBeforeLast(" (")
        if (ref.endsWith("(project file)")) path else path.substringAfterLast('/').replace(Regex("^\\d+-"), "")
    }
    return text.substring(0, at).trim() to labels
}

private fun JsonObject.flag(key: String): Boolean = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean ?: false

// ---- snapshots of a saved conversation ----

/** One turn's snapshots: the diff from [before] to [after] is what the turn changed. */
data class TurnSnapshots(val turn: Int, val before: String, val after: String)

/**
 * Pairs the snapshot refs of one conversation (label → commit, labels `base`, `t<n>-before`, `t<n>-after`) the way the
 * live chat did: a turn's "before" is its own before-snapshot, or else the latest snapshot taken ahead of it.
 */
fun pairTurnSnapshots(refs: Map<String, String>): List<TurnSnapshots> {
    val turnRef = Regex("t(\\d+)-(before|after)")
    val byTurn = sortedMapOf<Int, MutableMap<String, String>>()
    for ((label, commit) in refs) {
        val m = turnRef.matchEntire(label) ?: continue
        byTurn.getOrPut(m.groupValues[1].toInt()) { mutableMapOf() }[m.groupValues[2]] = commit
    }
    var last = refs["base"]
    val out = mutableListOf<TurnSnapshots>()
    for ((turn, snaps) in byTurn) {
        val before = snaps["before"] ?: last
        val after = snaps["after"]
        if (before != null && after != null) out += TurnSnapshots(turn, before, after)
        last = after ?: snaps["before"] ?: last
    }
    return out
}

/** Parses `git for-each-ref --format='%(objectname) %(refname)' refs/aigw/chat/<key>/` into label → commit. */
fun parseSnapshotRefs(stdout: String, key: String): Map<String, String> {
    val prefix = "refs/aigw/chat/$key/"
    return stdout.lines().mapNotNull { line ->
        val (commit, ref) = line.trim().split(' ', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
        if (ref.startsWith(prefix)) ref.removePrefix(prefix) to commit else null
    }.toMap()
}

/** Parses [TURN_DIFFS_SCRIPT] output (`@@ <turn> <before>` + [SNAPSHOT_SCRIPT]-style lines) into each turn's changes. */
fun parseTurnDiffs(stdout: String): Map<Int, List<EditedFile>> {
    val out = linkedMapOf<Int, List<EditedFile>>()
    for (chunk in stdout.split(Regex("(?m)^@@ ")).drop(1)) {
        val header = chunk.lineSequence().first().trim().split(' ')
        val turn = header.getOrNull(0)?.toIntOrNull() ?: continue
        val before = header.getOrNull(1) ?: continue
        parseSnapshotOutput(chunk.substringAfter('\n', ""), before)?.let { out[turn] = it.changes }
    }
    return out
}
