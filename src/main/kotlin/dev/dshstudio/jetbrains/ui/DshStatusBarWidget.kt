package dev.dshstudio.jetbrains.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.CustomStatusBarWidget
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.util.ui.JBUI
import dev.dshstudio.jetbrains.DshConstants
import dev.dshstudio.jetbrains.DshMessages
import dev.dshstudio.jetbrains.session.DshSessionService
import dev.dshstudio.jetbrains.session.DshState
import dev.dshstudio.jetbrains.settings.DshSettings
import kotlinx.coroutines.CoroutineScope
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JLabel

/**
 * Always-visible status bar widget: state icon, optional shared/unresponsive
 * suffix, and the project name in the tooltip. Repaints only on state changes.
 */
class DshStatusBarWidgetFactory : StatusBarWidgetFactory {

    override fun getId(): String = DshConstants.STATUS_WIDGET_ID

    override fun getDisplayName(): String = DshMessages.get("toolwindow.dsh")

    override fun isAvailable(project: Project): Boolean = TrustedProjects.isProjectTrusted(project)

    override fun createWidget(project: Project): StatusBarWidget = DshStatusBarWidget(project)

    override fun createWidget(project: Project, scope: CoroutineScope): StatusBarWidget = DshStatusBarWidget(project)

    override fun disposeWidget(widget: StatusBarWidget) = widget.dispose()

    override fun canBeEnabledOn(statusBar: StatusBar): Boolean = true
}

class DshStatusBarWidget(private val project: Project) : CustomStatusBarWidget {

    private var label: JLabel? = null
    private var statusBar: StatusBar? = null

    private val sessionListener: () -> Unit = { render() }
    private val settingsListener: () -> Unit = { render() }

    override fun ID(): String = DshConstants.STATUS_WIDGET_ID

    override fun getComponent(): JComponent {
        val existing = label
        if (existing != null) return existing
        val created = JLabel()
        created.border = JBUI.Borders.empty(0, 6)
        created.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val action = ActionManager.getInstance().getAction("Dsh.OpenPanel") ?: return
                val context: DataContext = object : DataContext {
                    override fun getData(dataId: String): Any? =
                        if (CommonDataKeys.PROJECT.name == dataId) project else null
                }
                action.actionPerformed(AnActionEvent.createFromAnAction(action, null, "DshStatus", context))
            }
        })
        label = created
        render()
        return created
    }

    override fun install(statusBar: StatusBar) {
        this.statusBar = statusBar
        project.service<DshSessionService>().addListener(sessionListener)
        DshSettings.getInstance().addListener(settingsListener)
        render()
    }

    override fun dispose() {
        project.service<DshSessionService>().removeListener(sessionListener)
        DshSettings.getInstance().removeListener(settingsListener)
        statusBar = null
        label?.removeAll()
        label = null
    }

    private fun render() {
        val target = label ?: return
        val session = project.service<DshSessionService>()
        val state = session.state
        var text = DshConstants.BADGE_PREFIX
        if (state == DshState.READY && session.shared) {
            text += " · " + DshMessages.get("badge.reused")
        }
        if (state == DshState.READY && !session.pageAnnounced) {
            text += " · " + DshMessages.get("badge.unresponsive")
        }
        target.text = text
        target.icon = iconFor(state)
        target.toolTipText = text + " · " + project.name + " · " + shortcut(state)
        statusBar?.updateWidget(DshConstants.STATUS_WIDGET_ID)
    }

    private fun shortcut(state: DshState): String = when (state) {
        DshState.IDLE -> DshMessages.get("badge.idle")
        DshState.STARTING -> DshMessages.get("badge.starting")
        DshState.READY -> DshMessages.get("badge.ready")
        DshState.FAILED -> DshMessages.get("badge.failed")
        DshState.STOPPING -> DshMessages.get("badge.stopping")
    }

    private fun iconFor(state: DshState): Icon = when (state) {
        DshState.STARTING, DshState.STOPPING -> AllIcons.Actions.Refresh
        DshState.READY -> AllIcons.General.InspectionsOK
        DshState.FAILED -> AllIcons.General.Error
        DshState.IDLE -> AllIcons.General.Warning
    }

}
