package dev.dshstudio.jetbrains

import com.intellij.ide.AppLifecycleListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.service
import com.intellij.openapi.project.ProjectManager
import dev.dshstudio.jetbrains.session.DshSessionService
import dev.dshstudio.jetbrains.telemetry.DshTelemetryService

/** Both trigger paths converge on [DshShutdown.run]; the session shutdown is idempotent. */
class DshAppShutdownListener : AppLifecycleListener {
    override fun appWillBeClosed(isRestart: Boolean) {
        DshShutdown.run("app-close")
    }
}

class DshShutdownHook : Disposable {

    private val hook = Thread({ DshShutdown.run("jvm-hook") }, "dsh-studio-shutdown")

    init {
        runCatching { Runtime.getRuntime().addShutdownHook(hook) }
    }

    override fun dispose() {
        runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
    }
}

object DshShutdown {
    @Volatile
    private var ran = false

    fun run(source: String) {
        if (ran) return
        ran = true
        ProjectManager.getInstance().openProjects.forEach { project ->
            if (!project.isDisposed) {
                runCatching { project.service<DshSessionService>().shutdownSync() }
                // The session shutdown also stops telemetry; repeat it for projects without a session service.
                runCatching { project.service<DshTelemetryService>().shutdownSync() }
            }
        }
    }
}
