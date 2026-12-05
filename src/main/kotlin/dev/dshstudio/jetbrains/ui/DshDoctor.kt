package dev.dshstudio.jetbrains.ui

import com.google.gson.JsonParser
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.ui.jcef.JBCefApp
import dev.dshstudio.jetbrains.DshConstants
import dev.dshstudio.jetbrains.DshMessages
import dev.dshstudio.jetbrains.engine.DshEngine
import dev.dshstudio.jetbrains.engine.DshFailureException
import dev.dshstudio.jetbrains.engine.DshHome
import dev.dshstudio.jetbrains.log.DshLogLevel
import dev.dshstudio.jetbrains.log.DshLogService
import dev.dshstudio.jetbrains.platform.Platform
import dev.dshstudio.jetbrains.platform.VersionPolicy
import dev.dshstudio.jetbrains.session.DshSessionService
import dev.dshstudio.jetbrains.settings.DshSettings
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.TimeUnit

/** Eleven diagnostics rendered in output order; no network access. */
object DshDoctor {

    fun report(project: Project): String {
        val log = project.service<DshLogService>()
        val settings = DshSettings.getInstance()
        val session = project.service<DshSessionService>()
        val engine = DshEngine(log)
        val home = DshHome(session.harnessHome(), log)
        val platform = Platform.of(Platform.facts())
        val lines = mutableListOf<String>()

        fun line(status: String, labelKey: String, value: String) {
            lines += DshMessages.get("doctor.line", status, DshMessages.get(labelKey), value)
        }

        // Platform
        line(
            ok(),
            "doctor.platform",
            DshMessages.get(
                "doctor.platformValue",
                platform.platformTag(),
                if (JBCefApp.isSupported()) DshMessages.get("doctor.ok") else DshMessages.get("doctor.fail"),
            ),
        )

        // Node
        val nodeResult = runCatching { engine.resolveNode(settings) }
        val node = nodeResult.getOrNull()
        if (node == null) {
            val failure = nodeResult.exceptionOrNull() as? DshFailureException
            line(warn(), "doctor.node", failure?.detail ?: DshMessages.get("doctor.missing"))
        } else {
            val version = nodeVersion(node.toString())
            line(
                if (version != null && VersionPolicy.meetsMinimumNode(version)) ok() else warn(),
                "doctor.node",
                node.toString() + " " + (version ?: "") + "  (>= " + DshConstants.MIN_NODE_VERSION + ")",
            )
        }

        // Engine entry
        val entry = runCatching { engine.resolveEntry(settings) }.getOrNull()
        line(
            if (entry != null) ok() else warn(),
            "doctor.engine",
            entry?.toString() ?: DshMessages.get("doctor.missing"),
        )

        // Engine version
        val version = entry?.let { engine.engineVersion(it) } ?: "unknown"
        line(
            if (entry != null && engine.isSupportedVersion(version)) ok() else warn(),
            "doctor.version",
            version + "  (" + DshConstants.VERSION_RANGE + ")",
        )

        // Harness home
        val homePath = session.harnessHome()
        val homeExists = Files.isDirectory(homePath)
        val homeWritable = homeExists && Files.isWritable(homePath)
        line(
            when {
                homeWritable -> ok()
                homeExists -> fail()
                else -> warn()
            },
            "doctor.home",
            when {
                !homeExists -> homePath.toString() + " (" + DshMessages.get("doctor.missing") + ")"
                !homeWritable -> homePath.toString() + " (" + DshMessages.get("doctor.unwritable") + ")"
                else -> homePath.toString()
            },
        )

        // Credentials file (Windows exposes no POSIX permissions)
        val credentials = Paths.get(platform.home, ".dsh", ".credentials.yaml")
        val readable = Files.isReadable(credentials)
        val posixSupported = platform.supportsPosixPermissions()
        val permissions = if (posixSupported) {
            runCatching { Files.getPosixFilePermissions(credentials) }.getOrNull()
        } else {
            null
        }
        val tooOpen = posixSupported && permissions != null && (
            PosixFilePermission.GROUP_READ in permissions || PosixFilePermission.OTHERS_READ in permissions
        )
        line(
            if (readable && posixSupported && !tooOpen) ok() else warn(),
            "doctor.credentials",
            when {
                !readable -> credentials.toString() + " (" + DshMessages.get("doctor.missing") + ")"
                !posixSupported -> credentials.toString() + " (" + DshMessages.get("doctor.credentialsAcl") + ")"
                tooOpen -> credentials.toString() + " (chmod 600)"
                else -> credentials.toString()
            },
        )

        // Page plugin (unpacked directory)
        val pageRoot = Paths.get(PathManager.getSystemPath(), "dsh-studio", "page", DshHome.pageVersion())
        val pageFiles = listOf(
            pageRoot.resolve(DshConstants.PAGE_PACKAGE).resolve("lib").resolve("client.js"),
            pageRoot.resolve(DshConstants.PAGE_PACKAGE).resolve("package.json"),
        )
        val missingPage = pageFiles.filter { !Files.isRegularFile(it) }
        line(
            if (missingPage.isEmpty()) ok() else fail(),
            "doctor.page",
            if (missingPage.isEmpty()) pageRoot.toString() else missingPage.joinToString(", ") { it.fileName.toString() },
        )

        // Patch file
        val patch = homePath.resolve("studio.patch.yaml")
        val patchIsArray = Files.isRegularFile(patch) && runCatching {
            JsonParser.parseString(Files.readString(patch)).isJsonArray
        }.getOrDefault(false)
        line(
            if (patchIsArray) ok() else warn(),
            "doctor.patch",
            if (patchIsArray) patch.toString() else DshMessages.get("doctor.noPatch"),
        )

        // Engine record
        val record = home.readRecord()
        line(
            when {
                record == null -> warn()
                DshHome.isPidAlive(record.pid) -> ok()
                else -> warn()
            },
            "doctor.record",
            if (record == null) {
                DshMessages.get("doctor.noRecord")
            } else {
                "pid=" + record.pid + " port=" + record.port + " alive=" + DshHome.isPidAlive(record.pid)
            },
        )

        // Heartbeat
        val windows = homePath.resolve("windows")
        val windowCount = if (Files.isDirectory(windows)) {
            runCatching { Files.list(windows).use { it.count() } }.getOrNull()
        } else {
            null
        }
        line(
            if (windowCount == null) warn() else ok(),
            "doctor.heartbeat",
            if (windowCount == null) DshMessages.get("doctor.missing") else DshMessages.get("doctor.windows", windowCount.toString()),
        )

        // JCEF
        line(
            if (JBCefApp.isSupported()) ok() else fail(),
            "doctor.jcef",
            if (JBCefApp.isSupported()) DshMessages.get("doctor.ok") else DshMessages.get("doctor.fail"),
        )

        log.append(DshLogLevel.INFO, dev.dshstudio.jetbrains.DshScope.DOCTOR, "[doctor] generated " + lines.size + " lines")
        return lines.joinToString("\n")
    }

    private fun nodeVersion(node: String): String? = runCatching {
        val process = ProcessBuilder(node, "--version").redirectErrorStream(true).start()
        if (!process.waitFor(3, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return@runCatching null
        }
        process.inputStream.bufferedReader().readText().trim().ifEmpty { null }
    }.getOrNull()

    private fun ok(): String = DshMessages.get("doctor.ok")
    private fun warn(): String = DshMessages.get("doctor.warn")
    private fun fail(): String = DshMessages.get("doctor.fail")
}
