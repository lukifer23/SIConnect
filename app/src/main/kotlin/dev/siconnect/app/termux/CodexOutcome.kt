package dev.siconnect.app.termux

import dev.siconnect.core.RequestRecord
import dev.siconnect.core.RequestState
import kotlinx.serialization.json.*

/**
 * What a codex.execute parent observed about its termux.execute child. Each phase names evidence
 * SIConnect holds: the child request's state, the Termux journal's dispatch record, and Termux's
 * result callback. Termux gives no start signal, so no phase claims a process is running, and
 * SIConnect never verifies the requested task's effects; [CodexReport] repeats what Codex printed.
 */
internal enum class CodexPhase(val owner:String) {
    /** The child was denied, expired, cancelled or rejected and the journal shows no dispatch. Nothing ran. */
    NOT_LAUNCHED("Not launched"),
    /** The child is waiting for owner approval. Nothing has been sent to Termux. */
    AWAITING_OWNER_APPROVAL("Launch waiting for approval"),
    /** The child request exists and is still being checked. Nothing has been sent to Termux. */
    CHILD_CREATED("Launch being checked"),
    /** The child was allowed but the journal shows no dispatch yet. It may still be sent before its deadline. */
    ADMITTED_NOT_DISPATCHED("Allowed · not yet sent to Termux"),
    /** SIConnect handed the command to Termux; no result callback has arrived. It may be running, finished or never started. */
    DISPATCHED_NO_CALLBACK("Sent to Termux · no result yet"),
    /** Termux reported a non-zero exit or an execution error. Effects may be partial. */
    PROCESS_FAILED("Process failed"),
    /** Termux reported exit 0. The task's requested effects are not verified. */
    PROCESS_EXITED("Process exited · task unverified"),
    /** The child ended without dispatch or result evidence that settles it (for example interrupted). */
    OUTCOME_UNKNOWN("Check outcome"),
}

/** Outcomes earlier builds stored, shown with what they actually established. */
internal val LEGACY_CODEX_OUTCOMES=mapOf("RUNNING" to "Launch receipt · no result seen")

/** Phases whose child may still change: the Activity screen follows the journal for these. */
internal val CODEX_UNSETTLED_OUTCOMES=setOf("RUNNING","AWAITING_OWNER_APPROVAL","CHILD_CREATED","ADMITTED_NOT_DISPATCHED","DISPATCHED_NO_CALLBACK")

/** Codex's own final JSONL event. This is Codex's report, not independent verification. */
internal enum class CodexReport { TURN_COMPLETED, TURN_FAILED, NOT_REPORTED, OUTPUT_TRUNCATED, NO_OUTPUT }

internal data class CodexOutcome(val phase:CodexPhase,val report:CodexReport) {
    companion object {
        /** [native] is the Termux journal entry (or the child's stored copy of it), when one exists. */
        fun classify(child:RequestRecord,native:JsonObject?):CodexOutcome {
            val callback=native?.get("callbackReceived")?.jsonPrimitive?.booleanOrNull==true
            val succeeded=native?.get("commandSucceeded")?.jsonPrimitive?.booleanOrNull
            val dispatched=native?.get("phase")?.jsonPrimitive?.contentOrNull=="DISPATCHING"
            val phase=when {
                // Termux's own callback settles the process, whatever the child request did meanwhile.
                callback -> if(succeeded==true) CodexPhase.PROCESS_EXITED else CodexPhase.PROCESS_FAILED
                // A dispatch is not undone by cancelling or expiring the child: Termux has no stop contract.
                dispatched || child.errorCode=="TERMUX_OUTCOME_PENDING" -> CodexPhase.DISPATCHED_NO_CALLBACK
                else -> when(child.state) {
                    RequestState.DENIED,RequestState.EXPIRED,RequestState.CANCELLED,RequestState.FAILED -> CodexPhase.NOT_LAUNCHED
                    RequestState.AWAITING_APPROVAL -> CodexPhase.AWAITING_OWNER_APPROVAL
                    RequestState.RECEIVED,RequestState.VALIDATED -> CodexPhase.CHILD_CREATED
                    RequestState.APPROVED,RequestState.EXECUTING,RequestState.VERIFYING -> CodexPhase.ADMITTED_NOT_DISPATCHED
                    // termux.execute succeeds only from a recorded callback.
                    RequestState.SUCCEEDED -> CodexPhase.PROCESS_EXITED
                    RequestState.UNKNOWN_OUTCOME ->
                        if(child.errorCode=="TERMUX_COMMAND_FAILED") CodexPhase.PROCESS_FAILED else CodexPhase.OUTCOME_UNKNOWN
                }
            }
            return CodexOutcome(phase,report(native))
        }

        /** Reads the last turn.completed / turn.failed / error event from bounded JSONL stdout. */
        fun report(native:JsonObject?):CodexReport {
            val stdout=native?.get("stdout")?.let {(it as? JsonPrimitive)?.contentOrNull}
            if(stdout.isNullOrBlank()) return CodexReport.NO_OUTPUT
            // Truncation keeps the head; a visible event is then not necessarily the final one.
            if(native?.get("stdoutTruncated")?.jsonPrimitive?.booleanOrNull==true) return CodexReport.OUTPUT_TRUNCATED
            var last:CodexReport?=null
            for(line in stdout.lineSequence()) {
                val text=line.trim()
                if(!text.startsWith("{")) continue
                val type=runCatching {Json.parseToJsonElement(text).jsonObject["type"]?.jsonPrimitive?.contentOrNull}.getOrNull()
                when(type) {
                    "turn.completed" -> last=CodexReport.TURN_COMPLETED
                    "turn.failed","error" -> last=CodexReport.TURN_FAILED
                }
            }
            return last ?: CodexReport.NOT_REPORTED
        }
    }
}
