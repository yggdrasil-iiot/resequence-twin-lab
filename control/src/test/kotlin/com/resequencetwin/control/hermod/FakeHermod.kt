package com.resequencetwin.control.hermod

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.eclipse.tahu.message.SparkplugBPayloadEncoder
import org.eclipse.tahu.message.model.Metric.MetricBuilder
import org.eclipse.tahu.message.model.MetricDataType
import org.eclipse.tahu.message.model.SparkplugBPayload.SparkplugBPayloadBuilder
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/**
 * A stand-in for one hermod stream, written from the R01 and H3 contract copies (the twin shares no code with
 * hermod): a gapless event ledger, the Sparkplug payloads hermod would send for it, and the per-key state the
 * twin should end with.
 */
class FakeHermod(
    val streamId: String,
    val group: String,
    val edge: String = "Governance",
    val equipmentRef: String = "EQ-$streamId",
) {
    data class SourceEvent(
        val eventId: String, val position: Long, val type: String, val runId: String, val atMillis: Long,
        val runGeneration: Long, val executionInstanceId: String, val nodes: List<Pair<String, Double>>,
    )

    val ledger = CopyOnWriteArrayList<SourceEvent>()
    val binding = StreamBinding(streamId, StreamScope("hermod", group, edge, equipmentRef))
    val scope get() = binding.scope

    fun add(type: String, generation: Long, vararg nodes: Pair<String, Double>, runId: String = "wf-$streamId"): SourceEvent {
        val p = ledger.size + 1L
        val e = SourceEvent(UUID.randomUUID().toString(), p, type, runId, 1_000L * p, generation,
            "$streamId-exec-$generation", nodes.toList())
        ledger += e
        return e
    }

    fun json(e: SourceEvent, mapper: ObjectMapper = ObjectMapper()): ObjectNode = mapper.createObjectNode().apply {
        put("type", e.type); put("runId", e.runId); put("workflow", "recipe-reconcile:1"); put("engine", "fake")
        put("status", if (e.type == "RECONCILING") "PARKED" else "COMPLETED"); put("compOutcome", "NONE")
        put("atMillis", e.atMillis)
        putArray("nodes").also { arr ->
            e.nodes.forEach { (k, v) -> arr.addObject().put("logicalKey", k).put("value", v).put("outcome", "WRITTEN").putNull("opcuaNode") }
        }
        putNull("defRef"); put("schemaVersion", 2); put("stream", streamId); put("eventId", e.eventId)
        put("executionInstanceId", e.executionInstanceId); put("runGeneration", e.runGeneration)
        put("eventSequence", if (e.type == "RECONCILING") 1 else 2); put("position", e.position)
    }

    val ndataTopic get() = "spBv1.0/$group/NDATA/$edge"
    val nbirthTopic get() = "spBv1.0/$group/NBIRTH/$edge"
    val ndeathTopic get() = "spBv1.0/$group/NDEATH/$edge"

    /** NDATA as R01 D7 describes it; [stream] can be overridden to forge a mismatching event. */
    fun ndata(e: SourceEvent, seq: Long, stream: String? = streamId): ByteArray {
        val b = SparkplugBPayloadBuilder().setTimestamp(Date()).setSeq(seq)
            .addMetric(MetricBuilder("Governance/LastEventType", MetricDataType.String, e.type).createMetric())
            .addMetric(MetricBuilder("Governance/LastRunId", MetricDataType.String, e.runId).createMetric())
            .addMetric(MetricBuilder("Governance/LastEventTimestamp", MetricDataType.Int64, e.atMillis).createMetric())
            .addMetric(MetricBuilder("Governance/Stream", MetricDataType.String, stream).createMetric())
            .addMetric(MetricBuilder("Governance/EventId", MetricDataType.String, e.eventId).createMetric())
            .addMetric(MetricBuilder("Governance/ExecutionInstanceId", MetricDataType.String, e.executionInstanceId).createMetric())
            .addMetric(MetricBuilder("Governance/RunGeneration", MetricDataType.Int64, e.runGeneration).createMetric())
            .addMetric(MetricBuilder("Governance/EventSequence", MetricDataType.Int32, if (e.type == "RECONCILING") 1 else 2).createMetric())
            .addMetric(MetricBuilder("Governance/Position", MetricDataType.Int64, e.position).createMetric())
            .addMetric(MetricBuilder("Governance/SchemaVersion", MetricDataType.Int32, 2).createMetric())
        e.nodes.forEach { (k, v) -> b.addMetric(MetricBuilder("Setpoint/$k", MetricDataType.Double, v).createMetric()) }
        return SparkplugBPayloadEncoder().getBytes(b.createPayload(), false)
    }

    fun nbirth(bdSeq: Long): ByteArray = SparkplugBPayloadEncoder().getBytes(
        SparkplugBPayloadBuilder().setTimestamp(Date()).setSeq(0L)
            .addMetric(MetricBuilder("bdSeq", MetricDataType.Int64, bdSeq).createMetric()).createPayload(), false)

    fun ndeath(bdSeq: Long): ByteArray = SparkplugBPayloadEncoder().getBytes(
        SparkplugBPayloadBuilder().setTimestamp(Date())
            .addMetric(MetricBuilder("bdSeq", MetricDataType.Int64, bdSeq).createMetric()).createPayload(), false)

    /** The state every key should end in: the whole ledger through the T2 rule, in position order. */
    fun expected(): Map<String, Projection> {
        val store = ReconciliationStore()
        val mapper = ObjectMapper()
        ledger.forEach { store.putEvent(GovernanceEventMessage.fromJson(json(it, mapper), EventSource.RECOVERY_API)!!) }
        return ledger.flatMap { e -> e.nodes.map { it.first } }.toSet().associateWith { Projection.of(store.get(it)!!) }
    }

    /** The fields compared with the source (a conflict's evidence order depends on arrival order, so it is left out). */
    data class Projection(val state: ReconciliationState, val runId: String, val eventId: String?, val runGeneration: Long?,
                          val executionInstanceId: String?, val value: Double?) {
        companion object {
            fun of(a: ReconciliationAnnotation) = Projection(a.state, a.runId, a.eventId, a.runGeneration, a.executionInstanceId, a.value)
        }
    }
}

/**
 * The H3 recovery API v1 for a set of [FakeHermod] streams, on an embedded JDK HTTP server, following
 * docs/contracts/upstream/h3-recovery-api.md: bearer tokens stored as SHA-256, `401`/`403`/`404`/`400`, paging with
 * `nextPosition` and `hasMore`, and the snapshot. [down] answers `503`; [oldestKept] makes older cursors `410`, which
 * v1 never returns (D5) but the twin must handle.
 */
class FakeRecoveryApi(private val streams: List<FakeHermod>, tokens: Map<String, Set<String>>) : AutoCloseable {
    private val mapper = ObjectMapper()
    private val byHash = tokens.mapKeys { sha256(it.key) }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    @Volatile var down = false
    @Volatile var oldestKept = 1L
    val requests = AtomicInteger()
    /** Events served per stream (every event in every page); with MQTT deliveries this gives the duplicates expected. */
    val served = ConcurrentHashMap<String, AtomicInteger>()
    /** Every Authorization header value received, to check what the client sent. */
    val authorizations = CopyOnWriteArrayList<String?>()

    val url: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/api/governance/events") { ex -> handle(ex) { stream, q -> events(stream, q) } }
        server.createContext("/api/governance/snapshot") { ex -> handle(ex) { stream, _ -> snapshot(stream) } }
        server.executor = Executor { it.run() }
        server.start()
    }

    private fun handle(ex: HttpExchange, ok: (FakeHermod, Map<String, String>) -> Pair<Int, Any>) {
        requests.incrementAndGet()
        val auth = ex.requestHeaders.getFirst("Authorization")
        authorizations += auth
        val q = (ex.requestURI.rawQuery ?: "").split("&").filter { it.contains("=") }
            .associate { it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), StandardCharsets.UTF_8) }
        val (status, body) = when {
            down -> 503 to err("unavailable", "down")
            auth == null || !auth.startsWith("Bearer ") || byHash[sha256(auth.removePrefix("Bearer "))] == null -> {
                ex.responseHeaders.add("WWW-Authenticate", "Bearer")
                401 to err("unauthorized", "a valid bearer token is required")
            }
            else -> {
                val allowed = byHash.getValue(sha256(auth.removePrefix("Bearer ")))
                val stream = q["stream"]
                val bad = badParams(q)
                when {
                    bad != null -> 400 to err("bad-request", bad)
                    stream.isNullOrBlank() -> 400 to err("bad-request", "stream is required")
                    stream !in allowed -> 403 to err("forbidden", "this token may not read the requested stream")
                    else -> streams.firstOrNull { it.streamId == stream }?.let { ok(it, q) }
                        ?: (404 to err("unknown-stream", "the requested stream is not served here"))
                }
            }
        }
        val bytes = mapper.writeValueAsBytes(body)
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun badParams(q: Map<String, String>): String? {
        val after = q["after"]?.let { it.toLongOrNull() ?: return "after is not an integer" } ?: 0L
        if (after < 0) return "after is below 0"
        val limit = q["limit"]?.let { it.toIntOrNull() ?: return "limit is not an integer" } ?: 100
        if (limit !in 1..500) return "limit is outside 1..500"
        return null
    }

    private fun events(h: FakeHermod, q: Map<String, String>): Pair<Int, Any> {
        val after = q["after"]?.toLong() ?: 0L
        val limit = q["limit"]?.toInt() ?: 100
        if (after < oldestKept - 1) return 410 to err("gone", "cursor older than the oldest kept position; see /api/governance/snapshot")
        val rest = h.ledger.filter { it.position > after }
        val page = rest.take(limit)
        served.computeIfAbsent(h.streamId) { AtomicInteger() }.addAndGet(page.size)
        return 200 to linkedMapOf(
            "stream" to h.streamId,
            "events" to page.map { h.json(it, mapper) },
            "nextPosition" to (page.lastOrNull()?.position ?: after),
            "hasMore" to (rest.size > limit),
        )
    }

    private fun snapshot(h: FakeHermod): Pair<Int, Any> {
        val latest = sortedMapOf<String, Any>()
        for (e in h.ledger.filter { it.type != "RECONCILING" }) {
            val event = h.json(e, mapper)
            for (n in event.path("nodes")) latest[n.path("logicalKey").asText()] =
                linkedMapOf("logicalKey" to n.path("logicalKey").asText(), "node" to n, "event" to event)
        }
        return 200 to linkedMapOf("stream" to h.streamId, "position" to (h.ledger.lastOrNull()?.position ?: 0L), "keys" to latest.values.toList())
    }

    private fun err(code: String, message: String) = linkedMapOf("error" to code, "message" to message)

    override fun close() = server.stop(0)

    companion object {
        fun sha256(s: String): String =
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

        /** A fresh random token for one test; never a fixed value in the repository. */
        fun newToken(): String = UUID.randomUUID().toString() + UUID.randomUUID().toString()
    }
}

/** Runs queued work only when the test says so: shows that a callback queued recovery without running HTTP. */
class ManualExecutor : Executor {
    private val queue = ArrayDeque<Runnable>()
    @Synchronized override fun execute(command: Runnable) { queue.addLast(command) }
    val size: Int @Synchronized get() = queue.size
    fun runAll() {
        while (true) {
            val next = synchronized(this) { queue.removeFirstOrNull() } ?: return
            next.run()
        }
    }
}
