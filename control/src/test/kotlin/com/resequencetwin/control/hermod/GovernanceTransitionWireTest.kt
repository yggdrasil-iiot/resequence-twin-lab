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
import org.eclipse.tahu.message.SparkplugBPayloadEncoder
import org.eclipse.tahu.message.model.Metric.MetricBuilder
import org.eclipse.tahu.message.model.MetricDataType
import org.eclipse.tahu.message.model.SparkplugBPayload.SparkplugBPayloadBuilder
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The T2 rules through serialized Sparkplug messages, with the R01 contract's metric names written out (the twin
 * does not share hermod's codec), and the hold as `GET /api/drift` reports it.
 */
class GovernanceTransitionWireTest {
    private val edge = "Governance"
    private val binding = StreamBinding(null, StreamScope.DEFAULT.copy(edge = edge))
    private val ndata = "spBv1.0/Hermod/NDATA/$edge"
    private val key = "recipe.rpmSetpoint"

    private fun nbirth(): ByteArray = SparkplugBPayloadEncoder().getBytes(
        SparkplugBPayloadBuilder().setTimestamp(Date()).setSeq(0L)
            .addMetric(MetricBuilder("bdSeq", MetricDataType.Int64, 0L).createMetric()).createPayload(), false)

    private fun event(type: String, runId: String, at: Long, seq: Long, generation: Long? = null,
                      execution: String? = null, eventId: String? = null): ByteArray {
        val b = SparkplugBPayloadBuilder().setTimestamp(Date()).setSeq(seq)
            .addMetric(MetricBuilder("Governance/LastEventType", MetricDataType.String, type).createMetric())
            .addMetric(MetricBuilder("Governance/LastRunId", MetricDataType.String, runId).createMetric())
            .addMetric(MetricBuilder("Governance/LastEventTimestamp", MetricDataType.Int64, at).createMetric())
        if (generation != null) {
            b.addMetric(MetricBuilder("Governance/RunGeneration", MetricDataType.Int64, generation).createMetric())
            b.addMetric(MetricBuilder("Governance/SchemaVersion", MetricDataType.Int32, 2).createMetric())
        }
        if (execution != null) b.addMetric(MetricBuilder("Governance/ExecutionInstanceId", MetricDataType.String, execution).createMetric())
        if (eventId != null) b.addMetric(MetricBuilder("Governance/EventId", MetricDataType.String, eventId).createMetric())
        b.addMetric(MetricBuilder("Setpoint/$key", MetricDataType.Double, 1500.0).createMetric())
        return SparkplugBPayloadEncoder().getBytes(b.createPayload(), false)
    }

    private fun wired(store: ReconciliationStore) = HermodGovernanceSubscriber(binding) { store.putEvent(it) }
        .also { it.onMessage("spBv1.0/Hermod/NBIRTH/$edge", nbirth()) }

    @Test fun `the R01 metrics reach the annotation`() {
        val store = ReconciliationStore()
        wired(store).onMessage(ndata, event("CONFIRMED", "wf-1", 1000, 1, generation = 3, execution = "x-3", eventId = "e-1"))
        val a = store.get(key)!!
        assertEquals(3L, a.runGeneration)
        assertEquals("x-3", a.executionInstanceId)
        assertEquals("e-1", a.eventId)
    }

    @Test fun `T2-05 over the wire, a late earlier generation of the same runId does not replace the re-run`() {
        val store = ReconciliationStore()
        val sub = wired(store)
        sub.onMessage(ndata, event("CONFIRMED", "wf-1", 3000, 1, generation = 1, execution = "x-1", eventId = "a"))
        sub.onMessage(ndata, event("RECONCILING", "wf-1", 2000, 2, generation = 2, execution = "x-2", eventId = "b"))
        sub.onMessage(ndata, event("RECON_FAILED", "wf-1", 4000, 3, generation = 1, execution = "x-1", eventId = "a2"))
        assertEquals(ReconciliationState.RECONCILING, store.get(key)!!.state)
        assertEquals("x-2", store.get(key)!!.executionInstanceId)
    }

    @Test fun `T2-03 over the wire, a redelivered event id applies once across the 255 to 0 wrap`() {
        val store = ReconciliationStore()
        val sub = wired(store)
        sub.onMessage(ndata, event("RECONCILING", "wf-1", 1000, 1, generation = 1, eventId = "p"))
        for (s in 2L..255L) sub.onMessage(ndata, event("RECONCILING", "wf-1", 1000, s, generation = 1, eventId = "p"))
        sub.onMessage(ndata, event("CONFIRMED", "wf-1", 1100, 0, generation = 1, eventId = "c"))
        sub.onMessage(ndata, event("CONFIRMED", "wf-1", 1100, 1, generation = 1, eventId = "c"))
        assertEquals(0L, sub.gaps)
        assertEquals(ReconciliationState.CLEARED, store.get(key)!!.state)
        assertEquals(2, store.counts(key).applied)
        assertEquals(255, store.counts(key).duplicate)
    }

    @Test fun `T2-04 over the wire, a conflict holds the proposal and the node's eligibility`() {
        val store = ReconciliationStore()
        val sub = wired(store)
        val m = monitor(store)
        m.tick()
        assertNotNull(finding(m).proposal)
        assertTrue(m.currentReport().setpointStatus!!.nodes.single().eligibleForReconciliation)

        sub.onMessage(ndata, event("CONFIRMED", "wf-1", 1000, 1, generation = 1, eventId = "c"))
        sub.onMessage(ndata, event("RECON_FAILED", "wf-1", 1001, 2, generation = 1, eventId = "f"))
        m.tick()
        assertEquals(ReconciliationState.CLEARED, finding(m).reconciliation!!.state)
        assertTrue(finding(m).reconciliation!!.holdReconciliation)
        assertNull(finding(m).proposal)
        assertTrue(m.currentReport().reconciliationProposals.none { it.action == RECONCILE_SETPOINT })
        assertFalse(m.currentReport().setpointStatus!!.nodes.single().eligibleForReconciliation)

        val id = store.get(key)!!.conflict!!.conflictId
        store.resolve(key, id, ConflictResolution("operator-1", 2000, ReconciliationState.CLEARED, listOf("c"), ""))
        m.tick()
        assertFalse(finding(m).reconciliation!!.holdReconciliation)
        assertNotNull(finding(m).proposal)
    }

    private val lanes = listOf(Lane("L1", 10), Lane("L2", 10), Lane("L3", 10))

    /** One DRIFTED, eligible node with a proposal, as the real detector reports a signed, verified canonical. */
    private val detector = object : SetpointDriftDetector {
        private val finding = SetpointDriftFinding(key = key, nodeId = "ns=2;s=Recipe/Rpm", desired = 1500.0,
            observed = 1200.0, breached = true, proposal = ReconciliationProposal(RECONCILE_SETPOINT, "drift"))
        override fun detect() = listOf(finding)
        override fun check() = SetpointCheck(
            SetpointStatus(SetpointProvenance.VERIFIED, listOf(SetpointNodeCheck(key, "ns=2;s=Recipe/Rpm",
                SetpointNodeState.DRIFTED, 1200.0, eligibleForReconciliation = true))),
            listOf(finding))
    }

    private fun monitor(store: ReconciliationStore) = DriftMonitor(
        LivePbsProcessor(lanes),
        SimulatedConfigSource(ObservedConfig(lanes = mapOf("L1" to 10, "L2" to 10, "L3" to 10), blocked = emptySet())),
        SimulatedTelemetrySource(ObservedKpi(0, 0, 0)), detector,
        reconciliationStore = store, enabled = true, ewmaAlpha = 0.5, residualThreshold = 1.0,
    )

    private fun finding(m: DriftMonitor) = m.currentReport().setpointFindings.single { it.key == key }
}
