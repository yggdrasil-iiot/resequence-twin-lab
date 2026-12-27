package com.resequencetwin.control.drift

import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.File
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The twin checks Bifrost's publisher attestation (manifest.dsse.json) beside the canonical and reports it in
 * setpointStatus.attestation. Envelopes are built here from the format Bifrost documents
 * (docs/RECIPE-PUBLICATION.md), with keys generated per test.
 */
class PublisherAttestationTest {
    private val json = jacksonObjectMapper()
    private val ref = "mix-recipe"
    private val version = "1.0.0"
    private val commit = "0123456789abcdef0123456789abcdef01234567"
    private val canonical = "endpoint: opc.tcp://127.0.0.1:1\nsetpoints:\n  a.b:\n    nodeId: ns=2;s=A\n    desired: 5\n".toByteArray()
    private val publisher: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val registry: File = Files.createTempDirectory("twin-att").toFile()
    private val dir = registry.resolve("recipe/$ref/$version").apply { mkdirs() }
    private val canonicalFile = dir.resolve("recipe-setpoints.yaml")

    private fun manifest(sha: String) =
        """{"kind":"recipe-setpoints","ref":"$ref","version":"$version","defRef":"$commit","contentSha256":"$sha","sourcePath":"s.yaml","publishedAt":1}"""
            .toByteArray()

    private fun register(principal: String, kp: KeyPair) {
        registry.resolve("identity").mkdirs()
        registry.resolve("identity/authorized-keys.jsonl").appendText(
            """{"principal":"$principal","publicKey":"${Base64.getEncoder().encodeToString(kp.public.encoded)}"}""" + "\n")
    }

    private fun policy(rules: String, default: String = "deny") {
        registry.resolve("identity").mkdirs()
        registry.resolve("identity/activation-policy.json").writeText("""{"version":"1","default":"$default","rules":[$rules]}""")
    }

    private val publishRule =
        """{"id":"pub","principal":"publisher","action":"publish","target":"recipe-publication","kind":"recipe-setpoints","ref":"$ref"}"""

    private fun statement(canon: ByteArray, man: ByteArray, r: String = ref, gitCommit: String = commit,
                          kind: String = "recipe-setpoints"): ObjectNode =
        json.createObjectNode().apply {
            put("_type", "https://in-toto.io/Statement/v1")
            putArray("subject").apply {
                addObject().put("name", "recipe-setpoints.yaml").putObject("digest").put("sha256", Sha256.hex(canon))
                addObject().put("name", "manifest.json").putObject("digest").put("sha256", Sha256.hex(man))
            }
            put("predicateType", "https://slsa.dev/provenance/v1")
            val build = putObject("predicate").putObject("buildDefinition")
            build.putObject("externalParameters").put("kind", kind).put("ref", r).put("version", version)
                .put("sourcePath", "s.yaml").put("publishedBy", "publisher")
            build.putArray("resolvedDependencies").addObject().put("name", "s.yaml").putObject("digest").put("gitCommit", gitCommit)
        }

    /** DSSE PAE written out independently of the production helper. */
    private fun envelope(st: ObjectNode, signer: KeyPair, type: String = "application/vnd.in-toto+json"): ByteArray {
        val body = json.writeValueAsBytes(st)
        val pae = "DSSEv1 ${type.length} $type ${body.size} ".toByteArray() + body
        val sig = Signature.getInstance("Ed25519").run { initSign(signer.private); update(pae); sign() }
        return json.writeValueAsBytes(json.createObjectNode().apply {
            put("payload", Base64.getEncoder().encodeToString(body)); put("payloadType", type)
            putArray("signatures").addObject().put("keyid", "publisher").put("sig", Base64.getEncoder().encodeToString(sig))
        })
    }

    private fun publishSigned() {
        val m = manifest(Sha256.hex(canonical))
        canonicalFile.writeBytes(canonical)
        dir.resolve("manifest.json").writeBytes(m)
        dir.resolve("manifest.dsse.json").writeBytes(envelope(statement(canonical, m), publisher))
        register("publisher", publisher)
        policy(publishRule)
    }

    /** As DriftConfig reads it: each file once. */
    private fun check(): SetpointAttestation {
        val bytes = canonicalFile.readBytes()
        val mb = dir.resolve("manifest.json").takeIf { it.isFile }?.readBytes()
        val m = mb?.let { json.readValue(it, RecipeManifest::class.java) }
        val env = dir.resolve("manifest.dsse.json").takeIf { it.isFile }?.readBytes()
        return PublisherAttestation.check(canonicalFile, bytes, mb, m, env)
    }

    private fun refusal(): String = check().also { assertEquals(SetpointAttestationState.REFUSED, it.state) }.reason!!

    private fun rewriteEnvelope(st: ObjectNode, signer: KeyPair = publisher, type: String = "application/vnd.in-toto+json") =
        dir.resolve("manifest.dsse.json").writeBytes(envelope(st, signer, type))

    private fun manifestBytes() = dir.resolve("manifest.json").readBytes()

    @Test fun `PAE matches the DSSE definition`() {
        assertEquals("DSSEv1 3 t/x 5 hello", String(PublisherAttestation.pae("t/x", "hello".toByteArray())))
    }

    @Test fun `a signed publication is SIGNED and names the publisher`() {
        publishSigned()
        assertEquals(SetpointAttestation(SetpointAttestationState.SIGNED, "publisher", null), check())
    }

    @Test fun `no envelope is UNSIGNED`() {
        canonicalFile.writeBytes(canonical)
        dir.resolve("manifest.json").writeBytes(manifest(Sha256.hex(canonical)))
        assertEquals(SetpointAttestation.UNSIGNED, check())
    }

    @Test fun `an envelope without a manifest is REFUSED`() {
        publishSigned()
        dir.resolve("manifest.json").delete()
        assertTrue(refusal().contains("no manifest.json"))
    }

    @Test fun `a key that does not verify or is not registered is REFUSED`() {
        publishSigned()
        registry.resolve("identity/authorized-keys.jsonl").delete()
        assertTrue(refusal().contains("no registered key"))
        register("publisher", KeyPairGenerator.getInstance("Ed25519").generateKeyPair())
        assertTrue(refusal().contains("no signature verifies"))
    }

    @Test fun `a consistent pair replaced under the signature is REFUSED`() {
        publishSigned()
        val other = "endpoint: opc.tcp://127.0.0.1:1\nsetpoints:\n  a.b:\n    nodeId: ns=2;s=A\n    desired: 9\n".toByteArray()
        canonicalFile.writeBytes(other)
        dir.resolve("manifest.json").writeBytes(manifest(Sha256.hex(other)))
        assertTrue(refusal().contains("signed subject"))
    }

    @Test fun `an envelope for another ref, kind or commit, or of another type, is REFUSED`() {
        publishSigned()
        rewriteEnvelope(statement(canonical, manifestBytes(), r = "other-recipe"))
        assertTrue(refusal().contains("expected recipe-setpoints $ref@$version"))
        rewriteEnvelope(statement(canonical, manifestBytes(), kind = "udt"))
        assertTrue(refusal().contains("statement names udt"))
        rewriteEnvelope(statement(canonical, manifestBytes(), gitCommit = "f".repeat(40)))
        assertTrue(refusal().contains("git commit"))
        rewriteEnvelope(statement(canonical, manifestBytes()), type = "application/json")
        assertTrue(refusal().contains("payloadType"))
    }

    /** One registry holds the grants of every role, so the rules of the others must not stop this reader. */
    @Test fun `grants of the other roles do not refuse the policy`() {
        publishSigned()
        val others = listOf("activate", "approve", "break_glass_approve", "propose_command", "approve_command", "attest_work_order")
            .joinToString("") { """{"id":"$it","principal":"holder-of-$it","action":"$it"},""" }
        policy(others + publishRule)
        assertEquals(SetpointAttestationState.SIGNED, check().state)
        policy(others.replace("attest_work_order", "attest_anything") + publishRule)
        assertTrue(refusal().contains("known action"))
    }

    @Test fun `a signature by another registered principal does not count`() {
        publishSigned()
        val mallory = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        register("mallory", mallory)
        rewriteEnvelope(statement(canonical, manifestBytes()), signer = mallory)
        assertTrue(refusal().contains("no signature verifies"))
    }

    @Test fun `a publisher without the publish grant is REFUSED`() {
        publishSigned()
        policy(publishRule.replace("\"principal\":\"publisher\"", "\"principal\":\"someone-else\""))
        assertTrue(refusal().contains("does not grant 'publisher' publish"))
        registry.resolve("identity/activation-policy.json").delete()
        assertTrue(refusal().contains("does not grant"))
        policy(publishRule, default = "allow")
        assertTrue(refusal().contains("default must be"))
    }

    @Test fun `the wired detector reports the attestation, and a refused one keeps findings unverified`() {
        publishSigned()
        val wired = testDriftConfig("L1:10", "sim", "opc.tcp://127.0.0.1:1", true, canonicalFile.path, "").setpointDriftDetector()
        val status = wired.check()!!.status
        assertEquals(SetpointProvenance.VERIFIED, status.provenance)
        assertEquals("publisher", status.attestation.publisher)

        val sp = listOf(RecipeSetpoint("a.b", "ns=2;s=A", 5.0, 1.0))
        val drifted = goodReader { 50.0 }
        val m = json.readValue(manifestBytes(), RecipeManifest::class.java)
        val signed = RealSetpointDriftDetector(sp, drifted, canonical, m, check()).check()
        assertTrue(signed.findings.single().provenanceVerified)
        assertEquals(commit, signed.findings.single().defRef)
        assertEquals(RECONCILE_SETPOINT, signed.findings.single().proposal?.action)

        val refused = RealSetpointDriftDetector(sp, drifted, canonical, m, SetpointAttestation.refused("x")).check()
        assertEquals(SetpointProvenance.VERIFIED, refused.status.provenance)
        assertEquals(SetpointAttestationState.REFUSED, refused.status.attestation.state)
        assertFalse(refused.findings.single().provenanceVerified)
        assertNull(refused.findings.single().defRef)
        assertNull(refused.findings.single().proposal)
    }
}
