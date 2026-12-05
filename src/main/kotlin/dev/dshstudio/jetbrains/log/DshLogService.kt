package dev.dshstudio.jetbrains.log

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import dev.dshstudio.jetbrains.DshConstants
import dev.dshstudio.jetbrains.platform.Platform
import dev.dshstudio.jetbrains.settings.DshSettings
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList

enum class DshLogLevel { ERROR, WARN, INFO, DEBUG }

/** Writes to idea.log and the panel log; tokens, `?r=`, and the home path are redacted on entry. */
class DshLogService(private val project: Project) {

    private val ideLog = Logger.getInstance("dsh-studio")
    private val buffer = StringBuilder()
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    fun append(level: DshLogLevel, scope: String, message: String) {
        if (!isEnabled(level)) return
        val line = timeFormat.format(LocalTime.now()) +
            " " + level.name.padEnd(5) +
            " [" + scope + "] " +
            redact(message)
        synchronized(buffer) {
            buffer.append(line).append('\n')
            if (buffer.length > DshConstants.LOG_MAX_CHARS) {
                buffer.delete(0, buffer.length - DshConstants.LOG_MAX_CHARS)
            }
        }
        // ERROR maps to warn so plugin failures do not raise the IDE internal-error report.
        when (level) {
            DshLogLevel.ERROR -> ideLog.warn(line)
            DshLogLevel.WARN -> ideLog.warn(line)
            DshLogLevel.INFO -> ideLog.info(line)
            DshLogLevel.DEBUG -> ideLog.debug(line)
        }
        listeners.forEach { it(line) }
    }

    fun text(): String = synchronized(buffer) { buffer.toString() }

    fun tail(count: Int): String {
        val lines = text().trimEnd('\n').lines()
        return lines.takeLast(count).joinToString("\n")
    }

    fun clear() {
        synchronized(buffer) { buffer.setLength(0) }
    }

    fun addListener(listener: (String) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (String) -> Unit) {
        listeners.remove(listener)
    }

    private fun isEnabled(level: DshLogLevel): Boolean {
        val threshold = when (DshSettings.getInstance().logLevel) {
            "error" -> DshLogLevel.ERROR
            "warn" -> DshLogLevel.WARN
            "debug" -> DshLogLevel.DEBUG
            else -> DshLogLevel.INFO
        }
        return level.ordinal <= threshold.ordinal
    }

    private fun redact(message: String): String {
        var result = TOKEN.replace(message, "token=<redacted>")
        result = REVISION.replace(result, "?r=<n>")
        val home = Platform.facts().home
        if (!home.isNullOrBlank()) result = result.replace(home, "~")
        return result
    }

    private companion object {
        val TOKEN = Regex("token=[^&\\s]+")
        val REVISION = Regex("[?&]r=[^&\\s]*")
    }
}
