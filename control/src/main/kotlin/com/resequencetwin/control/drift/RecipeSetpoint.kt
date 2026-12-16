package com.resequencetwin.control.drift

import com.resequencetwin.control.hermod.ReconciliationAnnotation

/** Machine action tag for a recipe-setpoint reconciliation proposal. */
const val RECONCILE_SETPOINT = "RECONCILE_SETPOINT"

/** One canonical desired setpoint, parsed from hermod's model/recipe-setpoints.yaml. */
data class RecipeSetpoint(
    val key: String,
    val nodeId: String,
    val desired: Double,
    val tolerance: Double,
)

/**
 * One recipe-setpoint drift finding: the field value read from the shared OPC-UA sim differs from the
 * hermod Git canonical desired by more than [tolerance]. Advisory only (read-only twin, no write-back).
 */
data class SetpointDriftFinding(
    val key: String,
    val nodeId: String,
    val desired: Double,
    val observed: Double,
    val breached: Boolean,
    /**
     * The advisory proposal; null unless the reading was valid and Good, the canonical is VERIFIED and its
     * publisher attestation is SIGNED (see [SetpointNodeCheck.eligibleForReconciliation]).
     */
    val proposal: ReconciliationProposal?,
    /** Governance lifecycle annotation from hermod's Sparkplug surface; null until an event is seen. */
    val reconciliation: ReconciliationAnnotation? = null,
    /**
     * True while hermod's stream is being recovered: [reconciliation] is the last committed state, events may be
     * missing, and no proposal is made.
     */
    val reconciliationRecovering: Boolean = false,
    val defRef: String? = null,              // provenance (from manifest) — null when UNVERIFIED
    val contentSha256: String? = null,       // the hash the TWIN computed — null when UNVERIFIED
    // true only when twin's hash == manifest.contentSha256 and the publisher attestation was not refused
    val provenanceVerified: Boolean = false,
)

/**
 * Whether the canonical setpoints the twin compares against are the published ones.
 * VERIFIED: the SHA-256 of the bytes the twin parsed equals the sibling manifest's contentSha256.
 * MISMATCH: both are present and differ. UNVERIFIED: no canonical bytes, no manifest, or no
 * contentSha256 in it, so nothing was compared.
 */
enum class SetpointProvenance { VERIFIED, MISMATCH, UNVERIFIED }

/**
 * Bifrost's publisher attestation (manifest.dsse.json) beside the canonical. SIGNED: present and verified, naming
 * the publisher. UNSIGNED: no attestation, so only the content hash was compared. REFUSED: present but it does not
 * verify, with the reason.
 */
enum class SetpointAttestationState { SIGNED, UNSIGNED, REFUSED }

data class SetpointAttestation(
    val state: SetpointAttestationState,
    val publisher: String?,
    val reason: String?,
) {
    companion object {
        val UNSIGNED = SetpointAttestation(SetpointAttestationState.UNSIGNED, null, null)
        fun refused(reason: String) = SetpointAttestation(SetpointAttestationState.REFUSED, null, reason)
    }
}

/**
 * One node on one pass. Only IN_TOLERANCE and DRIFTED compare a value; every other state says why the reading
 * could not be used. The checks run in this order and the first that fails decides: UNREADABLE (no DataValue
 * or time-out), UNKNOWN (no StatusCode), INVALID_QUALITY (Bad, or Uncertain under the reject policy),
 * UNREADABLE (no value, or a value that is not a number), INVALID_VALUE (NaN or an infinity), UNKNOWN (no
 * timestamp on the policy's basis), STALE, FUTURE_TIMESTAMP. A Bad reading without a value is therefore
 * INVALID_QUALITY: the StatusCode is checked before the value.
 */
enum class SetpointNodeState { IN_TOLERANCE, DRIFTED, UNREADABLE, UNKNOWN, INVALID_QUALITY, INVALID_VALUE, STALE, FUTURE_TIMESTAMP }

data class SetpointNodeCheck(
    val key: String,
    val nodeId: String,
    val state: SetpointNodeState,
    /** The value compared; null unless [state] is IN_TOLERANCE or DRIFTED, so no non-finite number is ever sent. */
    val observed: Double?,
    /** Severity of the raw StatusCode; null when none was returned. */
    val quality: SetpointQuality? = null,
    /** The raw 32-bit StatusCode; null when none was returned. */
    val statusCode: Long? = null,
    val sourceTimestamp: Long? = null,
    val serverTimestamp: Long? = null,
    /** Age of the reading on the policy's timestamp basis at the pass's reference time; null without that timestamp. */
    val ageMs: Long? = null,
    /** Why the reading is not usable (missing field name, failure or policy); null for IN_TOLERANCE and DRIFTED. */
    val reason: String? = null,
    /** True only for a DRIFTED Good reading of a VERIFIED canonical whose publisher attestation is SIGNED. */
    val eligibleForReconciliation: Boolean = false,
)

/**
 * The state of the recipe-setpoint check, exposed beside the findings at `GET /api/drift`.
 * [complete] is true only when every canonical node gave a usable reading (IN_TOLERANCE or DRIFTED); an empty
 * finding list with complete = false says nothing about the other nodes. [complete] covers the readings only:
 * provenance and attestation are reported separately and decide [SetpointNodeCheck.eligibleForReconciliation].
 */
data class SetpointStatus(
    val provenance: SetpointProvenance,
    val nodes: List<SetpointNodeCheck>,
    val attestation: SetpointAttestation = SetpointAttestation.UNSIGNED,
) {
    val complete: Boolean get() = nodes.all { it.state == SetpointNodeState.IN_TOLERANCE || it.state == SetpointNodeState.DRIFTED }
}

/** One pass of [SetpointDriftDetector.check]: the status plus the drift findings (DRIFTED nodes only). */
data class SetpointCheck(
    val status: SetpointStatus,
    val findings: List<SetpointDriftFinding>,
)
