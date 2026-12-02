package dev.aigw.sandbox.ui.envsetup

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * Cached "does this project-relative path exist" answers, so EDT code never touches the disk. [exists] returns the
 * cached answer, or null while unknown: it then checks on a pooled thread and runs [onUpdate] on the EDT afterwards.
 */
class PathProbe(private val projectDir: Path) {
    private val known = ConcurrentHashMap<String, Boolean>()
    private val pending: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile
    var onUpdate: () -> Unit = {}

    fun exists(path: String): Boolean? {
        known[path]?.let { return it }
        if (pending.add(path)) {
            val modality = ModalityState.defaultModalityState()
            ApplicationManager.getApplication().executeOnPooledThread {
                known[path] = check(path)
                pending.remove(path)
                ApplicationManager.getApplication().invokeLater({ onUpdate() }, modality)
            }
        }
        return null
    }

    /** Blocking re-check of [paths]. Call off the EDT. */
    fun refresh(paths: Collection<String>) {
        for (p in paths) known[p] = check(p)
    }

    private fun check(path: String): Boolean = try {
        Files.exists(projectDir.resolve(path).normalize())
    } catch (_: Exception) {
        false
    }
}
