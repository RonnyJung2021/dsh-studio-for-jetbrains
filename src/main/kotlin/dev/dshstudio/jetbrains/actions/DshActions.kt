package dev.dshstudio.jetbrains.actions

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.ide.BrowserUtil
import java.awt.datatransfer.StringSelection
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import dev.dshstudio.jetbrains.DshConstants
import dev.dshstudio.jetbrains.DshMessages
import dev.dshstudio.jetbrains.DshScope
import dev.dshstudio.jetbrains.editor.DshPanelVirtualFile
import dev.dshstudio.jetbrains.engine.DshJson
import dev.dshstudio.jetbrains.host.DshPaths
import dev.dshstudio.jetbrains.log.DshLogLevel
import dev.dshstudio.jetbrains.log.DshLogService
import dev.dshstudio.jetbrains.session.DshPageError
import dev.dshstudio.jetbrains.session.DshSessionService
import dev.dshstudio.jetbrains.settings.DshSettingsConfigurable
import dev.dshstudio.jetbrains.session.DshState
import dev.dshstudio.jetbrains.ui.DshDoctor
import dev.dshstudio.jetbrains.ui.DshDoctorDialog
import dev.dshstudio.jetbrains.ui.DshNotifications

/** Menu label is set from the bundle at construction; the XML text is only a placeholder. */
abstract class DshLabeledAction(private val labelKey: String) : AnAction() {
    init {
        templatePresentation.text = DshMessages.get(labelKey)
    }
}

class DshOpenPanelAction : DshLabeledAction("action.open") {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        project.service<DshSessionService>().openPanel()
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null
    }
}

class DshStartAction : DshLabeledAction("action.start") {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun actionPerformed(e: AnActionEvent) {
        e.project?.service<DshSessionService>()?.start()
    }

    override fun update(e: AnActionEvent) {
        val session = e.project?.service<DshSessionService>()
        e.presentation.isEnabled = session != null &&
            session.state != DshState.STARTING &&
            session.state != DshState.STOPPING &&
            session.state != DshState.READY
    }
}

class DshStopAction : DshLabeledAction("action.stop") {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun actionPerformed(e: AnActionEvent) {
        e.project?.service<DshSessionService>()?.stop()
    }

    override fun update(e: AnActionEvent) {
        val session = e.project?.service<DshSessionService>()
        e.presentation.isEnabled = session != null &&
            session.state != DshState.IDLE &&
            session.state != DshState.STOPPING
    }
}

class DshRestartAction : DshLabeledAction("action.restart") {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun actionPerformed(e: AnActionEvent) {
        e.project?.service<DshSessionService>()?.restart()
    }

    override fun update(e: AnActionEvent) {
        val session = e.project?.service<DshSessionService>()
        e.presentation.isEnabled = session != null && session.state != DshState.STOPPING
    }
}

class DshReloadAction : DshLabeledAction("action.reload") {
    override fun actionPerformed(e: AnActionEvent) {
        e.project?.service<DshSessionService>()?.reload()
    }
}

/** Must use the token URL: the system browser has no cookie and a bare loopback URL returns 401. */
class DshOpenExternalAction : DshLabeledAction("action.openExternal") {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val session = project.service<DshSessionService>()
        // Also reachable from the failure card, so require only an address and a token, not READY.
        if (session.port <= 0) {
            DshNotifications.warn(project, "notice.noPageAddress")
            return
        }
        // The token appears only once at startup; without it the system browser cannot authenticate.
        val tokenUrl = session.tokenUrl
        if (tokenUrl.isEmpty()) {
            DshNotifications.warn(project, "notice.noToken")
            return
        }
        project.service<DshLogService>().append(
            DshLogLevel.INFO,
            DshScope.HOST,
            "[host] open in browser port=" + session.port,
        )
        BrowserUtil.browse(tokenUrl)
    }
}

class DshShowLogsAction : DshLabeledAction("action.showLogs") {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        project.service<DshSessionService>().showToolWindow(DshConstants.LOG_TOOL_WINDOW_ID)
    }
}

class DshDiagnoseAction : DshLabeledAction("action.diagnose") {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val report = DshDoctor.report(project)
        project.service<DshLogService>().append(DshLogLevel.INFO, DshScope.DOCTOR, "[doctor]\n$report")
        DshDoctorDialog.show(project, report)
    }
}

class DshRecheckAction : DshLabeledAction("panel.button.recheck") {
    override fun actionPerformed(e: AnActionEvent) {
        e.project?.service<DshSessionService>()?.recheck()
    }
}

class DshOpenNodeSiteAction : DshLabeledAction("panel.button.nodeSite") {
    override fun actionPerformed(e: AnActionEvent) {
        BrowserUtil.browse("https://nodejs.org/en/download")
    }
}

/** The install command is copied, never executed; the user runs it. */
class DshCopyInstallCommandAction : DshLabeledAction("panel.button.copyCommand") {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        CopyPasteManager.getInstance().setContents(StringSelection(DshMessages.get("panel.installCommand")))
        DshNotifications.info(project, "panel.copy.ok")
    }
}

class DshOpenSettingsAction : DshLabeledAction("panel.button.settings") {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        ShowSettingsUtil.getInstance().showSettingsDialog(project, DshSettingsConfigurable::class.java)
    }
}

/** Shared base for the add-reference actions; visible only when the channel and method are available. */
abstract class DshAddReferenceAction : DshLabeledAction {
    constructor(labelKey: String) : super(labelKey)

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    protected abstract fun extraVisible(session: DshSessionService): Boolean

    protected abstract fun noticeKey(): String

    protected abstract fun newSession(): Boolean

    override fun update(e: AnActionEvent) {
        val project = e.project
        val session = project?.service<DshSessionService>()
        // The DSH panel file is not a referenceable file.
        if (e.getData(CommonDataKeys.VIRTUAL_FILE) is DshPanelVirtualFile) {
            e.presentation.isVisible = false
            e.presentation.isEnabled = false
            return
        }
        val visible = project != null && session != null && session.canInsertReferences && extraVisible(session)
        e.presentation.isVisible = visible
        e.presentation.isEnabled = visible
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val targets = DshTargets.collect(project, e)
        if (targets.size() == 0) {
            DshNotifications.warn(project, "notice.nothingSelected")
            return
        }
        val session = project.service<DshSessionService>()
        val forceNew = newSession()
        project.service<DshLogService>().append(
            DshLogLevel.INFO,
            DshScope.ADD,
            "[add] " + targets.size() + " target(s) newSession=" + forceNew,
        )
        val entry = entryOf(e.place)
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val result = session.addReferences(targets, forceNew, entry)
                ApplicationManager.getApplication().invokeLater {
                    session.showPanel()
                    if (result.added > 0) {
                        DshNotifications.info(project, if (forceNew) "notice.addedToNew" else "notice.added", result.added.toString())
                    }
                    if (result.created) DshNotifications.info(project, "notice.created")
                    if (result.skipped > 0) DshNotifications.info(project, "notice.skipped", result.skipped.toString())
                }
            } catch (error: Exception) {
                val reason = (error.cause as? DshPageError)?.message
                    ?: error.cause?.message
                    ?: error.message
                    ?: ""
                ApplicationManager.getApplication().invokeLater {
                    DshNotifications.warn(project, "notice.addFailed", reason)
                }
            }
        }
    }
}

/** Maps the action place to an analytics entry; unknown places map to `other`. */
private fun entryOf(place: String?): String = when (place) {
    "EditorPopupMenu", "EditorTabPopupMenu" -> "editor_context_menu"
    "ProjectViewPopupMenu" -> "explorer_context_menu"
    else -> "other"
}

class DshAddToSessionAction : DshAddReferenceAction("action.addToSession") {
    override fun extraVisible(session: DshSessionService): Boolean = true
    override fun noticeKey(): String = "notice.added"
    override fun newSession(): Boolean = false
}

class DshAddToNewSessionAction : DshAddReferenceAction("action.addToNewSession") {
    override fun extraVisible(session: DshSessionService): Boolean = session.canCreateSession
    override fun noticeKey(): String = "notice.addedToNew"
    override fun newSession(): Boolean = true
}

/** Collects targets in the user's selection order, falling back to the editor manager's selected files. */
object DshTargets {

    fun collect(project: Project, event: AnActionEvent): JsonArray {
        val files = LinkedHashSet<VirtualFile>()
        event.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)?.forEach { files.add(it) }
        event.getData(CommonDataKeys.VIRTUAL_FILE)?.let { files.add(it) }
        event.getData(CommonDataKeys.PSI_FILE)?.let { psi -> psi.virtualFile?.let { files.add(it) } }

        val resolved = if (files.isEmpty()) {
            FileEditorManager.getInstance(project).selectedFiles.toList()
        } else {
            files.toList()
        }

        val result = JsonArray()
        val seen = LinkedHashSet<String>()
        for (file in resolved) {
            if (!file.isValid) continue
            if (file is DshPanelVirtualFile) continue
            val target = targetOf(project, file) ?: continue
            val path = DshJson.stringOrNull(target.get("path")) ?: continue
            val kind = DshJson.stringOrNull(target.get("kind")) ?: continue
            val startLine = DshJson.intOrNull(target.get("startLine")) ?: 0
            val endLine = DshJson.intOrNull(target.get("endLine")) ?: 0
            val key = dedupKey(kind, path, startLine, endLine)
            if (!seen.add(key)) continue
            result.add(target)
        }
        return result
    }

    /** Dedupes on the real path so macOS `/private/var` and `/var` collapse; falls back to the protocol path. */
    private fun dedupKey(kind: String, protocolPath: String, startLine: Int, endLine: Int): String {
        val canonical = runCatching {
            val native = DshPaths.protocolToLocal(protocolPath)
            DshPaths.localToProtocol(java.nio.file.Paths.get(native).toRealPath().toString())
        }.getOrDefault(protocolPath)
        return kind + "|" + canonical + "|" + startLine + "|" + endLine
    }

    private fun targetOf(project: Project, file: VirtualFile): JsonObject? {
        val path = DshPaths.localToProtocol(file.path)
        if (file.isDirectory) {
            return JsonObject().apply {
                addProperty("kind", "folder")
                addProperty("path", path)
            }
        }
        val range = rangeOf(project, file, path)
        if (range != null) return range
        return JsonObject().apply {
            addProperty("kind", "file")
            addProperty("path", path)
        }
    }

    /** Line numbers are 1-based; this is the only place the 0-based IDE offsets are converted. */
    private fun rangeOf(project: Project, file: VirtualFile, protocolPath: String): JsonObject? {
        val editors = FileEditorManager.getInstance(project).getAllEditors(file)
        for (fileEditor in editors) {
            val editor = (fileEditor as? TextEditor)?.editor ?: continue
            val selection = editor.selectionModel
            if (!selection.hasSelection()) continue
            val document = editor.document
            val length = document.textLength
            val start = selection.selectionStart.coerceIn(0, length)
            val end = selection.selectionEnd.coerceIn(0, length)
            if (start == end) continue
            val startLine = document.getLineNumber(start) + 1
            val endLine = document.getLineNumber(end) + 1
            val startColumn = start - document.getLineStartOffset(startLine - 1) + 1
            val endColumn = end - document.getLineStartOffset(endLine - 1) + 1
            return JsonObject().apply {
                addProperty("kind", "range")
                addProperty("path", protocolPath)
                addProperty("startLine", startLine)
                addProperty("startColumn", startColumn)
                addProperty("endLine", endLine)
                addProperty("endColumn", endColumn)
            }
        }
        return null
    }
}
