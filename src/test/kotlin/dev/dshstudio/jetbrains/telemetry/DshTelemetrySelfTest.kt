package dev.dshstudio.jetbrains.telemetry

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import kotlin.system.exitProcess

/**
 * Host-side self-test. Runs as a plain main with no JUnit dependency and covers
 * contracts, vectors, identity, outbox, and event construction.
 */
object DshTelemetrySelfTestRunner {
    private var checks = 0
    private var failures = 0

    private fun check(name: String, condition: Boolean, detail: String? = null) {
        checks += 1
        if (condition) return
        failures += 1
        println("FAIL $name" + (detail?.let { ": $it" } ?: ""))
    }

    private fun equal(name: String, actual: Any?, expected: Any?) {
        check(name, actual == expected, "expected <$expected>, got <$actual>")
    }

    fun run(): Int {
        coreTests()
        identityTests()
        transportTests()
        controllerTests()
        endpointTests()
        return if (failures == 0) {
            println("宿主侧自测通过：$checks 项")
            0
        } else {
            println("宿主侧自测失败：$failures/$checks")
            1
        }
    }

    private fun loadContract(): DshTelemetryContract {
        val stream = DshTelemetrySelfTestRunner::class.java.classLoader
            .getResourceAsStream(DshTelemetryContract.RESOURCE)
        check("contract resource exists", stream != null)
        val contract = DshTelemetryContract.fromStream(stream)
        check("contract is valid", contract != null)
        return contract ?: error("contract missing")
    }

    private fun coreTests() {
        val contract = loadContract()

        val fields = contract.fields
        check("fields never use __tag__", fields.keys.none { it.startsWith("__tag__") })
        check("fields never contain client_ip", fields.keys.none { it.contains("client_ip") })
        check("server metadata documents the client ip", contract.serverMetadata.containsKey("__tag____client_ip__"))
        check("denylist is not empty", contract.denylist.isNotEmpty())
        check("common fields are all-scope", listOf("event", "ts", "anon_id", "device_scope").all { fields[it]?.scope == "all" })

        val disclosure = contract.disclosureText()
        check("disclosure has the collected section", disclosure.contains("We collect"))
        check("disclosure has the never-collected section", disclosure.contains("We never collect"))
        check("disclosure has the server section", disclosure.contains("Recorded automatically"))
        check("disclosure names the client ip", disclosure.contains("__tag____client_ip__"))
        check("disclosure names the denylist", contract.denylist.all { disclosure.contains(it) })

        // With both repositories present, each mirrored copy must match its source byte for byte.
        val repoRoot = Paths.get("..", "dsh-studio-for-vscode")
        val mirrors = listOf(
            "telemetry/contract.json" to "telemetry/contract.json",
            "telemetry/vectors/cases.json" to "telemetry/vectors/cases.json",
            "telemetry/vectors/expected.jsonl" to "telemetry/vectors/expected.jsonl",
            "telemetry-backend/lib/index.js" to "telemetry-backend/lib/index.js",
            "telemetry-backend/package.json" to "telemetry-backend/package.json",
        )
        var mirrorChecked = 0
        for ((resource, sourcePath) in mirrors) {
            val source = repoRoot.resolve(sourcePath)
            if (!Files.isRegularFile(source)) continue
            val resourceStream = DshTelemetrySelfTestRunner::class.java.classLoader.getResourceAsStream(resource)
            check("mirror resource exists: $resource", resourceStream != null)
            if (resourceStream == null) continue
            val packed = resourceStream.use { it.readBytes() }
            equal(
                "mirror matches the source: $resource",
                sha256Hex(packed),
                sha256Hex(Files.readAllBytes(source)),
            )
            mirrorChecked += 1
        }
        if (mirrorChecked == 0) println("skip: source repository not present at $repoRoot")

        // expected.jsonl holds one event per line; the encoder must match it byte for byte.
        val casesStream = DshTelemetrySelfTestRunner::class.java.classLoader
            .getResourceAsStream("telemetry/vectors/cases.json")
        check("vectors resource exists", casesStream != null)
        val expectedStream = DshTelemetrySelfTestRunner::class.java.classLoader
            .getResourceAsStream("telemetry/vectors/expected.jsonl")
        check("expected resource exists", expectedStream != null)
        if (casesStream == null || expectedStream == null) return
        val vectors = JsonParser.parseString(casesStream.bufferedReader().readText()).asJsonObject
        val expected = expectedStream.bufferedReader().readLines().filter { it.isNotEmpty() }
        val common = objectToMap(vectors.getAsJsonObject("common"))
        val cases = vectors.getAsJsonArray("cases")
        equal("vector count", cases.size(), expected.size)
        for (index in 0 until cases.size()) {
            val item = cases[index].asJsonObject
            val name = item.get("name").asString
            val row = item.getAsJsonObject("row")?.let { objectToMap(it) } ?: emptyMap()
            val fieldsMap = item.getAsJsonObject("fields")?.let { objectToMap(it) } ?: emptyMap()
            val event = item.get("event").asString
            val eventId = item.get("event_id").asString
            val ts = item.get("ts").asLong

            val context = DshTelemetryContext(
                anonId = text(common["anon_id"]) ?: "",
                deviceScope = text(common["device_scope"]) ?: "",
                appVersion = text(common["app_version"]) ?: "",
                platform = text(common["platform"]) ?: "",
                host = text(row["host"]),
                windowId = text(row["window_id"]),
                hostVersion = text(row["host_version"]),
                osVersion = text(row["os_version"]),
                osArch = text(row["os_arch"]),
                launcherHost = text(row["launcher_host"]),
                engineVersion = text(row["engine_version"]),
                enginePid = number(row["engine_pid"]),
                engineStartedAt = number(row["engine_started_at"]),
            )
            val encoded = runCatching {
                DshTelemetryEncoder.encode(contract, context, event, ts, eventId, fieldsMap)
            }.getOrElse { error ->
                check("encode $name", false, error.message)
                continue
            }
            equal("encode $name", encoded, expected[index])

            val merged = LinkedHashMap<String, Any?>()
            merged.putAll(common)
            merged.putAll(row)
            merged["event"] = event
            merged["event_id"] = eventId
            merged["ts"] = ts
            merged.putAll(fieldsMap)
            equal("canonical $name", DshTelemetryEncoder.canonicalize(merged), expected[index])

            val parsed = JsonParser.parseString(expected[index]).asJsonObject
            check("$name has only string values", parsed.entrySet().all { it.value.isJsonPrimitive && it.value.asJsonPrimitive.isString })
            check("$name has no nulls", parsed.entrySet().none { it.value.isJsonNull })
            val spec = contract.event(event)
            check("$name has every required field", spec != null && spec.required.all { parsed.has(it) })
        }

        // Canonical form: sorted keys, empty values dropped, numbers and booleans as strings.
        equal(
            "canonical sorting and dropping",
            DshTelemetryEncoder.canonicalize(linkedMapOf("z" to 1, "a" to "", "b" to null, "d" to 0, "e" to false)),
            "{\"d\":\"0\",\"e\":\"false\",\"z\":\"1\"}",
        )
        equal("hashSession stable", DshTelemetryEncoder.hashSession("session-abc-123"), DshTelemetryEncoder.hashSession("session-abc-123"))
        check("hashSession differs", DshTelemetryEncoder.hashSession("a") != DshTelemetryEncoder.hashSession("b"))
        equal("official provider", DshTelemetryEncoder.normalizeProvider("deepseek-official"), "deepseek-official" to "official")
        equal("custom provider", DshTelemetryEncoder.normalizeProvider("my-proxy"), "custom" to "custom")
        equal("unknown provider", DshTelemetryEncoder.normalizeProvider(""), "unknown" to "unknown")
        equal(
            "stack digest only keeps file:line:column",
            DshTelemetryEncoder.stackDigest(RuntimeException("at DshPanel.kt:42:17")),
            "DshPanel.kt:42:17",
        )
        equal("stack digest missing returns null", DshTelemetryEncoder.stackDigest(RuntimeException("no location")), null)
        equal(
            "stack digest sanitizes an arbitrary path",
            DshTelemetryEncoder.sanitizeStackDigest("at /Users/secret/project/DshPanel.kt:42:17"),
            "DshPanel.kt:42:17",
        )
    }

    private fun identityTests() {
        val base = Files.createTempDirectory("dsh-tlm-selftest")
        try {
            val home = base.resolve("home")
            val privateDir = base.resolve("private")
            val first = DshTelemetryIdentityResolver.resolve(home, privateDir, 1_000L) { count -> ByteArray(count) { 0xAB.toByte() } }
            check("identity resolves", first != null)
            first ?: return
            val deviceId = "ab".repeat(32)
            val expectedAnon = "anon_" + sha256Hex(DshTelemetryIdentityResolver.SALT + ":" + deviceId).take(16)
            equal("anon id derivation", first.anonId, expectedAnon)
            equal("shared scope", first.deviceScope, "shared")
            equal("first install", first.firstInstall, true)
            equal("first install has no age", first.installAgeDays, null)
            val deviceFile = home.resolve("telemetry").resolve(DshTelemetryIdentityResolver.DEVICE_FILE_NAME)
            check("device file exists", Files.isRegularFile(deviceFile))
            equal("device file content", Files.readString(deviceFile).trim(), deviceId)
            val perms = runCatching { Files.getPosixFilePermissions(deviceFile) }.getOrNull()
            if (perms != null) {
                equal(
                    "device file is 0600",
                    perms,
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                )
            }

            val second = DshTelemetryIdentityResolver.resolve(home, privateDir, 1_000L + 86_400_000L) { count -> ByteArray(count) { 0xCD.toByte() } }
            check("identity reread", second != null)
            second ?: return
            equal("identity is stable", second.anonId, first.anonId)
            equal("not first install anymore", second.firstInstall, false)
            equal("install age in days", second.installAgeDays, 1L)

            // Unwritable shared file: fall back to host-private storage and mark the scope host.
            val brokenHome = base.resolve("broken-home")
            Files.writeString(brokenHome, "not a directory")
            val fallback = DshTelemetryIdentityResolver.resolve(brokenHome, base.resolve("private2"), 2_000L) { count ->
                ByteArray(count) { 0x11.toByte() }
            }
            check("fallback resolves", fallback != null)
            fallback ?: return
            equal("fallback scope", fallback.deviceScope, "host")
            check("fallback anon is not the shared one", fallback.anonId != first.anonId)
            check(
                "fallback private device file exists",
                Files.isRegularFile(base.resolve("private2").resolve(DshTelemetryIdentityResolver.DEVICE_FILE_NAME)),
            )

            // Corrupt shared file: leave it untouched and fall back to host.
            val corruptHome = base.resolve("corrupt-home")
            val telemetryDir = corruptHome.resolve("telemetry")
            Files.createDirectories(telemetryDir)
            val corrupt = telemetryDir.resolve(DshTelemetryIdentityResolver.DEVICE_FILE_NAME)
            Files.writeString(corrupt, "bad")
            val fromCorrupt = DshTelemetryIdentityResolver.resolve(corruptHome, base.resolve("private3"), 3_000L) { count ->
                ByteArray(count) { 0x22.toByte() }
            }
            check("corrupt shared file falls back", fromCorrupt != null && fromCorrupt.deviceScope == "host")
            equal("corrupt shared file is not rewritten", Files.readString(corrupt), "bad")
        } finally {
            deleteTree(base)
        }
    }

    private fun transportTests() {
        val params = DshTelemetryParams(
            flushThreshold = 3,
            flushDelayMs = 1_000,
            batchMax = 2,
            queueMax = 3,
            httpTimeoutMs = 500,
            retryMs = listOf(1_000L, 2_000L),
            retryJitter = 0.0,
            periodicMs = 60_000,
            heartbeatFastMs = 180_000,
            heartbeatSlowMs = 360_000,
            heartbeatPreemptMs = 270_000,
        )
        var now = 10_000L
        val http = FakeHttp()
        val transport = DshTelemetryTransport("https://example.invalid/WebTracks", null, http, params, clock = { now }, random = { 0.5 })
        check("empty queue", transport.size() == 0)
        transport.enqueue(row("e1", "1"))
        transport.enqueue(row("e2", "2"))
        equal("below threshold", transport.size(), 2)
        check("not due below threshold", !transport.maybeFlush())
        equal("still queued", transport.size(), 2)

        transport.enqueue(row("e3", "3"))
        check("flush at threshold", transport.maybeFlush())
        equal("batch max respected", http.bodies.size, 1)
        equal("first batch size", http.logs(http.bodies[0]).size(), 2)
        equal("remaining one", transport.size(), 1)
        check("second batch", transport.maybeFlush(force = true))
        equal("drained", transport.size(), 0)

        // A failed batch is kept whole and retried after the backoff delay.
        http.status = 500
        transport.enqueue(row("e4", "4"))
        check("attempt failed", transport.maybeFlush(force = true))
        equal("failed batch kept", transport.size(), 1)
        equal("next due is backoff", transport.nextDue(now), now + 1_000L)
        now += 999
        check("not due before backoff", !transport.maybeFlush())
        now += 1
        http.status = 200
        check("retry succeeds", transport.maybeFlush())
        equal("retry drained", transport.size(), 0)

        // On overflow the oldest row is dropped and the next row carries dropped_count.
        val overflowHttp = FakeHttp()
        val overflow = DshTelemetryTransport("https://example.invalid/WebTracks", null, overflowHttp, params.copy(queueMax = 2), clock = { now }, random = { 0.5 })
        overflow.enqueue(row("o1", "1"))
        overflow.enqueue(row("o2", "2"))
        overflow.enqueue(row("o3", "3"))
        equal("queue cap", overflow.size(), 2)
        equal("dropped count", overflow.dropped(), 1L)
        overflow.maybeFlush(force = true)
        equal("overflow batch", overflowHttp.logs(overflowHttp.bodies[0]).size(), 2)
        equal(
            "dropped_count rides the first row",
            overflowHttp.logs(overflowHttp.bodies[0])[0].asJsonObject.get("dropped_count").asString,
            "1",
        )
        equal("oldest survived", overflowHttp.logs(overflowHttp.bodies[0])[0].asJsonObject.get("event_id").asString, "o2")

        val dir = Files.createTempDirectory("dsh-tlm-queue")
        try {
            val store = DshTelemetryQueueStore(dir.resolve("queue.json"))
            val persistedHttp = FakeHttp()
            val first = DshTelemetryTransport("https://example.invalid/WebTracks", store, persistedHttp, params, clock = { now })
            first.enqueue(row("p1", "1"))
            first.enqueue(row("p2", "2"))
            val second = DshTelemetryTransport("https://example.invalid/WebTracks", store, FakeHttp(), params, clock = { now })
            equal("queue survives a restart", second.size(), 2)
            second.clear()
            equal("clear empties the queue", second.size(), 0)
            check("clear deletes the file", !Files.exists(dir.resolve("queue.json")))

            // Corrupt rows are dropped at load time and never poison the batch.
            Files.writeString(
                dir.resolve("queue.json"),
                "[\"not-json\"," + DshTelemetryEncoder.jsonString(row("good", "1")) + "]",
            )
            val recovered = DshTelemetryTransport("https://example.invalid/WebTracks", store, FakeHttp(), params, clock = { now })
            equal("corrupt lines dropped", recovered.size(), 1)
        } finally {
            deleteTree(dir)
        }
    }

    private fun controllerTests() {
        val contract = loadContract()
        val http = FakeHttp()
        val params = DshTelemetryParams.from(contract).copy(flushThreshold = 1000, batchMax = 500, queueMax = 5000)
        val transport = DshTelemetryTransport("https://example.invalid/WebTracks", null, http, params)
        val context = DshTelemetryContext(
            anonId = "anon_0123456789abcdef",
            deviceScope = "shared",
            appVersion = "0.3.5",
            platform = "darwin-arm64",
            host = "jetbrains",
            windowId = "win_ab12cd34ef56ab78",
            hostVersion = "IC-262.1",
            osVersion = "15.2.0",
            osArch = "arm64",
            launcherHost = "jetbrains",
            locale = "zh-CN",
        )
        var tick = 1L
        val controller = DshTelemetryController(
            contract = contract,
            baseContext = context,
            transport = transport,
            clock = { tick },
            newEventId = { "evt_test_" + tick },
        )
        controller.appLaunch(1234, firstInstall = true, installAgeDays = null)
        controller.periodic(1000, 61_000, foregroundMs = 0)
        controller.heartbeat(1, 1, machineActive = true)
        controller.sessionCreate("session-abc-123", "editor_context_menu", withContext = true, contextCount = 2)
        controller.contextAttach("session-abc-123", "explorer_context_menu", 3)
        controller.engineRestart("manual", 12, ok = false, failStage = "spawn")
        controller.engineLost("port_unreachable", 60_000)
        controller.engineStop("manual", 600_000, openSessions = null)
        controller.uncaughtError("IllegalStateException", "extension_host", fatal = false, digest = "DshPanel.kt:42:17")
        check("controller flush", transport.maybeFlush(force = true))
        equal("one request", http.bodies.size, 1)
        val logs = http.logs(http.bodies[0])
        equal("event count", logs.size(), 9)
        val expectedOrder = listOf(
            "app_launch", "periodic", "heartbeat", "session_create", "context_attach",
            "engine_restart", "engine_lost", "engine_stop", "uncaught_error",
        )
        for (index in 0 until logs.size()) {
            val row = logs[index].asJsonObject
            equal("event order $index", row.get("event").asString, expectedOrder[index])
            check("all values are strings ${expectedOrder[index]}", row.entrySet().all { it.value.isJsonPrimitive && it.value.asJsonPrimitive.isString })
            val spec = contract.event(expectedOrder[index])
            check("required fields ${expectedOrder[index]}", spec != null && spec.required.all { row.has(it) })
            check("no client ip field ${expectedOrder[index]}", !row.has("__tag____client_ip__"))
        }
        val launch = logs[0].asJsonObject
        equal("first install", launch.get("first_install").asString, "1")
        check("no install age on first install", !launch.has("install_age_days"))
        val periodic = logs[1].asJsonObject
        equal("foreground zero is explicit", periodic.get("foreground_ms").asString, "0")
        equal("locale is sent on the periodic row", periodic.get("locale").asString, "zh-CN")
        check("periodic keeps host_version", periodic.has("host_version"))
        val sessionCreate = logs[3].asJsonObject
        equal("session hash", sessionCreate.get("session_id").asString, DshTelemetryEncoder.hashSession("session-abc-123"))
        equal("with context", sessionCreate.get("with_context").asString, "1")
        val restart = logs[5].asJsonObject
        equal("fail stage", restart.get("fail_stage").asString, "spawn")
        val lost = logs[6].asJsonObject
        equal("lost session from cache", lost.get("session_id").asString, DshTelemetryEncoder.hashSession("session-abc-123"))
        val stop = logs[7].asJsonObject
        check("open_sessions omitted when unknown", !stop.has("open_sessions"))
        equal("stop cause", stop.get("stop_cause").asString, "manual")
    }

    private fun endpointTests() {
        check("valid https endpoint", DshTelemetryEndpoint.isValid("https://tls.example.com/WebTracks?ProjectId=p&TopicId=t"))
        check("empty endpoint is off", !DshTelemetryEndpoint.isValid(""))
        check("ftp endpoint rejected", !DshTelemetryEndpoint.isValid("ftp://example.com/x"))
        check("credentials endpoint rejected", !DshTelemetryEndpoint.isValid("https://user:pass@example.com/x"))
        check("public plain http rejected", !DshTelemetryEndpoint.isValid("http://example.com/WebTracks"))
        check("loopback http allowed", DshTelemetryEndpoint.isValid("http://127.0.0.1:9000/WebTracks"))
    }

    // ---- helpers ----

    private class FakeHttp(var status: Int = 200) : DshTelemetryHttp {
        val bodies = mutableListOf<ByteArray>()
        override fun post(endpoint: String, body: ByteArray, timeoutMs: Long): Int {
            bodies += body
            return status
        }

        fun logs(body: ByteArray): com.google.gson.JsonArray =
            JsonParser.parseString(String(body, StandardCharsets.UTF_8)).asJsonObject.getAsJsonArray("Logs")
    }

    private fun row(id: String, ts: String): String = DshTelemetryEncoder.canonicalize(
        linkedMapOf(
            "event" to "periodic",
            "event_id" to id,
            "ts" to ts,
            "schema_version" to "2",
            "product" to "dsh-studio",
            "anon_id" to "anon_0123456789abcdef",
            "app_version" to "0.3.5",
            "platform" to "darwin-arm64",
            "device_scope" to "shared",
            "host" to "jetbrains",
            "window_id" to "win_ab12cd34ef56ab78",
            "host_version" to "IC-262.1",
            "os_version" to "15.2.0",
            "os_arch" to "arm64",
            "period_start" to ts,
            "period_end" to ts,
            "foreground_ms" to "0",
        ),
    )

    private fun objectToMap(json: JsonObject): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        for ((key, value) in json.entrySet()) {
            map[key] = when {
                value.isJsonNull -> null
                value.isJsonPrimitive && value.asJsonPrimitive.isString -> value.asString
                value.isJsonPrimitive && value.asJsonPrimitive.isNumber -> value.asLong
                value.isJsonPrimitive && value.asJsonPrimitive.isBoolean -> value.asBoolean
                else -> value.toString()
            }
        }
        return map
    }

    private fun text(value: Any?): String? = value as? String

    private fun number(value: Any?): Long? = when (value) {
        is Long -> value
        is Int -> value.toLong()
        else -> null
    }

    private fun deleteTree(root: Path) {
        runCatching {
            if (!Files.exists(root)) return
            Files.walk(root).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { path -> runCatching { Files.deleteIfExists(path) } }
            }
        }
    }
}

fun main() {
    exitProcess(DshTelemetrySelfTestRunner.run())
}
