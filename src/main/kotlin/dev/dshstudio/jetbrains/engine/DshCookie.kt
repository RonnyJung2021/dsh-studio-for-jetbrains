package dev.dshstudio.jetbrains.engine

import dev.dshstudio.jetbrains.DshScope
import dev.dshstudio.jetbrains.log.DshLogLevel
import dev.dshstudio.jetbrains.log.DshLogService
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Exchanges the token for a cookie without following redirects; the cookie name comes from
 * the response and is never persisted.
 */
object DshCookie {

    data class Value(val name: String, val value: String)

    private fun client(): HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(3))
        .build()

    fun exchange(tokenUrl: String, log: DshLogService? = null): Value {
        val request = HttpRequest.newBuilder(URI.create(tokenUrl))
            .GET()
            .timeout(Duration.ofSeconds(5))
            .build()
        val response = client().send(request, HttpResponse.BodyHandlers.ofString())
        val cookieHeader = response.headers().allValues("set-cookie").firstOrNull()
            ?: throw DshFailureException(
                "E_BAD_TOKEN",
                "failure.badToken",
                "no set-cookie on status " + response.statusCode(),
            )
        val segment = cookieHeader.substringBefore(';').trim()
        val name = segment.substringBefore('=', "")
        val value = segment.substringAfter('=', "")
        if (name.isEmpty() || value.isEmpty()) {
            throw DshFailureException("E_BAD_TOKEN", "failure.badToken", "unparsable set-cookie")
        }
        return Value(name, value)
    }

    fun isReusable(record: DshHome.Record, log: DshLogService): Boolean {
        if (!DshHome.isPidAlive(record.pid)) {
            log.append(DshLogLevel.INFO, DshScope.BOOT, "[boot] record stale: pid " + record.pid + " is gone")
            return false
        }
        if (!portConnectable(record.port)) {
            log.append(DshLogLevel.INFO, DshScope.BOOT, "[boot] record stale: port " + record.port + " is closed")
            return false
        }
        val cookie = try {
            exchange(record.tokenUrl, log)
        } catch (error: Exception) {
            log.append(DshLogLevel.WARN, DshScope.BOOT, "[boot] record unusable: cookie exchange failed")
            throw DshFailureException(
                "E_TAKEOVER",
                "failure.badToken",
                "engine " + record.pid + " is alive but the token was rejected: " + error.message,
            )
        }
        if (!servesHtml(record.port, cookie)) {
            log.append(DshLogLevel.WARN, DshScope.BOOT, "[boot] record unusable: page did not answer 2xx HTML")
            throw DshFailureException("E_TAKEOVER", "failure.badToken", "the page did not return 2xx HTML with the cookie")
        }
        return true
    }

    fun portConnectable(port: Int): Boolean {
        if (port <= 0) return false
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 1000)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun servesHtml(port: Int, cookie: Value): Boolean {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/"))
            .GET()
            .timeout(Duration.ofSeconds(3))
            .header("Cookie", cookie.name + "=" + cookie.value)
            .build()
        val response = runCatching {
            client().send(request, HttpResponse.BodyHandlers.ofString())
        }.getOrNull() ?: return false
        val contentType = response.headers().firstValue("content-type").orElse("")
        return response.statusCode() in 200..299 && contentType.contains("text/html", ignoreCase = true)
    }
}
