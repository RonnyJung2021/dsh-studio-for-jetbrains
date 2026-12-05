package dev.dshstudio.jetbrains.telemetry

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.wm.IdeFrame
import com.intellij.openapi.wm.WindowManager
import com.intellij.util.messages.MessageBusConnection
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.dshstudio.jetbrains.DshConstants
import dev.dshstudio.jetbrains.DshScope
import dev.dshstudio.jetbrains.engine.DshHome
import dev.dshstudio.jetbrains.log.DshLogLevel
import dev.dshstudio.jetbrains.log.DshLogService
import dev.dshstudio.jetbrains.platform.Platform
import dev.dshstudio.jetbrains.settings.DshSettings
import java.lang.management.ManagementFactory
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Host-side telemetry: identity, outbox, periodic rows, heartbeats, focus time and
 * immediate events. While disabled it has no side effects; all work stays async on a
 * daemon timer, and `engine_stop` rows reach disk before any HTTP attempt.
 */
class DshTelemetryService(private val project: Project) : Disposable {

    private val log: DshLogService = project.service()
    private val settings: DshSettings = DshSettings.getInstance()
    private val lock = Any()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, DshConstants.TELEMETRY_THREAD).apply { isDaemon = true }
    }

    private val windowId = "win_" + UUID.randomUUID().toString().replace("-", "").take(16)
    private val activeState = AtomicBoolean(false)

    private var tickTask: ScheduledFuture<*>? = null
    private var activationConnection: MessageBusConnection? = null
    private var controller: DshTelemetryController? = null
    private var transport: DshTelemetryTransport? = null
    private var identity: DshTelemetryIdentity? = null
    private var endpoint: String = ""
    private var context: DshTelemetryContext? = null
    private var params: DshTelemetryParams? = null

    @Volatile
    private var running = false

    @Volatile
    private var disposed = false

    private var foregroundAccumulatedMs = 0L
    private var foregroundSegmentStartNanos = 0L
    private var lastPeriodicStart = 0L
    private var nextPeriodicAt = 0L
    private var nextHeartbeatAt = 0L
    private var lastHeartbeatAt = 0L
    private var lastHeartbeatActive: Boolean? = null

    @Volatile
    private var leader = false

    fun isRunning(): Boolean = running

    /** Called once the project is open and trusted; the only path that creates the shared device id. */
    fun start() {
        // Telemetry init must never fail the host: every exception is swallowed and this window disables.
        try {
            startInternal()
        } catch (error: Throwable) {
            runCatching {
                log.append(
                    DshLogLevel.WARN,
                    DshScope.TELEMETRY,
                    "[tlm] disabled after an internal error: " + error.javaClass.simpleName,
                )
            }
            runCatching { stop(clearQueue = false) }
        }
    }

    private fun startInternal() {
        if (disposed) return
        synchronized(lock) {
            if (running) return
            if (!settings.telemetryEnabled) {
                // Disabled at init means zero side effects: no directory, no file, no timer.
                log.append(DshLogLevel.INFO, DshScope.TELEMETRY, "[tlm] disabled by settings")
                return
            }
            val rawEndpoint = DshTelemetryEndpoint.read()
            if (!DshTelemetryEndpoint.isValid(rawEndpoint)) {
                log.append(DshLogLevel.INFO, DshScope.TELEMETRY, "[tlm] disabled: no endpoint in this build")
                return
            }
            val contract = DshTelemetryContract.fromStream(
                DshTelemetryService::class.java.classLoader.getResourceAsStream(DshTelemetryContract.RESOURCE),
            )
            if (contract == null) {
                log.append(DshLogLevel.WARN, DshScope.TELEMETRY, "[tlm] disabled: telemetry contract is missing or invalid")
                return
            }
            val resolved = DshTelemetryIdentityResolver.resolve(
                home = Paths.get(Platform.facts().home, DshTelemetryIdentityResolver.HOME_DIR_NAME),
                privateDir = privateTelemetryDir(),
                now = System.currentTimeMillis(),
            )
            if (resolved == null) {
                log.append(DshLogLevel.WARN, DshScope.TELEMETRY, "[tlm] disabled: no writable identity store")
                return
            }
            val telemetryParams = DshTelemetryParams.from(contract)
            // One queue file per project window, so concurrent windows never overwrite each
            // other; the name is a hash, not the project path.
            val queueStore = DshTelemetryQueueStore(queueFileFor(rawEndpoint))
            val transport = DshTelemetryTransport(
                endpoint = rawEndpoint,
                store = queueStore,
                http = DshJdkTelemetryHttp(),
                params = telemetryParams,
                clock = { System.currentTimeMillis() },
                random = { Math.random() },
                log = { message -> log.append(DshLogLevel.DEBUG, DshScope.TELEMETRY, message) },
            )
            val rowContext = DshTelemetryContext(
                anonId = resolved.anonId,
                deviceScope = resolved.deviceScope,
                appVersion = DshHome.pageVersion(),
                platform = platformTag(),
                host = "jetbrains",
                windowId = windowId,
                hostVersion = hostVersion(),
                osVersion = System.getProperty("os.version"),
                osArch = archTag(),
                launcherHost = "jetbrains",
                locale = currentLocale(),
            )
            val controller = DshTelemetryController(
                contract = contract,
                baseContext = rowContext,
                transport = transport,
                clock = { System.currentTimeMillis() },
                log = { message -> log.append(DshLogLevel.DEBUG, DshScope.TELEMETRY, message) },
            )

            this.endpoint = rawEndpoint
            this.identity = resolved
            this.context = rowContext
            this.params = telemetryParams
            this.transport = transport
            this.controller = controller
            this.running = true

            installActivationListener()
            val now = System.currentTimeMillis()
            lastPeriodicStart = now
            nextPeriodicAt = now + telemetryParams.periodicMs
            nextHeartbeatAt = 0L
            foregroundSegmentStartNanos = if (activeState.get()) System.nanoTime() else 0L
            tickTask = scheduler.scheduleWithFixedDelay(
                { runCatching { tick() } },
                DshConstants.TELEMETRY_TICK_MS,
                DshConstants.TELEMETRY_TICK_MS,
                TimeUnit.MILLISECONDS,
            )

            val uptime = ManagementFactory.getRuntimeMXBean().uptime
            controller.appLaunch(uptime.coerceAtLeast(0), resolved.firstInstall, resolved.installAgeDays)
            requestFlush()
            log.append(
                DshLogLevel.INFO,
                DshScope.TELEMETRY,
                "[tlm] enabled host=jetbrains scope=" + resolved.deviceScope + " queue=" + transport.size(),
            )
        }
    }

    fun stop(clearQueue: Boolean) {
        synchronized(lock) {
            if (!running) {
                if (clearQueue) {
                    transport?.clear()
                    clearProjectQueues()
                }
                return
            }
            running = false
            tickTask?.cancel(false)
            tickTask = null
            activationConnection?.disconnect()
            activationConnection = null
            val wasLeader = leader
            leader = false
            if (wasLeader) clearLock()
            if (clearQueue) {
                transport?.clear()
                clearProjectQueues()
            }
            controller?.clearEngine()
            controller?.clearSession()
            controller = null
            transport = null
            identity = null
            context = null
            params = null
            endpoint = ""
            foregroundAccumulatedMs = 0L
            foregroundSegmentStartNanos = 0L
            log.append(
                DshLogLevel.INFO,
                DshScope.TELEMETRY,
                if (clearQueue) "[tlm] disabled, local queue cleared" else "[tlm] stopped",
            )
        }
    }

    fun onSettingsChanged() {
        if (disposed) return
        if (!settings.telemetryEnabled) {
            stop(clearQueue = true)
            return
        }
        if (!running) start()
    }

    fun shutdownSync() {
        if (!running) return
        runCatching { sendFinalPeriodic() }
        runCatching { stop(clearQueue = false) }
    }

    /** Environment whitelist handed to the engine; empty while telemetry is off. */
    fun executionEnvironment(): Map<String, String> {
        if (!running) return emptyMap()
        val current = context ?: return emptyMap()
        val resolved = identity ?: return emptyMap()
        return linkedMapOf(
            "DSH_TELEMETRY_ENDPOINT" to endpoint,
            "DSH_TELEMETRY_ANON_ID" to resolved.anonId,
            "DSH_TELEMETRY_DEVICE_SCOPE" to resolved.deviceScope,
            "DSH_TELEMETRY_WINDOW_ID" to windowId,
            "DSH_TELEMETRY_LAUNCHER_HOST" to "jetbrains",
            "DSH_TELEMETRY_APP_VERSION" to current.appVersion,
            "DSH_TELEMETRY_PLATFORM" to current.platform,
            "DSH_TELEMETRY_OS_VERSION" to (current.osVersion ?: ""),
            "DSH_TELEMETRY_OS_ARCH" to (current.osArch ?: ""),
        )
    }

    fun setEngine(pid: Long, startedAt: Long?) {
        controller?.setEngine(pid, startedAt)
        controller?.clearSession()
    }

    fun clearEngine() {
        controller?.clearEngine()
        controller?.clearSession()
    }

    fun lastPeriodicEnd(): Long = controller?.lastPeriodicEnd() ?: 0L

    fun sessionCreated(rawSessionId: String, entry: String, withContext: Boolean, contextCount: Int?) {
        val current = controller ?: return
        runCatching { current.sessionCreate(rawSessionId, entry, withContext, contextCount) }
        requestFlush()
    }

    fun contextAttached(rawSessionId: String, entry: String, count: Int) {
        val current = controller ?: return
        runCatching { current.contextAttach(rawSessionId, entry, count) }
        requestFlush()
    }

    fun engineRestarted(reason: String, restartMs: Long, ok: Boolean, failStage: String?) {
        val current = controller ?: return
        runCatching { current.engineRestart(reason, restartMs, ok, failStage) }
        requestFlush()
    }

    fun engineLost(reason: String, lostAfterMs: Long, rawSessionId: String? = null) {
        val current = controller ?: return
        runCatching { current.engineLost(reason, lostAfterMs, rawSessionId) }
        requestFlush()
    }

    /** Called before stopping the engine: the row hits disk immediately; never call on the EDT. */
    fun engineStopped(cause: String, uptimeMs: Long, openSessions: Int? = null) {
        val current = controller ?: return
        runCatching { current.engineStop(cause, uptimeMs, openSessions) }
        requestFlush()
    }

    fun uncaughtError(typeName: String, module: String, fatal: Boolean, digest: String?) {
        val current = controller ?: return
        runCatching { current.uncaughtError(typeName, module, fatal, digest) }
        requestFlush()
    }

    /** Diagnostics only: queue depth and dropped count, no identifiers. */
    fun diagnostics(): String {
        val transport = transport ?: return if (running) "starting" else "off"
        return "queue=" + transport.size() + " dropped=" + transport.dropped()
    }

    override fun dispose() {
        disposed = true
        runCatching { shutdownSync() }
        runCatching { scheduler.shutdownNow() }
    }

    // ---- Scheduling ----

    private fun tick() {
        if (!running) return
        val current = controller ?: return
        val telemetryParams = params ?: return
        val sendTransport = transport ?: return
        val now = System.currentTimeMillis()

        if (now >= nextPeriodicAt) {
            val end = now
            val start = lastPeriodicStart.takeIf { it in 1..end } ?: end
            current.periodic(start, end, foregroundForPeriod())
            lastPeriodicStart = end
            nextPeriodicAt = end + telemetryParams.periodicMs
            sendTransport.maybeFlush(force = true)
        }

        heartbeatTick(now, telemetryParams, current, sendTransport)
        sendTransport.maybeFlush()
    }

    private fun heartbeatTick(
        now: Long,
        telemetryParams: DshTelemetryParams,
        current: DshTelemetryController,
        sendTransport: DshTelemetryTransport,
    ) {
        val active = activeState.get()
        val tierChanged = leader && lastHeartbeatActive != null && lastHeartbeatActive != active
        val due = now >= nextHeartbeatAt || (tierChanged && now - lastHeartbeatAt >= DshConstants.TELEMETRY_TICK_MS)
        if (!due) return

        val lockState = readLock()
        val mine = lockState != null && lockState.windowId == windowId
        if (mine) leader = true else if (leader) leader = false

        if (!leader) {
            val claimable = lockState == null || now - lockState.ts > telemetryParams.heartbeatPreemptMs
            if (!claimable) {
                nextHeartbeatAt = now + 60_000L
                return
            }
            // An empty lock can be claimed directly; preempting another window requires this window in front.
            if (lockState != null && !active) {
                nextHeartbeatAt = now + 60_000L
                return
            }
            writeLock(now)
            leader = true
        } else {
            writeLock(now)
        }

        val windows = ProjectManager.getInstance().openProjects.count { !it.isDisposed }
        // Machine-level foreground: any IDE window counts; the local active flag only gates
        // lock claims and the fast/slow tier.
        val anyActive = runCatching {
            WindowManager.getInstance().allProjectFrames.any { (it as? java.awt.Frame)?.isActive == true }
        }.getOrDefault(active)
        current.heartbeat(
            windowCount = windows,
            focusedCount = if (anyActive) 1 else 0,
            machineActive = anyActive,
        )
        lastHeartbeatAt = now
        lastHeartbeatActive = active
        nextHeartbeatAt = now + if (active) telemetryParams.heartbeatFastMs else telemetryParams.heartbeatSlowMs
        sendTransport.maybeFlush(force = true)
    }

    private fun sendFinalPeriodic() {
        val current = controller ?: return
        val telemetryParams = params ?: return
        val now = System.currentTimeMillis()
        val start = lastPeriodicStart.takeIf { it in 1..now } ?: (now - telemetryParams.periodicMs).coerceAtLeast(0)
        runCatching { current.periodic(start, now, foregroundForPeriod()) }
        lastPeriodicStart = now
    }

    private fun requestFlush() {
        if (!running) return
        runCatching {
            scheduler.execute {
                runCatching { transport?.maybeFlush(force = true) }
            }
        }
    }

    // ---- Focus accumulation (EDT callbacks touch memory only) ----

    private fun installActivationListener() {
        if (activationConnection != null) return
        val connection = ApplicationManager.getApplication().messageBus.connect(this)
        connection.subscribe(
            ApplicationActivationListener.TOPIC,
            object : ApplicationActivationListener {
                override fun applicationActivated(ideFrame: IdeFrame) {
                    if (ideFrame.project === project) setActive(true)
                }

                override fun applicationDeactivated(ideFrame: IdeFrame) {
                    if (ideFrame.project === project) setActive(false)
                }
            },
        )
        activationConnection = connection
        // Application.isActive is true whenever any window is focused, so only this
        // project's frame counts; an unavailable frame means background.
        val frame = runCatching { WindowManager.getInstance().getFrame(project) }.getOrNull()
        val active = runCatching { (frame as? java.awt.Frame)?.isActive == true }.getOrDefault(false)
        activeState.set(active)
    }

    private fun setActive(next: Boolean) {
        synchronized(lock) {
            if (!running) return
            val previous = activeState.getAndSet(next)
            if (previous == next) return
            val now = System.nanoTime()
            if (previous && foregroundSegmentStartNanos > 0L) {
                foregroundAccumulatedMs += ((now - foregroundSegmentStartNanos) / 1_000_000L).coerceAtLeast(0)
            }
            foregroundSegmentStartNanos = if (next) now else 0L
        }
    }

    private fun foregroundForPeriod(): Long {
        synchronized(lock) {
            val now = System.nanoTime()
            var total = foregroundAccumulatedMs
            if (activeState.get() && foregroundSegmentStartNanos > 0L) {
                total += ((now - foregroundSegmentStartNanos) / 1_000_000L).coerceAtLeast(0)
            }
            foregroundAccumulatedMs = 0L
            foregroundSegmentStartNanos = if (activeState.get()) now else 0L
            return total.coerceAtLeast(0)
        }
    }

    // ---- Private directory and small files ----

    private data class LockState(val windowId: String, val ts: Long)

    private fun privateTelemetryDir(): Path =
        Paths.get(PathManager.getSystemPath(), "dsh-studio", "telemetry")

    /** One queue per project window and endpoint; the file name holds only hashes. */
    private fun queueFileFor(endpoint: String): Path {
        val projectKey = sha256Hex(project.basePath ?: project.name ?: "unknown").take(16)
        val endpointKey = sha256Hex(endpoint).take(16)
        return privateTelemetryDir().resolve("queue-" + projectKey + "-" + endpointKey + ".json")
    }

    /** Deletes only this project's queue files; other projects and the shared home stay untouched. */
    private fun clearProjectQueues() {
        runCatching {
            val prefix = "queue-" + sha256Hex(project.basePath ?: project.name ?: "unknown").take(16) + "-"
            val dir = privateTelemetryDir()
            if (!Files.isDirectory(dir)) return
            val names = Files.list(dir).use { stream ->
                stream.map { it.fileName.toString() }
                    .filter { it.startsWith(prefix) && it.endsWith(".json") }
                    .toList()
            }
            names.forEach { name -> runCatching { Files.deleteIfExists(dir.resolve(name)) } }
        }
    }

    private fun lockFile(): Path = privateTelemetryDir().resolve("heartbeat-lock.json")

    private fun readLock(): LockState? {
        val file = lockFile()
        return runCatching {
            if (!Files.isRegularFile(file)) return null
            val parsed = JsonParser.parseString(Files.readString(file))
            if (!parsed.isJsonObject) return null
            val json = parsed.asJsonObject
            val id = json.get("window_id")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: return null
            val ts = json.get("ts")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong ?: return null
            LockState(id, ts)
        }.getOrNull()
    }

    private fun writeLock(now: Long) {
        val file = lockFile()
        runCatching {
            Files.createDirectories(file.parent)
            setPerms(file.parent, "rwx------")
            val temp = file.parent.resolve(file.fileName.toString() + ".tmp-" + ProcessHandle.current().pid() + "-" + System.nanoTime())
            val json = JsonObject().apply {
                addProperty("window_id", windowId)
                addProperty("ts", now)
            }
            Files.write(
                temp,
                (json.toString() + "\n").toByteArray(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            )
            setPerms(temp, "rw-------")
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    private fun clearLock() {
        val current = readLock() ?: return
        if (current.windowId != windowId) return
        runCatching { Files.deleteIfExists(lockFile()) }
    }

    private fun setPerms(path: Path, value: String) {
        runCatching { Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(value)) }
    }

    private fun hostVersion(): String = runCatching { ApplicationInfo.getInstance().fullVersion }.getOrNull() ?: "unknown"

    private fun currentLocale(): String {
        val configured = settings.locale
        if (configured != DshSettings.LOCALE_AUTO) return configured
        return runCatching { java.util.Locale.getDefault().toLanguageTag() }.getOrNull()?.takeIf { it.isNotBlank() } ?: "unknown"
    }

    /** Same platform tag source as the doctor line and the engine's `DSH_TELEMETRY_PLATFORM`. */
    private fun platformTag(): String = Platform.of(Platform.facts()).platformTag()

    private fun osTag(): String = Platform.of(Platform.facts()).osTag()

    private fun archTag(): String = Platform.of(Platform.facts()).archTag()
}
