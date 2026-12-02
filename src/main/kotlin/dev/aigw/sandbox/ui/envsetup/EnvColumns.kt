package dev.aigw.sandbox.ui.envsetup

import com.intellij.openapi.project.Project
import com.intellij.util.ui.ColumnInfo
import dev.aigw.sandbox.sbx.envfile.AdditionalWorkspaceRow
import dev.aigw.sandbox.sbx.envfile.ArgConstraint
import dev.aigw.sandbox.sbx.envfile.ArgMode
import dev.aigw.sandbox.sbx.envfile.ArgRow
import dev.aigw.sandbox.sbx.envfile.BindingRow
import dev.aigw.sandbox.sbx.envfile.EnvSchema
import dev.aigw.sandbox.sbx.envfile.KeyValueRow
import dev.aigw.sandbox.sbx.envfile.KitRow
import dev.aigw.sandbox.sbx.envfile.LifecycleRow
import dev.aigw.sandbox.sbx.envfile.McpRow
import dev.aigw.sandbox.sbx.envfile.PortRow
import dev.aigw.sandbox.sbx.envfile.RegistryRow
import dev.aigw.sandbox.sbx.envfile.SecretRow
import java.nio.file.Path

/* Column sets for the env file tables, one per block of the docs' field reference. */

internal const val DEFAULT_CHOICE = "Default"

/** tcp6 when the host IP is IPv6, per the docs. */
private const val DEFAULT_PROTOCOL = "Default (tcp4)"

internal fun keyValueColumns(key: String, value: String): List<ColumnInfo<KeyValueRow, *>> = listOf(
    textColumn(key, { it.key }, { r, v -> r.key = v.trim() }),
    textColumn(value, { it.value }, { r, v -> r.value = v }),
)

internal fun mountColumns(project: Project, baseDir: () -> Path): List<ColumnInfo<KeyValueRow, *>> = listOf(
    textColumn("Sandbox path", { it.key }, { r, v -> r.key = v.trim() }),
    pathColumn("Host directory", project, baseDir, { it.value }, { r, v -> r.value = v.trim() }),
)

private fun absoluteProblem(path: String): String? =
    if (path.isNotEmpty() && !path.startsWith("/")) "Use an absolute path" else null

internal fun argColumns(): List<ColumnInfo<ArgRow, *>> = listOf(
    textColumn("Name", { it.name }, { r, v -> r.name = v.trim() }, problem = {
        if (it.name.isNotEmpty() && !EnvSchema.ARG_NAME.matches(it.name)) "Start with a letter or _, then letters, digits, _ or -" else null
    }),
    comboColumn("Value", ARG_MODES, { if (it.mode == ArgMode.REQUIRED) ARG_REQUIRED else ARG_DEFAULT }, { r, v ->
        r.mode = if (v == ARG_REQUIRED) ArgMode.REQUIRED else ArgMode.DEFAULT
    }),
    textColumn("Default", { it.default }, { r, v -> r.default = v }, editable = { it.mode == ArgMode.DEFAULT }),
    textColumn("Description", { it.description }, { r, v -> r.description = v }),
    comboColumn("Constraint", ARG_CONSTRAINTS, { constraintLabel(it.constraint) }, { r, v -> r.constraint = constraintOf(v) }),
    summaryColumn("Allowed values or pattern", {
        when (it.constraint) {
            ArgConstraint.ENUM -> it.enumValues.joinToString(", ")
            ArgConstraint.PATTERN -> it.pattern
            ArgConstraint.NONE -> ""
        }
    }),
)

internal fun kitColumns(): List<ColumnInfo<KitRow, *>> = listOf(
    textColumn("Source", { it.source }, { r, v -> r.source = v.trim() }),
    summaryColumn("Arguments", { r -> r.args.joinToString(", ") { "${it.key}=${it.value}" } }),
)

internal fun additionalWorkspaceColumns(project: Project, baseDir: () -> Path): List<ColumnInfo<AdditionalWorkspaceRow, *>> = listOf(
    pathColumn("Path", project, baseDir, { it.path }, { r, v -> r.path = v.trim() }),
    textColumn("Target", { it.target }, { r, v -> r.target = v.trim() }, problem = { absoluteProblem(it.target) }, placeholder = "default"),
    boolColumn("Read-only", { it.readOnly }, { r, v -> r.readOnly = v }),
)

internal fun portColumns(refs: () -> List<String>): List<ColumnInfo<PortRow, *>> = listOf(
    intOrRefColumn("Sandbox port", 1..65535, refs, { it.sandbox }, { r, v -> r.sandbox = v.trim() }, required = true),
    intOrRefColumn("Host port", 1..65535, refs, { it.host }, { r, v -> r.host = v.trim() }, placeholder = "ephemeral"),
    comboColumn("Protocol", listOf(DEFAULT_PROTOCOL) + EnvSchema.PROTOCOLS, { it.protocol.ifEmpty { DEFAULT_PROTOCOL } }, { r, v ->
        r.protocol = if (v == DEFAULT_PROTOCOL) "" else v
    }),
    textColumn("Host IP", { it.hostIP }, { r, v -> r.hostIP = v.trim() }, placeholder = "default"),
)

internal fun lifecycleColumns(): List<ColumnInfo<LifecycleRow, *>> = listOf(
    textColumn("Name", { it.name }, { r, v -> r.name = v }),
    textColumn("Command", { it.command }, { r, v -> r.command = v }, problem = { if (it.command.isBlank()) "Required" else null }),
    textColumn("Workdir", { it.workdir }, { r, v -> r.workdir = v.trim() }),
    textColumn("Timeout", { it.timeout }, { r, v -> r.timeout = v.trim() }, placeholder = "default", problem = {
        if (it.timeout.isNotEmpty() && !EnvSchema.DURATION.matches(it.timeout)) "Use a duration like 90s or 5m" else null
    }),
)

internal fun secretColumns(): List<ColumnInfo<SecretRow, *>> = listOf(
    textColumn("Service", { it.service }, { r, v -> r.service = v.trim() }),
    comboColumn("Source type", SOURCE_KIND_LABELS, { sourceKindLabel(it.kind) }, { r, v -> r.kind = sourceKindOf(v) }),
    textColumn("Source", { it.source }, { r, v -> r.source = v }),
    summaryColumn("Options", {
        listOfNotNull(
            "snapshot".takeIf { _ -> it.snapshot }, it.refresh.takeIf { r -> r.isNotBlank() }?.let { r -> "refresh $r" },
            it.backend.takeIf { b -> b.isNotBlank() }?.let { b -> "backend $b" }, "no verify".takeIf { _ -> it.noVerify },
        ).joinToString(", ")
    }),
)

internal fun bindingColumns(): List<ColumnInfo<BindingRow, *>> = listOf(
    textColumn("Service", { it.service }, { r, v -> r.service = v.trim() }),
    comboColumn("Kind", EnvSchema.BINDING_KINDS, { it.kind }, { r, v -> r.kind = v }),
    summaryColumn("Domains", { it.domains.joinToString(", ") }),
)

internal fun registryColumns(): List<ColumnInfo<RegistryRow, *>> = listOf(
    textColumn("Registry host", { it.host }, { r, v -> r.host = v.trim() }),
    summaryColumn("Secret", { "${sourceKindLabel(it.secretKind)}: ${it.secret}" }),
    summaryColumn("Username", { r -> r.usernameKind?.let { "${sourceKindLabel(it)}: ${r.username}" }.orEmpty() }),
)

internal fun mcpColumns(): List<ColumnInfo<McpRow, *>> = listOf(
    textColumn("Name", { it.name }, { r, v -> r.name = v.trim() }),
    comboColumn("Type", listOf(MCP_URL, MCP_COMMAND), { if (it.isCommand) MCP_COMMAND else MCP_URL }, { r, v -> r.isCommand = v == MCP_COMMAND }),
    textColumn("URL or command", { it.target }, { r, v -> r.target = v.trim() }, problem = { if (it.target.isBlank()) "Required" else null }),
    summaryColumn("Arguments", { if (it.isCommand) it.args.joinToString(" ") else "" }),
)
