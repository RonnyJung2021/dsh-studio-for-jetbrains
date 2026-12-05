package dev.dshstudio.jetbrains.host

import com.google.gson.JsonObject
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import dev.dshstudio.jetbrains.DshMessages
import dev.dshstudio.jetbrains.DshMethods
import dev.dshstudio.jetbrains.DshScope
import dev.dshstudio.jetbrains.engine.DshJson
import dev.dshstudio.jetbrains.log.DshLogLevel
import dev.dshstudio.jetbrains.log.DshLogService
import dev.dshstudio.jetbrains.platform.Platform
import dev.dshstudio.jetbrains.platform.PlatformOps
import dev.dshstudio.jetbrains.settings.DshSettings
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class DshHostHandlers(private val project: Project) {

    private val log = project.service<DshLogService>()

    fun handlers(): Map<String, (JsonObject) -> JsonObject> = mapOf(
        DshMethods.EDITOR_OPEN_FILE to { params -> openFile(params) },
        DshMethods.EDITOR_OPEN_URL to { params -> openUrl(params) },
    )

    private fun openFile(params: JsonObject): JsonObject {
        val path = DshJson.stringOrNull(params.get("path"))
            ?: throw DshBridgeFailure("E_INVALID_PARAMS", "path is required")
        if (!DshPaths.isAbsolute(path)) {
            throw DshBridgeFailure("E_INVALID_PARAMS", "path must be absolute")
        }
        val line = DshJson.intOrNull(params.get("line"))
        if (line != null && line < 1) throw DshBridgeFailure("E_INVALID_PARAMS", "line must be >= 1")

        val local = DshPaths.protocolToLocal(path)
        val virtualFile = LocalFileSystem.getInstance().refreshAndFindFileByPath(local)
            ?: throw DshBridgeFailure("E_NOT_FOUND", "file not found")

        ApplicationManager.getApplication().invokeAndWait {
            val descriptor = OpenFileDescriptor(project, virtualFile)
            val editor = FileEditorManager.getInstance(project).openTextEditor(descriptor, true)
            if (editor != null && line != null) {
                val document = editor.document
                val target = (line - 1).coerceIn(0, (document.lineCount - 1).coerceAtLeast(0))
                editor.caretModel.moveToOffset(document.getLineStartOffset(target))
                editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
            }
            log.append(DshLogLevel.INFO, DshScope.HOST, "[host] opened " + local + (line?.let { ":" + it } ?: ""))
        }
        return JsonObject()
    }

    private fun openUrl(params: JsonObject): JsonObject {
        val url = DshJson.stringOrNull(params.get("url"))
            ?: throw DshBridgeFailure("E_INVALID_PARAMS", "url is required")
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw DshBridgeFailure("E_INVALID_PARAMS", "only http(s) urls are accepted")
        }
        if (DshSettings.getInstance().confirmExternalUrl && !confirm(url)) {
            // Never fall back to window.open when the user declines.
            throw DshBridgeFailure("E_DENIED", "the user declined to open the link")
        }
        BrowserUtil.browse(url)
        log.append(DshLogLevel.INFO, DshScope.HOST, "[host] opened external url " + url)
        return JsonObject()
    }

    /** Shows the dialog on the EDT and waits 30 s; no answer counts as a denial. */
    private fun confirm(url: String): Boolean {
        val answer = CompletableFuture<Boolean>()
        ApplicationManager.getApplication().invokeLater {
            val result = Messages.showYesNoDialog(
                project,
                DshMessages.get("dialog.openUrl.body", url),
                DshMessages.get("dialog.openUrl.title"),
                DshMessages.get("dialog.openUrl.open"),
                DshMessages.get("dialog.openUrl.cancel"),
                null,
            )
            answer.complete(result == Messages.YES)
        }
        return runCatching { answer.get(30, TimeUnit.SECONDS) }.getOrDefault(false)
    }
}

/** Host path protocol: POSIX paths pass through; Windows drive letters are uppercase and UNC uses `//`. */
object DshPaths {
    private fun ops(): PlatformOps = Platform.of(Platform.facts())

    fun protocolToLocal(path: String): String = ops().toNativePath(path)

    fun localToProtocol(path: String): String = ops().toProtocolPath(path)

    /** Accepts `/…`, `C:/…`, and `C:\…`, in protocol or native form. */
    fun isAbsolute(path: String): Boolean {
        val normalized = path.trim().replace('\\', '/')
        return normalized.startsWith("/") || DRIVE.matches(normalized)
    }

    private val DRIVE = Regex("^[A-Za-z]:/.*")
}

class DshBridgeFailure(val code: String, override val message: String) : Exception(message)
