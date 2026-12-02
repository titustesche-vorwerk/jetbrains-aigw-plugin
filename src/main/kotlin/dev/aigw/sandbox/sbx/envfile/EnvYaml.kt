package dev.aigw.sandbox.sbx.envfile

import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.YAMLException
import org.yaml.snakeyaml.nodes.NodeId
import org.yaml.snakeyaml.nodes.Tag
import org.yaml.snakeyaml.representer.Represent
import org.yaml.snakeyaml.representer.Representer
import org.yaml.snakeyaml.resolver.Resolver

const val ENV_FILE_HEADER: String =
    "# Created with the AIGW Sandbox plugin. Format: https://docs.docker.com/ai/sandboxes/configuration/environment-files/"

val TOP_LEVEL_ORDER: List<String> = listOf(
    "schemaVersion", "name", "agent", "entrypoint", "cmd", "args", "kits", "workspace", "additionalWorkspaces", "mounts",
    "env", "sandboxOptions", "secrets", "bindings", "registries", "mcp", "ports", "lifecycle",
)

class EnvYamlException(message: String) : Exception(message)

private val PLAIN_REF = Regex("""^\$\{\{ *env\.[A-Za-z0-9_.-]+ *}}$""")

private class EnvRepresenter(options: DumperOptions) : Representer(options) {
    private val resolver = Resolver()

    init {
        val default = representers[String::class.java]!!
        representers[String::class.java] = Represent { data ->
            val s = data as String
            when {
                PLAIN_REF.matches(s) -> representScalar(Tag.STR, s, DumperOptions.ScalarStyle.PLAIN)
                resolver.resolve(NodeId.scalar, s, true) != Tag.STR ->
                    representScalar(Tag.STR, s, DumperOptions.ScalarStyle.DOUBLE_QUOTED)
                else -> default.representData(data)
            }
        }
    }
}

private fun dumperOptions() = DumperOptions().apply {
    defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
    indent = 2
    indicatorIndent = 2
    indentWithIndicator = true
    width = 120
    splitLines = false
}

fun parseEnvYaml(text: String): EnvDoc {
    val loaded = try {
        Yaml(SafeConstructor(LoaderOptions())).load<Any?>(text)
    } catch (e: YAMLException) {
        throw EnvYamlException(e.message ?: "Invalid YAML")
    }
    if (loaded == null) return EnvDoc.loaded(emptyMap())
    if (loaded !is Map<*, *>) throw EnvYamlException("The file must contain a YAML mapping at the top level")
    @Suppress("UNCHECKED_CAST")
    return EnvDoc.loaded(deepCopy(loaded) as Map<String, Any?>)
}

fun dumpEnvYaml(doc: EnvDoc): String {
    val ordered = LinkedHashMap<String, Any?>()
    for (key in TOP_LEVEL_ORDER) if (doc.root.containsKey(key)) ordered[key] = doc.root[key]
    for ((k, v) in doc.root) if (k !in ordered) ordered[k] = v
    val opts = dumperOptions()
    val body = if (ordered.isEmpty()) "" else Yaml(EnvRepresenter(opts), opts).dump(ordered)
    return ENV_FILE_HEADER + "\n" + body
}
