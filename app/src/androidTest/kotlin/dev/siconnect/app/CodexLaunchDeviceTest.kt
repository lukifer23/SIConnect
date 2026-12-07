package dev.siconnect.app

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import dev.siconnect.app.data.AgentRecord
import dev.siconnect.app.termux.CodexLaunch
import dev.siconnect.app.termux.TermuxBridge
import dev.siconnect.core.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

/**
 * One harmless, bounded Codex run through the real codex.execute → termux.execute path, in a
 * disposable Termux workspace under a disposable identity. Logs phases and exit status only.
 */
class CodexLaunchDeviceTest {
    private val bin = "/data/data/com.termux/files/usr/bin/"
    private val entry = "/data/data/com.termux/files/usr/lib/node_modules/@openai/codex/bin/codex.js"
    /** The owner-installed compatibility launcher (docs/termux-integration.md); it supplies DNS and CA setup the plain Node route lacks here. */
    private val compatibility = "/data/data/com.termux/files/home/.siconnect/bin/codex-android"

    @Test fun aHarmlessCodexRunReportsOnlyObservedLaunchPhasesAndItsLateResult() = runBlocking {
        val g = InstrumentationRegistry.getInstrumentation().targetContext.graph; g.ready.await()
        val status = withContext(Dispatchers.IO) { TermuxBridge.get(g.context).status() }
        assumeTrue("Prerequisite: Termux with RUN_COMMAND granted to SIConnect", status.installed && status.serviceAvailable && status.runCommandPermissionGranted)
        assumeTrue("Prerequisite: owner has remote execution enabled", g.settings.controls.value.remoteExecutionEnabled)
        val id = "codex-launch-test-${UUID.randomUUID()}"
        val workspace = "/data/data/com.termux/files/home/siconnect-codex-acceptance-${UUID.randomUUID()}"
        g.agents.put(AgentRecord(AgentGrant(id, "Disposable Codex launch acceptance", scopes = listOf("codex.execute", "termux.*"),
            autoApproveUpTo = RiskClass.HIGH_IMPACT, shellMode = ShellMode.BROAD, allowSharedScreen = false,
            expiresAtMs = System.currentTimeMillis() + 600_000), "", System.currentTimeMillis(), tokenHint = "Codex launch acceptance only"))
        suspend fun shell(script: String) = g.engine.submit(InvocationRequest(agentId = id, capabilityId = "termux.execute", arguments = buildJsonObject {
            put("executable", bin + "sh"); put("arguments", JsonArray(listOf(JsonPrimitive("-c"), JsonPrimitive(script))))
            put("timeoutMs", 20_000); put("maxOutputBytes", 4096)
        }), Origin.REMOTE)
        var settled = false
        try {
            val probe = shell("mkdir -p '$workspace' && if [ -f '$entry' ] && [ -x '${bin}node' ]; then echo CODEX_PRESENT; else echo CODEX_MISSING; fi; " +
                "if [ -f '$compatibility' ]; then echo LAUNCHER_PRESENT; fi")
            assertEquals(probe.errorMessage, RequestState.SUCCEEDED, probe.state)
            val probed = probe.result!!.output.jsonObject["stdout"]!!.jsonPrimitive.content
            val present = probed.contains("CODEX_PRESENT")
            val useCompatibility = probed.contains("LAUNCHER_PRESENT")
            if (!present) Log.i("CodexAcceptance", "prerequisite missing: Codex npm entrypoint or Termux node not installed")
            assumeTrue("Prerequisite: Codex installed in Termux at $entry with Termux node", present)

            val started = System.currentTimeMillis()
            val parent = g.engine.submit(InvocationRequest(agentId = id, capabilityId = "codex.execute", arguments = buildJsonObject {
                if (useCompatibility) put("androidCompatibilityLauncher", compatibility) else put("nodeEntrypoint", entry)
                put("cwd", workspace); put("allowOutsideGitRepository", true); put("timeoutMs", 90_000)
                put("prompt", "Reply with the single word ok. Do not run any commands and do not create, change or delete any files.")
            }, expiresAtMs = System.currentTimeMillis() + 120_000), Origin.REMOTE)
            val out = parent.result!!.output.jsonObject
            val childId = CodexLaunch.childRequestId(parent.requestId)
            assertEquals(childId, out["executionId"]!!.jsonPrimitive.content)
            assertEquals(parent.requestId, g.requests.get(childId)!!.parentRequestId)
            val phase = out["outcome"]!!.jsonPrimitive.content
            assertTrue(phase, phase in setOf("PROCESS_EXITED", "PROCESS_FAILED", "DISPATCHED_NO_CALLBACK"))
            assertEquals(true, out["dispatchAttempted"]!!.jsonPrimitive.boolean)
            assertEquals(false, out["processStartObserved"]!!.jsonPrimitive.boolean)
            assertEquals(false, out["taskOutcomeVerified"]!!.jsonPrimitive.boolean)
            if (phase == "DISPATCHED_NO_CALLBACK") assertEquals("termux_result", out["continuation"]!!.jsonObject["tool"]!!.jsonPrimitive.content)

            // The late-result lookup on the exact execution ID settles it without a second run.
            var journal = TermuxBridge.get(g.context).result(id, childId)
            val waitUntil = System.currentTimeMillis() + 180_000
            while (journal["callbackReceived"]?.jsonPrimitive?.booleanOrNull != true && System.currentTimeMillis() < waitUntil) {
                delay(2_000); journal = TermuxBridge.get(g.context).result(id, childId)
            }
            val callback = journal["callbackReceived"]?.jsonPrimitive?.booleanOrNull == true
            settled = callback
            val late = dev.siconnect.app.termux.CodexOutcome.classify(g.requests.get(childId)!!, journal)
            Log.i("CodexAcceptance", "launcher=${if (useCompatibility) "compatibility" else "node"} parentPhase=$phase parentMs=${parent.updatedAtMs - started} callback=$callback latePhase=${late.phase} " +
                "report=${late.report} exit=${journal["exitCode"]} truncated=${journal["stdoutTruncated"]} childState=${g.requests.get(childId)!!.state}")
            assertTrue("Termux reported a result within three minutes", callback)
            assertTrue(late.phase.name, late.phase.name in setOf("PROCESS_EXITED", "PROCESS_FAILED"))
            assertEquals(1, g.db.readableDatabase.rawQuery("SELECT count(*) FROM requests WHERE parent_request_id=?", arrayOf(parent.requestId))
                .use { it.moveToFirst(); it.getInt(0) })
        } finally {
            withContext(NonCancellable) {
                runCatching { shell("rm -rf '$workspace'") }
                if (settled || g.requests.historyPage(limit = 50, agentId = id).none { it.capabilityId == "codex.execute" }) g.agents.delete(id)
                else g.revokeAgentFromOwner(id) // keep uncertain evidence; never delete it
            }
        }
    }
}
