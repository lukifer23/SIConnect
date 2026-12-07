package dev.siconnect.app.automation

import dev.siconnect.app.capabilities.Reminder

/** Plain-language owner wording for a stored reminder state. Never infers more than the record shows. */
internal object ReminderOutcome {
    fun describe(r:Reminder):String {
        val kind=if(r.countdownSeconds!=null) "countdown" else "reminder"
        return when(r.state) {
            "SCHEDULED"->"This $kind is scheduled."
            "BLOCKED"->"This $kind is blocked: ${r.error ?: "Android did not accept the schedule"}."
            "FIRING"->"Time is up. SIConnect is posting the alert now."
            "AWAITING_APPROVAL"->"Time is up. The alert is waiting for your approval."
            "CANCELLING"->"Cancellation requested while the alert was being delivered. SIConnect will record whether it was shown."
            "CANCELLED"->"This $kind was cancelled before its alert was posted."
            "SUCCEEDED"->"Time was already up. The alert was posted."
            "MISSED"->"This $kind was missed while the phone could not deliver it."
            "UNKNOWN_OUTCOME"->"The alert may have been posted. Check notifications; SIConnect will not post it again."
            "FAILED"->"The alert could not be posted${r.error?.let {": $it"} ?: ""}."
            "DENIED","EXPIRED"->"The alert was not posted (${r.state.lowercase()})."
            else->"State: ${r.state.lowercase()}"
        }
    }
    /** Owner message after a cancel request returned [r]. Only CANCELLED means nothing will be shown. */
    fun afterCancel(r:Reminder)=if(r.state=="CANCELLED") "${if(r.countdownSeconds!=null) "Countdown" else "Reminder"} cancelled" else describe(r)
}
