package dev.dshstudio.jetbrains.bridge

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefJSQuery
import dev.dshstudio.jetbrains.DshMethods
import dev.dshstudio.jetbrains.DshScope
import dev.dshstudio.jetbrains.engine.DshJson
import dev.dshstudio.jetbrains.log.DshLogLevel
import dev.dshstudio.jetbrains.log.DshLogService
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The page and host exchange two functions; each message is one JSON string and is never fragmented. */
class DshBridge(
    private val browser: JBCefBrowser,
    private val project: Project,
    private val log: DshLogService,
    private val onHello: (Set<String>) -> Unit,
    private val handlers: Map<String, (JsonObject) -> JsonObject>,
) {

    private val pending = ConcurrentHashMap<String, CompletableFuture<JsonObject>>()
    private val sequence = AtomicInteger(0)
    private val scheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "dsh-bridge-timeout").apply { isDaemon = true }
        }

    /** The query must exist before the page loads, or JCEF injects no cefQuery route into the document. */
    private val query: JBCefJSQuery = JBCefJSQuery.create(browser).apply {
        addHandler { value ->
            handleIncoming(value)
            JBCefJSQuery.Response("")
        }
    }

    @Volatile
    private var closed = false

    /** Installs the shim for the main frame; repeated calls are idempotent. */
    fun installShim() {
        if (closed) return
        injectShimScript(query)
    }

    private fun injectShimScript(active: JBCefJSQuery) {
        val script = buildString {
            append("(function(){")
            append("window.__dshHostSend = function(json) {")
            append(active.inject("json"))
            append("};")
            append("window.__dshHostSend.__installed = true;")
            // Pins the panel to this IDE project; the page needs the absolute path to select its workspace.
            append("window.__dshStudioProject = ")
            append(com.google.gson.JsonPrimitive(project.basePath ?: "").toString())
            append(";")
            append("})();")
        }
        browser.cefBrowser.executeJavaScript(script, browser.cefBrowser.url, 0)
        log.append(DshLogLevel.DEBUG, DshScope.PAGE, "[page] shim installed")
    }

    fun callPage(method: String, params: JsonObject, timeoutMs: Long): CompletableFuture<JsonObject> {
        val future = CompletableFuture<JsonObject>()
        if (closed) {
            future.completeExceptionally(DshBridgeError("E_BRIDGE_CLOSED", "the panel was closed"))
            return future
        }
        val id = "h-" + sequence.incrementAndGet()
        pending[id] = future

        val message = JsonObject().apply {
            addProperty("k", "req")
            addProperty("id", id)
            addProperty("method", method)
            add("params", params)
        }
        val payload = DshJson.gson.toJson(message)
        // Double serialization: the payload contains quotes and backslashes that must be escaped.
        val literal = DshJson.gson.toJson(payload)
        // The page receiver may be missing after a reload; warn instead of timing out silently.
        val script = dispatchScript(literal)

        ApplicationManager.getApplication().invokeLater {
            if (closed) {
                pending.remove(id)?.completeExceptionally(DshBridgeError("E_BRIDGE_CLOSED", "the panel was closed"))
                return@invokeLater
            }
            val cefBrowser = browser.cefBrowser
            if (cefBrowser == null) {
                pending.remove(id)?.completeExceptionally(DshBridgeError("E_BRIDGE_CLOSED", "no browser"))
                return@invokeLater
            }
            cefBrowser.executeJavaScript(script, cefBrowser.url, 0)
        }

        scheduler.schedule({
            val stillPending = pending.remove(id)
            stillPending?.completeExceptionally(DshBridgeError("E_TIMEOUT", "no reply for " + method))
        }, timeoutMs, TimeUnit.MILLISECONDS)
        return future
    }

    private fun dispatchScript(literal: String): String =
        "if (window.__dshPageReceive) { window.__dshPageReceive($literal); } " +
            "else { console.warn('[dsh-studio] page receiver missing; host message dropped'); }"

    private fun handleIncoming(raw: String) {
        val message = runCatching { JsonParser.parseString(raw) }.getOrNull()?.let { DshJson.obj(it) } ?: return
        when (DshJson.stringOrNull(message.get("k"))) {
            "res" -> {
                val id = DshJson.stringOrNull(message.get("id")) ?: return
                val future = pending.remove(id) ?: return
                val error = DshJson.obj(message.get("error"))
                if (error != null) {
                    future.completeExceptionally(
                        DshBridgeError(
                            DshJson.stringOrNull(error.get("code")) ?: "E_INTERNAL",
                            DshJson.stringOrNull(error.get("message")) ?: "page call failed",
                        ),
                    )
                } else {
                    future.complete(DshJson.obj(message.get("result")) ?: JsonObject())
                }
            }
            "req" -> {
                val id = DshJson.stringOrNull(message.get("id")) ?: return
                val method = DshJson.stringOrNull(message.get("method")) ?: ""
                val params = DshJson.obj(message.get("params")) ?: JsonObject()
                val handler = handlers[method]
                if (handler == null) {
                    respond(id, null, DshBridgeError("E_UNKNOWN_METHOD", "the host does not implement " + method))
                    return
                }
                ApplicationManager.getApplication().executeOnPooledThread {
                    try {
                        respond(id, handler(params), null)
                    } catch (error: DshBridgeError) {
                        respond(id, null, error)
                    } catch (error: Exception) {
                        respond(id, null, DshBridgeError("E_INTERNAL", error.message ?: error.toString()))
                    }
                }
            }
            "hello" -> {
                val capabilities = DshJson.obj(message)?.get("capabilities")
                    ?.takeIf { it.isJsonArray }
                    ?.asJsonArray
                    ?.mapNotNull { DshJson.stringOrNull(it) }
                    ?.toSet()
                    ?: emptySet()
                log.append(
                    DshLogLevel.INFO,
                    DshScope.PAGE,
                    "[page] hello capabilities=" + capabilities.size + " [" + DshMethods.PAGE_METHODS.count { it in capabilities } + "/4]",
                )
                onHello(capabilities)
            }
        }
    }

    private fun respond(id: String, result: JsonObject?, error: DshBridgeError?) {
        val message = JsonObject().apply {
            addProperty("k", "res")
            addProperty("id", id)
            if (error != null) {
                add("error", JsonObject().apply {
                    addProperty("code", error.code)
                    addProperty("message", error.message)
                })
            } else {
                add("result", result ?: JsonObject())
            }
        }
        val payload = DshJson.gson.toJson(message)
        val literal = DshJson.gson.toJson(payload)
        ApplicationManager.getApplication().invokeLater {
            if (closed) return@invokeLater
            val cefBrowser = browser.cefBrowser ?: return@invokeLater
            cefBrowser.executeJavaScript(
                dispatchScript(literal),
                cefBrowser.url,
                0,
            )
        }
    }

    fun resetPending(reason: String) {
        val keys = pending.keys.toList()
        keys.forEach { id ->
            pending.remove(id)?.completeExceptionally(DshBridgeError("E_BRIDGE_CLOSED", reason))
        }
    }

    fun dispose() {
        closed = true
        resetPending("the panel was released")
        scheduler.shutdownNow()
        runCatching { query.dispose() }
    }

    fun isInstalled(): Boolean = !query.isDisposed
}

class DshBridgeError(val code: String, override val message: String) : Exception(message)
