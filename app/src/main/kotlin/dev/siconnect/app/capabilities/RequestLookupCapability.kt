package dev.siconnect.app.capabilities

import dev.siconnect.app.data.AppJson
import dev.siconnect.app.data.RequestStateView
import dev.siconnect.app.data.SqlRequestStore
import dev.siconnect.core.*
import kotlinx.serialization.json.*

/**
 * requests.get: an agent reads one of its own stored requests. It never resends, adopts or runs the
 * inspected request; the lookup is its own request with its own ID. The STATE view is the polling
 * form: it reads indexed columns and a few small fields, never the stored result, so repeated
 * checks on a large result neither copy it into the app nor store it again in the lookup's record.
 */
class RequestLookupCapability(private val store: SqlRequestStore) : Capability {
    override val descriptor = CapabilityDescriptor("requests.get", title = "Inspect your own request",
        description = "Inspect your own request. Runs without opening an Activity or navigating the shared screen.",
        inputSchema = objectSchema {
            string("requestId", "Request ID", true, maxLength = 200)
            string("view", "FULL (default) returns the stored record with its result. STATE returns its state and outcome only; use it to poll.", enum = listOf("FULL", "STATE"))
        },
        interaction = InteractionMode.BACKGROUND, backend = BackendKind.NATIVE, risk = RiskClass.READ_ONLY)
    override fun availability() = Availability.IMPLEMENTED
    override suspend fun execute(args: JsonObject, ctx: ExecutionContext): CapabilityResult {
        val id = args.str("requestId")
        val output = if ((args["view"] as? JsonPrimitive)?.content == "STATE") {
            val view = store.stateView(id) ?: throw CapabilityException("NOT_FOUND",
                "No record with this ID yet. That is not evidence it never ran: look again later and do not resubmit.")
            if (view.agentId != ctx.agentId) throw CapabilityException("POLICY_DENIED", "Request belongs to another agent")
            requestStateJson(view)
        } else {
            val record = store.get(id) ?: throw CapabilityException("NOT_FOUND", "Unknown request")
            if (record.agentId != ctx.agentId) throw CapabilityException("POLICY_DENIED", "Request belongs to another agent")
            AppJson.encodeToJsonElement(RequestRecord.serializer(), record)
        }
        return CapabilityResult(output, BackendKind.NATIVE, "uid=${android.os.Process.myUid()}")
    }
}

/** The STATE view. It names the inspected original, never the lookup's own ID. */
internal fun requestStateJson(v: RequestStateView): JsonObject = buildJsonObject {
    put("view", "STATE"); put("requestId", v.requestId); put("capabilityId", v.capabilityId); put("state", v.state.name)
    put("terminal", v.state.isTerminal); put("createdAtMs", v.createdAtMs); put("updatedAtMs", v.updatedAtMs)
    v.parentRequestId?.let { put("parentRequestId", it) }; v.outcome?.let { put("outcome", it) }
    v.approvalExpiresAtMs?.let { put("approvalExpiresAtMs", it) }; v.errorCode?.let { put("errorCode", it) }
    v.errorMessage?.let { put("errorMessage", it) }; v.verification?.let { put("verification", it) }
    put("payloadExpired", v.payloadExpired); put("recordBytes", v.recordBytes)
    if (v.state.isTerminal && !v.payloadExpired) putJsonObject("fullRecord") {
        put("tool", "requests_get"); putJsonObject("arguments") { put("requestId", v.requestId); put("view", "FULL") }
        put("largeRecords", "requests_output reads the same record in bounded chunks with a SHA-256")
    }
}
