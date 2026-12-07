package dev.siconnect.app

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.test.platform.app.InstrumentationRegistry
import dev.siconnect.app.automation.*
import dev.siconnect.app.capabilities.Reminder
import dev.siconnect.app.data.*
import dev.siconnect.core.CapabilityException
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

/** Disposable real SQLite databases only: no alarms, notifications, owner reminders or UI. */
class ReminderRecordsDeviceTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private fun values(r:Reminder)=ContentValues().apply {
        put("reminder_id",r.id);put("fire_at",r.fireAtMs);put("state",r.state);put("created_by",r.agentId)
        put("json",AppJson.encodeToString(Reminder.serializer(),r));put("revision",r.revision);put("title",r.title)
    }
    private fun <T> disposable(block:(SIConnectDb)->T):T {
        val name="reminder-records-${UUID.randomUUID()}.db"
        try {return SIConnectDb(context,name).use(block)} finally {context.deleteDatabase(name)}
    }
    private fun plan(db:SQLiteDatabase,sql:String,args:Array<String>)=db.rawQuery("EXPLAIN QUERY PLAN $sql",args).use {c->
        buildList {while(c.moveToNext()) add(c.getString(c.getColumnIndexOrThrow("detail")))}
    }.joinToString(" | ")

    @Test fun pagesAreBoundedPerAgentStableAcrossTiesAndDecodeOnlyReturnedRows() = disposable { helper ->
        val db=helper.writableDatabase
        db.beginTransaction()
        try {
            for(agent in listOf("dot","grok")) {
                // 2,000 terminal rows per agent, half sharing one timestamp to exercise equal-time ties.
                repeat(2_000) {i -> db.insertOrThrow("reminders",null,values(Reminder("$agent-done-$i",if(i%2==0) 5_000L else 5_000L+i,"Done $i","private body $agent $i",agent,
                    state=listOf("SUCCEEDED","CANCELLED","MISSED","UNKNOWN_OUTCOME","FAILED")[i%5])))}
                repeat(3) {i -> db.insertOrThrow("reminders",null,values(Reminder("$agent-live-$i",90_000L,"Live $i","pending body",agent,
                    state=listOf("SCHEDULED","AWAITING_APPROVAL","CANCELLING")[i])))}
            }
            db.setTransactionSuccessful()
        } finally {db.endTransaction()}
        val records=ReminderRecords(helper)

        val first=records.page("dot",ReminderView.UPCOMING,2,null)
        assertEquals(listOf("dot-live-0","dot-live-1"),first.reminders.map {it.id})
        val next=requireNotNull(first.next) {"another upcoming row exists"}
        val second=records.page("dot",ReminderView.UPCOMING,2,ReminderCursor.decode(next.encode(),ReminderView.UPCOMING))
        assertEquals(listOf("dot-live-2"),second.reminders.map {it.id});assertNull(second.next)
        assertEquals("Upcoming pages decoded only their three rows",3L,records.decoded.get())

        records.decoded.set(0)
        val seen=mutableListOf<Reminder>();var cursor:ReminderCursor?=null
        do {
            val page=records.page("dot",ReminderView.HISTORY,100,cursor)
            seen+=page.reminders;cursor=page.next
        } while(cursor!=null)
        assertEquals(2_000,seen.size);assertEquals("No repeats across equal-time page boundaries",2_000,seen.map {it.id}.toSet().size)
        assertTrue(seen.all {it.agentId=="dot" && it.state !in ReminderLifecycle.ACTIONABLE})
        assertEquals(seen.sortedWith(compareByDescending<Reminder> {it.fireAtMs}.thenByDescending {it.id}),seen)
        assertEquals("History decoded exactly the caller's rows",2_000L,records.decoded.get())

        records.decoded.set(0)
        assertEquals(6,records.actionable(null,64).size)
        assertEquals("Recovery never decodes the 4,000 retained rows",6L,records.decoded.get())

        records.decoded.set(0)
        val legacy=records.owned("grok")
        assertEquals(2_003,legacy.size);assertTrue(legacy.all {it.agentId=="grok"})
        assertEquals("Legacy listing never materializes another agent's bodies",2_003L,records.decoded.get())

        try {ReminderCursor.decode(next.encode(),ReminderView.HISTORY);fail("A cursor is bound to its view")}
        catch(e:CapabilityException) {assertEquals("INVALID_CURSOR",e.code)}
        try {ReminderCursor.decode("r1.not*base64",ReminderView.UPCOMING);fail("Malformed cursor")}
        catch(e:CapabilityException) {assertEquals("INVALID_CURSOR",e.code)}

        val active=ReminderLifecycle.ACTIONABLE.sorted();val marks=active.joinToString(",") {"?"}
        val history=plan(db,"SELECT json FROM reminders WHERE state NOT IN ($marks) AND created_by=? AND (fire_at<? OR (fire_at=? AND reminder_id<?)) ORDER BY fire_at DESC,reminder_id DESC LIMIT 101",
            (active+listOf("dot","5000","5000","dot-done-9")).toTypedArray())
        assertTrue(history,history.contains("reminders_agent_history") && !history.contains("TEMP B-TREE"))
        val recovery=plan(db,"SELECT json FROM reminders WHERE state IN ($marks) ORDER BY fire_at,reminder_id LIMIT 64",active.toTypedArray())
        assertTrue(recovery,recovery.contains("reminders_upcoming"))
    }

    @Test fun schema16UpgradeAddsOnlyTheHistoryIndexAndPreservesRows() {
        val name="reminder-upgrade-${UUID.randomUUID()}.db";val builder="reminder-builder-${UUID.randomUUID()}.db"
        val original=Reminder("legacy","1700000000000".toLong(),"Legacy","original body","fixture-agent",state="SUCCEEDED")
        try {
            object:SQLiteOpenHelper(context,name,null,16) {
                override fun onCreate(db:SQLiteDatabase) {SIConnectDb(context,builder).use {it.onUpgrade(db,0,16)}}
                override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int) {error("Unexpected legacy upgrade")}
            }.use {legacy -> legacy.writableDatabase.insertOrThrow("reminders",null,values(original))}
            SIConnectDb(context,name).use {upgraded ->
                val db=upgraded.readableDatabase
                assertEquals(SIConnectDb.VERSION,db.version)
                assertEquals(1,db.rawQuery("SELECT count(*) FROM sqlite_master WHERE type='index' AND name='reminders_agent_history'",null).use {it.moveToFirst();it.getInt(0)})
                assertEquals(listOf(original),ReminderRecords(upgraded).owned("fixture-agent"))
            }
        } finally {context.deleteDatabase(name);context.deleteDatabase(builder)}
    }
}
