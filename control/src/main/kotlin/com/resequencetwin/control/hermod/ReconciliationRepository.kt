package com.resequencetwin.control.hermod

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.resequencetwin.control.hermod.ReconciliationStore.Counts
import com.resequencetwin.control.hermod.ReconciliationStore.ResolveResult
import com.resequencetwin.control.hermod.ReconciliationTransition.Outcome
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.concurrent.ConcurrentHashMap

/**
 * Persistent reconciliation state (SQLite, one twin instance; a database shared by several instances is out of
 * scope). Rows are keyed by the stream's four identifiers ([StreamScope]) plus the logical key, and every event
 * goes through the T2 rule ([ReconciliationTransition]).
 *
 * One event is one transaction: all its keys, its `eventId` (and position), the counters and the recovery cursor
 * commit together or not at all, so a stop at any point leaves either none of the event or all of it.
 *
 * The cursor is the stream position up to which every event has been applied. An MQTT event moves it only when it
 * is the next position; a later one is recorded with its position and the cursor stays behind the gap until the
 * recovery API fills it. An event the API returns that was already applied moves the cursor without being applied
 * again. [failpoint] is called between statements with a label (`apply:after-key:<n>`, `apply:before-commit`,
 * `apply:after-commit`, `snapshot:before-commit`); tests throw from it to simulate a stop.
 */
class ReconciliationRepository private constructor(
    private val conn: Connection,
    private val failpoint: (String) -> Unit,
) : ReconciliationReader, AutoCloseable {

    enum class EventOutcome { APPLIED, DUPLICATE }

    /** What one event did: per-key T2 outcomes (empty for a duplicate), and the cursor after it. */
    data class ApplyResult(
        val outcome: EventOutcome,
        val keys: Map<String, Outcome>,
        val cursor: Long,
        val highestPosition: Long,
    ) {
        /** An event above the cursor is applied, so at least one position below it is missing. */
        val gapAhead: Boolean get() = highestPosition > cursor
    }

    /** Per-stream tally. A duplicate is any delivery of an already applied `eventId`, by MQTT or by the API. */
    data class StreamCounts(val eventsApplied: Long, val eventsDuplicate: Long, val snapshotsRestored: Long)

    /** State of the recovery passes of one stream, kept in memory: a restart begins with a pending pass. */
    data class RecoveryProgress(val state: State, val lastError: String? = null, val lastCompletedAt: Long? = null) {
        enum class State { PENDING, RUNNING, COMPLETE, FAILED }
    }

    private val json = jacksonObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    private val scopes = HashMap<StreamScope, Registered>()
    private val progress = ConcurrentHashMap<StreamScope, RecoveryProgress>()

    private data class Registered(val id: Long, val streamId: String?)

    /**
     * Binds [binding]'s stream to its scope. A scope already bound to another stream, or a stream already bound to
     * another scope, is refused: one stream is one publisher, group, edge and equipment.
     */
    @Synchronized
    fun register(binding: StreamBinding) {
        val s = binding.scope
        tx {
            val existing = query("SELECT scope_id, stream_id FROM recon_stream WHERE publisher=? AND grp=? AND edge=? AND equipment=?",
                s.publisher, s.group, s.edge, s.equipmentRef) { Registered(it.getLong(1), it.getString(2)) }.firstOrNull()
            if (existing != null) {
                check(existing.streamId == binding.streamId) {
                    "scope $s is registered to stream ${existing.streamId}, not ${binding.streamId}"
                }
                scopes[s] = existing
            } else {
                if (binding.streamId != null) {
                    val other = query("SELECT publisher, grp, edge, equipment FROM recon_stream WHERE stream_id=?", binding.streamId) {
                        StreamScope(it.getString(1), it.getString(2), it.getString(3), it.getString(4))
                    }.firstOrNull()
                    check(other == null) { "stream ${binding.streamId} is registered to $other, not $s" }
                }
                update("INSERT INTO recon_stream (publisher, grp, edge, equipment, stream_id) VALUES (?, ?, ?, ?, ?)",
                    s.publisher, s.group, s.edge, s.equipmentRef, binding.streamId)
                val id = query("SELECT scope_id FROM recon_stream WHERE publisher=? AND grp=? AND edge=? AND equipment=?",
                    s.publisher, s.group, s.edge, s.equipmentRef) { it.getLong(1) }.single()
                scopes[s] = Registered(id, binding.streamId)
            }
        }
    }

    /** The registered stream id of [scope]; null for a scope registered without a stream. */
    @Synchronized
    fun streamOf(scope: StreamScope): String? = reg(scope).streamId

    /**
     * Applies one whole event to [scope] in one transaction. A known `eventId` is a duplicate: no key changes. An
     * event from the recovery API must be the next position (any position when the cursor is still 0, since the
     * stream's first position is its first ledger row) and moves the cursor to it, applied or not.
     */
    @Synchronized
    fun apply(scope: StreamScope, ev: GovernanceEventMessage): ApplyResult {
        val r = reg(scope)
        return tx(commitLabel = "apply") {
            var cursor = cursorOf(r.id)
            val fromApi = ev.source != EventSource.MQTT
            val known = ev.eventId != null && exists("SELECT 1 FROM recon_event WHERE scope_id=? AND event_id=?", r.id, ev.eventId)
            if (fromApi) {
                val p = checkNotNull(ev.position) { "recovery API event ${ev.eventId} has no position" }
                // An event the cursor already passed (it moved over positions MQTT had applied) must be one of those.
                check(p > cursor || known) { "recovery API returned unapplied position $p at or below the cursor $cursor" }
                check(p <= cursor || cursor == 0L || p == cursor + 1) { "recovery API skipped positions ${cursor + 1}..${p - 1}" }
            }
            val outcome: EventOutcome
            val keys: Map<String, Outcome>
            if (known) {
                for (k in ev.keys) update("UPDATE recon_key SET duplicate = duplicate + 1 WHERE scope_id=? AND logical_key=?", r.id, k)
                update("UPDATE recon_stream SET events_duplicate = events_duplicate + 1 WHERE scope_id=?", r.id)
                outcome = EventOutcome.DUPLICATE
                keys = emptyMap()
            } else {
                val out = LinkedHashMap<String, Outcome>()
                ev.keys.forEachIndexed { i, k ->
                    out[k] = applyKey(r.id, k, ev.annotation(k))
                    failpoint("apply:after-key:${i + 1}")
                }
                if (ev.eventId != null) {
                    update("INSERT INTO recon_event (scope_id, event_id, position, source) VALUES (?, ?, ?, ?)",
                        r.id, ev.eventId, ev.position, ev.source.name)
                }
                update("UPDATE recon_stream SET events_applied = events_applied + 1 WHERE scope_id=?", r.id)
                outcome = EventOutcome.APPLIED
                keys = out
            }
            val p = ev.position
            if (p != null && (fromApi || p == cursor + 1)) cursor = maxOf(cursor, p)
            cursor = advance(r.id, cursor)
            ApplyResult(outcome, keys, cursor, highestOf(r.id))
        }
    }

    /**
     * Moves the cursor past an API event the twin does not apply (a type it does not map), under the same position
     * rule as [apply].
     */
    @Synchronized
    fun acknowledge(scope: StreamScope, position: Long, eventId: String?) {
        val r = reg(scope)
        tx {
            val cursor = cursorOf(r.id)
            if (position <= cursor) return@tx                       // already passed over
            check(cursor == 0L || position == cursor + 1) { "recovery API skipped positions ${cursor + 1}..${position - 1}" }
            if (eventId != null) {
                update("INSERT OR IGNORE INTO recon_event (scope_id, event_id, position, source) VALUES (?, ?, ?, ?)",
                    r.id, eventId, position, EventSource.RECOVERY_API.name)
            }
            advance(r.id, position)
        }
    }

    /**
     * Restores [scope] from a recovery API snapshot: each key gets its listed event through the T2 rule, the
     * events are recorded as applied, and the cursor moves to the snapshot's position. Used when the cursor has
     * expired (`410`).
     */
    @Synchronized
    fun restoreSnapshot(scope: StreamScope, position: Long, keys: List<Pair<String, GovernanceEventMessage>>) {
        val r = reg(scope)
        tx(commitLabel = "snapshot") {
            for ((k, ev) in keys) {
                applyKey(r.id, k, ev.annotation(k))
                if (ev.eventId != null) {
                    update("INSERT OR IGNORE INTO recon_event (scope_id, event_id, position, source) VALUES (?, ?, ?, ?)",
                        r.id, ev.eventId, ev.position, EventSource.SNAPSHOT.name)
                }
            }
            val cursor = advance(r.id, maxOf(cursorOf(r.id), position))
            update("UPDATE recon_stream SET snapshots_restored = snapshots_restored + 1 WHERE scope_id=?", r.id)
            setCursor(r.id, cursor)
        }
    }

    @Synchronized
    override fun get(key: ScopedKey): ReconciliationAnnotation? {
        val r = scopes[key.scope] ?: return null
        return query("SELECT annotation FROM recon_key WHERE scope_id=? AND logical_key=?", r.id, key.logicalKey) {
            json.readValue<ReconciliationAnnotation>(it.getString(1))
        }.firstOrNull()
    }

    /** Every key of [scope] and its annotation. */
    @Synchronized
    fun keys(scope: StreamScope): Map<String, ReconciliationAnnotation> =
        query("SELECT logical_key, annotation FROM recon_key WHERE scope_id=? ORDER BY logical_key", reg(scope).id) {
            it.getString(1) to json.readValue<ReconciliationAnnotation>(it.getString(2))
        }.toMap()

    @Synchronized
    fun counts(key: ScopedKey): Counts = query(
        "SELECT applied, duplicate, ignored, conflicts FROM recon_key WHERE scope_id=? AND logical_key=?",
        reg(key.scope).id, key.logicalKey,
    ) { Counts(it.getInt(1), it.getInt(2), it.getInt(3), it.getInt(4)) }.firstOrNull() ?: Counts()

    @Synchronized
    fun streamCounts(scope: StreamScope): StreamCounts =
        query("SELECT events_applied, events_duplicate, snapshots_restored FROM recon_stream WHERE scope_id=?", reg(scope).id) {
            StreamCounts(it.getLong(1), it.getLong(2), it.getLong(3))
        }.single()

    @Synchronized
    fun cursor(scope: StreamScope): Long = cursorOf(reg(scope).id)

    @Synchronized
    fun highestPosition(scope: StreamScope): Long = highestOf(reg(scope).id)

    /** Whether [eventId] has been applied to [scope]. */
    @Synchronized
    fun applied(scope: StreamScope, eventId: String): Boolean =
        exists("SELECT 1 FROM recon_event WHERE scope_id=? AND event_id=?", reg(scope).id, eventId)

    /** Marks every open conflict of [scope] ledger-checked (see [ReconciliationStore.markConflictsLedgerChecked]). */
    @Synchronized
    fun markConflictsLedgerChecked(scope: StreamScope): Int {
        val id = reg(scope).id
        return tx {
            var n = 0
            val rows = query("SELECT logical_key, annotation FROM recon_key WHERE scope_id=?", id) {
                it.getString(1) to json.readValue<ReconciliationAnnotation>(it.getString(2))
            }
            for ((k, a) in rows) {
                val checked = ReconciliationTransition.ledgerChecked(a) ?: continue
                update("UPDATE recon_key SET annotation=? WHERE scope_id=? AND logical_key=?", json.writeValueAsString(checked), id, k)
                n++
            }
            n
        }
    }

    /** Records the R01 D11 resolution of an open conflict (see [ReconciliationStore.resolve]). */
    @Synchronized
    fun resolve(key: ScopedKey, conflictId: String, resolution: ConflictResolution): ResolveResult {
        val id = reg(key.scope).id
        return tx {
            val cur = query("SELECT annotation FROM recon_key WHERE scope_id=? AND logical_key=?", id, key.logicalKey) {
                json.readValue<ReconciliationAnnotation>(it.getString(1))
            }.firstOrNull() ?: return@tx ResolveResult.UNKNOWN_CONFLICT
            val (result, resolved) = ReconciliationTransition.resolve(cur, conflictId, resolution)
            if (resolved != null) {
                update("UPDATE recon_key SET annotation=? WHERE scope_id=? AND logical_key=?",
                    json.writeValueAsString(resolved), id, key.logicalKey)
            }
            result
        }
    }

    /** Set by the recovery coordinator; a scope without progress is not recovered from the API. */
    fun updateRecovery(scope: StreamScope, f: (RecoveryProgress?) -> RecoveryProgress) {
        progress.compute(scope) { _, cur -> f(cur) }
    }

    override fun recoveryStatus(scope: StreamScope): GovernanceRecoveryStatus? {
        val p = progress[scope] ?: return null
        val (streamId, cursor, highest) = synchronized(this) {
            val r = scopes[scope] ?: return null
            Triple(r.streamId ?: return null, cursorOf(r.id), highestOf(r.id))
        }
        return GovernanceRecoveryStatus(
            streamId = streamId,
            recovering = p.state != RecoveryProgress.State.COMPLETE || highest > cursor,
            cursor = cursor, highestPosition = highest,
            lastError = p.lastError, lastCompletedAt = p.lastCompletedAt,
        )
    }

    @Synchronized
    override fun close() = conn.close()

    // ---- internals ----

    private fun reg(scope: StreamScope): Registered = checkNotNull(scopes[scope]) { "scope $scope is not registered" }

    private fun applyKey(scopeId: Long, key: String, ann: ReconciliationAnnotation): Outcome {
        val row = query("SELECT annotation, applied, duplicate, ignored, conflicts FROM recon_key WHERE scope_id=? AND logical_key=?",
            scopeId, key) { json.readValue<ReconciliationAnnotation>(it.getString(1)) to Counts(it.getInt(2), it.getInt(3), it.getInt(4), it.getInt(5)) }
            .firstOrNull()
        val seen = ann.eventId?.takeIf {
            exists("SELECT 1 FROM recon_key_event WHERE scope_id=? AND logical_key=? AND event_id=?", scopeId, key, it)
        }?.let { setOf(it) } ?: emptySet()
        val step = ReconciliationTransition.next(key, row?.first, seen, ann)
        val c = (row?.second ?: Counts()).after(step.outcome)
        update("""INSERT INTO recon_key (scope_id, logical_key, annotation, applied, duplicate, ignored, conflicts)
                  VALUES (?, ?, ?, ?, ?, ?, ?)
                  ON CONFLICT (scope_id, logical_key) DO UPDATE SET annotation=excluded.annotation, applied=excluded.applied,
                  duplicate=excluded.duplicate, ignored=excluded.ignored, conflicts=excluded.conflicts""",
            scopeId, key, json.writeValueAsString(step.annotation), c.applied, c.duplicate, c.ignored, c.conflicts)
        if (ann.eventId != null) {
            update("INSERT OR IGNORE INTO recon_key_event (scope_id, logical_key, event_id) VALUES (?, ?, ?)", scopeId, key, ann.eventId)
        }
        return step.outcome
    }

    private fun cursorOf(scopeId: Long): Long =
        query("SELECT cursor FROM recon_stream WHERE scope_id=?", scopeId) { it.getLong(1) }.single()

    private fun highestOf(scopeId: Long): Long =
        query("SELECT COALESCE(MAX(position), 0) FROM recon_event WHERE scope_id=?", scopeId) { it.getLong(1) }.single()

    private fun setCursor(scopeId: Long, cursor: Long) = update("UPDATE recon_stream SET cursor=? WHERE scope_id=?", cursor, scopeId)

    /** Moves the cursor over positions already applied right after it, and stores it. */
    private fun advance(scopeId: Long, from: Long): Long {
        var c = from
        while (exists("SELECT 1 FROM recon_event WHERE scope_id=? AND position=?", scopeId, c + 1)) c++
        setCursor(scopeId, c)
        return c
    }

    private fun <T> tx(commitLabel: String? = null, block: () -> T): T {
        val result = try {
            val r = block()
            if (commitLabel != null) failpoint("$commitLabel:before-commit")
            conn.commit()
            r
        } catch (e: Throwable) {
            try { conn.rollback() } catch (_: Exception) {}
            throw e
        }
        if (commitLabel != null) failpoint("$commitLabel:after-commit")
        return result
    }

    private fun bind(st: PreparedStatement, args: Array<out Any?>) = args.forEachIndexed { i, a ->
        when (a) {
            null -> st.setObject(i + 1, null)
            is Long -> st.setLong(i + 1, a)
            is Int -> st.setInt(i + 1, a)
            else -> st.setString(i + 1, a.toString())
        }
    }

    private fun <T> query(sql: String, vararg args: Any?, row: (ResultSet) -> T): List<T> =
        conn.prepareStatement(sql).use { st ->
            bind(st, args)
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(row(rs)) } }
        }

    private fun exists(sql: String, vararg args: Any?): Boolean = query(sql, *args) { true }.isNotEmpty()

    private fun update(sql: String, vararg args: Any?): Int = conn.prepareStatement(sql).use { st -> bind(st, args); st.executeUpdate() }

    companion object {
        private val SCHEMA = listOf(
            """CREATE TABLE IF NOT EXISTS recon_stream (
                 scope_id INTEGER PRIMARY KEY AUTOINCREMENT,
                 publisher TEXT NOT NULL, grp TEXT NOT NULL, edge TEXT NOT NULL, equipment TEXT NOT NULL,
                 stream_id TEXT UNIQUE,
                 cursor INTEGER NOT NULL DEFAULT 0,
                 events_applied INTEGER NOT NULL DEFAULT 0,
                 events_duplicate INTEGER NOT NULL DEFAULT 0,
                 snapshots_restored INTEGER NOT NULL DEFAULT 0,
                 UNIQUE (publisher, grp, edge, equipment))""",
            """CREATE TABLE IF NOT EXISTS recon_key (
                 scope_id INTEGER NOT NULL REFERENCES recon_stream (scope_id),
                 logical_key TEXT NOT NULL,
                 annotation TEXT NOT NULL,
                 applied INTEGER NOT NULL, duplicate INTEGER NOT NULL, ignored INTEGER NOT NULL, conflicts INTEGER NOT NULL,
                 PRIMARY KEY (scope_id, logical_key))""",
            """CREATE TABLE IF NOT EXISTS recon_key_event (
                 scope_id INTEGER NOT NULL REFERENCES recon_stream (scope_id),
                 logical_key TEXT NOT NULL, event_id TEXT NOT NULL,
                 PRIMARY KEY (scope_id, logical_key, event_id))""",
            """CREATE TABLE IF NOT EXISTS recon_event (
                 scope_id INTEGER NOT NULL REFERENCES recon_stream (scope_id),
                 event_id TEXT NOT NULL, position INTEGER, source TEXT NOT NULL,
                 PRIMARY KEY (scope_id, event_id))""",
            "CREATE UNIQUE INDEX IF NOT EXISTS recon_event_position ON recon_event (scope_id, position) WHERE position IS NOT NULL",
        )

        /** Opens (and creates) the database file. [failpoint] is a test hook; production passes nothing. */
        fun open(file: Path, failpoint: (String) -> Unit = {}): ReconciliationRepository {
            file.toAbsolutePath().parent?.let { Files.createDirectories(it) }
            val conn = DriverManager.getConnection("jdbc:sqlite:${file.toAbsolutePath()}")
            try {
                conn.createStatement().use { st ->
                    st.execute("PRAGMA busy_timeout=5000")
                    st.execute("PRAGMA journal_mode=WAL")
                    st.execute("PRAGMA synchronous=FULL")
                    st.execute("PRAGMA foreign_keys=ON")
                }
                conn.autoCommit = false
                conn.createStatement().use { st -> SCHEMA.forEach { st.execute(it) } }
                conn.commit()
            } catch (e: Exception) {
                conn.close()
                throw e
            }
            return ReconciliationRepository(conn, failpoint)
        }
    }
}
