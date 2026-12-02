package dev.aigw.sandbox.ui.envsetup

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.ui.dsl.builder.COLUMNS_MEDIUM
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import dev.aigw.sandbox.sbx.envfile.AdditionalWorkspaceRow
import dev.aigw.sandbox.sbx.envfile.ArgRow
import dev.aigw.sandbox.sbx.envfile.BindingRow
import dev.aigw.sandbox.sbx.envfile.EnvFileTab
import dev.aigw.sandbox.sbx.envfile.EnvSchema
import dev.aigw.sandbox.sbx.envfile.FileRole
import dev.aigw.sandbox.sbx.envfile.KeyValueRow
import dev.aigw.sandbox.sbx.envfile.KitRow
import dev.aigw.sandbox.sbx.envfile.LifecycleRow
import dev.aigw.sandbox.sbx.envfile.McpRow
import dev.aigw.sandbox.sbx.envfile.PortRow
import dev.aigw.sandbox.sbx.envfile.Problem
import dev.aigw.sandbox.sbx.envfile.RegistryRow
import dev.aigw.sandbox.sbx.envfile.SecretRow
import dev.aigw.sandbox.sbx.envfile.Severity
import dev.aigw.sandbox.sbx.envfile.SourceKind
import dev.aigw.sandbox.sbx.envfile.StringRow
import dev.aigw.sandbox.sbx.envfile.Target
import dev.aigw.sandbox.sbx.envfile.UgClaudeKit
import dev.aigw.sandbox.sbx.envfile.YPath
import dev.aigw.sandbox.sbx.envfile.readAdditionalWorkspaces
import dev.aigw.sandbox.sbx.envfile.readArgs
import dev.aigw.sandbox.sbx.envfile.readBindings
import dev.aigw.sandbox.sbx.envfile.readKits
import dev.aigw.sandbox.sbx.envfile.readLifecycle
import dev.aigw.sandbox.sbx.envfile.readMap
import dev.aigw.sandbox.sbx.envfile.readMcp
import dev.aigw.sandbox.sbx.envfile.readPorts
import dev.aigw.sandbox.sbx.envfile.readRegistries
import dev.aigw.sandbox.sbx.envfile.readSecrets
import dev.aigw.sandbox.sbx.envfile.readStrings
import dev.aigw.sandbox.sbx.envfile.resolveSibling
import dev.aigw.sandbox.sbx.envfile.validateFile
import dev.aigw.sandbox.sbx.envfile.writeAdditionalWorkspaces
import dev.aigw.sandbox.sbx.envfile.writeArgs
import dev.aigw.sandbox.sbx.envfile.writeBindings
import dev.aigw.sandbox.sbx.envfile.writeKits
import dev.aigw.sandbox.sbx.envfile.writeLifecycle
import dev.aigw.sandbox.sbx.envfile.writeMap
import dev.aigw.sandbox.sbx.envfile.writeMcp
import dev.aigw.sandbox.sbx.envfile.writePorts
import dev.aigw.sandbox.sbx.envfile.writeRegistries
import dev.aigw.sandbox.sbx.envfile.writeSecrets
import dev.aigw.sandbox.sbx.envfile.writeStrings
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.text.JTextComponent

/**
 * The form for one env file (one tab). Every control writes into [EnvFileTab.doc] as soon as the user changes it and
 * then calls [onChange]; controls that are never touched leave the loaded YAML as it was. The first tab is the base
 * ([FileRole.BASE]); later tabs are overlays whose fields start as Inherit (not written).
 *
 * [pathExists] answers project-relative existence checks from a cache (null = not known yet).
 */
class EnvFileEditor(
    private val project: Project,
    val tab: EnvFileTab,
    private val role: FileRole,
    private val target: () -> Target,
    projectDir: Path,
    private val argRefs: () -> List<String>,
    private val pathExists: (String) -> Boolean?,
    private val parentDisposable: Disposable,
    private val onChange: () -> Unit,
) {
    private val doc = tab.doc
    private val overlay = role == FileRole.OVERLAY
    private val fileDir: Path = projectDir.resolve(tab.path).normalize().parent ?: projectDir
    private val stopEditingHooks = ArrayList<() -> Unit>()
    private val localOnly = ArrayList<Row>()
    private val cloudOnly = ArrayList<Row>()
    private val problemsPanel = JPanel(VerticalLayout(JBUI.scale(2))).apply { isOpaque = false }
    private var kitLine: Row? = null
    private val panel: DialogPanel = buildPanel().also { it.registerValidators(parentDisposable) }

    val component: JComponent = JBScrollPane(panel).apply {
        border = JBUI.Borders.empty()
        viewportBorder = JBUI.Borders.empty(4, 8)
        verticalScrollBar.unitIncrement = JBUI.scale(16)
    }

    init {
        applyTarget()
    }

    /** Shows/hides local-only rows and switches Resources to the cloud Size combo. */
    fun applyTarget() {
        val local = target() == Target.LOCAL
        localOnly.forEach { it.visible(local) }
        cloudOnly.forEach { it.visible(!local) }
        refreshProblems()
    }

    fun problems(): List<Problem> = validateFile(doc, role, target()) { src ->
        src == UgClaudeKit.SOURCE || pathExists(resolveSibling(tab.path, src)) != false
    }

    /** Commits any table cell that is being edited. */
    fun stopEditing() = stopEditingHooks.forEach { it() }

    /** Re-renders this file's problems and the bundled-kit line (after a change or a finished existence check). */
    fun refreshProblems() {
        problemsPanel.removeAll()
        for (p in problems()) {
            val icon = if (p.severity == Severity.ERROR) AllIcons.General.Error else AllIcons.General.Warning
            problemsPanel.add(JBLabel("${pathText(p.path)}: ${p.message}", icon, SwingConstants.LEADING))
        }
        problemsPanel.isVisible = problemsPanel.componentCount > 0
        problemsPanel.revalidate()
        problemsPanel.repaint()
        kitLine?.visible(
            overlay && target() == Target.LOCAL && UgClaudeKit.referencedBy(doc) &&
                pathExists(UgClaudeKit.targetDir(tab.path)) == false,
        )
    }

    private fun changed() {
        refreshProblems()
        onChange()
    }

    private fun buildPanel(): DialogPanel = panel {
        row { cell(problemsPanel).align(AlignX.FILL) }
        general()
        arguments()
        workspace()
        kits()
        environment()
        resources()
        ports()
        lifecycle()
        credentials()
        mcp()
    }

    // ---- sections ----

    private fun Panel.general() = collapsibleGroup("General") {
        row("File:") {
            label(tab.path)
            comment(if (overlay) "Overlay: merged over the files before it. Empty fields inherit." else "Base file")
        }
        row("Name:") {
            textField().columns(COLUMNS_MEDIUM).applyToComponent {
                text = doc.get("name")?.toString().orEmpty()
                onEdit { setText(listOf("name"), it) }
            }.comment("Optional. The plugin passes the sandbox name itself.")
        }
        row("Agent:") {
            val items = (if (overlay) listOf(INHERIT) else emptyList()) + EnvSchema.AGENTS
            val current = doc.get("agent")?.toString() ?: if (overlay) INHERIT else ""
            comboBox(if (current in items || current.isEmpty()) items else items + current).applyToComponent {
                isEditable = true
                selectedItem = current
                onComboText { v -> if (v.isBlank() || (overlay && v == INHERIT)) doc.remove(listOf("agent")) else doc.set(listOf("agent"), v.trim()) }
            }.comment("A built-in agent or the name of an agent kit")
        }
        listModeRows("Entrypoint:", "entrypoint")
        listModeRows("Command:", "cmd")
    }.apply { expanded = true }

    /** `entrypoint`/`cmd`: Inherit (omit) / Clear (`[]`) / Custom (the list below). */
    private fun Panel.listModeRows(label: String, key: String) {
        val path = listOf(key)
        val modes = arrayOf(if (overlay) INHERIT else DEFAULT_CHOICE, "Clear", "Custom")
        val value = doc.get(key)
        val list = StringListEditor(project, "Argument", visibleRows = 3).apply {
            items = when (value) {
                is List<*> -> value.map { it.toString() }
                null -> emptyList()
                else -> listOf(value.toString())
            }
        }
        stopEditingHooks += list::stopEditing
        val combo = ComboBox(modes).apply { selectedIndex = if (!doc.has(key)) 0 else if (value is List<*> && value.isEmpty()) 1 else 2 }
        fun write() = when (combo.selectedIndex) {
            0 -> doc.remove(path)
            1 -> doc.set(path, ArrayList<Any?>())
            else -> writeStrings(doc, path, list.items.map { StringRow(it) })
        }
        list.setEnabled(combo.selectedIndex == 2)
        combo.addActionListener {
            list.setEnabled(combo.selectedIndex == 2)
            write()
            changed()
        }
        list.onChange = { write(); changed() }
        row(label) { cell(combo) }
        row { cell(list.component).align(AlignX.FILL) }
    }

    private fun Panel.arguments() = collapsibleGroup("Arguments") {
        val t = table(argColumns(), { ArgRow() }, readArgs(doc), { writeArgs(doc, it) }, editRow = { editArg(project, it) })
        row { cell(t.component).align(AlignX.FILL) }
        row { comment("Use an argument as \${{ env.args.NAME }}. Values for required arguments are set per project below.") }
    }.apply { expanded = true }

    private fun Panel.workspace() = collapsibleGroup("Workspace") {
        row("Path:") {
            val descriptor = FileChooserDescriptorFactory.singleDir().withTitle("Workspace Folder")
            textFieldWithBrowseButton(descriptor, project) { relativePath(fileDir, it.toNioPath()) }
                .columns(COLUMNS_LARGE)
                .applyToComponent {
                    text = when (val ws = doc.get("workspace")) {
                        is Map<*, *> -> ws["path"]?.toString().orEmpty()
                        null -> ""
                        else -> ws.toString()
                    }
                    textField.onEdit(::writeWorkspacePath)
                }
                .comment(if (overlay) "Blank = inherit. Relative to this file's folder." else "Relative to this file's folder")
        }
        val clone = listOf("workspace", "clone")
        if (overlay) {
            row("Clone:") { cell(triCombo(clone, beforeWrite = ::ensureWorkspaceMap)) }
        } else {
            row {
                checkBox("Clone the project into the sandbox").applyToComponent {
                    isSelected = doc.get("workspace", "clone") == true
                    addActionListener {
                        ensureWorkspaceMap()
                        doc.setOrOmit(clone, isSelected, false)
                        changed()
                    }
                }.comment("Pull, Push and Diff need clone mode.")
            }
        }
        collapsibleGroup("Additional Workspaces and Mounts") {
            val extra = table(
                additionalWorkspaceColumns(project) { fileDir }, { AdditionalWorkspaceRow() }, readAdditionalWorkspaces(doc),
                { writeAdditionalWorkspaces(doc, it) },
            )
            row("Additional workspaces:") {}
            row { cell(extra.component).align(AlignX.FILL) }
            val mounts = table(mountColumns(project) { fileDir }, { KeyValueRow() }, readMap(doc, listOf("mounts")), {
                writeMap(doc, listOf("mounts"), it)
            })
            row("Mounts:") {}
            row { cell(mounts.component).align(AlignX.FILL) }
        }.apply { expanded = doc.has("additionalWorkspaces") || doc.has("mounts") }
    }.apply { expanded = true }.also { localOnly += it }

    private fun writeWorkspacePath(text: String) {
        val t = text.trim()
        when (val ws = doc.get("workspace")) {
            is Map<*, *> -> setText(listOf("workspace", "path"), t)
            null -> if (t.isNotEmpty()) doc.set(listOf("workspace", "path"), t)
            else -> if (t.isEmpty()) doc.remove(listOf("workspace")) else if (t != ws.toString()) doc.set(listOf("workspace"), t)
        }
    }

    /** `workspace: ./x` (string form) becomes `{path: ./x}` before a key is added to it. */
    private fun ensureWorkspaceMap() {
        val ws = doc.get("workspace")
        if (ws != null && ws !is Map<*, *>) doc.set(listOf("workspace"), linkedMapOf<String, Any?>("path" to ws))
    }

    private fun Panel.kits() = collapsibleGroup("Kits") {
        val t = table(kitColumns(), { KitRow() }, readKits(doc), { writeKits(doc, it) }, editRow = { editKit(project, it) })
        row { cell(t.component).align(AlignX.FILL) }
        kitLine = row {
            icon(AllIcons.General.Information)
            label("Adds the ug claude kit at ${UgClaudeKit.targetDir(tab.path)}/")
        }
        row { comment("Kits are referenced by source. Kit folders aren't created here, except the bundled ug claude kit.") }
    }.apply { expanded = true }

    private fun Panel.environment() = collapsibleGroup("Environment") {
        val t = table(keyValueColumns("Name", "Value"), { KeyValueRow() }, readMap(doc, listOf("env")), { writeMap(doc, listOf("env"), it) })
        row { cell(t.component).align(AlignX.FILL) }
    }.apply { expanded = true }

    private fun Panel.resources() = collapsibleGroup("Resources") {
        val so = { key: String -> listOf("sandboxOptions", key) }
        localOnly += row("CPUs:") {
            val current = doc.get("sandboxOptions", "cpus")?.toString().orEmpty()
            comboBox(argRefs().let { if (current.isEmpty() || current in it) it else listOf(current) + it }).applyToComponent {
                isEditable = true
                selectedItem = current
                onComboText { v ->
                    when (val parsed = parseIntOrRef(v)) {
                        "" -> doc.remove(so("cpus"))
                        is Int -> if (overlay) doc.set(so("cpus"), parsed) else doc.setOrOmit(so("cpus"), parsed, 0)
                        else -> doc.set(so("cpus"), parsed)
                    }
                }
            }.columns(COLUMNS_MEDIUM).comment(if (overlay) "Blank = inherit. 0 = host default." else "0 = host default")
        }
        localOnly += row("Memory:") {
            textField().columns(COLUMNS_MEDIUM).applyToComponent {
                text = doc.get("sandboxOptions", "memory")?.toString().orEmpty()
                onEdit { setText(so("memory"), it.trim()) }
            }.validationOnInput {
                val v = it.text.trim()
                if (v.isEmpty() || EnvSchema.ARG_REF.matches(v) || EnvSchema.MEMORY.matches(v)) null else error("Use a size like 8g or 512m")
            }.comment("e.g. 8g or 512m")
        }
        localOnly += row("Pull policy:") { cell(choiceCombo(so("pullPolicy"), EnvSchema.PULL_POLICIES, "Default (always)")) }
        localOnly += row("Skills:") { cell(choiceCombo(so("skills"), EnvSchema.SKILLS, "Default (daemon)")) }
        localOnly += row("Template:") { textField().columns(COLUMNS_LARGE).applyToComponent { bindDocText(so("template")) } }
        localOnly += row("Profile:") { textField().columns(COLUMNS_MEDIUM).applyToComponent { bindDocText(so("profile")) } }
        localOnly += boolRow("Display", so("display"))
        localOnly += boolRow("GPU", so("gpu"))
        localOnly += boolRow("Writable env files", so("writableEnvFiles"))
        localOnly += row("FUSE:") { cell(triCombo(so("fuse"), first = if (overlay) INHERIT else DEFAULT_CHOICE)) }
        localOnly += row("USB devices:") {}
        val usb = StringListEditor(project, "Device", visibleRows = 2).apply {
            items = readStrings(doc, so("usb")).map { it.value }
            onChange = { writeStrings(doc, so("usb"), items.map { StringRow(it) }); changed() }
        }
        stopEditingHooks += usb::stopEditing
        localOnly += row { cell(usb.component).align(AlignX.FILL) }
        cloudOnly += row("Size:") { cell(sizeCombo()) }
    }.apply { expanded = true }

    /** Cloud sizes write `cpus` + `memory`. A loaded pair that isn't a documented size is kept unless another is picked. */
    private fun sizeCombo(): ComboBox<String> {
        val sizes = EnvSchema.CLOUD_SIZES
        fun label(s: EnvSchema.CloudSize) =
            "${s.name} — ${s.cpus} ${if (s.cpus == 1) "CPU" else "CPUs"}, ${s.memory.removeSuffix("g")} GiB"
        val first = if (overlay) INHERIT else "Default (${label(sizes.single { it.name == "small" })})"
        val cpus = doc.get("sandboxOptions", "cpus")
        val memory = doc.get("sandboxOptions", "memory")
        val match = sizes.indexOfFirst { it.cpus == cpus && it.memory == memory }
        val custom = if (match < 0 && (cpus != null || memory != null)) "Current (cpus ${cpus ?: "-"}, memory ${memory ?: "-"})" else null
        val items = listOf(first) + sizes.map(::label) + listOfNotNull(custom)
        return ComboBox(items.toTypedArray()).apply {
            selectedIndex = when {
                match >= 0 -> match + 1
                custom != null -> items.lastIndex
                else -> 0
            }
            addActionListener {
                val i = selectedIndex
                when {
                    i == 0 -> {
                        doc.remove(listOf("sandboxOptions", "cpus"))
                        doc.remove(listOf("sandboxOptions", "memory"))
                    }
                    i <= sizes.size -> {
                        doc.set(listOf("sandboxOptions", "cpus"), sizes[i - 1].cpus)
                        doc.set(listOf("sandboxOptions", "memory"), sizes[i - 1].memory)
                    }
                }
                changed()
            }
        }
    }

    private fun Panel.ports() = collapsibleGroup("Ports") {
        val t = table(portColumns(argRefs), { PortRow() }, readPorts(doc), { writePorts(doc, it) })
        row { cell(t.component).align(AlignX.FILL) }
    }.apply { expanded = true }.also { localOnly += it }

    private fun Panel.lifecycle() = collapsibleGroup("Lifecycle") {
        for (phase in EnvSchema.LIFECYCLE_PHASES) {
            val t = table(lifecycleColumns(), { LifecycleRow() }, readLifecycle(doc, phase), { writeLifecycle(doc, phase, it) }, rows = 3)
            row("$phase:") {}
            row { cell(t.component).align(AlignX.FILL) }
        }
    }.apply { expanded = true }

    private fun Panel.credentials() = collapsibleGroup("Credentials") {
        val secrets = table(
            secretColumns(), { SecretRow(snapshot = target() == Target.CLOUD) }, readSecrets(doc),
            { rows -> if (target() == Target.CLOUD) rows.forEach(::fitCloud); writeSecrets(doc, rows) },
            editRow = { editSecret(project, it, target() == Target.CLOUD) },
        )
        row("Secrets:") {}
        row { cell(secrets.component).align(AlignX.FILL) }
        row { comment("A literal value is visible to anyone with read access to the file.") }
        val bindings = table(bindingColumns(), { BindingRow() }, readBindings(doc), { writeBindings(doc, it) }, editRow = { editBinding(project, it) })
        row("Bindings:") {}
        row { cell(bindings.component).align(AlignX.FILL) }
        val registries = table(
            registryColumns(), { RegistryRow() }, readRegistries(doc), { writeRegistries(doc, it) },
            editRow = { editRegistry(project, it) }, editOnAdd = true,
        )
        localOnly += row("Registries:") {}
        localOnly += row { cell(registries.component).align(AlignX.FILL) }
    }.apply { expanded = doc.has("secrets") || doc.has("bindings") || doc.has("registries") }

    /** Cloud: `ref`/`command` sources are snapshots (no refresh or noVerify), and the `sdk` backend isn't available. */
    private fun fitCloud(r: SecretRow) {
        if (r.kind != SourceKind.VALUE) {
            r.snapshot = true
            r.refresh = ""
            r.noVerify = false
        }
        if (r.backend == "sdk") r.backend = ""
    }

    private fun Panel.mcp() = collapsibleGroup("MCP") {
        val t = table(mcpColumns(), { McpRow() }, readMcp(doc), { writeMcp(doc, it) }, editRow = { editMcp(project, it) })
        row("Servers:") {}
        row { cell(t.component).align(AlignX.FILL) }
    }.apply { expanded = doc.has("mcp") }.also { localOnly += it }

    // ---- control helpers ----

    private fun <T> table(
        columns: List<com.intellij.util.ui.ColumnInfo<T, *>>,
        newRow: () -> T,
        initial: List<T>,
        write: (List<T>) -> Unit,
        editRow: ((T) -> Boolean)? = null,
        editOnAdd: Boolean = false,
        rows: Int = 4,
    ): RowTable<T> = RowTable(project, columns, newRow, editRow, editOnAdd, rows).also { t ->
        t.rows = initial
        t.onChange = { write(t.rows); changed() }
        stopEditingHooks += t::stopEditing
    }

    /** Base: a checkbox (unchecked = omitted unless the file set it). Overlay: Inherit / On / Off. */
    private fun Panel.boolRow(label: String, path: YPath): Row =
        if (overlay) {
            row("$label:") { cell(triCombo(path)) }
        } else {
            row {
                checkBox(label).applyToComponent {
                    isSelected = doc.get(*path.toTypedArray()) == true
                    addActionListener {
                        doc.setOrOmit(path, isSelected, false)
                        changed()
                    }
                }
            }
        }

    private fun triCombo(path: YPath, first: String = INHERIT, beforeWrite: () -> Unit = {}): ComboBox<String> =
        triCombo(doc, path, first, beforeWrite, ::changed)

    private fun choiceCombo(path: YPath, values: List<String>, defaultLabel: String): ComboBox<String> =
        choiceCombo(doc, path, values, if (overlay) INHERIT else defaultLabel, ::changed)

    private fun JTextComponent.bindDocText(path: YPath) {
        text = doc.get(*path.toTypedArray())?.toString().orEmpty()
        onEdit { setText(path, it.trim()) }
    }

    private fun setText(path: YPath, text: String) {
        if (text.isBlank()) doc.remove(path) else doc.set(path, text)
    }

    private fun JTextComponent.onEdit(write: (String) -> Unit) = onTextChange { write(it); changed() }

    /** Editable combo: reacts to picks and to typing. */
    private fun ComboBox<String>.onComboText(write: (String) -> Unit) = onComboTextChange { write(it); changed() }

    private fun pathText(path: YPath): String = path.joinToString(".").ifEmpty { tab.path }
}
