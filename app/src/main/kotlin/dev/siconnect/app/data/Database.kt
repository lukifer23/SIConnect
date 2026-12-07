package dev.siconnect.app.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteOpenHelper
import dev.siconnect.core.AgentDirectory
import dev.siconnect.core.AgentGrant
import dev.siconnect.core.Event
import dev.siconnect.core.EventSink
import dev.siconnect.core.RequestRecord
import dev.siconnect.core.RequestState
import dev.siconnect.core.RequestStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

val AppJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

/**
 * Single SQLite database. Migrations are explicit and append-only: add a new `if (old < N)` block,
 * never edit an existing one.
 */
class SIConnectDb(context: Context, name:String = "siconnect.db") : SQLiteOpenHelper(context, name, null, VERSION) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) = onUpgrade(db, 0, VERSION)

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        if (old < 1) {
            db.execSQL("""CREATE TABLE requests (
                request_id TEXT PRIMARY KEY, agent_id TEXT NOT NULL, idempotency_key TEXT,
                capability_id TEXT NOT NULL, state TEXT NOT NULL, created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL, parent_request_id TEXT, json TEXT NOT NULL)""")
            db.execSQL("CREATE UNIQUE INDEX requests_idem ON requests(agent_id, idempotency_key) WHERE idempotency_key IS NOT NULL")
            db.execSQL("CREATE INDEX requests_state ON requests(state)")
            db.execSQL("CREATE INDEX requests_updated ON requests(updated_at)")
            db.execSQL("""CREATE TABLE events (
                seq INTEGER PRIMARY KEY AUTOINCREMENT, event_id TEXT NOT NULL, ts INTEGER NOT NULL,
                event_type TEXT NOT NULL, trace_id TEXT, request_id TEXT, agent_id TEXT,
                capability_id TEXT, execution_status TEXT, error_code TEXT, json TEXT NOT NULL)""")
            db.execSQL("CREATE INDEX events_ts ON events(ts)")
            db.execSQL("CREATE INDEX events_request ON events(request_id)")
            db.execSQL("CREATE INDEX events_trace ON events(trace_id)")
            db.execSQL("""CREATE TABLE agents (
                agent_id TEXT PRIMARY KEY, token_sha256 TEXT NOT NULL, created_at INTEGER NOT NULL,
                last_seen_at INTEGER, json TEXT NOT NULL)""")
            db.execSQL("""CREATE TABLE skills (
                skill_id TEXT PRIMARY KEY, version INTEGER NOT NULL, enabled INTEGER NOT NULL,
                builtin INTEGER NOT NULL, installed_at INTEGER NOT NULL, json TEXT NOT NULL)""")
            db.execSQL("""CREATE TABLE automations (
                automation_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL, next_run_at INTEGER,
                owner TEXT NOT NULL, json TEXT NOT NULL)""")
            db.execSQL("""CREATE TABLE automation_runs (
                run_id TEXT PRIMARY KEY, automation_id TEXT NOT NULL, slot_at INTEGER NOT NULL,
                started_at INTEGER NOT NULL, finished_at INTEGER, state TEXT NOT NULL, json TEXT)""")
            // One run per (automation, scheduled slot): duplicate alarm deliveries cannot double-run.
            db.execSQL("CREATE UNIQUE INDEX automation_runs_slot ON automation_runs(automation_id, slot_at)")
            db.execSQL("""CREATE TABLE reminders (
                reminder_id TEXT PRIMARY KEY, fire_at INTEGER NOT NULL, state TEXT NOT NULL,
                created_by TEXT NOT NULL, json TEXT NOT NULL)""")
            db.execSQL("""CREATE TABLE notifications (
                key TEXT PRIMARY KEY, package_name TEXT NOT NULL, posted_at INTEGER NOT NULL,
                removed_at INTEGER, json TEXT NOT NULL)""")
            db.execSQL("CREATE INDEX notifications_posted ON notifications(posted_at)")
        }
        if (old < 2) {
            db.execSQL("CREATE TABLE request_transitions (seq INTEGER PRIMARY KEY AUTOINCREMENT, request_id TEXT NOT NULL, from_state TEXT, to_state TEXT NOT NULL, ts INTEGER NOT NULL)")
            db.execSQL("CREATE INDEX transitions_request ON request_transitions(request_id)")
            db.execSQL("CREATE TABLE skill_runs (run_id TEXT PRIMARY KEY, state TEXT NOT NULL, revision INTEGER NOT NULL, json TEXT NOT NULL)")
            db.execSQL("CREATE TABLE step_results (run_id TEXT NOT NULL, step_id TEXT NOT NULL, json TEXT NOT NULL, PRIMARY KEY(run_id, step_id))")
        }
        if (old < 3) db.execSQL("ALTER TABLE reminders ADD COLUMN revision INTEGER NOT NULL DEFAULT 0")
        if (old < 4) {
            db.execSQL("CREATE INDEX requests_history ON requests(updated_at DESC,request_id DESC)")
            db.execSQL("CREATE INDEX agents_credential ON agents(token_sha256)")
        }
        if (old < 5) {
            db.execSQL("ALTER TABLE automations ADD COLUMN revision INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE automation_runs ADD COLUMN automation_json TEXT")
            db.execSQL("ALTER TABLE automation_runs ADD COLUMN skill_json TEXT")
            db.execSQL("ALTER TABLE automation_runs ADD COLUMN error_code TEXT")
            db.execSQL("ALTER TABLE automation_runs ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0")
            db.execSQL("CREATE INDEX automation_runs_reconcile ON automation_runs(state,automation_id)")
            db.execSQL("CREATE TABLE ui_lease (singleton INTEGER PRIMARY KEY CHECK(singleton=1), json TEXT NOT NULL)")
        }
        if (old < 6) {
            db.execSQL("CREATE TABLE document_roots (root_id TEXT PRIMARY KEY, tree_uri TEXT NOT NULL UNIQUE, label TEXT NOT NULL, created_at INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE notification_dedup (agent_id TEXT NOT NULL, key_hash TEXT NOT NULL, request_id TEXT NOT NULL, PRIMARY KEY(agent_id,key_hash))")
        }
        if (old < 7) {
            db.execSQL("CREATE TABLE proposals (proposal_id TEXT PRIMARY KEY, agent_id TEXT NOT NULL, idempotency_key TEXT NOT NULL, created_at INTEGER NOT NULL, state TEXT NOT NULL, revision INTEGER NOT NULL, request_id TEXT, json TEXT NOT NULL)")
            db.execSQL("CREATE UNIQUE INDEX proposals_idem ON proposals(agent_id,idempotency_key)")
            db.execSQL("CREATE UNIQUE INDEX proposals_request ON proposals(request_id) WHERE request_id IS NOT NULL")
            db.execSQL("CREATE INDEX proposals_history ON proposals(created_at DESC,proposal_id DESC)")
            db.execSQL("CREATE INDEX proposals_agent_history ON proposals(agent_id,created_at DESC,proposal_id DESC)")
            db.execSQL("CREATE INDEX proposals_state ON proposals(state)")
        }
        if (old < 8) {
            // Additive projection: preserve original proposal JSON and linked execution identities.
            listOf("expires_at INTEGER", "dispatch_expires_at INTEGER", "title TEXT", "summary TEXT",
                "capability_id TEXT", "risk TEXT", "request_state TEXT", "error_code TEXT",
                "verification TEXT", "dispatch_attempt_at INTEGER").forEach {
                db.execSQL("ALTER TABLE proposals ADD COLUMN $it")
            }
            db.rawQuery("SELECT proposal_id,json FROM proposals",null).use {c ->
                while(c.moveToNext()) {
                    val proposal=AppJson.decodeFromString<dev.siconnect.core.ActionProposal>(c.getString(1))
                    db.update("proposals",SqlProposalStore.metadata(proposal),"proposal_id=?",arrayOf(c.getString(0)))
                }
            }
            db.execSQL("CREATE INDEX proposals_expiry ON proposals(state,expires_at,proposal_id)")
            db.execSQL("CREATE INDEX proposals_dispatch ON proposals(state,dispatch_attempt_at)")
        }

        if (old < 9) {
            db.execSQL("CREATE TABLE request_tombstones (request_id TEXT PRIMARY KEY, agent_id TEXT NOT NULL, idempotency_key TEXT, updated_at INTEGER NOT NULL, json TEXT NOT NULL)")
            db.execSQL("CREATE UNIQUE INDEX tombstones_idem ON request_tombstones(agent_id,idempotency_key) WHERE idempotency_key IS NOT NULL")
            db.execSQL("CREATE INDEX tombstones_updated ON request_tombstones(updated_at)")
            db.execSQL("CREATE INDEX requests_parent ON requests(parent_request_id) WHERE parent_request_id IS NOT NULL")
        }

        if (old < 10) {
            db.execSQL("CREATE TABLE health_alert_state (agent_id TEXT NOT NULL, policy_id TEXT NOT NULL, updated_at INTEGER NOT NULL, active INTEGER NOT NULL, json TEXT NOT NULL, PRIMARY KEY(agent_id,policy_id))")
            db.execSQL("CREATE INDEX health_alert_retention ON health_alert_state(active,updated_at)")
        }
        if (old < 11) {
            db.execSQL("ALTER TABLE request_tombstones ADD COLUMN capability_id TEXT")
            db.execSQL("ALTER TABLE request_tombstones ADD COLUMN state TEXT")
            db.execSQL("ALTER TABLE request_tombstones ADD COLUMN created_at INTEGER")
            db.rawQuery("SELECT request_id FROM request_tombstones",null).mapAll {it.getString(0)}.forEach {id->
                val r=AppJson.decodeFromString(RequestRecord.serializer(),requireNotNull(db.storedJson("request_tombstones","request_id",id)))
                db.update("request_tombstones",ContentValues().apply {
                    put("capability_id",r.capabilityId);put("state",r.state.name);put("created_at",r.createdAtMs)
                    put("json",AppJson.encodeToString(RequestRecord.serializer(),r.copy(payloadExpired=true)))
                },"request_id=?",arrayOf(id))
            }
            db.execSQL("CREATE INDEX tombstones_history ON request_tombstones(updated_at DESC,request_id DESC)")
            db.execSQL("ALTER TABLE skill_runs ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE skill_runs ADD COLUMN payload_expired INTEGER NOT NULL DEFAULT 0")
            // Legacy runs receive a fresh retention interval; upgrades never expire old data immediately.
            db.execSQL("UPDATE skill_runs SET updated_at=?", arrayOf(System.currentTimeMillis()))
            db.execSQL("CREATE INDEX skill_runs_retention ON skill_runs(payload_expired,state,updated_at,run_id)")
            db.execSQL("ALTER TABLE automation_runs ADD COLUMN payload_expired INTEGER NOT NULL DEFAULT 0")
            db.execSQL("CREATE INDEX automation_runs_retention ON automation_runs(payload_expired,finished_at,run_id)")
            db.execSQL("CREATE INDEX notification_dedup_request ON notification_dedup(request_id)")
        }
        if(old < 12 && new >= 12) ScheduleMetadata.migrate(db)
        if(old < 13 && new >= 13) {
            db.execSQL("ALTER TABLE reminders ADD COLUMN countdown_started_at INTEGER")
            db.rawQuery("SELECT reminder_id,json FROM reminders WHERE reminder_id GLOB 'countdown:*'",null).use { cursor ->
                while(cursor.moveToNext()) {
                    val r=AppJson.decodeFromString(dev.siconnect.app.capabilities.Reminder.serializer(),cursor.getString(1))
                    r.countdownSeconds?.let { seconds ->
                        db.execSQL("UPDATE reminders SET countdown_started_at=? WHERE reminder_id=?",
                            arrayOf(r.fireAtMs-seconds*1000L,cursor.getString(0)))
                    }
                }
            }
            db.execSQL("CREATE INDEX countdowns_by_agent ON reminders(created_by,countdown_started_at DESC,reminder_id DESC) WHERE countdown_started_at IS NOT NULL")
        }
        if (old < 14 && new >= 14) {
            db.execSQL("CREATE INDEX requests_agent_history ON requests(agent_id, updated_at DESC, request_id DESC)")
            db.execSQL("CREATE INDEX tombstones_agent_history ON request_tombstones(agent_id, updated_at DESC, request_id DESC)")
        }
        if (old < 15 && new >= 15) {
            db.execSQL("ALTER TABLE agents ADD COLUMN revoked INTEGER NOT NULL DEFAULT 0")
            db.rawQuery("SELECT agent_id FROM agents", null).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val json = requireNotNull(db.storedJson("agents", "agent_id", id))
                    val revoked = try {
                        AppJson.decodeFromString(AgentRecord.serializer(), json).grant.revoked
                    } catch (_: kotlinx.serialization.SerializationException) {
                        // Preserve an unreadable legacy record and withhold remote access for its ID.
                        true
                    }
                    if (revoked) {
                        db.execSQL("UPDATE agents SET revoked=1 WHERE agent_id=?", arrayOf(id))
                    }
                }
            }
            db.execSQL("CREATE INDEX agents_revoked_order ON agents(created_at,agent_id) WHERE revoked=1")
        }
        if (old < 16 && new >= 16) {
            db.execSQL("CREATE TABLE agent_revocations (seq INTEGER PRIMARY KEY AUTOINCREMENT, agent_id TEXT UNIQUE NOT NULL)")
            db.execSQL("INSERT INTO agent_revocations(agent_id) SELECT agent_id FROM agents WHERE revoked=1 AND agent_id NOT GLOB 'local-*' ORDER BY agent_id")
            db.execSQL("""CREATE TRIGGER record_agent_revocation AFTER INSERT ON agents
                WHEN NEW.revoked=1 AND NEW.agent_id NOT GLOB 'local-*'
                BEGIN INSERT INTO agent_revocations(agent_id) SELECT NEW.agent_id
                    WHERE NOT EXISTS(SELECT 1 FROM agent_revocations WHERE agent_id=NEW.agent_id); END""")
        }
        if (old < 17 && new >= 17) {
            // Per-agent reminder history pages walk only that agent's rows in keyset order.
            db.execSQL("CREATE INDEX reminders_agent_history ON reminders(created_by,fire_at,reminder_id)")
            // Owner history labels a receipt (for example a Codex launch still running) without decoding results.
            // Earlier records have no outcome and keep showing their request state.
            db.execSQL("ALTER TABLE requests ADD COLUMN outcome TEXT")
            db.execSQL("ALTER TABLE request_tombstones ADD COLUMN outcome TEXT")
        }
    }

    companion object { const val VERSION = 17 }
}

/** Commits only when [block] completes; any exception (or non-local return path that throws) rolls back. */
inline fun <T> SQLiteDatabase.writeTransaction(block:(SQLiteDatabase)->T):T {
    beginTransaction()
    try {val result=block(this);setTransactionSuccessful();return result} finally {endTransaction()}
}

inline fun <T> Cursor.mapAll(block: (Cursor) -> T): List<T> = use { c ->
    buildList { while (c.moveToNext()) add(block(c)) }
}

/** Small history projection: listing activity never decodes potentially large shell output. */
data class RequestSummary(val requestId:String,val agentId:String,val capabilityId:String,val state:RequestState,val createdAtMs:Long,val updatedAtMs:Long,val payloadExpired:Boolean=false,val outcome:String?=null)

private const val SUMMARY_FIELDS = "request_id,agent_id,capability_id,state,created_at,updated_at,outcome"

/** A composite capability's top-level result "outcome" (for example Codex launch phase), bounded for the projection. */
internal fun outcomeProjection(r: RequestRecord): String? =
    ((r.result?.output as? kotlinx.serialization.json.JsonObject)?.get("outcome") as? JsonPrimitive)
        ?.takeIf { it.isString }?.content?.take(60)

// One index lookup in each history table per saved remote identity.
private fun agentHistoryCandidates(table: String, expired: Int) = """
    SELECT $SUMMARY_FIELDS, $expired AS payload_expired FROM $table
    WHERE request_id IN (
        SELECT (SELECT h.request_id FROM $table h WHERE h.agent_id = a.agent_id
                ORDER BY h.updated_at DESC, h.request_id DESC LIMIT 1)
        FROM agents a WHERE a.agent_id NOT GLOB 'local-*'
    )
"""
internal val LATEST_AGENT_HISTORY = agentHistoryCandidates("requests", 0) + " UNION ALL " +
    agentHistoryCandidates("request_tombstones", 1) + " ORDER BY updated_at ASC, request_id ASC"

class SqlRequestStore(private val db: SIConnectDb) : RequestStore {
    override fun <T> atomic(block:()->T):T {
        val w=db.writableDatabase;w.beginTransaction()
        try {val result=block();w.setTransactionSuccessful();return result} finally {w.endTransaction()}
    }
    override fun insert(record: RequestRecord): Boolean {
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            // Insertion and tombstone lookup share SQLite's write ownership with pruning.
            if (tombstone("request_id=?",arrayOf(record.requestId))!=null || record.idempotencyKey?.let {
                    tombstone("agent_id=? AND idempotency_key=?",arrayOf(record.agentId,it))!=null }==true) return false
            w.insertOrThrow("requests", null, values(record))
            transition(w, record, null)
            w.setTransactionSuccessful()
            return true
        } catch (_: SQLiteConstraintException) { return false }
        finally { w.endTransaction() }
    }

    override fun update(record: RequestRecord, expected: RequestState): Boolean {
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            val changed = w.update("requests", values(record), "request_id = ? AND state = ?", arrayOf(record.requestId, expected.name)) == 1
            if (changed) transition(w, record, expected)
            w.setTransactionSuccessful()
            return changed
        } finally { w.endTransaction() }
    }

    private fun transition(w: SQLiteDatabase, r: RequestRecord, from: RequestState?) {
        w.insertOrThrow("request_transitions", null, ContentValues().apply {
            put("request_id", r.requestId); put("from_state", from?.name); put("to_state", r.state.name); put("ts", r.updatedAtMs)
        })
    }

    override fun get(requestId: String): RequestRecord? =
        db.readableDatabase.storedJson("requests", "request_id", requestId)?.let(::decode)
            ?: tombstone("request_id=?",arrayOf(requestId))

    override fun findByIdempotencyKey(agentId: String, key: String): RequestRecord? =
        query("agent_id = ? AND idempotency_key = ?", arrayOf(agentId, key)).firstOrNull() ?: tombstone("agent_id=? AND idempotency_key=?",arrayOf(agentId,key))

    override fun waitingApprovalCount(agentId: String): Int =
        db.readableDatabase.rawQuery("SELECT count(*) FROM requests WHERE state=? AND agent_id=?",
            arrayOf(RequestState.AWAITING_APPROVAL.name, agentId)).use { it.moveToFirst(); it.getInt(0) }

    override fun listByStates(states: Set<RequestState>): List<RequestRecord> =
        if (states.isEmpty()) emptyList()
        else query("state IN (${states.joinToString(",") { "?" }})", states.map { it.name }.toTypedArray())

    /**
     * Owner review queue for overview screens: each agent's [perAgent] oldest waiting approvals and
     * every agent's waiting count. Only those rows are decoded; the overall oldest [perAgent] are
     * always among them. The engine's recovery paths keep using [listByStates].
     */
    fun waitingApprovals(perAgent: Int = 5): WaitingApprovals {
        val r = db.readableDatabase
        val counts = r.rawQuery("SELECT agent_id,count(*) FROM requests WHERE state=? GROUP BY agent_id",
            arrayOf(RequestState.AWAITING_APPROVAL.name)).mapAll { it.getString(0) to it.getInt(1) }.toMap()
        if (counts.isEmpty()) return WaitingApprovals(emptyMap(), emptyMap())
        // rawQuery binds text, and SQLite orders every INTEGER below TEXT: the bound limit is inlined.
        val limit = perAgent.coerceIn(1, 50)
        val records = r.rawQuery("""SELECT json FROM (SELECT json,agent_id,created_at,request_id,
                ROW_NUMBER() OVER (PARTITION BY agent_id ORDER BY created_at,request_id) AS position
                FROM requests WHERE state=?) WHERE position<=$limit ORDER BY created_at,request_id""",
            arrayOf(RequestState.AWAITING_APPROVAL.name)).mapAll { decode(it.getString(0)) }
        return WaitingApprovals(records.groupBy { it.agentId }, counts)
    }

    fun recent(limit: Int, states: Set<RequestState>? = null): List<RequestRecord> {
        val where = states?.let { s -> "state IN (${s.joinToString(",") { "?" }})" }
        return db.readableDatabase.query("requests", arrayOf("request_id"), where, states?.map { it.name }?.toTypedArray(),
            null, null, "updated_at DESC", limit.coerceIn(1,500).toString()).mapAll { it.getString(0) }.mapNotNull(::get)
    }

    fun recentSummaries(limit:Int=100):List<RequestSummary> = historyPage(limit=limit)

    /** associateBy retains the newest candidate, including timestamp ties across both tables. */
    fun latestByAgent(): Map<String, RequestSummary> =
        db.readableDatabase.rawQuery(LATEST_AGENT_HISTORY, null).mapAll(::readSummary).associateBy { it.agentId }

    private fun readSummary(c: Cursor) = RequestSummary(
        c.getString(0), c.getString(1), c.getString(2), RequestState.valueOf(c.getString(3)),
        c.getLong(4), c.getLong(5), c.getInt(7) == 1, if (c.isNull(6)) null else c.getString(6)
    )

    /** Distinct metadata only, for resolving owner-facing action titles during search. */
    fun historyCapabilityIds():Set<String> = db.readableDatabase.rawQuery(
        "SELECT capability_id FROM requests UNION SELECT capability_id FROM request_tombstones",null)
        .mapAll {it.getString(0)}.toSet()

    /** Stable keyset pagination; no OFFSET scans and no full result JSON in history queries. */
    fun historyPage(limit:Int=100,cursor:RequestSummary?=null,agentId:String?=null,
                    states:Set<RequestState>?=null,newest:Boolean=true,search:String="",
                    matchingCapabilities:Set<String> = emptySet(),matchingAgents:Set<String> = emptySet(),
                    matchingStates:Set<RequestState> = emptySet()):List<RequestSummary> {
        val where=mutableListOf<String>();val args=mutableListOf<String>()
        if(cursor!=null) {
            val comparison=if(newest) "<" else ">"
            where+="(updated_at $comparison ? OR (updated_at = ? AND request_id $comparison ?))"
            args+=listOf(cursor.updatedAtMs.toString(),cursor.updatedAtMs.toString(),cursor.requestId)
        }
        agentId?.let {where+="agent_id=?";args+=it}
        states?.let {
            if(it.isEmpty()) return emptyList()
            where+="state IN (${it.joinToString(",") { "?" }})";args+=it.map {state->state.name}
        }
        val term=search.trim().take(256)
        if(term.isNotEmpty()) {
            // Search metadata across every page, including compacted outcomes. instr keeps
            // %, _ and SQL-looking input literal, without reading private result JSON.
            val matches=mutableListOf<String>()
            for(field in listOf("request_id","agent_id","capability_id","state")) {
                matches+="instr(lower($field),lower(?))>0";args+=term
            }
            for((field,ids) in listOf("capability_id" to matchingCapabilities,"agent_id" to matchingAgents)) {
                if(ids.isNotEmpty()) {matches+="$field IN (${ids.joinToString(",") {"?"}})";args+=ids}
            }
            if(matchingStates.isNotEmpty()) {matches+="state IN (${matchingStates.joinToString(",") {"?"}})";args+=matchingStates.map {it.name}}
            where+="(${matches.joinToString(" OR ")})"
        }
        val direction=if(newest) "DESC" else "ASC"

        val selection=where.takeIf {it.isNotEmpty()}?.joinToString(" AND ")?.let {"WHERE $it"}.orEmpty()
        return db.readableDatabase.rawQuery("""SELECT * FROM (
            SELECT $SUMMARY_FIELDS,0 AS payload_expired FROM requests
            UNION ALL SELECT $SUMMARY_FIELDS,1 AS payload_expired FROM request_tombstones
            ) $selection ORDER BY updated_at $direction,request_id $direction LIMIT ?""",
            (args+limit.coerceIn(1,500).toString()).toTypedArray())
            .mapAll(::readSummary)
    }

    fun recentDeniedApps():List<RequestRecord> = db.readableDatabase.query("requests",arrayOf("request_id"),"state = ? AND capability_id LIKE ?",
        arrayOf(RequestState.DENIED.name,"apps.%"),null,null,"updated_at DESC","10").mapAll {it.getString(0)}.mapNotNull(::get)

    /** Bounded payload retention. Active links keep full records; terminal links resolve to compact
     * outcome/idempotency tombstones, never an apparently missing execution eligible for replay.
     * This maintenance API is not automatically enabled by a schema upgrade. */
    fun prune(olderThanMs: Long, limit: Int = 25): Int = atomic {
        val w=db.writableDatabase
        val terminal = RequestState.TERMINAL.joinToString(",") { "'${it.name}'" }
        // Ordinary recipes also own child requests. Compact their safe leaves first, while
        // checking metadata ancestry; missing, cyclic or over-depth links fail closed.
        val ids=w.rawQuery("""SELECT r.request_id FROM requests r WHERE r.updated_at < ? AND r.state IN ($terminal) AND r.state!='UNKNOWN_OUTCOME'
            AND (r.parent_request_id IS NULL
                OR EXISTS (SELECT 1 FROM skill_runs s WHERE s.run_id=r.parent_request_id AND s.payload_expired=1
                    AND s.state IN ('SUCCEEDED','PARTIALLY_SUCCEEDED','FAILED','CANCELLED'))
                OR EXISTS (SELECT 1 FROM request_tombstones p WHERE p.request_id=r.parent_request_id
                    AND p.state IN ($terminal) AND p.state!='UNKNOWN_OUTCOME')
                OR EXISTS (SELECT 1 FROM requests p WHERE p.request_id=r.parent_request_id
                    AND p.state IN ($terminal) AND p.state!='UNKNOWN_OUTCOME'))
            AND NOT EXISTS (
                WITH RECURSIVE ancestry(request_id,parent_request_id,state,depth) AS (
                    SELECT r.request_id,r.parent_request_id,r.state,0
                    UNION ALL
                    SELECT p.request_id,p.parent_request_id,p.state,a.depth+1 FROM requests p
                        JOIN ancestry a ON p.request_id=a.parent_request_id WHERE a.depth<31
                )
                SELECT 1 FROM ancestry a WHERE a.state NOT IN ($terminal) OR a.state='UNKNOWN_OUTCOME'
                    OR (a.depth=31 AND a.parent_request_id IS NOT NULL)
                    OR EXISTS (SELECT 1 FROM skill_runs s WHERE s.run_id IN (a.request_id,a.parent_request_id)
                        AND (s.payload_expired=0 OR s.state NOT IN ('SUCCEEDED','PARTIALLY_SUCCEEDED','FAILED','CANCELLED')))
                    OR EXISTS (SELECT 1 FROM proposals p WHERE p.request_id IN (a.request_id,a.parent_request_id)
                        AND p.state IN ('ACCEPTED','EXECUTING'))
                    OR EXISTS (SELECT 1 FROM reminders m WHERE 'reminder:' || m.reminder_id IN (a.request_id,a.parent_request_id)
                        AND m.state NOT IN ('SUCCEEDED','FAILED','CANCELLED','DENIED','EXPIRED','MISSED'))
                    OR EXISTS (SELECT 1 FROM automation_runs ar WHERE ar.run_id IN (a.request_id,a.parent_request_id)
                        AND ar.state NOT IN ('SUCCEEDED','PARTIALLY_SUCCEEDED','FAILED','BLOCKED','CANCELLED','MISSED'))
                    OR (a.parent_request_id IS NOT NULL
                        AND NOT EXISTS (SELECT 1 FROM requests p WHERE p.request_id=a.parent_request_id)
                        AND NOT EXISTS (SELECT 1 FROM request_tombstones p WHERE p.request_id=a.parent_request_id
                            AND p.state IN ($terminal) AND p.state!='UNKNOWN_OUTCOME')
                        AND NOT EXISTS (SELECT 1 FROM skill_runs s WHERE s.run_id=a.parent_request_id AND s.payload_expired=1
                            AND s.state IN ('SUCCEEDED','PARTIALLY_SUCCEEDED','FAILED','CANCELLED')))
            )
            AND NOT EXISTS (SELECT 1 FROM requests child WHERE child.parent_request_id=r.request_id)
            AND NOT EXISTS (SELECT 1 FROM skill_runs s WHERE s.run_id=r.request_id AND s.payload_expired=0)
            AND NOT EXISTS (SELECT 1 FROM proposals p WHERE p.request_id=r.request_id AND p.state IN ('ACCEPTED','EXECUTING'))
            AND NOT EXISTS (SELECT 1 FROM reminders m WHERE 'reminder:' || m.reminder_id=r.request_id
                AND m.state NOT IN ('SUCCEEDED','FAILED','CANCELLED','DENIED','EXPIRED','MISSED'))
            ORDER BY r.updated_at,r.request_id LIMIT ?""",arrayOf(olderThanMs.toString(),limit.coerceIn(1,100).toString()))
            .mapAll {it.getString(0)}
        var changed=0
        for(id in ids) {
            val r=w.storedJson("requests","request_id",id)?.let(::decode) ?: continue
            val compact=r.copy(arguments=kotlinx.serialization.json.JsonObject(emptyMap()),policy=null,assessment=null,
                approvedBy=null,result=null,payloadExpired=true,errorCode=r.errorCode ?: "RESULT_EXPIRED",
                errorMessage=r.errorMessage ?: "Execution payload expired under retention. Original outcome and idempotency identity are retained; do not resubmit this action.")
            w.insertOrThrow("request_tombstones",null,ContentValues().apply {
                put("request_id",r.requestId);put("agent_id",r.agentId);put("idempotency_key",r.idempotencyKey)
                put("capability_id",r.capabilityId);put("state",r.state.name);put("created_at",r.createdAtMs)
                put("updated_at",r.updatedAtMs);put("outcome",outcomeProjection(r));put("json",AppJson.encodeToString(RequestRecord.serializer(),compact))
            })
            w.delete("requests","request_id=?",arrayOf(r.requestId))
            w.delete("request_transitions","request_id=?",arrayOf(r.requestId))
            changed++
        }
        // Compact identities and one-time notification claims have no replay-safe expiry.
        // Never age them out: a late retry must still resolve to its original outcome.
        changed
    }

    /**
     * Polling projection of one live record: indexed columns plus a few small fields that SQLite
     * extracts from the stored JSON, so neither the result payload nor the JSON text crosses into the
     * app. Compacted identities (tombstones) are already small and decode normally. Null when unknown.
     */
    fun stateView(requestId: String): RequestStateView? =
        db.readableDatabase.rawQuery("""SELECT request_id,agent_id,capability_id,state,created_at,updated_at,parent_request_id,outcome,
            json_extract(json,'$.approvalExpiresAtMs'),json_extract(json,'$.errorCode'),substr(json_extract(json,'$.errorMessage'),1,300),
            json_extract(json,'$.result.verification'),json_extract(json,'$.payloadExpired'),length(CAST(json AS BLOB))
            FROM requests WHERE request_id=?""", arrayOf(requestId)).use { c ->
            if (!c.moveToFirst()) null else RequestStateView(c.getString(0), c.getString(1), c.getString(2), RequestState.valueOf(c.getString(3)),
                c.getLong(4), c.getLong(5), c.getString(6), c.getString(7), if (c.isNull(8)) null else c.getLong(8), c.getString(9),
                c.getString(10), c.getString(11), !c.isNull(12) && c.getInt(12) == 1, c.getLong(13))
        } ?: tombstone("request_id=?", arrayOf(requestId))?.let { RequestStateView.of(it) }

    private fun tombstone(where:String,args:Array<String>):RequestRecord? =
        db.readableDatabase.query("request_tombstones",arrayOf("request_id"),where,args,null,null,null,"1")
            .mapAll {it.getString(0)}.firstOrNull()?.let {db.readableDatabase.storedJson("request_tombstones","request_id",it)?.let(::decode)}

    private fun query(where: String, args: Array<String>) =
        db.readableDatabase.query("requests", arrayOf("request_id"), where, args, null, null, null)
            .mapAll {it.getString(0)}.mapNotNull(::get)

    private fun decode(s: String) = AppJson.decodeFromString(RequestRecord.serializer(), s)

    private fun values(r: RequestRecord) = ContentValues().apply {
        put("request_id", r.requestId); put("agent_id", r.agentId); put("idempotency_key", r.idempotencyKey)
        put("capability_id", r.capabilityId); put("state", r.state.name); put("created_at", r.createdAtMs)
        put("updated_at", r.updatedAtMs); put("parent_request_id", r.parentRequestId); put("outcome", outcomeProjection(r))
        put("json", AppJson.encodeToString(RequestRecord.serializer(), r))
    }
}

/** What a status poll needs, without the stored result. [recordBytes] is the full record's UTF-8 size. */
data class RequestStateView(val requestId: String, val agentId: String, val capabilityId: String, val state: RequestState,
    val createdAtMs: Long, val updatedAtMs: Long, val parentRequestId: String?, val outcome: String?, val approvalExpiresAtMs: Long?,
    val errorCode: String?, val errorMessage: String?, val verification: String?, val payloadExpired: Boolean, val recordBytes: Long) {
    companion object {
        fun of(r: RequestRecord) = RequestStateView(r.requestId, r.agentId, r.capabilityId, r.state, r.createdAtMs, r.updatedAtMs,
            r.parentRequestId, outcomeProjection(r), r.approvalExpiresAtMs, r.errorCode, r.errorMessage?.take(300), r.result?.verification?.name,
            r.payloadExpired, AppJson.encodeToString(RequestRecord.serializer(), r).toByteArray(Charsets.UTF_8).size.toLong())
    }
}

data class WaitingApprovals(val byAgent: Map<String, List<RequestRecord>>, val counts: Map<String, Int>) {
    val total: Int get() = counts.values.sum()
    /** The oldest waiting approvals across agents, oldest first. */
    fun oldest(limit: Int): List<RequestRecord> = byAgent.values.flatten().sortedWith(compareBy({ it.createdAtMs }, { it.requestId })).take(limit)
}

/** Durable, bounded structured event log. Never pass secrets or message bodies into [Event.detail]. */
class SqlEventLog(private val db: SIConnectDb, private val maxEvents: Int = 50_000) : EventSink {
    @Volatile private var sinceTrim = 0

    override fun emit(event: Event) {
        db.writableDatabase.insertOrThrow("events", null, ContentValues().apply {
            put("event_id", event.eventId); put("ts", event.timestampMs); put("event_type", event.eventType)
            put("trace_id", event.traceId); put("request_id", event.requestId); put("agent_id", event.agentId)
            put("capability_id", event.capabilityId); put("execution_status", event.executionStatus)
            put("error_code", event.errorCode); put("json", AppJson.encodeToString(Event.serializer(), event))
        })
        if (++sinceTrim >= 500) { sinceTrim = 0; trim() }
    }

    fun query(
        sinceMs: Long? = null, untilMs: Long? = null, requestId: String? = null, traceId: String? = null,
        eventTypePrefix: String? = null, errorsOnly: Boolean = false, limit: Int = 200,
    ): List<Event> {
        val where = mutableListOf<String>(); val args = mutableListOf<String>()
        sinceMs?.let { where += "ts >= ?"; args += it.toString() }
        untilMs?.let { where += "ts <= ?"; args += it.toString() }
        requestId?.let { where += "(request_id = ? OR request_id LIKE ?)"; args += it; args += "$it:%" }
        traceId?.let { where += "trace_id = ?"; args += it }
        eventTypePrefix?.let { where += "event_type LIKE ?"; args += "$it%" }
        if (errorsOnly) where += "error_code IS NOT NULL"
        return db.readableDatabase.query("events", arrayOf("json"), where.joinToString(" AND ").ifEmpty { null },
            args.toTypedArray(), null, null, "seq DESC", limit.coerceIn(1, 5000).toString())
            .mapAll { AppJson.decodeFromString(Event.serializer(), it.getString(0)) }
    }

    fun count(): Long = android.database.DatabaseUtils.queryNumEntries(db.readableDatabase, "events")

    fun trim(olderThanMs: Long? = null) {
        val w = db.writableDatabase
        val protected="""NOT EXISTS (SELECT 1 FROM requests r WHERE r.request_id=events.request_id
            AND r.state NOT IN ('SUCCEEDED','FAILED','CANCELLED','DENIED','EXPIRED'))
            AND NOT EXISTS (SELECT 1 FROM proposals p WHERE p.request_id=events.request_id AND p.state IN ('ACCEPTED','EXECUTING'))"""
        olderThanMs?.let { w.delete("events", "ts < ? AND $protected", arrayOf(it.toString())) }
        w.execSQL("DELETE FROM events WHERE seq <= (SELECT MAX(seq) FROM events) - $maxEvents AND $protected")
    }
}

@kotlinx.serialization.Serializable
data class AgentRecord(
    val grant: AgentGrant,
    val tokenSha256: String,
    val createdAtMs: Long,
    val lastSeenAtMs: Long? = null,
    /** Short token prefix for display only (never the token itself). */
    val tokenHint: String,
    /** Non-null only while the owner-selected full-control profile is enabled. */
    val fullAccessPreviousGrant: AgentGrant? = null,
)

class AgentStore(private val db: SIConnectDb) : AgentDirectory {
    override fun grant(agentId: String): AgentGrant? = get(agentId)?.grant

    fun get(agentId: String): AgentRecord? = db.readableDatabase.query("agents", arrayOf("json"), "agent_id = ?",
        arrayOf(agentId), null, null, null).mapAll { decode(it.getString(0)) }.firstOrNull()

    fun all(): List<AgentRecord> = db.readableDatabase.query("agents", arrayOf("json"), null, null, null, null, "created_at")
        .mapAll { decode(it.getString(0)) }

    fun revokedRemoteIds(): List<String> = db.readableDatabase.rawQuery(
        "SELECT agent_id FROM agents WHERE revoked=1 AND agent_id NOT GLOB 'local-*' " +
            "ORDER BY created_at DESC,agent_id DESC LIMIT 500", null,
    ).mapAll { it.getString(0) }.asReversed()

    fun revocationsAfter(sequence: Long): List<Pair<Long, String>> = db.readableDatabase.rawQuery(
        "SELECT seq,agent_id FROM agent_revocations WHERE seq>? ORDER BY seq LIMIT 64", arrayOf(sequence.toString()),
    ).mapAll { it.getLong(0) to it.getString(1) }

    fun byCredentialHash(hash:String):AgentRecord? = db.readableDatabase.query("agents",arrayOf("json"),"token_sha256=?",
        arrayOf(hash),null,null,null,"2").mapAll {decode(it.getString(0))}.singleOrNull()

    fun put(record: AgentRecord) {
        val rowId=db.writableDatabase.insertWithOnConflict("agents", null, ContentValues().apply {
            put("agent_id", record.grant.agentId); put("token_sha256", record.tokenSha256)
            put("revoked", record.grant.revoked)
            put("created_at", record.createdAtMs); put("last_seen_at", record.lastSeenAtMs)
            put("json", AppJson.encodeToString(AgentRecord.serializer(), record))
        }, SQLiteDatabase.CONFLICT_REPLACE)
        // Android can catch a SQLite write error and return -1. Propagate it so
        // owner grant transactions cannot commit an audit or only half an update.
        check(rowId!=-1L) {"Agent permission record could not be saved"}
    }

    fun delete(agentId: String) { db.writableDatabase.delete("agents", "agent_id = ?", arrayOf(agentId)) }

    /** A display name is metadata, never a credential lookup or replacement permission grant. */
    fun rename(agentId:String,requestedLabel:String,expectedLabel:String):AgentRecord {
        require(!agentId.startsWith("local-")) {"Local runtime identities cannot be renamed"}
        val label=validatedLabel(requestedLabel)
        return updateAtomically {w->
            val original=w.storedJson("agents","agent_id",agentId) ?: error("This agent no longer exists")
            val current=decode(original)
            check(current.grant.label==expectedLabel) {"This agent’s name changed. Reopen it before renaming."}
            if(current.grant.label==label) return@updateAtomically current
            val raw=AppJson.parseToJsonElement(original).jsonObject
            val grant=raw.getValue("grant").jsonObject
            val changed=JsonObject(raw.toMutableMap().apply {
                put("grant",JsonObject(grant.toMutableMap().apply {put("label",JsonPrimitive(label))}))
            }).toString()
            check(w.update("agents",ContentValues().apply {put("json",changed)},"agent_id=? AND json=?",arrayOf(agentId,original))==1) {"Agent name could not be saved"}
            decode(changed)
        }
    }

    /** Patch the latest row so authentication metadata cannot restore an older label or grant. */
    fun touch(agentId:String,now:Long) {updateAtomically {w->
        val original=w.storedJson("agents","agent_id",agentId) ?: return@updateAtomically
        val raw=AppJson.parseToJsonElement(original).jsonObject
        val changed=JsonObject(raw.toMutableMap().apply {put("lastSeenAtMs",JsonPrimitive(now))}).toString()
        check(w.update("agents",ContentValues().apply {put("last_seen_at",now);put("json",changed)},"agent_id=? AND json=?",arrayOf(agentId,original))==1) {"Agent activity could not be saved"}
    }}

    private fun <T> updateAtomically(block:(SQLiteDatabase)->T):T {
        val w=db.writableDatabase
        w.beginTransactionNonExclusive()
        try {val result=block(w);w.setTransactionSuccessful();return result}
        finally {w.endTransaction()}
    }

    companion object {
        fun validatedLabel(value:String):String=value.trim().also {
            require(it.length in 1..60) {"Enter a name between 1 and 60 characters"}
            require(it.none(Char::isISOControl)) {"Agent names must fit on one line without control characters"}
        }
    }

    private fun decode(s: String) = AppJson.decodeFromString(AgentRecord.serializer(), s)
}

/** Generic JSON document table access for skills/automations/reminders/notifications. */
class JsonTable(private val db: SIConnectDb, private val table: String, private val keyColumn: String) {
    fun get(key: String): String? = db.readableDatabase.query(table, arrayOf("json"), "$keyColumn = ?", arrayOf(key),
        null, null, null).mapAll { it.getString(0) }.firstOrNull()

    fun list(where: String? = null, args: Array<String>? = null, orderBy: String? = null, limit: Int? = null): List<String> =
        db.readableDatabase.query(table, arrayOf("json"), where, args, null, null, orderBy, limit?.toString())
            .mapAll { it.getString(0) }

    fun upsert(values: ContentValues) {
        db.writableDatabase.insertWithOnConflict(table, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Insert that fails (returns false) on a unique-constraint conflict. */
    fun insertUnique(values: ContentValues): Boolean =
        db.writableDatabase.insertWithOnConflict(table, null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L

    fun update(values: ContentValues, where: String, args: Array<String>): Int = db.writableDatabase.update(table, values, where, args)

    fun delete(where: String, args: Array<String>): Int = db.writableDatabase.delete(table, where, args)
}
