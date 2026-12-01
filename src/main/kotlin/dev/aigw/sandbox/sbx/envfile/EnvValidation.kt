package dev.aigw.sandbox.sbx.envfile

enum class Target { LOCAL, CLOUD }
enum class FileRole { BASE, OVERLAY }
enum class Severity { ERROR, WARNING }

data class Problem(val path: YPath, val message: String, val severity: Severity = Severity.ERROR)

/** True for an integer within [range] or a `${{ env.args.X }}` reference (sbx substitutes the integer). */
fun isRefOrInt(value: Any?, range: IntRange): Boolean = when (value) {
    is Int -> value in range
    is Long -> value in range.first.toLong()..range.last.toLong()
    is String -> EnvSchema.ARG_REF.matches(value)
    else -> false
}

private fun isRef(value: Any?) = value is String && EnvSchema.ARG_REF.matches(value)

/** Paths set in [doc] that cloud environments don't support. */
fun localOnlyPaths(doc: EnvDoc): List<YPath> {
    val result = ArrayList<YPath>()
    for (key in EnvSchema.LOCAL_ONLY_TOP) if (doc.has(key)) result += listOf(key)
    for (key in EnvSchema.LOCAL_ONLY_SANDBOX_OPTIONS) if (doc.has("sandboxOptions", key)) result += listOf("sandboxOptions", key)
    return result
}

fun validateFile(
    doc: EnvDoc,
    role: FileRole,
    target: Target,
    kitDirExists: (String) -> Boolean = { true },
): List<Problem> {
    val out = ArrayList<Problem>()
    fun err(path: YPath, msg: String) { out += Problem(path, msg) }
    fun warn(path: YPath, msg: String) { out += Problem(path, msg, Severity.WARNING) }

    if (doc.get("schemaVersion") != "1") err(listOf("schemaVersion"), "schemaVersion must be \"1\"")

    if (role == FileRole.BASE) {
        val agent = doc.get("agent")
        if (agent == null || agent.toString().isBlank()) err(listOf("agent"), "Choose an agent")
        if (target == Target.LOCAL) {
            val ws = doc.get("workspace")
            if (ws == null) {
                warn(listOf("workspace"), "No workspace: the sandbox gets no project files")
            } else if (ws !is Map<*, *> || ws["clone"] != true) {
                warn(listOf("workspace", "clone"), "Pull, Push and Diff need clone mode (workspace.clone: true)")
            }
        }
    }

    if (target == Target.CLOUD) for (p in localOnlyPaths(doc)) err(p, "Not supported in cloud environments")

    // args
    (doc.get("args") as? Map<*, *>)?.forEach { (rawName, spec) ->
        val name = rawName.toString()
        val p = listOf("args", name)
        if (!EnvSchema.ARG_NAME.matches(name)) err(p, "Argument names start with a letter or _ and contain letters, digits, _ or -")
        val m = spec as? Map<*, *> ?: emptyMap<Any?, Any?>()
        if (m.containsKey("default") == (m["required"] == true)) err(p, "Set either a default value or required")
        if (m.containsKey("enum") && m.containsKey("pattern")) err(p, "Use allowed values or a pattern, not both")
        fun scan(v: Any?, path: YPath) {
            when (v) {
                is String -> if (EnvSchema.ANY_REF.containsMatchIn(v)) err(path, "References can't be used inside args")
                is Map<*, *> -> v.forEach { (k, x) -> scan(x, path + k.toString()) }
                is List<*> -> v.forEachIndexed { i, x -> scan(x, path + i.toString()) }
            }
        }
        scan(spec, p)
    }

    // ports
    (doc.get("ports") as? List<*>)?.forEachIndexed { i, entry ->
        val p = listOf("ports", i.toString())
        val m = entry as? Map<*, *> ?: return@forEachIndexed
        if (!m.containsKey("sandbox")) err(p + "sandbox", "Sandbox port is required")
        for (f in listOf("sandbox", "host")) {
            if (m.containsKey(f) && !isRefOrInt(m[f], 1..65535)) err(p + f, "Port must be 1-65535")
        }
        val proto = m["protocol"]
        if (m.containsKey("protocol") && !isRef(proto) && proto?.toString()?.lowercase() !in EnvSchema.PROTOCOLS) {
            err(p + "protocol", "Unknown protocol")
        }
    }

    // sandboxOptions
    if (doc.has("sandboxOptions", "cpus") && !isRefOrInt(doc.get("sandboxOptions", "cpus"), 0..Int.MAX_VALUE)) {
        err(listOf("sandboxOptions", "cpus"), "CPUs must be 0 or more")
    }
    doc.get("sandboxOptions", "memory")?.let {
        if (!isRef(it) && !EnvSchema.MEMORY.matches(it.toString())) err(listOf("sandboxOptions", "memory"), "Use a size like 8g or 512m")
    }
    for ((key, allowed) in listOf("pullPolicy" to EnvSchema.PULL_POLICIES, "skills" to EnvSchema.SKILLS)) {
        val v = doc.get("sandboxOptions", key)
        if (doc.has("sandboxOptions", key) && !isRef(v) && v?.toString() !in allowed) err(listOf("sandboxOptions", key), "Unknown value")
    }

    // lifecycle
    (doc.get("lifecycle") as? Map<*, *>)?.forEach { (phase, steps) ->
        (steps as? List<*>)?.forEachIndexed { i, step ->
            val p = listOf("lifecycle", phase.toString(), i.toString())
            val m = step as? Map<*, *> ?: return@forEachIndexed
            if (m["command"]?.toString().isNullOrBlank()) err(p + "command", "Command is required")
            val timeout = m["timeout"]
            if (timeout != null && !EnvSchema.DURATION.matches(timeout.toString())) err(p + "timeout", "Use a duration like 90s or 5m")
        }
    }

    // secrets and registry credentials
    fun checkSecret(p: YPath, spec: Any?) {
        val m = spec as? Map<*, *> ?: return
        val sources = listOf("value", "ref", "command").count { m.containsKey(it) }
        if (sources != 1) err(p, "Set exactly one of value, ref or command")
        if (m.containsKey("value")) warn(p + "value", "A literal value is visible to anyone with read access to the file")
        val snapshot = m["snapshot"] == true
        if (target == Target.CLOUD && (m.containsKey("ref") || m.containsKey("command")) && !snapshot) {
            err(p + "snapshot", "Cloud secrets need snapshot: true")
        }
        if (snapshot && (m.containsKey("refresh") || m.containsKey("noVerify"))) err(p + "snapshot", "A snapshot can't set refresh or noVerify")
    }
    (doc.get("secrets") as? Map<*, *>)?.forEach { (svc, spec) -> checkSecret(listOf("secrets", svc.toString()), spec) }
    (doc.get("registries") as? Map<*, *>)?.forEach { (host, reg) ->
        val m = reg as? Map<*, *> ?: return@forEach
        for (f in listOf("secret", "username")) if (m.containsKey(f)) checkSecret(listOf("registries", host.toString(), f), m[f])
    }

    // mcp
    ((doc.get("mcp", "servers")) as? List<*>)?.forEachIndexed { i, s ->
        val p = listOf("mcp", "servers", i.toString())
        val m = s as? Map<*, *> ?: return@forEachIndexed
        if (m.containsKey("url") == m.containsKey("command")) err(p, "Set exactly one of url or command")
        if (m["name"]?.toString().isNullOrBlank()) err(p + "name", "Name is required")
    }

    // additionalWorkspaces
    (doc.get("additionalWorkspaces") as? List<*>)?.forEachIndexed { i, w ->
        val t = (w as? Map<*, *>)?.get("target")?.toString()
        if (!t.isNullOrEmpty() && !t.startsWith("/")) err(listOf("additionalWorkspaces", i.toString(), "target"), "Target must be an absolute path")
    }

    // kits
    (doc.get("kits") as? List<*>)?.forEachIndexed { i, k ->
        val src = (if (k is Map<*, *>) k["source"] else k)?.toString() ?: return@forEachIndexed
        if ((src.startsWith("./") || src.startsWith("../")) && !kitDirExists(src)) warn(listOf("kits", i.toString()), "Kit folder not found")
    }
    return out
}
