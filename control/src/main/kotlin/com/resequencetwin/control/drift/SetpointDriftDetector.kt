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
 * [check]: an empty finding list means "no drift" only when every node was read. [attestation] is the result of
 * [PublisherAttestation.check] over the same bytes; a REFUSED attestation keeps findings unverified.
 */
class RealSetpointDriftDetector(
    private val setpoints: List<RecipeSetpoint>,
    private val reader: RecipeSetpointReader,
    private val canonicalBytes: ByteArray? = null,
    private val manifest: RecipeManifest? = null,
    private val attestation: SetpointAttestation = SetpointAttestation.UNSIGNED,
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
        val nodes = ArrayList<SetpointNodeCheck>(setpoints.size)
        val findings = ArrayList<SetpointDriftFinding>()
        for (sp in setpoints) {
            val observed = reader.read(sp.nodeId)
            if (observed == null) {
                nodes += SetpointNodeCheck(sp.key, sp.nodeId, SetpointNodeState.UNREADABLE, null)
                continue
            }
            if (abs(observed - sp.desired) <= sp.tolerance) {
                nodes += SetpointNodeCheck(sp.key, sp.nodeId, SetpointNodeState.IN_TOLERANCE, observed)
                continue
            }
            nodes += SetpointNodeCheck(sp.key, sp.nodeId, SetpointNodeState.DRIFTED, observed)
            findings += SetpointDriftFinding(
                key = sp.key, nodeId = sp.nodeId, desired = sp.desired, observed = observed, breached = true,
                proposal = ReconciliationProposal(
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
}
