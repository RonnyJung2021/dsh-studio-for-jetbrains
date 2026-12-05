package dev.dshstudio.jetbrains

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import dev.dshstudio.jetbrains.editor.DshPanelHost
import dev.dshstudio.jetbrains.log.DshLogLevel
import dev.dshstudio.jetbrains.log.DshLogService
import dev.dshstudio.jetbrains.telemetry.DshTelemetryService

/** Activates the session when a project opens; untrusted projects get no files, panel, or engine. */
class DshStartupActivity : ProjectActivity {

    override suspend fun execute(project: Project) {
        if (!TrustedProjects.isProjectTrusted(project)) return
        // Application services are lazy; resolve this one so the shutdown hook is registered.
        ApplicationManager.getApplication().getService(DshShutdownHook::class.java)
        project.service<DshLogService>().append(
            DshLogLevel.INFO,
            DshScope.SESSION,
            "[session] project opened: " + project.name,
        )
        project.service<DshTelemetryService>().start()
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            if (!TrustedProjects.isProjectTrusted(project)) return@invokeLater
            project.service<DshPanelHost>().open()
        }
    }
}
