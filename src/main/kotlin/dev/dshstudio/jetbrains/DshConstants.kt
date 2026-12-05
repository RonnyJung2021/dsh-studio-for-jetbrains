package dev.dshstudio.jetbrains

import dev.dshstudio.jetbrains.platform.VersionPolicy

/** Identifiers and numbers that must stay aligned across files, languages, and processes. */
object DshConstants {
    const val PLUGIN_ID = "dev.dshstudio.jetbrains"

    /** The main panel is an editor tab; its title, icon, and fake-file identity are defined here. */
    const val PANEL_EDITOR_TYPE_ID = "dsh-panel-editor"
    /** The tab title follows this fake file; both `getName()` and the file name use it. */
    const val PANEL_FILE_NAME = "dsh studio"
    const val PANEL_FILE_EXTENSION = "dsh-panel"
    /** The identity URL has no spaces; it identifies the tab and is never displayed. */
    const val PANEL_FILE_URL = "dsh-panel://dsh-studio"

    const val LOG_TOOL_WINDOW_ID = "DshLog"
    /** Right-stripe launcher; the panel itself opens as an editor tab. */
    const val LAUNCHER_TOOL_WINDOW_ID = "DshLauncher"
    const val STATUS_WIDGET_ID = "DshStatus"
    const val SETTINGS_ID = "$PLUGIN_ID.settings"
    const val NOTIFICATION_GROUP = "Dsh.notifications"

    const val PAGE_PACKAGE = "dsh-studio-for-jetbrains-page"
    const val TELEMETRY_PACKAGE = "dsh-studio-telemetry-backend"
    const val REFERENCE_SOURCE = "dsh-studio"

    const val ENGINE_PACKAGE = "@deepseek-ai/dsh"
    const val ENGINE_PROFILE = "web"
    const val READY_PREFIX = "dsh web: "
    const val VERSION_RANGE = VersionPolicy.ENGINE_RANGE
    const val DSH_VERSION = VersionPolicy.ENGINE_VERSION
    const val MIN_NODE_VERSION = VersionPolicy.MIN_NODE_VERSION

    const val HOME_DIR_NAME = ".dsh-studio"

    const val START_TIMEOUT_MS = 90_000L
    const val PAGE_LOAD_TIMEOUT_MS = 20_000L
    const val HELLO_TIMEOUT_MS = 15_000L
    const val REQUEST_TIMEOUT_MS = 10_000L
    const val INSERT_TIMEOUT_MS = 15_000L
    const val LOGIN_SHELL_TIMEOUT_MS = 3_000L
    const val LOCK_STALE_MS = 60_000L
    const val HEARTBEAT_INTERVAL_MS = 5_000L
    const val HEARTBEAT_STALE_MS = 20_000L
    const val TELEMETRY_TICK_MS = 5_000L
    const val TELEMETRY_THREAD = "dsh-telemetry"

    const val RECORD_WATCH_INTERVAL_MS = 3_000L
    /** Grace period before the failure card; lets another host restart the engine. */
    const val RECORD_LOST_GRACE_MS = 15_000L
    const val LOG_MAX_CHARS = 200_000
    const val MESSAGE_MAX_BYTES = 1_048_576
    const val BADGE_PREFIX = "DSH-Studio"
}

/** Method names are defined only here; the page script must use the same strings. */
object DshMethods {
    const val HELLO = "hello"
    const val EDITOR_OPEN_FILE = "editor.openFile"
    const val EDITOR_OPEN_URL = "editor.openUrl"

    const val SESSION_CURRENT = "session.current"
    const val SESSION_CREATE = "session.create"
    const val SESSION_SELECT = "session.select"
    const val REFERENCE_INSERT = "reference.insert"

    /** Methods the page must answer; the hello report lists only these four. */
    val PAGE_METHODS = listOf(SESSION_CURRENT, SESSION_CREATE, SESSION_SELECT, REFERENCE_INSERT)

    val ALL = listOf(HELLO, EDITOR_OPEN_FILE, EDITOR_OPEN_URL) + PAGE_METHODS
}

/** Fixed log scopes. */
object DshScope {
    const val ENV = "env"
    const val BOOT = "boot"
    const val PAGE = "page"
    const val HOST = "host"
    const val ADD = "add"
    const val SESSION = "session"
    const val SHARE = "share"
    const val DOCTOR = "doctor"
    const val TELEMETRY = "telemetry"
}
