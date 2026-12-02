package dev.aigw.sandbox.chat

import com.google.gson.JsonObject

/** A/M/D as git reports them; [PENDING] = seen in a Write/Edit call, not confirmed by a snapshot diff yet. */
enum class FileStatus(val badge: String) { ADDED("A"), MODIFIED("M"), DELETED("D"), PENDING("…") }

/**
 * A file a turn (or the session) changed in the sandbox. [path] is relative to the repository root. [before]/[after] are
 * snapshot commits in the sandbox repo (null while [status] is [FileStatus.PENDING]).
 */
data class EditedFile(val path: String, val status: FileStatus, val before: String? = null, val after: String? = null)

sealed interface ChatItem {
    val id: String
}

data class UserItem(override val id: String, val text: String, val attachments: List<String>, val images: List<ImageData>) : ChatItem

data class AssistantTextItem(override val id: String, val text: String, val streaming: Boolean) : ChatItem

enum class ToolStatus { RUNNING, DONE, FAILED }

data class ToolItem(
    override val id: String,
    val name: String,
    val summary: String,
    val status: ToolStatus,
    val output: String? = null,
) : ChatItem

/** An image to show: from a tool result ([image] set) or a Markdown image path in a reply (loaded later from [sandboxPath]). */
data class ImageItem(
    override val id: String,
    val image: ImageData?,
    val sandboxPath: String? = null,
    val error: String? = null,
) : ChatItem

/** Closes a turn: the files it changed, its cost, and an error if the turn failed. */
data class TurnEndItem(
    override val id: String,
    val turn: Int,
    val files: List<EditedFile>,
    val filesConfirmed: Boolean,
    val costUsd: Double?,
    val error: String?,
) : ChatItem

data class NoticeItem(override val id: String, val text: String, val isError: Boolean) : ChatItem

/** Everything about the conversation the window shows. Immutable; changed only through [reduce]. */
data class Transcript(
    val items: List<ChatItem> = emptyList(),
    /** A turn is running (user-sent or one Claude started itself, e.g. after a background task finished). */
    val busy: Boolean = false,
    val status: String? = null,
    val sessionId: String? = null,
    val model: String? = null,
    val models: List<ModelOption> = emptyList(),
    val turn: Int = 0,
    /** Files seen in Write/Edit calls of the running turn. */
    val pendingFiles: List<EditedFile> = emptyList(),
    /** Every file the session changed: first snapshot before it → latest after it. */
    val sessionFiles: List<EditedFile> = emptyList(),
    val lastCostUsd: Double? = null,
    /** The user pressed Stop during the running turn. */
    val stopRequested: Boolean = false,
    private val nextId: Int = 0,
    /** Item id of the text block that is streaming, by content block index. */
    private val streaming: Map<Int, String> = emptyMap(),
) {
    fun newId(prefix: String): Pair<Transcript, String> = copy(nextId = nextId + 1) to "$prefix-$nextId"
    internal fun streamingIds() = streaming
    internal fun withStreaming(map: Map<Int, String>) = copy(streaming = map)
}

/** Things the chat does besides parsing the stream, fed through [reduce] like stream events. */
sealed interface ChatAction {
    data class UserSent(val text: String, val attachments: List<String>, val images: List<ImageData>) : ChatAction
    data class Stream(val event: StreamEvent, val projectDir: String?) : ChatAction
    /** Snapshot diff of [turn] arrived. Null [files] = the snapshot failed (keep the pending list). */
    data class TurnFiles(val turn: Int, val files: List<EditedFile>?) : ChatAction
    data class ImageLoaded(val itemId: String, val image: ImageData?, val error: String?) : ChatAction
    data class Models(val models: List<ModelOption>) : ChatAction
    data class Notice(val text: String, val isError: Boolean) : ChatAction
    /** The agent process ended. [message] explains why when it wasn't asked to stop. */
    data class ProcessEnded(val message: String?) : ChatAction
    data class Status(val text: String?) : ChatAction
    data object StopRequested : ChatAction
}

private val MD_IMAGE = Regex("""!\[([^\]]*)]\((/[^)\s]+)\)""")

/** Absolute sandbox paths of Markdown images in [text], in order. */
fun markdownImagePaths(text: String): List<String> = MD_IMAGE.findAll(text).map { it.groupValues[2] }.distinct().toList()

/** [text] without its Markdown images of absolute paths (they're shown as image items instead). */
fun stripMarkdownImages(text: String): String = MD_IMAGE.replace(text, "").replace(Regex("\n{3,}"), "\n\n").trim()

private val EDIT_TOOLS = setOf("Write", "Edit", "MultiEdit", "NotebookEdit")

fun reduce(t: Transcript, a: ChatAction): Transcript = when (a) {
    is ChatAction.UserSent -> {
        val (t1, id) = t.newId("user")
        t1.copy(
            items = t1.items + UserItem(id, a.text, a.attachments, a.images),
            busy = true,
            status = "Waiting for Claude…",
            turn = t1.turn + 1,
            pendingFiles = emptyList(),
        )
    }
    is ChatAction.Stream -> reduceStream(t, a.event, a.projectDir)
    is ChatAction.TurnFiles -> reduceTurnFiles(t, a)
    is ChatAction.ImageLoaded -> t.copy(items = t.items.map {
        if (it is ImageItem && it.id == a.itemId) it.copy(image = a.image, error = a.error) else it
    })
    is ChatAction.Models -> t.copy(models = a.models)
    is ChatAction.Notice -> {
        val (t1, id) = t.newId("notice")
        t1.copy(items = t1.items + NoticeItem(id, a.text, a.isError))
    }
    is ChatAction.ProcessEnded -> {
        val t1 = finishStreaming(t).copy(busy = false, status = null, stopRequested = false)
        if (a.message == null) t1 else reduce(t1, ChatAction.Notice(a.message, true))
    }
    is ChatAction.Status -> t.copy(status = a.text)
    ChatAction.StopRequested -> if (t.busy) t.copy(stopRequested = true, status = "Stopping…") else t
}

private fun reduceStream(t: Transcript, e: StreamEvent, projectDir: String?): Transcript = when (e) {
    is StreamEvent.Init -> {
        // A turn Claude started on its own (no UserSent before it) still gets its own number.
        val unsolicited = !t.busy
        t.copy(
            sessionId = e.sessionId,
            model = e.model ?: t.model,
            busy = true,
            status = t.status ?: "Claude is working…",
            turn = if (unsolicited) t.turn + 1 else t.turn,
            pendingFiles = if (unsolicited) emptyList() else t.pendingFiles,
        )
    }
    is StreamEvent.TextStart -> {
        val (t1, id) = t.newId("text")
        t1.copy(items = t1.items + AssistantTextItem(id, "", streaming = true), status = "Claude is writing…")
            .withStreaming(t1.streamingIds() + (e.index to id))
    }
    is StreamEvent.TextDelta -> {
        val id = t.streamingIds()[e.index]
        if (id == null) {
            val (t1, newId) = t.newId("text")
            t1.copy(items = t1.items + AssistantTextItem(newId, e.text, streaming = true))
                .withStreaming(t1.streamingIds() + (e.index to newId))
        } else {
            t.copy(items = t.items.map { if (it.id == id && it is AssistantTextItem) it.copy(text = it.text + e.text) else it })
        }
    }
    is StreamEvent.AssistantText -> {
        // The full block replaces the streamed one with the lowest index still open (blocks complete in order).
        val open = t.streamingIds().minByOrNull { it.key }
        val withText = if (open != null) {
            t.copy(items = t.items.map {
                if (it.id == open.value && it is AssistantTextItem) it.copy(text = e.text, streaming = false) else it
            }).withStreaming(t.streamingIds() - open.key)
        } else {
            val (t1, id) = t.newId("text")
            t1.copy(items = t1.items + AssistantTextItem(id, e.text, streaming = false))
        }
        addImageItems(withText, markdownImagePaths(e.text))
    }
    is StreamEvent.ToolUse -> {
        val summary = toolSummary(e.name, e.input, projectDir)
        val pending = if (e.name in EDIT_TOOLS) {
            val path = (e.input.str("file_path") ?: e.input.str("notebook_path"))?.let { relativize(it, projectDir) }
            if (path != null && t.pendingFiles.none { it.path == path }) t.pendingFiles + EditedFile(path, FileStatus.PENDING) else t.pendingFiles
        } else {
            t.pendingFiles
        }
        val done = finishStreaming(t)
        done.copy(
            items = done.items + ToolItem(e.id, e.name, summary, ToolStatus.RUNNING),
            status = "Running ${e.name}${if (summary.isNotEmpty()) ": $summary" else ""}",
            pendingFiles = pending,
        )
    }
    is StreamEvent.ToolResult -> {
        val updated = t.copy(items = t.items.map {
            if (it is ToolItem && it.id == e.toolUseId) {
                it.copy(status = if (e.isError) ToolStatus.FAILED else ToolStatus.DONE, output = e.text.take(MAX_TOOL_OUTPUT))
            } else {
                it
            }
        }, status = "Claude is working…")
        e.images.fold(updated) { acc, img ->
            val (t1, id) = acc.newId("image")
            t1.copy(items = t1.items + ImageItem(id, img))
        }
    }
    is StreamEvent.Result -> {
        val t1 = finishStreaming(t)
        val cost = e.totalCostUsd?.let { total -> t.lastCostUsd?.let { total - it } ?: total }
        val error = when {
            !e.isError -> null
            t.stopRequested -> "Stopped."
            else -> e.text?.takeIf { it.isNotBlank() } ?: e.subtype ?: "The turn failed"
        }
        val (t2, id) = t1.newId("turn")
        t2.copy(
            items = t2.items + TurnEndItem(id, t.turn, t.pendingFiles, filesConfirmed = false, costUsd = cost, error = error),
            busy = false,
            status = null,
            stopRequested = false,
            lastCostUsd = e.totalCostUsd ?: t.lastCostUsd,
            sessionId = e.sessionId ?: t.sessionId,
        )
    }
    is StreamEvent.ControlResponse -> t
}

private fun addImageItems(t: Transcript, paths: List<String>): Transcript = paths.fold(t) { acc, p ->
    val (t1, id) = acc.newId("image")
    t1.copy(items = t1.items + ImageItem(id, image = null, sandboxPath = p))
}

private fun finishStreaming(t: Transcript): Transcript {
    if (t.streamingIds().isEmpty()) return t
    val ids = t.streamingIds().values.toSet()
    return t.copy(items = t.items.map { if (it.id in ids && it is AssistantTextItem) it.copy(streaming = false) else it })
        .withStreaming(emptyMap())
}

private fun reduceTurnFiles(t: Transcript, a: ChatAction.TurnFiles): Transcript {
    val files = a.files
    val items = t.items.map {
        if (it is TurnEndItem && it.turn == a.turn) {
            if (files == null) it else it.copy(files = files, filesConfirmed = true)
        } else {
            it
        }
    }
    return t.copy(items = items, sessionFiles = if (files == null) t.sessionFiles else mergeSessionFiles(t.sessionFiles, files))
}

/**
 * Adds one turn's [turn] changes to the session list: each file keeps its first `before` and takes the latest `after`.
 * Status is the net change: added then modified → added, added then deleted → gone, deleted then added → modified.
 */
fun mergeSessionFiles(session: List<EditedFile>, turn: List<EditedFile>): List<EditedFile> {
    val byPath = LinkedHashMap<String, EditedFile>()
    session.forEach { byPath[it.path] = it }
    for (f in turn) {
        val prev = byPath[f.path]
        if (prev == null) {
            byPath[f.path] = f
            continue
        }
        val status = when {
            prev.status == FileStatus.ADDED && f.status == FileStatus.DELETED -> null
            prev.status == FileStatus.ADDED -> FileStatus.ADDED
            prev.status == FileStatus.DELETED && f.status == FileStatus.ADDED -> FileStatus.MODIFIED
            else -> f.status
        }
        if (status == null) byPath.remove(f.path) else byPath[f.path] = EditedFile(f.path, status, prev.before, f.after)
    }
    return byPath.values.sortedBy { it.path }
}

/** One line describing a tool call, e.g. the command for Bash or the (relative) path for Read/Edit. */
fun toolSummary(name: String, input: JsonObject, projectDir: String?): String {
    fun s(k: String) = input.str(k)
    val raw = when (name) {
        "Bash" -> s("description")?.let { d -> s("command")?.let { "$it  — $d" } ?: d } ?: s("command")
        "Read", "Write", "Edit", "MultiEdit" -> s("file_path")?.let { relativize(it, projectDir) }
        "NotebookEdit" -> s("notebook_path")?.let { relativize(it, projectDir) }
        "Grep", "Glob" -> s("pattern")
        "WebFetch" -> s("url")
        "WebSearch" -> s("query")
        "Task", "Agent" -> s("description")
        else -> input.entrySet().firstOrNull { it.value.isJsonPrimitive }?.value?.asString
    }
    return raw.orEmpty().lineSequence().firstOrNull().orEmpty().let { if (it.length > 160) it.take(159) + "…" else it }
}

/** [path] relative to [projectDir] when it's inside it, else unchanged. */
fun relativize(path: String, projectDir: String?): String {
    val dir = projectDir?.trimEnd('/') ?: return path
    return if (path.startsWith("$dir/")) path.removePrefix("$dir/") else path
}

private const val MAX_TOOL_OUTPUT = 4000
