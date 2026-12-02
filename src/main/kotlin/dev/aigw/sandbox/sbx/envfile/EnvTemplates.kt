package dev.aigw.sandbox.sbx.envfile

/** First-time content for new env files. Generic defaults only; every other field starts at its documented default. */
object EnvTemplates {
    val DEFAULT_LOCAL_FILES = listOf("sbxenv.yaml", "sandbox_config/sbxenv.ug-claude.yaml")
    const val DEFAULT_CLOUD_FILE = "cloud.sbxenv.yaml"
    const val UG_CLAUDE_OVERLAY_NAME = "sbxenv.ug-claude.yaml"

    private fun newDoc(): EnvDoc = EnvDoc.empty().also { it.set(listOf("schemaVersion"), "1") }

    fun base(): EnvDoc = newDoc().also {
        it.set(listOf("agent"), "claude")
        it.set(listOf("workspace", "path"), ".")
        it.set(listOf("workspace", "clone"), true)
    }

    fun ugClaudeOverlay(): EnvDoc = newDoc().also {
        it.set(listOf("args", "ugWorkspace", "required"), true)
        it.set(listOf("args", "ugWorkspace", "pattern"), "^https://[A-Za-z0-9.-]+(/.*)?\$")
        it.set(listOf("args", "ugWorkspace", "description"), "Databricks workspace URL `ug claude` launches against")
        it.set(listOf("agent"), "claude")
        it.set(listOf("entrypoint"), arrayListOf("ug", "claude", "--workspace", "\${{ env.args.ugWorkspace }}"))
        it.set(listOf("kits"), arrayListOf(UgClaudeKit.SOURCE))
        it.set(listOf("env", "UG_WORKSPACE"), "\${{ env.args.ugWorkspace }}")
        it.set(listOf("ports"), arrayListOf(linkedMapOf<String, Any?>("sandbox" to 8020, "host" to 8020)))
    }

    fun overlay(): EnvDoc = newDoc()

    fun forFile(path: String, index: Int): EnvDoc = when {
        index == 0 -> base()
        path.substringAfterLast('/').substringAfterLast('\\') == UG_CLAUDE_OVERLAY_NAME -> ugClaudeOverlay()
        else -> overlay()
    }

    /**
     * Seeds a cloud env file from the merged local files: local-only fields are dropped (and returned), and
     * `cpus`/`memory` snap to the `small` size unless they already equal one of the documented sizes.
     */
    fun cloudFrom(local: List<EnvDoc>): Pair<EnvDoc, List<YPath>> {
        val merged = mergeEnvDocs(local)
        val dropped = localOnlyPaths(merged)
        val cloud = EnvDoc.empty()
        for ((k, v) in merged.root) cloud.set(listOf(k), deepCopy(v))
        dropped.forEach { cloud.remove(it) }
        val fits = EnvSchema.CLOUD_SIZES.any {
            cloud.get("sandboxOptions", "cpus") == it.cpus && cloud.get("sandboxOptions", "memory") == it.memory
        }
        if (!fits) {
            val small = EnvSchema.CLOUD_SIZES.single { it.name == "small" }
            cloud.set(listOf("sandboxOptions", "cpus"), small.cpus)
            cloud.set(listOf("sandboxOptions", "memory"), small.memory)
        }
        return cloud to dropped
    }
}

/** The bundled generic `ug-claude` mixin kit, written next to the overlay that references it. */
object UgClaudeKit {
    const val SOURCE = "./ug-claude"
    const val RESOURCE = "/kits/ug-claude/ug-claude.yaml"

    fun referencedBy(doc: EnvDoc): Boolean =
        (doc.get("kits") as? List<*>).orEmpty().any { (if (it is Map<*, *>) it["source"] else it) == SOURCE }

    /** `sandbox_config/sbxenv.ug-claude.yaml` -> `sandbox_config/ug-claude`. */
    fun targetDir(overlayPath: String): String {
        val dir = overlayPath.replace('\\', '/').substringBeforeLast('/', "")
        return if (dir.isEmpty()) "ug-claude" else "$dir/ug-claude"
    }

    fun text(): String = UgClaudeKit::class.java.getResource(RESOURCE)!!.readText()
}
