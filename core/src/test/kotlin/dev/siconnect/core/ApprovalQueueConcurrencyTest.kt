package dev.siconnect.core

import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse

/** Holds each contender after policy evaluation until all have arrived, so they reach admission together. */
class GatedCapability(id: String, private val gate: () -> CyclicBarrier?) : Capability {
    val executions = AtomicInteger()
    override val descriptor = CapabilityDescriptor(id = id, title = id, description = "test", backend = BackendKind.NATIVE,
        risk = RiskClass.HIGH_IMPACT, sideEffects = listOf("changes something"), inputSchema = objectSchema { string("value", "a value") })
    override fun availability(): Availability { gate()?.await(10, TimeUnit.SECONDS); return Availability.IMPLEMENTED }
    override suspend fun execute(args: JsonObject, ctx: ExecutionContext): CapabilityResult {
        executions.incrementAndGet(); return CapabilityResult(JsonObject(emptyMap()), BackendKind.NATIVE)
    }
}

class ApprovalQueueConcurrencyTest {
    private val store = MemoryStore()
    private val approvals = RecordingApprovals()
    private val clock = FakeClock()
    private val registry = CapabilityRegistry()
    private var barrier: CyclicBarrier? = null
    private val gated = GatedCapability("files.delete") { barrier }.also(registry::register)
    private val read = CountingCapability("device.status", RiskClass.READ_ONLY).also(registry::register)
    /** Same risk and argument shape as the app's requests.cancel. */
    private val cancel = object : Capability {
        val executions = AtomicInteger()
        override val descriptor = CapabilityDescriptor(id = "requests.cancel", title = "Cancel your own request", description = "test",
            backend = BackendKind.NATIVE, risk = RiskClass.LOW_IMPACT, inputSchema = objectSchema { string("requestId", "Request ID", true) })
        override fun availability() = Availability.IMPLEMENTED
        override suspend fun execute(args: JsonObject, ctx: ExecutionContext): CapabilityResult {
            executions.incrementAndGet(); return CapabilityResult(JsonObject(emptyMap()), BackendKind.NATIVE)
        }
    }.also(registry::register)
    private val grants = mapOf(
        "writer" to AgentGrant("writer", "Writer", scopes = listOf("*"), autoApproveUpTo = RiskClass.MODERATE_IMPACT),
        "second" to AgentGrant("second", "Second", scopes = listOf("*"), autoApproveUpTo = RiskClass.MODERATE_IMPACT),
        // The scopes and approval level a newly paired provider receives.
        "paired" to AgentGrant("paired", "Paired", scopes = listOf("device.*", "requests.*", "files.*"), autoApproveUpTo = RiskClass.READ_ONLY),
    )
    private val engine = ExecutionEngine("dev1", registry, PolicyEngine(), store, {}, approvals, { grants[it] }, { DeviceControls() },
        CoroutineScope(SupervisorJob() + Dispatchers.Default), clock)

    private fun submit(agent: String, cap: String = "files.delete", value: String = "v") =
        runBlocking { engine.submit(InvocationRequest(agentId = agent, capabilityId = cap, arguments = args("value" to value))) }
    private fun waiting(agent: String) = store.listByStates(setOf(RequestState.AWAITING_APPROVAL)).count { it.agentId == agent }

    @Test fun simultaneousRequestsAtNineteenWaitingAdmitExactlyOneAndNotifyOnlyCommittedOnes() {
        repeat(MAX_WAITING_APPROVALS_PER_AGENT - 1) { assertEquals(RequestState.AWAITING_APPROVAL, submit("writer", value = "pre$it").state) }
        val contenders = 8
        barrier = CyclicBarrier(contenders + 1) // plus one request from a separate agent
        val (mine, theirs, unrelated) = runBlocking(Dispatchers.IO) {
            val mine = List(contenders) { i -> async { engine.submit(InvocationRequest(agentId = "writer", capabilityId = "files.delete", arguments = args("value" to "race$i"))) } }
            val theirs = async { engine.submit(InvocationRequest(agentId = "second", capabilityId = "files.delete", arguments = args("value" to "other"))) }
            val unrelated = async { engine.submit(InvocationRequest(agentId = "writer", capabilityId = "device.status")) }
            Triple(mine.awaitAll(), theirs.await(), unrelated.await())
        }
        barrier = null
        assertEquals(1, mine.count { it.state == RequestState.AWAITING_APPROVAL }, "exactly one more waits")
        val refused = mine.filter { it.state == RequestState.DENIED }
        assertEquals(contenders - 1, refused.size)
        assertTrue(refused.all { it.errorCode == "APPROVAL_QUEUE_FULL" })
        assertEquals(MAX_WAITING_APPROVALS_PER_AGENT, waiting("writer"))
        assertEquals(RequestState.AWAITING_APPROVAL, theirs.state, "a separate agent's queue is its own")
        assertEquals(RequestState.SUCCEEDED, unrelated.state, "an unrelated read still runs")
        assertEquals(MAX_WAITING_APPROVALS_PER_AGENT + 1, approvals.requested.size, "the owner hears only of committed waiting requests")
        assertTrue(refused.none { it.requestId in approvals.requested })
        assertEquals(0, gated.executions.get())

        // Cancellation frees exactly one place.
        val oldest = store.listByStates(setOf(RequestState.AWAITING_APPROVAL)).first { it.agentId == "writer" }
        assertEquals(RequestState.CANCELLED, runBlocking { engine.cancel(oldest.requestId, "writer") }!!.state)
        assertEquals(RequestState.AWAITING_APPROVAL, submit("writer", value = "after-cancel").state)
        assertEquals(RequestState.DENIED, submit("writer", value = "full-again").state)
        // Expiry frees them all.
        clock.now += 11 * 60_000
        engine.expireStale()
        assertEquals(0, waiting("writer"))
        assertEquals(RequestState.AWAITING_APPROVAL, submit("writer", value = "after-expiry").state)
        assertEquals(0, gated.executions.get())
    }

    @Test fun adviceAtTheLimitOffersOnlyStepsThisIdentityCanTake() {
        repeat(MAX_WAITING_APPROVALS_PER_AGENT) { submit("paired", value = "p$it") }
        val full = submit("paired", value = "one-too-many")
        assertEquals("APPROVAL_QUEUE_FULL", full.errorCode)
        assertFalse(full.errorMessage!!.contains("withdraw ones you no longer need"))
        assertTrue(full.errorMessage!!.contains("would need owner approval"))
        assertTrue(full.errorMessage!!.contains("approvalExpiresAtMs"))
        // The advice is right: this identity's own cancel would itself need approval, so it is refused too.
        val target = store.listByStates(setOf(RequestState.AWAITING_APPROVAL)).first { it.agentId == "paired" }
        val selfCancel = runBlocking { engine.submit(InvocationRequest(agentId = "paired", capabilityId = "requests.cancel",
            arguments = JsonObject(mapOf("requestId" to kotlinx.serialization.json.JsonPrimitive(target.requestId))))) }
        assertEquals("APPROVAL_QUEUE_FULL", selfCancel.errorCode)
        assertEquals(0, cancel.executions.get())
        // An identity that may cancel unprompted is told so.
        repeat(MAX_WAITING_APPROVALS_PER_AGENT) { submit("writer", value = "w$it") }
        assertTrue(submit("writer", value = "w-over").errorMessage!!.contains("requests_cancel"))
    }
}
