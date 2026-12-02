package dev.aigw.sandbox.sbx.envfile

import java.nio.file.Paths

data class EnvFileTab(var path: String, val doc: EnvDoc, val existed: Boolean, val diskText: String?)

data class EnvSetupState(
    val local: MutableList<EnvFileTab>,
    val cloud: MutableList<EnvFileTab>,
    var target: Target,
    var sandboxName: String,
    var envArgs: List<String>,
)

sealed interface SetupLoad {
    data class Ok(val state: EnvSetupState) : SetupLoad
    data class Unreadable(val path: String, val error: String) : SetupLoad
}

fun setupPaths(configured: List<String>): List<String> =
    configured.filter { it.isNotBlank() }.ifEmpty { EnvTemplates.DEFAULT_LOCAL_FILES }

fun needsSetup(effectiveFiles: List<String>, exists: (String) -> Boolean): Boolean = effectiveFiles.any { !exists(it) }

/**
 * Loads each configured file (via [read], null when missing). A file that exists but doesn't parse yields
 * [SetupLoad.Unreadable] so the caller never replaces it with a template.
 */
fun buildSetupState(
    localPaths: List<String>,
    cloudPaths: List<String>,
    sandboxName: String,
    envArgs: List<String>,
    read: (String) -> String?,
): SetupLoad {
    fun load(path: String, missing: () -> EnvDoc): Any {
        val text = read(path) ?: return EnvFileTab(path, missing(), existed = false, diskText = null)
        val doc = try { parseEnvYaml(text) } catch (e: EnvYamlException) { return SetupLoad.Unreadable(path, e.message ?: "Invalid YAML") }
        return EnvFileTab(path, doc, existed = true, diskText = text)
    }

    val local = ArrayList<EnvFileTab>()
    for ((i, p) in localPaths.withIndex()) {
        when (val r = load(p) { EnvTemplates.forFile(p, i) }) {
            is SetupLoad.Unreadable -> return r
            is EnvFileTab -> local += r
        }
    }
    fun cloudSeed() = EnvTemplates.cloudFrom(local.map { it.doc }).first
    val cloud = ArrayList<EnvFileTab>()
    val wanted = cloudPaths.filter { it.isNotBlank() }.ifEmpty { listOf(EnvTemplates.DEFAULT_CLOUD_FILE) }
    for (p in wanted) {
        when (val r = load(p) { cloudSeed() }) {
            is SetupLoad.Unreadable -> return r
            is EnvFileTab -> cloud += r
        }
    }
    return SetupLoad.Ok(EnvSetupState(local, cloud, Target.LOCAL, sandboxName, envArgs))
}

data class FileWrite(val path: String, val text: String)

data class SavePlan(
    val writes: List<FileWrite>,
    val overwrites: List<String>,
    val envFiles: List<String>,
    val cloudEnvFiles: List<String>,
    val envArgs: List<String>,
    val sandboxName: String,
    val errors: List<Problem>,
)

/** [rel] (relative to the folder of [filePath]) as a project-relative path. */
internal fun resolveSibling(filePath: String, rel: String): String {
    val dir = filePath.replace('\\', '/').substringBeforeLast('/', "")
    return Paths.get(dir.ifEmpty { "." }).resolve(rel).normalize().toString().replace('\\', '/').removePrefix("./")
}

fun planSave(state: EnvSetupState, argValues: Map<String, String>, pathExists: (String) -> Boolean): SavePlan {
    val tabs = if (state.target == Target.LOCAL) state.local else state.cloud
    val errors = ArrayList<Problem>()
    for ((i, tab) in tabs.withIndex()) {
        errors += validateFile(tab.doc, if (i == 0) FileRole.BASE else FileRole.OVERLAY, state.target) { src ->
            src == UgClaudeKit.SOURCE || pathExists(resolveSibling(tab.path, src))
        }
    }
    val docs = tabs.map { it.doc }
    errors += validateMerged(mergeEnvDocs(docs), state.target)
    if (state.target == Target.LOCAL) {
        for (spec in argSpecs(mergeEnvDocs(docs))) {
            argValueProblem(spec, argValues[spec.name].orEmpty())?.let { errors += Problem(listOf("args", spec.name), it) }
        }
    }

    val writes = ArrayList<FileWrite>()
    val overwrites = ArrayList<String>()
    for (tab in tabs) {
        val text = dumpEnvYaml(tab.doc)
        if (text == tab.diskText) continue
        writes += FileWrite(tab.path, text)
        if (tab.existed) overwrites += tab.path
    }
    if (state.target == Target.LOCAL) {
        for (tab in state.local.drop(1)) {
            val dir = UgClaudeKit.targetDir(tab.path)
            if (UgClaudeKit.referencedBy(tab.doc) && !pathExists(dir)) writes += FileWrite("$dir/ug-claude.yaml", UgClaudeKit.text())
        }
    }
    return SavePlan(
        writes, overwrites,
        envFiles = state.local.map { it.path }.filter { it.isNotBlank() },
        cloudEnvFiles = state.cloud.map { it.path }.filter { it.isNotBlank() },
        envArgs = withEnvArgs(state.envArgs, argValues),
        sandboxName = state.sandboxName,
        errors = errors,
    )
}
