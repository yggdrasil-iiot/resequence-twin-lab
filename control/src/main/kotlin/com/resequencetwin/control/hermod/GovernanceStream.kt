package com.resequencetwin.control.hermod

import com.fasterxml.jackson.databind.JsonNode

/**
 * The four identifiers a governance stream is fixed to: the publisher (the hermod deployment), the Sparkplug
 * group and edge it emits on, and the equipment it governs (R01 D2). Stored state and drift lookups are keyed
 * by these four plus the logical setpoint key, so two equipment with the same logical key never share a row.
 */
data class StreamScope(val publisher: String, val group: String, val edge: String, val equipmentRef: String) {
    init {
        for ((name, v) in listOf("publisher" to publisher, "group" to group, "edge" to edge, "equipmentRef" to equipmentRef))
            require(v.isNotBlank()) { "stream scope: $name is blank" }
    }

    companion object {
        /** The scope of the default `hermod.subscribe.*` settings with no equipment configured. */
        val DEFAULT = StreamScope(publisher = "hermod", group = "Hermod", edge = "Governance", equipmentRef = "-")
    }
}

/**
 * One registered stream. [streamId] is the R01 registry's `streamId`, and null for a hermod that runs without
 * a stream (its events carry no `Governance/Stream` and are not served by the recovery API). One stream maps to
 * exactly one [scope], and one scope to at most one stream.
 */
data class StreamBinding(val streamId: String?, val scope: StreamScope) {
    init { require(streamId == null || streamId.isNotBlank()) { "stream id is blank" } }
}

/** A logical setpoint key within one stream scope. */
data class ScopedKey(val scope: StreamScope, val logicalKey: String)

/** Where a governance event came from. */
enum class EventSource { MQTT, RECOVERY_API, SNAPSHOT }

/** One governed setpoint of an event and the value the event carried for it. */
data class GovernedValue(val logicalKey: String, val value: Double?)

/**
 * One governance event as a whole, from MQTT `NDATA` or from the H3 recovery API. All its keys are applied
 * together; [stream], [eventId] and [position] are the R01 fields and are null on events that do not carry them.
 */
data class GovernanceEventMessage(
    val stream: String?,
    val eventId: String?,
    val position: Long?,
    val state: ReconciliationState,
    val runId: String,
    val atMillis: Long,
    val executionInstanceId: String?,
    val runGeneration: Long?,
    val nodes: List<GovernedValue>,
    val source: EventSource,
) {
    val keys: List<String> get() = nodes.map { it.logicalKey }

    /** The annotation this event gives [logicalKey]. */
    fun annotation(logicalKey: String): ReconciliationAnnotation = ReconciliationAnnotation(
        state, runId, atMillis, executionInstanceId, runGeneration, eventId,
        value = nodes.firstOrNull { it.logicalKey == logicalKey }?.value,
    )

    /** The annotation without a per-key value, for callers that look at the event's header only. */
    val annotation: ReconciliationAnnotation
        get() = ReconciliationAnnotation(state, runId, atMillis, executionInstanceId, runGeneration, eventId)

    companion object {
        /** hermod's `Governance/LastEventType` (and the API's `type`) to the twin's state; null for any other type. */
        fun stateOf(type: String?): ReconciliationState? = when (type) {
            "CONFIRMED" -> ReconciliationState.CLEARED
            "RECON_FAILED" -> ReconciliationState.RECONCILING_FAILED
            "RECONCILING" -> ReconciliationState.RECONCILING
            else -> null
        }

        /**
         * An event body as the H3 recovery API returns it (the stored `GovernanceEvent` JSON). Null when it has no
         * known type or no run id, the same events the MQTT path skips.
         */
        fun fromJson(e: JsonNode, source: EventSource): GovernanceEventMessage? {
            fun text(name: String) = e.path(name).takeIf { it.isTextual }?.asText()
            fun long(name: String) = e.path(name).takeIf { it.isIntegralNumber }?.asLong()
            val state = stateOf(text("type")) ?: return null
            val runId = text("runId") ?: return null
            val nodes = e.path("nodes").mapNotNull { n ->
                val key = n.path("logicalKey").takeIf { it.isTextual }?.asText()?.ifEmpty { null } ?: return@mapNotNull null
                GovernedValue(key, n.path("value").takeIf { it.isNumber }?.asDouble())
            }
            return GovernanceEventMessage(
                stream = text("stream"), eventId = text("eventId"), position = long("position"),
                state = state, runId = runId, atMillis = long("atMillis") ?: 0L,
                executionInstanceId = text("executionInstanceId"), runGeneration = long("runGeneration"),
                nodes = nodes, source = source,
            )
        }
    }
}

/**
 * Where the twin stands on recovering one stream from hermod's recovery API. While [recovering], the stored
 * annotations are the last committed state but events may be missing, so reconciliation is held.
 */
data class GovernanceRecoveryStatus(
    val streamId: String,
    /** True until a recovery pass has read the stream to its end with no known gap behind the cursor. */
    val recovering: Boolean,
    /** The stream position every event up to which has been applied (the recovery cursor). */
    val cursor: Long,
    /** The largest position applied, from MQTT or the API; above [cursor] means a known gap. */
    val highestPosition: Long,
    /** Why the last pass did not complete; null when it did or none has run. Never carries the token. */
    val lastError: String?,
    /** When a pass last read the stream to its end; null when none has. */
    val lastCompletedAt: Long?,
)

/** Read side of the reconciliation state, as [com.resequencetwin.control.drift.DriftMonitor] uses it. */
interface ReconciliationReader {
    fun get(key: ScopedKey): ReconciliationAnnotation?

    /** The recovery status of the stream bound to [scope]; null when that stream is not recovered from the API. */
    fun recoveryStatus(scope: StreamScope): GovernanceRecoveryStatus? = null
}
