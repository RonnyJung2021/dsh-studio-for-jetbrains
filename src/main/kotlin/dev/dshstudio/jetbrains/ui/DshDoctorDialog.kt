package dev.dshstudio.jetbrains.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.WindowManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.dshstudio.jetbrains.DshMessages
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Font
import javax.swing.JDialog
import javax.swing.JPanel
import javax.swing.JTextArea

/** Read-only report in a selectable text area so the text can be copied. */
object DshDoctorDialog {

    fun show(project: Project, report: String) {
        val area = JTextArea(report)
        area.isEditable = false
        area.lineWrap = false
        area.font = Font(Font.MONOSPACED, Font.PLAIN, UIUtil.getLabelFont().size)
        area.border = JBUI.Borders.empty(8)
        area.caretPosition = 0

        val hint = JBLabel(DshMessages.get("dialog.doctor.hint"))
        hint.border = JBUI.Borders.empty(8, 8, 0, 8)

        val content = JPanel(BorderLayout())
        content.add(hint, BorderLayout.NORTH)
        content.add(JBScrollPane(area), BorderLayout.CENTER)

        val dialog = JDialog(WindowManager.getInstance().getFrame(project), DshMessages.get("dialog.doctor.title"), false)
        dialog.contentPane = content
        dialog.size = Dimension(820, 420)
        dialog.setLocationRelativeTo(null)
        dialog.isVisible = true
    }
}
