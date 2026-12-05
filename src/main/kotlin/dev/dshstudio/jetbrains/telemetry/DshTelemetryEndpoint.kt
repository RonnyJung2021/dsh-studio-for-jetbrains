package dev.dshstudio.jetbrains.telemetry

import java.net.URI

/**
 * Endpoint injected at build time from a generated resource. Source code holds only the
 * resource name; an empty or invalid endpoint disables telemetry for the build.
 */
object DshTelemetryEndpoint {

    const val RESOURCE = "telemetry/endpoint.txt"

    fun read(loader: ClassLoader = DshTelemetryEndpoint::class.java.classLoader): String {
        return runCatching {
            loader.getResourceAsStream(RESOURCE)?.use { stream ->
                String(stream.readBytes(), Charsets.UTF_8).trim()
            } ?: ""
        }.getOrDefault("")
    }

    /**
     * Accepts https only, plus http for loopback hosts. Embedded credentials or a
     * malformed value count as unconfigured.
     */
    fun isValid(value: String): Boolean {
        if (value.isBlank()) return false
        return runCatching {
            val uri = URI(value)
            if (uri.host == null || uri.userInfo != null) return false
            when (uri.scheme) {
                "https" -> true
                "http" -> isLoopback(uri.host)
                else -> false
            }
        }.getOrDefault(false)
    }

    private fun isLoopback(host: String?): Boolean {
        if (host == null) return false
        val normalized = host.lowercase()
        return normalized == "localhost" || normalized == "127.0.0.1" || normalized == "::1" || normalized == "[::1]"
    }
}
