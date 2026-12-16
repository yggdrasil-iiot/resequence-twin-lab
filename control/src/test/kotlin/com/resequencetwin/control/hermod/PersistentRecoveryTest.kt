package com.resequencetwin.control.hermod

import com.resequencetwin.control.drift.DriftMonitor
import com.resequencetwin.control.drift.ObservedConfig
import com.resequencetwin.control.drift.ObservedKpi
import com.resequencetwin.control.drift.RECONCILE_SETPOINT
import com.resequencetwin.control.drift.ReconciliationProposal
import com.resequencetwin.control.drift.SetpointCheck
import com.resequencetwin.control.drift.SetpointDriftDetector
import com.resequencetwin.control.drift.SetpointDriftFinding
import com.resequencetwin.control.drift.SetpointNodeCheck
import com.resequencetwin.control.drift.SetpointNodeState
import com.resequencetwin.control.drift.SetpointProvenance
import com.resequencetwin.control.drift.SetpointStatus
import com.resequencetwin.control.drift.SimulatedConfigSource
import com.resequencetwin.control.drift.SimulatedTelemetrySource
import com.resequencetwin.control.pbs.Lane
import com.resequencetwin.control.stream.LivePbsProcessor
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** T3 acceptance tests: persistent state, the recovery cursor and recovery from hermod's H3 API (an embedded stub). */
class PersistentRecoveryTest {
    @TempDir lateinit var dir: Path
    private val closers = mutableListOf<AutoCloseable>()
    @AfterEach fun close() = closers.asReversed().forEach { runCatching { it.close() } }

    private fun <T : AutoCloseable> T.closing(): T = also { closers += it }
    private fun db() = dir.resolve("reconciliation.db")

    private class SimulatedStop(at: String) : RuntimeException("simulated stop at $at")

    /** Repository + recovery wiring for one stream, the way HermodSubscribeConfig wires it, with a manual executor. */
    private inner class Twin(val h: FakeHermod, val repo: ReconciliationRepository, api: FakeRecoveryApi, token: String) {
        val executor = ManualExecutor()
        var rebirths = 0
        val coordinator = GovernanceRecoveryCoordinator(h.binding, repo, GovernanceRecoveryClient(api.url, token), executor, pageSize = 100)
        val subscriber = HermodGovernanceSubscriber(h.binding, requestRebirth = { rebirths++ },
            requestRecovery = { coordinator.request(it) }, onEvent = LiveEventSink(repo, h.scope) { coordinator.request(it) })
        var mqttDeliveries = 0
        fun mqtt(e: FakeHermod.SourceEvent, seq: Long) { mqttDeliveries++; subscriber.onMessage(h.ndataTopic, h.ndata(e, seq)) }
        fun state() = repo.keys(h.scope).mapValues { FakeHermod.Projection.of(it.value) }
    }

    // ---------------------------------------------------------------------------------------------- T3-01

    @ParameterizedTest
    @ValueSource(strings = ["apply:after-key:1", "apply:before-commit", "apply:after-commit"])
    fun `T3-01 a stop inside one two-key event leaves none or all of it, never a cursor ahead, and replay converges`(stopAt: String) {
        val h = FakeHermod("line-1", "HermodA")
        val e = h.add("CONFIRMED", 1, "recipe.rpmSetpoint" to 1450.0, "recipe.tempSetpoint" to 62.5)
        val token = FakeRecoveryApi.newToken()
        val api = FakeRecoveryApi(listOf(h), mapOf(token to setOf(h.streamId))).closing()

        var armed = true
        val first = ReconciliationRepository.open(db()) { if (armed && it == stopAt) { armed = false; throw SimulatedStop(it) } }
        first.register(h.binding)
        val stored = runCatching { first.apply(h.scope, GovernanceEventMessage.fromJson(h.json(e), EventSource.MQTT)!!) }
        assertTrue(stored.exceptionOrNull() is SimulatedStop, "the hook stopped the apply at $stopAt")
        first.close()                                                         // the process is gone

        val repo = ReconciliationRepository.open(db()).closing()                // restart over the same file
        repo.register(h.binding)
        val keys = repo.keys(h.scope)
        val committed = stopAt == "apply:after-commit"
        assertEquals(if (committed) 2 else 0, keys.size, "no partial application")
        assertEquals(if (committed) 1L else 0L, repo.cursor(h.scope), "cursor never ahead of the applied state")
        assertEquals(committed, repo.applied(h.scope, e.eventId))

        val twin = Twin(h, repo, api, token)
        assertTrue(twin.coordinator.recoverNow())
        assertEquals(h.expected(), twin.state(), "after replay both keys equal the source")
        assertEquals(1L, repo.cursor(h.scope))
        assertEquals(1L, repo.streamCounts(h.scope).eventsApplied, "the event is applied once")
        assertEquals(0L, repo.streamCounts(h.scope).eventsDuplicate, "a committed event is behind the cursor and not read again")
        keys.keys.forEach { assertEquals(1, repo.counts(ScopedKey(h.scope, it)).applied) }
    }

    @Test fun `T3-01 a stop between the first and second key of the live MQTT path also leaves nothing`() {
        val h = FakeHermod("line-1", "HermodA")
        val e = h.add("CONFIRMED", 1, "a" to 1.0, "b" to 2.0)
        var armed = true
        val first = ReconciliationRepository.open(db()) { if (armed && it == "apply:after-key:1") { armed = false; throw SimulatedStop(it) } }
        first.register(h.binding)
        val failed = mutableListOf<RecoveryReason>()
        val sub = HermodGovernanceSubscriber(h.binding, onEvent = LiveEventSink(first, h.scope) { failed += it })
        sub.onMessage(h.nbirthTopic, h.nbirth(0))
        sub.onMessage(h.ndataTopic, h.ndata(e, 1))
        assertEquals(listOf(RecoveryReason.APPLY_FAILED), failed)
        assertTrue(first.keys(h.scope).isEmpty())
        first.close()
        val repo = ReconciliationRepository.open(db()).closing().also { it.register(h.binding) }
        assertTrue(repo.keys(h.scope).isEmpty())
        assertEquals(0L, repo.cursor(h.scope))
    }

    // ---------------------------------------------------------------------------------------------- T3-02

    @Test fun `T3-02 NDEATH then 257 NDATA then NBIRTH overflows the hold, asks for rebirth and recovery, and ends with nothing missing`() {
        val h = FakeHermod("line-1", "HermodA")
        val events = (1..257).map { h.add("CONFIRMED", it.toLong(), "k$it" to it.toDouble()) }
        val token = FakeRecoveryApi.newToken()
        val api = FakeRecoveryApi(listOf(h), mapOf(token to setOf(h.streamId))).closing()
        val repo = ReconciliationRepository.open(db()).closing().also { it.register(h.binding) }
        val twin = Twin(h, repo, api, token)

        twin.subscriber.onMessage(h.nbirthTopic, h.nbirth(1))
        twin.subscriber.onMessage(h.ndeathTopic, h.ndeath(1))
        events.forEach { twin.mqtt(it, it.position % 256) }
        twin.subscriber.onMessage(h.nbirthTopic, h.nbirth(2))

        assertEquals(1L, twin.subscriber.heldOverflows, "hold limit overflow detected")
        assertTrue(twin.rebirths >= 1, "rebirth requested")
        assertTrue(RecoveryReason.HOLD_OVERFLOW in twin.coordinator.reasons, "recovery requested")
        assertEquals(0, api.requests.get(), "no HTTP on the MQTT callback")
        assertEquals(setOf("k1"), h.expected().keys - twin.state().keys, "the dropped event is the only one missing")
        assertTrue(repo.recoveryStatus(h.scope)!!.recovering)
        assertEquals(0L, repo.cursor(h.scope), "positions 2..257 do not move the cursor past the gap at 1")

        twin.executor.runAll()
        assertEquals(h.expected(), twin.state(), "zero missing after comparing with the source")
        assertEquals(257L, repo.cursor(h.scope))
        assertEquals(257L, repo.streamCounts(h.scope).eventsApplied)
        assertFalse(repo.recoveryStatus(h.scope)!!.recovering)
    }

    // ---------------------------------------------------------------------------------------------- T3-04

    private val key = "recipe.rpmSetpoint"

    private fun twoEquipment(): Triple<FakeHermod, FakeHermod, Pair<String, String>> {
        val a = FakeHermod("line-1", "HermodA", equipmentRef = "EQ-1")
        val b = FakeHermod("line-2", "HermodB", equipmentRef = "EQ-2")
        a.add("RECONCILING", 1, key to 1500.0); a.add("CONFIRMED", 1, key to 1500.0)
        a.add("RECONCILING", 2, key to 1510.0); a.add("CONFIRMED", 2, key to 1510.0)
        b.add("RECONCILING", 1, key to 900.0); b.add("RECON_FAILED", 1, key to 900.0)
        b.add("RECONCILING", 2, key to 950.0); b.add("RECON_FAILED", 2, key to 950.0)
        return Triple(a, b, FakeRecoveryApi.newToken() to FakeRecoveryApi.newToken())
    }

    @Test fun `T3-04 two equipment with the same logicalKey, REST and MQTT interleaved, never mix and apply each event once`() {
        val (a, b, tokens) = twoEquipment()
        val api = FakeRecoveryApi(listOf(a, b), mapOf(tokens.first to setOf(a.streamId), tokens.second to setOf(b.streamId))).closing()
        val repo = ReconciliationRepository.open(db()).closing().also { it.register(a.binding); it.register(b.binding) }
        val ta = Twin(a, repo, api, tokens.first)
        val tb = Twin(b, repo, api, tokens.second)
        ta.subscriber.onMessage(a.nbirthTopic, a.nbirth(0))
        tb.subscriber.onMessage(b.nbirthTopic, b.nbirth(0))

        ta.mqtt(a.ledger[0], 1)
        tb.mqtt(b.ledger[1], 1)                         // B1 missed: a gap at 1
        tb.executor.runAll()                            // REST B: B1 applied, B2 already seen
        ta.mqtt(a.ledger[2], 2)                         // A2 missed
        ta.subscriber.onMessage(a.ndataTopic, b.ndata(b.ledger[2], 3))   // B's event on A's topic
        ta.executor.runAll()                            // REST A: A2, A4 applied; A3 seen
        ta.mqtt(a.ledger[3], 4)                         // A4 again by MQTT
        tb.mqtt(b.ledger[2], 2); tb.mqtt(b.ledger[3], 3)
        tb.mqtt(b.ledger[3], 4)                         // redelivery
        ta.executor.runAll(); tb.executor.runAll()

        assertEquals(1L, ta.subscriber.quarantined, "B's event on A's topic is quarantined")
        for (t in listOf(ta, tb)) {
            val c = repo.streamCounts(t.h.scope)
            assertEquals(t.h.expected(), t.state(), "final state of ${t.h.streamId} equals its source")
            assertEquals(4L, c.eventsApplied, "each event of ${t.h.streamId} applied once")
            val delivered = t.mqttDeliveries + api.served.getValue(t.h.streamId).get()
            assertEquals(delivered - 4L, c.eventsDuplicate, "each extra delivery of ${t.h.streamId} counted once")
            assertEquals(4L, repo.cursor(t.h.scope))
            t.h.ledger.forEach { assertTrue(repo.applied(t.h.scope, it.eventId)) }
        }
        assertEquals(1510.0, repo.get(ScopedKey(a.scope, key))!!.value)
        assertEquals(950.0, repo.get(ScopedKey(b.scope, key))!!.value)
        assertTrue(b.ledger.none { repo.applied(a.scope, it.eventId) }, "no B event recorded under A")
        assertTrue(a.ledger.none { repo.applied(b.scope, it.eventId) }, "no A event recorded under B")

        // DriftMonitor looks up by the four identifiers plus the key.
        assertEquals(ReconciliationState.CLEARED, finding(monitor(repo, a.binding)).reconciliation!!.state)
        assertEquals(ReconciliationState.RECONCILING_FAILED, finding(monitor(repo, b.binding)).reconciliation!!.state)
    }

    @ParameterizedTest
    @ValueSource(longs = [1, 2, 3, 4, 5, 6, 7, 8])
    fun `T3-04 random interleavings of MQTT, redeliveries, cross-stream messages and REST passes converge`(seed: Long) {
        val rnd = Random(seed)
        val (a, b, tokens) = twoEquipment()
        val api = FakeRecoveryApi(listOf(a, b), mapOf(tokens.first to setOf(a.streamId), tokens.second to setOf(b.streamId))).closing()
        val repo = ReconciliationRepository.open(db()).closing().also { it.register(a.binding); it.register(b.binding) }
        val twins = listOf(Twin(a, repo, api, tokens.first), Twin(b, repo, api, tokens.second))
        twins.forEach { it.subscriber.onMessage(it.h.nbirthTopic, it.h.nbirth(0)) }
        val ops = mutableListOf<() -> Unit>()
        for ((i, t) in twins.withIndex()) {
            val other = twins[1 - i]
            var seq = 0L
            for (e in t.h.ledger) {
                if (rnd.nextDouble() < 0.7) ops += { t.mqtt(e, ++seq % 256) }
                if (rnd.nextDouble() < 0.3) ops += { t.mqtt(e, ++seq % 256) }
                if (rnd.nextDouble() < 0.2) ops += { t.subscriber.onMessage(t.h.ndataTopic, other.h.ndata(other.h.ledger.random(rnd), 0)) }
            }
            repeat(2) { ops += { t.executor.runAll() } }
        }
        ops.shuffle(rnd)
        ops.forEach { it() }
        twins.forEach { it.coordinator.request(RecoveryReason.PERIODIC); it.executor.runAll() }

        for (t in twins) {
            val c = repo.streamCounts(t.h.scope)
            assertEquals(t.h.expected(), t.state())
            assertEquals(4L, c.eventsApplied)
            assertEquals(t.mqttDeliveries + api.served[t.h.streamId]!!.get() - 4L, c.eventsDuplicate)
            assertEquals(4L, repo.cursor(t.h.scope))
            assertFalse(repo.recoveryStatus(t.h.scope)!!.recovering)
        }
        assertNotEquals(repo.get(ScopedKey(a.scope, key))!!.value, repo.get(ScopedKey(b.scope, key))!!.value)
    }

    // ---------------------------------------------------------------------------------------------- T3-05

    @Test fun `T3-05 an expired cursor (410) restores from the snapshot and continues from its position`() {
        val h = FakeHermod("line-1", "HermodA")
        h.add("RECONCILING", 1, "a" to 1.0, "b" to 2.0); h.add("CONFIRMED", 1, "a" to 1.0, "b" to 2.0)
        h.add("RECONCILING", 2, "a" to 3.0); h.add("RECON_FAILED", 2, "a" to 3.0)
        h.add("RECONCILING", 3, "b" to 4.0); h.add("CONFIRMED", 3, "b" to 4.0)
        val token = FakeRecoveryApi.newToken()
        val api = FakeRecoveryApi(listOf(h), mapOf(token to setOf(h.streamId))).closing()
        api.oldestKept = 4
        val repo = ReconciliationRepository.open(db()).closing().also { it.register(h.binding) }
        val twin = Twin(h, repo, api, token)

        assertTrue(twin.coordinator.recoverNow())
        assertEquals(h.expected(), twin.state())
        assertEquals(6L, repo.cursor(h.scope))
        assertEquals(1L, repo.streamCounts(h.scope).snapshotsRestored)
        assertFalse(repo.recoveryStatus(h.scope)!!.recovering)

        // A later event continues from the snapshot's position, by the events endpoint.
        h.add("RECONCILING", 4, "a" to 5.0)
        assertTrue(twin.coordinator.recoverNow())
        assertEquals(h.expected(), twin.state())
        assertEquals(7L, repo.cursor(h.scope))
        assertEquals(1L, repo.streamCounts(h.scope).snapshotsRestored)
    }

    @Test fun `T3-05 while the recovery API is down, recovery is incomplete and reconciliation is held on the last committed state`() {
        val h = FakeHermod("line-1", "HermodA", equipmentRef = "EQ-1")
        val e1 = h.add("CONFIRMED", 1, key to 1500.0)
        val e2 = h.add("RECON_FAILED", 2, key to 1500.0)
        val token = FakeRecoveryApi.newToken()
        val api = FakeRecoveryApi(listOf(h), mapOf(token to setOf(h.streamId))).closing()
        val repo = ReconciliationRepository.open(db()).closing().also { it.register(h.binding) }
        val twin = Twin(h, repo, api, token)
        val m = monitor(repo, h.binding)

        twin.subscriber.onMessage(h.nbirthTopic, h.nbirth(0))
        twin.mqtt(e1, 1)
        api.down = true
        assertFalse(twin.coordinator.recoverNow())
        val status = repo.recoveryStatus(h.scope)!!
        assertTrue(status.recovering)
        assertTrue(status.lastError!!.contains("503"))
        m.tick()
        val f = finding(m)
        assertEquals(e1.eventId, f.reconciliation!!.eventId, "the last committed state is shown")
        assertTrue(f.reconciliationRecovering)
        assertNull(f.proposal, "reconciliation is held")
        assertFalse(m.currentReport().setpointStatus!!.nodes.single().eligibleForReconciliation)
        assertTrue(m.currentReport().governanceRecovery!!.recovering)
        assertTrue(m.currentReport().reconciliationProposals.none { it.action == RECONCILE_SETPOINT })

        api.down = false
        assertTrue(twin.coordinator.recoverNow())
        m.tick()
        assertEquals(e2.eventId, finding(m).reconciliation!!.eventId)
        assertFalse(finding(m).reconciliationRecovering)
        assertNotNull(finding(m).proposal)
        assertFalse(m.currentReport().governanceRecovery!!.recovering)
    }

    // ---------------------------------------------------------------------------------------------- supporting rules

    @Test fun `requests coalesce into one queued pass per stream and never call HTTP on the caller`() {
        val h = FakeHermod("line-1", "HermodA")
        h.add("CONFIRMED", 1, "a" to 1.0)
        val token = FakeRecoveryApi.newToken()
        val api = FakeRecoveryApi(listOf(h), mapOf(token to setOf(h.streamId))).closing()
        val repo = ReconciliationRepository.open(db()).closing().also { it.register(h.binding) }
        val twin = Twin(h, repo, api, token)
        repeat(5) { twin.coordinator.request(RecoveryReason.SEQ_GAP) }
        twin.coordinator.request(RecoveryReason.RECONNECT)
        assertEquals(1, twin.executor.size)
        assertEquals(5L, twin.coordinator.coalesced.get())
        assertEquals(0, api.requests.get())
        twin.executor.runAll()
        assertEquals(1L, twin.coordinator.passes.get())
        assertEquals(h.expected(), twin.state())
    }

    @Test fun `a stream is bound to one scope and a scope to one stream, across restarts`() {
        val h = FakeHermod("line-1", "HermodA")
        ReconciliationRepository.open(db()).use { it.register(h.binding) }
        ReconciliationRepository.open(db()).closing().let { repo ->
            repo.register(h.binding)                                                  // same binding again: fine
            assertFailsWith<IllegalStateException> { repo.register(StreamBinding("line-9", h.scope)) }
            assertFailsWith<IllegalStateException> { repo.register(StreamBinding("line-1", h.scope.copy(equipmentRef = "EQ-other"))) }
        }
    }

    @Test fun `an event naming another stream, or none, is quarantined by a stream binding`() {
        val h = FakeHermod("line-1", "HermodA")
        val e = h.add("CONFIRMED", 1, "a" to 1.0)
        val seen = mutableListOf<GovernanceEventMessage>()
        val sub = HermodGovernanceSubscriber(h.binding) { seen += it }
        sub.onMessage(h.nbirthTopic, h.nbirth(0))
        sub.onMessage(h.ndataTopic, h.ndata(e, 1, stream = "line-2"))
        sub.onMessage(h.ndataTopic, h.ndata(e, 2, stream = null))
        sub.onMessage("spBv1.0/HermodB/NDATA/Governance", h.ndata(e, 3))
        assertTrue(seen.isEmpty())
        assertEquals(3L, sub.quarantined)
        sub.onMessage(h.ndataTopic, h.ndata(e, 4))
        assertEquals(1, seen.size)
    }

    @Test fun `a later MQTT position does not move the cursor past a gap, and filling the gap moves it over both`() {
        val h = FakeHermod("line-1", "HermodA")
        val (e1, e2, e3) = listOf(h.add("CONFIRMED", 1, "a" to 1.0), h.add("CONFIRMED", 2, "b" to 1.0), h.add("CONFIRMED", 3, "c" to 1.0))
        val repo = ReconciliationRepository.open(db()).closing().also { it.register(h.binding) }
        fun mqtt(e: FakeHermod.SourceEvent) = repo.apply(h.scope, GovernanceEventMessage.fromJson(h.json(e), EventSource.MQTT)!!)
        assertEquals(1L, mqtt(e1).cursor)
        val r = mqtt(e3)
        assertEquals(1L, r.cursor)
        assertTrue(r.gapAhead)
        assertEquals(3L, mqtt(e2).cursor)
        assertNull(repo.recoveryStatus(h.scope), "no coordinator: not recovered from the API")
    }

    // ---- DriftMonitor wiring ----

    private val lanes = listOf(Lane("L1", 10), Lane("L2", 10), Lane("L3", 10))

    private val detector = object : SetpointDriftDetector {
        private val finding = SetpointDriftFinding(key = key, nodeId = "ns=2;s=Recipe/Rpm", desired = 1500.0,
            observed = 1200.0, breached = true, proposal = ReconciliationProposal(RECONCILE_SETPOINT, "drift"))
        override fun detect() = listOf(finding)
        override fun check() = SetpointCheck(
            SetpointStatus(SetpointProvenance.VERIFIED, listOf(SetpointNodeCheck(key, "ns=2;s=Recipe/Rpm",
                SetpointNodeState.DRIFTED, 1200.0, eligibleForReconciliation = true))),
            listOf(finding))
    }

    private fun monitor(reader: ReconciliationReader, binding: StreamBinding) = DriftMonitor(
        LivePbsProcessor(lanes),
        SimulatedConfigSource(ObservedConfig(lanes = mapOf("L1" to 10, "L2" to 10, "L3" to 10), blocked = emptySet())),
        SimulatedTelemetrySource(ObservedKpi(0, 0, 0)), detector,
        reconciliationStore = reader, governanceBinding = binding, enabled = true, ewmaAlpha = 0.5, residualThreshold = 1.0,
    ).also { it.tick() }

    private fun finding(m: DriftMonitor) = m.currentReport().setpointFindings.single { it.key == key }
}
