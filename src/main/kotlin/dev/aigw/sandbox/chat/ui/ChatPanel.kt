package dev.aigw.sandbox.chat.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.project.Project
import dev.aigw.sandbox.chat.AssistantTextItem
import dev.aigw.sandbox.chat.ChatItem
import dev.aigw.sandbox.chat.ChatService
import dev.aigw.sandbox.chat.ChatState
import dev.aigw.sandbox.chat.EditedFile
import dev.aigw.sandbox.chat.FileStatus
import dev.aigw.sandbox.chat.ImageData
import dev.aigw.sandbox.chat.ImageItem
import dev.aigw.sandbox.chat.NoticeItem
import dev.aigw.sandbox.chat.ToolItem
import dev.aigw.sandbox.chat.ToolStatus
import dev.aigw.sandbox.chat.TurnEndItem
import dev.aigw.sandbox.chat.UserItem
import dev.aigw.sandbox.chat.ago
import dev.aigw.sandbox.chat.stripMarkdownImages
import dev.aigw.sandbox.sbx.SandboxStatus
import dev.aigw.sandbox.ui.AigwNotifications
import dev.aigw.sandbox.ui.SandboxService
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.intui.markdown.bridge.ProvideMarkdownStyling
import org.jetbrains.jewel.markdown.Markdown
import org.jetbrains.jewel.ui.Orientation
import org.jetbrains.jewel.ui.component.Chip
import org.jetbrains.jewel.ui.component.CircularProgressIndicator
import org.jetbrains.jewel.ui.component.DefaultButton
import org.jetbrains.jewel.ui.component.Divider
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.IconButton
import org.jetbrains.jewel.ui.component.OutlinedButton
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.TextArea
import org.jetbrains.jewel.ui.component.VerticallyScrollableContainer
import org.jetbrains.jewel.ui.icons.AllIconsKeys

/** The chat tab: header (sandbox, model picker, history, New Chat), messages + edited-files sidebar, attachments, input. */
@Composable
internal fun ChatPanel(project: Project, service: ChatService, ide: ChatIdeActions) {
    val state by service.state.collectAsState()
    Column(Modifier.fillMaxSize()) {
        Header(state, onPicker = ide::showModelPicker, onHistory = ide::showHistory, onNewChat = service::newChat)
        Divider(Orientation.Horizontal, Modifier.fillMaxWidth())
        Row(Modifier.weight(1f).fillMaxWidth()) {
            ProvideMarkdownStyling(project) {
                Messages(state, ide, service::openConversation, Modifier.weight(1f).fillMaxHeight())
            }
            if (state.transcript.sessionFiles.isNotEmpty()) {
                Divider(Orientation.Vertical, Modifier.fillMaxHeight())
                EditedSidebar(state.transcript.sessionFiles, ide, Modifier.width(240.dp).fillMaxHeight())
            }
        }
        Divider(Orientation.Horizontal, Modifier.fillMaxWidth())
        when (state.sandboxStatus) {
            SandboxStatus.RUNNING -> InputArea(state, service, ide)
            SandboxStatus.STOPPED -> Blocked("Start the sandbox to chat.", "Start ${state.sandbox}") {
                AigwNotifications.guard(project, "Start ${state.sandbox}") {
                    val sandboxes = SandboxService.getInstance(project)
                    sandboxes.sandboxes.value.firstOrNull { it.name == state.sandbox }?.let { sandboxes.start(it) }
                }
            }
            SandboxStatus.OTHER -> Blocked("The sandbox isn't running.", null) {}
            null -> Blocked("There is no project sandbox yet.", "Create Sandbox") {
                AigwNotifications.guard(project, "Create project sandbox") { SandboxService.getInstance(project).createOrSetup() }
            }
        }
    }
}

@Composable
private fun Header(state: ChatState, onPicker: () -> Unit, onHistory: () -> Unit, onNewChat: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val running = state.sandboxStatus == SandboxStatus.RUNNING
        Text(
            "${if (running) "●" else "○"} ${state.sandbox.ifEmpty { "No sandbox" }}",
            color = if (running) JewelTheme.globalColors.text.normal else JewelTheme.globalColors.text.info,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (state.starting) CircularProgressIndicator()
        OutlinedButton(onClick = onPicker) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(state.pickerLabel, maxLines = 1)
                Icon(AllIconsKeys.General.ChevronDown, contentDescription = null)
            }
        }
        IconButton(onClick = onHistory, enabled = running) {
            Icon(AllIconsKeys.General.History, contentDescription = "Earlier conversations")
        }
        IconButton(onClick = onNewChat) { Icon(AllIconsKeys.General.Add, contentDescription = "New chat") }
    }
}

@Composable
private fun Messages(state: ChatState, ide: ChatIdeActions, onOpen: (String) -> Unit, modifier: Modifier) {
    val items = state.transcript.items
    val listState = rememberLazyListState()
    // The latest user message goes to the top of the view and the reply grows below it, with blank space under the
    // reply until it fills the view. The view doesn't follow the reply beyond that; earlier messages are above.
    val anchor = items.indexOfLast { it is UserItem }
    val anchorKey = items.getOrNull(anchor)?.id
    var bottomPad by remember { mutableIntStateOf(0) }
    LaunchedEffect(state.conversationId, anchorKey) {
        if (anchorKey == null) {
            bottomPad = 0
            return@LaunchedEffect
        }
        // Enough room to scroll the message to the top; trimmed to fit right after.
        bottomPad = maxOf(bottomPad, listState.viewportHeight())
        listState.animateScrollToItem(anchor)
    }
    LaunchedEffect(listState, anchorKey) {
        if (anchorKey == null) return@LaunchedEffect
        snapshotFlow { listState.padBelow(anchorKey) }.collect { pad -> if (pad != null) bottomPad = pad }
    }
    VerticallyScrollableContainer(listState, modifier) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (items.isEmpty() && state.loading) {
                item("loading") {
                    Row(
                        Modifier.padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CircularProgressIndicator()
                        Text("Loading the conversation…", color = JewelTheme.globalColors.text.info)
                    }
                }
            } else if (items.isEmpty()) {
                item("empty") {
                    Text(
                        "Ask Claude about this project. It works in the sandbox; the files it changes show up below each reply and on the right.",
                        color = JewelTheme.globalColors.text.info,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                }
                val recent = state.conversations.filter { it.id != state.conversationId }.take(RECENT_ON_EMPTY)
                if (recent.isNotEmpty()) {
                    item("recent") {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("Recent conversations", fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 2.dp))
                            recent.forEach { c ->
                                Row(
                                    Modifier.fillMaxWidth().clickable { onOpen(c.id) }.padding(vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(AllIconsKeys.General.History, contentDescription = null)
                                    Text(c.title, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                    Text(ago(c.modifiedEpochSec), color = JewelTheme.globalColors.text.info, maxLines = 1)
                                }
                            }
                            if (state.conversations.count { it.id != state.conversationId } > recent.size) {
                                Text(
                                    "All conversations…",
                                    color = JewelTheme.globalColors.text.info,
                                    modifier = Modifier.clickable { ide.showHistory() }.padding(vertical = 3.dp),
                                )
                            }
                        }
                    }
                }
            }
            items(items, key = { it.id }) { item -> ChatRow(item, ide) }
            item("footer") {
                val status = state.transcript.status
                if (state.transcript.busy && status != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CircularProgressIndicator()
                        Text(status, color = JewelTheme.globalColors.text.info, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                } else {
                    Spacer(Modifier.size(4.dp))
                }
            }
            item(BOTTOM_PAD_KEY) {
                Spacer(Modifier.height(with(LocalDensity.current) { bottomPad.toDp() }))
            }
        }
    }
}

private const val BOTTOM_PAD_KEY = "bottom-pad"

private fun LazyListState.viewportHeight() = layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset

/**
 * The blank space (px) the list needs at its end so that item [anchorKey] can sit at the top of the view, or null if
 * that can't be told from what's on screen (the anchor is scrolled out of view): then the space stays as it is.
 * The distance from the anchor to the pad item doesn't depend on the scroll position or on the pad itself.
 */
private fun LazyListState.padBelow(anchorKey: String): Int? {
    val visible = layoutInfo.visibleItemsInfo
    val a = visible.firstOrNull { it.key == anchorKey } ?: return null
    val viewport = viewportHeight()
    val pad = visible.firstOrNull { it.key == BOTTOM_PAD_KEY }
    if (pad != null) return (viewport - (pad.offset - a.offset)).coerceAtLeast(0)
    val last = visible.lastOrNull() ?: return null
    return if (last.offset + last.size - a.offset >= viewport) 0 else null
}

@Composable
private fun ChatRow(item: ChatItem, ide: ChatIdeActions) {
    when (item) {
        is UserItem -> UserBubble(item, ide)
        is AssistantTextItem -> if (item.text.isNotBlank()) {
            Markdown(
                markdown = stripMarkdownImages(item.text),
                modifier = Modifier.fillMaxWidth(),
                selectable = true,
                onUrlClick = { BrowserUtil.browse(it) },
            )
        }
        is ToolItem -> ToolRow(item)
        is ImageItem -> ImageRow(item, ide)
        is TurnEndItem -> TurnFooter(item, ide)
        is NoticeItem -> Text(
            item.text,
            color = if (item.isError) JewelTheme.globalColors.text.error else JewelTheme.globalColors.text.info,
        )
    }
}

/** The user's message: a box on the right, as wide as its text up to 85% of the panel. Claude's replies stay unboxed. */
@Composable
private fun UserBubble(item: UserItem, ide: ChatIdeActions) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        val bubbleMaxWidth = maxWidth * 0.85f
        val shape = RoundedCornerShape(10.dp)
        // Tinted with the accent (focus ring) color: grey on grey was hard to tell from the replies. Translucent, so it
        // works on light and dark themes alike.
        val accent = JewelTheme.globalColors.outlines.focused
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            Column(
                Modifier.widthIn(max = bubbleMaxWidth)
                    .background(accent.copy(alpha = 0.16f), shape)
                    .border(1.dp, accent.copy(alpha = 0.5f), shape)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (item.text.isNotEmpty()) Text(item.text)
                if (item.attachments.isNotEmpty()) {
                    Text("Attached: ${item.attachments.joinToString(", ")}", color = JewelTheme.globalColors.text.info)
                }
                item.images.forEach { img -> ImageView(img, ide, 240) }
            }
        }
    }
}

@Composable
private fun ToolRow(item: ToolItem) {
    var expanded by rememberSaveable(item.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().clickable(enabled = item.output != null) { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            when (item.status) {
                ToolStatus.RUNNING -> CircularProgressIndicator()
                ToolStatus.DONE -> Icon(AllIconsKeys.Actions.Checked, contentDescription = "Done")
                ToolStatus.FAILED -> Icon(AllIconsKeys.General.Error, contentDescription = "Failed")
            }
            Text(item.name, fontWeight = FontWeight.Bold)
            Text(item.summary, color = JewelTheme.globalColors.text.info, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (expanded && item.output != null) {
            Text(
                item.output.ifBlank { "(no output)" },
                fontFamily = FontFamily.Monospace,
                color = JewelTheme.globalColors.text.info,
                modifier = Modifier.padding(start = 22.dp, top = 2.dp).heightIn(max = 240.dp),
            )
        }
    }
}

@Composable
private fun ImageRow(item: ImageItem, ide: ChatIdeActions) {
    val img = item.image
    when {
        img != null -> ImageView(img, ide, 480)
        item.error != null -> Text("Image ${item.sandboxPath.orEmpty()}: ${item.error}", color = JewelTheme.globalColors.text.error)
        else -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CircularProgressIndicator()
            Text("Loading ${item.sandboxPath.orEmpty()}…", color = JewelTheme.globalColors.text.info)
        }
    }
}

@Composable
private fun ImageView(img: ImageData, ide: ChatIdeActions, maxWidth: Int) {
    val bitmap: ImageBitmap? = remember(img) {
        runCatching { org.jetbrains.skia.Image.makeFromEncoded(img.bytes).toComposeImageBitmap() }.getOrNull()
    }
    if (bitmap == null) {
        Text("(image could not be decoded)", color = JewelTheme.globalColors.text.info)
        return
    }
    Image(
        bitmap = bitmap,
        contentDescription = "Image",
        modifier = Modifier.widthIn(max = maxWidth.dp).heightIn(max = 360.dp)
            .border(1.dp, JewelTheme.globalColors.borders.normal)
            .clickable { ide.openImage(img) },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TurnFooter(item: TurnEndItem, ide: ChatIdeActions) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        item.error?.let { Text(it, color = JewelTheme.globalColors.text.error) }
        if (item.files.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                item.files.forEach { f ->
                    Chip(onClick = { if (item.filesConfirmed) ide.showDiff(f, "turn ${item.turn}") else ide.openLocal(f.path) }) {
                        Text("${f.path.substringAfterLast('/')}  ${f.status.badge}", maxLines = 1)
                    }
                }
            }
        }
        val meta = buildList {
            if (item.files.isNotEmpty() && !item.filesConfirmed) add("checking changes…")
            item.costUsd?.let { add("$" + "%.4f".format(it)) }
        }
        if (meta.isNotEmpty()) Text(meta.joinToString(" · "), color = JewelTheme.globalColors.text.info)
        Divider(Orientation.Horizontal, Modifier.fillMaxWidth().padding(top = 2.dp))
    }
}

@Composable
private fun EditedSidebar(files: List<EditedFile>, ide: ChatIdeActions, modifier: Modifier) {
    Column(modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Edited in this chat (${files.size})", fontWeight = FontWeight.Bold)
        Text("Click: diff since the chat started", color = JewelTheme.globalColors.text.info)
        VerticallyScrollableContainer(Modifier.weight(1f).fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                files.forEach { f ->
                    Row(
                        Modifier.fillMaxWidth().clickable { ide.showDiff(f, "this chat") }.padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(f.status.badge, color = badgeColor(f.status), fontWeight = FontWeight.Bold)
                        Column(Modifier.weight(1f)) {
                            Text(f.path.substringAfterLast('/'), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val dir = f.path.substringBeforeLast('/', "")
                            if (dir.isNotEmpty()) {
                                Text(dir, color = JewelTheme.globalColors.text.info, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        IconButton(onClick = { ide.openLocal(f.path) }) {
                            Icon(AllIconsKeys.Actions.Edit, contentDescription = "Open local file")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun badgeColor(s: FileStatus) = when (s) {
    FileStatus.ADDED -> JewelTheme.globalColors.text.info
    FileStatus.DELETED -> JewelTheme.globalColors.text.error
    FileStatus.MODIFIED, FileStatus.PENDING -> JewelTheme.globalColors.text.normal
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
private fun InputArea(state: ChatState, service: ChatService, ide: ChatIdeActions) {
    val input = rememberTextFieldState()
    val busy = state.transcript.busy
    fun submit() {
        val text = input.text.toString()
        if (!state.canSend || (text.isBlank() && state.attachments.isEmpty())) return
        service.send(text)
        input.clearText()
    }
    Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (state.attachments.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                state.attachments.forEach { a ->
                    Chip(onClick = { service.removeAttachment(a.path) }) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(if (a.isImage) AllIconsKeys.FileTypes.Image else AllIconsKeys.FileTypes.Text, contentDescription = null)
                            Text(a.name + if (a.hasLocalChanges) " (local copy)" else "", maxLines = 1)
                            Icon(AllIconsKeys.Actions.Close, contentDescription = "Remove")
                        }
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            IconButton(onClick = ide::showAttachMenu) { Icon(AllIconsKeys.General.Add, contentDescription = "Attach files") }
            TextArea(
                state = input,
                modifier = Modifier.weight(1f).heightIn(min = 44.dp, max = 180.dp).onPreviewKeyEvent { e ->
                    if (e.type == KeyEventType.KeyDown && e.key == Key.Enter && !e.isShiftPressed) {
                        submit()
                        true
                    } else {
                        false
                    }
                },
                lineLimits = TextFieldLineLimits.MultiLine(),
                placeholder = { Text(if (busy) "Claude is working… (Stop to interrupt)" else "Ask Claude…  (Enter to send, Shift+Enter for a new line)") },
            )
            if (busy) {
                IconButton(onClick = service::interrupt) { Icon(AllIconsKeys.Actions.Suspend, contentDescription = "Stop") }
            } else {
                IconButton(onClick = ::submit, enabled = state.canSend) { Icon(AllIconsKeys.Actions.Execute, contentDescription = "Send") }
            }
        }
    }
}

@Composable
private fun Blocked(message: String, action: String?, onAction: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(message, color = JewelTheme.globalColors.text.info, modifier = Modifier.weight(1f))
        if (action != null) DefaultButton(onClick = onAction) { Text(action) }
    }
}

private const val RECENT_ON_EMPTY = 5
