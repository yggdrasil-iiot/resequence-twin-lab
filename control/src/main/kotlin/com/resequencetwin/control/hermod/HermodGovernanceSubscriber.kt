package com.resequencetwin.control.hermod

import org.eclipse.tahu.message.SparkplugBPayloadDecoder
import org.slf4j.LoggerFactory

/**
 * Genuine Sparkplug B **host** consumer of hermod's governance Edge Node.
 *
 * Host semantics: NDATA is not acted on until an NBIRTH has been observed for the node (a host must
 * not act on data before the birth that declares the metric set). An NDEATH carrying the current
 * session's `bdSeq` ends the session; an NDEATH from an older session is ignored. NDATA that arrives
 * with no live session is held (up to [MAX_HELD], oldest dropped first) and applied after the next
 * NBIRTH, and asks hermod for that birth through [requestRebirth] (`Node Control/Rebirth`), at most
 * once per [rebirthIntervalMs]. [onSubscribed] asks for it too: an NBIRTH is not retained, so one published
 * before the broker accepted this subscription is never delivered here. Holding matters after a broker restart: hermod resends the events it
 * could not deliver, and they can reach the twin before the NBIRTH it re-subscribed too late to see. When more
 * than [MAX_HELD] are held the oldest is dropped, and a rebirth and a recovery pass are requested. A sequence gap
 * inside a live session is logged, a recovery pass is requested, and the NDATA still applied: every hermod NDATA
 * carries the whole outcome of one run, so a gap loses that one message but does not make the next one wrong.
 *
 * On each valid NDATA the whole event (header, R01 fields and every `Setpoint/<key>` with its value) goes to
 * [onEvent] once. The event's `Governance/Stream` (null for a hermod run without a stream) must equal the
 * [binding]'s stream id and the topic's group and edge must be the binding's; anything else is quarantined: counted,
 * logged and not applied.
 *
 * [requestRecovery] and [requestRebirth] must only queue work: they run on the MQTT callback thread, which must
 * never wait for an HTTP response.
 *
 * Kept pure/injected: [onMessage] is both the Paho message target and the unit-test seam, so the
 * lifecycle needs no live broker.
 */
class HermodGovernanceSubscriber(
    private val binding: StreamBinding,
    private val requestRebirth: () -> Unit = {},
    private val requestRecovery: (RecoveryReason) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val rebirthIntervalMs: Long = 5_000,
    private val onEvent: (GovernanceEventMessage) -> Unit,
) {
    private val log = LoggerFactory.getLogger(HermodGovernanceSubscriber::class.java)
    private var birthSeen = false
    private var bdSeq: Long? = null          // session id from the NBIRTH being followed
    private var nextSeq = 0L                 // expected NDATA sequence number
    private var lastRebirthAt: Long? = null
    private val held = ArrayDeque<ByteArray>()   // NDATA received with no live session
    /** Sequence gaps seen in live sessions (each one is a hermod NDATA this twin did not receive). */
    @Volatile var gaps = 0L
        private set
    /** Held NDATA dropped because more than [MAX_HELD] were waiting for a birth. */
    @Volatile var heldOverflows = 0L
        private set
    /** NDATA not applied because its stream or topic did not match the binding. */
    @Volatile var quarantined = 0L
        private set
    @Volatile var lastQuarantine: String? = null
        private set

    /** Paho callback target + test seam. `topic` = `spBv1.0/{group}/{KIND}/{edge}`. */
    @Synchronized
    fun onMessage(topic: String, bytes: ByteArray) {
        try {
            // {group}/{KIND}/{edge} after the "spBv1.0/" prefix: KIND at index 1, edge at index 2.
            val parts = topic.substringAfter("spBv1.0/").split("/")
            val kind = parts.getOrNull(1) ?: return
            if (parts.getOrNull(0) != binding.scope.group || parts.getOrNull(2) != binding.scope.edge) {
                if (kind == "NDATA") quarantine("topic $topic is not ${binding.scope.group}/${binding.scope.edge}")
                return                                                   // defensive: not this binding's node
            }
            when (kind) {
                "NBIRTH" -> {
                    val p = SparkplugBPayloadDecoder().buildFromByteArray(bytes, null)
                    bdSeq = bdSeqOf(p)
                    nextSeq = ((p.seq ?: 0L) + 1) % 256
                    birthSeen = true
                    log.info("hermod NBIRTH received (bdSeq={}) — host ready", bdSeq)
                    applyHeld()
                }
                "NDEATH" -> {
                    val dead = bdSeqOf(SparkplugBPayloadDecoder().buildFromByteArray(bytes, null))
                    if (birthSeen && (bdSeq == null || dead == null || dead == bdSeq)) {
                        birthSeen = false
                        log.warn("hermod NDEATH (bdSeq={}) — session ended, waiting for NBIRTH", dead)
                    }
                }
                "NDATA" ->
                    if (birthSeen) applyNdata(bytes)          // hold NDATA until NBIRTH (host rule)
                    else {
                        if (held.size == MAX_HELD) {
                            held.removeFirst()
                            heldOverflows++
                            log.warn("hermod NDATA hold limit {} exceeded — oldest dropped, recovery requested", MAX_HELD)
                            recover(RecoveryReason.HOLD_OVERFLOW)
                        }
                        held.addLast(bytes)
                        log.warn("hermod NDATA held — no live NBIRTH session yet ({} held)", held.size)
                        maybeRequestRebirth()
                    }
            }
        } catch (e: Exception) {
            // A malformed payload must never propagate into the Paho callback thread — Paho would tear
            // down the connection (and, with a retained bad message + auto-reconnect, loop). Log and drop,
            // mirroring hermod's SparkplugEdgeSession.onNcmd.
            log.warn("dropping bad hermod governance message on {}: {}", topic, e.toString())
        }
    }

    /**
     * The broker accepted the subscription, for the first time or after a lost connection. What was published before
     * is gone, so no session is followed until the next NBIRTH, and one is requested at once. If hermod is not
     * connected yet the request reaches nobody, and its own NBIRTH then arrives on this subscription.
     */
    @Synchronized
    fun onSubscribed() {
        birthSeen = false
        lastRebirthAt = null
        maybeRequestRebirth()
    }

    private fun bdSeqOf(p: org.eclipse.tahu.message.model.SparkplugBPayload): Long? =
        (p.metrics?.firstOrNull { it.name == "bdSeq" }?.value as? Number)?.toLong()

    /** Applies the NDATA held before this birth. Their sequence numbers belong to an earlier session,
     *  so they are not checked; the store's transition rule orders them against newer events. */
    private fun applyHeld() {
        while (held.isNotEmpty()) {
            val bytes = held.removeFirst()
            try { applyEvent(SparkplugBPayloadDecoder().buildFromByteArray(bytes, null)) }
            catch (e: Exception) { log.warn("dropping bad held hermod message: {}", e.toString()) }
        }
    }

    private fun recover(reason: RecoveryReason) {
        try { requestRecovery(reason) }
        catch (e: Exception) { log.warn("hermod recovery request ({}) failed: {}", reason, e.toString()) }
    }

    private fun quarantine(why: String) {
        quarantined++
        lastQuarantine = why
        log.warn("hermod governance event quarantined: {}", why)
    }

    private fun maybeRequestRebirth() {
        val t = now()
        val last = lastRebirthAt
        if (last != null && t - last < rebirthIntervalMs) return
        lastRebirthAt = t
        try { requestRebirth(); log.info("hermod rebirth requested") }
        catch (e: Exception) { log.warn("hermod rebirth request failed: {}", e.toString()) }
    }

    private fun applyNdata(bytes: ByteArray) {
        val p = SparkplugBPayloadDecoder().buildFromByteArray(bytes, null)
        val seq = p.seq
        if (seq != null) {
            if (seq != nextSeq) {
                gaps++
                log.warn("hermod NDATA sequence gap: expected {} got {} — a governance event was not received", nextSeq, seq)
                recover(RecoveryReason.SEQ_GAP)
            }
            nextSeq = (seq + 1) % 256
        }
        applyEvent(p)
    }

    private fun applyEvent(p: org.eclipse.tahu.message.model.SparkplugBPayload) {
        val byName = p.metrics.associateBy { it.name }
        val type = byName["Governance/LastEventType"]?.value as? String ?: return
        val runId = byName["Governance/LastRunId"]?.value as? String ?: return
        val at = (byName["Governance/LastEventTimestamp"]?.value as? Number)?.toLong() ?: 0L
        val state = GovernanceEventMessage.stateOf(type) ?: return
        // R01 metrics (D7); absent or null on a hermod that does not send them, and then the run id and time decide.
        val stream = byName["Governance/Stream"]?.value as? String
        val ev = GovernanceEventMessage(
            stream = stream,
            eventId = byName["Governance/EventId"]?.value as? String,
            position = (byName["Governance/Position"]?.value as? Number)?.toLong(),
            state = state, runId = runId, atMillis = at,
            executionInstanceId = byName["Governance/ExecutionInstanceId"]?.value as? String,
            runGeneration = (byName["Governance/RunGeneration"]?.value as? Number)?.toLong(),
            nodes = p.metrics.filter { it.name.startsWith("Setpoint/") }
                .map { GovernedValue(it.name.removePrefix("Setpoint/"), (it.value as? Number)?.toDouble()) },
            source = EventSource.MQTT,
        )
        if (stream != binding.streamId) {
            quarantine("event ${ev.eventId} names stream $stream, the binding is ${binding.streamId}")
            return
        }
        log.info("hermod NDATA received: type={} state={} runId={} generation={} position={} setpoints={}",
            type, state, runId, ev.runGeneration, ev.position, ev.keys)
        onEvent(ev)
    }

    companion object {
        /** NDATA held while no session is live; hermod resends at most 100 events per sweep. */
        const val MAX_HELD = 256
    }
}
