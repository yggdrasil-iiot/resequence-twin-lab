package com.resequencetwin.control.hermod

import io.moquette.broker.Server
import io.moquette.broker.config.MemoryConfig
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.net.ServerSocket
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * T3-03 against an embedded MQTT broker (Moquette) in the test JVM, with the recovery API stub: the twin starts with
 * no broker, connects when one appears, resubscribes after the broker restarts, and applies no event more than once
 * across MQTT redelivery and recovery passes.
 */
class HermodReconnectTest {
    @TempDir lateinit var dir: Path
    private val closers = mutableListOf<() -> Unit>()
    @AfterEach fun close() = closers.asReversed().forEach { runCatching { it() } }

    private val port = ServerSocket(0).use { it.localPort }
    private val url = "tcp://127.0.0.1:$port"

    init {
        // Moquette's DEBUG/TRACE message logging reads the payload buffer it then forwards, so subscribers get an
        // empty payload; keep it at INFO (and with telemetry off, it makes no outbound call).
        (org.slf4j.LoggerFactory.getLogger("io.moquette") as ch.qos.logback.classic.Logger).level = ch.qos.logback.classic.Level.INFO
    }

    private fun broker(): Server = Server().also { s ->
        s.startServer(MemoryConfig(Properties().apply {
            setProperty("host", "127.0.0.1")
            setProperty("port", port.toString())
            setProperty("websocket_port", "disabled")
            setProperty("persistence_enabled", "false")
            setProperty("allow_anonymous", "true")
            setProperty("telemetry_enabled", "false")
            setProperty("data_path", dir.resolve("broker").toString())
        }))
    }

    private fun await(what: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "timed out waiting for $what" }
            Thread.sleep(50)
        }
    }

    private fun publish(vararg messages: Pair<String, ByteArray>) {
        val c = MqttClient(url, "fake-hermod-${System.nanoTime()}", MemoryPersistence())
        c.connect(MqttConnectOptions().apply { isCleanSession = true })
        messages.forEach { (t, p) -> c.publish(t, p, 1, false) }
        c.disconnect()
        c.close()
    }

    @Test fun `a twin that subscribes after hermod's NBIRTH asks for another and follows the session`() {
        val h = FakeHermod("line-1", "HermodA")
        val broker = broker()
        closers += { broker.stopServer() }
        // hermod is up first: it answers a rebirth request and has already published its NBIRTH to nobody.
        val hermod = MqttClient(url, "fake-hermod", MemoryPersistence())
        closers += { hermod.disconnect(); hermod.close() }
        val worker = Executors.newSingleThreadExecutor().also { j -> closers += { j.shutdownNow() } }
        hermod.connect(MqttConnectOptions().apply { isCleanSession = true })
        val ncmd = "spBv1.0/${h.group}/NCMD/${h.edge}"
        hermod.subscribe(ncmd, 1) { _, _ -> worker.execute { hermod.publish(h.nbirthTopic, h.nbirth(1), 0, false) } }
        hermod.publish(h.nbirthTopic, h.nbirth(1), 0, false)

        val births = AtomicInteger()
        lateinit var connection: HermodMqttConnection
        val subscriber = HermodGovernanceSubscriber(h.binding, requestRebirth = { connection.publish(ncmd, ByteArray(1)) }) { }
        connection = HermodMqttConnection(url, "resequence-twin-test", "spBv1.0/${h.group}/+/${h.edge}",
            onMessage = { t, p -> if ("/NBIRTH/" in t) births.incrementAndGet(); subscriber.onMessage(t, p) },
            onSubscribed = subscriber::onSubscribed, retryMs = 200, maxReconnectDelayMs = 500)
        closers += { connection.close() }
        connection.start()
        await("the NBIRTH the twin asked for", 5_000) { births.get() == 1 }
    }

    @Test fun `T3-03 start without a broker, connect, lose the broker, reconnect and resubscribe, applying no event twice`() {
        val h = FakeHermod("line-1", "HermodA")
        val e1 = h.add("CONFIRMED", 1, "k" to 1.0)
        val token = FakeRecoveryApi.newToken()
        val api = FakeRecoveryApi(listOf(h), mapOf(token to setOf(h.streamId))).also { a -> closers += { a.close() } }
        val repo = ReconciliationRepository.open(dir.resolve("state.db")).also { r -> closers += { r.close() } }
        repo.register(h.binding)
        val jobs = Executors.newSingleThreadExecutor().also { j -> closers += { j.shutdownNow() } }
        val coordinator = GovernanceRecoveryCoordinator(h.binding, repo, GovernanceRecoveryClient(api.url, token), jobs)
        val subscriber = HermodGovernanceSubscriber(h.binding, requestRecovery = { coordinator.request(it) },
            onEvent = LiveEventSink(repo, h.scope) { coordinator.request(it) })
        val ndataReceived = AtomicInteger()
        val connection = HermodMqttConnection(url, "resequence-twin-test", "spBv1.0/${h.group}/+/${h.edge}",
            onMessage = { t, p -> if ("/NDATA/" in t) ndataReceived.incrementAndGet(); subscriber.onMessage(t, p) },
            onConnected = { reconnect -> coordinator.request(if (reconnect) RecoveryReason.RECONNECT else RecoveryReason.CONNECTED) },
            retryMs = 200, maxReconnectDelayMs = 500)
        closers += { connection.close() }
        coordinator.request(RecoveryReason.STARTUP)
        connection.start()

        // No broker yet: the first connect is retried.
        await("connect retries") { connection.connectAttempts.get() >= 3 }
        assertFalse(connection.isConnected)
        assertEquals(0L, connection.subscriptions.get())

        var broker = broker()
        closers += { broker.stopServer() }
        await("first subscription") { connection.subscriptions.get() == 1L }
        assertTrue(RecoveryReason.CONNECTED in coordinator.reasons)
        await("first recovery") { repo.recoveryStatus(h.scope)?.recovering == false }
        assertTrue(repo.applied(h.scope, e1.eventId), "e1 recovered from the API")

        publish(h.nbirthTopic to h.nbirth(1), h.ndataTopic to h.ndata(e1, 1))       // e1 again by MQTT
        await("e1 by MQTT") { ndataReceived.get() == 1 }

        broker.stopServer()
        await("connection lost") { !connection.isConnected }
        broker = broker()
        await("resubscribed") { connection.subscriptions.get() == 2L }
        assertTrue(RecoveryReason.RECONNECT in coordinator.reasons)
        await("recovery after reconnect") { repo.recoveryStatus(h.scope)?.recovering == false }

        // An event that exists only after the reconnect arrives by MQTT on the new subscription.
        val e2 = h.add("CONFIRMED", 2, "k" to 2.0)
        publish(h.nbirthTopic to h.nbirth(2), h.ndataTopic to h.ndata(e1, 1), h.ndataTopic to h.ndata(e2, 2))
        await("e2 by MQTT") { repo.applied(h.scope, e2.eventId) }
        await("both NDATA received") { ndataReceived.get() == 3 }
        coordinator.request(RecoveryReason.PERIODIC)
        await("final pass") { coordinator.passes.get() >= 3 && repo.recoveryStatus(h.scope)?.recovering == false }
        Thread.sleep(200)

        val counts = repo.streamCounts(h.scope)
        assertEquals(2L, counts.eventsApplied, "each event applied once")
        assertEquals(2, repo.counts(ScopedKey(h.scope, "k")).applied)
        assertEquals(ndataReceived.get() + (api.served[h.streamId]?.get() ?: 0) - 2L, counts.eventsDuplicate,
            "every extra delivery counted once, none applied")
        assertEquals(h.expected(), repo.keys(h.scope).mapValues { FakeHermod.Projection.of(it.value) })
        assertEquals(2L, repo.cursor(h.scope))
    }
}
