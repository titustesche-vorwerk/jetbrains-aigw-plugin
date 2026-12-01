package dev.aigw.sandbox.sbx.envfile

import dev.aigw.sandbox.auth.normalizeHost

data class ArgSpec(
    val name: String,
    val required: Boolean,
    val default: String?,
    val description: String?,
    val enum: List<String>?,
    val pattern: String?,
)

fun argSpecs(doc: EnvDoc): List<ArgSpec> =
    (doc.get("args") as? Map<*, *>).orEmpty().map { (name, raw) ->
        val m = raw as? Map<*, *> ?: emptyMap<Any?, Any?>()
        ArgSpec(
            name = name.toString(),
            required = m["required"] == true,
            default = m["default"]?.toString(),
            description = m["description"]?.toString(),
            enum = (m["enum"] as? List<*>)?.map { it.toString() },
            pattern = m["pattern"]?.toString(),
        )
    }

/** Args that are `required: true` once [docs] are merged; the user must pass a value for each. */
fun requiredArgs(docs: List<EnvDoc>): List<ArgSpec> = argSpecs(mergeEnvDocs(docs)).filter { it.required }

/** `name=value` lines (as stored in settings) to a map. Splits at the first `=`; blank and `=`-less lines are skipped. */
fun parseEnvArgs(lines: List<String>): LinkedHashMap<String, String> {
    val out = LinkedHashMap<String, String>()
    for (line in lines) {
        val i = line.indexOf('=')
        if (line.isBlank() || i <= 0) continue
        out[line.substring(0, i).trim()] = line.substring(i + 1)
    }
    return out
}

/** Replaces values in place, appends new names, and drops names whose value is blank. */
fun withEnvArgs(lines: List<String>, values: Map<String, String>): List<String> {
    val seen = HashSet<String>()
    val out = ArrayList<String>()
    for (line in lines) {
        val name = line.substringBefore('=', "").trim()
        if (name.isEmpty() || name !in values) { out += line; continue }
        seen += name
        if (values.getValue(name).isNotBlank()) out += "$name=${values.getValue(name)}"
    }
    for ((name, value) in values) if (name !in seen && value.isNotBlank()) out += "$name=$value"
    return out
}

fun argValueProblem(spec: ArgSpec, value: String): String? {
    if (value.isEmpty()) return if (spec.required) "Required" else null
    spec.enum?.let { if (value !in it) return "Pick one of: ${it.joinToString(", ")}" }
    spec.pattern?.let { if (!Regex(it).matches(value)) return "Doesn't match $it" }
    return null
}

fun prefilledArgValue(name: String, sandboxName: String, workspaceHost: String?): String? = when (name) {
    "sandbox" -> sandboxName
    "ugWorkspace" -> workspaceHost?.takeIf { it.isNotBlank() }?.let { normalizeHost(it).trimEnd('/') }
    else -> null
}
