package dev.aigw.sandbox.ui.envsetup

import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.DocumentAdapter
import dev.aigw.sandbox.sbx.envfile.EnvDoc
import dev.aigw.sandbox.sbx.envfile.YPath
import javax.swing.event.DocumentEvent
import javax.swing.text.JTextComponent

/* Controls bound to one key of an EnvDoc: they write on user change only, so untouched keys stay as loaded. */

internal const val INHERIT = "Inherit"
private const val ON = "On"
private const val OFF = "Off"

/** [first] (Inherit or Default: not written) / On / Off. A loaded non-boolean value shows as an extra item. */
internal fun triCombo(doc: EnvDoc, path: YPath, first: String, beforeWrite: () -> Unit, changed: () -> Unit): ComboBox<String> {
    val value = doc.get(*path.toTypedArray())
    val other = value?.takeIf { it !is Boolean }?.toString()
    val items = listOfNotNull(first, ON, OFF, other)
    return ComboBox(items.toTypedArray()).apply {
        selectedItem = when (value) {
            true -> ON
            false -> OFF
            null -> first
            else -> other
        }
        addActionListener {
            when (selectedItem) {
                first -> doc.remove(path)
                ON -> { beforeWrite(); doc.set(path, true) }
                OFF -> { beforeWrite(); doc.set(path, false) }
            }
            changed()
        }
    }
}

/** [first] (Default/Inherit: removes the key), then the documented [values], plus a loaded value not among them. */
internal fun choiceCombo(doc: EnvDoc, path: YPath, values: List<String>, first: String, changed: () -> Unit): ComboBox<String> {
    val current = doc.get(*path.toTypedArray())?.toString()
    val items = listOf(first) + values + listOfNotNull(current?.takeIf { it !in values })
    return ComboBox(items.toTypedArray()).apply {
        selectedItem = current ?: first
        addActionListener {
            val v = selectedItem as String
            if (v == first) doc.remove(path) else doc.set(path, v)
            changed()
        }
    }
}

internal fun JTextComponent.onTextChange(block: (String) -> Unit) {
    document.addDocumentListener(object : DocumentAdapter() {
        override fun textChanged(e: DocumentEvent) = block(text)
    })
}

/** Editable combo: reacts to picks and to typing. */
internal fun ComboBox<String>.onComboTextChange(block: (String) -> Unit) {
    addActionListener { block((editor?.item ?: selectedItem)?.toString().orEmpty()) }
    (editor?.editorComponent as? JTextComponent)?.onTextChange(block)
}
