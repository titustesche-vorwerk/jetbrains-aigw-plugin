package dev.aigw.sandbox.sbx.envfile

/** Merges env files in order, following the sbx "Merge rules": scalars override, maps merge, most lists append. */
fun mergeEnvDocs(docs: List<EnvDoc>): EnvDoc {
    var acc = LinkedHashMap<String, Any?>()
    for (doc in docs) acc = mergeMaps(acc, doc.root, emptyList())
    return EnvDoc.loaded(acc)
}

fun validateMerged(merged: EnvDoc, target: Target): List<Problem> {
    val agent = merged.get("agent")
    return if (agent == null || agent.toString().isBlank()) listOf(Problem(listOf("agent"), "Choose an agent")) else emptyList()
}

private fun mergeMaps(base: Map<String, Any?>, over: Map<String, Any?>, path: YPath): LinkedHashMap<String, Any?> {
    val out = LinkedHashMap<String, Any?>(base)
    for ((key, value) in over) {
        if (value == null) continue // null inherits
        val p = path + key
        val old = out[key]
        out[key] = when {
            old is Map<*, *> && value is Map<*, *> -> @Suppress("UNCHECKED_CAST") mergeMaps(old as Map<String, Any?>, value as Map<String, Any?>, p)
            old is List<*> && value is List<*> -> mergeLists(p, old, value)
            else -> deepCopy(value)
        }
    }
    return out
}

private fun mergeLists(path: YPath, old: List<*>, new: List<*>): List<Any?> {
    if (path == listOf("entrypoint") || path == listOf("cmd")) return new.map { deepCopy(it) }
    val keyOf: ((Any?) -> Any?)? = when (path) {
        listOf("ports") -> ::portKey
        listOf("mcp", "servers") -> { e -> (e as? Map<*, *>)?.get("name") }
        listOf("additionalWorkspaces") -> { e ->
            if (e is Map<*, *>) e["target"] ?: e["path"] else e
        }
        listOf("kits") -> { e -> if (e is Map<*, *>) e["source"] else e }
        else -> null
    }
    val out = old.mapTo(ArrayList<Any?>()) { deepCopy(it) }
    for (entry in new) {
        val key = keyOf?.invoke(entry)
        val at = if (key == null) -1 else out.indexOfFirst { keyOf(it) == key }
        when {
            at < 0 -> out += deepCopy(entry)
            path == listOf("kits") -> out[at] = mergeKit(out[at], entry)
            else -> out[at] = deepCopy(entry)
        }
    }
    return out
}

private fun portKey(entry: Any?): Any? {
    val m = entry as? Map<*, *> ?: return null
    val default = if (m["hostIP"]?.toString()?.contains(':') == true) "tcp6" else "tcp4"
    return m["sandbox"] to (m["protocol"]?.toString()?.lowercase() ?: default)
}

/** Same-source kits merge their `args` by key; later values win. */
private fun mergeKit(old: Any?, new: Any?): Any? {
    if (old !is Map<*, *> && new !is Map<*, *>) return old
    fun asMap(e: Any?): Map<String, Any?> = if (e is Map<*, *>) @Suppress("UNCHECKED_CAST") (e as Map<String, Any?>) else mapOf("source" to e)
    return mergeMaps(asMap(old), asMap(new), listOf("kits", "*"))
}
