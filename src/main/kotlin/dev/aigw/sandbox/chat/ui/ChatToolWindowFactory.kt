package dev.aigw.sandbox.chat.ui

import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import dev.aigw.sandbox.chat.ChatService
import org.jetbrains.jewel.bridge.addComposeTab

/** The "AIGW Chat" tool window: a Jewel (Compose) chat with Claude in the project sandbox. */
class ChatToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val service = ChatService.getInstance(project)
        val ide = ChatIdeActions(project, service)
        toolWindow.addComposeTab("Chat") { ChatPanel(project, service, ide) }
        service.opened()
    }

    companion object {
        const val ID = "AIGW Chat"

        /** Shows the chat window (EDT). */
        fun show(project: Project) {
            ToolWindowManager.getInstance(project).getToolWindow(ID)?.activate(null)
        }
    }
}
