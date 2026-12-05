package dev.dshstudio.jetbrains.telemetry

import java.security.MessageDigest
import java.util.Locale

/**
 * Per-row identity and environment. Host and engine rows share one shape: host and
 * window fields fill on host rows, launcher and engine fields on engine rows.
 */
data class DshTelemetryContext(
    val anonId: String,
    val deviceScope: String,
    val appVersion: String,
    val platform: String,
    val host: String? = null,
    val windowId: String? = null,
    val hostVersion: String? = null,
    val osVersion: String? = null,
    val osArch: String? = null,
    val launcherHost: String? = null,
    val engineVersion: String? = null,
    val enginePid: Long? = null,
    val engineStartedAt: Long? = null,
    val locale: String? = null,
)

/**
 * Canonical row encoder, byte-identical to the engine-side encoder.
 * Keys sort by UTF-16 code unit, null and empty values drop, scalars stringify, and
 * output is compact UTF-8 JSON.
 */
object DshTelemetryEncoder {

    private val FIELD_NAME = Regex("^[a-z][a-z0-9_]*$")
    private val OFFICIAL_PROVIDERS = setOf("deepseek-official", "deepseek-account")
    private val STACK_DIGEST = Regex("([^/\\\\\\s()]+:\\d+:\\d+)")

    fun encode(
        contract: DshTelemetryContract,
        context: DshTelemetryContext,
        event: String,
        ts: Long,
        eventId: String,
        fields: Map<String, Any?>,
    ): String {
        val spec = contract.event(event) ?: throw IllegalArgumentException("unknown event: $event")
        val row = LinkedHashMap<String, Any?>()
        row["event"] = event
        row["event_id"] = eventId
        row["ts"] = ts
        row["schema_version"] = contract.schemaVersion
        row["product"] = contract.product
        row["anon_id"] = context.anonId
        row["app_version"] = context.appVersion
        row["platform"] = context.platform
        row["device_scope"] = context.deviceScope

        if (spec.owner == "host") {
            row["host"] = context.host
            row["window_id"] = context.windowId
            row["host_version"] = context.hostVersion
            row["os_version"] = context.osVersion
            row["os_arch"] = context.osArch
        } else {
            row["launcher_host"] = context.launcherHost
            row["engine_version"] = context.engineVersion
        }
        // Engine instance fields are optional on both row types.
        row["engine_pid"] = context.enginePid
        row["engine_started_at"] = context.engineStartedAt

        for ((name, value) in fields) {
            if (name == "event" || name == "event_id" || name == "ts") {
                throw IllegalArgumentException("field $name is reserved")
            }
            if (contract.field(name) == null) {
                throw IllegalArgumentException("field $name is not in the contract")
            }
            row[name] = value
        }
        return canonicalize(row)
    }

    fun canonicalize(values: Map<String, Any?>): String {
        val keys = values.keys.sortedWith(compareBy { it })
        val builder = StringBuilder()
        builder.append('{')
        var first = true
        for (key in keys) {
            val text = wireValue(values[key]) ?: continue
            if (!FIELD_NAME.matches(key)) throw IllegalArgumentException("invalid field name: $key")
            if (!first) builder.append(',')
            first = false
            builder.append(jsonString(key)).append(':').append(jsonString(text))
        }
        builder.append('}')
        return builder.toString()
    }

    fun addField(line: String, name: String, value: String): String {
        if (!FIELD_NAME.matches(name)) return line
        val parsed = runCatching {
            com.google.gson.JsonParser.parseString(line)
        }.getOrNull() ?: return line
        if (!parsed.isJsonObject) return line
        val map = LinkedHashMap<String, Any?>()
        for ((key, element) in parsed.asJsonObject.entrySet()) {
            if (element.isJsonPrimitive && element.asJsonPrimitive.isString) map[key] = element.asString
        }
        map[name] = value
        return runCatching { canonicalize(map) }.getOrDefault(line)
    }

    fun wireValue(value: Any?): String? {
        if (value == null) return null
        if (value is String) return if (value.isEmpty()) null else value
        if (value is Boolean) return if (value) "true" else "false"
        if (value is Double) {
            if (!value.isFinite()) throw IllegalArgumentException("non-finite number")
            // JS String(1.0) is "1"; Kotlin would emit "1.0", so integral doubles go through Long.
            return if (value % 1.0 == 0.0 && value <= Long.MAX_VALUE && value >= Long.MIN_VALUE) {
                value.toLong().toString()
            } else {
                value.toString()
            }
        }
        if (value is Float) {
            if (!value.isFinite()) throw IllegalArgumentException("non-finite number")
            return if (value % 1.0f == 0.0f) value.toLong().toString() else value.toString()
        }
        if (value is Number) return value.toString()
        throw IllegalArgumentException("unsupported value type: " + value.javaClass.name)
    }

    /** Escaping matches JS JSON.stringify: slash and non-ASCII characters stay as-is. */
    fun jsonString(text: String): String {
        val builder = StringBuilder(text.length + 2)
        builder.append('"')
        for (char in text) {
            when (char) {
                '"' -> builder.append("\\\"")
                '\\' -> builder.append("\\\\")
                '\b' -> builder.append("\\b")
                '\u000C' -> builder.append("\\f")
                '\n' -> builder.append("\\n")
                '\r' -> builder.append("\\r")
                '\t' -> builder.append("\\t")
                else -> {
                    if (char.code < 0x20) {
                        builder.append("\\u").append(String.format(Locale.ROOT, "%04x", char.code))
                    } else {
                        builder.append(char)
                    }
                }
            }
        }
        builder.append('"')
        return builder.toString()
    }

    /** `sess_` plus the first 16 hex chars of sha256; the raw id is a local directory name and is never uploaded. */
    fun hashSession(raw: String?): String? {
        if (raw.isNullOrEmpty()) return null
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        return "sess_" + hex.take(16)
    }

    /** Official providers keep their name; everything else becomes custom so user-defined vendor names stay local. */
    fun normalizeProvider(raw: String?): Pair<String, String> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return "unknown" to "unknown"
        if (text in OFFICIAL_PROVIDERS) return text to "official"
        return "custom" to "custom"
    }

    fun stackDigest(throwable: Throwable?): String? {
        if (throwable == null) return null
        // JVM frames usually carry only a line number; messages sometimes include file:line:col, so scan both.
        val text = throwable.toString() + "\n" + throwable.stackTrace.joinToString("\n") { it.toString() }
        return sanitizeStackDigest(text)
    }

    /** Collapses any text to `file:line:col`; callers must not write `stack_digest` directly. */
    fun sanitizeStackDigest(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val match = STACK_DIGEST.find(text) ?: return null
        return match.groupValues[1].take(200)
    }
}
