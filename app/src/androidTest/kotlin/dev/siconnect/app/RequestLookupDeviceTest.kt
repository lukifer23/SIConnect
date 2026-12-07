package dev.siconnect.app

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import dev.siconnect.app.capabilities.RequestLookupCapability
import dev.siconnect.app.data.*
import dev.siconnect.core.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

/**
 * requests.get on the phone's own SQLite through a real engine, in a disposable database.
 * No owner identity, grant, record or notification is touched.
 */
class RequestLookupDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val agent = "lookup-fixture-agent"

    private fun isolated(block: suspend (SIConnectDb, SqlRequestStore, ExecutionEngine) -> Unit) {
        val name = "request-lookup-${UUID.randomUUID()}.db"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            SIConnectDb(context, name).use { db ->
                val store = SqlRequestStore(db)
                val registry = CapabilityRegistry().apply { register(RequestLookupCapability(store)) }
                val grant = AgentGrant(agent, "Lookup fixture", scopes = listOf("requests.*"), autoApproveUpTo = RiskClass.READ_ONLY)
                val approvals = object : ApprovalGate {
                    override fun approvalRequested(record: RequestRecord) = fail("A read-only lookup never asks the owner")
                    override fun approvalClosed(record: RequestRecord) {}
                }
                val engine = ExecutionEngine("fixture-device", registry, PolicyEngine(), store, {}, approvals,
                    { if (it == agent) grant else null }, { DeviceControls() }, scope)
                runBlocking { block(db, store, engine) }
            }
        } finally { scope.cancel(); context.deleteDatabase(name) }
    }

    /** A completed request with a large Unicode result, as a long file read or listing would leave. */
    private fun large(now: Long): RequestRecord {
        val text = buildString { repeat(6000) { append("résumé ✓ line $it — ") } }
        return RequestRecord("large-original", "large-original", agent, "fixture-device", "files.read", 1,
            buildJsonObject { put("path", "fixture") }, "fixture-hash", "mcp:large", "REMOTE", RequestState.SUCCEEDED,
            createdAtMs = now - 2000, updatedAtMs = now - 1000, expiresAtMs = now + 60_000,
            result = CapabilityResult(buildJsonObject { put("text", text); put("outcome", "READ") }, BackendKind.NATIVE))
    }

    private fun pages(db: SIConnectDb) = db.readableDatabase.rawQuery("PRAGMA page_count", null).use { it.moveToFirst(); it.getLong(0) } *
        db.readableDatabase.rawQuery("PRAGMA page_size", null).use { it.moveToFirst(); it.getLong(0) }
    private fun lookupBytes(db: SIConnectDb, view: String) = db.readableDatabase.rawQuery(
        "SELECT coalesce(sum(length(CAST(json AS BLOB))),0), count(*) FROM requests WHERE capability_id='requests.get' AND json_extract(json,'$.arguments.view')=?",
        arrayOf(view)).use { it.moveToFirst(); it.getLong(0) to it.getInt(1) }

    @Test fun stateViewPollsALargeResultWithoutCopyingItAndFullCallersKeepTheWholeRecord() = isolated { db, store, engine ->
        val now = System.currentTimeMillis()
        val original = large(now)
        assertTrue(store.insert(original))
        val stored = AppJson.encodeToString(RequestRecord.serializer(), original).toByteArray(Charsets.UTF_8).size.toLong()
        val before = store.get(original.requestId)

        suspend fun poll(view: String) = engine.submit(InvocationRequest(agentId = agent, capabilityId = "requests.get",
            arguments = buildJsonObject { put("requestId", original.requestId); put("view", view) }))
        val polls = 20
        val beforeState = pages(db)
        val states = List(polls) { poll("STATE") }
        val afterState = pages(db)
        val fulls = List(polls) { poll("FULL") }
        val afterFull = pages(db)

        // Each lookup is its own SUCCEEDED request naming the original, which is never re-run or modified.
        (states + fulls).forEach { assertEquals(RequestState.SUCCEEDED, it.state); assertNotEquals(original.requestId, it.requestId) }
        assertEquals(before, store.get(original.requestId))
        assertEquals(polls * 2, db.readableDatabase.rawQuery("SELECT count(*) FROM requests WHERE capability_id='requests.get'", null)
            .use { it.moveToFirst(); it.getInt(0) })

        val state = states.first().result!!.output.jsonObject
        assertEquals("STATE", state["view"]!!.jsonPrimitive.content)
        assertEquals(original.requestId, state["requestId"]!!.jsonPrimitive.content)
        assertEquals("SUCCEEDED", state["state"]!!.jsonPrimitive.content)
        assertEquals(true, state["terminal"]!!.jsonPrimitive.boolean)
        assertEquals("READ", state["outcome"]!!.jsonPrimitive.content)
        assertEquals(stored, state["recordBytes"]!!.jsonPrimitive.long)
        assertFalse(state.containsKey("result"))
        // Full-result callers still get the original record intact, Unicode included.
        assertEquals(original.result!!.output, fulls.first().result!!.output.jsonObject["result"]!!.jsonObject["output"])

        val (stateBytes, stateRows) = lookupBytes(db, "STATE")
        val (fullBytes, fullRows) = lookupBytes(db, "FULL")
        assertEquals(polls, stateRows); assertEquals(polls, fullRows)
        assertTrue("STATE lookups never store the result ($stateBytes bytes for $polls)", stateBytes < polls * 4096L)
        assertTrue("FULL lookups each store a copy ($fullBytes bytes for $polls)", fullBytes > polls * stored)
        Log.i("RequestLookupMeasure", "record=$stored B; $polls STATE polls stored $stateBytes B, file +${afterState - beforeState} B; " +
            "$polls FULL polls stored $fullBytes B, file +${afterFull - afterState} B; STATE reply ${state.toString().length} chars")
    }

    @Test fun stateViewReportsWaitingDeadlinesFailuresCompactedIdentitiesAndOwnership() = isolated { db, store, engine ->
        val now = System.currentTimeMillis()
        val base = large(now)
        store.insert(base.copy(requestId = "waiting", traceId = "waiting", idempotencyKey = null, state = RequestState.AWAITING_APPROVAL,
            approvalExpiresAtMs = now + 60_000, result = null))
        store.insert(base.copy(requestId = "failed", traceId = "failed", idempotencyKey = null, state = RequestState.FAILED,
            errorCode = "TIMEOUT", errorMessage = "x".repeat(1000), result = null))
        store.insert(base.copy(requestId = "theirs", traceId = "theirs", idempotencyKey = null, agentId = "someone-else"))
        store.insert(base.copy(requestId = "compacted", traceId = "compacted", idempotencyKey = null, updatedAtMs = now - 9 * 86_400_000L))
        assertEquals(1, StorageRetention(db, { RetentionPolicy(7) }, {}).maintain(now, 10).requests)
        suspend fun state(id: String) = engine.submit(InvocationRequest(agentId = agent, capabilityId = "requests.get",
            arguments = buildJsonObject { put("requestId", id); put("view", "STATE") }))

        val waiting = state("waiting").result!!.output.jsonObject
        assertEquals("AWAITING_APPROVAL", waiting["state"]!!.jsonPrimitive.content)
        assertEquals(false, waiting["terminal"]!!.jsonPrimitive.boolean)
        assertEquals(now + 60_000, waiting["approvalExpiresAtMs"]!!.jsonPrimitive.long)
        assertFalse(waiting.containsKey("fullRecord"))
        val failed = state("failed").result!!.output.jsonObject
        assertEquals("TIMEOUT", failed["errorCode"]!!.jsonPrimitive.content)
        assertEquals(300, failed["errorMessage"]!!.jsonPrimitive.content.length)
        val compacted = state("compacted").result!!.output.jsonObject
        assertEquals(true, compacted["payloadExpired"]!!.jsonPrimitive.boolean)
        assertEquals("SUCCEEDED", compacted["state"]!!.jsonPrimitive.content)
        assertFalse(compacted.containsKey("fullRecord"))

        val theirs = state("theirs")
        assertEquals(RequestState.FAILED, theirs.state); assertEquals("POLICY_DENIED", theirs.errorCode)
        val missing = state("not-yet-recorded")
        assertEquals("NOT_FOUND", missing.errorCode)
        assertTrue(missing.errorMessage!!.contains("not evidence it never ran"))
    }
}
