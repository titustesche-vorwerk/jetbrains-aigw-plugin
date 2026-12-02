package dev.aigw.sandbox.ui.envsetup

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.CheckBoxList
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import dev.aigw.sandbox.sbx.envfile.detectEnvFiles
import dev.aigw.sandbox.sbx.envfile.isCloudEnvFileName
import dev.aigw.sandbox.sbx.envfile.shouldOfferImport
import dev.aigw.sandbox.sbx.envfile.splitImport
import dev.aigw.sandbox.settings.AigwProjectSettings
import dev.aigw.sandbox.ui.AigwNotifications
import dev.aigw.sandbox.ui.SandboxService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JPanel

/** On project open: offers to use committed `sbx` env files when none are configured yet. */
class ImportEnvFilesActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        val base = project.basePath ?: return
        val found = withContext(Dispatchers.IO) { detectEnvFiles(Path.of(base)) }
        val settings = AigwProjectSettings.getInstance(project)
        val st = settings.state
        if (!shouldOfferImport(st.envFiles.toList(), st.importPromptDismissed, found)) return
        withContext(Dispatchers.EDT) {
            if (project.isDisposed) return@withContext
            AigwNotifications.info(
                project, "Sandbox configuration found",
                "This project has env files: ${found.joinToString(", ")}. Use them for the project sandbox?",
                AigwNotifications.action(project, "Import…") {
                    val dialog = ImportEnvFilesDialog(project, found)
                    if (dialog.showAndGet()) {
                        val (local, cloud) = splitImport(dialog.checked())
                        st.envFiles = local.toMutableList()
                        st.cloudEnvFiles = cloud.toMutableList()
                    }
                },
                AigwNotifications.action(project, "Open in Setup Dialog") {
                    val (local, cloud) = splitImport(found)
                    project.getService(SandboxService::class.java).openEnvSetup(local, cloud)
                },
                AigwNotifications.action(project, "Don't Ask Again") { st.importPromptDismissed = true },
            )
        }
    }
}

/** Lists the detected env files (all checked, reorderable); the checked ones in list order are imported. */
class ImportEnvFilesDialog(project: Project, files: List<String>) : DialogWrapper(project) {
    private val list = CheckBoxList<String>()
    private val labels = files.associateWith { path ->
        if (isCloudEnvFileName(path.substringAfterLast('/'))) "$path (cloud)" else path
    }

    init {
        title = "Import Sandbox Env Files"
        files.forEach { path ->
            list.addItem(path, labels.getValue(path), true)
        }
        init()
    }

    fun checked(): List<String> = (0 until list.itemsCount).map { list.getItemAt(it)!! }.filter { list.isItemSelected(it) }

    override fun createCenterPanel(): JComponent {
        val decorated = ToolbarDecorator.createDecorator(list)
            .disableAddAction().disableRemoveAction().disableUpDownActions()
            .setMoveUpAction { move(-1) }.setMoveDownAction { move(1) }
            .createPanel()
        return JPanel(BorderLayout(0, JBUI.scale(6))).apply {
            add(JBLabel("Checked files are used in this order (the first is the base)."), BorderLayout.NORTH)
            add(decorated, BorderLayout.CENTER)
            preferredSize = JBUI.size(460, 240)
        }
    }

    private fun move(delta: Int) {
        val i = list.selectedIndex
        val j = i + delta
        if (i < 0 || j < 0 || j >= list.itemsCount) return
        val rows = (0 until list.itemsCount).map { k -> Triple(list.getItemAt(k)!!, labels.getValue(list.getItemAt(k)!!), list.isItemSelected(k)) }
            .toMutableList()
        rows.add(j, rows.removeAt(i))
        list.clear()
        rows.forEach { (path, label, on) -> list.addItem(path, label, on) }
        list.selectedIndex = j
    }
}
