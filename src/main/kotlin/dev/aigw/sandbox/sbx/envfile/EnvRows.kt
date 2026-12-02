package dev.aigw.sandbox.sbx.envfile

/*
 * Typed table rows for the env file blocks. Every row that wraps a YAML entry keeps the whole original entry in
 * `extra`. Writing starts from a copy of `extra`, overwrites the modeled keys and drops a modeled key only when the
 * row's value is blank (or a false boolean the entry never set), so unknown keys and loaded defaults survive.
 */

typealias Extra = MutableMap<String, Any?>

class KeyValueRow(var key: String = "", var value: String = "")
class StringRow(var value: String = "")

enum class ArgMode { DEFAULT, REQUIRED }
enum class ArgConstraint { NONE, ENUM, PATTERN }
enum class SourceKind { VALUE, REF, COMMAND }

class ArgRow(
    var name: String = "", var mode: ArgMode = ArgMode.DEFAULT, var default: String = "", var description: String = "",
    var constraint: ArgConstraint = ArgConstraint.NONE, var enumValues: MutableList<String> = mutableListOf(),
    var pattern: String = "", val extra: Extra = LinkedHashMap(),
)

class KitRow(var source: String = "", var args: MutableList<KeyValueRow> = mutableListOf(), val extra: Extra = LinkedHashMap())

class PortRow(
    var sandbox: String = "", var host: String = "", var protocol: String = "", var hostIP: String = "",
    val extra: Extra = LinkedHashMap(),
)

class AdditionalWorkspaceRow(
    var path: String = "", var target: String = "", var readOnly: Boolean = false, val extra: Extra = LinkedHashMap(),
)

class LifecycleRow(
    var name: String = "", var command: String = "", var workdir: String = "", var timeout: String = "",
    val extra: Extra = LinkedHashMap(),
)

class SecretRow(
    var service: String = "", var kind: SourceKind = SourceKind.REF, var source: String = "", var snapshot: Boolean = false,
    var refresh: String = "", var backend: String = "", var noVerify: Boolean = false, val extra: Extra = LinkedHashMap(),
)

/** [extra] is the kind block (`apiKey:`/`oauth:`); [serviceExtra] is the whole `bindings.<service>` map as loaded. */
class BindingRow(
    var service: String = "", var kind: String = "apiKey", var domains: MutableList<String> = mutableListOf(),
    val extra: Extra = LinkedHashMap(), val serviceExtra: Extra = LinkedHashMap(),
)

class RegistryRow(
    var host: String = "", var secretKind: SourceKind = SourceKind.COMMAND, var secret: String = "",
    var usernameKind: SourceKind? = null, var username: String = "", val extra: Extra = LinkedHashMap(),
)

class McpRow(
    var name: String = "", var isCommand: Boolean = false, var target: String = "",
    var args: MutableList<String> = mutableListOf(), val extra: Extra = LinkedHashMap(),
)

// ---- helpers ----

@Suppress("UNCHECKED_CAST")
private fun asMap(v: Any?): Map<String, Any?>? = (v as? Map<*, *>)?.let { m -> m.entries.associate { it.key.toString() to it.value } }

private fun entries(doc: EnvDoc, path: YPath): List<Map<String, Any?>> =
    (doc.get(*path.toTypedArray()) as? List<*>).orEmpty().mapNotNull { asMap(it) }

@Suppress("UNCHECKED_CAST")
private fun copyOf(m: Map<String, Any?>): Extra = deepCopy(m) as Extra

private fun str(v: Any?): String = v?.toString() ?: ""

private fun Extra.putStr(key: String, v: String) { if (v.isBlank()) remove(key) else put(key, v) }
private fun Extra.putBool(key: String, v: Boolean) { if (v || containsKey(key)) put(key, v) }
private fun Extra.putNumOrRef(key: String, v: String) {
    val t = v.trim()
    when {
        t.isEmpty() -> remove(key)
        t.all { it.isDigit() } && t.toIntOrNull() != null -> put(key, t.toInt())
        else -> put(key, t)
    }
}

private fun store(doc: EnvDoc, path: YPath, value: Any?) {
    if (value == null || (value is Collection<*> && value.isEmpty()) || (value is Map<*, *> && value.isEmpty())) doc.remove(path)
    else doc.set(path, value)
}

private fun strList(v: Any?): MutableList<String> = (v as? List<*>).orEmpty().mapTo(ArrayList()) { it.toString() }

// ---- key/value and string lists ----

fun readMap(doc: EnvDoc, path: YPath): List<KeyValueRow> =
    asMap(doc.get(*path.toTypedArray())).orEmpty().map { (k, v) -> KeyValueRow(k, str(v)) }

fun writeMap(doc: EnvDoc, path: YPath, rows: List<KeyValueRow>) {
    val out = LinkedHashMap<String, Any?>()
    for (r in rows) if (r.key.isNotBlank()) out[r.key] = r.value
    store(doc, path, out)
}

fun readStrings(doc: EnvDoc, path: YPath): List<StringRow> = strList(doc.get(*path.toTypedArray())).map { StringRow(it) }

fun writeStrings(doc: EnvDoc, path: YPath, rows: List<StringRow>) {
    store(doc, path, rows.filter { it.value.isNotBlank() }.mapTo(ArrayList<Any?>()) { it.value })
}

// ---- args ----

fun readArgs(doc: EnvDoc): List<ArgRow> = asMap(doc.get("args")).orEmpty().map { (name, raw) ->
    val m = asMap(raw).orEmpty()
    val enum = m["enum"] as? List<*>
    ArgRow(
        name = name,
        mode = if (m["required"] == true) ArgMode.REQUIRED else ArgMode.DEFAULT,
        default = str(m["default"]), description = str(m["description"]),
        constraint = when { enum != null -> ArgConstraint.ENUM; m["pattern"] != null -> ArgConstraint.PATTERN; else -> ArgConstraint.NONE },
        enumValues = strList(enum), pattern = str(m["pattern"]), extra = copyOf(m),
    )
}

fun writeArgs(doc: EnvDoc, rows: List<ArgRow>) {
    val out = LinkedHashMap<String, Any?>()
    for (r in rows) {
        if (r.name.isBlank()) continue
        val e = copyOf(r.extra)
        if (r.mode == ArgMode.REQUIRED) { e["required"] = true; e.remove("default") }
        else { if (e["required"] == true) e.remove("required"); e["default"] = r.default }
        e.putStr("description", r.description)
        when (r.constraint) {
            ArgConstraint.NONE -> { e.remove("enum"); e.remove("pattern") }
            ArgConstraint.ENUM -> { e["enum"] = r.enumValues.filter { it.isNotBlank() }.toMutableList<Any?>(); e.remove("pattern") }
            ArgConstraint.PATTERN -> { e.putStr("pattern", r.pattern); e.remove("enum") }
        }
        out[r.name] = e
    }
    store(doc, listOf("args"), out)
}

// ---- kits ----

fun readKits(doc: EnvDoc): List<KitRow> = (doc.get("kits") as? List<*>).orEmpty().map { e ->
    val m = asMap(e)
    if (m == null) KitRow(source = str(e))
    else KitRow(str(m["source"]), asMap(m["args"]).orEmpty().map { (k, v) -> KeyValueRow(k, str(v)) }.toMutableList(), copyOf(m))
}

fun writeKits(doc: EnvDoc, rows: List<KitRow>) {
    val out = ArrayList<Any?>()
    for (r in rows) {
        if (r.source.isBlank()) continue
        val args = r.args.filter { it.key.isNotBlank() }
        val e = copyOf(r.extra)
        e.remove("source"); e.remove("args")
        if (args.isEmpty() && e.isEmpty()) { out += r.source; continue }
        val result = LinkedHashMap<String, Any?>()
        result["source"] = r.source
        if (args.isNotEmpty()) result["args"] = args.associateTo(LinkedHashMap<String, Any?>()) { it.key to it.value }
        result.putAll(e)
        out += result
    }
    store(doc, listOf("kits"), out)
}

// ---- ports ----

fun readPorts(doc: EnvDoc): List<PortRow> = entries(doc, listOf("ports")).map { m ->
    PortRow(str(m["sandbox"]), str(m["host"]), str(m["protocol"]), str(m["hostIP"]), copyOf(m))
}

fun writePorts(doc: EnvDoc, rows: List<PortRow>) {
    store(doc, listOf("ports"), rows.mapTo(ArrayList<Any?>()) {
        copyOf(it.extra).apply {
            putNumOrRef("sandbox", it.sandbox); putNumOrRef("host", it.host)
            putStr("protocol", it.protocol); putStr("hostIP", it.hostIP)
        }
    })
}

// ---- additionalWorkspaces ----

fun readAdditionalWorkspaces(doc: EnvDoc): List<AdditionalWorkspaceRow> = entries(doc, listOf("additionalWorkspaces")).map { m ->
    AdditionalWorkspaceRow(str(m["path"]), str(m["target"]), m["readOnly"] == true, copyOf(m))
}

fun writeAdditionalWorkspaces(doc: EnvDoc, rows: List<AdditionalWorkspaceRow>) {
    store(doc, listOf("additionalWorkspaces"), rows.filter { it.path.isNotBlank() }.mapTo(ArrayList<Any?>()) {
        copyOf(it.extra).apply { put("path", it.path); putStr("target", it.target); putBool("readOnly", it.readOnly) }
    })
}

// ---- lifecycle ----

fun readLifecycle(doc: EnvDoc, phase: String): List<LifecycleRow> = entries(doc, listOf("lifecycle", phase)).map { m ->
    LifecycleRow(str(m["name"]), str(m["command"]), str(m["workdir"]), str(m["timeout"]), copyOf(m))
}

fun writeLifecycle(doc: EnvDoc, phase: String, rows: List<LifecycleRow>) {
    store(doc, listOf("lifecycle", phase), rows.filter { it.command.isNotBlank() }.mapTo(ArrayList<Any?>()) {
        copyOf(it.extra).apply {
            putStr("name", it.name); put("command", it.command); putStr("workdir", it.workdir); putStr("timeout", it.timeout)
        }
    })
}

// ---- secret sources ----

private val SOURCE_KEYS = listOf("value", "ref", "command")
private fun kindKey(k: SourceKind) = k.name.lowercase()

private fun sourceOf(m: Map<String, Any?>): Pair<SourceKind, String> {
    val kind = SourceKind.entries.firstOrNull { m.containsKey(kindKey(it)) } ?: SourceKind.REF
    return kind to str(m[kindKey(kind)])
}

private fun Extra.putSource(kind: SourceKind, text: String) {
    SOURCE_KEYS.filter { it != kindKey(kind) }.forEach { remove(it) }
    put(kindKey(kind), text)
}

fun readSecrets(doc: EnvDoc): List<SecretRow> = asMap(doc.get("secrets")).orEmpty().map { (service, raw) ->
    val m = asMap(raw).orEmpty()
    val (kind, src) = sourceOf(m)
    SecretRow(service, kind, src, m["snapshot"] == true, str(m["refresh"]), str(m["backend"]), m["noVerify"] == true, copyOf(m))
}

fun writeSecrets(doc: EnvDoc, rows: List<SecretRow>) {
    val out = LinkedHashMap<String, Any?>()
    for (r in rows) {
        if (r.service.isBlank()) continue
        out[r.service] = copyOf(r.extra).apply {
            putSource(r.kind, r.source); putBool("snapshot", r.snapshot); putStr("refresh", r.refresh)
            putStr("backend", r.backend); putBool("noVerify", r.noVerify)
        }
    }
    store(doc, listOf("secrets"), out)
}

// ---- bindings ----

fun readBindings(doc: EnvDoc): List<BindingRow> = asMap(doc.get("bindings")).orEmpty().flatMap { (service, raw) ->
    val svc = asMap(raw).orEmpty()
    val rows = svc.mapNotNull { (kind, block) ->
        val m = asMap(block) ?: return@mapNotNull null
        BindingRow(service, kind, strList(m["domains"]), copyOf(m), copyOf(svc))
    }
    // A service without kind blocks still keeps its other keys (written back from serviceExtra).
    rows.ifEmpty { if (svc.isEmpty()) emptyList() else listOf(BindingRow(service, "", extra = LinkedHashMap(), serviceExtra = copyOf(svc))) }
}

/**
 * Writes one entry per service, starting from the service map a row of it was loaded from, so keys that aren't
 * kind blocks keep their place; kind blocks no row writes anymore are dropped. Rows with a blank kind add no block.
 */
fun writeBindings(doc: EnvDoc, rows: List<BindingRow>) {
    val out = LinkedHashMap<String, Any?>()
    val byService = rows.filter { it.service.isNotBlank() }.groupBy { it.service }
    for ((service, svcRows) in byService) {
        val kinds = svcRows.map { it.kind }.filter { it.isNotBlank() }.toSet()
        val svc = copyOf(svcRows.firstOrNull { it.serviceExtra.isNotEmpty() }?.serviceExtra ?: emptyMap())
        svc.entries.removeIf { (k, v) -> v is Map<*, *> && k !in kinds }
        for (r in svcRows) {
            if (r.kind.isBlank()) continue
            svc[r.kind] = copyOf(r.extra).apply { put("domains", r.domains.filter { it.isNotBlank() }.toMutableList<Any?>()) }
        }
        if (svc.isNotEmpty()) out[service] = svc
    }
    store(doc, listOf("bindings"), out)
}

// ---- registries ----

fun readRegistries(doc: EnvDoc): List<RegistryRow> = asMap(doc.get("registries")).orEmpty().map { (host, raw) ->
    val m = asMap(raw).orEmpty()
    val (sk, s) = sourceOf(asMap(m["secret"]).orEmpty())
    val u = asMap(m["username"])
    val (uk, un) = if (u != null) sourceOf(u).let { it.first to it.second } else (null to "")
    RegistryRow(host, sk, s, uk, un, copyOf(m))
}

fun writeRegistries(doc: EnvDoc, rows: List<RegistryRow>) {
    val out = LinkedHashMap<String, Any?>()
    for (r in rows) {
        if (r.host.isBlank()) continue
        out[r.host] = copyOf(r.extra).apply {
            put("secret", (asMap(get("secret"))?.let(::copyOf) ?: LinkedHashMap()).apply { putSource(r.secretKind, r.secret) })
            val uk = r.usernameKind
            if (uk == null || r.username.isBlank()) remove("username")
            else put("username", (asMap(get("username"))?.let(::copyOf) ?: LinkedHashMap()).apply { putSource(uk, r.username) })
        }
    }
    store(doc, listOf("registries"), out)
}

// ---- mcp ----

fun readMcp(doc: EnvDoc): List<McpRow> = entries(doc, listOf("mcp", "servers")).map { m ->
    val isCmd = m.containsKey("command") || !m.containsKey("url")
    McpRow(str(m["name"]), isCmd, str(if (isCmd) m["command"] else m["url"]), strList(m["args"]), copyOf(m))
}

fun writeMcp(doc: EnvDoc, rows: List<McpRow>) {
    store(doc, listOf("mcp", "servers"), rows.filter { it.name.isNotBlank() }.mapTo(ArrayList<Any?>()) {
        copyOf(it.extra).apply {
            put("name", it.name)
            remove(if (it.isCommand) "url" else "command")
            putStr(if (it.isCommand) "command" else "url", it.target)
            val args = it.args.filter { a -> a.isNotBlank() }
            if (it.isCommand && args.isNotEmpty()) put("args", args.toMutableList<Any?>()) else remove("args")
        }
    })
}
