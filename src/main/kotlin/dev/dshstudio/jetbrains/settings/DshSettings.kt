package dev.dshstudio.jetbrains.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import java.util.concurrent.CopyOnWriteArrayList

/** Seven settings; engine-related values take effect after an engine restart. Unknown enum values fall back to defaults on load. */
@State(name = "DshStudioSettings", storages = [Storage("dsh-studio.xml")])
class DshSettings : PersistentStateComponent<DshSettings.State> {

    data class State(
        var nodePath: String = "",
        var dshEntry: String = "",
        var harnessHome: String = "",
        var logLevel: String = LOG_INFO,
        var confirmExternalUrl: Boolean = true,
        var locale: String = LOCALE_AUTO,
        var telemetryEnabled: Boolean = true,
    )

    private var state = State()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    override fun getState(): State = state

    override fun loadState(state: State) {
        this.state = state
        normalize()
    }

    private fun normalize() {
        if (state.logLevel !in LOG_LEVELS) state.logLevel = LOG_INFO
        if (state.locale !in LOCALES) state.locale = LOCALE_AUTO
    }

    var nodePath: String
        get() = state.nodePath
        set(value) { state.nodePath = value }

    var dshEntry: String
        get() = state.dshEntry
        set(value) { state.dshEntry = value }

    var harnessHome: String
        get() = state.harnessHome
        set(value) { state.harnessHome = value }

    var logLevel: String
        get() = state.logLevel
        set(value) { state.logLevel = value }

    var confirmExternalUrl: Boolean
        get() = state.confirmExternalUrl
        set(value) { state.confirmExternalUrl = value }

    var locale: String
        get() = state.locale
        set(value) { state.locale = value }

    /** Enabled by default; disabling it makes telemetry a no-op. */
    var telemetryEnabled: Boolean
        get() = state.telemetryEnabled
        set(value) { state.telemetryEnabled = value }

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun fireChanged() {
        listeners.forEach { it() }
    }

    companion object {
        const val LOCALE_AUTO = "auto"
        const val LOCALE_EN = "en"
        const val LOCALE_ZH_CN = "zh-CN"
        val LOCALES = listOf(LOCALE_AUTO, LOCALE_EN, LOCALE_ZH_CN)

        const val LOG_INFO = "info"
        val LOG_LEVELS = listOf("error", "warn", "info", "debug")

        fun getInstance(): DshSettings = ApplicationManager.getApplication().getService(DshSettings::class.java)
    }
}
