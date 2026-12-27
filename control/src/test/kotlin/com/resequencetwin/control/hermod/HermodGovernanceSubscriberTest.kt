package com.resequencetwin.control.hermod

import org.eclipse.tahu.message.SparkplugBPayloadEncoder
import org.eclipse.tahu.message.model.Metric.MetricBuilder
import org.eclipse.tahu.message.model.MetricDataType
import org.eclipse.tahu.message.model.SparkplugBPayload.SparkplugBPayloadBuilder
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Twin-side MIRROR of the cross-repo Sparkplug wire contract (hermod's `SpbNodeCodec`). The twin has no
 * access to hermod's codec, so this test builds the payloads itself with Tahu, hard-coding the EXACT
 * wire-contract metric names — any divergence surfaces here as a decode/mapping failure.
 */
class HermodGovernanceSubscriberTest {

    private val group = "Hermod"
    private val edge = "Governance"
    private val binding = StreamBinding(null, StreamScope.DEFAULT.copy(edge = edge))
    private fun nbirthTopic() = "spBv1.0/$group/NBIRTH/$edge"
    private fun ndataTopic() = "spBv1.0/$group/NDATA/$edge"
    private fun ndeathTopic() = "spBv1.0/$group/NDEATH/$edge"

    /** Build a Sparkplug B NBIRTH payload (seq 0, no header values needed for the host rule). */
    private fun nbirthBytes(bdSeq: Long = 0L): ByteArray {
        val p = SparkplugBPayloadBuilder().setTimestamp(Date()).setSeq(0L)
            .addMetric(MetricBuilder("bdSeq", MetricDataType.Int64, bdSeq).createMetric())
            .createPayload()
        return SparkplugBPayloadEncoder().getBytes(p, false)
    }

    /** NDEATH as hermod's MQTT will carries it: no seq, the session's bdSeq. */
    private fun ndeathBytes(bdSeq: Long): ByteArray {
        val p = SparkplugBPayloadBuilder().setTimestamp(Date())
            .addMetric(MetricBuilder("bdSeq", MetricDataType.Int64, bdSeq).createMetric())
            .createPayload()
        return SparkplugBPayloadEncoder().getBytes(p, false)
    }

    /** Build a Sparkplug B NDATA payload carrying the governance header + one touched setpoint. */
    private fun ndataBytes(
        eventType: String,
        runId: String,
        at: Long,
        setpointKey: String,
        value: Double,
        seq: Long = 1L,
    ): ByteArray {
        val p = SparkplugBPayloadBuilder().setTimestamp(Date()).setSeq(seq)
            .addMetric(MetricBuilder("Governance/LastEventType", MetricDataType.String, eventType).createMetric())
            .addMetric(MetricBuilder("Governance/LastRunId", MetricDataType.String, runId).createMetric())
            .addMetric(MetricBuilder("Governance/LastEventTimestamp", MetricDataType.Int64, at).createMetric())
            .addMetric(MetricBuilder("Setpoint/$setpointKey", MetricDataType.Double, value).createMetric())
            .createPayload()
        return SparkplugBPayloadEncoder().getBytes(p, false)
    }

    @Test fun `NBIRTH then NDATA CONFIRMED fires a CLEARED annotation with provenance`() {
        val seen = mutableListOf<Pair<String, ReconciliationAnnotation>>()
        val sub = HermodGovernanceSubscriber(binding) { ev -> ev.keys.forEach { seen += it to ev.annotation(it) } }

        sub.onMessage(nbirthTopic(), nbirthBytes())
        sub.onMessage(ndataTopic(), ndataBytes("CONFIRMED", "wf-1", 1234L, "recipe.rpmSetpoint", 1450.0))

        assertEquals(1, seen.size)
        val (key, ann) = seen.single()
        assertEquals("recipe.rpmSetpoint", key)
        assertEquals(ReconciliationState.CLEARED, ann.state)
        assertEquals("wf-1", ann.runId)
        assertEquals(1234L, ann.atMillis)
    }

    @Test fun `NDATA arriving before any NBIRTH is not acted on (Sparkplug host rule)`() {
        val seen = mutableListOf<Pair<String, ReconciliationAnnotation>>()
        val sub = HermodGovernanceSubscriber(binding) { ev -> ev.keys.forEach { seen += it to ev.annotation(it) } }

        sub.onMessage(ndataTopic(), ndataBytes("CONFIRMED", "wf-1", 1234L, "recipe.rpmSetpoint", 1450.0))

        assertTrue(seen.isEmpty())
    }

    @Test fun `NDATA held before NBIRTH is applied once the birth arrives`() {
        val store = ReconciliationStore()
        val sub = HermodGovernanceSubscriber(binding) { store.putEvent(it) }
        sub.onMessage(ndataTopic(), ndataBytes("CONFIRMED", "wf-resent", 1234L, "k", 1.0, seq = 9L))
        assertEquals(null, store.get("k"))
        sub.onMessage(nbirthTopic(), nbirthBytes())
        assertEquals("wf-resent", store.get("k")!!.runId)
        sub.onMessage(ndataTopic(), ndataBytes("CONFIRMED", "wf-live", 2000L, "k", 1.0, seq = 1L))
        assertEquals("wf-live", store.get("k")!!.runId)
        assertEquals(0L, sub.gaps)                                // held seq 9 is not checked
    }

    @Test fun `RECON_FAILED maps to RECONCILING_FAILED`() {
        val seen = mutableListOf<Pair<String, ReconciliationAnnotation>>()
        val sub = HermodGovernanceSubscriber(binding) { ev -> ev.keys.forEach { seen += it to ev.annotation(it) } }

        sub.onMessage(nbirthTopic(), nbirthBytes())
        sub.onMessage(ndataTopic(), ndataBytes("RECON_FAILED", "wf-2", 55L, "recipe.rpmSetpoint", 1450.0))

        assertEquals(ReconciliationState.RECONCILING_FAILED, seen.single().second.state)
        assertEquals("wf-2", seen.single().second.runId)
    }

    @Test fun `RECONCILING maps to RECONCILING`() {
        val seen = mutableListOf<Pair<String, ReconciliationAnnotation>>()
        val sub = HermodGovernanceSubscriber(binding) { ev -> ev.keys.forEach { seen += it to ev.annotation(it) } }

        sub.onMessage(nbirthTopic(), nbirthBytes())
        sub.onMessage(ndataTopic(), ndataBytes("RECONCILING", "wf-3", 99L, "recipe.rpmSetpoint", 1500.0))

        assertEquals(ReconciliationState.RECONCILING, seen.single().second.state)
    }

    @Test fun `malformed NDATA bytes are dropped without throwing or firing a callback`() {
        val seen = mutableListOf<Pair<String, ReconciliationAnnotation>>()
        val sub = HermodGovernanceSubscriber(binding) { ev -> ev.keys.forEach { seen += it to ev.annotation(it) } }

        sub.onMessage(nbirthTopic(), nbirthBytes())
        sub.onMessage(ndataTopic(), byteArrayOf(1, 2, 3, 4))   // not a valid Sparkplug B payload

        assertTrue(seen.isEmpty())   // decode throw is swallowed (no exception escapes), no callback fired
    }

    // ---- session lifecycle ----

    @Test fun `NDEATH of the current session stops NDATA until the next NBIRTH`() {
        val seen = mutableListOf<Pair<String, ReconciliationAnnotation>>()
        val sub = HermodGovernanceSubscriber(binding) { ev -> ev.keys.forEach { seen += it to ev.annotation(it) } }
        sub.onMessage(nbirthTopic(), nbirthBytes(bdSeq = 7L))
        sub.onMessage(ndeathTopic(), ndeathBytes(7L))
        sub.onMessage(ndataTopic(), ndataBytes("CONFIRMED", "wf-1", 1L, "k", 1.0, seq = 1L))
        assertTrue(seen.isEmpty())                                // held, not acted on
        sub.onMessage(nbirthTopic(), nbirthBytes(bdSeq = 8L))
        assertEquals(1, seen.size)                                // applied with the new birth
        sub.onMessage(ndataTopic(), ndataBytes("CONFIRMED", "wf-2", 2L, "k", 1.0, seq = 1L))
        assertEquals(2, seen.size)
    }

    @Test fun `an NDEATH from an older session does not end the current one`() {
        val seen = mutableListOf<Pair<String, ReconciliationAnnotation>>()
        val sub = HermodGovernanceSubscriber(binding) { ev -> ev.keys.forEach { seen += it to ev.annotation(it) } }
        sub.onMessage(nbirthTopic(), nbirthBytes(bdSeq = 8L))
        sub.onMessage(ndeathTopic(), ndeathBytes(7L))          // late will of the session before
        sub.onMessage(ndataTopic(), ndataBytes("CONFIRMED", "wf-1", 1L, "k", 1.0, seq = 1L))
        assertEquals(1, seen.size)
    }

    @Test fun `NDATA with no live session requests a rebirth, at most once per interval`() {
        var clock = 0L; var rebirths = 0
        val sub = HermodGovernanceSubscriber(binding, requestRebirth = { rebirths++ }, now = { clock }, rebirthIntervalMs = 5_000) { }
        sub.onMessage(ndataTopic(), ndataBytes("CONFIRMED", "wf-1", 1L, "k", 1.0))
        sub.onMessage(ndataTopic(), ndataBytes("CONFIRMED", "wf-2", 2L, "k", 1.0, seq = 2L))
        assertEquals(1, rebirths)
        clock = 5_000L
        sub.onMessage(ndataTopic(), ndataBytes("CONFIRMED", "wf-3", 3L, "k", 1.0, seq = 3L))
        assertEquals(2, rebirths)
    }

    @Test fun `each subscription ends the followed session and requests a rebirth, whatever the interval`() {
        val seen = mutableListOf<String>()
        var rebirths = 0
        val sub = HermodGovernanceSubscriber(binding, requestRebirth = { rebirths++ }, now = { 0L }) { ev -> seen += ev.runId }
        sub.onSubscribed()
        assertEquals(1, rebirths)
        sub.onMessage(nbirthTopic(), nbirthBytes(bdSeq = 1L))
        sub.onSubscribed()                                     // reconnected: the NBIRTH in between may be lost
        assertEquals(2, rebirths)
        sub.onMessage(ndataTopic(), ndataBytes("CONFIRMED", "wf-1", 1L, "k", 1.0, seq = 1L))
        assertEquals(emptyList(), seen)
        sub.onMessage(nbirthTopic(), nbirthBytes(bdSeq = 2L))
        assertEquals(listOf("wf-1"), seen)
        assertEquals(0L, sub.gaps)
    }

    @Test fun `a sequence gap in a live session is counted and the NDATA still applied`() {
        val seen = mutableListOf<Pair<String, ReconciliationAnnotation>>()
        var rebirths = 0
        val sub = HermodGovernanceSubscriber(binding, requestRebirth = { rebirths++ }) { ev -> ev.keys.forEach { seen += it to ev.annotation(it) } }
        sub.onMessage(nbirthTopic(), nbirthBytes())
        sub.onMessage(ndataTopic(), ndataBytes("CONFIRMED", "wf-1", 1L, "k", 1.0, seq = 1L))
        sub.onMessage(ndataTopic(), ndataBytes("CONFIRMED", "wf-3", 3L, "k", 1.0, seq = 3L))   // seq 2 lost
        sub.onMessage(ndataTopic(), ndataBytes("CONFIRMED", "wf-4", 4L, "k", 1.0, seq = 4L))
        assertEquals(listOf("wf-1", "wf-3", "wf-4"), seen.map { it.second.runId })
        assertEquals(1L, sub.gaps)
        assertEquals(0, rebirths)
    }

    @Test fun `the sequence wraps from 255 to 0 without a gap`() {
        val sub = HermodGovernanceSubscriber(binding) { }
        sub.onMessage(nbirthTopic(), nbirthBytes())
        for (n in 1..255) sub.onMessage(ndataTopic(), ndataBytes("RECONCILING", "wf", n.toLong(), "k", 1.0, seq = n.toLong()))
        sub.onMessage(ndataTopic(), ndataBytes("CONFIRMED", "wf", 300L, "k", 1.0, seq = 0L))
        assertEquals(0L, sub.gaps)
    }

    @Test fun `the store keeps the later event when an older one arrives after it`() {
        val store = ReconciliationStore()
        val sub = HermodGovernanceSubscriber(binding) { store.putEvent(it) }
        sub.onMessage(nbirthTopic(), nbirthBytes())
        sub.onMessage(ndataTopic(), ndataBytes("CONFIRMED", "wf-new", 2000L, "k", 1.0, seq = 1L))
        sub.onMessage(ndataTopic(), ndataBytes("RECONCILING", "wf-old", 1000L, "k", 1.0, seq = 2L))
        assertEquals("wf-new", store.get("k")!!.runId)
        assertEquals(ReconciliationState.CLEARED, store.get("k")!!.state)
        sub.onMessage(ndataTopic(), ndataBytes("RECON_FAILED", "wf-next", 3000L, "k", 1.0, seq = 3L))
        assertEquals("wf-next", store.get("k")!!.runId)
    }
}
