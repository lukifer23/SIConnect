package dev.siconnect.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * A skill is a declarative, versioned workflow over existing capabilities. Every step is submitted to
 * the [ExecutionEngine] under the invoking agent's identity, so a skill can never do more than the
 * agent could do by calling the capabilities directly.
 */
@Serializable
data class SkillDefinition(
    val id: String,
    val version: Int,
    val description: String,
    val inputs: JsonObject = objectSchema(),
    val steps: List<SkillStep>,
    /** Output template; values may reference inputs and step results. */
    val output: JsonObject = JsonObject(emptyMap()),
    val timeoutMs: Long = 120_000,
)

@Serializable
data class SkillStep(
    val id: String,
    val capability: String,
    val args: JsonObject = JsonObject(emptyMap()),
    /** Optional condition; the step is skipped when it evaluates false. */
    val `when`: JsonObject? = null,
    /** "fail" (default) stops the skill on a non-success state; "continue" records and proceeds. */
    val onError: String = "fail",
    /** How long to wait if this step needs owner approval. */
    val approvalWaitMs: Long = 0,
)

@Serializable
data class StepOutcome(val id: String, val state: String, val skipped: Boolean, val requestId: String? = null,
                       val output: JsonElement = JsonNull, val error: String? = null)

@Serializable
data class SkillRunResult(val skillId: String, val version: Int, val succeeded: Boolean,
                          val steps: List<StepOutcome>, val output: JsonElement, val error: String? = null)

object SkillJson {
    val json = Json { ignoreUnknownKeys = false; encodeDefaults = true }
    fun parse(text: String): SkillDefinition = json.decodeFromString(SkillDefinition.serializer(), text)
}

object SkillValidator {
    private val STEP_ID = Regex("^[a-z][a-z0-9_]{0,31}$")
    private val REF = Regex("""\$\{([^}]+)\}""")

    /** Returns validation errors; capabilities must exist in [registry] at install time. */
    fun validate(def: SkillDefinition, registry: CapabilityRegistry): List<String> {
        val errors = mutableListOf<String>()
        if (!CapabilityRegistry.ID_PATTERN.matches(def.id)) errors += "invalid skill id"
        if (def.version < 1) errors += "version must be >= 1"
        if (def.timeoutMs !in 1..86_400_000) errors += "invalid skill timeout"
        if (def.steps.isEmpty()) errors += "skill has no steps"
        if (def.steps.size > 32) errors += "too many steps (max 32)"
        runCatching { Schema.checkSupported(def.inputs) }.onFailure { errors += "inputs: ${it.message}" }
        val seen = mutableSetOf<String>()
        for (s in def.steps) {
            if (!STEP_ID.matches(s.id)) errors += "step '${s.id}': invalid id"
            if (!seen.add(s.id)) errors += "step '${s.id}': duplicate id"
            val capability = registry.get(s.capability)
            // Compare the resolved id: registry lookups also accept tool-name aliases (skills_run).
            if ((capability?.descriptor?.id ?: s.capability) == "skills.run") errors += "step '${s.id}': nested skill execution is not allowed"
            if (capability == null) errors += "step '${s.id}': unknown capability '${s.capability}'"
            else if (Templates.referencesStepOutput(s.args) && runCatching { capability.assess(s.args).shellCommand != null }.getOrDefault(true))
                errors += "step '${s.id}': earlier step output cannot be interpolated into a command; pass it through typed arguments instead"
            if (s.onError !in setOf("fail", "continue")) errors += "step '${s.id}': onError must be fail|continue"
            if (s.approvalWaitMs !in 0..def.timeoutMs) errors += "step '${s.id}': invalid approval wait"
            if(runCatching {Schema.checkPayload(s.args)}.isFailure) {errors+="step '${s.id}': argument payload exceeds limits";continue}
            val conditionErrors=s.`when`?.let(Conditions::validate).orEmpty()
            conditionErrors.forEach {errors+="step '${s.id}': $it"}
            val conditionRefs=if(conditionErrors.isEmpty()) s.`when`?.let(::refs).orEmpty() else emptyList()
            refs(s.args).plus(conditionRefs).forEach { ref ->
                val root = ref.substringBefore('.')
                if (root == "steps") {
                    val target = ref.removePrefix("steps.").substringBefore('.')
                    if (target !in seen || target == s.id) errors += "step '${s.id}': reference to later/unknown step '$target'"
                } else if (root !in setOf("input", "now")) errors += "step '${s.id}': unknown reference root '$root'"
            }
        }
        val boundedOutput=runCatching {Schema.checkPayload(def.output)}.isSuccess
        if(!boundedOutput) errors+="output: payload exceeds limits"
        (if(boundedOutput) refs(def.output) else emptyList()).forEach {ref->
            val root=ref.substringBefore('.')
            if(root=="steps" && ref!="steps" && ref.removePrefix("steps.").substringBefore('.') !in seen)
                errors+="output: reference to unknown step in '$ref'"
            else if(root !in setOf("input","now","steps")) errors+="output: unknown reference root '$root'"
        }
        return errors
    }

    /** Highest baseline risk among steps; used to set the install-time risk of a skill. */
    fun maxRisk(def: SkillDefinition, registry: CapabilityRegistry): RiskClass =
        def.steps.mapNotNull { registry.get(it.capability)?.descriptor?.risk }.maxOrNull() ?: RiskClass.READ_ONLY

    internal fun refs(e: JsonElement): List<String> = when (e) {
        is JsonPrimitive -> if (e.isString) REF.findAll(e.content).map { it.groupValues[1].trim() }.toList() else emptyList()
        is JsonArray -> e.flatMap(::refs)
        is JsonObject -> e.values.flatMap(::refs)
        else -> emptyList()
    }
}

@Serializable
enum class SkillState { READY, RUNNING, SUCCEEDED, PARTIALLY_SUCCEEDED, FAILED, AWAITING_APPROVAL, CANCELLED, UNKNOWN_OUTCOME }

@Serializable
data class SkillExecution(
    val runId: String, val definition: SkillDefinition, val inputs: JsonObject,
    val agentId: String, val deviceId: String, val traceId: String, val origin: String,
    val startedAtMs: Long, val deadlineMs: Long,
    val state: SkillState = SkillState.READY, val cursor: Int = 0,
    val steps: List<StepOutcome> = emptyList(), val pendingRequestId: String? = null,
    val output: JsonElement = JsonNull, val error: String? = null, val revision: Long = 0,
    val operationFingerprint: String = "", val payloadExpired: Boolean = false,
) {
    /** Also works for records written before fingerprints were persisted. */
    fun identityFingerprint(): String = operationFingerprint.ifBlank {
        Canonical.sha256Hex(Canonical.encode(buildJsonObject {
            put("definition", SkillJson.json.encodeToJsonElement(SkillDefinition.serializer(), definition))
            put("inputs", inputs); put("agent", agentId); put("device", deviceId); put("origin", origin)
        }))
    }

    fun compactPayload(): SkillExecution = copy(
        operationFingerprint = identityFingerprint(), payloadExpired = true,
        definition = definition.copy(description = "", inputs = objectSchema(), steps = emptyList(), output = JsonObject(emptyMap())),
        inputs = JsonObject(emptyMap()), steps = steps.map { it.copy(output = JsonNull) }, output = JsonNull,
    )
}

interface SkillRunStore {
    fun insert(run: SkillExecution): Boolean
    fun get(runId: String): SkillExecution?
    fun update(run: SkillExecution, expectedRevision: Long): Boolean
    fun active(): List<SkillExecution>
    /** Interrupted owner cancellations need cleanup, never ordinary workflow resumption. */
    fun cancellations():List<SkillExecution> = emptyList()
}

/** Persisted cursor plus stable child request IDs: completed steps are never resubmitted. */
class DurableSkillRunner(private val engine: ExecutionEngine, private val store: SkillRunStore,
                         private val clock: Clock = Clock { System.currentTimeMillis() }) {
    private val updates = kotlinx.coroutines.flow.MutableSharedFlow<SkillExecution>(extraBufferCapacity=64,
        onBufferOverflow=kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    val runUpdates: kotlinx.coroutines.flow.SharedFlow<SkillExecution> = updates
    // Only coordinates live callers. UNKNOWN_OUTCOME remains the durable barrier on process death.
    private val cancellations=ConcurrentHashMap<String,CompletableDeferred<Unit>>()
    fun isCancelling(runId:String)=cancellations.containsKey(runId)
    private suspend fun stopped(runId:String):SkillExecution? {
        val current=store.get(runId) ?: return null
        if(current.state !in setOf(SkillState.CANCELLED,SkillState.UNKNOWN_OUTCOME)) return null
        if(current.error=="CANCELLATION_REQUESTED") cancellations[runId]?.let {completion->
            withContext(NonCancellable) {withTimeoutOrNull(5000) {completion.await()}}
        }
        return store.get(runId)
    }

    suspend fun start(def: SkillDefinition, inputs: JsonObject, ctx: ExecutionContext, origin: Origin): SkillExecution {
        require(def.timeoutMs in 1..86_400_000) { "Invalid skill timeout" }
        require(Schema.validate(def.inputs, inputs).isEmpty()) { "Invalid skill inputs" }
        val started = clock.nowMs()
        val deadline = minOf(Math.addExact(started, def.timeoutMs), ctx.deadlineAtMs ?: Long.MAX_VALUE)
        val initial = SkillExecution(ctx.requestId, def, inputs, ctx.agentId, ctx.deviceId, ctx.traceId, origin.name,
            started, deadline)
        val r = initial.copy(operationFingerprint = initial.identityFingerprint())
        if (!store.insert(r)) {
            val old = requireNotNull(store.get(r.runId))
            require(old.identityFingerprint() == r.operationFingerprint) { "Skill run identity conflict" }
        }
        return resume(r.runId)
    }

    private fun save(r: SkillExecution, next: SkillExecution): SkillExecution {
        val n = next.copy(revision = r.revision + 1)
        check(store.update(n, r.revision)) { "Skill cursor changed concurrently" }
        updates.tryEmit(n)
        return n
    }

    suspend fun resume(runId: String): SkillExecution {
        stopped(runId)?.let {return it}
        var r = requireNotNull(store.get(runId))
        if (r.state !in setOf(SkillState.READY, SkillState.AWAITING_APPROVAL)) return r
        val claim = r.copy(state = SkillState.RUNNING, revision = r.revision + 1)
        if (!store.update(claim, r.revision)) return requireNotNull(store.get(runId))
        r = claim
        updates.tryEmit(r)
        try {
            while (r.cursor < r.definition.steps.size) {
                // Cancellation wins over an in-flight cursor update.
                stopped(runId)?.let {return it}
                // Reconcile an already-finished child even if result delivery was delayed past
                // the deadline. The deadline still prevents starting any remaining step.
                val completedChild=r.pendingRequestId?.let {engine.request(it)?.state?.isTerminal}==true
                if (clock.nowMs() >= r.deadlineMs && !completedChild) {
                    val child = r.pendingRequestId?.let { engine.cancel(it, "skill timeout") }
                    // A cancellation request does not establish that in-flight effects stopped.
                    val unknown = child != null && (!child.state.isTerminal || child.state == RequestState.UNKNOWN_OUTCOME)
                    return save(r, r.copy(state = if (unknown) SkillState.UNKNOWN_OUTCOME else SkillState.FAILED, error = "SKILL_TIMEOUT"))
                }
                val step = r.definition.steps[r.cursor]
                val values = mutableMapOf<String, JsonElement>("input" to withDefaults(r.definition.inputs, r.inputs),
                    "now" to buildJsonObject { put("epoch_ms", r.startedAtMs) },
                    "steps" to JsonObject(r.steps.associate { it.id to buildJsonObject {
                        put("state", it.state); put("skipped", it.skipped); put("output", it.output)
                    } }))
                if(r.pendingRequestId==null && step.`when`?.let {Conditions.validate(it).isNotEmpty()}==true)
                    return save(r,r.copy(state=SkillState.FAILED,error="INVALID_WORKFLOW_CONDITION"))
                if (r.pendingRequestId == null && step.`when`?.let { !Conditions.eval(it, values) } == true) {
                    r = save(r, r.copy(cursor = r.cursor + 1, steps = r.steps + StepOutcome(step.id, "SKIPPED", true)))
                    continue
                }
                val childId = childRequestId(r.runId, step.id)
                if (r.pendingRequestId != childId) r = save(r, r.copy(pendingRequestId = childId))
                stopped(runId)?.let {return it}
                var record = engine.request(childId) ?: run {
                    // Untrusted step output (notification/message text, command stdout) must never
                    // become shell syntax. Also enforced at install; re-checked for older definitions.
                    if (Templates.referencesStepOutput(step.args) && engine.interpretsCommand(step.capability, step.args))
                        return save(r, r.copy(state = SkillState.FAILED, pendingRequestId = null, error = "UNSAFE_COMMAND_INTERPOLATION: step ${step.id}"))
                    val resolved = Templates.resolve(step.args, values) as JsonObject
                    // Admission would reject this every retry; fail the step now instead of until the deadline.
                    if (runCatching { Schema.checkPayload(resolved) }.isFailure)
                        return save(r, r.copy(state = SkillState.FAILED, pendingRequestId = null, error = "STEP_ARGUMENTS_TOO_LARGE: step ${step.id}"))
                    engine.submit(InvocationRequest(requestId = childId,
                        traceId = r.traceId, agentId = r.agentId, capabilityId = step.capability,
                        arguments = resolved, expiresAtMs = r.deadlineMs, parentRequestId = r.runId), Origin.valueOf(r.origin))
                }
                stopped(runId)?.let {stopped->
                    if(stopped.error?.startsWith("CANCELLATION_")==true && !record.state.isTerminal) return cancel(runId)
                    return stopped
                }
                if (!record.state.isTerminal) {
                    if (step.approvalWaitMs > 0) record = engine.await(childId, minOf(step.approvalWaitMs, r.deadlineMs - clock.nowMs())) ?: record
                    if (!record.state.isTerminal)
                        return save(r, r.copy(state = SkillState.AWAITING_APPROVAL))
                }
                val outcome = StepOutcome(step.id, record.state.name, false, childId, record.result?.output ?: JsonNull, record.errorCode)
                r = save(r, r.copy(cursor = r.cursor + 1, steps = r.steps + outcome, pendingRequestId = null))
                if (record.state == RequestState.UNKNOWN_OUTCOME)
                    return save(r, r.copy(state = SkillState.UNKNOWN_OUTCOME, error = "Step ${step.id} has an uncertain outcome"))
                if (record.state == RequestState.CANCELLED)
                    return save(r, r.copy(state = SkillState.CANCELLED, error = "Step ${step.id} cancelled"))
                if (record.state != RequestState.SUCCEEDED && step.onError == "fail")
                    return save(r, r.copy(state = SkillState.FAILED, error = "Step ${step.id}: ${record.state}"))
            }
            val values = mapOf("input" to withDefaults(r.definition.inputs, r.inputs),
                "now" to buildJsonObject {put("epoch_ms",r.startedAtMs)}, "steps" to JsonObject(r.steps.associate {
                it.id to buildJsonObject { put("state", it.state); put("output", it.output); put("skipped", it.skipped) }
            }))
            val partial = r.steps.any { !it.skipped && it.state != RequestState.SUCCEEDED.name }
            return save(r, r.copy(state = if (partial) SkillState.PARTIALLY_SUCCEEDED else SkillState.SUCCEEDED,
                output = Templates.resolve(r.definition.output, values)))
        } catch (e: Exception) {
            stopped(runId)?.let {return it}
            // Yield ownership after cancellation/failure. Stable pending child IDs reconcile any
            // already-started action; the caller must not replay it under a new identity.
            val latest=store.get(runId)
            if(latest?.state==SkillState.RUNNING && latest.revision==r.revision) {
                runCatching {save(latest,latest.copy(state=SkillState.READY))}
            }
            throw e
        }
    }

    suspend fun cancel(runId:String):SkillExecution = cancelInternal(runId,true)
    private suspend fun cancelInternal(runId: String,waitForHandoff:Boolean): SkillExecution = withContext(NonCancellable) {
        val completion=CompletableDeferred<Unit>()
        val other=cancellations.putIfAbsent(runId,completion)
        if(other!=null) {
            withTimeoutOrNull(5000) {other.await()}
            return@withContext requireNotNull(store.get(runId))
        }
        try {
            while(true) {
                val r=requireNotNull(store.get(runId))
                val reconciling=r.state==SkillState.UNKNOWN_OUTCOME && r.error?.startsWith("CANCELLATION_")==true
                if(r.state !in setOf(SkillState.READY,SkillState.RUNNING,SkillState.AWAITING_APPROVAL) && !reconciling) return@withContext r
                val childId=r.pendingRequestId
                val barrier=r.copy(state=if(childId==null) SkillState.CANCELLED else SkillState.UNKNOWN_OUTCOME,
                    error=if(childId==null) "WORKFLOW_CANCELLED" else "CANCELLATION_REQUESTED",revision=r.revision+1)
                if(!store.update(barrier,r.revision)) continue
                if(childId==null) {updates.tryEmit(barrier);return@withContext barrier}
                // Persist the stop barrier before asking the backend. A missing child can be
                // in the submit handoff: absence alone never proves nothing executed.
                var child=engine.cancel(childId,"workflow cancelled")
                if(child==null && waitForHandoff) child=engine.await(childId,1000)
                if(child!=null && !child.state.isTerminal) {
                    child=engine.cancel(childId,"workflow cancelled") ?: child
                    if(!child.state.isTerminal) child=engine.await(childId,3000) ?: child
                }
                val known=child?.state?.isTerminal==true && child.state!=RequestState.UNKNOWN_OUTCOME
                val outcome=child?.takeIf {it.state.isTerminal}?.let {record->
                    barrier.definition.steps.firstOrNull {childRequestId(barrier.runId,it.id)==childId}
                        ?.takeIf {barrier.steps.none {outcome->outcome.requestId==childId}}?.let {step->
                        StepOutcome(step.id,record.state.name,false,childId,record.result?.output ?: JsonNull,record.errorCode)
                    }
                }
                val result=barrier.copy(state=if(known) SkillState.CANCELLED else SkillState.UNKNOWN_OUTCOME,
                    error=when {child==null->"CANCELLATION_HANDOFF_UNCERTAIN";!known->"CANCELLATION_UNKNOWN_OUTCOME";child?.state==RequestState.SUCCEEDED->"WORKFLOW_CANCELLED_AFTER_STEP_COMPLETED";else->"WORKFLOW_CANCELLED"},
                    steps=if(outcome==null) barrier.steps else barrier.steps+outcome,
                    cursor=barrier.cursor+if(outcome==null) 0 else 1,pendingRequestId=if(known) null else childId)
                return@withContext save(barrier,result)
            }
            @Suppress("UNREACHABLE_CODE") error("Unreachable")
        } finally {
            completion.complete(Unit);cancellations.remove(runId,completion)
            // A failed final SQLite write leaves the conservative persisted barrier visible.
            store.get(runId)?.takeIf {it.error=="CANCELLATION_REQUESTED"}?.let {updates.tryEmit(it)}
        }
    }

    /** Startup storage reconciliation only; no workflow steps execute before runtime readiness. */
    suspend fun prepareRecovery() {
        for(r in store.cancellations()) cancelInternal(r.runId,false)
        for (r in store.active()) {
            if (r.state == SkillState.RUNNING) save(r, r.copy(state = SkillState.READY))
        }
    }

    /** Compatibility entry point for callers that own continuation dispatch. */
    suspend fun recover() {
        prepareRecovery()
        for (r in store.active()) resume(r.runId)
    }

    private fun withDefaults(schema: JsonObject, inputs: JsonObject): JsonObject {
        val merged = inputs.toMutableMap()
        (schema["properties"] as? JsonObject)?.forEach { (k, v) -> (v as? JsonObject)?.get("default")?.let { merged.putIfAbsent(k, it) } }
        return JsonObject(merged)
    }

    private fun childRequestId(runId: String, stepId: String): String {
        val readable = "$runId:$stepId"
        // Preserve existing durable identities; long valid run IDs still need addressable children.
        return if (readable.length <= 200) readable else "skill-child:${Canonical.sha256Hex(readable)}"
    }
}

/** Compatibility API for callers that don't need continuation. Production uses DurableSkillRunner. */
class SkillRunner(private val engine: ExecutionEngine, private val clock: Clock = Clock { System.currentTimeMillis() }) {
    suspend fun run(def: SkillDefinition, inputs: JsonObject, ctx: ExecutionContext, origin: Origin): SkillRunResult {
        val errors = Schema.validate(def.inputs, inputs)
        if (errors.isNotEmpty()) return SkillRunResult(def.id, def.version, false, emptyList(), JsonNull, "invalid inputs: $errors")
        val transient = object : SkillRunStore {
            private var r: SkillExecution? = null
            override fun insert(run: SkillExecution): Boolean { if (r != null) return false; r = run; return true }
            override fun get(runId: String) = r
            override fun update(run: SkillExecution, expectedRevision: Long): Boolean { if (r?.revision != expectedRevision) return false; r = run; return true }
            override fun active() = listOfNotNull(r)
        }
        val r = DurableSkillRunner(engine, transient, clock).start(def, inputs, ctx, origin)
        return SkillRunResult(def.id, def.version, r.state == SkillState.SUCCEEDED, r.steps +
            listOfNotNull(r.pendingRequestId?.let { StepOutcome(def.steps[r.cursor].id, "AWAITING_APPROVAL", false, it) }), r.output, r.error)
    }
}

object Templates {
    private val WHOLE = Regex("""^\$\{([^}]+)\}$""")
    private val PART = Regex("""\$\{([^}]+)\}""")

    fun resolve(e: JsonElement, scope: Map<String, JsonElement>): JsonElement = when (e) {
        is JsonPrimitive -> if (!e.isString) e else {
            val whole = WHOLE.find(e.content)
            if (whole != null) lookup(whole.groupValues[1].trim(), scope)
            else JsonPrimitive(PART.replace(e.content) { m -> lookup(m.groupValues[1].trim(), scope).asText() })
        }
        is JsonArray -> JsonArray(e.map { resolve(it, scope) })
        is JsonObject -> JsonObject(e.mapValues { resolve(it.value, scope) })
        else -> e
    }

    /** True when [e] contains any template, so its value is known only when the step runs. */
    fun isDynamic(e: JsonElement): Boolean = SkillValidator.refs(e).isNotEmpty()

    /** True when any template in [e] reads an earlier step's result rather than invoker input or time. */
    fun referencesStepOutput(e: JsonElement): Boolean = SkillValidator.refs(e).any { it.substringBefore('.') == "steps" }

    fun lookup(path: String, scope: Map<String, JsonElement>): JsonElement {
        val parts = path.split('.')
        var cur: JsonElement = scope[parts[0]] ?: return JsonNull
        for (p in parts.drop(1)) {
            cur = when (cur) {
                is JsonObject -> cur[p] ?: return JsonNull
                is JsonArray -> p.toIntOrNull()?.let { cur.getOrNull(it) } ?: return JsonNull
                else -> return JsonNull
            }
        }
        return cur
    }

    private fun JsonElement.asText(): String = when (this) {
        is JsonPrimitive -> content
        is JsonNull -> ""
        else -> toString()
    }
}

/** Condition language: {"op": "gte", "left": ..., "right": ...}, and/or/not with "args", exists with "value". */
object Conditions {
    fun validate(cond:JsonObject):List<String> {
        runCatching {Schema.checkPayload(cond)}.onFailure {return listOf(it.message ?: "Condition payload exceeds limits")}
        val errors=mutableListOf<String>()
        fun check(value:JsonObject,path:String) {
            val op=(value["op"] as? JsonPrimitive)?.takeIf {it.isString}?.content
            val fields=when(op) {
                "and","or","not"->setOf("args")
                "exists","truthy"->setOf("value")
                "eq","ne","gt","gte","lt","lte","in"->setOf("left","right")
                else->{errors+="$path: unknown or missing condition op";return}
            }
            if(value.keys-setOf("op")!=fields) errors+="$path: $op requires exactly ${fields.joinToString()}"
            if("args" in fields) {
                val args=value["args"] as? JsonArray
                if(args==null || args.isEmpty() || op=="not" && args.size!=1) errors+="$path: invalid $op condition arguments"
                else args.forEachIndexed {index,child->
                    if(child !is JsonObject) errors+="$path.args[$index]: expected condition object" else check(child,"$path.args[$index]")
                }
            }
        }
        check(cond,"condition")
        return errors
    }

    fun eval(cond: JsonObject, scope: Map<String, JsonElement>): Boolean {
        val op = (cond["op"] as? JsonPrimitive)?.content ?: throw IllegalArgumentException("condition missing op")
        fun v(key: String) = Templates.resolve(cond[key] ?: JsonNull, scope)
        fun subs() = (cond["args"] as? JsonArray)?.map { it as JsonObject } ?: throw IllegalArgumentException("$op needs args")
        return when (op) {
            "and" -> subs().all { eval(it, scope) }
            "or" -> subs().any { eval(it, scope) }
            "not" -> !eval(subs().single(), scope)
            "exists" -> v("value") !is JsonNull
            "truthy" -> v("value").let { it is JsonPrimitive && (it.booleanOrNull == true || (it.doubleOrNull ?: 0.0) != 0.0) }
            "eq" -> v("left") == v("right")
            "ne" -> v("left") != v("right")
            "gt", "gte", "lt", "lte" -> {
                val l = (v("left") as? JsonPrimitive)?.doubleOrNull ?: return false // missing data never satisfies a threshold
                val r = (v("right") as? JsonPrimitive)?.doubleOrNull ?: return false
                when (op) { "gt" -> l > r; "gte" -> l >= r; "lt" -> l < r; else -> l <= r }
            }
            "in" -> (v("right") as? JsonArray)?.contains(v("left")) ?: false
            else -> throw IllegalArgumentException("unknown condition op '$op'")
        }
    }
}
