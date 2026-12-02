package dev.aigw.sandbox.sbx.envfile

typealias YPath = List<String>

/**
 * A mutable YAML tree of an sbx env file. Keys that aren't present are inherited or defaulted by sbx, and keys the
 * plugin doesn't know survive a load/save round trip. [loaded] holds every key path that existed in the file as read.
 */
@Suppress("UNCHECKED_CAST")
class EnvDoc private constructor(val root: LinkedHashMap<String, Any?>, private val loaded: Set<YPath>) {
    fun get(vararg path: String): Any? {
        var cur: Any? = root
        for (key in path) cur = (cur as? Map<*, *>)?.get(key) ?: return null
        return cur
    }

    fun has(vararg path: String): Boolean {
        var cur: Any? = root
        for ((i, key) in path.withIndex()) {
            val map = cur as? Map<*, *> ?: return false
            if (!map.containsKey(key)) return false
            cur = map[key]
            if (i == path.lastIndex) return true
        }
        return false
    }

    /** Sets [value] at [path], creating intermediate maps. A null [value] removes the path. */
    fun set(path: YPath, value: Any?) {
        require(path.isNotEmpty())
        if (value == null) return remove(path)
        var cur = root
        for (key in path.dropLast(1)) {
            val next = cur[key] as? LinkedHashMap<String, Any?> ?: LinkedHashMap<String, Any?>().also { cur[key] = it }
            cur = next
        }
        cur[path.last()] = value
    }

    /** Removes [path], plus any parent maps that become empty. */
    fun remove(path: YPath) {
        require(path.isNotEmpty())
        val maps = ArrayList<LinkedHashMap<String, Any?>>()
        var cur: LinkedHashMap<String, Any?> = root
        maps += cur
        for (key in path.dropLast(1)) {
            cur = cur[key] as? LinkedHashMap<String, Any?> ?: return
            maps += cur
        }
        cur.remove(path.last())
        for (i in maps.lastIndex downTo 1) {
            if (maps[i].isEmpty()) maps[i - 1].remove(path[i - 1]) else break
        }
    }

    /** A value equal to [default] is left out of a new path, but kept where the file already set it. */
    fun setOrOmit(path: YPath, value: Any?, default: Any?) {
        if (value == default && !wasLoaded(path)) remove(path) else set(path, value)
    }

    fun wasLoaded(path: YPath): Boolean = path in loaded

    fun copy(): EnvDoc = EnvDoc(deepCopy(root) as LinkedHashMap<String, Any?>, loaded)

    companion object {
        fun empty(): EnvDoc = EnvDoc(LinkedHashMap(), emptySet())

        fun loaded(root: Map<String, Any?>): EnvDoc {
            val copy = deepCopy(root) as LinkedHashMap<String, Any?>
            val paths = HashSet<YPath>()
            collectPaths(copy, emptyList(), paths)
            return EnvDoc(copy, paths)
        }

        private fun collectPaths(map: Map<*, *>, prefix: YPath, out: MutableSet<YPath>) {
            for ((k, v) in map) {
                val p = prefix + k.toString()
                out += p
                if (v is Map<*, *>) collectPaths(v, p, out)
            }
        }
    }
}

/** Deep copy with maps as [LinkedHashMap] and lists as [MutableList]. */
internal fun deepCopy(value: Any?): Any? = when (value) {
    is Map<*, *> -> LinkedHashMap<String, Any?>().also { m -> value.forEach { (k, v) -> m[k.toString()] = deepCopy(v) } }
    is List<*> -> value.mapTo(ArrayList()) { deepCopy(it) }
    else -> value
}
