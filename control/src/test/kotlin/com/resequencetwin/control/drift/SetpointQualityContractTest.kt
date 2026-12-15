package com.resequencetwin.control.drift

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The common quality test data Q01-Q12 of the implementation plan, on the twin. Table times are relative to a
 * fixed UTC instant T (100_000 in the table is T); the policy is the plan's test policy: source timestamp basis,
 * 5_000 ms maximum age, 0 ms future tolerance, Uncertain rejected; target 42.0, tolerance 0.5.
 */
class SetpointQualityContractTest {
    private val t = 1_797_336_000_000L
    private fun at(x: Long) = t + (x - 100_000)
    private val policy = SetpointQualityPolicy(maxAgeMs = 5_000, futureToleranceMs = 0,
        timestampBasis = TimestampBasis.SOURCE, uncertainPolicy = UncertainPolicy.REJECT)
    private val sp = RecipeSetpoint("recipe.target", "ns=2;s=Target", 42.0, 0.5)
    private val bytes = "endpoint: x\n".toByteArray()
    private val verified = RecipeManifest(contentSha256 = Sha256.hex(bytes))
    private val signed = SetpointAttestation(SetpointAttestationState.SIGNED, "publisher", null)
    private val json = jacksonObjectMapper()

    private fun reading(value: Any? = 42.0, status: Long? = 0L, source: Long? = at(99_000), server: Long? = at(99_000)) =
        ObservedSetpoint(value, status, source, server, t)

    private fun check(r: ObservedSetpoint, manifest: RecipeManifest? = verified,
                      attestation: SetpointAttestation = signed, canonical: ByteArray? = bytes): SetpointCheck =
        RealSetpointDriftDetector(listOf(sp), { r }, canonical, manifest, attestation, policy) { t }.check()

    private fun node(c: SetpointCheck) = c.status.nodes.single()

    @Test fun `Q01 a valid Good reading on target is in tolerance and complete`() {
        val c = check(reading())
        assertEquals(SetpointNodeState.IN_TOLERANCE, node(c).state)
        assertTrue(c.status.complete)
        assertTrue(c.findings.isEmpty())
        assertEquals(1_000L, node(c).ageMs)
    }

    @Test fun `Q02 both tolerance edges are in tolerance`() {
        for (v in listOf(42.5, 41.5)) assertEquals(SetpointNodeState.IN_TOLERANCE, node(check(reading(v))).state, "$v")
    }

    @Test fun `Q03 a valid drift of a verified, signed canonical is eligible and proposed once`() {
        val c = check(reading(42.6))
        assertEquals(SetpointNodeState.DRIFTED, node(c).state)
        assertTrue(c.status.complete)
        assertTrue(node(c).eligibleForReconciliation)
        assertEquals(RECONCILE_SETPOINT, c.findings.single().proposal?.action)
    }

    @Test fun `Q04 Bad is invalid quality with or without a value`() {
        for (v in listOf(42.0, 42.6, null)) {
            val c = check(reading(v, status = 0x80000000L))
            assertEquals(SetpointNodeState.INVALID_QUALITY, node(c).state, "$v")
            assertEquals(SetpointQuality.BAD, node(c).quality)
            assertEquals(0x80000000L, node(c).statusCode)
            assertFalse(c.status.complete)
            assertTrue(c.findings.isEmpty())
        }
    }

    @Test fun `Q05 Uncertain is invalid quality under the reject policy`() {
        for (v in listOf(42.0, 42.6)) {
            val c = check(reading(v, status = 0x40000000L))
            assertEquals(SetpointNodeState.INVALID_QUALITY, node(c).state)
            assertEquals(SetpointQuality.UNCERTAIN, node(c).quality)
            assertFalse(c.status.complete)
            assertTrue(c.findings.isEmpty())
        }
    }

    @Test fun `Q06 age equal to the maximum is valid and one millisecond more is stale`() {
        assertEquals(SetpointNodeState.IN_TOLERANCE, node(check(reading(source = at(95_000)))).state)
        val c = check(reading(source = at(94_999)))
        assertEquals(SetpointNodeState.STALE, node(c).state)
        assertEquals(5_001L, node(c).ageMs)
        assertFalse(c.status.complete)
    }

    @Test fun `Q07 a timestamp after the reference time is a future timestamp`() {
        val c = check(reading(source = at(100_001)))
        assertEquals(SetpointNodeState.FUTURE_TIMESTAMP, node(c).state)
        assertFalse(c.status.complete)
    }

    @Test fun `Q08 a missing status code or required timestamp is unknown and names the field`() {
        val noStatus = node(check(reading(status = null)))
        assertEquals(SetpointNodeState.UNKNOWN, noStatus.state)
        assertTrue(noStatus.reason!!.contains("statusCode"))
        val noTime = node(check(reading(source = null)))
        assertEquals(SetpointNodeState.UNKNOWN, noTime.state)
        assertTrue(noTime.reason!!.contains("sourceTimestamp"))
    }

    @Test fun `Q09 failures and Good readings without a number are unreadable with a cause`() {
        val cases = listOf(
            ObservedSetpoint.failed("read-failed: IOException", t),
            ObservedSetpoint.failed("read-timeout after 2000 ms", t),
            reading(value = null),
            reading(value = "abc"),
        )
        for (r in cases) {
            val c = check(r)
            assertEquals(SetpointNodeState.UNREADABLE, node(c).state, "$r")
            assertNotNull(node(c).reason)
            assertFalse(c.status.complete)
        }
        // Bad with no value is Q04's INVALID_QUALITY, not UNREADABLE: the status is checked first.
        assertEquals(SetpointNodeState.INVALID_QUALITY, node(check(reading(null, status = 0x80000000L))).state)
    }

    @Test fun `Q10 non-finite values are invalid and never reach the JSON as numbers`() {
        for (v in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            val c = check(reading(v))
            assertEquals(SetpointNodeState.INVALID_VALUE, node(c).state)
            assertNull(node(c).observed)
            assertFalse(c.status.complete)
            // A strict parser refuses NaN and Infinity tokens, so parsing the output proves none was written.
            val out = json.writeValueAsString(c.status)
            assertTrue(json.readTree(out)["nodes"][0]["observed"].isNull, out)
        }
    }

    @Test fun `Q11 a good and a bad node are both reported and the check is incomplete`() {
        val other = RecipeSetpoint("recipe.other", "ns=2;s=Other", 10.0, 0.5)
        val reader = RecipeSetpointReader { id ->
            if (id == sp.nodeId) reading() else reading(10.0, status = 0x80000000L)
        }
        val c = RealSetpointDriftDetector(listOf(sp, other), reader, bytes, verified, signed, policy) { t }.check()
        assertEquals(listOf(SetpointNodeState.IN_TOLERANCE, SetpointNodeState.INVALID_QUALITY), c.status.nodes.map { it.state })
        assertFalse(c.status.complete)
        assertTrue(c.findings.isEmpty())
    }

    @Test fun `Q11b a valid drift beside a bad node keeps its own eligibility`() {
        val other = RecipeSetpoint("recipe.other", "ns=2;s=Other", 10.0, 0.5)
        val reader = RecipeSetpointReader { id ->
            if (id == sp.nodeId) reading(42.6) else reading(10.0, status = 0x80000000L)
        }
        val c = RealSetpointDriftDetector(listOf(sp, other), reader, bytes, verified, signed, policy) { t }.check()
        assertFalse(c.status.complete)
        assertEquals(listOf(true, false), c.status.nodes.map { it.eligibleForReconciliation })
        assertEquals(listOf(sp.key), c.findings.filter { it.proposal != null }.map { it.key })
    }

    @Test fun `Q12 a valid drift without a verified, signed canonical is reported but not eligible`() {
        val cases = listOf(
            Triple(RecipeManifest(contentSha256 = "0".repeat(64)), signed, SetpointProvenance.MISMATCH),
            Triple(null, signed, SetpointProvenance.UNVERIFIED),
            Triple(verified, SetpointAttestation.UNSIGNED, SetpointProvenance.VERIFIED),
            Triple(verified, SetpointAttestation.refused("bad signature"), SetpointProvenance.VERIFIED),
        )
        for ((manifest, attestation, provenance) in cases) {
            val c = check(reading(42.6), manifest, attestation)
            assertEquals(SetpointNodeState.DRIFTED, node(c).state)
            assertTrue(c.status.complete)
            assertEquals(provenance, c.status.provenance)
            assertEquals(attestation.state, c.status.attestation.state)
            assertFalse(node(c).eligibleForReconciliation)
            assertNull(c.findings.single().proposal, "$provenance / ${attestation.state}")
        }
    }

    @Test fun `an Uncertain reading under the accept policy is compared but never eligible`() {
        val accept = policy.copy(uncertainPolicy = UncertainPolicy.ACCEPT)
        val c = RealSetpointDriftDetector(listOf(sp), { reading(42.6, status = 0x40000000L) }, bytes, verified,
            signed, accept) { t }.check()
        assertEquals(SetpointNodeState.DRIFTED, node(c).state)
        assertFalse(node(c).eligibleForReconciliation)
        assertNull(c.findings.single().proposal)
    }

    @Test fun `the server timestamp basis measures age from the server timestamp`() {
        val server = policy.copy(timestampBasis = TimestampBasis.SERVER)
        val c = RealSetpointDriftDetector(listOf(sp), { reading(source = at(1_000), server = at(99_500)) },
            bytes, verified, signed, server) { t }.check()
        assertEquals(SetpointNodeState.IN_TOLERANCE, node(c).state)
        assertEquals(500L, node(c).ageMs)
    }

    @Test fun `a negative time or an unknown policy name is refused`() {
        assertFailsWith<IllegalArgumentException> { SetpointQualityPolicy(maxAgeMs = -1) }
        assertFailsWith<IllegalArgumentException> { SetpointQualityPolicy(futureToleranceMs = -1) }
        assertFailsWith<IllegalArgumentException> { SetpointQualityPolicy.of(5_000, 0, "device", "reject", 2_000) }
        assertFailsWith<IllegalArgumentException> { SetpointQualityPolicy.of(5_000, 0, "source", "maybe", 2_000) }
        assertEquals(TimestampBasis.SOURCE, SetpointQualityPolicy.of(1, 0, " Source ", "ACCEPT", 1).timestampBasis)
        assertFailsWith<IllegalArgumentException> {
            testDriftConfig("L1:10", "sim", "opc.tcp://127.0.0.1:1", qualityMaxAgeMs = -5)
        }
    }
}
