package dev.aigw.sandbox.chat.ui

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.ex.IdeDocumentHistory
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.awt.RelativePoint
import dev.aigw.sandbox.chat.AttachEntry
import dev.aigw.sandbox.chat.Attachment
import dev.aigw.sandbox.chat.ChatService
import dev.aigw.sandbox.chat.EditedFile
import dev.aigw.sandbox.chat.FileStatus
import dev.aigw.sandbox.chat.ImageData
import dev.aigw.sandbox.chat.ago
import dev.aigw.sandbox.chat.attachMenu
import dev.aigw.sandbox.ui.AigwNotifications
import java.awt.MouseInfo
import java.nio.file.Files
import java.nio.file.Path

/** Swing/IDE parts of the chat: popups, diffs, opening files. Call on the EDT. */
internal class ChatIdeActions(private val project: Project, private val service: ChatService) {
    private val projectDir: Path? get() = project.basePath?.let { Path.of(it) }

    /** Popups open at the mouse pointer (the Compose button that opened them has no Swing component). */
    private fun pointer(): RelativePoint? = MouseInfo.getPointerInfo()?.location?.let { RelativePoint.fromScreen(it) }

    fun showModelPicker() = AigwNotifications.guard(project, "Choose model") {
        val st = service.state.value
        val group = DefaultActionGroup()
        group.add(Separator.create("Model"))
        val models = st.transcript.models
        if (models.isEmpty()) {
            group.add(Choice("Default (Claude decides)", st.model.isEmpty()) { service.setModel("") })
        } else {
            val current = st.model.ifEmpty { "default" }
            models.forEach { m -> group.add(Choice(m.displayName, m.value == current) { service.setModel(m.value) }) }
        }
        group.add(Separator.create("Effort"))
        val levels = models.firstOrNull { it.value == st.model.ifEmpty { "default" } }?.effortLevels?.ifEmpty { null } ?: DEFAULT_EFFORTS
        group.add(Choice("Default", st.effort.isEmpty()) { service.setEffort("") })
        levels.forEach { level -> group.add(Choice(level, st.effort == level) { service.setEffort(level) }) }
        val popup = JBPopupFactory.getInstance().createActionGroupPopup(
            null, group, SimpleDataContext.getProjectContext(project), JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, true, POPUP_PLACE,
        )
        pointer()?.let { popup.show(it) } ?: popup.showCenteredInCurrentWindow(project)
    }

    /** Lists the conversations in the sandbox (fresh, so ones from a terminal session show up too) and opens the one picked. */
    fun showHistory() {
        val at = pointer()
        ApplicationManager.getApplication().executeOnPooledThread {
            val list = runCatching { service.refreshConversations() }.getOrElse { service.state.value.conversations }
            ApplicationManager.getApplication().invokeLater({
                if (project.isDisposed) return@invokeLater
                AigwNotifications.guard(project, "Show conversations") {
                    if (list.isEmpty()) {
                        AigwNotifications.info(project, "No earlier conversations", "Conversations with Claude in this sandbox show up here.")
                        return@guard
                    }
                    val current = service.state.value.conversationId
                    val group = DefaultActionGroup()
                    group.add(object : DumbAwareAction("New Chat") {
                        override fun actionPerformed(e: AnActionEvent) = service.newChat()
                    })
                    group.add(Separator.create("Conversations"))
                    list.forEach { c ->
                        group.add(Choice("${c.title}  ·  ${ago(c.modifiedEpochSec)}", c.id == current) { service.openConversation(c.id) })
                    }
                    val popup = JBPopupFactory.getInstance().createActionGroupPopup(
                        null, group, SimpleDataContext.getProjectContext(project), JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, true, POPUP_PLACE,
                    )
                    at?.let { popup.show(it) } ?: popup.showCenteredInCurrentWindow(project)
                }
            }, ModalityState.nonModal())
        }
    }

    fun showAttachMenu() = AigwNotifications.guard(project, "Attach file") {
        val st = service.state.value
        val current = FileEditorManager.getInstance(project).selectedFiles.firstOrNull()?.let(::localPath)
        // changedFiles is in the order the files were changed; most recent first reads better.
        val edited = IdeDocumentHistory.getInstance(project).changedFiles.toList().asReversed().mapNotNull(::localPath)
        val claudeFiles = projectDir?.let { dir ->
            st.transcript.sessionFiles.filter { it.status != FileStatus.DELETED }.map { dir.resolve(it.path) }.filter { Files.exists(it) }
        }.orEmpty()
        val entries = attachMenu(current, edited, claudeFiles, st.attachments.map { it.path }.toSet())

        val group = DefaultActionGroup()
        for (e in entries) {
            when (e) {
                is AttachEntry.CurrentFile -> {
                    group.add(FileAction("Current file: ${label(e.path)}", e.path))
                    group.add(Separator.create("Recently edited"))
                }
                is AttachEntry.Recent -> group.add(FileAction(label(e.path), e.path))
                AttachEntry.Browse -> {
                    group.add(Separator.create())
                    group.add(object : DumbAwareAction("Add File…") {
                        override fun actionPerformed(ev: AnActionEvent) = browse()
                    })
                }
            }
        }
        val popup = JBPopupFactory.getInstance().createActionGroupPopup(
            "Attach to Message", group, SimpleDataContext.getProjectContext(project), JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, true, POPUP_PLACE,
        )
        pointer()?.let { popup.show(it) } ?: popup.showCenteredInCurrentWindow(project)
    }

    private fun browse() {
        val descriptor = FileChooserDescriptor(true, false, false, false, false, true).withTitle("Attach Files")
        FileChooser.chooseFiles(descriptor, project, null) { files -> files.mapNotNull(::localPath).forEach(::attach) }
    }

    private fun attach(path: Path) {
        val vf = LocalFileSystem.getInstance().findFileByNioFile(path)
        val clm = ChangeListManager.getInstance(project)
        val changed = vf != null && (clm.getChange(vf) != null || clm.isUnversioned(vf))
        service.addAttachment(Attachment(path, hasLocalChanges = changed))
    }

    private fun label(p: Path): String {
        val dir = projectDir
        return if (dir != null && p.startsWith(dir)) dir.relativize(p).toString() else p.toString()
    }

    /** Diff of one file between two sandbox snapshots (a turn, or the whole session). */
    fun showDiff(f: EditedFile, what: String) {
        val before = f.before
        val after = f.after
        if (before == null || after == null) {
            AigwNotifications.info(project, "No diff for ${f.path} yet", "The diff is available when the turn has finished.")
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            val left = runCatching { service.readSnapshot(before, f.path) }.getOrNull().orEmpty()
            val right = runCatching { service.readSnapshot(after, f.path) }.getOrNull().orEmpty()
            ApplicationManager.getApplication().invokeLater({
                if (project.isDisposed) return@invokeLater
                val factory = DiffContentFactory.getInstance()
                val type = FileTypeManager.getInstance().getFileTypeByFileName(f.path.substringAfterLast('/'))
                val request = SimpleDiffRequest(
                    "${f.path} ($what)", factory.create(project, left, type), factory.create(project, right, type), "Before", "After",
                )
                DiffManager.getInstance().showDiff(project, request)
            }, ModalityState.nonModal())
        }
    }

    /** Opens the local (host) copy of a sandbox path relative to the project. */
    fun openLocal(relativePath: String) {
        val dir = projectDir ?: return
        ApplicationManager.getApplication().executeOnPooledThread {
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(dir.resolve(relativePath))
            ApplicationManager.getApplication().invokeLater({
                if (project.isDisposed) return@invokeLater
                if (vf == null) {
                    AigwNotifications.info(project, "$relativePath isn't in your working tree", "Claude's change is only in the sandbox until you pull it.")
                } else {
                    AigwNotifications.guard(project, "Open $relativePath") { FileEditorManager.getInstance(project).openFile(vf, true) }
                }
            }, ModalityState.nonModal())
        }
    }

    /** Shows [image] in the IDE's image viewer (from a temp file). */
    fun openImage(image: ImageData) {
        ApplicationManager.getApplication().executeOnPooledThread {
            val ext = image.mediaType.substringAfter('/').let { if (it == "jpeg") "jpg" else it }
            val file = Files.createTempFile("aigw-chat-", ".$ext")
            Files.write(file, image.bytes)
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file) ?: return@executeOnPooledThread
            ApplicationManager.getApplication().invokeLater({
                if (!project.isDisposed) AigwNotifications.guard(project, "Open image") { FileEditorManager.getInstance(project).openFile(vf, true) }
            }, ModalityState.nonModal())
        }
    }

    private inner class FileAction(text: String, private val path: Path) : DumbAwareAction(text) {
        override fun actionPerformed(e: AnActionEvent) = attach(path)
    }

    private class Choice(text: String, private val selected: Boolean, private val pick: () -> Unit) : DumbAwareToggleAction(text) {
        override fun isSelected(e: AnActionEvent) = selected
        override fun setSelected(e: AnActionEvent, state: Boolean) = pick()
        override fun getActionUpdateThread() = ActionUpdateThread.BGT
    }

    companion object {
        val DEFAULT_EFFORTS = listOf("low", "medium", "high", "xhigh", "max")
        private const val POPUP_PLACE = "AigwChatPopup"

        private fun localPath(vf: VirtualFile): Path? = if (vf.isInLocalFileSystem) VfsUtilCore.virtualToIoFile(vf).toPath() else null
    }
}
