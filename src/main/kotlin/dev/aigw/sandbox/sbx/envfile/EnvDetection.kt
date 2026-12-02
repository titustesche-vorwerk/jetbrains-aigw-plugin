package dev.aigw.sandbox.sbx.envfile

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/** `sbxenv.yaml`, `<x>.sbxenv.yaml` or `sbxenv.<x>.yaml`. */
fun isEnvFileName(name: String): Boolean =
    name == "sbxenv.yaml" || (name.endsWith(".sbxenv.yaml") && name.length > ".sbxenv.yaml".length) ||
        (name.startsWith("sbxenv.") && name.endsWith(".yaml") && name.length > "sbxenv..yaml".length)

fun isCloudEnvFileName(name: String): Boolean = name.startsWith("cloud")

/** `sbxenv.yaml` first, then alphabetical. */
fun orderDetected(paths: List<String>): List<String> =
    paths.sortedWith(compareBy<String> { it != "sbxenv.yaml" }.thenBy { it })

/** Env files in [root] and its direct, non-hidden subdirectories that parse and declare `schemaVersion: "1"`. */
fun detectEnvFiles(root: Path): List<String> {
    fun candidates(dir: Path, prefix: String): List<String> {
        val children = try { Files.list(dir).use { it.toList() } } catch (_: Exception) { return emptyList() }
        return children.filter { it.isRegularFile() && isEnvFileName(it.name) }.filter { file ->
            try { parseEnvYaml(Files.readString(file)).get("schemaVersion") == "1" } catch (_: Exception) { false }
        }.map { prefix + it.name }
    }
    val found = ArrayList(candidates(root, ""))
    val dirs = try { Files.list(root).use { s -> s.filter { it.isDirectory() && !it.name.startsWith(".") }.toList() } } catch (_: Exception) { emptyList() }
    for (d in dirs) found += candidates(d, d.name + "/")
    return orderDetected(found)
}

fun shouldOfferImport(configured: List<String>, dismissed: Boolean, found: List<String>): Boolean =
    !dismissed && configured.none { it.isNotBlank() } && found.isNotEmpty() && found != listOf("sbxenv.yaml")

/** Splits checked files (in order) into (local, cloud) by file name. */
fun splitImport(checkedInOrder: List<String>): Pair<List<String>, List<String>> =
    checkedInOrder.partition { !isCloudEnvFileName(it.substringAfterLast('/')) }
