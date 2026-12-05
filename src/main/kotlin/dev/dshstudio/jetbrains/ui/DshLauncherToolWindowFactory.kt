package dev.dshstudio.jetbrains.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.ui.content.ContentFactory
import dev.dshstudio.jetbrains.DshConstants
import dev.dshstudio.jetbrains.DshMessages
import dev.dshstudio.jetbrains.editor.DshPanelHost
import javax.swing.JPanel

/**
 * Right-stripe entry point. The panel stays an editor tab, so the stripe button
 * only forwards to [DshPanelHost.open] and dismisses the window it was given.
 * `createToolWindowContent` runs once per project; the listener re-arms the click.
 */
class DshLauncherToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        toolWindow.title = DshMessages.get("toolwindow.dsh")
        // One empty content: the platform treats a window without content as broken.
        toolWindow.contentManager.addContent(
            ContentFactory.getInstance().createContent(JPanel(), "", false),
        )
        project.messageBus.connect(project).subscribe(
            ToolWindowManagerListener.TOPIC,
            object : ToolWindowManagerListener {
                override fun toolWindowShown(toolWindow: ToolWindow) {
                    if (toolWindow.id == DshConstants.LAUNCHER_TOOL_WINDOW_ID) launch(project, toolWindow)
                }
            },
        )
        launch(project, toolWindow)
    }

    /** Opening the panel selects its tab and starts the engine; the stripe window then hides. */
    private fun launch(project: Project, toolWindow: ToolWindow) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            project.service<DshPanelHost>().open()
            toolWindow.hide()
        }
    }
}
