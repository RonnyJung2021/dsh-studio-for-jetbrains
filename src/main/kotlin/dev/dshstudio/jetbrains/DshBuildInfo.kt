package dev.dshstudio.jetbrains

/**
 * Build-time constants injected as generated resources.
 *
 * The plugin version is written by Gradle during the build. Reading it from the platform plugin
 * registry (`PluginManagerCore`) would touch internal API, which the Marketplace verifier rejects,
 * so sources only reference the resource name.
 */
object DshBuildInfo {

    const val VERSION_RESOURCE = "dsh/version.txt"

    /** Falls back to `0.0.0` when the resource is missing (e.g. running from raw classes). */
    fun version(loader: ClassLoader = DshBuildInfo::class.java.classLoader): String =
        runCatching {
            loader.getResourceAsStream(VERSION_RESOURCE)?.use { stream ->
                String(stream.readBytes(), Charsets.UTF_8).trim()
            }
        }.getOrNull().orEmpty().ifEmpty { "0.0.0" }
}
