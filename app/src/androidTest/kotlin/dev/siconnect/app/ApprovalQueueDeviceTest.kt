package dev.siconnect.app

import androidx.test.platform.app.InstrumentationRegistry
import dev.siconnect.app.data.*
import dev.siconnect.core.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The waiting-approval cap on the phone's SQLite store, in a disposable database. Approval prompts
 * are recorded, not posted: no owner notification, identity or record is touched.
 */
class ApprovalQueueDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun simultaneousRequestsAtNineteenWaitingAdmitExactlyOneOnSqlite() {
        val name = "approval-queue-${UUID.randomUUID()}.db"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            SIConnectDb(context, name).use { db ->
                val store = SqlRequestStore(db)
                var barrier: CyclicBarrier? = null
                val executions = AtomicInteger()
                fun capability(id: String, risk: RiskClass, gated: Boolean) = object : Capability {
                    override val descriptor = CapabilityDescriptor(id, title = id, description = "disposable fixture", backend = BackendKind.NATIVE,
                        risk = risk, inputSchema = objectSchema { string("value", "a value") })
                    override fun availability(): Availability { if (gated) barrier?.await(10, TimeUnit.SECONDS); return Availability.IMPLEMENTED }
                    override suspend fun execute(args: JsonObject, ctx: ExecutionContext): CapabilityResult {
                        if (gated) executions.incrementAndGet(); return CapabilityResult(JsonObject(emptyMap()), BackendKind.NATIVE)
                    }
                }
                val registry = CapabilityRegistry().apply {
                    register(capability("fixture.change", RiskClass.HIGH_IMPACT, true)); register(capability("fixture.read", RiskClass.READ_ONLY, false))
                }
                val requested = CopyOnWriteArrayList<String>()
                val approvals = object : ApprovalGate {
                    override fun approvalRequested(record: RequestRecord) { requested += record.requestId }
                    override fun approvalClosed(record: RequestRecord) {}
                }
                val grant = { id: String -> AgentGrant(id, id, scopes = listOf("fixture.*"), autoApproveUpTo = RiskClass.READ_ONLY) }
                val engine = ExecutionEngine("fixture-device", registry, PolicyEngine(), store, {}, approvals, { grant(it) }, { DeviceControls() }, scope)
                fun request(agent: String, cap: String, value: String) =
                    InvocationRequest(agentId = agent, capabilityId = cap, arguments = buildJsonObject { put("value", value) })

                runBlocking { repeat(MAX_WAITING_APPROVALS_PER_AGENT - 1) { engine.submit(request("fixture-a", "fixture.change", "pre$it")) } }
                assertEquals(MAX_WAITING_APPROVALS_PER_AGENT - 1, store.waitingApprovalCount("fixture-a"))
                val contenders = 8
                barrier = CyclicBarrier(contenders + 1)
                val (mine, other, read) = runBlocking(Dispatchers.IO) {
                    val mine = List(contenders) { async { engine.submit(request("fixture-a", "fixture.change", "race$it")) } }
                    val other = async { engine.submit(request("fixture-b", "fixture.change", "other")) }
                    val read = async { engine.submit(request("fixture-a", "fixture.read", "read")) }
                    Triple(mine.awaitAll(), other.await(), read.await())
                }
                barrier = null
                assertEquals(1, mine.count { it.state == RequestState.AWAITING_APPROVAL })
                assertEquals(contenders - 1, mine.count { it.state == RequestState.DENIED && it.errorCode == "APPROVAL_QUEUE_FULL" })
                assertEquals(MAX_WAITING_APPROVALS_PER_AGENT, store.waitingApprovalCount("fixture-a"))
                assertEquals(RequestState.AWAITING_APPROVAL, other.state)
                assertEquals(RequestState.SUCCEEDED, read.state)
                assertEquals(MAX_WAITING_APPROVALS_PER_AGENT + 1, requested.size)
                assertTrue(mine.filter { it.state == RequestState.DENIED }.none { it.requestId in requested })
                // Each refusal is durable with one transition and no execution.
                mine.filter { it.state == RequestState.DENIED }.forEach { assertEquals(RequestState.DENIED, store.get(it.requestId)!!.state) }
                assertEquals(0, executions.get())

                val oldest = store.listByStates(setOf(RequestState.AWAITING_APPROVAL)).first { it.agentId == "fixture-a" }
                assertEquals(RequestState.CANCELLED, runBlocking { engine.cancel(oldest.requestId, "fixture-a") }!!.state)
                assertEquals(RequestState.AWAITING_APPROVAL, runBlocking { engine.submit(request("fixture-a", "fixture.change", "after-cancel")) }.state)
                assertEquals(RequestState.DENIED, runBlocking { engine.submit(request("fixture-a", "fixture.change", "full-again")) }.state)
            }
        } finally { scope.cancel(); context.deleteDatabase(name) }
    }
}
