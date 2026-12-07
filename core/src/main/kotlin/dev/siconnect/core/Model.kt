package dev.siconnect.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Ordered: comparisons such as `risk <= grant.autoApproveUpTo` rely on declaration order. */
@Serializable
enum class RiskClass { READ_ONLY, LOW_IMPACT, MODERATE_IMPACT, HIGH_IMPACT, CRITICAL }

@Serializable
enum class Reversibility { NOT_APPLICABLE, REVERSIBLE, PARTIALLY_REVERSIBLE, IRREVERSIBLE }

/**
 * Availability is reported per capability at runtime. Only [isExecutable] states may run.
 * VERIFIED is reserved for capabilities that passed a physical-device test; the app never sets it
 * at runtime — it comes from the static verification ledger (docs/capability-coverage.md).
 */
@Serializable
enum class Availability {
    UNKNOWN, SUPPORTED, IMPLEMENTED, VERIFIED, DEGRADED,
    PERMISSION_REQUIRED, PRIVILEGE_REQUIRED, TEMPORARILY_UNAVAILABLE, UNSUPPORTED;

    val isExecutable: Boolean get() = this == IMPLEMENTED || this == VERIFIED || this == DEGRADED
}

@Serializable
enum class PolicyOutcome { ALLOW, REQUIRE_APPROVAL, DENY, UNAVAILABLE }

/** Execution identity that actually performs an operation. Reported verbatim in results. */
@Serializable
enum class BackendKind { NATIVE, APP_SHELL, SHIZUKU, ADB_SERVICE, ACCESSIBILITY, NETWORK, ROOT }

@Serializable
enum class RequestState {
    RECEIVED, VALIDATED, AWAITING_APPROVAL, APPROVED, DENIED, EXPIRED,
    EXECUTING, VERIFYING, SUCCEEDED, FAILED, CANCELLED, UNKNOWN_OUTCOME;

    val isTerminal: Boolean get() = this in TERMINAL

    fun canTransitionTo(next: RequestState): Boolean = next in (TRANSITIONS[this] ?: emptySet())

    companion object {
        val TERMINAL = setOf(DENIED, EXPIRED, SUCCEEDED, FAILED, CANCELLED, UNKNOWN_OUTCOME)
        private val TRANSITIONS: Map<RequestState, Set<RequestState>> = mapOf(
            RECEIVED to setOf(VALIDATED, DENIED, FAILED, EXPIRED, CANCELLED),
            VALIDATED to setOf(AWAITING_APPROVAL, EXECUTING, DENIED, FAILED, EXPIRED, CANCELLED),
            AWAITING_APPROVAL to setOf(APPROVED, DENIED, EXPIRED, CANCELLED),
            APPROVED to setOf(EXECUTING, EXPIRED, CANCELLED, FAILED),
            EXECUTING to setOf(VERIFYING, SUCCEEDED, FAILED, CANCELLED, UNKNOWN_OUTCOME),
            VERIFYING to setOf(SUCCEEDED, FAILED, UNKNOWN_OUTCOME),
        )
    }
}

/** Expected UI interaction, independent of backend privilege and Android scheduling guarantees. */
@Serializable
enum class InteractionMode { BACKGROUND, SCREEN, MAY_OPEN_SCREEN, UNSPECIFIED, ISOLATED_SCREEN }

@Serializable
data class CapabilityDescriptor(
    val id: String,
    val version: Int = 1,
    val title: String,
    val description: String,
    val inputSchema: JsonObject,
    val outputSchema: JsonObject? = null,
    val permissions: List<String> = emptyList(),
    val backend: BackendKind,
    /** Baseline risk; [Capability.assess] may raise it for specific arguments. */
    val risk: RiskClass,
    val sideEffects: List<String> = emptyList(),
    val reversibility: Reversibility = Reversibility.NOT_APPLICABLE,
    val timeoutMs: Long = 30_000,
    val retryable: Boolean = false,
    val verification: String = "none",
    val interaction: InteractionMode = InteractionMode.UNSPECIFIED,
    /** Requires both the local-owner principal and the trusted local-owner origin. */
    val ownerOnly: Boolean = false,
    /** The capability assesses some argument combinations as native background work. */
    val hasBackgroundRoute: Boolean = false,
) {
    /** MCP / OpenAI-compatible tool name: dots are not allowed by several clients. */
    val toolName: String get() = id.replace('.', '_')
}

/** Per-invocation risk evaluation produced by the capability from concrete arguments. */
@Serializable
data class RiskAssessment(
    val risk: RiskClass,
    val summary: String,
    val target: String? = null,
    val sideEffects: List<String> = emptyList(),
    val reversibility: Reversibility = Reversibility.NOT_APPLICABLE,
    /** Exact shell command when the operation executes one; shown verbatim in approvals. */
    val shellCommand: String? = null,
    val externalCommunication: Boolean = false,
    val affectedItems: Int = 1,
    /** Android needs a visible owner activity to dispatch this particular request. */
    val requiresForegroundReview: Boolean = false,
    /** Trusted native implementation selected its background path for these exact arguments. */
    val nativeBackgroundOnly: Boolean = false,
)

@Serializable
data class CapabilityResult(
    val output: JsonElement,
    val backend: BackendKind,
    /** e.g. "uid=2000(shell)" — whoever actually executed. */
    val identity: String? = null,
    val verification: VerificationStatus = VerificationStatus.NOT_APPLICABLE,
    val verificationDetail: String? = null,
    val errorCode: String? = null,
    /**
     * With verification FAILED: the capability established that nothing it could change was
     * changed (for example a composite whose only child never started). The request then ends
     * FAILED with this structured result instead of UNKNOWN_OUTCOME.
     */
    val noSideEffects: Boolean = false,
)

@Serializable
enum class VerificationStatus { NOT_APPLICABLE, VERIFIED, NOT_VERIFIED, FAILED }

/** Thrown by capabilities for expected failures; carries a stable machine-readable code. */
/** noSideEffects is asserted only when the backend rejects before attempting any external action. */
class CapabilityException(val code: String, message: String, val retryable: Boolean = false,
                          val noSideEffects: Boolean = false) : Exception(message)

data class ExecutionContext(
    val requestId: String,
    val traceId: String,
    val agentId: String,
    val deviceId: String,
    val deadlineAtMs: Long? = null,
) {
    private val mutation = java.util.concurrent.atomic.AtomicBoolean(false)
    /**
     * Called by a capability that sets [Capability.declaresMutationBoundary] immediately
     * before its first externally visible write. Failures before this point are recorded
     * as having no side effects instead of UNKNOWN_OUTCOME.
     */
    fun beginMutation() { mutation.set(true) }
    val mutationStarted: Boolean get() = mutation.get()
}

interface Capability {
    val descriptor: CapabilityDescriptor
    fun availability(): Availability
    /** Argument-dependent preconditions (e.g. exact timing access) use the same policy path. */
    fun availability(arguments: JsonObject): Availability = availability()
    /** Discovery only: related tools may share a probe during one catalog measurement. */
    fun discoveryAvailability(snapshot: DiscoverySnapshot): Availability = availability()
    /** Human-readable reason when not executable (missing permission, backend down...). */
    fun availabilityDetail(): String? = null
    fun availabilityDetail(availability: Availability): String? = availabilityDetail()
    fun assess(args: JsonObject): RiskAssessment = RiskAssessment(
        risk = descriptor.risk,
        summary = descriptor.title,
        sideEffects = descriptor.sideEffects,
        reversibility = descriptor.reversibility,
    )
    /**
     * True only when every externally visible write in [execute] is preceded by
     * [ExecutionContext.beginMutation]. The engine then treats any failure before that
     * call (validation, lookups, permission checks) as side-effect free. Leave false
     * unless every write path is marked: an unmarked write would be misreported.
     */
    val declaresMutationBoundary: Boolean get() = false
    suspend fun execute(args: JsonObject, ctx: ExecutionContext): CapabilityResult
}
