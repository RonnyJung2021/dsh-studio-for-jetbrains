package dev.dshstudio.jetbrains.platform

import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission

/** Host platform as data: no IntelliJ imports, and [Platform.facts] is the only environment reader. */
enum class OsFamily { MAC, WINDOWS, LINUX, OTHER }

data class PlatformFacts(
    val os: OsFamily,
    val home: String,
    val env: Map<String, String>,
    val pathSeparator: Char = java.io.File.pathSeparatorChar,
    /** The JVM's `os.arch` value, verbatim; [PlatformOps.platformTag] normalizes it. */
    val arch: String = System.getProperty("os.arch") ?: "",
    /** Whether the default file system carries POSIX permissions (false on Windows). */
    val posixPermissions: Boolean = FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
)

/** Production entry: reads the real environment; tests build [PlatformFacts] and call [of]. */
object Platform {
    fun facts(): PlatformFacts = PlatformFacts(
        os = detectOs(System.getProperty("os.name") ?: ""),
        home = System.getProperty("user.home") ?: "",
        env = System.getenv(),
        pathSeparator = java.io.File.pathSeparatorChar,
        arch = System.getProperty("os.arch") ?: "",
        posixPermissions = FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
    )

    fun of(facts: PlatformFacts): PlatformOps = PlatformOps(facts)

    fun detectOs(osName: String): OsFamily {
        val name = osName.lowercase()
        return when {
            // "darwin" contains "win": test the Apple names first.
            name.contains("mac") || name.contains("darwin") -> OsFamily.MAC
            name.contains("win") -> OsFamily.WINDOWS
            name.contains("linux") -> OsFamily.LINUX
            else -> OsFamily.OTHER
        }
    }
}

class PlatformOps(private val facts: PlatformFacts) {

    /** The user home directory carried by the facts, already expanded. */
    val home: String get() = facts.home

    /** Path list separator: `;` on Windows, `:` elsewhere. */
    val pathSeparator: Char get() = facts.pathSeparator

    val isWindows: Boolean get() = facts.os == OsFamily.WINDOWS
    val isMac: Boolean get() = facts.os == OsFamily.MAC
    val isLinux: Boolean get() = facts.os == OsFamily.LINUX

    /** Environment lookup that tolerates Windows' case-insensitive names. */
    fun envValue(name: String): String? {
        facts.env[name]?.let { return it }
        if (isWindows) {
            for ((key, value) in facts.env) {
                if (key.equals(name, ignoreCase = true)) return value
            }
        }
        return null
    }

    // ---- discovery ----

    /** PATH candidates for node: Windows only `node.exe`; `.cmd`/`.bat` are never handed to ProcessBuilder. */
    fun nodeExecutableNames(): List<String> = executableNames("node")

    fun executableNames(base: String): List<String> = if (isWindows) listOf("$base.exe") else listOf(base)

    /** Shell wrapper (`.cmd`/`.bat`/`.ps1`) that ProcessBuilder cannot run directly, checked on every platform. */
    fun isScriptWrapper(path: String): Boolean {
        val lower = path.trim().lowercase()
        return lower.endsWith(".cmd") || lower.endsWith(".bat") || lower.endsWith(".ps1")
    }

    /** Login shell (POSIX only); Windows returns null, no shell is spawned there. */
    fun loginShell(): String? {
        if (isWindows) return null
        val configured = envValue("SHELL")?.trim()?.takeIf { it.isNotEmpty() }
        if (configured != null) return configured
        return when (facts.os) {
            OsFamily.MAC -> "/bin/zsh"
            OsFamily.LINUX -> "/bin/sh"
            else -> null
        }
    }

    fun loginShellArgs(script: String): List<String> = listOf("-ilc", script)

    /** Degradation ladder: `-ilc` first, then `-lc`, then `-c`; the caller stops at the first hit. */
    fun loginShellAttempts(script: String): List<List<String>> = listOf(
        listOf("-ilc", script),
        listOf("-lc", script),
        listOf("-c", script),
    )

    /** npm cache roots: `npm_config_cache` first, then the platform default. */
    fun npmCacheRoots(): List<Path> {
        val roots = mutableListOf<Path>()
        envValue("npm_config_cache")?.trim()?.takeIf { it.isNotEmpty() }?.let { roots.add(Paths.get(it)) }
        if (isWindows) {
            envValue("LOCALAPPDATA")?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { roots.add(Paths.get(it, "npm-cache")) }
            envValue("APPDATA")?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { roots.add(Paths.get(it, "npm-cache")) }
        } else {
            roots.add(Paths.get(facts.home, ".npm"))
        }
        return roots.distinct()
    }

    /** npm global module roots: the `npm prefix -g` result first, then the platform's usual prefixes. */
    fun globalModuleRoots(npmPrefix: Path?): List<Path> {
        val roots = mutableListOf<Path>()
        if (npmPrefix != null) {
            if (isWindows) {
                roots.add(npmPrefix.resolve("node_modules"))
            } else {
                roots.add(npmPrefix.resolve("lib").resolve("node_modules"))
                roots.add(npmPrefix.resolve("node_modules"))
            }
        }
        when (facts.os) {
            OsFamily.WINDOWS -> envValue("APPDATA")?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { roots.add(Paths.get(it, "npm").resolve("node_modules")) }

            OsFamily.MAC -> {
                roots.add(Paths.get("/opt/homebrew/lib/node_modules"))
                roots.add(Paths.get("/usr/local/lib/node_modules"))
                roots.add(Paths.get(facts.home, ".npm-global", "lib", "node_modules"))
            }

            OsFamily.LINUX -> {
                roots.add(Paths.get("/usr/local/lib/node_modules"))
                roots.add(Paths.get("/usr/lib/node_modules"))
                roots.add(Paths.get(facts.home, ".npm-global", "lib", "node_modules"))
                roots.addAll(nvmModuleRoots())
            }

            OsFamily.OTHER -> {}
        }
        return roots.distinct()
    }

    /** `$NVM_DIR/versions/node/<version>/lib/node_modules`; empty when nvm is not installed. */
    private fun nvmModuleRoots(): List<Path> {
        val nvmDir = envValue("NVM_DIR")?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val versions = Paths.get(nvmDir, "versions", "node")
        if (!Files.isDirectory(versions)) return emptyList()
        return runCatching {
            Files.list(versions).use { stream ->
                stream.map { it.resolve("lib").resolve("node_modules") }.toList()
            }
        }.getOrDefault(emptyList())
    }

    /** Command that ends a process tree; POSIX returns null (the caller uses ProcessHandle). */
    fun killTreeCommand(pid: Long): List<String>? =
        if (isWindows) listOf("taskkill", "/PID", pid.toString(), "/T", "/F") else null

    // ---- paths ----

    /** Protocol path (page side) -> native path (JVM side). Non-Windows is identity. */
    fun toNativePath(path: String): String {
        if (!isWindows) return path
        val normalized = path.replace('\\', '/')
        if (normalized.startsWith("//")) return normalized.replace('/', '\\')
        val protocol = PROTOCOL_DRIVE.find(normalized)
        if (protocol != null) {
            return protocol.groupValues[1].uppercase() + ":\\" + protocol.groupValues[2].replace('/', '\\')
        }
        val native = NATIVE_DRIVE.find(normalized)
        if (native != null) {
            return native.groupValues[1].uppercase() + ":\\" + native.groupValues[2].replace('/', '\\')
        }
        return path
    }

    /** Native path -> protocol path; drive letters are normalized to upper case and UNC keeps `//`. */
    fun toProtocolPath(path: String): String {
        if (!isWindows) return path
        val normalized = path.replace('\\', '/')
        if (normalized.startsWith("//")) return normalized
        val drive = NATIVE_DRIVE.find(normalized) ?: return normalized
        return "/" + drive.groupValues[1].uppercase() + ":/" + drive.groupValues[2]
    }

    /** `~`, `~/`, `~\` and (Windows) `%NAME%` expansion for the three settings paths. */
    fun expandSettingPath(value: String): String {
        var result = value.trim()
        if (result.isEmpty()) return result
        if (isWindows) {
            result = WINDOWS_VARIABLE.replace(result) { match ->
                envValue(match.groupValues[1]) ?: match.value
            }
        }
        if (result == "~") return facts.home
        if (result.startsWith("~/") || result.startsWith("~\\")) {
            result = facts.home + result.substring(1)
        }
        return result
    }

    // ---- permissions ----

    fun supportsPosixPermissions(): Boolean = facts.posixPermissions

    /** null = no POSIX permissions on this platform; the caller logs the downgrade once and skips. */
    fun privatePermissions(directory: Boolean): Set<PosixFilePermission>? {
        if (!facts.posixPermissions) return null
        return if (directory) DIRECTORY_MODE else FILE_MODE
    }

    // ---- tags ----

    /** darwin-arm64 / darwin-x64 / win32-x64 / linux-arm64 / other-<arch>. */
    fun platformTag(): String = osTag() + "-" + archTag()

    fun osTag(): String = when (facts.os) {
        OsFamily.MAC -> "darwin"
        OsFamily.WINDOWS -> "win32"
        OsFamily.LINUX -> "linux"
        OsFamily.OTHER -> "other"
    }

    fun archTag(): String = when (val arch = facts.arch.lowercase()) {
        "aarch64", "arm64" -> "arm64"
        "amd64", "x86_64", "x8664" -> "x64"
        "x86", "i386", "i686" -> "x86"
        else -> arch.ifEmpty { "unknown" }
    }

    private companion object {
        val PROTOCOL_DRIVE = Regex("^/([A-Za-z]):/(.*)$")
        val NATIVE_DRIVE = Regex("^([A-Za-z]):/(.*)$")
        val WINDOWS_VARIABLE = Regex("%([A-Za-z_][A-Za-z0-9_]*)%")
        val DIRECTORY_MODE = setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE,
        )
        val FILE_MODE = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
    }
}
