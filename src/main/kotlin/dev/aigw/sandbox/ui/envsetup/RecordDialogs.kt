package dev.aigw.sandbox.ui.envsetup

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import dev.aigw.sandbox.sbx.envfile.ArgConstraint
import dev.aigw.sandbox.sbx.envfile.ArgMode
import dev.aigw.sandbox.sbx.envfile.ArgRow
import dev.aigw.sandbox.sbx.envfile.BindingRow
import dev.aigw.sandbox.sbx.envfile.EnvSchema
import dev.aigw.sandbox.sbx.envfile.KeyValueRow
import dev.aigw.sandbox.sbx.envfile.KitRow
import dev.aigw.sandbox.sbx.envfile.McpRow
import dev.aigw.sandbox.sbx.envfile.RegistryRow
import dev.aigw.sandbox.sbx.envfile.SecretRow
import dev.aigw.sandbox.sbx.envfile.SourceKind
import javax.swing.JComponent

/*
 * Small record editors opened from a table row's Edit button. Each works on its own controls and copies them into
 * the row only on OK, so Cancel leaves the row as it was.
 */

private class RecordDialog(
    project: Project,
    title: String,
    private val build: Panel.() -> Unit,
    private val beforeOk: () -> Unit,
) : DialogWrapper(project) {
    init {
        this.title = title
        init()
    }

    override fun createCenterPanel(): JComponent = panel(build)

    override fun doOKAction() {
        beforeOk()
        super.doOKAction()
    }
}

private fun showRecord(project: Project, title: String, beforeOk: () -> Unit = {}, build: Panel.() -> Unit): Boolean =
    RecordDialog(project, title, build, beforeOk).showAndGet()

internal val SOURCE_KIND_LABELS = SourceKind.entries.map { it.name.lowercase() }
internal fun sourceKindOf(label: String): SourceKind = SourceKind.valueOf(label.uppercase())
internal fun sourceKindLabel(kind: SourceKind): String = kind.name.lowercase()

internal const val ARG_DEFAULT = "Default value"
internal const val ARG_REQUIRED = "Required"
internal val ARG_MODES = listOf(ARG_DEFAULT, ARG_REQUIRED)
internal val ARG_CONSTRAINTS = listOf("No constraint", "Allowed values", "Pattern")
internal fun constraintLabel(c: ArgConstraint) = ARG_CONSTRAINTS[c.ordinal]
internal fun constraintOf(label: String) = ArgConstraint.entries[ARG_CONSTRAINTS.indexOf(label).coerceAtLeast(0)]

internal const val MCP_URL = "Remote URL"
internal const val MCP_COMMAND = "Local command"

private fun regexProblem(p: String): String? = try {
    Regex(p); null
} catch (e: IllegalArgumentException) {
    "Not a valid regular expression: ${e.message?.lineSequence()?.firstOrNull().orEmpty()}"
}

private fun refreshProblem(v: String): String? =
    if (v.isBlank() || v == "on-demand" || EnvSchema.DURATION.matches(v)) null else "Use on-demand or a duration like 55m"

fun editArg(project: Project, row: ArgRow): Boolean {
    val name = JBTextField(row.name)
    val mode = ComboBox(ARG_MODES.toTypedArray()).apply { selectedItem = if (row.mode == ArgMode.REQUIRED) ARG_REQUIRED else ARG_DEFAULT }
    val default = JBTextField(row.default)
    val description = JBTextField(row.description)
    val constraint = ComboBox(ARG_CONSTRAINTS.toTypedArray()).apply { selectedItem = constraintLabel(row.constraint) }
    val values = StringListEditor(project, "Allowed value").apply { items = row.enumValues }
    val pattern = JBTextField(row.pattern)
    fun sync() {
        default.isEnabled = mode.selectedItem == ARG_DEFAULT
        values.setEnabled(constraint.selectedItem == ARG_CONSTRAINTS[1])
        pattern.isEnabled = constraint.selectedItem == ARG_CONSTRAINTS[2]
    }
    mode.addActionListener { sync() }
    constraint.addActionListener { sync() }
    sync()
    return showRecord(project, "Argument", beforeOk = { values.stopEditing() }) {
        row("Name:") {
            cell(name).columns(COLUMNS_LARGE).validationOnApply {
                if (!EnvSchema.ARG_NAME.matches(it.text)) error("Start with a letter or _, then letters, digits, _ or -") else null
            }
        }
        row("Value:") { cell(mode) }
        row("Default:") { cell(default).columns(COLUMNS_LARGE) }
        row("Description:") { cell(description).columns(COLUMNS_LARGE) }
        row("Constraint:") { cell(constraint) }
        row { cell(values.component).align(AlignX.FILL) }
        row("Pattern:") {
            cell(pattern).columns(COLUMNS_LARGE).validationOnApply { f -> if (f.isEnabled) regexProblem(f.text)?.let { error(it) } else null }
        }
        row { comment("References like \${{ env.args.X }} can't be used inside args.") }
    }.also { ok ->
        if (!ok) return@also
        row.name = name.text.trim()
        row.mode = if (mode.selectedItem == ARG_REQUIRED) ArgMode.REQUIRED else ArgMode.DEFAULT
        row.default = default.text
        row.description = description.text
        row.constraint = constraintOf(constraint.selectedItem as String)
        row.enumValues = values.items.toMutableList()
        row.pattern = pattern.text
    }
}

fun editKit(project: Project, row: KitRow): Boolean {
    val source = JBTextField(row.source)
    val args = RowTable(
        project,
        listOf(
            textColumn<KeyValueRow>("Name", { it.key }, { r, v -> r.key = v }),
            textColumn<KeyValueRow>("Value", { it.value }, { r, v -> r.value = v }),
        ),
        { KeyValueRow() },
    ).apply { rows = row.args.map { KeyValueRow(it.key, it.value) } }
    return showRecord(project, "Kit", beforeOk = { args.stopEditing() }) {
        row("Source:") { cell(source).columns(COLUMNS_LARGE).validationOnApply { if (it.text.isBlank()) error("Required") else null } }
        row("Arguments:") {}
        row { cell(args.component).align(AlignX.FILL) }
    }.also { ok ->
        if (!ok) return@also
        row.source = source.text.trim()
        row.args = args.rows.filter { it.key.isNotBlank() }.toMutableList()
    }
}

/** In [cloud] mode `ref`/`command` sources need `snapshot: true`, and `refresh`, `noVerify` and `backend: sdk` are off. */
fun editSecret(project: Project, row: SecretRow, cloud: Boolean): Boolean {
    val service = JBTextField(row.service)
    val kind = ComboBox(SOURCE_KIND_LABELS.toTypedArray()).apply { selectedItem = sourceKindLabel(row.kind) }
    val source = JBTextField(row.source)
    val snapshot = JBCheckBox("Snapshot", row.snapshot)
    val refresh = JBTextField(row.refresh)
    val backends = listOf("Automatic") + EnvSchema.SECRET_BACKENDS.filter { !cloud || it != "sdk" }
    val backend = ComboBox(backends.toTypedArray()).apply {
        selectedItem = row.backend.ifBlank { "Automatic" }.let { if (it in backends) it else "Automatic" }
    }
    val noVerify = JBCheckBox("Don't verify", row.noVerify)
    fun sync() {
        val forced = cloud && kind.selectedItem != sourceKindLabel(SourceKind.VALUE)
        if (forced) snapshot.isSelected = true
        snapshot.isEnabled = !forced
        refresh.isEnabled = !cloud && !snapshot.isSelected
        noVerify.isEnabled = !cloud && !snapshot.isSelected
    }
    kind.addActionListener { sync() }
    snapshot.addActionListener { sync() }
    sync()
    return showRecord(project, "Secret") {
        row("Service:") { cell(service).columns(COLUMNS_LARGE).validationOnApply { if (it.text.isBlank()) error("Required") else null } }
        row("Source:") { cell(kind); cell(source).align(AlignX.FILL) }
        row { comment("A literal value is visible to anyone with read access to the file.") }
        row { cell(snapshot) }
        row("Refresh:") {
            cell(refresh).columns(COLUMNS_LARGE).comment("on-demand or a duration like 55m")
                .validationOnApply { f -> if (f.isEnabled) refreshProblem(f.text)?.let { error(it) } else null }
        }
        row("Backend:") { cell(backend) }
        row { cell(noVerify) }
    }.also { ok ->
        if (!ok) return@also
        row.service = service.text.trim()
        row.kind = sourceKindOf(kind.selectedItem as String)
        row.source = source.text
        row.snapshot = snapshot.isSelected
        row.refresh = if (refresh.isEnabled) refresh.text.trim() else ""
        row.backend = (backend.selectedItem as String).let { if (it == "Automatic") "" else it }
        row.noVerify = noVerify.isEnabled && noVerify.isSelected
    }
}

fun editBinding(project: Project, row: BindingRow): Boolean {
    val service = JBTextField(row.service)
    val kinds = EnvSchema.BINDING_KINDS.let { if (row.kind.isBlank() || row.kind in it) it else it + row.kind }
    val kind = ComboBox(kinds.toTypedArray()).apply { selectedItem = row.kind.ifBlank { kinds.first() } }
    val domains = StringListEditor(project, "Domain").apply { items = row.domains }
    return showRecord(project, "Binding", beforeOk = { domains.stopEditing() }) {
        row("Service:") { cell(service).columns(COLUMNS_LARGE).validationOnApply { if (it.text.isBlank()) error("Required") else null } }
        row("Kind:") { cell(kind) }
        row("Domains:") {}
        row { cell(domains.component).align(AlignX.FILL) }
    }.also { ok ->
        if (!ok) return@also
        row.service = service.text.trim()
        row.kind = kind.selectedItem as String
        row.domains = domains.items.toMutableList()
    }
}

private const val NO_USERNAME = "None"

fun editRegistry(project: Project, row: RegistryRow): Boolean {
    val host = JBTextField(row.host)
    val secretKind = ComboBox(SOURCE_KIND_LABELS.toTypedArray()).apply { selectedItem = sourceKindLabel(row.secretKind) }
    val secret = JBTextField(row.secret)
    val userKinds = listOf(NO_USERNAME) + SOURCE_KIND_LABELS
    val userKind = ComboBox(userKinds.toTypedArray()).apply { selectedItem = row.usernameKind?.let(::sourceKindLabel) ?: NO_USERNAME }
    val username = JBTextField(row.username)
    fun sync() { username.isEnabled = userKind.selectedItem != NO_USERNAME }
    userKind.addActionListener { sync() }
    sync()
    return showRecord(project, "Registry") {
        row("Registry host:") { cell(host).columns(COLUMNS_LARGE).validationOnApply { if (it.text.isBlank()) error("Required") else null } }
        row("Secret:") { cell(secretKind); cell(secret).align(AlignX.FILL) }
        row("Username:") { cell(userKind); cell(username).align(AlignX.FILL) }
        row { comment("A literal value is visible to anyone with read access to the file.") }
    }.also { ok ->
        if (!ok) return@also
        row.host = host.text.trim()
        row.secretKind = sourceKindOf(secretKind.selectedItem as String)
        row.secret = secret.text
        row.usernameKind = (userKind.selectedItem as String).takeIf { it != NO_USERNAME }?.let(::sourceKindOf)
        row.username = if (row.usernameKind == null) "" else username.text
    }
}

fun editMcp(project: Project, row: McpRow): Boolean {
    val name = JBTextField(row.name)
    val type = ComboBox(arrayOf(MCP_URL, MCP_COMMAND)).apply { selectedItem = if (row.isCommand) MCP_COMMAND else MCP_URL }
    val target = JBTextField(row.target)
    val args = StringListEditor(project, "Argument").apply { items = row.args }
    fun sync() { args.setEnabled(type.selectedItem == MCP_COMMAND) }
    type.addActionListener { sync() }
    sync()
    return showRecord(project, "MCP Server", beforeOk = { args.stopEditing() }) {
        row("Name:") { cell(name).columns(COLUMNS_LARGE).validationOnApply { if (it.text.isBlank()) error("Required") else null } }
        row("Type:") { cell(type) }
        row("URL or command:") { cell(target).columns(COLUMNS_LARGE).validationOnApply { if (it.text.isBlank()) error("Required") else null } }
        row("Arguments:") {}
        row { cell(args.component).align(AlignX.FILL) }
    }.also { ok ->
        if (!ok) return@also
        row.name = name.text.trim()
        row.isCommand = type.selectedItem == MCP_COMMAND
        row.target = target.text.trim()
        row.args = args.items.toMutableList()
    }
}
