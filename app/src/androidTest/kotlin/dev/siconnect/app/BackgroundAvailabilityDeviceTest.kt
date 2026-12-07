package dev.siconnect.app

import android.app.ActivityManager
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import dev.siconnect.app.data.AgentRecord
import dev.siconnect.app.transport.ConnectionState
import dev.siconnect.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

/**
 * What still works in a process Android started without any SIConnect activity. It runs with
 * whatever backend state the phone is in and reports it. The read uses a disposable read-only
 * identity through the real engine and policy, not a hosted provider.
 */
class BackgroundAvailabilityDeviceTest {
    @Test fun gatewayAndAnAuthorizedReadWorkWithTheOwnerUiClosed(): Unit = runBlocking {
        val g = InstrumentationRegistry.getInstrumentation().targetContext.graph
        val started = System.currentTimeMillis()
        g.ready.await()
        val am = g.context.getSystemService(ActivityManager::class.java)
        assertTrue("No SIConnect activity is open", am.appTasks.none { (it.taskInfo?.numActivities ?: 0) > 0 })
        assumeGatewayEnabled(g)
        val online = withTimeoutOrNull(30_000) { g.gateway.state.first { it == ConnectionState.ONLINE } }
        assertNotNull("Gateway acknowledged the phone with no owner UI (state ${g.gateway.state.value})", online)
        val onlineMs = System.currentTimeMillis() - started

        val id = "background-read-test-${UUID.randomUUID()}"
        g.agents.put(AgentRecord(AgentGrant(id, "Disposable background read", scopes = listOf("device.battery"),
            autoApproveUpTo = RiskClass.READ_ONLY, allowSharedScreen = false, expiresAtMs = System.currentTimeMillis() + 120_000),
            "", System.currentTimeMillis(), tokenHint = "Background availability test only"))
        try {
            val read = g.engine.submit(InvocationRequest(agentId = id, capabilityId = "device.battery"), Origin.REMOTE)
            assertEquals(read.errorMessage, RequestState.SUCCEEDED, read.state)
            assertEquals(BackendKind.NATIVE, read.result!!.backend)
            assertTrue(read.result!!.output.jsonObject.containsKey("level") || read.result!!.output.jsonObject.isNotEmpty())
            Log.i("BackgroundAvailability", "gatewayOnlineMs=$onlineMs backendAvailable=${g.privileged.available()} " +
                "backendSetupPhase=${g.bootstrap.status.value.phase} observerFailures=${g.bootstrap.recoveryObservers.failures.value.keys} " +
                "observers=${g.bootstrap.recoveryObservers.registered()} readState=${read.state} readMs=${read.updatedAtMs - read.createdAtMs}")
        } finally { g.agents.delete(id) }
    }

    private fun assumeGatewayEnabled(g: RuntimeGraph) =
        org.junit.Assume.assumeTrue("Prerequisite: the owner's saved gateway connection is enabled", g.settings.gateway.value.enabled)
}
