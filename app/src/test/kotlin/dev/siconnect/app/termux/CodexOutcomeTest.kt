package dev.siconnect.app.termux

import dev.siconnect.core.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CodexOutcomeTest {
    private fun child(state:RequestState,error:String?=null)=RequestRecord("codex-termux-x","t","agent","d","termux.execute",
        arguments=JsonObject(emptyMap()),argsHash="h",origin="REMOTE",state=state,createdAtMs=0,updatedAtMs=0,expiresAtMs=1,errorCode=error)
    private fun native(stdout:String?,truncated:Boolean=false,callback:Boolean=true,succeeded:Boolean?=true)=buildJsonObject {
        stdout?.let {put("stdout",it)};put("stdoutTruncated",truncated);put("callbackReceived",callback);succeeded?.let {put("commandSucceeded",it)}
    }
    private val completed="""{"type":"thread.started"}
{"type":"turn.started"}
{"type":"item.completed","item":{"type":"agent_message","text":"done"}}
{"type":"turn.completed","usage":{}}"""

    /** A Termux journal entry before any callback, as TermuxJournal.output() reports it. */
    private fun journal(phase:String)=buildJsonObject {put("phase",phase);put("callbackReceived",false)}

    @Test fun withoutJournalEvidenceEveryChildStateMapsToOnePhaseAndNoneClaimsRunningOrCompletion() {
        val cases=mapOf(
            child(RequestState.DENIED,"POLICY_DENIED") to CodexPhase.NOT_LAUNCHED,
            child(RequestState.EXPIRED) to CodexPhase.NOT_LAUNCHED,
            child(RequestState.CANCELLED) to CodexPhase.NOT_LAUNCHED,
            child(RequestState.FAILED,"TERMUX_PERMISSION_REQUIRED") to CodexPhase.NOT_LAUNCHED,
            child(RequestState.AWAITING_APPROVAL) to CodexPhase.AWAITING_OWNER_APPROVAL,
            child(RequestState.RECEIVED) to CodexPhase.CHILD_CREATED,
            child(RequestState.VALIDATED) to CodexPhase.CHILD_CREATED,
            child(RequestState.APPROVED) to CodexPhase.ADMITTED_NOT_DISPATCHED,
            child(RequestState.EXECUTING) to CodexPhase.ADMITTED_NOT_DISPATCHED,
            child(RequestState.UNKNOWN_OUTCOME,"TERMUX_OUTCOME_PENDING") to CodexPhase.DISPATCHED_NO_CALLBACK,
            child(RequestState.UNKNOWN_OUTCOME,"TERMUX_COMMAND_FAILED") to CodexPhase.PROCESS_FAILED,
            child(RequestState.UNKNOWN_OUTCOME,"INTERRUPTED") to CodexPhase.OUTCOME_UNKNOWN,
            child(RequestState.SUCCEEDED) to CodexPhase.PROCESS_EXITED,
        )
        for((record,phase) in cases) assertEquals(record.state.name+" "+record.errorCode,phase,CodexOutcome.classify(record,null).phase)
        assertTrue("Owner wording never claims task completion",CodexPhase.entries.none {it.owner.contains("complete",ignoreCase=true)})
        assertTrue("Owner wording never claims a process is running",CodexPhase.entries.none {it.owner.contains("running",ignoreCase=true)})
    }

    @Test fun onlyTheJournalDispatchRecordSaysTheCommandReachedTermux() {
        // Delayed dispatch: allowed and executing, but the journal is only prepared.
        assertEquals(CodexPhase.ADMITTED_NOT_DISPATCHED,CodexOutcome.classify(child(RequestState.EXECUTING),journal("PREPARED")).phase)
        assertEquals(CodexPhase.DISPATCHED_NO_CALLBACK,CodexOutcome.classify(child(RequestState.EXECUTING),journal("DISPATCHING")).phase)
        // A rejected service start is recorded as not dispatched.
        assertEquals(CodexPhase.NOT_LAUNCHED,CodexOutcome.classify(child(RequestState.FAILED,"TERMUX_SERVICE_UNAVAILABLE"),journal("NOT_DISPATCHED")).phase)
        // Interruption after dispatch: cancelling or expiring the child does not stop Termux.
        for(state in listOf(RequestState.CANCELLED,RequestState.EXPIRED,RequestState.UNKNOWN_OUTCOME))
            assertEquals(state.name,CodexPhase.DISPATCHED_NO_CALLBACK,CodexOutcome.classify(child(state,"INTERRUPTED"),journal("DISPATCHING")).phase)
    }

    @Test fun aLateCallbackAfterTheWaitEndedReportsTheObservedExit() {
        val pending=child(RequestState.UNKNOWN_OUTCOME,"TERMUX_OUTCOME_PENDING")
        assertEquals(CodexPhase.DISPATCHED_NO_CALLBACK,CodexOutcome.classify(pending,native(null,callback=false,succeeded=null)).phase)
        assertEquals(CodexPhase.PROCESS_EXITED,CodexOutcome.classify(pending,native(completed)).phase)
        // Nonzero exit, including one reported after the child was cancelled.
        assertEquals(CodexPhase.PROCESS_FAILED,CodexOutcome.classify(pending,native("",succeeded=false)).phase)
        assertEquals(CodexPhase.PROCESS_FAILED,CodexOutcome.classify(child(RequestState.CANCELLED),native("",succeeded=false)).phase)
    }

    @Test fun storedOutcomesFromEarlierBuildsAreNotShownAsRunning() {
        assertFalse(dev.siconnect.app.ui.outcomeLabel("RUNNING").contains("running",ignoreCase=true))
        assertTrue("RUNNING" in CODEX_UNSETTLED_OUTCOMES)
        assertEquals("Sent to Termux · no result yet",dev.siconnect.app.ui.outcomeLabel("DISPATCHED_NO_CALLBACK"))
    }

    @Test fun codexOwnJsonlReportIsReadButTruncationIsNeverGuessed() {
        assertEquals(CodexReport.TURN_COMPLETED,CodexOutcome.report(native(completed)))
        assertEquals(CodexReport.TURN_FAILED,CodexOutcome.report(native("""{"type":"turn.started"}
{"type":"turn.failed","error":{"message":"usage limit"}}""")))
        assertEquals(CodexReport.TURN_FAILED,CodexOutcome.report(native("""{"type":"error","message":"stream closed"}""")))
        assertEquals("A visible completion in truncated head output is not the final event",CodexReport.OUTPUT_TRUNCATED,CodexOutcome.report(native(completed,truncated=true)))
        assertEquals(CodexReport.NOT_REPORTED,CodexOutcome.report(native("plain text, then {not json")))
        assertEquals(CodexReport.NO_OUTPUT,CodexOutcome.report(native("")))
        assertEquals(CodexReport.NO_OUTPUT,CodexOutcome.report(null))
    }
}
