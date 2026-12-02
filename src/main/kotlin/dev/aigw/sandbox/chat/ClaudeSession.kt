package dev.aigw.sandbox.chat

import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.thisLogger
import dev.aigw.sandbox.cli.cliCommandLine
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.Writer
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** A running conversation with an agent. The only implementation today is [ClaudeSession]; ACP could be a second one. */
interface AgentSession {
    val alive: Boolean
    fun send(text: String, images: List<ImageData>)
    fun interrupt()
    fun setModel(model: String)
    fun setEffort(effort: String)
    /** Ends the process. No [Listener.onExit] message is reported for a stop requested here. */
    fun close()

    interface Listener {
        /** Called on the reader thread, in order. */
        fun onEvent(event: StreamEvent)
        fun onModels(models: List<ModelOption>)
        /** The process exited; [message] is set when it wasn't stopped through [close]. */
        fun onExit(message: String?)
    }
}

/**
 * How to start Claude Code in a sandbox. [resume] continues an earlier session (its context stays with Claude);
 * otherwise [sessionId], if set, is the id the new session gets, so it's known before Claude reports it.
 */
data class ClaudeLaunch(
    val sbx: String,
    val sandbox: String,
    val workDir: String,
    val model: String?,
    val effort: String?,
    val resume: String?,
    val systemNote: String = CHAT_SYSTEM_NOTE,
    val sessionId: String? = null,
)

/**
 * `sbx exec -i --no-progress -w <dir> <sandbox> claude -p …` in stream-json mode. Plain `claude` already goes through the
 * gateway in a signed-in sandbox (`ug configure` sets it up), so `ug claude` isn't needed here.
 */
fun claudeArgv(l: ClaudeLaunch): List<String> = buildList {
    addAll(listOf(l.sbx, "exec", "-i", "--no-progress", "-w", l.workDir, l.sandbox))
    addAll(
        listOf(
            "claude", "-p",
            "--input-format", "stream-json",
            "--output-format", "stream-json",
            "--verbose",
            "--include-partial-messages",
            "--permission-mode", "bypassPermissions",
            "--append-system-prompt", l.systemNote,
        ),
    )
    l.model?.takeIf { it.isNotBlank() }?.let { addAll(listOf("--model", it)) }
    l.effort?.takeIf { it.isNotBlank() }?.let { addAll(listOf("--effort", it)) }
    val resume = l.resume?.takeIf { it.isNotBlank() }
    if (resume != null) {
        addAll(listOf("--resume", resume))
    } else {
        l.sessionId?.takeIf { it.isNotBlank() }?.let { addAll(listOf("--session-id", it)) }
    }
}

const val CHAT_SYSTEM_NOTE =
    "The user reads your replies in an IDE chat panel that renders Markdown. To show the user an image or a " +
        "screenshot, save it as a file and put a Markdown image with its absolute path in your reply, e.g. " +
        "![screenshot](/tmp/screenshot.png); the panel loads it from this machine. The files you change are listed " +
        "for the user automatically, so you don't need to list them."

class ClaudeSession(private val launch: ClaudeLaunch, private val listener: AgentSession.Listener) : AgentSession {
    private val log = thisLogger()
    private val process: Process
    private val stdin: Writer
    private val ids = AtomicInteger()
    private val pending = ConcurrentHashMap<String, (StreamEvent.ControlResponse) -> Unit>()
    private val stderrTail = ArrayDeque<String>()

    @Volatile
    private var closing = false // declared before init: the reader thread reads it

    init {
        process = cliCommandLine(claudeArgv(launch), null).createProcess()
        stdin = OutputStreamWriter(process.outputStream, StandardCharsets.UTF_8)
        thread(name = "aigw-chat-stderr", isDaemon = true) {
            BufferedReader(InputStreamReader(process.errorStream, StandardCharsets.UTF_8)).useLines { lines ->
                lines.forEach { line ->
                    synchronized(stderrTail) {
                        stderrTail.addLast(line)
                        while (stderrTail.size > 20) stderrTail.removeFirst()
                    }
                }
            }
        }
        thread(name = "aigw-chat-stdout", isDaemon = true) { readLoop() }
        request("initialize") { r ->
            if (r.success) listener.onModels(parseModels(r.response)) else log.info("initialize failed: ${r.error}")
        }
    }

    override val alive: Boolean get() = process.isAlive && !closing

    private fun readLoop() {
        try {
            BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).useLines { lines ->
                lines.forEach { line ->
                    for (e in parseStreamLine(line)) {
                        if (e is StreamEvent.ControlResponse) pending.remove(e.requestId)?.invoke(e)
                        listener.onEvent(e)
                    }
                }
            }
        } catch (e: Exception) {
            if (!closing) log.warn("Chat stream failed", e)
        }
        val code = try {
            process.waitFor()
        } catch (_: InterruptedException) {
            -1
        }
        if (closing) {
            listener.onExit(null)
        } else {
            val tail = synchronized(stderrTail) { stderrTail.joinToString("\n") }.trim()
            listener.onExit("Claude stopped (exit code $code).${if (tail.isNotEmpty()) "\n$tail" else ""}")
        }
    }

    private fun write(line: String) {
        synchronized(stdin) {
            stdin.write(line)
            stdin.write("\n")
            stdin.flush()
        }
    }

    private fun request(subtype: String, fill: JsonObject.() -> Unit = {}, onResponse: (StreamEvent.ControlResponse) -> Unit = {}) {
        val id = "aigw-${ids.incrementAndGet()}"
        pending[id] = onResponse
        write(controlRequestLine(id, subtype, fill))
    }

    override fun send(text: String, images: List<ImageData>) = write(userMessageLine(text, images))

    override fun interrupt() = request("interrupt")

    override fun setModel(model: String) = request("set_model", { addProperty("model", model) }) { r ->
        if (!r.success) log.info("set_model failed: ${r.error}")
    }

    /** There is no `set_effort` request; `effortLevel` is the settings key behind `--effort`. */
    override fun setEffort(effort: String) = request(
        "apply_flag_settings",
        { add("settings", JsonObject().apply { addProperty("effortLevel", effort) }) },
    ) { r -> if (!r.success) log.info("effort change failed: ${r.error}") }

    override fun close() {
        closing = true
        try {
            synchronized(stdin) { stdin.close() }
        } catch (_: Exception) {
        }
        process.destroy()
    }
}
