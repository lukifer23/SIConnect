package dev.siconnect.core

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/**
 * Real threads, real dispatcher. A provider-backed availability probe that stalls inside dispatch
 * must not hold the engine's global lock against other agents' requests or cancellations.
 */
class ExecutionLockTest {
    @Test fun aStalledProviderProbeDoesNotBlockAnotherAgentsReadOrCancellation() = runBlocking {
        val runtime = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stall = CountDownLatch(1)
        val stalled = CountDownLatch(1)
        val probes = AtomicInteger()
        val provider = object : Capability {
            override val descriptor = CapabilityDescriptor("documents.read", title = "Slow provider", description = "Availability blocks like a cold document provider",
                inputSchema = objectSchema(), backend = BackendKind.NATIVE, risk = RiskClass.READ_ONLY)
            override fun availability() = Availability.IMPLEMENTED
            // Call 1 is admission in submit(); call 2 is the pre-dispatch check that used to run under the lock.
            override fun availability(arguments: JsonObject): Availability {
                if (probes.incrementAndGet() == 2) { stalled.countDown(); stall.await(10, TimeUnit.SECONDS) }
                return Availability.IMPLEMENTED
            }
            override suspend fun execute(args: JsonObject, ctx: ExecutionContext) = CapabilityResult(JsonObject(emptyMap()), BackendKind.NATIVE)
        }
        val cheap = CountingCapability("device.battery", RiskClass.READ_ONLY)
        val gated = CountingCapability("device.write", RiskClass.HIGH_IMPACT)
        val registry = CapabilityRegistry().apply { register(provider); register(cheap); register(gated) }
        val store = MemoryStore()
        val approvals = RecordingApprovals()
        val engine = ExecutionEngine("d", registry, PolicyEngine(), store, {}, approvals,
            { AgentGrant(it, it, scopes = listOf("*"), autoApproveUpTo = RiskClass.LOW_IMPACT) }, { DeviceControls() }, runtime)
        try {
            val pending = engine.submit(InvocationRequest(requestId = "pending", agentId = "grok", capabilityId = "device.write", arguments = args("value" to "x")))
            assertEquals(RequestState.AWAITING_APPROVAL, pending.state)

            val slow = runtime.async { engine.submit(InvocationRequest(requestId = "slow", agentId = "dot", capabilityId = "documents.read")) }
            assertTrue(stalled.await(5, TimeUnit.SECONDS), "provider probe should be stalled in dispatch")

            val read = withTimeout(3_000) { runtime.async { engine.submit(InvocationRequest(requestId = "read", agentId = "grok", capabilityId = "device.battery")) }.await() }
            assertEquals(RequestState.SUCCEEDED, read.state)
            val cancelled = withTimeout(3_000) { runtime.async { engine.cancel("pending", "owner") }.await() }
            assertEquals(RequestState.CANCELLED, cancelled?.state)
            assertEquals(listOf("pending"), approvals.closed.toList())
            assertFalse(slow.isCompleted, "the delayed provider is still in its probe")

            stall.countDown()
            assertEquals(RequestState.SUCCEEDED, withTimeout(5_000) { slow.await() }.state)
            assertEquals(3, probes.get(), "admission, pre-dispatch and in-job dispatch checks each ran once")
            assertEquals(0, gated.executions.get())
        } finally {
            stall.countDown(); runtime.cancel()
        }
    }

    @Test fun cancellationDuringAStalledPreDispatchProbeWinsAndNothingRuns() = runBlocking {
        val runtime = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stall = CountDownLatch(1)
        val stalled = CountDownLatch(1)
        val probes = AtomicInteger()
        val executions = AtomicInteger()
        val capability = object : Capability {
            override val descriptor = CapabilityDescriptor("documents.write", title = "Slow write", description = "Approved write with a slow probe",
                inputSchema = objectSchema(), backend = BackendKind.NATIVE, risk = RiskClass.HIGH_IMPACT, sideEffects = listOf("Writes"))
            override fun availability() = Availability.IMPLEMENTED
            override fun availability(arguments: JsonObject): Availability {
                // Call 1: submit. Call 2: resolveApproval. Call 3: pre-dispatch check, outside the lock.
                if (probes.incrementAndGet() == 3) { stalled.countDown(); stall.await(10, TimeUnit.SECONDS) }
                return Availability.IMPLEMENTED
            }
            override suspend fun execute(args: JsonObject, ctx: ExecutionContext): CapabilityResult {
                executions.incrementAndGet(); return CapabilityResult(JsonObject(emptyMap()), BackendKind.NATIVE)
            }
        }
        val engine = ExecutionEngine("d", CapabilityRegistry().apply { register(capability) }, PolicyEngine(), MemoryStore(), {}, RecordingApprovals(),
            { AgentGrant(it, it, scopes = listOf("*"), autoApproveUpTo = RiskClass.LOW_IMPACT) }, { DeviceControls() }, runtime)
        try {
            val waiting = engine.submit(InvocationRequest(requestId = "write", agentId = "dot", capabilityId = "documents.write"))
            assertEquals(RequestState.AWAITING_APPROVAL, waiting.state)
            val approving = runtime.async { engine.resolveApproval("write", true, "owner", waiting.argsHash) }
            assertTrue(stalled.await(5, TimeUnit.SECONDS))
            // APPROVED and not yet EXECUTING: the cancel commits first, so the later EXECUTING CAS must fail.
            assertEquals(RequestState.CANCELLED, withTimeout(3_000) { engine.cancel("write", "owner") }?.state)
            stall.countDown()
            assertEquals(RequestState.CANCELLED, withTimeout(5_000) { approving.await() }.state)
            assertEquals(0, executions.get())
        } finally {
            stall.countDown(); runtime.cancel()
        }
    }
}
