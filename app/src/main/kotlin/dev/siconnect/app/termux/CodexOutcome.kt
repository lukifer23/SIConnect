package dev.siconnect.app.termux

import dev.siconnect.core.RequestRecord
import dev.siconnect.core.RequestState
import kotlinx.serialization.json.*

/**
 * What a codex.execute parent knows about its termux.execute child. Phases describe the process
 * launch and exit only. SIConnect never independently verifies the requested task's effects, so
 * no phase claims task completion; [CodexReport] repeats what Codex itself printed, when readable.
 */
internal enum class CodexPhase(val owner:String) {
    /** The child was denied, expired, cancelled or rejected before Termux received it. Nothing ran. */
    NOT_LAUNCHED("Not launched"),
    /** The child is waiting for owner approval. Nothing has run yet. */
    AWAITING_OWNER_APPROVAL("Launch waiting for approval"),
    /** Termux accepted the launch; exit was not observed before the parent's deadline. */
    RUNNING("Launched · still running"),
    /** The process reported a non-zero exit or a Termux execution error. Effects may be partial. */
    PROCESS_FAILED("Process failed"),
    /** The process exited 0. The task's requested effects are not verified. */
    PROCESS_EXITED("Process exited · task unverified"),
    /** The child ended without an observable process result (for example interrupted mid-run). */
    OUTCOME_UNKNOWN("Check outcome"),
}

/** Codex's own final JSONL event. This is Codex's report, not independent verification. */
internal enum class CodexReport { TURN_COMPLETED, TURN_FAILED, NOT_REPORTED, OUTPUT_TRUNCATED, NO_OUTPUT }

internal data class CodexOutcome(val phase:CodexPhase,val report:CodexReport) {
    companion object {
        fun classify(child:RequestRecord,native:JsonObject?):CodexOutcome {
            val callback=native?.get("callbackReceived")?.jsonPrimitive?.booleanOrNull==true
            val succeeded=native?.get("commandSucceeded")?.jsonPrimitive?.booleanOrNull
            val phase=when(child.state) {
                RequestState.DENIED,RequestState.EXPIRED,RequestState.CANCELLED,RequestState.FAILED -> CodexPhase.NOT_LAUNCHED
                RequestState.AWAITING_APPROVAL -> CodexPhase.AWAITING_OWNER_APPROVAL
                RequestState.RECEIVED,RequestState.VALIDATED,RequestState.APPROVED,RequestState.EXECUTING,RequestState.VERIFYING -> CodexPhase.RUNNING
                RequestState.SUCCEEDED -> CodexPhase.PROCESS_EXITED
                RequestState.UNKNOWN_OUTCOME -> when {
                    // A callback committed to the journal after the core child gave up waiting.
                    callback && succeeded==true -> CodexPhase.PROCESS_EXITED
                    callback || child.errorCode=="TERMUX_COMMAND_FAILED" -> CodexPhase.PROCESS_FAILED
                    child.errorCode=="TERMUX_OUTCOME_PENDING" -> CodexPhase.RUNNING
                    else -> CodexPhase.OUTCOME_UNKNOWN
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
