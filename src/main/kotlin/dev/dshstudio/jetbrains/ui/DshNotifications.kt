package dev.dshstudio.jetbrains.ui

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dshstudio.jetbrains.DshConstants
import dev.dshstudio.jetbrains.DshMessages
import dev.dshstudio.jetbrains.DshScope
import dev.dshstudio.jetbrains.log.DshLogLevel
import dev.dshstudio.jetbrains.log.DshLogService
import java.util.concurrent.ConcurrentHashMap

/**
 * Notifications share one group and append a log line; each key is shown at most
 * once per 10 seconds.
 */
object DshNotifications {

    private const val THROTTLE_MS = 10_000L
    private val lastShown = ConcurrentHashMap<String, Long>()

    fun info(project: Project, key: String, vararg args: Any) {
        show(project, NotificationType.INFORMATION, key, args)
    }

    fun warn(project: Project, key: String, vararg args: Any) {
        show(project, NotificationType.WARNING, key, args)
    }

    fun error(project: Project, key: String, vararg args: Any) {
        show(project, NotificationType.ERROR, key, args)
    }

    private fun show(project: Project, type: NotificationType, key: String, args: Array<out Any>) {
        val text = if (args.isEmpty()) DshMessages.get(key) else DshMessages.get(key, *args)
        val now = System.currentTimeMillis()
        val previous = lastShown[key] ?: 0L
        if (now - previous < THROTTLE_MS) return
        lastShown[key] = now

        val group = NotificationGroupManager.getInstance().getNotificationGroup(DshConstants.NOTIFICATION_GROUP)
        group.createNotification(DshMessages.get("group.dsh"), text, type).notify(project)

        val level = when (type) {
            NotificationType.ERROR -> DshLogLevel.ERROR
            NotificationType.WARNING -> DshLogLevel.WARN
            else -> DshLogLevel.INFO
        }
        project.service<DshLogService>().append(level, DshScope.HOST, "[notice] $text")
    }
}
