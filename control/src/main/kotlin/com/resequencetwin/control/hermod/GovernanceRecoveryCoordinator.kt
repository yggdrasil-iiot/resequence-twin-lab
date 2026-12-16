package com.resequencetwin.control.hermod

import com.resequencetwin.control.hermod.ReconciliationRepository.RecoveryProgress
import com.resequencetwin.control.hermod.ReconciliationRepository.RecoveryProgress.State
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Why a recovery pass was asked for. All but [PERIODIC] mean events may have been missed. */
enum class RecoveryReason(val signalsLoss: Boolean) {
    STARTUP(true), CONNECTED(true), RECONNECT(true), SEQ_GAP(true), HOLD_OVERFLOW(true), POSITION_GAP(true),
    APPLY_FAILED(true), PERIODIC(false),
}

/**
 * Recovers one stream from hermod's H3 recovery API into the [ReconciliationRepository].
 *
 * [request] never calls HTTP: it queues one pass on [executor] and returns, so it is safe from the MQTT callback.
 * Requests that arrive while a pass is queued and not yet started join it (one queued pass per stream); a request
 * while a pass runs queues one more, which reads what arrived meanwhile.
 *
 * A pass reads `events?after=<cursor>` page by page until `hasMore` is false, applying each event in its own
 * transaction. A `410` (cursor expired; not returned by H3 v1) restores from the snapshot and continues from its
 * position. Any other failure leaves the stream recovering, and the stored state stays the last committed one.
 */
class GovernanceRecoveryCoordinator(
    private val binding: StreamBinding,
    private val repo: ReconciliationRepository,
    private val client: GovernanceRecoveryClient,
    private val executor: Executor,
    private val pageSize: Int = 100,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val log = LoggerFactory.getLogger(GovernanceRecoveryCoordinator::class.java)
    private val streamId = requireNotNull(binding.streamId) { "a stream without a stream id is not served by the recovery API" }
    private val scope = binding.scope
    private val queued = AtomicBoolean(false)
    private val lossSincePassStart = AtomicBoolean(false)
    private val passLock = Any()

    /** Every reason asked for, in order (for tests and diagnostics). */
    val reasons = ConcurrentLinkedQueue<RecoveryReason>()
    val requested = AtomicLong()
    /** Requests that joined a pass already queued. */
    val coalesced = AtomicLong()
    val passes = AtomicLong()
    /** Events or answers from the API for another stream; each fails its pass. */
    val quarantined = AtomicLong()

    init {
        require(pageSize in 1..500) { "page size $pageSize is outside the API's 1..500" }
        repo.updateRecovery(scope) { RecoveryProgress(State.PENDING, "no recovery pass yet") }
    }

    /** Queues a pass unless one is already queued. Returns true when this call queued it. */
    fun request(reason: RecoveryReason): Boolean {
        requested.incrementAndGet()
        reasons.add(reason)
        if (reason.signalsLoss) {
            lossSincePassStart.set(true)
            repo.updateRecovery(scope) { cur ->
                val c = cur ?: RecoveryProgress(State.PENDING)
                if (c.state == State.RUNNING) c else c.copy(state = State.PENDING)
            }
        }
        if (!queued.compareAndSet(false, true)) {
            coalesced.incrementAndGet()
            return false
        }
        try {
            executor.execute {
                queued.set(false)
                recoverNow()
            }
        } catch (e: RejectedExecutionException) {
            queued.set(false)
            log.warn("hermod recovery for {} not queued: executor stopped", streamId)
            return false
        }
        return true
    }

    /** Runs one pass on the calling thread. Returns true when it read the stream to its end. */
    fun recoverNow(): Boolean = synchronized(passLock) {
        lossSincePassStart.set(false)
        passes.incrementAndGet()
        repo.updateRecovery(scope) { (it ?: RecoveryProgress(State.PENDING)).copy(state = State.RUNNING) }
        try {
            pass()
            repo.markConflictsLedgerChecked(scope)
            val again = lossSincePassStart.get()
            repo.updateRecovery(scope) { RecoveryProgress(if (again) State.PENDING else State.COMPLETE, null, now()) }
            log.info("hermod recovery of {} complete at position {}", streamId, repo.cursor(scope))
            true
        } catch (e: Exception) {
            val why = describe(e)
            repo.updateRecovery(scope) { (it ?: RecoveryProgress(State.FAILED)).copy(state = State.FAILED, lastError = why) }
            log.warn("hermod recovery of {} incomplete at position {}: {}", streamId, repo.cursor(scope), why)
            false
        }
    }

    private fun pass() {
        var cursor = repo.cursor(scope)
        var restored = false
        while (true) {
            val page = try {
                client.events(streamId, cursor, pageSize)
            } catch (e: GovernanceRecoveryClient.CursorExpired) {
                if (restored) throw e
                restoreFromSnapshot()
                restored = true
                cursor = repo.cursor(scope)
                continue
            }
            sameStream(page.stream)
            for (node in page.events) {
                val ev = GovernanceEventMessage.fromJson(node, EventSource.RECOVERY_API)
                if (ev == null) {
                    // A type the twin does not map still takes a position; acknowledge it so the cursor can pass.
                    val p = node.path("position")
                    check(p.isIntegralNumber) { "recovery API event without a position" }
                    repo.acknowledge(scope, p.asLong(), node.path("eventId").takeIf { it.isTextual }?.asText())
                    continue
                }
                if (ev.stream != null) sameStream(ev.stream)
                repo.apply(scope, ev)
            }
            cursor = repo.cursor(scope)
            // The cursor can pass nextPosition when it moves over positions MQTT had already applied.
            check(cursor >= page.nextPosition) { "recovery API nextPosition ${page.nextPosition} is ahead of the cursor $cursor" }
            if (!page.hasMore) return
            check(page.events.isNotEmpty()) { "recovery API reported more events with an empty page" }
        }
    }

    private fun restoreFromSnapshot() {
        log.warn("hermod recovery cursor of {} expired; restoring from the snapshot", streamId)
        val snap = client.snapshot(streamId)
        sameStream(snap.stream)
        val keys = snap.keys.map { k ->
            val ev = checkNotNull(GovernanceEventMessage.fromJson(k.event, EventSource.SNAPSHOT)) {
                "snapshot event for ${k.logicalKey} has no known type or run id"
            }
            if (ev.stream != null) sameStream(ev.stream)
            k.logicalKey to ev
        }
        repo.restoreSnapshot(scope, snap.position, keys)
    }

    private fun sameStream(answered: String) {
        if (answered == streamId) return
        quarantined.incrementAndGet()
        throw IllegalStateException("recovery API answered for stream '$answered', expected '$streamId'; quarantined")
    }

    private fun describe(e: Exception): String =
        if (e is GovernanceRecoveryClient.RecoveryApiException) e.message ?: e.javaClass.simpleName
        else "${e.javaClass.simpleName}: ${e.message}"
}

/**
 * The subscriber's per-event callback: applies one MQTT event to the repository in one transaction and asks for a
 * recovery pass when the event left a known gap behind it or could not be stored. Never calls HTTP.
 */
class LiveEventSink(
    private val repo: ReconciliationRepository,
    private val scope: StreamScope,
    private val requestRecovery: (RecoveryReason) -> Unit,
) : (GovernanceEventMessage) -> Unit {
    private val log = LoggerFactory.getLogger(LiveEventSink::class.java)

    override fun invoke(ev: GovernanceEventMessage) {
        val result = try {
            repo.apply(scope, ev)
        } catch (e: Exception) {
            log.warn("hermod event {} not stored ({}); recovery requested", ev.eventId, e.toString())
            requestRecovery(RecoveryReason.APPLY_FAILED)
            return
        }
        if (result.gapAhead) requestRecovery(RecoveryReason.POSITION_GAP)
    }
}
