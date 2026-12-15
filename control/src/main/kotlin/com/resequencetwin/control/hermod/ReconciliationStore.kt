package com.resequencetwin.control.hermod

/**
 * Thread-safe side-store of reconciliation annotations keyed by logical setpoint key.
 *
 * Why a side-store: `DriftMonitor.tick()` rebuilds its report from fresh, immutable
 * [com.resequencetwin.control.drift.SetpointDriftFinding] instances every ~1s, while the subscriber
 * callback runs asynchronously on the Paho thread. Annotating a finding instance directly would be
 * overwritten on the next tick, so annotations live here and are merged into findings in `tick()`.
 *
 * Every event goes through [ReconciliationTransition.next], which decides from the execution (generation,
 * then execution id or run id) and the lifecycle, not from arrival order. hermod's events can arrive out of
 * order (a resend after a broker outage, a held NDATA applied after a later birth, or a re-run of the same
 * runId), and an older execution or a progress event must not replace the outcome of a newer one.
 */
class ReconciliationStore {
    private class Entry(val annotation: ReconciliationAnnotation, val seenEventIds: Set<String>, val counts: Counts)

    /** Per-key tally of what the store did with the events it received. */
    data class Counts(val applied: Int = 0, val duplicate: Int = 0, val ignored: Int = 0, val conflicts: Int = 0)

    enum class ResolveResult { RESOLVED, UNKNOWN_CONFLICT, ALREADY_RESOLVED, INVALID }

    private val byKey = HashMap<String, Entry>()

    @Synchronized
    fun put(logicalKey: String, ann: ReconciliationAnnotation): ReconciliationTransition.Outcome {
        val cur = byKey[logicalKey]
        val step = ReconciliationTransition.next(logicalKey, cur?.annotation, cur?.seenEventIds ?: emptySet(), ann)
        val seen = (cur?.seenEventIds ?: emptySet()).let { s -> ann.eventId?.let { s + it } ?: s }
        val c = cur?.counts ?: Counts()
        val counts = when (step.outcome) {
            ReconciliationTransition.Outcome.APPLIED, ReconciliationTransition.Outcome.ORDER_UNKNOWN ->
                c.copy(applied = c.applied + 1)
            ReconciliationTransition.Outcome.DUPLICATE -> c.copy(duplicate = c.duplicate + 1)
            ReconciliationTransition.Outcome.CONFLICT -> c.copy(conflicts = c.conflicts + 1)
            else -> c.copy(ignored = c.ignored + 1)
        }
        byKey[logicalKey] = Entry(step.annotation, seen, counts)
        return step.outcome
    }

    @Synchronized
    fun get(logicalKey: String): ReconciliationAnnotation? = byKey[logicalKey]?.annotation

    @Synchronized
    fun counts(logicalKey: String): Counts = byKey[logicalKey]?.counts ?: Counts()

    /**
     * After the ledger check, every open conflict shows [ReconciliationState.CONFLICT], whichever outcome arrived
     * first. Called by the recovery path once it has compared the keys with hermod's event ledger.
     */
    @Synchronized
    fun markConflictsLedgerChecked(): Int {
        var n = 0
        for ((k, e) in byKey.entries.toList()) {
            val cf = e.annotation.conflict ?: continue
            if (cf.resolution != null || cf.ledgerChecked) continue
            byKey[k] = Entry(e.annotation.copy(state = ReconciliationState.CONFLICT,
                conflict = cf.copy(ledgerChecked = true)), e.seenEventIds, e.counts)
            n++
        }
        return n
    }

    /**
     * Records the R01 resolution (D11) for an open conflict and lifts its hold. The outcome must be one of the
     * two terminal outcomes, and the evidence must name events of that conflict when they carry ids.
     */
    @Synchronized
    fun resolve(logicalKey: String, conflictId: String, resolution: ConflictResolution): ResolveResult {
        val e = byKey[logicalKey] ?: return ResolveResult.UNKNOWN_CONFLICT
        val cf = e.annotation.conflict?.takeIf { it.conflictId == conflictId } ?: return ResolveResult.UNKNOWN_CONFLICT
        if (cf.resolution != null) return ResolveResult.ALREADY_RESOLVED
        if (resolution.resolvedBy.isBlank()) return ResolveResult.INVALID
        if (resolution.outcome != ReconciliationState.CLEARED && resolution.outcome != ReconciliationState.RECONCILING_FAILED)
            return ResolveResult.INVALID
        val known = cf.events.mapNotNull { it.eventId }.toSet()
        if (known.isNotEmpty() && (resolution.eventIds.isEmpty() || !known.containsAll(resolution.eventIds)))
            return ResolveResult.INVALID
        // The conflict's own execution is still the key's execution unless a newer one took it; only then is the
        // resolved outcome the key's state.
        val sameExecution = cf.events.any { it.runId == e.annotation.runId && it.runGeneration == e.annotation.runGeneration }
        val state = if (sameExecution) resolution.outcome else e.annotation.state
        byKey[logicalKey] = Entry(e.annotation.copy(state = state, conflict = cf.copy(resolution = resolution)),
            e.seenEventIds, e.counts)
        return ResolveResult.RESOLVED
    }
}

/**
 * The transition rule for one key. Order of the checks:
 *
 * 1. An `eventId` already applied to the key is a duplicate.
 * 2. Generations, when both sides carry one: a larger generation is a new execution, even with the same runId;
 *    a smaller one is ignored. A side with a generation is never replaced by a message without one.
 * 3. Without generations: the same runId is the same execution; different runIds are ordered by event time,
 *    and equal times leave the state as it is, marked [ReconciliationAnnotation.orderUnknown].
 * 4. Within one execution a terminal outcome wins over progress, whatever their times; the same terminal
 *    outcome twice is a duplicate; the other terminal outcome is a conflict, which keeps the first observed
 *    outcome provisionally and both events.
 */
object ReconciliationTransition {
    enum class Outcome {
        APPLIED, DUPLICATE, IGNORED_OLDER_EXECUTION, IGNORED_PROGRESS_AFTER_TERMINAL, IGNORED_WITHOUT_GENERATION,
        ORDER_UNKNOWN, CONFLICT,
    }

    data class Step(val annotation: ReconciliationAnnotation, val outcome: Outcome)

    fun next(key: String, cur: ReconciliationAnnotation?, seenEventIds: Set<String>, ev: ReconciliationAnnotation): Step {
        val incoming = ev.copy(orderUnknown = false, conflict = null)
        if (ev.eventId != null && ev.eventId in seenEventIds) return Step(cur ?: incoming, Outcome.DUPLICATE)
        if (cur == null) return Step(incoming, Outcome.APPLIED)
        val cg = cur.runGeneration
        val eg = ev.runGeneration
        return when {
            cg != null && eg != null -> when {
                eg > cg -> newExecution(cur, incoming)
                eg < cg -> Step(cur, Outcome.IGNORED_OLDER_EXECUTION)
                else -> sameExecution(key, cur, incoming)
            }
            cg != null -> Step(cur, Outcome.IGNORED_WITHOUT_GENERATION)
            eg != null -> newExecution(cur, incoming)
            ev.runId == cur.runId -> sameExecution(key, cur, incoming)
            ev.atMillis > cur.atMillis -> newExecution(cur, incoming)
            ev.atMillis < cur.atMillis -> Step(cur, Outcome.IGNORED_OLDER_EXECUTION)
            else -> Step(cur.copy(orderUnknown = true), Outcome.ORDER_UNKNOWN)
        }
    }

    /** A newer execution takes the key. An unresolved conflict of an earlier one stays attached, so its hold stays. */
    private fun newExecution(cur: ReconciliationAnnotation, ev: ReconciliationAnnotation): Step {
        val open = cur.conflict?.takeIf { it.resolution == null }
        return Step(ev.copy(conflict = open), Outcome.APPLIED)
    }

    private fun sameExecution(key: String, cur: ReconciliationAnnotation, ev: ReconciliationAnnotation): Step {
        val cf = cur.conflict
        if (cf != null && cf.events.any { sameExecution(it, ev) }) {
            return Step(cur, if (ev.state.terminal) Outcome.DUPLICATE else Outcome.IGNORED_PROGRESS_AFTER_TERMINAL)
        }
        return when {
            !ev.state.terminal && cur.state.terminal -> Step(cur, Outcome.IGNORED_PROGRESS_AFTER_TERMINAL)
            !ev.state.terminal -> Step(cur, Outcome.DUPLICATE)
            !cur.state.terminal -> Step(ev.copy(conflict = cf), Outcome.APPLIED)
            ev.state == cur.state -> Step(cur, Outcome.DUPLICATE)
            else -> {
                val execution = cur.executionInstanceId ?: cur.runGeneration?.let { "${cur.runId}#$it" } ?: cur.runId
                val conflict = ReconciliationConflict(
                    conflictId = "$key:$execution",
                    firstObserved = cur.state,
                    events = listOf(evidence(cur), evidence(ev)),
                )
                Step(cur.copy(conflict = conflict), Outcome.CONFLICT)
            }
        }
    }

    private fun sameExecution(e: ConflictEvent, ev: ReconciliationAnnotation): Boolean =
        if (e.runGeneration != null && ev.runGeneration != null) e.runGeneration == ev.runGeneration
        else e.runId == ev.runId

    private fun evidence(a: ReconciliationAnnotation) =
        ConflictEvent(a.state, a.runId, a.atMillis, a.executionInstanceId, a.runGeneration, a.eventId)
}
