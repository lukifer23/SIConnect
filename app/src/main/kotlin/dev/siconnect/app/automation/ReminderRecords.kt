package dev.siconnect.app.automation

import dev.siconnect.app.capabilities.Reminder
import dev.siconnect.app.data.AppJson
import dev.siconnect.app.data.JsonTable
import dev.siconnect.app.data.SIConnectDb
import dev.siconnect.core.CapabilityException
import java.util.concurrent.atomic.AtomicLong

/** One page of a caller's reminders. [next] is present only when another row exists. */
data class ReminderListPage(val reminders:List<Reminder>,val next:ReminderCursor?)

enum class ReminderView { UPCOMING, HISTORY }

/**
 * Opaque keyset position. Upcoming pages follow (fireAtMs ASC, id ASC); history pages follow
 * (fireAtMs DESC, id DESC). Equal times are ordered by ID, so a page boundary never repeats or
 * skips a row that has not changed state. The view is encoded so a cursor cannot be reused across views.
 */
data class ReminderCursor(val view:ReminderView,val fireAtMs:Long,val id:String) {
    fun encode():String = "r1."+java.util.Base64.getUrlEncoder().withoutPadding()
        .encodeToString("${view.name}\n$fireAtMs\n$id".toByteArray(Charsets.UTF_8))
    companion object {
        fun decode(value:String,view:ReminderView):ReminderCursor {
            fun invalid():Nothing = throw CapabilityException("INVALID_CURSOR","Cursor is not a reminders.list cursor for this view; start again without a cursor",noSideEffects=true)
            if(!value.startsWith("r1.")) invalid()
            val parts=try {String(java.util.Base64.getUrlDecoder().decode(value.substring(3)),Charsets.UTF_8).split('\n',limit=3)}
                catch(_:IllegalArgumentException) {invalid()}
            if(parts.size!=3 || parts[0]!=view.name || parts[2].isEmpty()) invalid()
            return ReminderCursor(view,parts[1].toLongOrNull() ?: invalid(),parts[2])
        }
    }
}

/**
 * Reminder reads that filter by state, owner and keyset position in SQLite. Only rows that are
 * returned are decoded, so one agent's listing never materializes another agent's bodies and
 * recovery never decodes retained history. [decoded] counts full-record decodes for measurement.
 */
class ReminderRecords(db:SIConnectDb) {
    private val table=JsonTable(db,"reminders","reminder_id")
    val decoded=AtomicLong()
    private fun decode(json:String)=AppJson.decodeFromString(Reminder.serializer(),json).also {decoded.incrementAndGet()}
    fun get(id:String)=table.get(id)?.let(::decode)

    /** Legacy reminders.list result: every reminder of one agent (or all, for the owner). */
    fun owned(agent:String?):List<Reminder> =
        (if(agent==null) table.list(orderBy="fire_at,reminder_id") else table.list("created_by=?",arrayOf(agent),"fire_at,reminder_id")).map(::decode)

    fun page(agent:String?,view:ReminderView,limit:Int,cursor:ReminderCursor?):ReminderListPage {
        require(limit in 1..100)
        require(cursor==null || cursor.view==view)
        val active=ACTIVE.joinToString(",") {"?"}
        val where=mutableListOf(if(view==ReminderView.UPCOMING) "state IN ($active)" else "state NOT IN ($active)")
        val args=ACTIVE.toMutableList()
        agent?.let {where+="created_by=?";args+=it}
        cursor?.let {
            val op=if(view==ReminderView.UPCOMING) ">" else "<"
            where+="(fire_at$op? OR (fire_at=? AND reminder_id$op?))";args+=listOf(it.fireAtMs.toString(),it.fireAtMs.toString(),it.id)
        }
        val order=if(view==ReminderView.UPCOMING) "fire_at,reminder_id" else "fire_at DESC,reminder_id DESC"
        val rows=table.list(where.joinToString(" AND "),args.toTypedArray(),order,limit+1)
        val shown=rows.take(limit).map(::decode)
        return ReminderListPage(shown,if(rows.size>limit) shown.last().let {ReminderCursor(view,it.fireAtMs,it.id)} else null)
    }

    /** Actionable reminders after the (fireAtMs,id) keyset position, for bounded recovery. */
    fun actionable(after:Reminder?,limit:Int):List<Reminder> {
        val where=StringBuilder("state IN (${ACTIVE.joinToString(",") {"?"}})");val args=ACTIVE.toMutableList()
        after?.let {where.append(" AND (fire_at>? OR (fire_at=? AND reminder_id>?))");args+=listOf(it.fireAtMs.toString(),it.fireAtMs.toString(),it.id)}
        return table.list(where.toString(),args.toTypedArray(),"fire_at,reminder_id",limit).map(::decode)
    }

    companion object {
        private val ACTIVE=ReminderLifecycle.ACTIONABLE.sorted()
    }
}
