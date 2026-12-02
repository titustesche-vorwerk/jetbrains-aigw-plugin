package dev.aigw.sandbox.chat

import java.nio.file.Files
import java.nio.file.Path

/** A file the user attached to the next message. [hasLocalChanges]: a project file whose local content differs from git. */
data class Attachment(val path: Path, val hasLocalChanges: Boolean = false) {
    val name: String get() = path.fileName?.toString() ?: path.toString()
    val isImage: Boolean get() = imageMediaType(name) != null
}

/** One entry of the `+` menu. */
sealed interface AttachEntry {
    data class CurrentFile(val path: Path) : AttachEntry
    data class Recent(val path: Path) : AttachEntry
    data object Browse : AttachEntry
}

/**
 * The `+` menu: the open editor file, then up to [limit] recently edited files (IDE edits first, then files Claude changed
 * in this session), without duplicates or files already attached, then "Add file…".
 */
fun attachMenu(
    current: Path?,
    recentlyEdited: List<Path>,
    sessionFiles: List<Path>,
    alreadyAttached: Set<Path>,
    limit: Int = 10,
): List<AttachEntry> = buildList {
    val seen = HashSet(alreadyAttached)
    if (current != null && seen.add(current)) add(AttachEntry.CurrentFile(current))
    (recentlyEdited + sessionFiles).filter { seen.add(it) }.take(limit).forEach { add(AttachEntry.Recent(it)) }
    add(AttachEntry.Browse)
}

fun imageMediaType(fileName: String): String? = when (fileName.substringAfterLast('.', "").lowercase()) {
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    else -> null
}

const val MAX_IMAGE_BYTES = 5L * 1024 * 1024

/** What one message carries once its attachments are resolved. */
data class PreparedMessage(val text: String, val images: List<ImageData>, val labels: List<String>)

/**
 * How [a] reaches Claude:
 * - an image is sent inline (base64), up to [MAX_IMAGE_BYTES];
 * - an unchanged file inside [projectDir] is referenced by its path (the sandbox clone has it);
 * - anything else (outside the project, or with local changes the sandbox doesn't have) is copied by [upload] into the
 *   sandbox and referenced by the copy's path.
 * [upload] returns the sandbox path, or throws.
 */
fun prepareMessage(text: String, attachments: List<Attachment>, projectDir: Path?, upload: (Path) -> String): PreparedMessage {
    val images = mutableListOf<ImageData>()
    val refs = mutableListOf<String>()
    val labels = mutableListOf<String>()
    for (a in attachments) {
        val media = imageMediaType(a.name)
        if (media != null) {
            val size = Files.size(a.path)
            require(size <= MAX_IMAGE_BYTES) { "${a.name} is larger than ${MAX_IMAGE_BYTES / (1024 * 1024)} MB" }
            images += ImageData(media, Files.readAllBytes(a.path))
            labels += a.name
            continue
        }
        val inProject = projectDir != null && a.path.normalize().startsWith(projectDir.normalize())
        if (inProject && !a.hasLocalChanges) {
            val rel = projectDir!!.normalize().relativize(a.path.normalize()).toString()
            refs += "- $rel (project file)"
            labels += rel
        } else {
            val copy = upload(a.path)
            val origin = if (inProject) "local version of ${projectDir!!.normalize().relativize(a.path.normalize())}, with changes not in the sandbox" else "copied from the user's machine"
            refs += "- $copy ($origin)"
            labels += a.name
        }
    }
    val full = if (refs.isEmpty()) text else "$text\n\nAttached files:\n${refs.joinToString("\n")}"
    return PreparedMessage(full.trim(), images, labels)
}

/** Where [file] goes in the sandbox for session [key]. */
fun attachmentTarget(key: String, file: Path, n: Int): String {
    val safe = (file.fileName?.toString() ?: "file").replace(Regex("[^A-Za-z0-9._-]"), "_")
    return "/tmp/aigw-attachments/$key/$n-$safe"
}
