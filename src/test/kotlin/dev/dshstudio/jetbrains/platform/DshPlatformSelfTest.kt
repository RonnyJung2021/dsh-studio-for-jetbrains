package dev.dshstudio.jetbrains.platform

import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import kotlin.system.exitProcess

/**
 * Platform layer self-test. Runs as a plain main without JUnit or the IDE and
 * exits non-zero on failure.
 */
object DshPlatformSelfTestRunner {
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

    private fun contains(name: String, actual: List<*>, expected: Any?) {
        check(name, actual.contains(expected), "expected <$expected> in <$actual>")
    }

    fun run(): Int {
        osFamilies()
        nodeNames()
        shells()
        shellArguments()
        npmCacheRoots()
        globalModuleRoots()
        killTree()
        pathConversion()
        platformTags()
        wrapperRejection()
        settingsExpansion()
        privatePermissions()
        versionPolicy()
        return if (failures == 0) {
            println("platform self-test passed: $checks checks")
            0
        } else {
            println("platform self-test failed: $failures/$checks")
            1
        }
    }

    // ---- facts builders ----

    private fun windows(env: Map<String, String> = emptyMap(), arch: String = "amd64") = PlatformOps(
        PlatformFacts(
            os = OsFamily.WINDOWS,
            home = "C:\\Users\\t",
            env = env,
            pathSeparator = ';',
            arch = arch,
            posixPermissions = false,
        ),
    )

    private fun mac(env: Map<String, String> = emptyMap(), arch: String = "aarch64") = PlatformOps(
        PlatformFacts(
            os = OsFamily.MAC,
            home = "/Users/t",
            env = env,
            pathSeparator = ':',
            arch = arch,
            posixPermissions = true,
        ),
    )

    private fun linux(env: Map<String, String> = emptyMap(), arch: String = "x86_64") = PlatformOps(
        PlatformFacts(
            os = OsFamily.LINUX,
            home = "/home/t",
            env = env,
            pathSeparator = ':',
            arch = arch,
            posixPermissions = true,
        ),
    )

    // ---- vectors ----

    private fun osFamilies() {
        equal("detect mac os x", Platform.detectOs("Mac OS X"), OsFamily.MAC)
        equal("detect darwin", Platform.detectOs("darwin"), OsFamily.MAC)
        equal("detect windows", Platform.detectOs("Windows 11"), OsFamily.WINDOWS)
        equal("detect linux", Platform.detectOs("Linux"), OsFamily.LINUX)
        equal("detect other", Platform.detectOs("FreeBSD"), OsFamily.OTHER)
    }

    private fun nodeNames() {
        equal("windows node name", windows().nodeExecutableNames(), listOf("node.exe"))
        equal("mac node name", mac().nodeExecutableNames(), listOf("node"))
        equal("linux node name", linux().nodeExecutableNames(), listOf("node"))
        equal("windows executable names", windows().executableNames("dsh"), listOf("dsh.exe"))
        equal("posix executable names", mac().executableNames("dsh"), listOf("dsh"))
    }

    private fun shells() {
        equal("windows login shell", windows().loginShell(), null)
        equal("mac login shell default", mac().loginShell(), "/bin/zsh")
        equal("linux login shell default", linux().loginShell(), "/bin/sh")
        equal("linux login shell from env", linux(mapOf("SHELL" to "/bin/bash")).loginShell(), "/bin/bash")
        equal("mac login shell from fish", mac(mapOf("SHELL" to "/usr/local/bin/fish")).loginShell(), "/usr/local/bin/fish")
        equal("blank SHELL falls back", linux(mapOf("SHELL" to "  ")).loginShell(), "/bin/sh")
    }

    private fun shellArguments() {
        equal("login shell args", mac().loginShellArgs("printf x"), listOf("-ilc", "printf x"))
        val attempts = linux().loginShellAttempts("printf x")
        equal("login shell attempt count", attempts.size, 3)
        equal("login shell attempt 1", attempts[0], listOf("-ilc", "printf x"))
        equal("login shell attempt 2", attempts[1], listOf("-lc", "printf x"))
        equal("login shell attempt 3", attempts[2], listOf("-c", "printf x"))
    }

    private fun npmCacheRoots() {
        val windowsRoots = windows(mapOf("LOCALAPPDATA" to "C:\\Users\\t\\AppData\\Local")).npmCacheRoots()
        contains("windows npx root", windowsRoots, Paths.get("C:\\Users\\t\\AppData\\Local", "npm-cache"))

        val override = windows(
            mapOf(
                "npm_config_cache" to "D:\\cache",
                "LOCALAPPDATA" to "C:\\Users\\t\\AppData\\Local",
            ),
        ).npmCacheRoots()
        equal("npm_config_cache wins", override.firstOrNull(), Paths.get("D:\\cache"))

        contains("posix npx root", mac().npmCacheRoots(), Paths.get("/Users/t", ".npm"))
        contains("linux npx root", linux().npmCacheRoots(), Paths.get("/home/t", ".npm"))
    }

    private fun globalModuleRoots() {
        val windowsRoots = windows(mapOf("APPDATA" to "C:\\Users\\t\\AppData\\Roaming"))
            .globalModuleRoots(Paths.get("C:\\Users\\t\\AppData\\Roaming", "npm"))
        contains(
            "windows global root",
            windowsRoots,
            Paths.get("C:\\Users\\t\\AppData\\Roaming", "npm").resolve("node_modules"),
        )
        contains(
            "windows global prefix root",
            windowsRoots,
            Paths.get("C:\\Users\\t\\AppData\\Roaming", "npm").resolve("node_modules"),
        )
        contains("linux global root", linux().globalModuleRoots(null), Paths.get("/usr/lib/node_modules"))
        contains("mac global root", mac().globalModuleRoots(null), Paths.get("/opt/homebrew/lib/node_modules"))
        contains(
            "posix global prefix root",
            linux().globalModuleRoots(Paths.get("/usr/local")),
            Paths.get("/usr/local/lib/node_modules"),
        )
    }

    private fun killTree() {
        equal("windows taskkill", windows().killTreeCommand(42), listOf("taskkill", "/PID", "42", "/T", "/F"))
        equal("posix kill tree", mac().killTreeCommand(42), null)
        equal("linux kill tree", linux().killTreeCommand(7), null)
    }

    private fun pathConversion() {
        val ops = windows()
        equal("protocol to native", ops.toNativePath("/C:/a b/x.kt"), "C:\\a b\\x.kt")
        equal("lower case protocol drive to native", ops.toNativePath("/c:/a/x.kt"), "C:\\a\\x.kt")
        equal("unc to native", ops.toNativePath("//srv/share/a.kt"), "\\\\srv\\share\\a.kt")
        equal("native to protocol", ops.toProtocolPath("C:\\a\\x.kt"), "/C:/a/x.kt")
        equal("lower case drive to protocol", ops.toProtocolPath("c:\\a\\x.kt"), "/C:/a/x.kt")
        equal("unc to protocol", ops.toProtocolPath("\\\\srv\\share\\a.kt"), "//srv/share/a.kt")
        equal("native to protocol keeps slash", ops.toProtocolPath("/C:/a/x.kt"), "/C:/a/x.kt")
        equal("posix path identity", mac().toProtocolPath("/opt/x/a.kt"), "/opt/x/a.kt")
        equal("posix native identity", mac().toNativePath("/opt/x/a.kt"), "/opt/x/a.kt")
        equal("windows native drive upper", ops.toNativePath("c:/a/x.kt"), "C:\\a\\x.kt")
    }

    private fun platformTags() {
        equal("mac arm64 tag", mac(arch = "aarch64").platformTag(), "darwin-arm64")
        equal("mac x64 tag", mac(arch = "x86_64").platformTag(), "darwin-x64")
        equal("windows x64 tag", windows(arch = "amd64").platformTag(), "win32-x64")
        equal("windows arm64 tag", windows(arch = "arm64").platformTag(), "win32-arm64")
        equal("linux x64 tag", linux(arch = "x86_64").platformTag(), "linux-x64")
        equal("linux arm64 tag", linux(arch = "aarch64").platformTag(), "linux-arm64")
        equal("unknown arch tag", windows(arch = "mips").platformTag(), "win32-mips")
        val other = PlatformOps(PlatformFacts(OsFamily.OTHER, "/", emptyMap(), ':', "sparc", true))
        equal("other os tag", other.platformTag(), "other-sparc")
    }

    private fun wrapperRejection() {
        check("reject .cmd", windows().isScriptWrapper("C:\\Program Files\\nodejs\\node.cmd"))
        check("reject .bat", windows().isScriptWrapper("C:\\bin\\node.BAT"))
        check("reject .ps1", windows().isScriptWrapper("C:\\bin\\node.ps1"))
        check("accept node.exe", !windows().isScriptWrapper("C:\\Program Files\\nodejs\\node.exe"))
        check("accept bare node", !mac().isScriptWrapper("/usr/local/bin/node"))
    }

    private fun settingsExpansion() {
        equal("expand ~ slash", mac().expandSettingPath("~/work"), "/Users/t/work")
        equal("expand bare ~", mac().expandSettingPath("~"), "/Users/t")
        equal("expand ~ backslash", windows().expandSettingPath("~\\work"), "C:\\Users\\t\\work")
        equal(
            "expand windows variable",
            windows(mapOf("LOCALAPPDATA" to "C:\\Users\\t\\AppData\\Local"))
                .expandSettingPath("%LOCALAPPDATA%\\node.exe"),
            "C:\\Users\\t\\AppData\\Local\\node.exe",
        )
        equal(
            "unknown windows variable stays",
            windows().expandSettingPath("%NOPE%\\node.exe"),
            "%NOPE%\\node.exe",
        )
        equal("blank setting", mac().expandSettingPath("   "), "")
        equal("posix variable untouched", mac(mapOf("HOME" to "/x")).expandSettingPath("%HOME%/y"), "%HOME%/y")
    }

    private fun versionPolicy() {
        equal("engine range", VersionPolicy.ENGINE_RANGE, ">=0.2.0 <0.3.0")
        equal("engine version", VersionPolicy.ENGINE_VERSION, "0.2.2-rc.5")
        equal("min node", VersionPolicy.MIN_NODE_VERSION, "22.18.0")
        check("0.2.2-rc.5 supported", VersionPolicy.inEngineRange("0.2.2-rc.5"))
        check("0.2.9 supported", VersionPolicy.inEngineRange("0.2.9"))
        check("0.1.9 rejected", !VersionPolicy.inEngineRange("0.1.9"))
        check("0.3.0 rejected", !VersionPolicy.inEngineRange("0.3.0"))
        check("1.0.0 rejected", !VersionPolicy.inEngineRange("1.0.0"))
        check("unknown rejected", !VersionPolicy.inEngineRange("unknown"))
        check("22.18.0 node ok", VersionPolicy.meetsMinimumNode("22.18.0"))
        check("22.23.5 node ok", VersionPolicy.meetsMinimumNode("22.23.5"))
        check("v24.11.1 node ok", VersionPolicy.meetsMinimumNode("v24.11.1"))
        check("25.0.0 node ok", VersionPolicy.meetsMinimumNode("25.0.0"))
        check("22.17.0 node rejected", !VersionPolicy.meetsMinimumNode("22.17.0"))
        check("22.12.0 node rejected", !VersionPolicy.meetsMinimumNode("22.12.0"))
        check("21.7.3 node rejected", !VersionPolicy.meetsMinimumNode("21.7.3"))
        check("20.20.2 node rejected", !VersionPolicy.meetsMinimumNode("20.20.2"))
        check("unknown node rejected", !VersionPolicy.meetsMinimumNode("unknown"))
        check("0.3.0 > 0.2.9", VersionPolicy.compareVersions("0.3.0", "0.2.9") > 0)
        check("v24.11.1 > 24.9.0", VersionPolicy.compareVersions("v24.11.1", "24.9.0") > 0)
    }

    private fun privatePermissions() {
        val directoryMode = mac().privatePermissions(directory = true)
        equal("posix directory mode size", directoryMode?.size, 3)
        check(
            "posix directory mode contents",
            directoryMode == setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            ),
        )
        equal(
            "posix file mode",
            mac().privatePermissions(directory = false),
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
        )
        equal("windows directory mode", windows().privatePermissions(directory = true), null)
        equal("windows file mode", windows().privatePermissions(directory = false), null)
        check("windows suppresses posix", !windows().supportsPosixPermissions())
        check("mac supports posix", mac().supportsPosixPermissions())
    }
}

fun main() {
    exitProcess(DshPlatformSelfTestRunner.run())
}
