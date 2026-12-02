package dev.aigw.sandbox.ui.envsetup

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.fileTypes.UnknownFileType
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.InputValidatorEx
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.Disposer
import com.intellij.platform.ide.progress.ModalTaskOwner
import com.intellij.platform.ide.progress.TaskCancellation
import com.intellij.platform.ide.progress.runWithModalProgressBlocking
import com.intellij.ui.EditorTextField
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.PopupHandler
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.ui.dsl.builder.COLUMNS_MEDIUM
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import dev.aigw.sandbox.sbx.envfile.ArgSpec
import dev.aigw.sandbox.sbx.envfile.EnvFileTab
import dev.aigw.sandbox.sbx.envfile.EnvSetupState
import dev.aigw.sandbox.sbx.envfile.EnvTemplates
import dev.aigw.sandbox.sbx.envfile.EnvYamlException
import dev.aigw.sandbox.sbx.envfile.FileRole
import dev.aigw.sandbox.sbx.envfile.Problem
import dev.aigw.sandbox.sbx.envfile.SavePlan
import dev.aigw.sandbox.sbx.envfile.Severity
import dev.aigw.sandbox.sbx.envfile.Target
import dev.aigw.sandbox.sbx.envfile.YPath
import dev.aigw.sandbox.sbx.envfile.argSpecs
import dev.aigw.sandbox.sbx.envfile.argValueProblem
import dev.aigw.sandbox.sbx.envfile.dumpEnvYaml
import dev.aigw.sandbox.sbx.envfile.isEnvFileName
import dev.aigw.sandbox.sbx.envfile.mergeEnvDocs
import dev.aigw.sandbox.sbx.envfile.parseEnvArgs
import dev.aigw.sandbox.sbx.envfile.parseEnvYaml
import dev.aigw.sandbox.sbx.envfile.planSave
import dev.aigw.sandbox.sbx.envfile.prefilledArgValue
import dev.aigw.sandbox.sbx.envfile.requiredArgs
import dev.aigw.sandbox.sbx.envfile.validateMerged
import dev.aigw.sandbox.sbx.envfile.withEnvArgs
import dev.aigw.sandbox.settings.AigwProjectSettings
import dev.aigw.sandbox.ui.AigwNotifications
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Component
import java.awt.event.ActionEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.event.DocumentEvent
import javax.swing.text.JTextComponent

/**
 * The sandbox env file setup: a Local/Cloud target, one tab per env file (merge order, first = base), a read-only
 * YAML preview of the current tab, and (local) this project's sandbox name and required argument values.
 *
 * Closing with Save or Save and Create sets [plan] (with the env args to store) and [createAfterSave]; the caller
 * writes the files and settings. Overwriting existing files is confirmed here.
 */
class EnvSetupDialog(
    private val project: Project,
    private val state: EnvSetupState,
    private val workspaceHost: String?,
    private val projectDir: Path,
    private val probe: PathProbe,
    private val canCreate: Boolean,
    preferCreate: Boolean,
) : DialogWrapper(project) {
    var createAfterSave: Boolean = false
        private set
    var plan: SavePlan? = null
        private set

    private val defaultName = AigwProjectSettings.effectiveSandboxName("", projectDir.fileName?.toString() ?: project.name)
    private val storedArgs = parseEnvArgs(state.envArgs)
    private val argValues = LinkedHashMap<String, String>()
    private val editors = mutableMapOf(Target.LOCAL to ArrayList<Editor>(), Target.CLOUD to ArrayList())
    private val tabs = JBTabbedPane()
    private var rebuildingTabs = false
    private var lastTab = 0
    private val preview = EditorTextField(EditorFactory.getInstance().createDocument(""), project, yamlType(), true, false).apply {
        addSettingsProvider {
            it.setVerticalScrollbarVisible(true)
            it.setHorizontalScrollbarVisible(true)
            it.settings.isLineNumbersShown = false
            it.settings.isUseSoftWraps = false
        }
    }
    private val banner = JBLabel("", AllIcons.General.Information, SwingConstants.LEADING)
    private lateinit var bannerRow: Row
    private val valuesHolder = JPanel(BorderLayout())
    private var valuesDisposable: Disposable? = null
    private var shownArgs: List<ArgSpec>? = null
    private var cloudShown = state.target == Target.CLOUD
    private var droppedForCloud: List<YPath> = emptyList()

    private val saveAndCreate = object : DialogWrapperAction("Save and Create") {
        override fun doAction(e: ActionEvent): Unit = save(create = true)
    }

    private class Editor(val editor: EnvFileEditor, val disposable: Disposable)

    init {
        title = "Sandbox Environment"
        setOKButtonText("Save")
        if (preferCreate && canCreate) {
            okAction.putValue(DEFAULT_ACTION, null)
            saveAndCreate.putValue(DEFAULT_ACTION, true)
        }
        if (!canCreate) saveAndCreate.putValue(Action.SHORT_DESCRIPTION, "The project sandbox already exists")
        probe.onUpdate = { if (!isDisposed) guard { current().forEach { it.editor.refreshProblems() }; refresh() } }
        rebuildEditors(state.target)
        init()
        switchTarget(state.target)
    }

    override fun getDimensionServiceKey(): String = "dev.aigw.sandbox.EnvSetupDialog"

    override fun createActions(): Array<Action> = arrayOf(saveAndCreate, okAction, cancelAction)

    override fun createCenterPanel(): JComponent {
        val top = panel {
            row("Target:") {
                segmentedButton(Target.entries) { text = if (it == Target.LOCAL) "Local" else "Cloud" }
                    .apply { selectedItem = state.target }
                    .whenItemSelectedFromUi(disposable) { t -> guard { switchTarget(t) } }
            }
            bannerRow = row { cell(banner) }
        }
        tabs.addChangeListener { onTabSelected() }
        tabs.addMouseListener(object : PopupHandler() {
            override fun invokePopup(comp: Component, x: Int, y: Int) {
                val i = tabs.indexAtLocation(x, y)
                if (i in tabsOf().indices) showTabMenu(comp, x, y, i)
            }
        })
        val previewPanel = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            add(JBLabel("Preview"), BorderLayout.NORTH)
            add(preview, BorderLayout.CENTER)
        }
        val splitter = OnePixelSplitter(false, 0.62f).apply {
            firstComponent = tabs
            secondComponent = previewPanel
        }
        return JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            add(top, BorderLayout.NORTH)
            add(splitter, BorderLayout.CENTER)
            add(valuesHolder, BorderLayout.SOUTH)
            preferredSize = JBUI.size(1100, 760)
        }
    }

    override fun doOKAction(): Unit = save(create = false)

    // ---- tabs ----

    private fun tabsOf(target: Target = state.target): MutableList<EnvFileTab> =
        if (target == Target.LOCAL) state.local else state.cloud

    private fun current(): List<Editor> = editors.getValue(state.target)

    private fun currentEditor(): EnvFileEditor? = current().getOrNull(tabs.selectedIndex)?.editor

    private fun rebuildEditors(target: Target) {
        val list = editors.getValue(target)
        list.forEach { Disposer.dispose(it.disposable) }
        list.clear()
        for ((i, tab) in tabsOf(target).withIndex()) {
            val d = Disposer.newDisposable(disposable, "EnvFileEditor")
            val role = if (i == 0) FileRole.BASE else FileRole.OVERLAY
            list += Editor(EnvFileEditor(project, tab, role, { target }, projectDir, ::argRefs, probe::exists, d, ::changed), d)
        }
    }

    private fun showTabs(select: Int) {
        rebuildingTabs = true
        try {
            tabs.removeAll()
            for (e in current()) {
                tabs.addTab(e.editor.tab.path, e.editor.component)
                tabs.setToolTipTextAt(tabs.tabCount - 1, if (tabs.tabCount == 1) "Base file" else "Overlay, merged in this order")
            }
            tabs.addTab("+", JPanel())
            tabs.setToolTipTextAt(tabs.tabCount - 1, "Add an env file")
            lastTab = select.coerceIn(0, (tabs.tabCount - 2).coerceAtLeast(0))
            tabs.selectedIndex = lastTab
        } finally {
            rebuildingTabs = false
        }
    }

    private fun onTabSelected() {
        if (rebuildingTabs) return
        if (tabs.selectedIndex == tabs.tabCount - 1) {
            rebuildingTabs = true
            tabs.selectedIndex = lastTab
            rebuildingTabs = false
            ApplicationManager.getApplication().invokeLater({ guard { addTab() } }, ModalityState.stateForComponent(tabs))
            return
        }
        lastTab = tabs.selectedIndex
        guard { refresh() }
    }

    private fun showTabMenu(comp: Component, x: Int, y: Int, i: Int) {
        val last = tabsOf().lastIndex
        val group = DefaultActionGroup(
            TabAction("Move Left", i > 0) { move(i, i - 1) },
            TabAction("Move Right", i < last) { move(i, i + 1) },
            Separator.getInstance(),
            TabAction("Remove from Set", i > 0) { remove(i) },
        )
        ActionManager.getInstance().createActionPopupMenu("AigwEnvSetupTabs", group).component.show(comp, x, y)
    }

    private inner class TabAction(text: String, private val enabled: Boolean, private val run: () -> Unit) : DumbAwareAction(text) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = enabled
        }

        override fun actionPerformed(e: AnActionEvent) = guard { run() }
    }

    private fun move(from: Int, to: Int) {
        current().forEach { it.editor.stopEditing() }
        val list = tabsOf()
        list.add(to, list.removeAt(from))
        rebuildEditors(state.target) // roles follow the position
        showTabs(to)
        refresh()
    }

    private fun remove(i: Int) {
        current().forEach { it.editor.stopEditing() }
        tabsOf().removeAt(i)
        rebuildEditors(state.target)
        showTabs(i - 1)
        refresh()
    }

    private fun addTab() {
        val taken = tabsOf().map { it.path }.toSet()
        val validator = object : InputValidatorEx {
            override fun getErrorText(inputString: String): String? = newPathProblem(inputString, taken)
            override fun checkInput(inputString: String): Boolean = getErrorText(inputString) == null
            override fun canClose(inputString: String): Boolean = checkInput(inputString)
        }
        val entered = Messages.showInputDialog(
            tabs, "Path relative to the project folder, e.g. sandbox_config/sbxenv.extra.yaml:", "Add Env File", null, "", validator,
        ) ?: return
        val path = normalizedPath(entered)
        val file = projectDir.resolve(path).normalize()
        val text = runWithModalProgressBlocking(ModalTaskOwner.component(tabs), "Reading $path", TaskCancellation.nonCancellable()) {
            withContext(Dispatchers.IO) { if (Files.isRegularFile(file)) Files.readString(file) else null }
        }
        val tab = if (text == null) {
            val doc = if (state.target == Target.LOCAL) EnvTemplates.forFile(path, tabsOf().size) else EnvTemplates.overlay()
            EnvFileTab(path, doc, existed = false, diskText = null)
        } else {
            try {
                EnvFileTab(path, parseEnvYaml(text), existed = true, diskText = text)
            } catch (e: EnvYamlException) {
                Messages.showErrorDialog(tabs, "Can't read $path: ${e.message}", "Add Env File")
                return
            }
        }
        tabsOf().add(tab)
        rebuildEditors(state.target)
        showTabs(tabsOf().lastIndex)
        refresh()
    }

    // ---- target ----

    private fun switchTarget(target: Target) {
        current().forEach { it.editor.stopEditing() }
        state.target = target
        if (target == Target.CLOUD && !cloudShown) {
            cloudShown = true
            val first = state.cloud.firstOrNull()
            if (first != null && !first.existed && state.cloud.size == 1) {
                // Seed from the local files as they are now, not as they were when the dialog opened.
                val (doc, dropped) = EnvTemplates.cloudFrom(state.local.map { it.doc })
                state.cloud[0] = first.copy(doc = doc)
                droppedForCloud = dropped
            }
            rebuildEditors(Target.CLOUD)
        }
        val seeded = target == Target.CLOUD && droppedForCloud.isNotEmpty()
        banner.text = if (seeded) {
            "Seeded from the local files. Left out (not supported in cloud): " + droppedForCloud.joinToString(", ") { it.joinToString(".") }
        } else ""
        bannerRow.visible(seeded)
        valuesHolder.isVisible = target == Target.LOCAL
        getButton(saveAndCreate)?.isVisible = target == Target.LOCAL
        current().forEach { it.editor.applyTarget() }
        showTabs(0)
        refresh()
    }

    // ---- refresh and validation ----

    private fun changed(): Unit = guard { refresh() }

    private fun refresh() {
        if (isDisposed) return
        val text = currentEditor()?.let { dumpEnvYaml(it.tab.doc) }.orEmpty()
        if (preview.text != text) preview.text = text
        if (state.target == Target.LOCAL) rebuildValuesIfNeeded()
        validateNow()
    }

    private fun argRefs(): List<String> =
        argSpecs(mergeEnvDocs(tabsOf().map { it.doc })).map { "\${{ env.args.${it.name} }}" }

    private fun valueProblems(): List<Problem> {
        if (state.target != Target.LOCAL) return emptyList()
        return argSpecs(mergeEnvDocs(state.local.map { it.doc })).mapNotNull { s ->
            argValueProblem(s, argValues[s.name].orEmpty())?.let { Problem(listOf("args", s.name), it) }
        }
    }

    private fun currentPlan(exists: (String) -> Boolean): SavePlan = planSave(state, argValues, exists)

    private fun validateNow() {
        val plan = currentPlan { probe.exists(it) ?: true }
        val values = valueProblems()
        val fileErrors = plan.errors.filter { it.severity == Severity.ERROR && it !in values }
        val messages = ArrayList<String>()
        for (e in current()) {
            for (p in e.editor.problems()) {
                if (p.severity == Severity.ERROR) messages += "${e.editor.tab.path}: ${p.path.joinToString(".")}: ${p.message}"
            }
        }
        validateMerged(mergeEnvDocs(tabsOf().map { it.doc }), state.target).forEach { messages += "All files: ${it.message}" }
        val infos = ArrayList<ValidationInfo>()
        messages.take(3).forEach { infos += ValidationInfo(it) }
        if (messages.size > 3) infos += ValidationInfo("…and ${messages.size - 3} more (see the tabs)")
        for (v in values) {
            infos += ValidationInfo("${v.path.last()}: ${v.message} (needed to create the sandbox)").asWarning().withOKEnabled()
        }
        setErrorInfoAll(infos)
        okAction.isEnabled = fileErrors.isEmpty()
        saveAndCreate.isEnabled = canCreate && fileErrors.isEmpty() && values.isEmpty()
    }

    // ---- this project's values ----

    private fun effectiveName(): String = state.sandboxName.trim().ifEmpty { defaultName }

    private fun rebuildValuesIfNeeded() {
        val specs = requiredArgs(state.local.map { it.doc })
        if (specs == shownArgs) return
        shownArgs = specs
        valuesDisposable?.let { Disposer.dispose(it) }
        val d = Disposer.newDisposable(disposable, "EnvSetupValues").also { valuesDisposable = it }
        val p = panel {
            group("This Project's Values") {
                row("Sandbox name:") {
                    textField().columns(COLUMNS_MEDIUM).applyToComponent {
                        text = state.sandboxName
                        onEdit { state.sandboxName = it }
                    }.comment("Blank = ug-claude-&lt;project dir&gt; ($defaultName)")
                }
                for (spec in specs) {
                    val initial = argValues.getOrPut(spec.name) {
                        storedArgs[spec.name] ?: prefilledArgValue(spec.name, effectiveName(), workspaceHost) ?: ""
                    }
                    row("${spec.name}:") {
                        val enum = spec.enum
                        val cell = if (enum != null) {
                            comboBox(listOf("") + enum + listOfNotNull(initial.takeIf { it.isNotEmpty() && it !in enum })).applyToComponent {
                                selectedItem = initial
                                addActionListener {
                                    argValues[spec.name] = selectedItem?.toString().orEmpty()
                                    guard { validateNow() }
                                }
                            }.validationOnInput { argValueProblem(spec, it.selectedItem?.toString().orEmpty())?.let { m -> error(m) } }
                        } else {
                            textField().columns(COLUMNS_LARGE).applyToComponent {
                                text = initial
                                onEdit { argValues[spec.name] = it }
                            }.validationOnInput { argValueProblem(spec, it.text)?.let { m -> error(m) } }
                        }
                        spec.description?.let { cell.comment(it) }
                    }
                }
                row {
                    comment("Stored in this project's settings, not in the env files. Required argument values are passed as --env-arg.")
                }
            }
        }
        p.registerValidators(d)
        valuesHolder.removeAll()
        valuesHolder.add(p, BorderLayout.CENTER)
        valuesHolder.revalidate()
        valuesHolder.repaint()
    }

    private fun JTextComponent.onEdit(write: (String) -> Unit) {
        document.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                write(text)
                guard { validateNow() }
            }
        })
    }

    /**
     * Env args to store: a value equal to what the plugin fills in anyway (workspace host, sandbox name) isn't stored
     * unless the settings already had it, so it keeps following those settings.
     */
    private fun envArgsToStore(): List<String> {
        val store = LinkedHashMap<String, String>()
        for (spec in requiredArgs(state.local.map { it.doc })) {
            val v = argValues[spec.name].orEmpty()
            if (spec.name !in storedArgs && v == prefilledArgValue(spec.name, effectiveName(), workspaceHost)) continue
            store[spec.name] = v
        }
        return withEnvArgs(state.envArgs, store)
    }

    // ---- save ----

    private fun save(create: Boolean): Unit = guard {
        current().forEach { it.editor.stopEditing() }
        refresh()
        if (!okAction.isEnabled || (create && !saveAndCreate.isEnabled)) return@guard
        val asked = LinkedHashSet<String>()
        currentPlan { asked += it; true }
        runWithModalProgressBlocking(ModalTaskOwner.component(rootPane), "Checking env files", TaskCancellation.nonCancellable()) {
            withContext(Dispatchers.IO) { probe.refresh(asked) }
        }
        val values = valueProblems()
        val p = currentPlan { probe.exists(it) == true }
        if (p.errors.any { it.severity == Severity.ERROR && it !in values }) {
            refresh()
            return@guard
        }
        if (p.overwrites.isNotEmpty()) {
            val message = "These files will be replaced:\n${p.overwrites.joinToString("\n")}\n\nComments in them are not kept."
            val answer = Messages.showOkCancelDialog(
                rootPane, message, "Overwrite env files?", "Overwrite", Messages.getCancelButton(), Messages.getWarningIcon(),
            )
            if (answer != Messages.OK) return@guard
        }
        plan = p.copy(envArgs = envArgsToStore(), sandboxName = state.sandboxName.trim())
        createAfterSave = create && state.target == Target.LOCAL
        close(OK_EXIT_CODE)
    }

    private fun guard(block: () -> Unit): Unit = AigwNotifications.guard(project, "Env file setup", block)

    companion object {
        private fun yamlType() =
            FileTypeManager.getInstance().getFileTypeByExtension("yaml").takeIf { it !is UnknownFileType } ?: PlainTextFileType.INSTANCE

        private fun normalizedPath(input: String): String = input.trim().replace('\\', '/').removePrefix("./")

        /** A new tab's path: relative, inside the project, an env file name, not already in the set. */
        internal fun newPathProblem(input: String, taken: Set<String>): String? {
            val p = normalizedPath(input)
            return when {
                p.isEmpty() -> "Enter a path"
                p.startsWith("/") || p.contains(':') -> "Use a path relative to the project folder"
                p.split('/').any { it == ".." || it.isEmpty() } -> "Use a path inside the project folder"
                !isEnvFileName(p.substringAfterLast('/')) -> "Name it sbxenv.yaml, <name>.sbxenv.yaml or sbxenv.<name>.yaml"
                p in taken -> "This file is already in the set"
                else -> null
            }
        }
    }
}
