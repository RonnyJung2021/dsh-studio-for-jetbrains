package dev.dshstudio.jetbrains.telemetry

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.InputStream
import java.nio.charset.StandardCharsets

data class DshTelemetryField(
    val name: String,
    val type: String,
    val scope: String,
    val semantics: String,
)

data class DshTelemetryEvent(
    val name: String,
    val owner: String,
    val required: List<String>,
    val optional: List<String>,
    val enums: Map<String, List<String>>,
)

/**
 * Read-only view of `telemetry/contract.json`, the single source of field metadata.
 * Any load or validation failure returns null so telemetry stays off (fail closed).
 */
class DshTelemetryContract private constructor(
    val schemaVersion: String,
    val product: String,
    val params: Map<String, Long>,
    val retryMs: List<Long>,
    val retryJitter: Double,
    val fields: Map<String, DshTelemetryField>,
    val events: Map<String, DshTelemetryEvent>,
    val denylist: List<String>,
    val serverMetadata: Map<String, String>,
    val rawHash: String,
) {

    fun field(name: String): DshTelemetryField? = fields[name]

    fun event(name: String): DshTelemetryEvent? = events[name]

    fun param(name: String, fallback: Long): Long = params[name] ?: fallback

    /**
     * User-facing disclosure generated from the contract: what we collect, what we never
     * collect, and what the receiver records automatically.
     */
    fun disclosureText(): String {
        val builder = StringBuilder()
        builder.append("We collect (numbers and enums only; never content):\n")
        for (field in fields.values.filter { it.scope == "all" }.sortedBy { it.name }) {
            builder.append("- ").append(field.name).append(": ").append(field.semantics).append('\n')
        }
        builder.append('\n')
        for (event in events.values.sortedBy { it.name }) {
            builder.append("- ").append(event.name).append(" (")
                .append(event.owner).append("): ")
            val names = (event.required + event.optional).distinct()
            builder.append(
                names.mapNotNull { fieldName ->
                    field(fieldName)?.let { "$fieldName=${it.semantics}" }
                }.joinToString("; "),
            )
            builder.append('\n')
        }
        builder.append("\nWe never collect:\n")
        for (item in denylist) builder.append("- ").append(item).append('\n')
        builder.append("\nRecorded automatically by the receiver:\n")
        for ((name, description) in serverMetadata.entries.sortedBy { it.key }) {
            builder.append("- ").append(name).append(": ").append(description).append('\n')
        }
        return builder.toString().trimEnd()
    }

    companion object {
        const val RESOURCE = "telemetry/contract.json"
        private val FIELD_NAME = Regex("^[a-z][a-z0-9_]*$")
        private val PARAM_NAMES = listOf(
            "flush_threshold",
            "flush_delay_ms",
            "batch_max",
            "queue_max",
            "http_timeout_ms",
            "periodic_ms",
            "engine_window_ms",
            "heartbeat_fast_ms",
            "heartbeat_slow_ms",
            "heartbeat_preempt_ms",
        )

        fun fromStream(stream: InputStream?): DshTelemetryContract? {
            if (stream == null) return null
            val bytes = stream.use { it.readBytes() }
            return fromBytes(bytes)
        }

        fun fromBytes(bytes: ByteArray): DshTelemetryContract? {
            val root = try {
                JsonParser.parseString(String(bytes, StandardCharsets.UTF_8))
            } catch (_: Exception) {
                return null
            }
            if (!root.isJsonObject) return null
            val json = root.asJsonObject
            val schemaVersion = string(json, "schema_version") ?: return null
            val product = string(json, "product") ?: return null

            val paramsJson = json.getAsJsonObject("params") ?: return null
            val params = LinkedHashMap<String, Long>()
            for ((key, value) in paramsJson.entrySet()) {
                if (value.isJsonPrimitive && value.asJsonPrimitive.isNumber) {
                    params[key] = value.asLong
                }
            }
            val retryArray = paramsJson.getAsJsonArray("retry_ms") ?: return null
            val retryMs = retryArray.mapNotNull { element ->
                if (element.isJsonPrimitive && element.asJsonPrimitive.isNumber) element.asLong else null
            }
            val jitter = paramsJson.get("retry_jitter")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble
                ?: 0.2

            val fieldsJson = json.getAsJsonObject("fields") ?: return null
            val fields = LinkedHashMap<String, DshTelemetryField>()
            for ((name, value) in fieldsJson.entrySet()) {
                if (!value.isJsonObject) return null
                val spec = value.asJsonObject
                fields[name] = DshTelemetryField(
                    name = name,
                    type = string(spec, "type") ?: return null,
                    scope = string(spec, "scope") ?: return null,
                    semantics = string(spec, "semantics") ?: return null,
                )
            }

            val eventsJson = json.getAsJsonObject("events") ?: return null
            val events = LinkedHashMap<String, DshTelemetryEvent>()
            for ((name, value) in eventsJson.entrySet()) {
                if (!value.isJsonObject) return null
                val spec = value.asJsonObject
                val enums = LinkedHashMap<String, List<String>>()
                spec.getAsJsonObject("enums")?.entrySet()?.forEach { (key, enumValue) ->
                    if (enumValue.isJsonArray) {
                        enums[key] = enumValue.asJsonArray.mapNotNull { element ->
                            if (element.isJsonPrimitive && element.asJsonPrimitive.isString) element.asString else null
                        }
                    }
                }
                events[name] = DshTelemetryEvent(
                    name = name,
                    owner = string(spec, "owner") ?: return null,
                    required = stringList(spec.getAsJsonArray("required")),
                    optional = stringList(spec.getAsJsonArray("optional")),
                    enums = enums,
                )
            }

            val denylist = stringList(json.getAsJsonArray("denylist"))
            val metadataJson = json.getAsJsonObject("server_metadata") ?: return null
            val serverMetadata = LinkedHashMap<String, String>()
            for ((name, value) in metadataJson.entrySet()) {
                if (value.isJsonPrimitive && value.asJsonPrimitive.isString) {
                    serverMetadata[name] = value.asString
                }
            }

            val contract = DshTelemetryContract(
                schemaVersion = schemaVersion,
                product = product,
                params = params,
                retryMs = retryMs,
                retryJitter = jitter,
                fields = fields,
                events = events,
                denylist = denylist,
                serverMetadata = serverMetadata,
                rawHash = sha256Hex(bytes),
            )
            return if (contract.validate().isEmpty()) contract else null
        }

        private fun string(json: JsonObject, name: String): String? {
            val value = json.get(name) ?: return null
            if (!value.isJsonPrimitive || !value.asJsonPrimitive.isString) return null
            val text = value.asString
            return if (text.isEmpty()) null else text
        }

        private fun stringList(array: JsonArray?): List<String> {
            if (array == null) return emptyList()
            return array.mapNotNull { element ->
                if (element.isJsonPrimitive && element.asJsonPrimitive.isString) element.asString else null
            }
        }
    }

    /** Mechanical validation of scopes, enums and required fields; any error disables telemetry. */
    fun validate(): List<String> {
        val errors = mutableListOf<String>()
        if (schemaVersion != "2") errors += "schema_version must be 2"
        if (product != "dsh-studio") errors += "product must be dsh-studio"
        if (denylist.isEmpty()) errors += "denylist must not be empty"
        if (serverMetadata["__tag____client_ip__"].isNullOrBlank()) errors += "server_metadata must document client ip"

        val common = listOf("event", "event_id", "ts", "schema_version", "product", "anon_id", "app_version", "platform", "device_scope")
        for (name in common) {
            val field = fields[name]
            if (field == null) errors += "missing common field $name"
            else if (field.scope != "all") errors += "common field $name must have scope all"
        }
        for (field in fields.values) {
            if (!FIELD_NAME.matches(field.name)) errors += "field name is not ascii lowercase: ${field.name}"
            // Client fields must never carry receiver-side __tag__ metadata.
            if (field.name.startsWith("__tag__")) errors += "field ${field.name} must not use the __tag__ prefix"
            if (field.name.contains("client_ip")) errors += "field ${field.name} must not contain client_ip"
            if (field.type !in setOf("string", "long")) errors += "field ${field.name} has an unsupported type"
            if (field.scope !in setOf("all", "host", "engine", "optional")) errors += "field ${field.name} has an unsupported scope"
        }
        for (event in events.values) {
            if (event.owner !in setOf("host", "engine")) errors += "event ${event.name} has an unsupported owner"
            for (name in event.required + event.optional) {
                if (fields[name] == null) errors += "event ${event.name} references an unknown field $name"
            }
            if (event.required.distinct().size != event.required.size) errors += "event ${event.name} has duplicate required fields"
            if (event.optional.any { it in event.required }) errors += "event ${event.name} lists a field as both required and optional"
            for ((name, values) in event.enums) {
                if (fields[name] == null) errors += "event ${event.name} enum references an unknown field $name"
                if (values.isEmpty()) errors += "event ${event.name} enum $name is empty"
            }
        }
        for (name in PARAM_NAMES) {
            val value = params[name]
            if (value == null || value < 0) errors += "param $name must be a non-negative number"
        }
        if (retryMs.isEmpty()) errors += "retry_ms must not be empty"
        if (retryJitter < 0 || retryJitter > 1) errors += "retry_jitter must be within 0..1"
        return errors
    }
}

fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(StandardCharsets.UTF_8))

fun sha256Hex(bytes: ByteArray): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
}

fun JsonElement.asTextOrNull(): String? =
    if (isJsonPrimitive && asJsonPrimitive.isString) asString else null
