package com.resequencetwin.control.drift

import kotlin.math.abs

/** Computes recipe-setpoint drift findings. */
interface SetpointDriftDetector {
    fun detect(): List<SetpointDriftFinding>

    /**
     * The full result of one pass: provenance of the canonical, the state of every node, and the drift
     * findings. Null when this detector does not report node states (disabled, or a test stub).
     */
    fun check(): SetpointCheck? = null
}

/** Disabled (default): no recipe drift. Wired when pbs.drift.recipe.enabled=false. */
object DisabledSetpointDriftDetector : SetpointDriftDetector {
    override fun detect(): List<SetpointDriftFinding> = emptyList()
}

/**
 * Reads each canonical node from the shared OPC-UA sim and flags |observed - desired| > tolerance.
 * Read-only: never writes the field (the twin refuses write-back; hermod is the only governed writer).
 *
 * [setpoints] must be parsed from [canonicalBytes] (one read of the file, see [CanonicalSetpointsFile.parse]),
 * so the hash checked against the manifest belongs to the values compared. Every node gets a state in
 * [check]: an empty finding list means "no drift" only when every node gave a usable reading.
 *
 * Quality and freshness are judged before the value is compared (see [SetpointNodeState] for the order), under
 * [policy]. All nodes of one pass are judged against one reference time, taken from [clock] after the last read.
 * A drifted node is eligible for reconciliation, and its finding carries a proposal, only when the reading is
 * Good, the canonical is VERIFIED and [attestation] is SIGNED; otherwise the drift is reported with no proposal.
 */
class RealSetpointDriftDetector(
    private val setpoints: List<RecipeSetpoint>,
    private val reader: RecipeSetpointReader,
    private val canonicalBytes: ByteArray? = null,
    private val manifest: RecipeManifest? = null,
    private val attestation: SetpointAttestation = SetpointAttestation.UNSIGNED,
    private val policy: SetpointQualityPolicy = SetpointQualityPolicy(),
    private val clock: () -> Long = System::currentTimeMillis,
) : SetpointDriftDetector {
    private val computed: String? = canonicalBytes?.let { Sha256.hex(it) }
    private val provenance: SetpointProvenance = when {
        computed == null || manifest == null || manifest.contentSha256.isBlank() -> SetpointProvenance.UNVERIFIED
        computed == manifest.contentSha256 -> SetpointProvenance.VERIFIED
        else -> SetpointProvenance.MISMATCH
    }

    override fun detect(): List<SetpointDriftFinding> = check().findings

    override fun check(): SetpointCheck {
        val verified = provenance == SetpointProvenance.VERIFIED &&
            attestation.state != SetpointAttestationState.REFUSED
        val trusted = provenance == SetpointProvenance.VERIFIED &&
            attestation.state == SetpointAttestationState.SIGNED
        val readings = setpoints.map { it to reader.read(it.nodeId) }
        val now = clock()
        val nodes = ArrayList<SetpointNodeCheck>(setpoints.size)
        val findings = ArrayList<SetpointDriftFinding>()
        for ((sp, reading) in readings) {
            val node = judge(sp, reading, now, trusted)
            nodes += node
            if (node.state != SetpointNodeState.DRIFTED) continue
            val observed = node.observed!!
            findings += SetpointDriftFinding(
                key = sp.key, nodeId = sp.nodeId, desired = sp.desired, observed = observed, breached = true,
                proposal = if (!node.eligibleForReconciliation) null else ReconciliationProposal(
                    action = RECONCILE_SETPOINT,
                    description = "setpoint '${sp.key}' drifted: observed $observed vs desired ${sp.desired} " +
                        "(tolerance ${sp.tolerance}); reconcile via hermod governed write-back",
                ),
                defRef = if (verified) manifest!!.defRef else null,
                contentSha256 = if (verified) computed else null,
                provenanceVerified = verified,
            )
        }
        return SetpointCheck(SetpointStatus(provenance, nodes, attestation), findings)
    }

    /** The state of one reading; the first check that fails decides (order in [SetpointNodeState]). */
    private fun judge(sp: RecipeSetpoint, r: ObservedSetpoint, now: Long, trusted: Boolean): SetpointNodeCheck {
        val quality = r.statusCode?.let { SetpointQuality.of(it) }
        val basis = if (policy.timestampBasis == TimestampBasis.SOURCE) r.sourceTimestamp else r.serverTimestamp
        val age = basis?.let { now - it }
        fun node(state: SetpointNodeState, reason: String?, observed: Double? = null, eligible: Boolean = false) =
            SetpointNodeCheck(sp.key, sp.nodeId, state, observed, quality, r.statusCode, r.sourceTimestamp,
                r.serverTimestamp, age, reason, eligible)

        if (r.failure != null) return node(SetpointNodeState.UNREADABLE, r.failure)
        if (r.statusCode == null || quality == null) return node(SetpointNodeState.UNKNOWN, "missing statusCode")
        if (quality == SetpointQuality.BAD) return node(SetpointNodeState.INVALID_QUALITY, "bad quality")
        if (quality == SetpointQuality.UNCERTAIN && policy.uncertainPolicy == UncertainPolicy.REJECT) {
            return node(SetpointNodeState.INVALID_QUALITY, "uncertain quality rejected by policy")
        }
        val value = r.value
        if (value == null) return node(SetpointNodeState.UNREADABLE, "no value")
        if (value !is Number) return node(SetpointNodeState.UNREADABLE, "value is not a number: ${value.javaClass.simpleName}")
        val v = value.toDouble()
        if (!v.isFinite()) return node(SetpointNodeState.INVALID_VALUE, "value is not finite: ${nonFinite(v)}")
        if (age == null) {
            val field = if (policy.timestampBasis == TimestampBasis.SOURCE) "sourceTimestamp" else "serverTimestamp"
            return node(SetpointNodeState.UNKNOWN, "missing $field")
        }
        if (age > policy.maxAgeMs) return node(SetpointNodeState.STALE, "age $age ms exceeds ${policy.maxAgeMs} ms")
        if (-age > policy.futureToleranceMs) {
            return node(SetpointNodeState.FUTURE_TIMESTAMP, "timestamp ${-age} ms ahead of the reference time")
        }
        if (abs(v - sp.desired) <= sp.tolerance) return node(SetpointNodeState.IN_TOLERANCE, null, v)
        return node(SetpointNodeState.DRIFTED, null, v, eligible = trusted && quality == SetpointQuality.GOOD)
    }

    private fun nonFinite(v: Double) = if (v.isNaN()) "NaN" else if (v > 0) "+Infinity" else "-Infinity"
}
