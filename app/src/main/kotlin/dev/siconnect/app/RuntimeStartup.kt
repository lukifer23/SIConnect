package dev.siconnect.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

@Serializable
data class StartupStage(val id:String,val title:String,val required:Boolean,val state:String="PENDING",val attempts:Int=0,
    val attemptedAtMs:Long?=null,val completedAtMs:Long?=null,val errorType:String?=null)

/**
 * [admission] steps finish before requests are admitted and before the gateway connects. Other
 * steps restore saved dispatch afterwards; they must be safe to run beside live requests.
 * Every required step is an admission step.
 */
internal class StartupStep(val id:String,val title:String,val required:Boolean,val admission:Boolean=required,val run:suspend ()->Unit) {
    init {require(admission || !required) {"Required startup work must finish before admission"}}
}

/** Essential authority recovery runs once per process. Only named failed deferred tasks can retry. */
class RuntimeStartup internal constructor(private val steps:List<StartupStep>,private val onStage:(StartupStage)->Unit={}) {
    private val gate=Mutex()
    private var started=false
    private var restored=false
    private val mutable=MutableStateFlow(steps.map {StartupStage(it.id,it.title,it.required)})
    val stages=mutable.asStateFlow()
    init {require(steps.map {it.id}.distinct().size==steps.size)}
    private suspend fun perform(step:StartupStep) {
        mutable.update {rows->rows.map {if(it.id==step.id) it.copy(state="RUNNING",attempts=it.attempts+1,
            attemptedAtMs=System.currentTimeMillis(),completedAtMs=null,errorType=null) else it}}
        try {
            step.run()
            mutable.update {rows->rows.map {if(it.id==step.id) it.copy(state="READY",completedAtMs=System.currentTimeMillis()) else it}}
            stages.value.firstOrNull {it.id==step.id}?.let(onStage)
        } catch(e:CancellationException) {
            mutable.update {rows->rows.map {if(it.id==step.id) it.copy(state="INTERRUPTED",errorType=e.javaClass.simpleName) else it}}
            throw e
        } catch(e:Exception) {
            mutable.update {rows->rows.map {if(it.id==step.id) it.copy(state="FAILED",completedAtMs=System.currentTimeMillis(),errorType=e.javaClass.simpleName) else it}}
            stages.value.firstOrNull {it.id==step.id}?.let(onStage)
            if(step.required) throw e
        }
    }
    /** Runs the admission steps. Request admission and the gateway wait only for this. */
    suspend fun start()=gate.withLock {
        check(!started) {"Startup already attempted; essential authority recovery cannot replay"}
        started=true
        for(step in steps) if(step.admission) perform(step)
    }
    /** Runs the remaining restoration steps once, after admission. Later calls return false. */
    suspend fun restore():Boolean=gate.withLock {
        check(started && stages.value.filter {it.required}.all {it.state=="READY"}) {"Restoration requires completed admission"}
        if(restored) return@withLock false
        restored=true
        for(step in steps) if(!step.admission) perform(step)
        true
    }
    suspend fun retryDeferred():List<String> = gate.withLock {
        check(started && stages.value.filter {it.required}.all {it.state=="READY"}) {"Essential startup requires a new process; saved data is preserved"}
        val ids=stages.value.filter {!it.required && it.state in setOf("FAILED","INTERRUPTED")}.map {it.id}.toSet()
        steps.filter {it.id in ids}.forEach {perform(it)}
        ids.toList()
    }
}
