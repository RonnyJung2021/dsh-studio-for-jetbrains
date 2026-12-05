package dev.dshstudio.jetbrains.telemetry

import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom

/** A resolved identity; `deviceScope = host` means the shared file was unusable and the host-private store was used. */
data class DshTelemetryIdentity(
    val anonId: String,
    val deviceScope: String,
    val firstInstall: Boolean,
    val installAgeDays: Long?,
)

/**
 * Device identity at the fixed path `~/.dsh-studio/telemetry/device-id`, independent of
 * the configured home, so one machine yields one device instance per OS account. If the
 * shared file is unreadable or unwritable it falls back to the host-private directory and
 * marks `device_scope = host`, never overwriting the shared file.
 */
object DshTelemetryIdentityResolver {

    const val SALT = "dsh-studio-v1"
    const val HOME_DIR_NAME = ".dsh-studio"
    const val DEVICE_FILE_NAME = "device-id"
    const val INSTALL_MARKER = "install-first-seen.txt"

    private val DEVICE_ID = Regex("^[A-Za-z0-9_-]{16,128}$")

    fun resolve(
        home: Path,
        privateDir: Path,
        now: Long,
        random: (Int) -> ByteArray = ::secureRandom,
    ): DshTelemetryIdentity? {
        val shared = runCatching { resolveShared(home, random) }.getOrNull()
        val fromPrivate = runCatching { resolvePrivate(privateDir, random) }.getOrNull()
        val deviceId = shared ?: fromPrivate ?: return null
        val scope = if (shared != null) "shared" else "host"

        val marker = runCatching { firstSeen(privateDir, now) }.getOrNull()
        val firstInstall = marker?.created == true
        val installAgeDays = if (marker?.value != null && !marker.created) {
            ((now - marker.value) / 86_400_000L).coerceAtLeast(0)
        } else {
            null
        }

        return DshTelemetryIdentity(
            anonId = "anon_" + sha256Hex("$SALT:$deviceId").take(16),
            deviceScope = scope,
            firstInstall = firstInstall,
            installAgeDays = installAgeDays,
        )
    }

    private fun resolveShared(home: Path, random: (Int) -> ByteArray): String? {
        ensureDir(home)
        val telemetryDir = home.resolve("telemetry")
        ensureDir(telemetryDir)
        val file = telemetryDir.resolve(DEVICE_FILE_NAME)
        if (Files.isSymbolicLink(file)) return null
        readValid(file)?.let { return it }
        if (Files.exists(file)) return null
        return createExclusive(file, random)
    }

    private fun resolvePrivate(privateDir: Path, random: (Int) -> ByteArray): String? {
        ensureDir(privateDir)
        val file = privateDir.resolve(DEVICE_FILE_NAME)
        if (Files.isSymbolicLink(file)) return null
        readValid(file)?.let { return it }
        if (Files.exists(file)) return null
        return createExclusive(file, random)
    }

    /** Later writers re-read instead of generating; an empty file gets a short write grace period. */
    private fun readValid(file: Path): String? {
        repeat(12) {
            if (!Files.isRegularFile(file)) return null
            val text = runCatching {
                if (Files.size(file) > 512) return null
                Files.readString(file).trim()
            }.getOrNull()
            if (text != null && DEVICE_ID.matches(text)) return text
            if (text != null && text.isNotEmpty()) return null
            Thread.sleep(25)
        }
        return null
    }

    /** Creates with O_EXCL; on collision it re-reads and never overwrites. */
    private fun createExclusive(file: Path, random: (Int) -> ByteArray): String? {
        val bytes = random(32)
        if (bytes.isEmpty()) return null
        val id = bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        return try {
            Files.write(
                file,
                "$id\n".toByteArray(Charsets.UTF_8),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            )
            setPerms(file, "rw-------")
            id
        } catch (_: FileAlreadyExistsException) {
            readValid(file)
        } catch (_: Exception) {
            null
        }
    }

    private data class FirstSeen(val value: Long?, val created: Boolean)

    private fun firstSeen(privateDir: Path, now: Long): FirstSeen {
        val marker = privateDir.resolve(INSTALL_MARKER)
        val existing = runCatching {
            if (Files.isRegularFile(marker)) Files.readString(marker).trim().toLongOrNull() else null
        }.getOrNull()
        if (existing != null && existing > 0) return FirstSeen(existing, false)
        return try {
            Files.write(
                marker,
                now.toString().toByteArray(Charsets.UTF_8),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            )
            setPerms(marker, "rw-------")
            FirstSeen(now, true)
        } catch (_: FileAlreadyExistsException) {
            FirstSeen(runCatching { Files.readString(marker).trim().toLongOrNull() }.getOrNull(), false)
        } catch (_: Exception) {
            FirstSeen(null, false)
        }
    }

    private fun ensureDir(dir: Path) {
        Files.createDirectories(dir)
        setPerms(dir, "rwx------")
    }

    private fun setPerms(path: Path, value: String) {
        runCatching {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(value))
        }
    }

    private fun secureRandom(count: Int): ByteArray {
        val bytes = ByteArray(count)
        SecureRandom().nextBytes(bytes)
        return bytes
    }
}
