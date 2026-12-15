package com.resequencetwin.control.drift

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SetpointDriftDetectorTest {
    private val setpoints = listOf(
        RecipeSetpoint("recipe.rpmSetpoint", "ns=2;s=Recipe/Rpm", 1500.0, 1.0),
        RecipeSetpoint("recipe.tempSetpoint", "ns=2;s=Recipe/Temp", 200.0, 1.0),
    )

    @Test fun `drifted setpoint of a verified, signed canonical yields a RECONCILE_SETPOINT finding`() {
        val reader = goodReader { id -> if (id.endsWith("Rpm")) 1200.0 else 200.0 }
        val bytes = "endpoint: x\n".toByteArray()
        val signed = SetpointAttestation(SetpointAttestationState.SIGNED, "publisher", null)
        val findings = RealSetpointDriftDetector(setpoints, reader, bytes,
            RecipeManifest(contentSha256 = Sha256.hex(bytes)), signed).detect()
        assertEquals(1, findings.size)
        val f = findings.single()
        assertEquals("recipe.rpmSetpoint", f.key)
        assertEquals(1200.0, f.observed)
        assertTrue(f.breached)
        assertEquals(RECONCILE_SETPOINT, f.proposal!!.action)
    }

    @Test fun `within tolerance yields no finding`() {
        val reader = goodReader { id -> if (id.endsWith("Rpm")) 1500.4 else 200.0 }
        assertTrue(RealSetpointDriftDetector(setpoints, reader).detect().isEmpty())
    }

    @Test fun `unreadable node is skipped (no crash, no finding)`() {
        val reader = goodReader { _ -> null }
        assertTrue(RealSetpointDriftDetector(setpoints, reader).detect().isEmpty())
    }

    @Test fun `every node gets a state and an unread node makes the check incomplete`() {
        val reader = goodReader { id -> if (id.endsWith("Rpm")) 1200.0 else null }
        val check = RealSetpointDriftDetector(setpoints, reader).check()
        assertEquals(listOf(SetpointNodeState.DRIFTED, SetpointNodeState.UNREADABLE), check.status.nodes.map { it.state })
        assertNull(check.status.nodes[1].observed)
        assertFalse(check.status.complete)
        assertEquals(listOf("recipe.rpmSetpoint"), check.findings.map { it.key })
    }

    @Test fun `no findings with every node read is a complete clean check`() {
        val reader = goodReader { id -> if (id.endsWith("Rpm")) 1500.0 else 200.5 }
        val check = RealSetpointDriftDetector(setpoints, reader).check()
        assertTrue(check.findings.isEmpty())
        assertTrue(check.status.complete)
        assertEquals(setOf(SetpointNodeState.IN_TOLERANCE), check.status.nodes.map { it.state }.toSet())
    }

    @Test fun `provenance separates verified, mismatch and unverified`() {
        val bytes = "endpoint: x\n".toByteArray()
        val reader = goodReader { 1500.0 }
        fun prov(b: ByteArray?, m: RecipeManifest?) = RealSetpointDriftDetector(setpoints, reader, b, m).check().status.provenance
        assertEquals(SetpointProvenance.VERIFIED, prov(bytes, RecipeManifest(contentSha256 = Sha256.hex(bytes))))
        assertEquals(SetpointProvenance.MISMATCH, prov(bytes, RecipeManifest(contentSha256 = "0".repeat(64))))
        assertEquals(SetpointProvenance.UNVERIFIED, prov(bytes, null))
        assertEquals(SetpointProvenance.UNVERIFIED, prov(bytes, RecipeManifest(contentSha256 = "")))
        assertEquals(SetpointProvenance.UNVERIFIED, prov(null, RecipeManifest(contentSha256 = Sha256.hex(bytes))))
    }

    @Test fun `parse of the read bytes equals load of the file`() {
        val f = kotlin.io.path.createTempFile("setpoints", ".yaml").toFile()
        try {
            f.writeText("endpoint: opc.tcp://h:4840\nsetpoints:\n  a.b:\n    nodeId: ns=2;s=A\n    desired: 5\n")
            assertEquals(CanonicalSetpointsFile.load(f.path), CanonicalSetpointsFile.parse(f.readBytes()))
        } finally { f.delete() }
    }

    @Test fun `wired detector hashes the same bytes it parsed`() {
        val dir = kotlin.io.path.createTempDirectory("recipe").toFile()
        try {
            val yaml = "endpoint: opc.tcp://127.0.0.1:1\nsetpoints:\n  a.b:\n    nodeId: ns=2;s=A\n    desired: 5\n"
            java.io.File(dir, "recipe-setpoints.yaml").writeText(yaml)
            java.io.File(dir, "manifest.json").writeText(
                "{\"defRef\":\"abc\",\"contentSha256\":\"${Sha256.hex(yaml.toByteArray())}\"}")
            val det = testDriftConfig("L1:10", "sim", "opc.tcp://127.0.0.1:1", true,
                java.io.File(dir, "recipe-setpoints.yaml").path, "").setpointDriftDetector()
            val status = det.check()!!.status
            assertEquals(SetpointProvenance.VERIFIED, status.provenance)
            assertEquals(listOf(SetpointNodeState.UNREADABLE), status.nodes.map { it.state })   // no server on port 1
        } finally { dir.deleteRecursively() }
    }

    @Test fun `disabled detector always empty`() {
        assertTrue(DisabledSetpointDriftDetector.detect().isEmpty())
    }
}
