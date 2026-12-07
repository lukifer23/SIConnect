package dev.siconnect.app

import android.database.sqlite.SQLiteDatabase

/** Reconstruct actual v10 tables, removing all later retention/schedule/outcome columns and indexes.
 * Explicit copies preserve original rows/JSON and work without SQLite DROP COLUMN support. */
internal fun SQLiteDatabase.removeExecutionRetentionSchema() {
    beginTransaction()
    try {
        execSQL("DROP TRIGGER record_agent_revocation")
        execSQL("DROP TABLE agent_revocations")
        execSQL("CREATE TABLE legacy_agents (agent_id TEXT PRIMARY KEY,token_sha256 TEXT NOT NULL,created_at INTEGER NOT NULL,last_seen_at INTEGER,json TEXT NOT NULL)")
        execSQL("INSERT INTO legacy_agents SELECT agent_id,token_sha256,created_at,last_seen_at,json FROM agents")
        execSQL("DROP TABLE agents")
        execSQL("ALTER TABLE legacy_agents RENAME TO agents")
        execSQL("CREATE INDEX agents_credential ON agents(token_sha256)")
        execSQL("DROP INDEX requests_agent_history")
        // Requests had no outcome projection before v17.
        execSQL("""CREATE TABLE legacy_requests (request_id TEXT PRIMARY KEY, agent_id TEXT NOT NULL, idempotency_key TEXT,
            capability_id TEXT NOT NULL, state TEXT NOT NULL, created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL, parent_request_id TEXT, json TEXT NOT NULL)""")
        execSQL("INSERT INTO legacy_requests SELECT request_id,agent_id,idempotency_key,capability_id,state,created_at,updated_at,parent_request_id,json FROM requests")
        execSQL("DROP TABLE requests");execSQL("ALTER TABLE legacy_requests RENAME TO requests")
        execSQL("CREATE UNIQUE INDEX requests_idem ON requests(agent_id, idempotency_key) WHERE idempotency_key IS NOT NULL")
        execSQL("CREATE INDEX requests_state ON requests(state)")
        execSQL("CREATE INDEX requests_updated ON requests(updated_at)")
        execSQL("CREATE INDEX requests_history ON requests(updated_at DESC,request_id DESC)")
        execSQL("CREATE INDEX requests_parent ON requests(parent_request_id) WHERE parent_request_id IS NOT NULL")
        // Strip later schedule projections first. A version reset alone leaves current columns
        // behind and tests a duplicate-ALTER failure rather than the historical upgrade.
        execSQL("CREATE TABLE legacy_automations (automation_id TEXT PRIMARY KEY,enabled INTEGER NOT NULL,next_run_at INTEGER,owner TEXT NOT NULL,json TEXT NOT NULL,revision INTEGER NOT NULL DEFAULT 0)")
        execSQL("INSERT INTO legacy_automations SELECT automation_id,enabled,next_run_at,owner,json,revision FROM automations")
        execSQL("DROP TABLE automations");execSQL("ALTER TABLE legacy_automations RENAME TO automations")
        execSQL("CREATE TABLE legacy_reminders (reminder_id TEXT PRIMARY KEY,fire_at INTEGER NOT NULL,state TEXT NOT NULL,created_by TEXT NOT NULL,json TEXT NOT NULL,revision INTEGER NOT NULL DEFAULT 0)")
        execSQL("INSERT INTO legacy_reminders SELECT reminder_id,fire_at,state,created_by,json,revision FROM reminders")
        execSQL("DROP TABLE reminders");execSQL("ALTER TABLE legacy_reminders RENAME TO reminders")
        execSQL("CREATE TABLE legacy_request_tombstones (request_id TEXT PRIMARY KEY,agent_id TEXT NOT NULL,idempotency_key TEXT,updated_at INTEGER NOT NULL,json TEXT NOT NULL)")
        execSQL("INSERT INTO legacy_request_tombstones SELECT request_id,agent_id,idempotency_key,updated_at,json FROM request_tombstones")
        execSQL("DROP TABLE request_tombstones");execSQL("ALTER TABLE legacy_request_tombstones RENAME TO request_tombstones")
        execSQL("CREATE UNIQUE INDEX tombstones_idem ON request_tombstones(agent_id,idempotency_key) WHERE idempotency_key IS NOT NULL")
        execSQL("CREATE INDEX tombstones_updated ON request_tombstones(updated_at)")
        execSQL("CREATE TABLE legacy_skill_runs (run_id TEXT PRIMARY KEY,state TEXT NOT NULL,revision INTEGER NOT NULL,json TEXT NOT NULL)")
        execSQL("INSERT INTO legacy_skill_runs SELECT run_id,state,revision,json FROM skill_runs")
        execSQL("DROP TABLE skill_runs"); execSQL("ALTER TABLE legacy_skill_runs RENAME TO skill_runs")
        execSQL("""CREATE TABLE legacy_automation_runs (run_id TEXT PRIMARY KEY,automation_id TEXT NOT NULL,slot_at INTEGER NOT NULL,
            started_at INTEGER NOT NULL,finished_at INTEGER,state TEXT NOT NULL,json TEXT,automation_json TEXT,skill_json TEXT,
            error_code TEXT,updated_at INTEGER NOT NULL DEFAULT 0)""")
        execSQL("INSERT INTO legacy_automation_runs SELECT run_id,automation_id,slot_at,started_at,finished_at,state,json,automation_json,skill_json,error_code,updated_at FROM automation_runs")
        execSQL("DROP TABLE automation_runs"); execSQL("ALTER TABLE legacy_automation_runs RENAME TO automation_runs")
        execSQL("CREATE UNIQUE INDEX automation_runs_slot ON automation_runs(automation_id,slot_at)")
        execSQL("CREATE INDEX automation_runs_reconcile ON automation_runs(state,automation_id)")
        execSQL("DROP INDEX notification_dedup_request")
        setTransactionSuccessful()
    } finally {endTransaction()}
}
