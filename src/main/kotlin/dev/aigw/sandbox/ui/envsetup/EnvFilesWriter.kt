package dev.aigw.sandbox.ui.envsetup

import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import dev.aigw.sandbox.sbx.envfile.EnvSetupState
import dev.aigw.sandbox.sbx.envfile.FileWrite
import dev.aigw.sandbox.sbx.envfile.SetupLoad
import dev.aigw.sandbox.sbx.envfile.Target
import dev.aigw.sandbox.sbx.envfile.buildSetupState
import dev.aigw.sandbox.sbx.envfile.planSave
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

object EnvFilesWriter {
    /**
     * EDT. Writes [writes] (paths relative to [dir]) through the VFS, so open editors reload, creating parent folders.
     * Call [refreshTargets] off the EDT first so the VFS knows about files created outside the IDE.
     */
    @Suppress("UNUSED_PARAMETER")
    fun write(project: Project, dir: Path, writes: List<FileWrite>) {
        if (writes.isEmpty()) return
        WriteAction.run<IOException> {
            for (w in writes) {
                val file = dir.resolve(w.path).normalize()
                val parent = VfsUtil.createDirectories(file.parent.toString())
                val name = file.fileName.toString()
                val vf = parent.findChild(name) ?: parent.createChildData(this, name)
                VfsUtil.saveText(vf, w.text)
            }
        }
    }

    /** Blocking VFS refresh of the files [writes] will touch. Call off the EDT. */
    fun refreshTargets(dir: Path, writes: List<FileWrite>) {
        if (writes.isEmpty()) return
        val files = writes.map { dir.resolve(it.path).normalize() }
        LocalFileSystem.getInstance().refreshNioFiles(files + files.mapNotNull { it.parent }.distinct())
    }
}

sealed interface LoadedSetup {
    data class Ok(val state: EnvSetupState, val probe: PathProbe) : LoadedSetup
    data class Unreadable(val path: String, val error: String, val file: VirtualFile?) : LoadedSetup
}

/**
 * Reads the env files for the setup dialog and pre-checks every path the dialog asks about (kit folders, the bundled
 * kit target), so the dialog rarely waits for the disk. Blocking: call off the EDT.
 */
fun loadEnvSetup(
    dir: Path,
    localPaths: List<String>,
    cloudPaths: List<String>,
    sandboxName: String,
    envArgs: List<String>,
): LoadedSetup {
    val load = buildSetupState(localPaths, cloudPaths, sandboxName, envArgs) { p ->
        dir.resolve(p).normalize().takeIf { Files.isRegularFile(it) }?.let { Files.readString(it) }
    }
    return when (load) {
        is SetupLoad.Unreadable ->
            LoadedSetup.Unreadable(load.path, load.error, LocalFileSystem.getInstance().refreshAndFindFileByNioFile(dir.resolve(load.path).normalize()))
        is SetupLoad.Ok -> {
            val probe = PathProbe(dir)
            probe.refresh(askedPaths(load.state))
            LoadedSetup.Ok(load.state, probe)
        }
    }
}

/** Every path [planSave] checks for either target. */
internal fun askedPaths(state: EnvSetupState): Set<String> {
    val asked = LinkedHashSet<String>()
    val saved = state.target
    try {
        for (t in Target.entries) {
            state.target = t
            planSave(state, emptyMap()) { asked += it; true }
        }
    } finally {
        state.target = saved
    }
    return asked
}
