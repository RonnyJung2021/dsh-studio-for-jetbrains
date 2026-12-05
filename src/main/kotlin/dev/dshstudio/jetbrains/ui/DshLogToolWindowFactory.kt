package dev.dshstudio.jetbrains.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.dshstudio.jetbrains.DshMessages
import dev.dshstudio.jetbrains.log.DshLogService
import java.awt.BorderLayout
import java.awt.Font
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.SwingUtilities

/** Log console in the secondary tool window group; displays the in-memory log only. */
class DshLogToolWindowFactory : ToolWindowFactory {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        toolWindow.title = DshMessages.get("toolwindow.logs")
        val panel = DshLogPanel(project)
        val content = ContentFactory.getInstance().createContent(panel, "", false)
        content.setDisposer(panel)
        toolWindow.contentManager.addContent(content)
    }
}

class DshLogPanel(private val project: Project) : JPanel(BorderLayout()), Disposable {

    private val area = JTextArea()
    private val listener: (String) -> Unit = { line ->
        SwingUtilities.invokeLater {
            area.append(line)
            area.append("\n")
            area.caretPosition = area.document.length
        }
    }

    init {
        border = JBUI.Borders.empty(2)
        area.isEditable = false
        area.lineWrap = true
        area.wrapStyleWord = false
        area.font = Font(Font.MONOSPACED, Font.PLAIN, UIUtil.getLabelFont().size - 1)
        add(JBScrollPane(area), BorderLayout.CENTER)

        val log = project.service<DshLogService>()
        area.text = log.text()
        log.addListener(listener)
    }

    override fun dispose() {
        project.service<DshLogService>().removeListener(listener)
    }
}
