package dev.aigw.sandbox.ui.envsetup

import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.ComboBoxTableRenderer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.BooleanTableCellEditor
import com.intellij.ui.BooleanTableCellRenderer
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.JBColor
import com.intellij.ui.TableUtil
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.table.TableView
import com.intellij.util.ui.ColumnInfo
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ListTableModel
import com.intellij.util.ui.LocalPathCellEditor
import com.intellij.util.ui.UIUtil
import dev.aigw.sandbox.sbx.envfile.StringRow
import dev.aigw.sandbox.sbx.envfile.isRefOrInt
import dev.aigw.sandbox.ui.AigwNotifications
import java.awt.Component
import java.awt.event.ActionListener
import java.awt.event.MouseEvent
import java.nio.file.Path
import javax.swing.DefaultCellEditor
import javax.swing.JComponent
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.TableCellEditor
import javax.swing.table.TableCellRenderer

/**
 * A [TableView] in a [ToolbarDecorator] (add, remove, move up/down, plus edit when [editRow] is set), like the IDE's
 * environment-variable and port-binding tables. [onChange] runs after every user change (cell edit, add, remove,
 * move, edit dialog), not when [rows] is assigned. With [editOnAdd], Add opens [editRow] first and adds the row on OK.
 */
class RowTable<T>(
    private val project: Project,
    columns: List<ColumnInfo<T, *>>,
    private val newRow: () -> T,
    private val editRow: ((T) -> Boolean)? = null,
    private val editOnAdd: Boolean = false,
    visibleRows: Int = 4,
) {
    private val model = ListTableModel<T>(columns.toTypedArray(), ArrayList()).apply { isSortable = false }
    val table: TableView<T> = TableView(model).apply {
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        putClientProperty("terminateEditOnFocusLost", true)
        setShowGrid(false)
        emptyText.text = "Nothing added"
    }
    var onChange: () -> Unit = {}
    private var muted = false

    init {
        model.addTableModelListener { if (!muted) onChange() }
        if (editRow != null) {
            object : DoubleClickListener() {
                override fun onDoubleClick(event: MouseEvent): Boolean {
                    val row = table.rowAtPoint(event.point)
                    val col = table.columnAtPoint(event.point)
                    if (row < 0 || col < 0 || table.isCellEditable(row, col)) return false
                    guard("Edit") { edit() }
                    return true
                }
            }.installOn(table)
        }
    }

    val component: JComponent = ToolbarDecorator.createDecorator(table)
        .setAddAction { guard("Add") { add() } }
        .apply { if (editRow != null) setEditAction { guard("Edit") { edit() } } }
        .setVisibleRowCount(visibleRows)
        .createPanel()

    var rows: List<T>
        get() = model.items.toList()
        set(value) {
            muted = true
            try { model.items = ArrayList(value) } finally { muted = false }
        }

    fun stopEditing() = TableUtil.stopEditing(table)

    fun setEnabled(enabled: Boolean) {
        stopEditing()
        table.isEnabled = enabled
    }

    private fun add() {
        stopEditing()
        val row = newRow()
        if (editOnAdd && editRow != null && !editRow(row)) return
        model.addRow(row)
        val i = model.rowCount - 1
        table.selectionModel.setSelectionInterval(i, i)
        TableUtil.scrollSelectionToVisible(table)
        if (!editOnAdd) {
            val col = (0 until table.columnCount).firstOrNull { table.isCellEditable(i, it) } ?: return
            if (table.editCellAt(i, col)) table.editorComponent?.requestFocusInWindow()
        }
    }

    private fun edit() {
        val edit = editRow ?: return
        val i = table.selectedRow
        if (i < 0) return
        stopEditing()
        if (edit(model.getItem(i))) model.fireTableRowsUpdated(i, i)
    }

    private fun guard(title: String, block: () -> Unit) = AigwNotifications.guard(project, title, block)
}

/** One-column table for a list of strings (`entrypoint`, `usb`, `enum`, mcp `args`, …). */
class StringListEditor(project: Project, column: String = "Value", visibleRows: Int = 3) {
    private val table = RowTable(
        project, listOf(textColumn<StringRow>(column, { it.value }, { r, v -> r.value = v })), { StringRow() },
        visibleRows = visibleRows,
    )
    val component: JComponent get() = table.component
    var items: List<String>
        get() = table.rows.map { it.value }.filter { it.isNotBlank() }
        set(value) { table.rows = value.map { StringRow(it) } }
    var onChange: () -> Unit
        get() = table.onChange
        set(value) { table.onChange = value }

    fun stopEditing() = table.stopEditing()
    fun setEnabled(enabled: Boolean) = table.setEnabled(enabled)
}

/** Renders text, grey [placeholder] for blank cells, and red text plus a tooltip where [problem] reports one. */
private class CellRenderer<T>(
    private val problem: ((T) -> String?)?,
    private val placeholder: String?,
    private val editable: (T) -> Boolean,
) : DefaultTableCellRenderer() {
    override fun getTableCellRendererComponent(
        table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int,
    ): Component {
        val text = value?.toString().orEmpty()
        val showPlaceholder = text.isEmpty() && placeholder != null
        super.getTableCellRendererComponent(table, if (showPlaceholder) placeholder else text, isSelected, hasFocus, row, column)
        @Suppress("UNCHECKED_CAST")
        val item = (table as TableView<T>).getRow(row)
        val message = problem?.invoke(item)
        toolTipText = message
        if (!isSelected) {
            foreground = when {
                message != null -> JBColor.RED
                showPlaceholder || !editable(item) -> UIUtil.getContextHelpForeground()
                else -> table.foreground
            }
        }
        return this
    }
}

private open class StringColumn<T>(
    name: String,
    private val get: (T) -> String,
    private val set: (T, String) -> Unit,
    problem: ((T) -> String?)?,
    placeholder: String?,
    private val editable: (T) -> Boolean,
    private val editor: ((T) -> TableCellEditor)?,
) : ColumnInfo<T, String>(name) {
    private val renderer = CellRenderer(problem, placeholder, editable)
    override fun valueOf(item: T): String = get(item)
    override fun setValue(item: T, value: String?) = set(item, value.orEmpty())
    override fun isCellEditable(item: T): Boolean = editable(item)
    override fun getRenderer(item: T): TableCellRenderer? = renderer
    override fun getEditor(item: T): TableCellEditor? = editor?.invoke(item)
}

fun <T> textColumn(
    name: String,
    get: (T) -> String,
    set: (T, String) -> Unit,
    problem: ((T) -> String?)? = null,
    placeholder: String? = null,
    editable: (T) -> Boolean = { true },
): ColumnInfo<T, String> = StringColumn(name, get, set, problem, placeholder, editable, null)

/** A read-only summary column; the row's Edit dialog changes the value. */
fun <T> summaryColumn(name: String, get: (T) -> String, placeholder: String? = null): ColumnInfo<T, String> =
    StringColumn(name, get, { _, _ -> }, null, placeholder, { false }, null)

/**
 * A combo column. Non-editable: the IDE's table combo (popup list); a value that isn't in [values] (loaded from a
 * file) is still shown and offered. Editable: a combo that also accepts typed text.
 */
fun <T> comboColumn(
    name: String,
    values: List<String>,
    get: (T) -> String,
    set: (T, String) -> Unit,
    editable: Boolean = false,
): ColumnInfo<T, String> {
    fun choices(item: T) = values.let { v -> get(item).let { cur -> if (cur.isEmpty() || cur in v) v else v + cur } }
    return object : StringColumn<T>(name, get, set, null, null, { true }, { item ->
        if (editable) DefaultCellEditor(ComboBox(choices(item).toTypedArray()).apply { isEditable = true })
        else ComboBoxTableRenderer(choices(item).toTypedArray()).withClickCount(1)
    }) {
        private val comboRenderer = ComboBoxTableRenderer(values.toTypedArray())
        override fun getRenderer(item: T): TableCellRenderer? = if (editable) super.getRenderer(item) else comboRenderer
        override fun getMaxStringValue(): String = (values + name).maxByOrNull { it.length } ?: name
        override fun getAdditionalWidth(): Int = JBUI.scale(24)
    }
}

fun <T> boolColumn(name: String, get: (T) -> Boolean, set: (T, Boolean) -> Unit): ColumnInfo<T, Boolean> =
    object : ColumnInfo<T, Boolean>(name) {
        private val renderer = BooleanTableCellRenderer()
        override fun valueOf(item: T): Boolean = get(item)
        override fun setValue(item: T, value: Boolean?) = set(item, value == true)
        override fun isCellEditable(item: T): Boolean = true
        override fun getColumnClass(): Class<*> = Boolean::class.java
        override fun getRenderer(item: T): TableCellRenderer = renderer
        override fun getEditor(item: T): TableCellEditor = BooleanTableCellEditor()
        override fun getMaxStringValue(): String = name
        override fun getAdditionalWidth(): Int = JBUI.scale(16)
    }

/** Integer (`7`) or `${{ env.args.X }}` text: digits become an Int, anything else stays a String. */
fun parseIntOrRef(text: String): Any? = text.trim().let { t -> if (t.isNotEmpty() && t.all { it.isDigit() }) t.toIntOrNull() ?: t else t }

fun intOrRefProblem(text: String, range: IntRange, required: Boolean): String? {
    val t = text.trim()
    if (t.isEmpty()) return if (required) "Required" else null
    if (isRefOrInt(parseIntOrRef(t), range)) return null
    val bounds = if (range.last == Int.MAX_VALUE) "${range.first} or more" else "${range.first}-${range.last}"
    return "Use a whole number ($bounds) or an argument reference"
}

/**
 * Editable combo listing `${{ env.args.X }}` for the declared args ([refs]); the cell turns red unless it holds an
 * integer in [range] or an argument reference.
 */
fun <T> intOrRefColumn(
    name: String,
    range: IntRange,
    refs: () -> List<String>,
    get: (T) -> String,
    set: (T, String) -> Unit,
    required: Boolean = false,
    placeholder: String? = null,
): ColumnInfo<T, String> = StringColumn(
    name, get, set, { intOrRefProblem(get(it), range, required) }, placeholder, { true },
    { DefaultCellEditor(ComboBox(refs().toTypedArray()).apply { isEditable = true }) },
)

/** Host path text with a browse button; the chosen directory is stored relative to [baseDir] (the env file's folder). */
fun <T> pathColumn(
    name: String,
    project: Project,
    baseDir: () -> Path,
    get: (T) -> String,
    set: (T, String) -> Unit,
): ColumnInfo<T, String> = StringColumn(name, get, set, null, null, { true }, { RelativePathCellEditor(project, baseDir) })

private class RelativePathCellEditor(private val project: Project, private val baseDir: () -> Path) : LocalPathCellEditor(project) {
    init {
        fileChooserDescriptor(FileChooserDescriptorFactory.singleDir())
    }

    override fun createActionListener(table: JTable): ActionListener = ActionListener {
        val field = myComponent.childComponent
        val base = baseDir()
        val start = field.text.trim().takeIf { it.isNotEmpty() }?.let { base.resolve(it).normalize() } ?: base
        val startFile = LocalFileSystem.getInstance().findFileByNioFile(start) ?: LocalFileSystem.getInstance().findFileByNioFile(base)
        FileChooser.chooseFile(fileChooserDescriptor, project, table, startFile) { vf ->
            field.text = relativePath(base, vf.toNioPath())
        }
    }
}

/** [target] relative to [base] with `/` separators (`.` for the same folder); absolute when it can't be relativized. */
fun relativePath(base: Path, target: Path): String = try {
    base.toAbsolutePath().normalize().relativize(target.toAbsolutePath().normalize()).toString().replace('\\', '/').ifEmpty { "." }
} catch (_: IllegalArgumentException) {
    target.toString()
}
