package com.resequencetwin.control.hermod

import com.resequencetwin.control.hermod.ReconciliationState.CLEARED
import com.resequencetwin.control.hermod.ReconciliationState.CONFLICT
import com.resequencetwin.control.hermod.ReconciliationState.RECONCILING
import com.resequencetwin.control.hermod.ReconciliationState.RECONCILING_FAILED
import com.resequencetwin.control.hermod.ReconciliationStore.ResolveResult
import com.resequencetwin.control.hermod.ReconciliationTransition.Outcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The T2 table of the implementation plan, run in both orders and with repeats. Generations here are synthetic
 * inputs (hermod does not send them yet); the real re-run check belongs to P1.
 */
class ReconciliationStoreTest {
    private val key = "recipe.rpmSetpoint"

    private fun ev(state: ReconciliationState, runId: String, at: Long, gen: Long? = null, exec: String? = null,
                   id: String? = null) = ReconciliationAnnotation(state, runId, at, exec, gen, id)

    private fun run(vararg events: ReconciliationAnnotation): Pair<ReconciliationStore, List<Outcome>> {
        val s = ReconciliationStore()
        return s to events.map { s.put(key, it) }
    }

    @Test fun `T2-01 progress and terminal at the same time end CLEARED in either order`() {
        val a = ev(RECONCILING, "wf-1", 2000)
        val b = ev(CLEARED, "wf-1", 2000)
        assertEquals(CLEARED, run(a, b).first.get(key)!!.state)
        val (s, outcomes) = run(b, a)
        assertEquals(CLEARED, s.get(key)!!.state)
        assertEquals(listOf(Outcome.APPLIED, Outcome.IGNORED_PROGRESS_AFTER_TERMINAL), outcomes)
    }

    @Test fun `T2-02 a later progress event of the same run does not undo a failure`() {
        val (s, _) = run(ev(RECONCILING_FAILED, "wf-1", 2000), ev(RECONCILING, "wf-1", 2001))
        assertEquals(RECONCILING_FAILED, s.get(key)!!.state)
        val (g, _) = run(ev(RECONCILING_FAILED, "wf-1", 2000, gen = 3), ev(RECONCILING, "wf-1", 2001, gen = 3))
        assertEquals(RECONCILING_FAILED, g.get(key)!!.state)
    }

    @Test fun `T2-03 the same CONFIRMED twice applies once and counts one duplicate`() {
        for (withIds in listOf(false, true)) {
            val id = if (withIds) "e-1" else null
            val (s, outcomes) = run(ev(CLEARED, "wf-1", 2000, gen = 1, id = id), ev(CLEARED, "wf-1", 2000, gen = 1, id = id))
            assertEquals(listOf(Outcome.APPLIED, Outcome.DUPLICATE), outcomes)
            assertEquals(ReconciliationStore.Counts(applied = 1, duplicate = 1), s.counts(key))
        }
    }

    @Test fun `T2-04 both terminal outcomes of one execution keep the first provisionally, then CONFLICT`() {
        val confirmed = ev(CLEARED, "wf-1", 2000, gen = 2, exec = "x-2", id = "e-c")
        val failed = ev(RECONCILING_FAILED, "wf-1", 2001, gen = 2, exec = "x-2", id = "e-f")
        for ((first, second) in listOf(confirmed to failed, failed to confirmed)) {
            val (s, outcomes) = run(first, second)
            assertEquals(listOf(Outcome.APPLIED, Outcome.CONFLICT), outcomes)
            val provisional = s.get(key)!!
            assertEquals(first.state, provisional.state)
            assertEquals(first.state, provisional.conflict!!.firstObserved)
            assertEquals(setOf("e-c", "e-f"), provisional.conflict!!.events.mapNotNull { it.eventId }.toSet())
            assertTrue(provisional.holdReconciliation)
            assertEquals(1, s.counts(key).conflicts)

            // Either outcome again is a duplicate of one side, not a second conflict.
            assertEquals(Outcome.DUPLICATE, s.put(key, second.copy(eventId = null)))
            assertEquals(1, s.counts(key).conflicts)

            assertEquals(1, s.markConflictsLedgerChecked())
            assertEquals(CONFLICT, s.get(key)!!.state)
            assertTrue(s.get(key)!!.holdReconciliation)
        }
    }

    @Test fun `T2-04 only a valid resolution lifts the hold`() {
        val (s, _) = run(ev(CLEARED, "wf-1", 2000, gen = 2, exec = "x-2", id = "e-c"),
            ev(RECONCILING_FAILED, "wf-1", 2001, gen = 2, exec = "x-2", id = "e-f"))
        s.markConflictsLedgerChecked()
        val id = s.get(key)!!.conflict!!.conflictId
        assertEquals("$key:x-2", id)
        fun res(by: String = "operator-1", outcome: ReconciliationState = RECONCILING_FAILED, ids: List<String> = listOf("e-f")) =
            ConflictResolution(by, 5000, outcome, ids, "read back 1200")
        assertEquals(ResolveResult.UNKNOWN_CONFLICT, s.resolve(key, "other", res()))
        assertEquals(ResolveResult.INVALID, s.resolve(key, id, res(by = " ")))
        assertEquals(ResolveResult.INVALID, s.resolve(key, id, res(outcome = CONFLICT)))
        assertEquals(ResolveResult.INVALID, s.resolve(key, id, res(ids = listOf("e-unknown"))))
        assertEquals(ResolveResult.INVALID, s.resolve(key, id, res(ids = emptyList())))
        assertTrue(s.get(key)!!.holdReconciliation)

        assertEquals(ResolveResult.RESOLVED, s.resolve(key, id, res()))
        val resolved = s.get(key)!!
        assertEquals(RECONCILING_FAILED, resolved.state)
        assertFalse(resolved.holdReconciliation)
        assertEquals("operator-1", resolved.conflict!!.resolution!!.resolvedBy)
        assertEquals(ResolveResult.ALREADY_RESOLVED, s.resolve(key, id, res()))
    }

    @Test fun `T2-05 a late event of an earlier generation never replaces a newer execution`() {
        for (runB in listOf("wf-1", "wf-2")) {   // the same runId re-run, then a different runId
            val aEnd = ev(CLEARED, "wf-1", 3000, gen = 1, exec = "x-1", id = "a-end")
            val bProgress = ev(RECONCILING, runB, 2000, gen = 2, exec = "x-2", id = "b-start")
            val aLate = ev(RECONCILING_FAILED, "wf-1", 4000, gen = 1, exec = "x-1", id = "a-late")
            val (s, outcomes) = run(aEnd, bProgress, aLate, aEnd.copy(eventId = "a-end-again"))
            val now = s.get(key)!!
            assertEquals(RECONCILING, now.state)
            assertEquals(2L, now.runGeneration)
            assertEquals(runB, now.runId)
            assertEquals(listOf(Outcome.APPLIED, Outcome.APPLIED, Outcome.IGNORED_OLDER_EXECUTION,
                Outcome.IGNORED_OLDER_EXECUTION), outcomes)
            assertEquals(2, s.counts(key).applied)
        }
    }

    @Test fun `T2-05 a message without a generation does not replace one that has one`() {
        val (s, outcomes) = run(ev(RECONCILING, "wf-1", 2000, gen = 2), ev(CLEARED, "wf-0", 9000))
        assertEquals(RECONCILING, s.get(key)!!.state)
        assertEquals(Outcome.IGNORED_WITHOUT_GENERATION, outcomes[1])
    }

    @Test fun `T2-06 two legacy executions at the same time keep the state and hold the key`() {
        val (s, outcomes) = run(ev(CLEARED, "wf-1", 2000), ev(RECONCILING_FAILED, "wf-2", 2000))
        val now = s.get(key)!!
        assertEquals(CLEARED, now.state)
        assertEquals("wf-1", now.runId)
        assertTrue(now.orderUnknown)
        assertTrue(now.holdReconciliation)
        assertEquals(Outcome.ORDER_UNKNOWN, outcomes[1])

        // A later, clearly ordered execution settles the order.
        s.put(key, ev(RECONCILING, "wf-3", 2500))
        assertFalse(s.get(key)!!.orderUnknown)
        assertFalse(s.get(key)!!.holdReconciliation)
    }

    @Test fun `T2-06 legacy executions at different times keep the later one in either order`() {
        val older = ev(CLEARED, "wf-1", 1000)
        val newer = ev(RECONCILING, "wf-2", 2000)
        assertEquals("wf-2", run(older, newer).first.get(key)!!.runId)
        assertEquals("wf-2", run(newer, older).first.get(key)!!.runId)
    }

    @Test fun `T2-07 a terminal event without progress is accepted and the late progress ignored`() {
        val (s, outcomes) = run(ev(CLEARED, "wf-1", 2000, gen = 1), ev(RECONCILING, "wf-1", 1500, gen = 1))
        assertEquals(CLEARED, s.get(key)!!.state)
        assertEquals(listOf(Outcome.APPLIED, Outcome.IGNORED_PROGRESS_AFTER_TERMINAL), outcomes)
    }

    @Test fun `an unresolved conflict stays held when a newer execution takes the key`() {
        val (s, _) = run(ev(CLEARED, "wf-1", 2000, gen = 1, id = "c"), ev(RECONCILING_FAILED, "wf-1", 2001, gen = 1, id = "f"),
            ev(RECONCILING, "wf-1", 3000, gen = 2, id = "n"))
        val now = s.get(key)!!
        assertEquals(RECONCILING, now.state)
        assertTrue(now.holdReconciliation)
        assertNotNull(now.conflict)
        assertEquals(ResolveResult.RESOLVED, s.resolve(key, now.conflict!!.conflictId,
            ConflictResolution("operator-1", 5000, CLEARED, listOf("c"), "")))
        assertEquals(RECONCILING, s.get(key)!!.state)   // the newer execution's state is kept
        assertFalse(s.get(key)!!.holdReconciliation)
    }

    @Test fun `repeated and shuffled input of one execution ends the same`() {
        val events = listOf(ev(RECONCILING, "wf-1", 1000, gen = 4, id = "p"), ev(CLEARED, "wf-1", 1200, gen = 4, id = "c"))
        for (order in listOf(events, events.reversed(), events + events, events.reversed() + events)) {
            val (s, _) = run(*order.toTypedArray())
            assertEquals(CLEARED, s.get(key)!!.state)
            assertNull(s.get(key)!!.conflict)
            // Progress first: progress then the terminal apply. Terminal first: only it applies.
            val expectedApplied = if (order.first().state == RECONCILING) 2 else 1
            assertEquals(expectedApplied, s.counts(key).applied)
            assertEquals(order.size - expectedApplied, s.counts(key).duplicate + s.counts(key).ignored)
        }
    }
}
