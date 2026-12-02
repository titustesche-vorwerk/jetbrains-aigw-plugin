package dev.aigw.sandbox.chat

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import dev.aigw.sandbox.sbx.Sandbox
import dev.aigw.sandbox.sbx.SandboxStatus
import dev.aigw.sandbox.settings.AigwAppSettings
import dev.aigw.sandbox.settings.AigwProjectSettings
import dev.aigw.sandbox.ui.SandboxService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** What the chat window renders. */
data class ChatState(
    val transcript: Transcript = Transcript(),
    val attachments: List<Attachment> = emptyList(),
    /** Picked model (`set_model` value); empty = Claude's default. */
    val model: String = "",
    /** Picked effort; empty = Claude's default. */
    val effort: String = "",
    val sandbox: String = "",
    /** The project sandbox as last listed, or null if it doesn't exist. */
    val sandboxStatus: SandboxStatus? = null,
    val starting: Boolean = false,
    /** Session id of the open conversation (also for a new one, before Claude has saved anything). */
    val conversationId: String = "",
    /** An earlier conversation is being read from the sandbox. */
    val loading: Boolean = false,
    /** Earlier conversations in the sandbox, newest first, as last listed. */
    val conversations: List<ConversationInfo> = emptyList(),
) {
    val canSend: Boolean get() = sandboxStatus == SandboxStatus.RUNNING && !transcript.busy && !loading

    /** Label of the model/effort picker, e.g. "Claude Opus 5.5 · high". */
    val pickerLabel: String
        get() {
            val name = transcript.models.firstOrNull { it.value == model }?.displayName
                ?: model.ifEmpty { null }
                ?: transcript.model?.let { m -> transcript.models.firstOrNull { it.value == m }?.displayName ?: m.substringAfterLast('.') }
                ?: "Default model"
            return if (effort.isEmpty()) name else "$name · $effort"
        }
}

/**
 * The chat with Claude in the project sandbox: one [AgentSession] at a time, plus a snapshot of the sandbox's working
 * tree before and after each turn, from which the edited files under each turn and in the sidebar come.
 *
 * Earlier conversations are Claude's own session logs in the sandbox (see `ChatHistory.kt`); opening one replays its
 * log and resumes the session. Snapshots are kept per conversation, so its diffs come back too.
 */
@Service(Service.Level.PROJECT)
class ChatService(private val project: Project, private val cs: CoroutineScope) : Disposable {
    private val log = thisLogger()
    private val _state = MutableStateFlow(ChatState())
    val state: StateFlow<ChatState> = _state.asStateFlow()

    private val lock = Any()
    private var session: AgentSession? = null

    /** Snapshot ops, uploads and conversation loads run one at a time, in order. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val sandboxOps = Dispatchers.IO.limitedParallelism(1)

    /** Session id of the open conversation; also labels its snapshot refs and attachment copies. */
    @Volatile
    private var conversationId: String = newId()

    /** Claude has a log for [conversationId], so the next process resumes it rather than starting it. */
    @Volatile
    private var resumable = false

    /** A conversation to read from the sandbox once it runs (the one open before an IDE restart, or one picked). */
    @Volatile
    private var pendingRestore: String? = null

    @Volatile
    private var lastSnapshot: String? = null
    private val turnBefore = ConcurrentHashMap<Int, String>()
    private val loadingImages = ConcurrentHashMap.newKeySet<String>()
    private val imageDir: Path by lazy { Files.createTempDirectory("aigw-chat-images") }

    /** The message sent to a process that died before it started the turn (e.g. a stale `--resume` id), to resend once. */
    @Volatile
    private var unacked: PreparedMessage? = null

    /** Attachment copies made in this conversation (numbers their file names). */
    private var uploads = 0

    init {
        val st = AigwProjectSettings.getInstance(project).state
        st.chatSessionId?.takeIf(::isSessionId)?.let {
            conversationId = it
            resumable = true
            pendingRestore = it
        }
        _state.update {
            it.copy(model = st.chatModel.orEmpty(), effort = st.chatEffort.orEmpty(), conversationId = conversationId)
        }
        val sandboxes = SandboxService.getInstance(project)
        cs.launch {
            sandboxes.sandboxes.collect { list -> onSandboxes(list) }
        }
    }

    private fun sandboxService() = SandboxService.getInstance(project)

    private fun settings() = AigwProjectSettings.getInstance(project).state

    private fun onSandboxes(list: List<Sandbox>) {
        val name = sandboxService().projectSandboxName()
        val s = list.firstOrNull { it.name == name }
        _state.update { it.copy(sandbox = name, sandboxStatus = s?.status) }
        if (s?.status != SandboxStatus.RUNNING) synchronized(lock) { session?.let { if (!it.alive) session = null } }
        if (s?.status == SandboxStatus.RUNNING && pendingRestore != null) cs.launch(sandboxOps) { restorePending() }
    }

    /** Called when the window opens: lists sandboxes, then (if the sandbox runs) loads the open conversation and starts the agent. */
    fun opened() {
        cs.launch(Dispatchers.IO) {
            sandboxService().refreshAndGet()?.let { onSandboxes(it) }
            if (_state.value.sandboxStatus == SandboxStatus.RUNNING) {
                cs.launch(sandboxOps) {
                    restorePending()
                    ensureSession()
                    refreshConversations()
                }
            }
        }
    }

    // ---- conversations ----

    /** Lists the earlier conversations in the sandbox (and keeps them in [ChatState.conversations]). Background only. */
    fun refreshConversations(): List<ConversationInfo> {
        val dir = project.basePath ?: return emptyList()
        val st = _state.value
        if (st.sandboxStatus != SandboxStatus.RUNNING) return st.conversations
        val r = sandboxService().sbx().exec(st.sandbox, listOf("sh", "-c", LIST_CONVERSATIONS_SCRIPT, "aigw-list", claudeProjectDirName(dir)))
        if (!r.ok) {
            log.info("Listing conversations failed: ${r.stderr.ifBlank { r.stdout }}")
            return st.conversations
        }
        val list = parseConversationList(r.stdout)
        _state.update { it.copy(conversations = list) }
        return list
    }

    /** Opens an earlier conversation: shows its messages and continues it with the next message. */
    fun openConversation(id: String) {
        if (!isSessionId(id) || id == conversationId) return
        val old = switchTo(id, resumable = true)
        settings().chatSessionId = id
        pendingRestore = id
        _state.update { it.copy(loading = it.sandboxStatus == SandboxStatus.RUNNING) }
        cs.launch(sandboxOps) {
            old?.close()
            restorePending()
            if (conversationId == id && _state.value.sandboxStatus == SandboxStatus.RUNNING) ensureSession()
        }
    }

    fun newChat() {
        val old = switchTo(newId(), resumable = false)
        settings().chatSessionId = ""
        cs.launch(sandboxOps) {
            old?.close()
            runCatching { snapshots()?.prune() }.onFailure { log.info("Pruning old snapshots failed", it) }
            if (_state.value.sandboxStatus == SandboxStatus.RUNNING) {
                ensureSession()
                refreshConversations()
            }
        }
    }

    /** Makes [id] the open conversation with an empty transcript. Returns the old session, for the caller to close. */
    private fun switchTo(id: String, resumable: Boolean): AgentSession? {
        val old = synchronized(lock) { session.also { session = null } }
        unacked = null
        pendingRestore = null
        conversationId = id
        this.resumable = resumable
        lastSnapshot = null
        turnBefore.clear()
        loadingImages.clear()
        uploads = 0
        _state.update {
            it.copy(transcript = Transcript(models = it.transcript.models), attachments = emptyList(), conversationId = id, loading = false)
        }
        return old
    }

    /** Runs on [sandboxOps]. Reads [pendingRestore]'s log and snapshots from the sandbox and shows them. */
    private fun restorePending() {
        val id = pendingRestore ?: return
        if (id != conversationId) {
            pendingRestore = null
            return
        }
        val dir = project.basePath ?: return
        val st = _state.value
        if (st.sandboxStatus != SandboxStatus.RUNNING) return
        pendingRestore = null
        _state.update { it.copy(loading = true) }
        try {
            val r = sandboxService().sbx().exec(
                st.sandbox, listOf("sh", "-c", READ_CONVERSATION_SCRIPT, "aigw-read", claudeProjectDirName(dir), id), timeoutMs = 120_000,
            )
            if (id != conversationId) return
            if (!r.ok) {
                if (r.exitCode == 3) {
                    // The sandbox doesn't have it (anymore), so it can't be resumed either.
                    switchTo(newId(), resumable = false)
                    settings().chatSessionId = ""
                    dispatch(ChatAction.Notice("That conversation isn't in the sandbox anymore; this is a new one.", false))
                } else {
                    dispatch(ChatAction.Notice("Couldn't load the conversation: ${r.stderr.ifBlank { r.stdout }.trim()}", true))
                }
                return
            }
            var t = replayConversation(r.stdout.lineSequence(), id, dir)
            val snaps = snapshots()
            val refs = runCatching { snaps?.refs(id) }.getOrNull().orEmpty()
            val turns = pairTurnSnapshots(refs)
            val diffs = runCatching { snaps?.turnDiffs(turns) }.getOrNull().orEmpty()
            for ((turn, files) in diffs) t = reduce(t, ChatAction.TurnFiles(turn, files))
            if (id != conversationId) return
            lastSnapshot = turns.lastOrNull()?.after ?: refs["base"]
            _state.update { it.copy(transcript = t.copy(models = it.transcript.models)) }
            loadNewImages()
        } catch (e: Exception) {
            log.warn("Loading conversation $id failed", e)
            dispatch(ChatAction.Notice("Couldn't load the conversation: ${e.message}", true))
        } finally {
            if (id == conversationId) _state.update { it.copy(loading = false) }
        }
    }

    // ---- session ----

    /** Background only. Returns the live session, starting one if needed (resuming the open conversation if Claude has it). */
    private fun ensureSession(): AgentSession? {
        synchronized(lock) {
            session?.takeIf { it.alive }?.let { return it }
            val st = _state.value
            if (st.sandboxStatus != SandboxStatus.RUNNING) return null
            val dir = project.basePath ?: return null
            val sbx = try {
                AigwAppSettings.getInstance().toolPaths().require("sbx").toString()
            } catch (e: Exception) {
                dispatch(ChatAction.Notice(e.message ?: "sbx not found", true))
                return null
            }
            val id = conversationId
            val launch = ClaudeLaunch(
                sbx, st.sandbox, dir, st.model.ifEmpty { null }, st.effort.ifEmpty { null },
                resume = id.takeIf { resumable }, sessionId = id,
            )
            _state.update { it.copy(starting = true) }
            val created = try {
                ClaudeSession(launch, Listener(launch, id))
            } catch (e: Exception) {
                log.warn("Could not start Claude", e)
                dispatch(ChatAction.Notice("Could not start Claude: ${e.message}", true))
                null
            } finally {
                _state.update { it.copy(starting = false) }
            }
            session = created
            if (created != null && lastSnapshot == null) {
                cs.launch(sandboxOps) {
                    if (conversationId == id && lastSnapshot == null) snapshots()?.take("$id/base", null)?.let { lastSnapshot = it.commit }
                }
            }
            return created
        }
    }

    /** Events of a session started for conversation [conversation]; dropped once another conversation is open. */
    private inner class Listener(private val launch: ClaudeLaunch, @field:Volatile private var conversation: String) : AgentSession.Listener {
        @Volatile
        private var sawInit = false

        private val current get() = conversationId == conversation

        override fun onEvent(event: StreamEvent) {
            if (!current) return
            val before = _state.value.transcript
            if (event is StreamEvent.Init) {
                sawInit = true
                unacked = null
                resumable = true
                if (event.sessionId != conversationId) {
                    log.info("Claude reported session ${event.sessionId}, expected $conversationId")
                    conversationId = event.sessionId
                    conversation = event.sessionId
                    _state.update { it.copy(conversationId = event.sessionId) }
                }
                if (event.sessionId != settings().chatSessionId) settings().chatSessionId = event.sessionId
                if (!before.busy) lastSnapshot?.let { turnBefore[before.turn + 1] = it } // a turn Claude started itself
            }
            dispatch(ChatAction.Stream(event, project.basePath))
            when (event) {
                is StreamEvent.Result -> afterTurn(before.turn)
                is StreamEvent.AssistantText -> loadNewImages()
                else -> Unit
            }
        }

        override fun onModels(models: List<ModelOption>) = dispatch(ChatAction.Models(models))

        override fun onExit(message: String?) {
            synchronized(lock) { if (session?.alive != true) session = null }
            if (!current) return
            val retry = unacked
            if (message != null && !sawInit && launch.resume != null) {
                // Most likely the session no longer exists in the sandbox: start a new one (the messages stay on screen).
                conversationId = newId()
                resumable = false
                lastSnapshot = null
                settings().chatSessionId = ""
                _state.update { it.copy(conversationId = conversationId, transcript = it.transcript.copy(sessionId = null)) }
                dispatch(ChatAction.Notice("Couldn't continue this conversation; Claude started a new one.", false))
                if (retry != null) {
                    cs.launch(Dispatchers.IO) { ensureSession()?.let { s -> unacked = retry; s.send(retry.text, retry.images) } }
                    return
                }
                dispatch(ChatAction.ProcessEnded(null))
                return
            }
            dispatch(ChatAction.ProcessEnded(message))
        }
    }

    private fun dispatch(a: ChatAction) = _state.update { it.copy(transcript = reduce(it.transcript, a)) }

    private fun snapshots(): SandboxSnapshots? {
        val dir = project.basePath ?: return null
        val name = _state.value.sandbox.ifEmpty { return null }
        return SandboxSnapshots(sandboxService().sbx(), name, dir)
    }

    private fun afterTurn(turn: Int) {
        val id = conversationId
        cs.launch(sandboxOps) {
            if (id != conversationId) return@launch
            val snaps = snapshots()
            val before = turnBefore.remove(turn) ?: lastSnapshot
            val snap = try {
                snaps?.take("$id/t$turn-after", before)
            } catch (e: Exception) {
                log.info("Snapshot after turn $turn failed", e)
                null
            }
            if (id != conversationId) return@launch
            if (snap != null) lastSnapshot = snap.commit
            dispatch(ChatAction.TurnFiles(turn, snap?.takeIf { before != null }?.changes))
        }
    }

    private fun loadNewImages() {
        val id = conversationId
        val todo = _state.value.transcript.items.filterIsInstance<ImageItem>()
            .filter { it.image == null && it.error == null && it.sandboxPath != null && loadingImages.add(it.id) }
        for (item in todo) {
            cs.launch(Dispatchers.IO) {
                val result = runCatching { loadSandboxImage(item.sandboxPath!!) }
                if (id != conversationId) return@launch
                dispatch(ChatAction.ImageLoaded(item.id, result.getOrNull(), result.exceptionOrNull()?.let { it.message ?: it.toString() }))
            }
        }
    }

    private fun loadSandboxImage(path: String): ImageData {
        val media = imageMediaType(path) ?: error("Not an image: $path")
        val local = imageDir.resolve("${UUID.randomUUID()}-${path.substringAfterLast('/')}")
        val r = sandboxService().sbx().copyOut(_state.value.sandbox, path, local)
        if (!r.ok) error(r.stderr.ifBlank { r.stdout }.trim().ifEmpty { "Could not copy $path from the sandbox" })
        require(Files.size(local) <= 10L * 1024 * 1024) { "$path is larger than 10 MB" }
        return ImageData(media, Files.readAllBytes(local))
    }

    // ---- user actions (any thread) ----

    fun send(text: String) {
        val st = _state.value
        if (!st.canSend || (text.isBlank() && st.attachments.isEmpty())) return
        val attachments = st.attachments
        val id = conversationId
        _state.update { it.copy(attachments = emptyList()) }
        cs.launch(sandboxOps) {
            if (id != conversationId) return@launch
            val prepared = try {
                prepareMessage(text.trim(), attachments, project.basePath?.let { Path.of(it) }, ::upload)
            } catch (e: Exception) {
                dispatch(ChatAction.Notice("Could not attach files: ${e.message}", true))
                _state.update { it.copy(attachments = attachments) }
                return@launch
            }
            dispatch(ChatAction.UserSent(text.trim(), prepared.labels, prepared.images))
            val turn = _state.value.transcript.turn
            val s = ensureSession()
            if (s == null) {
                dispatch(ChatAction.ProcessEnded("Claude isn't running. Is the sandbox running and signed in?"))
                return@launch
            }
            try {
                snapshots()?.take("$id/t$turn-before", null)?.let { turnBefore[turn] = it.commit; lastSnapshot = it.commit }
            } catch (e: Exception) {
                log.info("Snapshot before turn $turn failed", e)
            }
            unacked = prepared
            try {
                s.send(prepared.text, prepared.images)
            } catch (e: Exception) {
                dispatch(ChatAction.ProcessEnded("Could not send to Claude: ${e.message}"))
            }
        }
    }

    /** Copies [local] into the sandbox and returns its sandbox path. Runs on [sandboxOps]. */
    private fun upload(local: Path): String {
        val name = _state.value.sandbox
        val target = attachmentTarget(conversationId, local, ++uploads)
        val sbx = sandboxService().sbx()
        sbx.exec(name, listOf("mkdir", "-p", target.substringBeforeLast('/')))
        val r = sbx.copyIn(name, local, target)
        if (!r.ok) error(r.stderr.ifBlank { r.stdout }.trim().ifEmpty { "sbx cp failed" })
        return target
    }

    fun interrupt() {
        dispatch(ChatAction.StopRequested)
        cs.launch(Dispatchers.IO) {
            val s = synchronized(lock) { session }
            if (s?.alive == true) runCatching { s.interrupt() } else dispatch(ChatAction.ProcessEnded(null))
        }
    }

    fun setModel(value: String) {
        _state.update { it.copy(model = value) }
        settings().chatModel = value
        cs.launch(Dispatchers.IO) { synchronized(lock) { session }?.takeIf { it.alive }?.let { runCatching { it.setModel(value.ifEmpty { "default" }) } } }
    }

    fun setEffort(value: String) {
        _state.update { it.copy(effort = value) }
        settings().chatEffort = value
        if (value.isEmpty()) return // takes effect with the next session; there's no "unset" request
        cs.launch(Dispatchers.IO) { synchronized(lock) { session }?.takeIf { it.alive }?.let { runCatching { it.setEffort(value) } } }
    }

    fun addAttachment(a: Attachment) = _state.update { st ->
        if (st.attachments.any { it.path == a.path }) st else st.copy(attachments = st.attachments + a)
    }

    fun removeAttachment(path: Path) = _state.update { st -> st.copy(attachments = st.attachments.filterNot { it.path == path }) }

    /** Sandbox file contents for a diff: [path] at [commit], null if missing. Background only. */
    fun readSnapshot(commit: String, path: String): String? = snapshots()?.read(commit, path)

    override fun dispose() {
        synchronized(lock) { session?.close(); session = null }
    }

    companion object {
        fun getInstance(project: Project): ChatService = project.service()
        private fun newId() = UUID.randomUUID().toString()
    }
}
