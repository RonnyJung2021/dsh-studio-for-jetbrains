package dev.dshstudio.jetbrains.session

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.ide.trustedProjects.TrustedProjectsListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import dev.dshstudio.jetbrains.DshConstants
import dev.dshstudio.jetbrains.DshMethods
import dev.dshstudio.jetbrains.DshScope
import dev.dshstudio.jetbrains.editor.DshPanelHost
import dev.dshstudio.jetbrains.engine.DshCookie
import dev.dshstudio.jetbrains.engine.DshEngine
import dev.dshstudio.jetbrains.engine.DshFailureException
import dev.dshstudio.jetbrains.engine.DshHome
import dev.dshstudio.jetbrains.engine.DshJson
import dev.dshstudio.jetbrains.engine.DshProcessTree
import dev.dshstudio.jetbrains.log.DshLogLevel
import dev.dshstudio.jetbrains.log.DshLogService
import dev.dshstudio.jetbrains.platform.Platform
import dev.dshstudio.jetbrains.settings.DshSettings
import dev.dshstudio.jetbrains.telemetry.DshTelemetryService
import dev.dshstudio.jetbrains.ui.DshNotifications
import dev.dshstudio.jetbrains.ui.DshPanel
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class DshState { IDLE, STARTING, READY, FAILED, STOPPING }

/** A failure card carries a category code, a summary key with its arguments, and the raw detail. */
data class DshFailure(
    val code: String,
    val summaryKey: String,
    val detail: String,
    val args: List<Any> = emptyList(),
)

class DshPageError(val code: String, override val message: String) : Exception(message)

/** Owns the panel state machine; the browser and the page bridge stay in the panel. */
class DshSessionService(private val project: Project) : Disposable {

    private val log = project.service<DshLogService>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val cancelled = AtomicBoolean(false)
    private val heartbeatScheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "dsh-heartbeat").apply { isDaemon = true }
        }

    @Volatile
    var state: DshState = DshState.IDLE
        private set

    @Volatile
    var failure: DshFailure? = null
        private set

    @Volatile
    var pageAnnounced: Boolean = false
        private set

    @Volatile
    var pageCapabilities: Set<String> = emptySet()
        private set

    @Volatile
    var pageLoaded: Boolean = false
        private set

    @Volatile
    var shared: Boolean = false
        private set

    @Volatile
    var enginePid: Long = 0L
        private set

    @Volatile
    var port: Int = 0
        private set

    @Volatile
    var tokenUrl: String = ""
        private set

    @Volatile
    var engineVersion: String = ""
        private set

    @Volatile
    var engineStartedAt: Long = 0L
        private set

    @Volatile
    var versionUnverified: Boolean = false
        private set

    private var engineProcess: Process? = null
    private var worker: Thread? = null
    private var heartbeatTask: ScheduledFuture<*>? = null
    private var recordWatchTask: ScheduledFuture<*>? = null
    private var recordSuspectSince = 0L
    private var panel: DshPanel? = null
    private var pendingRestart = false
    private var unverifiedNotified = false
    private var lastLostPid = 0L
    private var restartStartedAt = 0L
    private var restartReason = "manual"

    @Volatile
    private var trustRevoked = false

    init {
        // Only setProjectTrusted is broadcast; deleting a trusted path in settings is not, so the heartbeat re-checks.
        runCatching {
            ApplicationManager.getApplication().messageBus.connect(this)
                .subscribe(
                    TrustedProjectsListener.TOPIC,
                    object : TrustedProjectsListener {
                        override fun onProjectUntrusted(project: Project) {
                            if (project === this@DshSessionService.project) {
                                ApplicationManager.getApplication().invokeLater { onTrustRevoked() }
                            }
                        }

                        override fun onProjectTrusted(project: Project) {
                            if (project === this@DshSessionService.project) trustRevoked = false
                        }
                    },
                )
        }
    }

    /** Requests may reach the page only while READY and after the page has announced itself. */
    val isInteractive: Boolean
        get() = state == DshState.READY && pageAnnounced

    val canInsertReferences: Boolean
        get() = isInteractive && DshMethods.REFERENCE_INSERT in pageCapabilities

    val canCreateSession: Boolean
        get() = isInteractive &&
            DshMethods.SESSION_CREATE in pageCapabilities &&
            DshMethods.SESSION_SELECT in pageCapabilities

    /** Missing or unsupported node or engine: the panel shows the setup card, not the failure card. */
    val isUnconfigured: Boolean
        get() = when (failure?.code) {
            "E_NODE_MISSING", "E_NODE_TOO_OLD", "E_ENGINE_MISSING", "E_ENGINE_UNSUPPORTED" -> true
            else -> false
        }

    // ---- listeners and panel ----

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun attachPanel(panel: DshPanel) {
        this.panel = panel
    }

    fun detachPanel(panel: DshPanel) {
        if (this.panel === panel) this.panel = null
    }

    fun attachedPanel(): DshPanel? = panel

    // ---- paths ----

    fun harnessHome(): Path {
        val configuration = Platform.of(Platform.facts())
        val configured = configuration.expandSettingPath(DshSettings.getInstance().harnessHome)
        return if (configured.isNotEmpty()) {
            Paths.get(configured).toAbsolutePath().normalize()
        } else {
            Paths.get(configuration.home, DshConstants.HOME_DIR_NAME).toAbsolutePath().normalize()
        }
    }

    fun projectPath(): String {
        val base = project.basePath
        if (base.isNullOrBlank()) {
            throw DshFailureException("E_NO_PROJECT", "failure.noProject", "open a project first")
        }
        return base
    }

    // ---- entry points ----

    fun openPanel() {
        project.service<DshPanelHost>().open()
    }

    fun showPanel() {
        project.service<DshPanelHost>().open()
    }

    /** Show first, then activate: activating a tool window without showing it does not create its content. */
    fun showToolWindow(id: String) {
        ApplicationManager.getApplication().invokeLater {
            val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(id) ?: return@invokeLater
            toolWindow.show()
            toolWindow.activate(null, true)
        }
    }

    fun start() {
        // Trust gate: an untrusted project never starts the engine.
        if (!TrustedProjects.isProjectTrusted(project)) {
            log.append(DshLogLevel.WARN, DshScope.SHARE, "[trust] start refused: the project is not trusted")
            return
        }
        trustRevoked = false
        synchronized(this) {
            if (state == DshState.STARTING || state == DshState.STOPPING || state == DshState.READY) return
            if (!pendingRestart) restartStartedAt = 0
            cancelled.set(false)
            failure = null
            pageAnnounced = false
            pageCapabilities = emptySet()
            pageLoaded = false
            setState(DshState.STARTING)
            log.append(DshLogLevel.INFO, DshScope.BOOT, "[boot 1/8] resolve node")
            val thread = Thread({ runStart() }, "dsh-boot")
            thread.isDaemon = true
            worker = thread
            thread.start()
        }
    }

    fun recheck() {
        DshEngine.clearCache()
        start()
    }

    fun stop() {
        synchronized(this) {
            if (state == DshState.IDLE || state == DshState.STOPPING) return
            cancelled.set(true)
            setState(DshState.STOPPING)
            log.append(DshLogLevel.INFO, DshScope.BOOT, "[boot] stop 1/5 change state and cancel every wait")
            stopHeartbeat()
            val thread = Thread({ runStop() }, "dsh-stop")
            thread.isDaemon = true
            thread.start()
        }
    }

    /** Runtime trust revocation tears the session down; idempotent, also reached from the heartbeat. */
    fun onTrustRevoked() {
        synchronized(this) {
            if (trustRevoked) return
            trustRevoked = true
        }
        if (project.isDisposed) return
        log.append(DshLogLevel.WARN, DshScope.SHARE, "[trust] the project is no longer trusted; disposing the session")
        cancelled.set(true)
        stopHeartbeat()
        if (state == DshState.STARTING || state == DshState.READY) setState(DshState.STOPPING)
        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching { worker?.join(5000) }
            runCatching { shutdownSync("other") }
            ApplicationManager.getApplication().invokeLater {
                engineProcess = null
                port = 0
                tokenUrl = ""
                shared = false
                pageAnnounced = false
                pageCapabilities = emptySet()
                pageLoaded = false
                failure = null
                if (!project.isDisposed) {
                    runCatching { project.service<DshPanelHost>().releasePanel() }
                }
                setState(DshState.IDLE)
                DshNotifications.warn(project, "notice.untrusted")
            }
        }
    }

    fun restart() {
        synchronized(this) {
            if (state == DshState.READY || state == DshState.STARTING) {
                pendingRestart = true
                restartStartedAt = System.currentTimeMillis()
                restartReason = "manual"
                log.append(DshLogLevel.INFO, DshScope.BOOT, "[boot] restart requested")
                if (state == DshState.READY && shared) {
                    DshNotifications.info(project, "notice.restarting")
                }
                stop()
            } else {
                start()
            }
        }
    }

    fun reload() {
        if (state != DshState.READY) {
            start()
            return
        }
        val home = DshHome(harnessHome(), log)
        log.append(DshLogLevel.INFO, DshScope.HOST, "[host] reload panel: re-read the record first")
        setState(DshState.STARTING)
        val thread = Thread({
            try {
                val record = home.readRecord()
                    ?: throw DshFailureException("E_RECORD_LOST", "failure.recordLost", "engine.json is gone")
                if (!DshCookie.isReusable(record, log)) {
                    throw DshFailureException("E_RECORD_LOST", "failure.recordLost", "the recorded engine is not answering")
                }
                if (record.port != port || record.pid != enginePid) {
                    log.append(DshLogLevel.INFO, DshScope.HOST, "[host] reload: record changed, re-attach pid=" + record.pid)
                    attach(record, home, reloadPage = true)
                    return@Thread
                }
                log.append(DshLogLevel.INFO, DshScope.HOST, "[host] reload: same engine, reload the page")
                enterReady(sharedEngine = shared, reloadPage = true)
            } catch (error: DshFailureException) {
                fail(error)
            }
        }, "dsh-reload")
        thread.isDaemon = true
        thread.start()
    }

    fun onSettingsChanged() {
        if (state == DshState.FAILED) {
            failure = null
            setState(DshState.IDLE)
        } else {
            notifyChanged()
        }
    }

    // ---- boot flow ----

    private fun runStart() {
        val settings = DshSettings.getInstance()
        val engine = DshEngine(log)
        val telemetry = telemetry()
        try {
            // The startup activity skips telemetry for untrusted projects; this call catches up and is idempotent.
            runCatching { telemetry?.start() }
            val node = engine.resolveNode(settings)
            log.append(DshLogLevel.INFO, DshScope.BOOT, "[boot 2/8] node=" + node)
            val entry = engine.resolveEntry(settings)
            log.append(DshLogLevel.INFO, DshScope.BOOT, "[boot 3/8] engine=" + entry)

            val version = engine.engineVersion(entry)
            engineVersion = version
            versionUnverified = false
            if (!engine.isSupportedVersion(version)) {
                throw DshFailureException(
                    "E_ENGINE_UNSUPPORTED",
                    "failure.engineUnsupported",
                    engine.describeUnsupported(listOf(version)),
                    listOf(version),
                )
            }
            log.append(
                DshLogLevel.INFO,
                DshScope.ENV,
                "[env] engine version=" + version + " supported=" + DshConstants.VERSION_RANGE,
            )

            val homePath = harnessHome()
            val home = DshHome(homePath, log)
            if (!home.ensure()) {
                throw DshFailureException("E_HOME_UNWRITABLE", "failure.homeUnwritable", homePath.toString(), listOf(homePath.toString()))
            }

            val existing = home.readRecord()
            if (existing != null) {
                try {
                    if (DshCookie.isReusable(existing, log)) {
                        attach(existing, home)
                        return
                    }
                } catch (error: DshFailureException) {
                    // A rejected take-over must not spawn a second engine; keep the pid for restart cleanup.
                    if (error.code == "E_TAKEOVER") enginePid = existing.pid
                    throw error
                }
            }
            home.acquireLock { cancelled.get() }
            try {
                val second = home.readRecord()
                if (second != null) {
                    try {
                        if (DshCookie.isReusable(second, log)) {
                            attach(second, home)
                            return
                        }
                    } catch (error: DshFailureException) {
                        if (error.code == "E_TAKEOVER") enginePid = second.pid
                        throw error
                    }
                }
                // The overlay is written inside the lock and only right before a spawn, so take-over never rewrites the shared patch file.
                val patch = try {
                    home.prepareOverlay(
                        pluginVersion = DshHome.pageVersion(),
                        includeTelemetry = telemetry?.isRunning() == true,
                    )
                } catch (error: DshFailureException) {
                    throw error
                } catch (error: Exception) {
                    throw DshFailureException("E_PATCH_MISSING", "failure.patchMissing", error.toString(), listOf(error.message ?: ""))
                }
                log.append(DshLogLevel.INFO, DshScope.BOOT, "[boot 4/8] claim launch.lock, spawn")
                val spawned = engine.spawn(
                    node = node,
                    entry = entry,
                    patchFile = patch,
                    home = homePath,
                    projectPath = projectPath(),
                    version = version,
                    telemetryEnv = telemetry?.executionEnvironment() ?: emptyMap(),
                    cancelled = { cancelled.get() },
                )
                // Stop or trust revocation can land between spawn and the record write; kill the fresh process.
                if (cancelled.get()) {
                    DshProcessTree.kill(spawned.process)
                    throw DshFailureException("E_CANCELLED", "failure.cancelled", "stopped by the user")
                }
                engineProcess = spawned.process
                enginePid = spawned.process.pid()
                port = spawned.ready.port
                tokenUrl = spawned.ready.tokenUrl
                val startedAt = System.currentTimeMillis()
                engineStartedAt = startedAt
                lastLostPid = 0L
                log.append(DshLogLevel.INFO, DshScope.BOOT, "[boot 6/8] write engine.json and heartbeat")
                home.writeRecord(
                    DshHome.Record(
                        pid = enginePid,
                        port = port,
                        tokenUrl = tokenUrl,
                        version = version,
                        cliEntry = entry.toString(),
                        home = homePath.toString(),
                        startedAt = startedAt,
                        host = "jetbrains",
                    ),
                )
                telemetry?.setEngine(enginePid, startedAt)
                home.writeHeartbeat(projectPath())
                startHeartbeat(home)
                wireProcessExit(spawned.process)
            } finally {
                home.releaseLock()
            }

            DshNotifications.info(project, "notice.started", enginePid.toString())
            enterReady(sharedEngine = false)
        } catch (error: DshFailureException) {
            if (error.code != "E_CANCELLED") fail(error) else log.append(DshLogLevel.INFO, DshScope.BOOT, "[boot] cancelled")
        } catch (error: Exception) {
            fail(DshFailureException("E_INTERNAL", "failure.internal", error.stackTraceToString()))
        }
    }

    private fun attach(record: DshHome.Record, home: DshHome, reloadPage: Boolean = false) {
        // A record without a version is still taken over with a warning; a version outside the range is refused.
        if (record.version != "unknown" && !DshEngine(log).isSupportedVersion(record.version)) {
            throw DshFailureException(
                "E_ENGINE_UNSUPPORTED",
                "failure.engineUnsupported",
                DshEngine(log).describeUnsupported(listOf(record.version)),
                listOf(record.version),
            )
        }
        enginePid = record.pid
        port = record.port
        tokenUrl = record.tokenUrl
        engineVersion = record.version
        engineStartedAt = record.startedAt
        versionUnverified = !DshEngine(log).isSupportedVersion(record.version)
        shared = true
        lastLostPid = 0L
        telemetry()?.setEngine(record.pid, record.startedAt)
        log.append(
            DshLogLevel.INFO,
            DshScope.SHARE,
            "[share] attached to pid=" + record.pid + " port=" + record.port + " version=" + record.version,
        )
        // Attach reads the record and writes only its own heartbeat; writing it would overwrite the spawner's record.
        home.writeHeartbeat(projectPath())
        startHeartbeat(home)
        enterReady(sharedEngine = true, reloadPage = reloadPage)
    }

    private fun enterReady(sharedEngine: Boolean, reloadPage: Boolean = false) {
        shared = sharedEngine
        pageLoaded = false
        pageAnnounced = false
        setState(DshState.READY)
        log.append(DshLogLevel.INFO, DshScope.BOOT, "[boot 8/8] ready port=" + port + " shared=" + sharedEngine)
        if (versionUnverified && !unverifiedNotified) {
            unverifiedNotified = true
            DshNotifications.warn(project, "notice.engineUnverified")
        }
        reportRestart(ok = true, failStage = null)
        ApplicationManager.getApplication().invokeLater { panel?.onSessionReady(reload = reloadPage) }
    }

    private fun wireProcessExit(process: Process) {
        val thread = Thread({
            runCatching { process.waitFor() }
            ApplicationManager.getApplication().invokeLater {
                if (state == DshState.READY || state == DshState.STARTING) {
                    // An exit during startup counts as a start failure; only a ready session reports the engine as lost.
                    if (state == DshState.READY) reportEngineLost("stream_closed")
                    val code = runCatching { process.exitValue() }.getOrDefault(-1)
                    fail(
                        DshFailureException(
                            "E_START_EXIT",
                            "failure.startExit",
                            "engine exited with code " + code + "\n" + DshEngine(log).tail().takeLast(20).joinToString("\n"),
                            listOf(code),
                        ),
                    )
                }
            }
        }, "dsh-exit-watch")
        thread.isDaemon = true
        thread.start()
    }

    // ---- stop and teardown ----

    private fun runStop() {
        runCatching { worker?.join(5000) }
        log.append(DshLogLevel.INFO, DshScope.BOOT, "[boot] stop 2/5 dispose the page channel and the browser")
        ApplicationManager.getApplication().invokeAndWait { panel?.releasePage() }

        val home = DshHome(harnessHome(), log)
        log.append(DshLogLevel.INFO, DshScope.BOOT, "[boot] stop 3/5 remove own heartbeat")
        home.removeHeartbeat(projectPath())

        log.append(DshLogLevel.INFO, DshScope.SHARE, "[share] last window check")
        val last = home.isLastWindow(projectPath())
        val pid = enginePid
        val process = engineProcess
        val restarting = pendingRestart
        if (last && pid > 0) {
            log.append(DshLogLevel.INFO, DshScope.BOOT, "[boot] stop 4/5 kill the engine tree pid=" + pid)
            // A restart is not an engine stop: engine_restart covers it, engine_stop fires only on user stop or window close.
            if (!restarting) {
                val alive = DshHome.isPidAlive(pid)
                engineTelemetryStop(
                    cause = if (alive) "manual" else "crash",
                    uptimeMs = uptimeMs(),
                )
            }
            if (process != null) DshProcessTree.kill(process) else DshProcessTree.killPid(pid)
            home.removeRecordIfOurs(pid)
        } else if (!last) {
            log.append(DshLogLevel.INFO, DshScope.SHARE, "[share] another window still uses this engine; it keeps running")
            DshNotifications.info(project, "notice.stillShared")
        }

        engineProcess = null
        enginePid = 0
        engineStartedAt = 0
        port = 0
        tokenUrl = ""
        shared = false
        pageAnnounced = false
        pageCapabilities = emptySet()
        pageLoaded = false
        failure = null
        telemetry()?.clearEngine()
        setState(DshState.IDLE)
        log.append(DshLogLevel.INFO, DshScope.BOOT, "[boot] stop 5/5 idle")
        DshNotifications.info(project, "notice.stopped")

        val restart = pendingRestart
        pendingRestart = false
        if (restart) start()
    }

    /** IDE shutdown: drop the heartbeat and, on the last window, record engine_stop before killing the tree. */
    fun shutdownSync(stopCause: String = "host_quit") {
        cancelled.set(true)
        stopHeartbeat()
        stopRecordWatch()
        val home = DshHome(harnessHome(), log)
        runCatching { home.removeHeartbeat(projectPath()) }
        val pid = enginePid
        if (pid > 0 && home.isLastWindow(projectPath())) {
            val alive = DshHome.isPidAlive(pid)
            engineTelemetryStop(cause = if (alive) stopCause else "crash", uptimeMs = uptimeMs())
            runCatching { home.removeRecordIfOurs(pid) }
            val process = engineProcess
            if (process != null) DshProcessTree.kill(process) else DshProcessTree.killPid(pid)
        }
        enginePid = 0
        engineStartedAt = 0
        telemetry()?.clearEngine()
        // Closing the window or revoking trust stops this window's telemetry; the queued events flush on the next start.
        runCatching { telemetry()?.shutdownSync() }
    }

    private fun startHeartbeat(home: DshHome) {
        stopHeartbeat()
        heartbeatTask = heartbeatScheduler.scheduleWithFixedDelay({
            if (!TrustedProjects.isProjectTrusted(project)) {
                ApplicationManager.getApplication().invokeLater { onTrustRevoked() }
                return@scheduleWithFixedDelay
            }
            runCatching { home.writeHeartbeat(projectPath()) }
        }, 0, DshConstants.HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    private fun stopHeartbeat() {
        heartbeatTask?.cancel(false)
        heartbeatTask = null
    }

    /** Watches `engine.json`: re-attaches to an engine another host restarted, and falls back to reload() when the record stays stale. */
    private fun startRecordWatch() {
        stopRecordWatch()
        recordWatchTask = runCatching {
            heartbeatScheduler.scheduleWithFixedDelay(
                { runCatching { checkSharedRecord() } },
                DshConstants.RECORD_WATCH_INTERVAL_MS,
                DshConstants.RECORD_WATCH_INTERVAL_MS,
                TimeUnit.MILLISECONDS,
            )
        }.getOrNull()
    }

    private fun stopRecordWatch() {
        recordWatchTask?.cancel(false)
        recordWatchTask = null
        recordSuspectSince = 0L
    }

    private fun checkSharedRecord() {
        if (state != DshState.READY) return
        val pid = enginePid
        val currentPort = port
        if (pid <= 0 || currentPort <= 0) return
        val record = DshHome(harnessHome(), log).readRecord()
        val same = record != null && record.pid == pid && record.port == currentPort
        if (same && DshHome.isPidAlive(pid)) {
            recordSuspectSince = 0L
            return
        }
        if (record != null && record.pid != pid && DshHome.isPidAlive(record.pid) &&
            DshCookie.portConnectable(record.port)
        ) {
            recordSuspectSince = 0L
            reportEngineLost(if (DshHome.isPidAlive(pid)) "other" else "port_unreachable")
            log.append(
                DshLogLevel.INFO,
                DshScope.SHARE,
                "[share] the record points at another engine pid=" +
                    record.pid + " port=" + record.port + "; re-attaching",
            )
            reloadFromWatch()
            return
        }
        // A stale record is harmless while this window's engine is alive; keep the page.
        if (DshHome.isPidAlive(pid) && DshCookie.portConnectable(currentPort)) {
            recordSuspectSince = 0L
            return
        }
        if (recordSuspectSince == 0L) {
            recordSuspectSince = System.currentTimeMillis()
            log.append(
                DshLogLevel.WARN,
                DshScope.SHARE,
                "[share] the engine record went stale; waiting " +
                    (DshConstants.RECORD_LOST_GRACE_MS / 1000) + "s for another host",
            )
            return
        }
        if (System.currentTimeMillis() - recordSuspectSince < DshConstants.RECORD_LOST_GRACE_MS) return
        recordSuspectSince = 0L
        reportEngineLost("port_unreachable")
        log.append(DshLogLevel.WARN, DshScope.SHARE, "[share] the engine record stayed stale; reloading the panel")
        reloadFromWatch()
    }

    /** The watchdog acts only in READY and re-checks under the lock so it cannot race a user stop or restart. */
    private fun reloadFromWatch() {
        synchronized(this) {
            if (state != DshState.READY) return
            reload()
        }
    }

    // ---- page callbacks ----

    fun onPageHello(capabilities: Set<String>) {
        pageAnnounced = true
        pageCapabilities = capabilities
        notifyChanged()
        if (DshMethods.REFERENCE_INSERT !in capabilities) {
            log.append(
                DshLogLevel.WARN,
                DshScope.PAGE,
                "[page] the page plugin does not support reference.insert; context actions stay hidden",
            )
        }
    }

    fun onPageLoaded() {
        pageLoaded = true
        notifyChanged()
    }

    fun onPageLoadFailed(detail: String) {
        pageLoaded = false
        pageAnnounced = false
        pageCapabilities = emptySet()
        failure = DshFailure("E_PAGE_LOAD", "failure.pageLoad", detail)
        notifyChanged()
    }

    fun callPageBlocking(method: String, params: JsonObject, timeoutMs: Long): JsonObject {
        val currentPanel = panel ?: throw DshPageError("E_BRIDGE_CLOSED", "the DSH panel is not open")
        return try {
            currentPanel.callPage(method, params, timeoutMs).get(timeoutMs + 2000, TimeUnit.MILLISECONDS)
        } catch (error: Exception) {
            // A shared engine runs the page plugin of the host that started it, so these calls time out; map engine.json's host to an actionable error.
            if (isTimeout(error)) {
                val host = runCatching { DshHome(harnessHome(), log).readRecord()?.host }.getOrNull()
                if (host != null && host != "jetbrains") {
                    log.append(
                        DshLogLevel.WARN,
                        DshScope.PAGE,
                        "[page] " + method + " timed out; engine.json host=" + host +
                            ", so the page plugin in the engine belongs to that host",
                    )
                    throw DshPageError(
                        "E_FOREIGN_HOST",
                        "the engine was started by " + host +
                            "; run \"DSH: Restart Engine\" in this window and retry",
                    )
                }
            }
            throw error
        }
    }

    private fun isTimeout(error: Exception): Boolean {
        if (error is java.util.concurrent.TimeoutException) return true
        return generateSequence(error as Throwable?) { it.cause }
            .take(4)
            .any { it.message?.contains("E_TIMEOUT") == true }
    }

    fun currentSessionId(): String? {
        val result = callPageBlocking(DshMethods.SESSION_CURRENT, JsonObject(), 5000)
        return DshJson.stringOrNull(result.get("sessionId"))
    }

    fun createSession(projectPath: String): String? {
        val params = JsonObject().apply { addProperty("projectPath", projectPath) }
        val result = callPageBlocking(DshMethods.SESSION_CREATE, params, DshConstants.REQUEST_TIMEOUT_MS)
        if (result.has("sessionId")) return DshJson.stringOrNull(result.get("sessionId"))
        // The response is either a bare string or an object; accept both shapes.
        return if (result.isJsonPrimitive) DshJson.stringOrNull(result) else null
    }

    fun selectSession(sessionId: String) {
        val params = JsonObject().apply { addProperty("sessionId", sessionId) }
        callPageBlocking(DshMethods.SESSION_SELECT, params, 5000)
    }

    fun insertReferences(sessionId: String, targets: JsonArray): Pair<Int, Int> {
        val params = JsonObject().apply {
            addProperty("sessionId", sessionId)
            add("targets", targets)
        }
        val result = callPageBlocking(DshMethods.REFERENCE_INSERT, params, DshConstants.INSERT_TIMEOUT_MS)
        val added = DshJson.intOrNull(result.get("added")) ?: 0
        val skipped = DshJson.intOrNull(result.get("skipped")) ?: 0
        return added to skipped
    }

    fun addReferences(targets: JsonArray, newSession: Boolean, entry: String = "other"): AddResult {
        if (!isInteractive) throw DshPageError("E_BRIDGE_CLOSED", "the DSH page is not ready")
        if (DshMethods.REFERENCE_INSERT !in pageCapabilities) {
            throw DshPageError("E_UNKNOWN_METHOD", "the page plugin does not support reference.insert")
        }
        var sessionId: String? = null
        if (!newSession) sessionId = currentSessionId()
        val created = sessionId == null
        if (sessionId == null) {
            sessionId = createSession(projectPath())
                ?: throw DshPageError("E_INTERNAL", "the engine did not return a session id")
        }
        val (added, skipped) = insertReferences(sessionId, targets)
        if (created) selectSession(sessionId)
        val telemetry = telemetry()
        if (created) {
            telemetry?.sessionCreated(sessionId, entry, withContext = added > 0, contextCount = added)
        } else if (added > 0) {
            telemetry?.contextAttached(sessionId, entry, added)
        }
        return AddResult(added, skipped, created)
    }

    data class AddResult(val added: Int, val skipped: Int, val created: Boolean)

    // ---- state ----

    private fun fail(error: DshFailureException) {
        reportRestart(ok = false, failStage = failStageFor(error.code))
        if (enginePid > 0 && !DshHome.isPidAlive(enginePid)) telemetry()?.clearEngine()
        failure = DshFailure(error.code, error.summaryKey, error.detail, error.args)
        pageAnnounced = false
        pageCapabilities = emptySet()
        pageLoaded = false
        setState(DshState.FAILED)
        log.append(DshLogLevel.ERROR, DshScope.BOOT, "[boot] failed code=" + error.code + " detail=" + error.detail)
        ApplicationManager.getApplication().invokeLater { panel?.releasePage() }
        DshNotifications.error(project, error.summaryKey, *error.args.toTypedArray())
    }

    private fun telemetry(): DshTelemetryService? =
        runCatching { project.service<DshTelemetryService>() }.getOrNull()

    private fun uptimeMs(): Long {
        val started = engineStartedAt
        if (started <= 0) return 0
        return (System.currentTimeMillis() - started).coerceAtLeast(0)
    }

    private fun engineTelemetryStop(cause: String, uptimeMs: Long) {
        runCatching { telemetry()?.engineStopped(cause, uptimeMs) }
    }

    /** Passive loss: the restarting side sends engine_restart, so this side sends engine_lost. */
    private fun reportEngineLost(reason: String) {
        val pid = enginePid
        if (pid <= 0 || pid == lastLostPid || restartStartedAt > 0) return
        val current = telemetry() ?: return
        lastLostPid = pid
        val now = System.currentTimeMillis()
        val last = current.lastPeriodicEnd()
        val after = if (last in 1..now) now - last else 0
        runCatching { current.engineLost(reason, after) }
    }

    private fun reportRestart(ok: Boolean, failStage: String?) {
        val started = restartStartedAt
        if (started <= 0) return
        val reason = restartReason
        restartStartedAt = 0
        val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(0)
        runCatching { telemetry()?.engineRestarted(reason, elapsed, ok, failStage) }
    }

    private fun failStageFor(code: String): String = when (code) {
        "E_NODE_MISSING", "E_NODE_TOO_OLD", "E_ENGINE_MISSING", "E_ENGINE_UNSUPPORTED",
        "E_START_EXIT", "E_START_TIMEOUT", "E_HOME_UNWRITABLE", "E_PATCH_MISSING" -> "spawn"
        "E_COOKIE", "E_TAKEOVER", "E_BAD_TOKEN", "E_RECORD_LOST" -> "handshake"
        "E_PAGE_LOAD" -> "ready"
        else -> "other"
    }

    private fun setState(newState: DshState) {
        state = newState
        if (newState == DshState.READY) startRecordWatch() else stopRecordWatch()
        notifyChanged()
    }

    private fun notifyChanged() {
        val application = ApplicationManager.getApplication()
        val runnable = Runnable { listeners.forEach { it() } }
        if (application.isDispatchThread) runnable.run() else application.invokeLater(runnable)
    }

    override fun dispose() {
        runCatching { shutdownSync() }
        listeners.clear()
        heartbeatScheduler.shutdownNow()
    }
}
