package com.resequencetwin.control.drift

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Checks the publisher attestation Bifrost writes beside a signed publication,
 * `recipe/<ref>/<version>/manifest.dsse.json`: a DSSE v1.0.2 envelope holding an in-toto Statement v1 with a
 * SLSA Provenance v1 predicate (Bifrost docs/RECIPE-PUBLICATION.md, "Publisher attestation"). The twin implements
 * the published format itself and imports no Bifrost code.
 *
 * Checked, over bytes read once: the payloadType; a signature over PAE(payloadType, payload) by an Ed25519 key
 * registered for the publisher named in `publishedBy` (`<registry>/identity/authorized-keys.jsonl`); `_type` and
 * `predicateType`; a subject that is exactly the SHA-256 of the canonical and `manifest.json`; the statement's
 * kind, ref and version equal the manifest's and the publication directory's; the git commit equals the
 * manifest's `defRef`; and `<registry>/identity/activation-policy.json` still grants the publisher `publish` on
 * target `recipe-publication` for that kind and ref.
 *
 * Not checked: key validity windows (in Bifrost they restrict signing, not verification), and whether the version
 * is the one Bifrost's activation ledger names for a line.
 */
object PublisherAttestation {
    const val FILE = "manifest.dsse.json"
    private const val IN_TOTO = "application/vnd.in-toto+json"
    private const val STATEMENT = "https://in-toto.io/Statement/v1"
    private const val PREDICATE = "https://slsa.dev/provenance/v1"
    private const val TARGET = "recipe-publication"
    private val mapper = jacksonObjectMapper()

    class Refused(reason: String) : Exception(reason)

    /**
     * The attestation state of the publication whose canonical is [canonicalFile] (expected at
     * `recipe/<ref>/<version>/recipe-setpoints.yaml`), over bytes the caller read once. Never throws.
     */
    fun check(canonicalFile: File, canonical: ByteArray, manifestBytes: ByteArray?, manifest: RecipeManifest?,
              envelope: ByteArray?): SetpointAttestation {
        if (envelope == null) return SetpointAttestation.UNSIGNED
        if (manifestBytes == null || manifest == null) return SetpointAttestation.refused("no manifest.json beside the attestation")
        val dir = canonicalFile.absoluteFile.parentFile
        val registry = dir?.parentFile?.parentFile?.parentFile
            ?: return SetpointAttestation.refused("canonical is not inside a registry recipe/<ref>/<version> directory")
        return try {
            SetpointAttestation(SetpointAttestationState.SIGNED,
                verify(registry, dir.parentFile.name, dir.name, canonical, manifestBytes, manifest, envelope), null)
        } catch (e: Refused) {
            SetpointAttestation.refused(e.message ?: "attestation refused")
        }
    }

    /** Returns the publisher whose registered key signed the envelope, or throws [Refused]. */
    fun verify(registryDir: File, ref: String, version: String, canonical: ByteArray, manifestBytes: ByteArray,
               manifest: RecipeManifest, envelope: ByteArray): String {
        val env = runCatching { mapper.readTree(envelope) }.getOrNull()
        if (env == null || !env.path("payloadType").isTextual || !env.path("payload").isTextual ||
            !env.path("signatures").isArray) throw Refused("not a DSSE envelope")
        val type = env.path("payloadType").asText()
        if (type != IN_TOTO) throw Refused("payloadType $type, expected $IN_TOTO")
        val payload = base64(env.path("payload").asText()) ?: throw Refused("payload is not Base64")
        val statement = runCatching { mapper.readTree(payload) }.getOrNull() ?: throw Refused("payload is not JSON")
        val build = statement.path("predicate").path("buildDefinition")
        val params = build.path("externalParameters")
        val publisher = params.path("publishedBy").asText("")
        if (publisher.isBlank()) throw Refused("statement names no publisher")

        // The publisher comes from the unverified payload only to pick the keys; it counts once a key verifies.
        val keys = keysFor(registryDir, publisher)
        if (keys.isEmpty()) throw Refused("publisher '$publisher' has no registered key")
        val pae = pae(type, payload)
        if (env.path("signatures").none { s -> s.path("sig").takeIf(JsonNode::isTextual)?.let { base64(it.asText()) }
                ?.let { verifies(keys, pae, it) } == true })
            throw Refused("no signature verifies for publisher '$publisher'")

        if (statement.path("_type").asText() != STATEMENT || statement.path("predicateType").asText() != PREDICATE)
            throw Refused("not an in-toto statement with a SLSA provenance predicate")
        val subject = statement.path("subject").map { it.path("name").asText() + "\t" + it.path("digest").path("sha256").asText() }
        val onDisk = setOf("recipe-setpoints.yaml\t" + Sha256.hex(canonical), "manifest.json\t" + Sha256.hex(manifestBytes))
        if (subject.size != 2 || subject.toSet() != onDisk)
            throw Refused("signed subject does not match recipe-setpoints.yaml and manifest.json on disk")
        val kind = manifest.kind.ifBlank { "recipe-setpoints" }
        if (params.path("kind").asText() != kind || params.path("ref").asText() != ref ||
            params.path("version").asText() != version || manifest.ref != ref || manifest.version != version)
            throw Refused("statement names ${params.path("kind").asText()} ${params.path("ref").asText()}@" +
                "${params.path("version").asText()}, expected $kind $ref@$version")
        val deps = build.path("resolvedDependencies")
        if (deps.size() != 1 || manifest.defRef.isBlank() || deps[0].path("digest").path("gitCommit").asText() != manifest.defRef)
            throw Refused("statement git commit does not match manifest defRef")
        // Bifrost policy, not part of the statement: removing the grant withdraws the attestation.
        if (!PublishPolicy.grants(registryDir, publisher, TARGET, kind, ref))
            throw Refused("policy does not grant '$publisher' publish on $kind $ref")
        return publisher
    }

    /** PAE(type, body) = "DSSEv1" SP LEN(type) SP type SP LEN(body) SP body, LEN in ASCII decimal bytes. */
    fun pae(type: String, body: ByteArray): ByteArray {
        val t = type.toByteArray(Charsets.UTF_8)
        return ByteArrayOutputStream().apply {
            write("DSSEv1 ${t.size} ".toByteArray(Charsets.US_ASCII)); write(t)
            write(" ${body.size} ".toByteArray(Charsets.US_ASCII)); write(body)
        }.toByteArray()
    }

    private fun keysFor(registryDir: File, principal: String): List<PublicKey> {
        val f = registryDir.resolve("identity").resolve("authorized-keys.jsonl")
        if (!f.isFile) return emptyList()
        return try {
            val kf = KeyFactory.getInstance("Ed25519")
            f.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.map { mapper.readTree(it) }
                .filter { it.path("principal").asText() == principal }
                .map { kf.generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(it.path("publicKey").asText()))) }
        } catch (e: Exception) {
            throw Refused("unreadable authorized-keys.jsonl")
        }
    }

    private fun verifies(keys: List<PublicKey>, msg: ByteArray, sig: ByteArray): Boolean = keys.any { k ->
        runCatching { Signature.getInstance("Ed25519").run { initVerify(k); update(msg); verify(sig) } }.getOrDefault(false)
    }

    /** DSSE allows standard or URL-safe Base64. */
    private fun base64(s: String): ByteArray? =
        runCatching { Base64.getDecoder().decode(s) }.getOrNull() ?: runCatching { Base64.getUrlDecoder().decode(s) }.getOrNull()
}

/**
 * The twin's reading of Bifrost's `<registry>/identity/activation-policy.json`, for the `publish` grant only: deny
 * by default, first match wins, a rule field that is absent, null or `*` matches anything. Fail-closed like
 * Bifrost's loader: an absent file grants nothing; a file that does not parse, a `default` other than `"deny"`, or
 * a rule without id, principal or a known action is refused.
 */
internal object PublishPolicy {
    private val mapper = jacksonObjectMapper()
    private val ACTIONS = setOf("activate", "approve", "break_glass_approve", "publish", "propose_command", "approve_command", "attest_work_order")

    fun grants(registryDir: File, principal: String, target: String, kind: String, ref: String): Boolean {
        val f = registryDir.resolve("identity").resolve("activation-policy.json")
        if (!f.isFile) return false
        val root = runCatching { mapper.readTree(f.readBytes()) }.getOrNull()
            ?: throw PublisherAttestation.Refused("policy activation-policy.json does not parse")
        if (root.path("default").asText(null) != "deny")
            throw PublisherAttestation.Refused("policy default must be \"deny\"")
        for (r in root.path("rules")) {
            val id = r.text("id"); val p = r.text("principal")
            val a = r.text("action")?.trim()?.lowercase()
            if (id == null || p == null || a !in ACTIONS)
                throw PublisherAttestation.Refused("policy rule $id needs an id, a principal and a known action")
            if (a == "publish" && field(p, principal) && field(r.text("target"), target) &&
                field(r.text("kind"), kind) && field(r.text("ref"), ref)) return true
        }
        return false
    }

    private fun JsonNode.text(name: String): String? = path(name).takeIf { it.isTextual }?.asText()
    private fun field(rule: String?, actual: String) = rule == null || rule == "*" || rule == actual
}
