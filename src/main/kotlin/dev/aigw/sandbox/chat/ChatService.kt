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
) {
    val canSend: Boolean get() = sandboxStatus == SandboxStatus.RUNNING && !transcript.busy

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
 */
@Service(Service.Level.PROJECT)
class ChatService(private val project: Project, private val cs: CoroutineScope) : Disposable {
    private val log = thisLogger()
    private val _state = MutableStateFlow(ChatState())
    val state: StateFlow<ChatState> = _state.asStateFlow()

    private val lock = Any()
    private var session: AgentSession? = null

    /** Snapshot ops and uploads run one at a time, in order. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val sandboxOps = Dispatchers.IO.limitedParallelism(1)

    /** Labels snapshot refs, so a new conversation never reuses an old one's refs. */
    private var conversationKey = newKey()
    private var lastSnapshot: String? = null
    private val turnBefore = ConcurrentHashMap<Int, String>()
    private val loadingImages = ConcurrentHashMap.newKeySet<String>()
    private val imageDir: Path by lazy { Files.createTempDirectory("aigw-chat-images") }

    /** The message sent to a process that died before it started the turn (e.g. a stale `--resume` id), to resend once. */
    @Volatile
    private var unacked: PreparedMessage? = null

    init {
        val st = AigwProjectSettings.getInstance(project).state
        _state.update { it.copy(model = st.chatModel.orEmpty(), effort = st.chatEffort.orEmpty()) }
        val sandboxes = SandboxService.getInstance(project)
        cs.launch {
            sandboxes.sandboxes.collect { list -> onSandboxes(list) }
        }
    }

    private fun sandboxService() = SandboxService.getInstance(project)

    private fun onSandboxes(list: List<Sandbox>) {
        val name = sandboxService().projectSandboxName()
        val s = list.firstOrNull { it.name == name }
        _state.update { it.copy(sandbox = name, sandboxStatus = s?.status) }
        if (s?.status != SandboxStatus.RUNNING) synchronized(lock) { session?.let { if (!it.alive) session = null } }
    }

    /** Called when the window opens: lists sandboxes, then starts the agent if the sandbox runs (to show its models). */
    fun opened() {
        cs.launch(Dispatchers.IO) {
            sandboxService().refreshAndGet()?.let { onSandboxes(it) }
            if (_state.value.sandboxStatus == SandboxStatus.RUNNING) ensureSession()
        }
    }

    // ---- session ----

    /** Background only. Returns the live session, starting one if needed (resuming the last conversation). */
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
            val resume = st.transcript.sessionId ?: AigwProjectSettings.getInstance(project).state.chatSessionId?.ifBlank { null }
            val launch = ClaudeLaunch(sbx, st.sandbox, dir, st.model.ifEmpty { null }, st.effort.ifEmpty { null }, resume)
            _state.update { it.copy(starting = true) }
            val created = try {
                ClaudeSession(launch, Listener(launch))
            } catch (e: Exception) {
                log.warn("Could not start Claude", e)
                dispatch(ChatAction.Notice("Could not start Claude: ${e.message}", true))
                null
            } finally {
                _state.update { it.copy(starting = false) }
            }
            session = created
            if (created != null && resume != null && st.transcript.items.isEmpty()) {
                dispatch(ChatAction.Notice("Continuing your last conversation. Earlier messages aren't shown; use New Chat to start over.", false))
            }
            if (created != null && lastSnapshot == null) cs.launch(sandboxOps) { snapshots()?.take("$conversationKey-base", null)?.let { lastSnapshot = it.commit } }
            return created
        }
    }

    private inner class Listener(private val launch: ClaudeLaunch) : AgentSession.Listener {
        @Volatile
        private var sawInit = false

        override fun onEvent(event: StreamEvent) {
            val before = _state.value.transcript
            if (event is StreamEvent.Init) {
                sawInit = true
                unacked = null
                if (event.sessionId != AigwProjectSettings.getInstance(project).state.chatSessionId) {
                    AigwProjectSettings.getInstance(project).state.chatSessionId = event.sessionId
                }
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
            val retry = unacked
            if (message != null && !sawInit && launch.resume != null) {
                // Most likely the stored session no longer exists in the sandbox: start fresh.
                AigwProjectSettings.getInstance(project).state.chatSessionId = ""
                _state.update { it.copy(transcript = it.transcript.copy(sessionId = null)) }
                dispatch(ChatAction.Notice("Couldn't continue the last conversation; started a new one.", false))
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
        cs.launch(sandboxOps) {
            val snaps = snapshots()
            val before = turnBefore.remove(turn) ?: lastSnapshot
            val snap = try {
                snaps?.take("$conversationKey-t$turn-after", before)
            } catch (e: Exception) {
                log.info("Snapshot after turn $turn failed", e)
                null
            }
            if (snap != null) lastSnapshot = snap.commit
            dispatch(ChatAction.TurnFiles(turn, snap?.takeIf { before != null }?.changes))
        }
    }

    private fun loadNewImages() {
        val todo = _state.value.transcript.items.filterIsInstance<ImageItem>()
            .filter { it.image == null && it.error == null && it.sandboxPath != null && loadingImages.add(it.id) }
        for (item in todo) {
            cs.launch(Dispatchers.IO) {
                val result = runCatching { loadSandboxImage(item.sandboxPath!!) }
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
        _state.update { it.copy(attachments = emptyList()) }
        cs.launch(sandboxOps) {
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
                snapshots()?.take("$conversationKey-t$turn-before", null)?.let { turnBefore[turn] = it.commit; lastSnapshot = it.commit }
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

    private var uploads = 0

    /** Copies [local] into the sandbox and returns its sandbox path. Runs on [sandboxOps]. */
    private fun upload(local: Path): String {
        val name = _state.value.sandbox
        val target = attachmentTarget(conversationKey, local, ++uploads)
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

    fun newChat() {
        val old = synchronized(lock) { session.also { session = null } }
        unacked = null
        AigwProjectSettings.getInstance(project).state.chatSessionId = ""
        val oldKey = conversationKey
        conversationKey = newKey()
        lastSnapshot = null
        turnBefore.clear()
        _state.update { it.copy(transcript = Transcript(models = it.transcript.models), attachments = emptyList()) }
        cs.launch(sandboxOps) {
            old?.close()
            runCatching { snapshots()?.prune() }.onFailure { log.info("Pruning snapshots of $oldKey failed", it) }
            if (_state.value.sandboxStatus == SandboxStatus.RUNNING) ensureSession()
        }
    }

    fun setModel(value: String) {
        _state.update { it.copy(model = value) }
        AigwProjectSettings.getInstance(project).state.chatModel = value
        cs.launch(Dispatchers.IO) { synchronized(lock) { session }?.takeIf { it.alive }?.let { runCatching { it.setModel(value.ifEmpty { "default" }) } } }
    }

    fun setEffort(value: String) {
        _state.update { it.copy(effort = value) }
        AigwProjectSettings.getInstance(project).state.chatEffort = value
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
        private fun newKey() = UUID.randomUUID().toString().take(8)
    }
}
