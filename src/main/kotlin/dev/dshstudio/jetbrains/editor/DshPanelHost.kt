package dev.dshstudio.jetbrains.editor

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import dev.dshstudio.jetbrains.DshScope
import dev.dshstudio.jetbrains.log.DshLogLevel
import dev.dshstudio.jetbrains.log.DshLogService
import dev.dshstudio.jetbrains.session.DshSessionService
import dev.dshstudio.jetbrains.session.DshState
import dev.dshstudio.jetbrains.ui.DshNotifications
import dev.dshstudio.jetbrains.ui.DshPanel
import javax.swing.JComponent

/**
 * One long-lived panel per project; a tab is only a view, so closing it detaches
 * the panel without disposing the browser.
 */
class DshPanelHost(private val project: Project) : Disposable {

    private val session = project.service<DshSessionService>()

    val file = DshPanelVirtualFile()

    private var panel: DshPanel? = null
    private var owner: DshPanelFileEditor? = null

    /** Opens or focuses the tab and starts the engine when idle or failed. */
    fun open() {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            // Untrusted projects get neither a panel nor an engine.
            if (!TrustedProjects.isProjectTrusted(project)) {
                project.service<DshLogService>().append(
                    DshLogLevel.WARN,
                    DshScope.SHARE,
                    "[trust] open refused: the project is not trusted",
                )
                DshNotifications.warn(project, "notice.untrusted")
                return@invokeLater
            }
            val manager = FileEditorManager.getInstance(project)
            manager.openFile(file, true)
            (manager.getSelectedEditor(file) as? DshPanelFileEditor)?.let { showIn(it) }
            when (session.state) {
                DshState.IDLE, DshState.FAILED -> session.start()
                else -> Unit
            }
        }
    }

    fun showIn(editor: DshPanelFileEditor) {
        if (owner === editor) return
        if (!TrustedProjects.isProjectTrusted(project)) {
            editor.showPlaceholder()
            return
        }
        val created = ensurePanel()
        val previous = owner
        owner = editor
        previous?.showPlaceholder()
        editor.attachPanel(created)
    }

    fun detach(editor: DshPanelFileEditor) {
        if (owner !== editor) return
        editor.showPlaceholder()
        owner = null
    }

    fun focusTarget(editor: DshPanelFileEditor): JComponent? =
        if (owner === editor) panel?.focusTarget() else null

    private fun ensurePanel(): DshPanel {
        val existing = panel
        if (existing != null) {
            ensureLoaded(existing)
            return existing
        }
        val created = DshPanel(project, session)
        panel = created
        session.attachPanel(created)
        ensureLoaded(created)
        return created
    }

    /** Loads the page when the session is already ready and no page has started. */
    private fun ensureLoaded(target: DshPanel) {
        when (session.state) {
            DshState.READY -> if (!target.hasPageStarted()) target.onSessionReady(reload = false)
            DshState.IDLE, DshState.FAILED -> session.start()
            else -> Unit
        }
    }

    override fun dispose() {
        val current = panel
        panel = null
        owner = null
        current?.dispose()
    }

    fun releasePanel() {
        val current = panel
        panel = null
        owner?.showPlaceholder()
        owner = null
        current?.dispose()
    }
}
