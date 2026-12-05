package dev.dshstudio.jetbrains.telemetry

import java.util.UUID

/**
 * Facade with named methods only; there is no generic `track(name, props)`.
 * Each method builds, encodes and enqueues one row, and swallows every failure so
 * telemetry never affects the host.
 */
class DshTelemetryController(
    private val contract: DshTelemetryContract,
    private val baseContext: DshTelemetryContext,
    private val transport: DshTelemetryTransport,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val newEventId: () -> String = { "evt_" + UUID.randomUUID().toString().replace("-", "") },
    private val log: (String) -> Unit = {},
) {

    @Volatile
    private var enginePid: Long? = null

    @Volatile
    private var engineStartedAt: Long? = null

    @Volatile
    private var sessionIdHash: String? = null

    @Volatile
    private var lastPeriodicEndMs: Long = 0L

    fun setEngine(pid: Long, startedAt: Long?) {
        enginePid = pid.takeIf { it > 0 }
        engineStartedAt = startedAt?.takeIf { it > 0 }
    }

    fun clearEngine() {
        enginePid = null
        engineStartedAt = null
    }

    fun setSession(rawSessionId: String?) {
        sessionIdHash = DshTelemetryEncoder.hashSession(rawSessionId)
    }

    fun clearSession() {
        sessionIdHash = null
    }

    fun lastPeriodicEnd(): Long = lastPeriodicEndMs

    fun appLaunch(launchMs: Long, firstInstall: Boolean, installAgeDays: Long?) {
        val fields = linkedMapOf<String, Any?>(
            "launch_type" to "cold",
            "launch_ms" to launchMs.coerceAtLeast(0),
            "first_install" to if (firstInstall) "1" else "0",
        )
        if (installAgeDays != null && installAgeDays >= 0) fields["install_age_days"] = installAgeDays
        emit("app_launch", fields)
    }

    fun periodic(periodStart: Long, periodEnd: Long, foregroundMs: Long) {
        val start = periodStart.coerceAtLeast(0)
        val end = periodEnd.coerceAtLeast(start)
        lastPeriodicEndMs = end
        val fields = linkedMapOf<String, Any?>(
            "period_start" to start,
            "period_end" to end,
            "foreground_ms" to foregroundMs.coerceAtLeast(0),
        )
        baseContext.locale?.takeIf { it.isNotBlank() }?.let { fields["locale"] = it }
        emit("periodic", fields)
    }

    fun heartbeat(windowCount: Int, focusedCount: Int, machineActive: Boolean) {
        emit(
            "heartbeat",
            linkedMapOf(
                "window_count" to windowCount.coerceAtLeast(0),
                "focused_count" to focusedCount.coerceAtLeast(0),
                "machine_active" to if (machineActive) "1" else "0",
            ),
        )
    }

    fun sessionCreate(rawSessionId: String, entry: String, withContext: Boolean, contextCount: Int?) {
        val hash = DshTelemetryEncoder.hashSession(rawSessionId) ?: return
        val fields = linkedMapOf<String, Any?>(
            "entry" to enumValue("session_create", "entry", entry),
            "with_context" to if (withContext) "1" else "0",
            "session_id" to hash,
        )
        if (contextCount != null && contextCount >= 0) fields["context_count"] = contextCount
        sessionIdHash = hash
        emit("session_create", fields)
    }

    fun contextAttach(rawSessionId: String, entry: String, count: Int) {
        val hash = DshTelemetryEncoder.hashSession(rawSessionId) ?: return
        sessionIdHash = hash
        emit(
            "context_attach",
            linkedMapOf(
                "entry" to enumValue("context_attach", "entry", entry),
                "attach_count" to count.coerceAtLeast(0),
                "session_id" to hash,
            ),
        )
    }

    fun engineRestart(reason: String, restartMs: Long, ok: Boolean, failStage: String?) {
        val fields = linkedMapOf<String, Any?>(
            "restart_reason" to enumValue("engine_restart", "restart_reason", reason),
            "restart_ms" to restartMs.coerceAtLeast(0),
            "restart_ok" to if (ok) "1" else "0",
        )
        if (!ok && failStage != null) fields["fail_stage"] = enumValue("engine_restart", "fail_stage", failStage)
        emit("engine_restart", fields)
    }

    fun engineLost(reason: String, lostAfterMs: Long, rawSessionId: String? = null) {
        val fields = linkedMapOf<String, Any?>(
            "lost_reason" to enumValue("engine_lost", "lost_reason", reason),
            "lost_after_ms" to lostAfterMs.coerceAtLeast(0),
        )
        DshTelemetryEncoder.hashSession(rawSessionId)?.let { fields["session_id"] = it }
        emit("engine_lost", fields)
    }

    fun engineStop(cause: String, uptimeMs: Long, openSessions: Int? = null) {
        val fields = linkedMapOf<String, Any?>(
            "stop_cause" to enumValue("engine_stop", "stop_cause", cause),
            "uptime_ms" to uptimeMs.coerceAtLeast(0),
        )
        if (openSessions != null && openSessions >= 0) fields["open_sessions"] = openSessions
        emit("engine_stop", fields)
    }

    fun uncaughtError(typeName: String, module: String, fatal: Boolean, digest: String?) {
        val fields = linkedMapOf<String, Any?>(
            "error_type" to typeName.trim().take(120).ifEmpty { "unknown" },
            "error_module" to enumValue("uncaught_error", "error_module", module),
            "fatal" to if (fatal) "1" else "0",
        )
        DshTelemetryEncoder.sanitizeStackDigest(digest)?.let { fields["stack_digest"] = it }
        emit("uncaught_error", fields)
    }

    private fun emit(event: String, fields: Map<String, Any?>) {
        try {
            val spec = contract.event(event) ?: return
            val context = baseContext.copy(
                enginePid = enginePid ?: baseContext.enginePid,
                engineStartedAt = engineStartedAt ?: baseContext.engineStartedAt,
            )
            val merged = mergeSession(fields, spec)
            val missing = spec.required.filter { name ->
                name !in IMPLICIT && DshTelemetryEncoder.wireValue(merged[name]) == null
            }
            if (missing.isNotEmpty()) {
                log("telemetry: dropped a " + event + " row missing " + missing.joinToString(","))
                return
            }
            val line = DshTelemetryEncoder.encode(
                contract = contract,
                context = context,
                event = event,
                ts = clock(),
                eventId = newEventId(),
                fields = merged,
            )
            transport.enqueue(line)
        } catch (error: Exception) {
            log("telemetry: dropped a " + event + " row: " + (error.message ?: error.javaClass.simpleName))
        }
    }

    /** Session events carry the current session hash unless the caller supplied one. */
    private fun mergeSession(fields: Map<String, Any?>, spec: DshTelemetryEvent): Map<String, Any?> {
        if ("session_id" in fields) return fields
        if (sessionIdHash == null) return fields
        val needsSession = "session_id" in spec.required || "session_id" in spec.optional
        if (!needsSession) return fields
        val merged = LinkedHashMap(fields)
        merged["session_id"] = sessionIdHash
        return merged
    }

    private companion object {
        /** Fields injected by the context rather than `fields`; required-field checks skip them. */
        val IMPLICIT = setOf(
            "event", "event_id", "ts", "schema_version", "product", "anon_id", "app_version", "platform",
            "device_scope", "host", "window_id", "host_version", "os_version", "os_arch",
            "launcher_host", "engine_version", "engine_pid", "engine_started_at",
        )
    }

    private fun enumValue(event: String, field: String, value: String): String {
        val allowed = contract.event(event)?.enums?.get(field)
        if (allowed.isNullOrEmpty()) return value
        return if (value in allowed) value else "other"
    }
}
