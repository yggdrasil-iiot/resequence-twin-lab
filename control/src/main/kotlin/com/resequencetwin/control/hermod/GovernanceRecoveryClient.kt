package com.resequencetwin.control.hermod

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/**
 * Client of hermod's H3 governance event recovery API (docs/contracts/upstream/h3-recovery-api.md, v1), spoken
 * over HTTP only. Sends `Authorization: Bearer <token>`; the token is never logged, put in an exception message or
 * returned by [toString].
 *
 * Status mapping (H3 D4, D5): `401` [Unauthorized], `403` [Forbidden], `404` [NotFound], `400` [BadRequest], `410`
 * [CursorExpired] (not returned by H3 v1; handled by restoring from the snapshot), anything else and I/O failures
 * [Unavailable].
 */
class GovernanceRecoveryClient(
    baseUrl: String,
    private val token: String,
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
    private val timeout: Duration = Duration.ofSeconds(10),
) {
    private val base = baseUrl.trimEnd('/')
    private val json = ObjectMapper()

    init { require(token.isNotBlank()) { "recovery token is blank" } }

    data class EventsPage(val stream: String, val events: List<JsonNode>, val nextPosition: Long, val hasMore: Boolean)

    data class SnapshotKey(val logicalKey: String, val event: JsonNode)

    data class Snapshot(val stream: String, val position: Long, val keys: List<SnapshotKey>)

    /** A refused or failed request. [status] is the HTTP status, null when no response arrived. */
    sealed class RecoveryApiException(val status: Int?, val code: String?, message: String) : Exception(message)
    class Unauthorized(code: String?, message: String) : RecoveryApiException(401, code, message)
    class Forbidden(code: String?, message: String) : RecoveryApiException(403, code, message)
    class NotFound(code: String?, message: String) : RecoveryApiException(404, code, message)
    class BadRequest(code: String?, message: String) : RecoveryApiException(400, code, message)
    class CursorExpired(code: String?, message: String) : RecoveryApiException(410, code, message)
    class Unavailable(status: Int?, code: String?, message: String) : RecoveryApiException(status, code, message)

    /** `GET /api/governance/events?stream&after&limit`. */
    fun events(stream: String, after: Long, limit: Int): EventsPage {
        val body = get("/api/governance/events?stream=${enc(stream)}&after=$after&limit=$limit")
        val events = body.path("events")
        if (!events.isArray || !body.path("nextPosition").isIntegralNumber) throw Unavailable(200, null, "events page has no events or nextPosition")
        return EventsPage(body.path("stream").asText(""), events.toList(), body.path("nextPosition").asLong(), body.path("hasMore").asBoolean(false))
    }

    /** `GET /api/governance/snapshot?stream`. */
    fun snapshot(stream: String): Snapshot {
        val body = get("/api/governance/snapshot?stream=${enc(stream)}")
        if (!body.path("position").isIntegralNumber || !body.path("keys").isArray) throw Unavailable(200, null, "snapshot has no position or keys")
        val keys = body.path("keys").mapNotNull { k ->
            val key = k.path("logicalKey").takeIf { it.isTextual }?.asText()?.ifEmpty { null } ?: return@mapNotNull null
            SnapshotKey(key, k.path("event"))
        }
        return Snapshot(body.path("stream").asText(""), body.path("position").asLong(), keys)
    }

    private fun get(pathAndQuery: String): JsonNode {
        val req = HttpRequest.newBuilder(URI.create(base + pathAndQuery))
            .timeout(timeout)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .GET().build()
        val res = try {
            http.send(req, HttpResponse.BodyHandlers.ofString())
        } catch (e: IOException) {
            throw Unavailable(null, null, "recovery API unreachable: ${e.javaClass.simpleName}")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw Unavailable(null, null, "recovery API call interrupted")
        }
        val body = try { json.readTree(res.body().ifEmpty { "{}" }) } catch (_: Exception) { null }
        val status = res.statusCode()
        if (status == 200) return body ?: throw Unavailable(200, null, "recovery API returned a body that is not JSON")
        val code = body?.path("error")?.takeIf { it.isTextual }?.asText()
        val msg = "recovery API $status${code?.let { " ($it)" } ?: ""}: ${body?.path("message")?.asText("") ?: ""}".trimEnd(' ', ':')
        throw when (status) {
            401 -> Unauthorized(code, msg)
            403 -> Forbidden(code, msg)
            404 -> NotFound(code, msg)
            400 -> BadRequest(code, msg)
            410 -> CursorExpired(code, msg)
            else -> Unavailable(status, code, msg)
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, StandardCharsets.UTF_8)

    override fun toString() = "GovernanceRecoveryClient($base)"
}
