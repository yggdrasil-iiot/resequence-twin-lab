package com.resequencetwin.control.hermod

import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe side-store of reconciliation annotations keyed by logical setpoint key.
 *
 * Why a side-store: `DriftMonitor.tick()` rebuilds its report from fresh, immutable
 * [com.resequencetwin.control.drift.SetpointDriftFinding] instances every ~1s, while the subscriber
 * callback runs asynchronously on the Paho thread. Annotating a finding instance directly would be
 * overwritten on the next tick, so annotations live here and are merged into findings in `tick()`.
 */
class ReconciliationStore {
    private val byKey = ConcurrentHashMap<String, ReconciliationAnnotation>()
    /** Keeps the annotation with the later event time. hermod's events can arrive out of order (a resend
     *  after a broker outage, or two runs touching one key), and an older event must not replace the
     *  outcome of a newer one. */
    fun put(logicalKey: String, ann: ReconciliationAnnotation) {
        byKey.merge(logicalKey, ann) { old, new -> if (new.atMillis >= old.atMillis) new else old }
    }
    fun get(logicalKey: String): ReconciliationAnnotation? = byKey[logicalKey]
}
