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
    val proposal: ReconciliationProposal,
    /** Governance lifecycle annotation from hermod's Sparkplug surface; null until an event is seen. */
    val reconciliation: ReconciliationAnnotation? = null,
    val defRef: String? = null,              // provenance (from manifest) — null when UNVERIFIED
    val contentSha256: String? = null,       // the hash the TWIN computed — null when UNVERIFIED
    val provenanceVerified: Boolean = false, // true only when twin's hash == manifest.contentSha256
)

/**
 * Whether the canonical setpoints the twin compares against are the published ones.
 * VERIFIED: the SHA-256 of the bytes the twin parsed equals the sibling manifest's contentSha256.
 * MISMATCH: both are present and differ. UNVERIFIED: no canonical bytes, no manifest, or no
 * contentSha256 in it, so nothing was compared.
 */
enum class SetpointProvenance { VERIFIED, MISMATCH, UNVERIFIED }

/** One node on one pass: within tolerance, drifted, or not read (connection or bad status). */
enum class SetpointNodeState { IN_TOLERANCE, DRIFTED, UNREADABLE }

data class SetpointNodeCheck(
    val key: String,
    val nodeId: String,
    val state: SetpointNodeState,
    /** The value read; null when [state] is UNREADABLE. */
    val observed: Double?,
)

/**
 * The state of the recipe-setpoint check, exposed beside the findings at `GET /api/drift`.
 * [complete] is true only when every canonical node was read; an empty finding list with
 * complete = false says nothing about the nodes that were not read.
 */
data class SetpointStatus(
    val provenance: SetpointProvenance,
    val nodes: List<SetpointNodeCheck>,
) {
    val complete: Boolean get() = nodes.none { it.state == SetpointNodeState.UNREADABLE }
}

/** One pass of [SetpointDriftDetector.check]: the status plus the drift findings (DRIFTED nodes only). */
data class SetpointCheck(
    val status: SetpointStatus,
    val findings: List<SetpointDriftFinding>,
)
