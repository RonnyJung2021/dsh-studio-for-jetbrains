package dev.dshstudio.jetbrains.engine

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.extensions.PluginId
import dev.dshstudio.jetbrains.DshConstants
import dev.dshstudio.jetbrains.log.DshLogLevel
import dev.dshstudio.jetbrains.log.DshLogService
import dev.dshstudio.jetbrains.DshScope
import dev.dshstudio.jetbrains.platform.Platform
import dev.dshstudio.jetbrains.platform.PlatformOps
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** JSON helper; HTML escaping is off so quotes survive injection into scripts. */
object DshJson {
    val gson: Gson = GsonBuilder().disableHtmlEscaping().create()

    fun stringOrNull(value: JsonElement?): String? =
        if (value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString) value.asString else null

    fun intOrNull(value: JsonElement?): Int? {
        if (value == null || !value.isJsonPrimitive) return null
        val primitive = value.asJsonPrimitive
        return if (primitive.isNumber) runCatching { primitive.asInt }.getOrNull() else null
    }

    fun longOrNull(value: JsonElement?): Long? {
        if (value == null || !value.isJsonPrimitive) return null
        val primitive = value.asJsonPrimitive
        return if (primitive.isNumber) runCatching { primitive.asLong }.getOrNull() else null
    }

    fun obj(value: JsonElement?): JsonObject? =
        if (value != null && value.isJsonObject) value.asJsonObject else null
}

/** Files under `<home>`: the record, heartbeats, the lock, and the patch/page unpacking. */
class DshHome(
    private val home: Path,
    private val log: DshLogService,
    private val platform: PlatformOps = Platform.of(Platform.facts()),
) {

    fun path(): Path = home

    fun ensure(): Boolean {
        return try {
            Files.createDirectories(home)
            applyPrivateMode(home, directory = true)
            Files.isWritable(home)
        } catch (error: Exception) {
            log.append(DshLogLevel.WARN, DshScope.ENV, "[env] cannot prepare home: " + error.message)
            false
        }
    }

    /** Applies POSIX permissions; where unsupported, logs the downgrade once and never blocks. */
    fun applyPrivateMode(path: Path, directory: Boolean) {
        val permissions = platform.privatePermissions(directory)
        if (permissions == null) {
            if (posixWarningLogged.compareAndSet(false, true)) {
                log.append(
                    DshLogLevel.WARN,
                    DshScope.ENV,
                    "[env] posix perms unsupported on " + platform.platformTag() +
                        "; token protection relies on the user profile ACL",
                )
            }
            return
        }
        runCatching { Files.setPosixFilePermissions(path, permissions) }
            .onFailure {
                log.append(
                    DshLogLevel.WARN,
                    DshScope.ENV,
                    "[env] cannot set permissions on " + path + ": " + it.message,
                )
            }
    }

    // ---- Patch files and page plugin unpacking ----

    /**
     * Unpacks the page plugin under a versioned system directory and writes the patch file;
     * old version directories are kept.
     */
    fun prepareOverlay(pluginVersion: String, includeTelemetry: Boolean): Path {
        val system = PathManager.getSystemPath()
        val pageRoot = Paths.get(system, "dsh-studio", "page", pluginVersion)
        Files.createDirectories(pageRoot)
        unpack(DshConstants.PAGE_PACKAGE, "page", pageRoot.resolve(DshConstants.PAGE_PACKAGE), PAGE_FILES)

        val rows = mutableListOf(insertRow(DshConstants.PAGE_PACKAGE, pageRoot))
        if (includeTelemetry) {
            val telemetryRoot = Paths.get(system, "dsh-studio", "telemetry-backend", pluginVersion)
            Files.createDirectories(telemetryRoot)
            unpack(
                DshConstants.TELEMETRY_PACKAGE,
                "telemetry-backend",
                telemetryRoot.resolve(DshConstants.TELEMETRY_PACKAGE),
                TELEMETRY_FILES,
            )
            rows += insertRow(DshConstants.TELEMETRY_PACKAGE, telemetryRoot)
        }
        return writePatchFile(rows)
    }

    private fun unpack(pluginId: String, resourcePrefix: String, target: Path, files: List<String>) {
        val missing = files.filter { javaClass.classLoader.getResource("$resourcePrefix/$it") == null }
        if (missing.isNotEmpty()) {
            throw DshFailureException(
                "E_PATCH_MISSING",
                "failure.patchMissing",
                "resources missing in jar: " + missing.joinToString(", ") + " -> " + target,
            )
        }
        val allPresent = files.all { Files.isRegularFile(target.resolve(it)) }
        if (allPresent) return
        for (name in files) {
            val bytes = javaClass.classLoader.getResourceAsStream("$resourcePrefix/$name")?.use { it.readBytes() }
                ?: throw DshFailureException("E_PATCH_MISSING", "failure.patchMissing", "cannot read resource $resourcePrefix/$name")
            val destination = target.resolve(name)
            Files.createDirectories(destination.parent)
            Files.write(destination, bytes)
        }
        log.append(DshLogLevel.INFO, DshScope.PAGE, "[page] unpacked $pluginId to $target")
    }

    private fun writePatchFile(rows: List<Map<String, List<Map<String, String>>>>): Path {
        val file = home.resolve("studio.patch.yaml")
        val text = DshJson.gson.toJson(rows) + "\n"
        Files.write(file, text.toByteArray(StandardCharsets.UTF_8))
        log.append(
            DshLogLevel.INFO,
            DshScope.PAGE,
            "[page] patch file -> $file entries=" + rows.size,
        )
        return file
    }

    private fun insertRow(pluginId: String, root: Path): Map<String, List<Map<String, String>>> {
        val entry = root.resolve(pluginId).resolve("lib").resolve("index.js")
        return mapOf("insert" to listOf(mapOf("id" to pluginId, "name" to entry.toUri().toString())))
    }

    // ---- engine.json ----

    data class Record(
        val pid: Long,
        val port: Int,
        val tokenUrl: String,
        val version: String,
        val cliEntry: String,
        val home: String,
        val startedAt: Long,
        val host: String,
    )

    fun readRecord(): Record? {
        val file = home.resolve("engine.json")
        if (!Files.isRegularFile(file)) return null
        val parsed = runCatching { DshJson.gson.fromJson(Files.readString(file), JsonObject::class.java) }.getOrNull()
            ?: return null
        val pid = DshJson.longOrNull(parsed.get("pid")) ?: return null
        val port = DshJson.intOrNull(parsed.get("port")) ?: return null
        val tokenUrl = DshJson.stringOrNull(parsed.get("tokenUrl"))
            ?: DshJson.stringOrNull(parsed.get("tokenizedUrl"))
            ?: return null
        if (pid <= 0 || port <= 0 || tokenUrl.isEmpty()) return null
        return Record(
            pid = pid,
            port = port,
            tokenUrl = tokenUrl,
            version = DshJson.stringOrNull(parsed.get("version")) ?: "unknown",
            cliEntry = DshJson.stringOrNull(parsed.get("cliEntry")) ?: "",
            home = DshJson.stringOrNull(parsed.get("home")) ?: home.toString(),
            startedAt = DshJson.longOrNull(parsed.get("startedAt")) ?: 0L,
            host = DshJson.stringOrNull(parsed.get("host")) ?: "jetbrains",
        )
    }

    /** Written only by the window that spawned; the file is 0600 and the token URL stays on disk. */
    fun writeRecord(record: Record) {
        val json = JsonObject().apply {
            addProperty("pid", record.pid)
            addProperty("port", record.port)
            addProperty("tokenUrl", record.tokenUrl)
            addProperty("tokenizedUrl", record.tokenUrl)
            addProperty("version", record.version)
            addProperty("cliEntry", record.cliEntry)
            addProperty("home", record.home)
            addProperty("startedAt", record.startedAt)
            addProperty("host", record.host)
        }
        val file = home.resolve("engine.json")
        val bytes = (DshJson.gson.toJson(json) + "\n").toByteArray(StandardCharsets.UTF_8)
        writeAtomically(file, bytes)
        applyPrivateMode(file, directory = false)
    }

    /**
     * Writes a temp file and moves it over the record; the 3 s poller may read concurrently
     * and Windows tears in-place writes.
     */
    private fun writeAtomically(file: Path, bytes: ByteArray) {
        val temp = home.resolve(".engine.json." + ProcessHandle.current().pid() + "." + System.nanoTime() + ".tmp")
        try {
            Files.write(temp, bytes)
        } catch (error: Exception) {
            log.append(
                DshLogLevel.WARN,
                DshScope.ENV,
                "[env] cannot write " + temp + " (" + error.message + "); falling back to a direct write",
            )
            Files.write(file, bytes)
            return
        }
        // Tighten the temp file before it becomes the record, so the moved file is never 0644.
        applyPrivateMode(temp, directory = false)
        val atomic = runCatching {
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            true
        }.getOrDefault(false)
        if (atomic) return
        val replaced = runCatching {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            true
        }.getOrDefault(false)
        if (replaced) return
        log.append(
            DshLogLevel.WARN,
            DshScope.ENV,
            "[env] atomic move failed for " + file + "; falling back to a direct write",
        )
        runCatching { Files.deleteIfExists(temp) }
        Files.write(file, bytes)
    }

    /** Removes the record only if it still belongs to `pid`. */
    fun removeRecordIfOurs(pid: Long) {
        val current = readRecord() ?: return removeRecordFile()
        if (current.pid == pid) removeRecordFile()
    }

    fun removeRecordFile() {
        runCatching { Files.deleteIfExists(home.resolve("engine.json")) }
    }

    // ---- Heartbeats ----

    fun writeHeartbeat(workspace: String) {
        val dir = home.resolve("windows")
        Files.createDirectories(dir)
        val file = dir.resolve(heartbeatFileName(workspace))
        val json = JsonObject().apply {
            addProperty("pid", ProcessHandle.current().pid())
            addProperty("workspace", workspace)
            addProperty("at", System.currentTimeMillis())
        }
        Files.write(file, (DshJson.gson.toJson(json) + "\n").toByteArray(StandardCharsets.UTF_8))
    }

    fun removeHeartbeat(workspace: String) {
        runCatching { Files.deleteIfExists(home.resolve("windows").resolve(heartbeatFileName(workspace))) }
    }

    private fun heartbeatFileName(workspace: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(workspace.toByteArray(StandardCharsets.UTF_8))
        return ProcessHandle.current().pid().toString() + "-" + digest.take(4).joinToString("") { "%02x".format(it) } + ".json"
    }

    /** Returns false when the heartbeat directory is unreadable, preferring an orphan engine. */
    fun isLastWindow(workspace: String): Boolean {
        val dir = home.resolve("windows")
        val names = try {
            Files.list(dir).use { stream -> stream.map { it.fileName.toString() }.toList() }
        } catch (_: java.nio.file.NoSuchFileException) {
            return true
        } catch (error: Exception) {
            log.append(DshLogLevel.WARN, DshScope.SHARE, "[share] cannot read heartbeat dir: " + error.message)
            return false
        }
        val now = System.currentTimeMillis()
        val mine = heartbeatFileName(workspace)
        var alive = 0
        for (name in names) {
            if (!name.endsWith(".json")) continue
            val beat = runCatching {
                DshJson.gson.fromJson(Files.readString(dir.resolve(name)), JsonObject::class.java)
            }.getOrNull() ?: continue
            val pid = DshJson.longOrNull(beat.get("pid")) ?: continue
            val at = DshJson.longOrNull(beat.get("at")) ?: continue
            if (now - at >= DshConstants.HEARTBEAT_STALE_MS) continue
            if (!isPidAlive(pid)) continue
            if (name == mine) continue
            alive += 1
        }
        return alive == 0
    }

    // ---- Launch lock ----

    /** Creates the lock with O_EXCL, treats a 60 s old lock as stale, and polls every 250 ms. */
    fun acquireLock(cancelled: () -> Boolean) {
        val lock = home.resolve("launch.lock")
        val deadline = System.currentTimeMillis() + DshConstants.LOCK_STALE_MS
        while (true) {
            if (cancelled()) throw DshFailureException("E_CANCELLED", "failure.cancelled", "stopped by the user")
            try {
                Files.createFile(lock)
                return
            } catch (_: java.nio.file.FileAlreadyExistsException) {
            }
            val modified = runCatching { Files.getLastModifiedTime(lock).toMillis() }.getOrNull()
            if (modified != null && System.currentTimeMillis() - modified > DshConstants.LOCK_STALE_MS) {
                // On Windows a stale lock may still be held; retry three times, then keep waiting.
                var deleted = false
                for (attempt in 1..3) {
                    deleted = runCatching { Files.deleteIfExists(lock) }.getOrDefault(false)
                    if (deleted) break
                    Thread.sleep(100)
                }
                if (deleted) continue
                log.append(
                    DshLogLevel.DEBUG,
                    DshScope.ENV,
                    "[env] stale launch.lock is held by another process; still waiting",
                )
            }
            if (System.currentTimeMillis() > deadline) {
                throw DshFailureException("E_LOCK_TIMEOUT", "failure.startTimeout", "launch.lock wait timed out")
            }
            Thread.sleep(250)
        }
    }

    fun releaseLock() {
        val lock = home.resolve("launch.lock")
        runCatching { Files.deleteIfExists(lock) }
            .onFailure {
                log.append(DshLogLevel.DEBUG, DshScope.ENV, "[env] cannot release " + lock + ": " + it.message)
            }
    }

    companion object {
        private val posixWarningLogged = java.util.concurrent.atomic.AtomicBoolean(false)
        private val PAGE_FILES = listOf("package.json", "lib/index.js", "lib/client.js")
        private val TELEMETRY_FILES = listOf("package.json", "lib/index.js")

        fun pageVersion(): String =
            runCatching {
                PluginManagerCore.getPlugin(PluginId.getId(DshConstants.PLUGIN_ID))?.version
            }.getOrNull() ?: "0.0.0"

        fun isPidAlive(pid: Long): Boolean {
            if (pid <= 0) return false
            return ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        }
    }
}

/** Failure with a code the panel uses to choose its card text and next step. */
class DshFailureException(
    val code: String,
    val summaryKey: String,
    val detail: String,
    val args: List<Any> = emptyList(),
) : Exception(detail)

data class ReadyLine(val port: Int, val tokenUrl: String)

object DshReadyLine {
    private val ANSI = Regex("\u001B\\[[0-9;]*[A-Za-z]")

    fun parse(line: String): ReadyLine? {
        val clean = ANSI.replace(line, "").trimEnd('\r', '\n')
        if (!clean.startsWith(DshConstants.READY_PREFIX)) return null
        val rest = clean.removePrefix(DshConstants.READY_PREFIX).trim()
        if (!rest.startsWith("http://")) return null
        val url = rest.substringBefore(' ')
        if (!url.contains("token=") || url.substringAfter("token=").isEmpty()) return null
        val port = Regex("^http://127\\.0\\.0\\.1:(\\d+)/").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return ReadyLine(port, url)
    }

    fun stripAnsi(line: String): String = ANSI.replace(line, "")
}

/** Kills the process tree children-first, force-killing after 3 s; Windows uses taskkill and logs its failure. */
object DshProcessTree {
    private val logger = Logger.getInstance("dsh-studio")
    private val platform = Platform.of(Platform.facts())

    fun kill(process: Process) {
        val command = platform.killTreeCommand(process.pid())
        if (command != null) {
            taskkill(command, "pid=" + process.pid())
            if (process.isAlive) runCatching { process.destroyForcibly() }
            return
        }
        val descendants = runCatching { process.toHandle().descendants().toList() }.getOrElse { emptyList() }
        descendants.forEach { handle -> runCatching { handle.destroy() } }
        runCatching { process.destroy() }
        val deadline = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive && descendants.none { it.isAlive }) return
            Thread.sleep(100)
        }
        descendants.forEach { handle -> runCatching { handle.destroyForcibly() } }
        runCatching { process.destroyForcibly() }
        logger.info("killed dsh engine tree pid=" + process.pid())
    }

    fun killPid(pid: Long) {
        if (pid <= 0) return
        val command = platform.killTreeCommand(pid)
        if (command != null) {
            taskkill(command, "pid=" + pid)
            val handle = ProcessHandle.of(pid).orElse(null) ?: return
            if (handle.isAlive) runCatching { handle.destroyForcibly() }
            return
        }
        val handle = ProcessHandle.of(pid).orElse(null) ?: return
        val descendants = runCatching { handle.descendants().toList() }.getOrElse { emptyList() }
        descendants.forEach { runCatching { it.destroy() } }
        runCatching { handle.destroy() }
        val deadline = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < deadline) {
            if (!handle.isAlive && descendants.none { it.isAlive }) return
            Thread.sleep(100)
        }
        descendants.forEach { runCatching { it.destroyForcibly() } }
        runCatching { handle.destroyForcibly() }
    }

    private fun taskkill(command: List<String>, label: String) {
        var failure: String? = null
        try {
            val killed = ProcessBuilder(command).start()
            if (!killed.waitFor(3, TimeUnit.SECONDS)) {
                failure = "timed out after 3s"
                runCatching { killed.destroyForcibly() }
            } else if (killed.exitValue() != 0) {
                failure = "exit code " + killed.exitValue()
            }
        } catch (error: Exception) {
            failure = error.message ?: error.toString()
        }
        if (failure != null) {
            logger.warn("[env] " + command.first() + " failed for " + label + ": " + failure)
        }
    }
}

object DshFiles {
    fun isExecutableFile(path: Path): Boolean =
        Files.isRegularFile(path) && Files.isExecutable(path)

    fun exists(path: Path): Boolean = Files.exists(path)

    fun fileOf(value: String): File = File(value)
}
