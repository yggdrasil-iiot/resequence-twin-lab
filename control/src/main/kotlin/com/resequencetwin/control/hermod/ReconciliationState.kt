package com.resequencetwin.control.hermod

/**
 * Lifecycle of a recipe-setpoint drift finding as governed by hermod (pillar ②) and observed by the
 * twin (pillar ③) over the Sparkplug B governance surface.
 *
 * Mapped from hermod's `Governance/LastEventType` wire vocabulary:
 * - `RECONCILING`   → [RECONCILING]          (hermod parked the run; awaiting human gate)
 * - `CONFIRMED`     → [CLEARED]              (governed write-back confirmed; drift cleared)
 * - `RECON_FAILED`  → [RECONCILING_FAILED]   (veto/compensation; drift persists)
 *
 * [CONFLICT] is the twin's own: one execution reported both terminal outcomes, and a ledger check has
 * confirmed it. Hermod never sends it.
 */
enum class ReconciliationState {
    RECONCILING, CLEARED, RECONCILING_FAILED, CONFLICT;

    val terminal: Boolean get() = this != RECONCILING
}

/**
 * A governance annotation for one logical setpoint key, with provenance (which hermod run).
 *
 * [executionInstanceId], [runGeneration] and [eventId] are the R01 contract's metrics
 * (`Governance/ExecutionInstanceId`, `Governance/RunGeneration`, `Governance/EventId`); they are null on
 * messages from a hermod that does not send them yet.
 */
data class ReconciliationAnnotation(
    val state: ReconciliationState,
    val runId: String,
    val atMillis: Long,
    val executionInstanceId: String? = null,
    val runGeneration: Long? = null,
    val eventId: String? = null,
    /** Two different executions without a generation reported the same event time: their order is unknown. */
    val orderUnknown: Boolean = false,
    /** Both terminal outcomes seen for one execution; kept with both events until a resolution is recorded. */
    val conflict: ReconciliationConflict? = null,
    /** The setpoint value the applied event carried for this key; null when it carried none. */
    val value: Double? = null,
) {
    /** True while the key must not be reconciled: its order is unknown, or a conflict is not resolved. */
    val holdReconciliation: Boolean get() = orderUnknown || (conflict != null && conflict.resolution == null)
}

/** One governance event as the twin received it, kept as evidence in a [ReconciliationConflict]. */
data class ConflictEvent(
    val state: ReconciliationState,
    val runId: String,
    val atMillis: Long,
    val executionInstanceId: String?,
    val runGeneration: Long?,
    val eventId: String?,
)

/**
 * Both terminal outcomes for one execution. [firstObserved] is the outcome that arrived first and is shown
 * provisionally until [ledgerChecked]; after the ledger check the key shows [ReconciliationState.CONFLICT]
 * whatever the arrival order. Only a [resolution] lifts the hold.
 */
data class ReconciliationConflict(
    val conflictId: String,
    val firstObserved: ReconciliationState,
    val events: List<ConflictEvent>,
    val ledgerChecked: Boolean = false,
    val resolution: ConflictResolution? = null,
)

/** The R01 contract's resolution record (D11): who chose which outcome, on which events. */
data class ConflictResolution(
    val resolvedBy: String,
    val resolvedAt: Long,
    val outcome: ReconciliationState,
    val eventIds: List<String>,
    val note: String,
)
