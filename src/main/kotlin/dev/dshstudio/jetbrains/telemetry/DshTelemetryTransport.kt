package dev.dshstudio.jetbrains.telemetry

import com.google.gson.JsonParser
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

data class DshTelemetryParams(
    val flushThreshold: Int,
    val flushDelayMs: Long,
    val batchMax: Int,
    val queueMax: Int,
    val httpTimeoutMs: Long,
    val retryMs: List<Long>,
    val retryJitter: Double,
    val periodicMs: Long,
    val heartbeatFastMs: Long,
    val heartbeatSlowMs: Long,
    val heartbeatPreemptMs: Long,
) {
    companion object {
        fun from(contract: DshTelemetryContract): DshTelemetryParams = DshTelemetryParams(
            flushThreshold = contract.param("flush_threshold", 20).toInt().coerceIn(1, 500),
            flushDelayMs = contract.param("flush_delay_ms", 60_000).coerceIn(1_000, 3_600_000),
            batchMax = contract.param("batch_max", 100).toInt().coerceIn(1, 500),
            queueMax = contract.param("queue_max", 5000).toInt().coerceIn(1, 100_000),
            httpTimeoutMs = contract.param("http_timeout_ms", 10_000).coerceIn(500, 60_000),
            retryMs = contract.retryMs.ifEmpty { listOf(30_000L, 120_000L, 600_000L) },
            retryJitter = contract.retryJitter.takeIf { it in 0.0..1.0 } ?: 0.2,
            periodicMs = contract.param("periodic_ms", 60_000).coerceIn(5_000, 3_600_000),
            heartbeatFastMs = contract.param("heartbeat_fast_ms", 180_000).coerceIn(10_000, 3_600_000),
            heartbeatSlowMs = contract.param("heartbeat_slow_ms", 360_000).coerceIn(10_000, 3_600_000),
            heartbeatPreemptMs = contract.param("heartbeat_preempt_ms", 270_000).coerceIn(10_000, 3_600_000),
        )
    }
}

/** Send seam: a fake in tests, JDK HttpClient in production. */
interface DshTelemetryHttp {
    fun post(endpoint: String, body: ByteArray, timeoutMs: Long): Int
}

/** Redirects are never followed; following would hand the whole batch to another host. */
class DshJdkTelemetryHttp : DshTelemetryHttp {

    private val client: HttpClient by lazy {
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(3))
            .build()
    }

    override fun post(endpoint: String, body: ByteArray, timeoutMs: Long): Int {
        return runCatching {
            val request = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(Duration.ofMillis(timeoutMs.coerceAtLeast(200)))
                .header("Content-Type", "application/json")
                .header("x-tls-bodyrawsize", body.size.toString())
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build()
            client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
        }.getOrDefault(-1)
    }
}

/**
 * Queue storage in the host-private directory only: the shared home holds read-only
 * coordination files, and two processes writing one queue would duplicate or lose rows.
 */
class DshTelemetryQueueStore(private val path: Path) {

    fun load(): List<String> {
        return try {
            if (!Files.isRegularFile(path)) return emptyList()
            if (Files.size(path) > MAX_BYTES) {
                clear()
                return emptyList()
            }
            val parsed = JsonParser.parseString(Files.readString(path))
            if (!parsed.isJsonArray) return emptyList()
            parsed.asJsonArray.mapNotNull { element ->
                if (element.isJsonPrimitive && element.asJsonPrimitive.isString) element.asString else null
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun save(rows: List<String>): Boolean {
        return try {
            Files.createDirectories(path.parent)
            setPerms(path.parent, "rwx------")
            val temp = path.parent.resolve(
                path.fileName.toString() + ".tmp-" + ProcessHandle.current().pid() +
                    "-" + counter.incrementAndGet() + "-" + System.nanoTime(),
            )
            val body = rows.joinToString(prefix = "[", postfix = "]", separator = ",") { DshTelemetryEncoder.jsonString(it) }
            Files.write(temp, body.toByteArray(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            setPerms(temp, "rw-------")
            try {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING)
            }
            setPerms(path, "rw-------")
            true
        } catch (_: Exception) {
            // A failed write loses only this attempt; no retry and no throw.
            false
        }
    }

    fun clear() {
        runCatching { Files.deleteIfExists(path) }
    }

    private fun setPerms(target: Path, value: String) {
        runCatching { Files.setPosixFilePermissions(target, PosixFilePermissions.fromString(value)) }
    }

    private companion object {
        const val MAX_BYTES = 8L * 1024L * 1024L
        val counter = AtomicLong(0)
    }
}

/**
 * Batched backoff with single-flight sends. Queue mutations hold the lock while HTTP runs
 * outside it, so a slow send never blocks enqueue. A batch is removed only on success and
 * otherwise retried with the contract backoff and jitter.
 */
class DshTelemetryTransport(
    private val endpoint: String,
    private val store: DshTelemetryQueueStore?,
    private val http: DshTelemetryHttp,
    private val params: DshTelemetryParams,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val random: () -> Double = { Math.random() },
    private val log: (String) -> Unit = {},
) {

    private val lock = Any()
    private val rows = ArrayList<String>()
    private var dropped = 0L
    private var firstEnqueuedAt = 0L
    private var nextAttemptAt = 0L
    private var attempts = 0
    private var sending = false
    private var saveFailureLogged = false

    init {
        val loaded = store?.load() ?: emptyList()
        var valid = 0
        for (line in loaded) {
            if (isJsonObject(line)) {
                rows += line
                valid += 1
            }
        }
        if (valid != loaded.size) log("telemetry: dropped " + (loaded.size - valid) + " corrupt queue line(s)")
        if (rows.size > params.queueMax) {
            val overflow = rows.size - params.queueMax
            repeat(overflow) { rows.removeAt(0) }
            dropped = overflow.toLong()
        }
        // Rows loaded at startup need a fallback flush time, or nothing triggers before the next enqueue.
        if (rows.isNotEmpty()) firstEnqueuedAt = clock()
    }

    fun enqueue(line: String) {
        if (!isJsonObject(line)) return
        synchronized(lock) {
            if (rows.size >= params.queueMax) {
                rows.removeAt(0)
                dropped += 1
            }
            rows += line
            if (firstEnqueuedAt == 0L) firstEnqueuedAt = clock()
            persistLocked()
        }
    }

    fun size(): Int = synchronized(lock) { rows.size }

    fun dropped(): Long = synchronized(lock) { dropped }

    /** Called by the scheduler; sends only when due. Returns whether a request was attempted. */
    fun maybeFlush(force: Boolean = false, timeoutOverride: Long? = null): Boolean {
        val now = clock()
        val batch: List<String>
        val budget: Long
        synchronized(lock) {
            if (sending || rows.isEmpty()) return false
            if (!force) {
                if (now < nextAttemptAt) return false
                val dueBySize = rows.size >= params.flushThreshold
                val dueByAge = firstEnqueuedAt > 0L && now - firstEnqueuedAt >= params.flushDelayMs
                if (!dueBySize && !dueByAge) return false
            }
            sending = true
            val count = minOf(params.batchMax, rows.size)
            val first = if (dropped > 0) DshTelemetryEncoder.addField(rows[0], "dropped_count", dropped.toString()) else rows[0]
            batch = ArrayList(count)
            batch += first
            for (index in 1 until count) batch += rows[index]
            budget = timeoutOverride ?: params.httpTimeoutMs
        }
        val ok = try {
            http.post(endpoint, bodyOf(batch), budget.coerceAtLeast(200)) == 200
        } catch (_: Exception) {
            false
        }
        synchronized(lock) {
            sending = false
            val current = clock()
            if (ok) {
                repeat(batch.size) { if (rows.isNotEmpty()) rows.removeAt(0) }
                dropped = 0
                attempts = 0
                nextAttemptAt = 0
                firstEnqueuedAt = if (rows.isEmpty()) 0 else current
                persistLocked()
            } else {
                attempts += 1
                nextAttemptAt = current + backoff(attempts)
                persistLocked()
            }
        }
        return true
    }

    /** Bounded flush for window close and exit; never blocks the host indefinitely. */
    fun flushBlocking(budgetMs: Long): Boolean {
        val deadline = clock() + budgetMs.coerceAtLeast(0)
        while (size() > 0 && clock() < deadline) {
            val before = size()
            val remaining = (deadline - clock()).coerceAtLeast(200)
            maybeFlush(force = true, timeoutOverride = remaining)
            // No progress means stop, so the shutdown path never retries in a loop.
            if (size() >= before) break
        }
        return size() == 0
    }

    fun nextDue(now: Long): Long? = synchronized(lock) {
        if (rows.isEmpty()) return null
        if (rows.size >= params.flushThreshold) return now
        if (nextAttemptAt > now) return nextAttemptAt
        if (nextAttemptAt in 1..now) return now
        if (firstEnqueuedAt > 0L) return (firstEnqueuedAt + params.flushDelayMs).coerceAtLeast(now)
        return now
    }

    fun clear() {
        synchronized(lock) {
            rows.clear()
            dropped = 0
            firstEnqueuedAt = 0
            nextAttemptAt = 0
            attempts = 0
            store?.clear()
        }
    }

    private fun persistLocked() {
        val queue = store ?: return
        try {
            if (queue.save(rows)) {
                saveFailureLogged = false
            } else if (!saveFailureLogged) {
                saveFailureLogged = true
                log("telemetry: cannot persist the private queue; keeping it in memory")
            }
        } catch (_: Exception) {
            if (!saveFailureLogged) {
                saveFailureLogged = true
                log("telemetry: cannot persist the private queue; keeping it in memory")
            }
        }
    }

    private fun bodyOf(batch: List<String>): ByteArray {
        val builder = StringBuilder(batch.size * 256)
        builder.append("{\"Logs\":[")
        for ((index, line) in batch.withIndex()) {
            if (index > 0) builder.append(',')
            builder.append(line)
        }
        builder.append("]}")
        return builder.toString().toByteArray(StandardCharsets.UTF_8)
    }

    private fun backoff(attempt: Int): Long {
        val list = params.retryMs
        val base = list[(attempt - 1).coerceIn(0, list.size - 1)]
        val jitter = params.retryJitter
        val factor = 1.0 - jitter + random() * jitter * 2.0
        return (base * factor).toLong().coerceAtLeast(0)
    }

    private fun isJsonObject(line: String): Boolean {
        if (line.length < 2 || line.first() != '{' || line.last() != '}') return false
        return runCatching { JsonParser.parseString(line).isJsonObject }.getOrDefault(false)
    }
}
