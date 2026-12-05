package dev.dshstudio.jetbrains.engine

import com.google.gson.JsonObject
import dev.dshstudio.jetbrains.DshConstants
import dev.dshstudio.jetbrains.DshMessages
import dev.dshstudio.jetbrains.DshScope
import dev.dshstudio.jetbrains.log.DshLogLevel
import dev.dshstudio.jetbrains.log.DshLogService
import dev.dshstudio.jetbrains.platform.Platform
import dev.dshstudio.jetbrains.platform.PlatformOps
import dev.dshstudio.jetbrains.platform.VersionPolicy
import dev.dshstudio.jetbrains.settings.DshSettings
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

/** Resolves node and the engine entry before spawning; an invalid configured path fails instead of falling back. */
class DshEngine(
    private val log: DshLogService,
    private val platform: PlatformOps = Platform.of(Platform.facts()),
) {

    data class SpawnResult(val process: Process, val ready: ReadyLine, val version: String)

    private val tail = ArrayDeque<String>()

    fun resolveNode(settings: DshSettings): Path {
        val tried = mutableListOf<String>()

        val configured = platform.expandSettingPath(settings.nodePath)
        if (configured.isNotEmpty()) {
            if (platform.isScriptWrapper(configured)) {
                // A .cmd/.bat shim cannot be handed to ProcessBuilder, and wrapping it in cmd.exe adds a quoting surface.
                throw DshFailureException(
                    "E_NODE_MISSING",
                    "failure.nodeMissing",
                    DshMessages.get(
                        "failure.nodeMissing.wrapper",
                        platform.platformTag(),
                        configured,
                        DshMessages.get("failure.nodeMissing.wrapperHint"),
                    ),
                )
            }
            val path = Paths.get(configured)
            if (!DshFiles.isExecutableFile(path)) {
                tried.add("dshStudio.nodePath=" + configured + " (not an executable file)")
                throw DshFailureException(
                    "E_NODE_MISSING",
                    "failure.nodeMissing",
                    nodeMissingDetail(tried),
                )
            }
            return acceptNode(path, "settings")
        }

        val pathValue = platform.envValue("PATH")
        if (pathValue != null) {
            findInPathValue(pathValue, "node")?.let { return acceptNode(it, "process-path") }
            tried.add("process PATH")
        } else {
            tried.add("process PATH (unset)")
        }

        if (!platform.isWindows) {
            loginShellPath()?.let { shellPath ->
                findInPathValue(shellPath, "node")?.let { return acceptNode(it, "login-shell") }
                tried.add("login shell PATH (" + (platform.loginShell() ?: "?") + ")")
            } ?: run { tried.add("login shell " + platform.loginShell() + " (no output)") }
        } else {
            val defaults = windowsDefaultNodes()
            for (candidate in defaults) {
                if (DshFiles.isExecutableFile(candidate)) return acceptNode(candidate, "windows-default")
            }
            if (defaults.isNotEmpty()) tried.add("Windows default install dirs")
        }

        throw DshFailureException("E_NODE_MISSING", "failure.nodeMissing", nodeMissingDetail(tried))
    }

    fun resolveEntry(settings: DshSettings): Path {
        val tried = mutableListOf<String>()

        val configured = platform.expandSettingPath(settings.dshEntry)
        if (configured.isNotEmpty()) {
            if (platform.isScriptWrapper(configured)) {
                throw DshFailureException(
                    "E_ENGINE_MISSING",
                    "failure.engineMissing",
                    DshMessages.get("failure.engineMissing.wrapper", platform.platformTag(), configured),
                )
            }
            val path = Paths.get(configured)
            if (!Files.isRegularFile(path) || !isEngineEntry(path)) {
                tried.add("dshStudio.dshEntry=" + configured + " (not a .../lib/bin.js with package.json above it)")
                throw DshFailureException(
                    "E_ENGINE_MISSING",
                    "failure.engineMissing",
                    engineMissingDetail(tried),
                )
            }
            val version = engineVersion(path)
            if (!isSupportedVersion(version)) {
                throw DshFailureException(
                    "E_ENGINE_UNSUPPORTED",
                    "failure.engineUnsupported",
                    engineUnsupportedDetail(listOf(version)),
                    listOf(version),
                )
            }
            log.append(DshLogLevel.INFO, DshScope.ENV, "[env] engine=" + path + " version=" + version + " source=settings")
            return path
        }

        val rejected = mutableListOf<String>()
        scanNpxCache(tried, rejected)?.let { found ->
            log.append(
                DshLogLevel.INFO,
                DshScope.ENV,
                "[env] engine=" + found.second + " version=" + found.first + " source=npx-cache",
            )
            return found.second
        }

        scanGlobalModules(tried, rejected)?.let { found ->
            log.append(
                DshLogLevel.INFO,
                DshScope.ENV,
                "[env] engine=" + found.second + " version=" + found.first + " source=global-modules",
            )
            return found.second
        }

        if (!platform.isWindows) {
            fromLoginShell()?.let { path ->
                val version = engineVersion(path)
                if (isSupportedVersion(version)) {
                    log.append(
                        DshLogLevel.INFO,
                        DshScope.ENV,
                        "[env] engine=" + path + " version=" + version + " source=login-shell",
                    )
                    return path
                }
                rejected.add(version)
            }
            tried.add("login shell `command -v dsh` (" + platform.loginShell() + ")")
        } else {
            fromWindowsShim()?.let { path ->
                val version = engineVersion(path)
                if (isSupportedVersion(version)) {
                    log.append(
                        DshLogLevel.INFO,
                        DshScope.ENV,
                        "[env] engine=" + path + " version=" + version + " source=where-shim",
                    )
                    return path
                }
                rejected.add(version)
            }
            tried.add("`where dsh` shim")
        }

        val unsupported = rejected.distinct()
        if (unsupported.isNotEmpty()) {
            throw DshFailureException(
                "E_ENGINE_UNSUPPORTED",
                "failure.engineUnsupported",
                engineUnsupportedDetail(unsupported),
                listOf(unsupported.joinToString(", ")),
            )
        }
        throw DshFailureException("E_ENGINE_MISSING", "failure.engineMissing", engineMissingDetail(tried))
    }

    fun engineVersion(entry: Path): String {
        val manifest = entry.parent?.parent?.resolve("package.json") ?: return "unknown"
        if (!Files.isRegularFile(manifest)) return "unknown"
        val json = runCatching {
            DshJson.gson.fromJson(Files.readString(manifest), JsonObject::class.java)
        }.getOrNull() ?: return "unknown"
        return DshJson.stringOrNull(json.get("version")) ?: "unknown"
    }

    /** Accepts only the 0.2 line; prereleases compare as plain versions. */
    fun isSupportedVersion(version: String): Boolean = VersionPolicy.inEngineRange(version)

    fun spawn(
        node: Path,
        entry: Path,
        patchFile: Path,
        home: Path,
        projectPath: String,
        version: String,
        telemetryEnv: Map<String, String>,
        cancelled: () -> Boolean,
    ): SpawnResult {
        val arguments = mutableListOf(
            node.toString(),
            entry.toString(),
            "--patch", patchFile.toAbsolutePath().toString(),
            "--profile", DshConstants.ENGINE_PROFILE,
            "--no-open",
            "--port", "0",
        )
        val builder = ProcessBuilder(arguments)
        builder.directory(java.io.File(projectPath))
        val environment = builder.environment()
        environment["DSH_HOME"] = home.toAbsolutePath().toString()
        // Strip inherited DSH_TELEMETRY_* too, so a disabled switch leaves no telemetry environment behind.
        for (key in environment.keys.toList()) {
            if (key.startsWith("DSH_TELEMETRY_")) environment.remove(key)
        }
        environment.putAll(telemetryEnv)
        environment.remove("ELECTRON_RUN_AS_NODE")
        environment.remove("NODE_OPTIONS")
        environment["NO_COLOR"] = "1"
        val engineBin = entry.parent?.parent?.resolve("node_modules")?.resolve(".bin")
        if (engineBin != null) {
            // Read both PATH spellings and always write PATH; the environment map may be case-insensitive.
            val current = environment["PATH"] ?: environment["Path"] ?: ""
            environment["PATH"] = engineBin.toString() + java.io.File.pathSeparator + current
        }

        log.append(DshLogLevel.INFO, DshScope.BOOT, "[boot 4/8] spawn " + entry + " in " + projectPath)
        val process = try {
            builder.start()
        } catch (error: Exception) {
            throw DshFailureException("E_START_EXIT", "failure.startExit", "spawn failed: " + error.message, listOf(-1))
        }

        val stdoutPending = ArrayDeque<String>()
        val stderrPending = ArrayDeque<String>()
        var ready: ReadyLine? = null
        val stdoutThread = Thread {
            process.inputStream.bufferedReader(StandardCharsets.UTF_8).forEachLine { raw ->
                val line = raw.trimEnd('\r')
                pushTail(stdoutPending, line)
                if (line.isNotBlank()) {
                    log.append(DshLogLevel.INFO, DshScope.BOOT, "[engine] " + line.take(500))
                }
                if (ready == null) {
                    val parsed = DshReadyLine.parse(line)
                    if (parsed != null) ready = parsed
                }
            }
        }.apply { isDaemon = true; name = "dsh-engine-stdout" }
        val stderrThread = Thread {
            process.errorStream.bufferedReader(StandardCharsets.UTF_8).forEachLine { raw ->
                val line = raw.trimEnd('\r')
                pushTail(stderrPending, line)
                if (line.isNotBlank()) {
                    log.append(DshLogLevel.WARN, DshScope.BOOT, "[engine:stderr] " + line.take(500))
                }
            }
        }.apply { isDaemon = true; name = "dsh-engine-stderr" }
        stdoutThread.start()
        stderrThread.start()

        val deadline = System.currentTimeMillis() + DshConstants.START_TIMEOUT_MS
        while (ready == null) {
            if (cancelled()) {
                DshProcessTree.kill(process)
                throw DshFailureException("E_CANCELLED", "failure.cancelled", "stopped by the user")
            }
            if (!process.isAlive) {
                val code = process.exitValue()
                throw DshFailureException(
                    "E_START_EXIT",
                    "failure.startExit",
                    "exit code " + code + "\n" + combinedTail(stdoutPending, stderrPending),
                    listOf(code),
                )
            }
            if (System.currentTimeMillis() > deadline) {
                DshProcessTree.kill(process)
                throw DshFailureException(
                    "E_START_TIMEOUT",
                    "failure.startTimeout",
                    combinedTail(stdoutPending, stderrPending),
                )
            }
            Thread.sleep(100)
        }
        log.append(
            DshLogLevel.INFO,
            DshScope.BOOT,
            "[boot 5/8] ready pid=" + process.pid() + " port=" + ready!!.port,
        )
        return SpawnResult(process, ready!!, version)
    }

    fun tail(): List<String> = synchronized(tail) { tail.toList() }

    private fun pushTail(stream: ArrayDeque<String>, line: String) {
        synchronized(stream) {
            stream.addLast(line)
            while (stream.size > 40) stream.removeFirst()
        }
        synchronized(tail) {
            tail.addLast(line)
            while (tail.size > 40) tail.removeFirst()
        }
    }

    private fun combinedTail(stdout: ArrayDeque<String>, stderr: ArrayDeque<String>): String {
        val out = synchronized(stdout) { stdout.toList() }.takeLast(20)
        val err = synchronized(stderr) { stderr.toList() }.takeLast(10)
        return (out + err).joinToString("\n")
    }

    // ---- Lookup ----

    private fun findInPathValue(pathValue: String, name: String): Path? {
        for (segment in pathValue.split(platform.pathSeparator)) {
            if (segment.isBlank()) continue
            for (candidateName in platform.executableNames(name)) {
                val candidate = Paths.get(segment, candidateName)
                if (DshFiles.isExecutableFile(candidate)) return candidate.toAbsolutePath().normalize()
            }
        }
        return null
    }

    private fun loginShellPath(): String? {
        if (platform.isWindows) return null
        cachedShellPath?.let { return it }
        val value = runLoginShell("printf %s \"\$PATH\"") ?: return null
        cachedShellPath = value
        return value
    }

    private fun fromLoginShell(): Path? {
        if (platform.isWindows) return null
        val commandPath = runLoginShell("command -v dsh")?.trim()?.ifBlank { null } ?: return null
        val real = runCatching { Paths.get(commandPath).toRealPath() }.getOrNull() ?: return null
        return findEntryNear(real)
    }

    private fun findEntryNear(start: Path): Path? {
        var current: Path? = start
        repeat(6) {
            val candidate = current ?: return null
            val entry = candidate.resolve("lib").resolve("bin.js")
            if (Files.isRegularFile(entry)) return entry
            val gulf = candidate.resolve("package.json")
            if (Files.isRegularFile(gulf)) {
                val nested = candidate.resolve("node_modules").resolve("@deepseek-ai").resolve("dsh").resolve("lib").resolve("bin.js")
                if (Files.isRegularFile(nested)) return nested
            }
            current = candidate.parent
        }
        return null
    }

    /** Scans every npx cache root and selects the best supported version. */
    private fun scanNpxCache(tried: MutableList<String>, rejected: MutableList<String>): Pair<String, Path>? {
        val candidates = mutableListOf<Pair<String, Path>>()
        for (root in platform.npmCacheRoots()) {
            val npx = root.resolve("_npx")
            if (!Files.isDirectory(npx)) {
                tried.add("npx cache " + npx)
                continue
            }
            tried.add("npx cache " + npx)
            runCatching {
                Files.list(npx).use { entries ->
                    entries.forEach { npxDir ->
                        val entry = npxDir.resolve("node_modules").resolve("@deepseek-ai").resolve("dsh")
                            .resolve("lib").resolve("bin.js")
                        if (Files.isRegularFile(entry)) candidates.add(engineVersion(entry) to entry)
                    }
                }
            }.onFailure { log.append(DshLogLevel.DEBUG, DshScope.ENV, "[env] cannot scan " + npx + ": " + it.message) }
        }
        return bestCandidate(candidates, rejected)
    }

    /** Global installs: `npm prefix -g` plus platform prefixes; local files only, no network. */
    private fun scanGlobalModules(tried: MutableList<String>, rejected: MutableList<String>): Pair<String, Path>? {
        val candidates = mutableListOf<Pair<String, Path>>()
        for (root in platform.globalModuleRoots(npmGlobalPrefix())) {
            val entry = root.resolve("@deepseek-ai").resolve("dsh").resolve("lib").resolve("bin.js")
            if (Files.isRegularFile(entry)) candidates.add(engineVersion(entry) to entry)
        }
        if (candidates.isEmpty()) tried.add("global node_modules")
        return bestCandidate(candidates, rejected)
    }

    private fun bestCandidate(candidates: List<Pair<String, Path>>, rejected: MutableList<String>): Pair<String, Path>? {
        if (candidates.isEmpty()) return null
        val inRange = candidates.filter { isSupportedVersion(it.first) }
        rejected += candidates.filterNot { isSupportedVersion(it.first) }.map { it.first }
        return inRange.maxWithOrNull(
            compareBy<Pair<String, Path>> { parseNumbers(it.first)?.getOrNull(0) ?: 0 }
                .thenBy { parseNumbers(it.first)?.getOrNull(1) ?: 0 }
                .thenBy { parseNumbers(it.first)?.getOrNull(2) ?: 0 },
        )
    }

    /** Resolves `npm prefix -g` once and caches it; on Windows npm is a .cmd, run through node. */
    private fun npmGlobalPrefix(): Path? {
        if (npmPrefixResolved) return cachedNpmPrefix
        npmPrefixResolved = true
        val node = platform.envValue("PATH")?.let { findInPathValue(it, "node") }
        if (node != null) {
            for (cli in npmCliCandidates(node)) {
                if (!Files.isRegularFile(cli)) continue
                val output = runProcess(listOf(node.toString(), cli.toString(), "prefix", "-g"), DshConstants.LOGIN_SHELL_TIMEOUT_MS)
                val prefix = output?.lines()?.lastOrNull { it.isNotBlank() }?.trim()
                if (!prefix.isNullOrEmpty()) {
                    cachedNpmPrefix = Paths.get(prefix)
                    return cachedNpmPrefix
                }
            }
        }
        if (!platform.isWindows) {
            val output = runProcess(listOf("npm", "prefix", "-g"), DshConstants.LOGIN_SHELL_TIMEOUT_MS)
            val prefix = output?.lines()?.lastOrNull { it.isNotBlank() }?.trim()
            if (!prefix.isNullOrEmpty()) {
                cachedNpmPrefix = Paths.get(prefix)
                return cachedNpmPrefix
            }
        }
        cachedNpmPrefix = npmrcPrefix()
        return cachedNpmPrefix
    }

    private fun npmCliCandidates(node: Path): List<Path> {
        val binDir = node.parent ?: return emptyList()
        val candidates = mutableListOf<Path>()
        candidates.add(binDir.resolve("node_modules").resolve("npm").resolve("bin").resolve("npm-cli.js"))
        val prefix = binDir.parent
        if (prefix != null) {
            candidates.add(prefix.resolve("lib").resolve("node_modules").resolve("npm").resolve("bin").resolve("npm-cli.js"))
        }
        return candidates
    }

    private fun npmrcPrefix(): Path? {
        val file = Paths.get(platform.home, ".npmrc")
        val text = runCatching { Files.readString(file) }.getOrNull() ?: return null
        for (line in text.lines()) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("prefix=")) continue
            val value = platform.expandSettingPath(trimmed.removePrefix("prefix=").trim())
            if (value.isNotEmpty()) return runCatching { Paths.get(value) }.getOrNull()
        }
        return null
    }

    /** Resolves the real lib/bin.js from a `where dsh` .cmd shim. */
    private fun fromWindowsShim(): Path? {
        if (!platform.isWindows) return null
        val output = runProcess(listOf("where.exe", "dsh"), DshConstants.LOGIN_SHELL_TIMEOUT_MS)
            ?: runProcess(listOf("where", "dsh"), DshConstants.LOGIN_SHELL_TIMEOUT_MS)
            ?: return null
        for (line in output.lines()) {
            val shim = line.trim().takeIf { it.isNotEmpty() } ?: continue
            val text = runCatching { Files.readString(Paths.get(shim)) }.getOrNull() ?: continue
            val match = WINDOWS_SHIM_ENTRY.find(text) ?: continue
            val parent = runCatching { Paths.get(shim).parent }.getOrNull() ?: continue
            val candidate = parent.resolve(match.value.replace('\\', '/')).normalize()
            if (Files.isRegularFile(candidate)) return candidate
        }
        return null
    }

    private fun windowsDefaultNodes(): List<Path> {
        val candidates = mutableListOf<Path>()
        platform.envValue("ProgramFiles")?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { candidates.add(Paths.get(it, "nodejs", "node.exe")) }
        platform.envValue("LOCALAPPDATA")?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { candidates.add(Paths.get(it, "Programs", "nodejs", "node.exe")) }
        return candidates
    }

    /** Shared by both login-shell probes: `-ilc`, then `-lc`, then `-c`, stopping at the first output. */
    private fun runLoginShell(script: String): String? {
        val shell = platform.loginShell() ?: return null
        for (args in platform.loginShellAttempts(script)) {
            val output = runProcess(listOf(shell) + args, DshConstants.LOGIN_SHELL_TIMEOUT_MS)
            val last = output?.lines()?.lastOrNull { it.isNotBlank() }?.trimEnd('\r')
            if (!last.isNullOrBlank()) return last
        }
        log.append(DshLogLevel.DEBUG, DshScope.ENV, "[env] login shell produced no output: " + shell)
        return null
    }

    /** Returns stdout, or null on timeout or non-zero exit; a separate thread drains stderr. */
    private fun runProcess(command: List<String>, timeoutMs: Long): String? {
        return try {
            val process = ProcessBuilder(command).redirectErrorStream(false).start()
            val stdout = StringBuilder()
            val reader = Thread {
                runCatching {
                    process.inputStream.bufferedReader(StandardCharsets.UTF_8).forEachLine {
                        stdout.append(it).append('\n')
                    }
                }
            }.apply { isDaemon = true; name = "dsh-probe-stdout" }
            val stderrReader = Thread {
                runCatching {
                    process.errorStream.bufferedReader(StandardCharsets.UTF_8).forEachLine { }
                }
            }.apply { isDaemon = true; name = "dsh-probe-stderr" }
            reader.start()
            stderrReader.start()
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                null
            } else if (process.exitValue() != 0) {
                null
            } else {
                reader.join(500)
                stdout.toString()
            }
        } catch (error: Exception) {
            log.append(
                DshLogLevel.DEBUG,
                DshScope.ENV,
                "[env] probe failed: " + command.firstOrNull() + ": " + error.message,
            )
            null
        }
    }

    private fun acceptNode(node: Path, source: String): Path {
        val version = nodeVersion(node)
        if (version == null || !VersionPolicy.meetsMinimumNode(version)) {
            throw DshFailureException(
                "E_NODE_TOO_OLD",
                "failure.nodeTooOld",
                nodeTooOldDetail(node, version),
                listOf(version ?: "unknown", DshConstants.MIN_NODE_VERSION),
            )
        }
        log.append(DshLogLevel.INFO, DshScope.ENV, "[env] node=" + node + " version=" + version + " source=" + source)
        return node
    }

    private fun nodeVersion(node: Path): String? {
        val output = runProcess(listOf(node.toString(), "-v"), DshConstants.LOGIN_SHELL_TIMEOUT_MS) ?: return null
        return output.lines().map { it.trim() }.lastOrNull { it.isNotEmpty() }
    }

    private fun nodeTooOldDetail(node: Path, version: String?): String = DshMessages.get(
        "failure.nodeTooOld.detail",
        platform.platformTag(),
        node.toString(),
        version ?: "unknown",
        DshConstants.MIN_NODE_VERSION,
        nodeInstallCommand(),
    )

    private fun nodeMissingDetail(tried: List<String>): String = DshMessages.get(
        "failure.nodeMissing.detail",
        platform.platformTag(),
        candidateText(tried),
        nodeInstallCommand(),
    )

    fun describeUnsupported(versions: List<String>): String = engineUnsupportedDetail(versions)

    private fun engineUnsupportedDetail(versions: List<String>): String = DshMessages.get(
        "failure.engineUnsupported.detail",
        platform.platformTag(),
        versions.distinct().joinToString(", "),
        DshConstants.VERSION_RANGE,
        DshMessages.get("install.engine"),
    )

    private fun engineMissingDetail(tried: List<String>): String = DshMessages.get(
        "failure.engineMissing.detail",
        platform.platformTag(),
        candidateText(tried),
        DshMessages.get("install.engine"),
    )

    private fun candidateText(tried: List<String>): String = if (tried.isEmpty()) "-" else tried.joinToString("; ")

    private fun nodeInstallCommand(): String = when {
        platform.isWindows -> DshMessages.get("install.node.windows")
        platform.isMac -> DshMessages.get("install.node.mac")
        platform.isLinux -> DshMessages.get("install.node.linux")
        else -> DshMessages.get("install.node.other")
    }

    private fun isEngineEntry(path: Path): Boolean {
        val file = path.fileName?.toString() ?: return false
        val lib = path.parent?.fileName?.toString() ?: return false
        if (!file.equals("bin.js", ignoreCase = true) || !lib.equals("lib", ignoreCase = true)) return false
        val manifest = path.parent?.parent?.resolve("package.json") ?: return false
        return Files.isRegularFile(manifest)
    }

    private fun parseNumbers(version: String): List<Int>? {
        val cleaned = version.trim().removePrefix("v").removePrefix("V")
        val match = Regex("^(\\d+)\\.(\\d+)\\.(\\d+)").find(cleaned) ?: return null
        return match.groupValues.drop(1).mapNotNull { it.toIntOrNull() }
    }

    companion object {
        @Volatile
        private var cachedShellPath: String? = null

        @Volatile
        private var cachedNpmPrefix: Path? = null

        @Volatile
        private var npmPrefixResolved = false

        private val WINDOWS_SHIM_ENTRY =
            Regex("node_modules[\\\\/]@deepseek-ai[\\\\/]dsh[\\\\/]lib[\\\\/]bin\\.js", RegexOption.IGNORE_CASE)

        fun clearCache() {
            cachedShellPath = null
            cachedNpmPrefix = null
            npmPrefixResolved = false
        }
    }
}
