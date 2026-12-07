package dev.siconnect.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.siconnect.app.RuntimeGraph
import dev.siconnect.app.data.*
import dev.siconnect.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class ControlCenterSnapshot(
    val revision:Int=0,val agents:List<AgentRecord> = emptyList(),
    val recent:List<RequestSummary> = emptyList(),
    /** Bounded: each agent's five oldest waiting approvals and exact counts. Arguments of others are never loaded. */
    val waiting:dev.siconnect.app.data.WaitingApprovals=dev.siconnect.app.data.WaitingApprovals(emptyMap(),emptyMap()),
    val reminders:List<ReminderSummary> = emptyList(),val automations:List<AutomationSummary> = emptyList(),
    val capabilities:List<CapabilityStatus> = emptyList(),val error:String?=null,
    val semanticEnabledInSettings:Boolean=false,
    val proposals:List<ProposalSummary> = emptyList(),val pendingProposalCount:Int=0,
    val activeRequests:List<RequestSummary> = emptyList(),
    val attentionAutomations:List<AutomationSummary> = emptyList(),
    val latestByAgent:Map<String,RequestSummary> = emptyMap(),
    val remoteActionsEnabled: Boolean = true,
    val countdowns:List<dev.siconnect.app.automation.RunningCountdown> = emptyList(),
) {
    val pending:List<RequestRecord> get()=waiting.oldest(5)
}

/** One retained metadata projection. No shell output is loaded to render overview screens. */
class ControlCenterState(private val g:RuntimeGraph):ViewModel() {
    private val schedules=ScheduleProjectionStore(g.db)
    private val refreshes=MutableSharedFlow<Unit>(extraBufferCapacity=1)
    private val mutable=MutableStateFlow(ControlCenterSnapshot())
    val state:StateFlow<ControlCenterSnapshot> = mutable.asStateFlow()
    init {viewModelScope.launch(Dispatchers.IO) {
        try { g.ready.await() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            mutable.value = mutable.value.copy(error = "Local runtime could not start: ${e.javaClass.simpleName}. Saved data was preserved.")
            return@launch
        }
        mutable.subscriptionCount.map {it>0}.distinctUntilChanged().collectLatest {visible ->
        if(!visible) return@collectLatest
        merge(refreshes,g.settings.controls.map { Unit },g.engine.recordUpdates.map {Unit},g.runner.runUpdates.map {Unit},g.reminders.updates.map {Unit},g.proposals.updates,
            discoveryUpdates(g.gateway.state),discoveryUpdates(g.privileged.directStatus),discoveryUpdates(g.shizuku.status),
            discoveryUpdates(dev.siconnect.app.accessibility.SemanticAccessibilityService.connectionState),
            discoveryUpdates(dev.siconnect.app.termux.TermuxBridge.get(g.context).updates),
            discoveryUpdates(dev.siconnect.app.notifications.NotificationCaptureService.connectionState))
            .onStart {g.registry.invalidateDiscovery();emit(Unit)}.conflate().collect {
                try {mutable.value=ControlCenterSnapshot(mutable.value.revision+1,g.agents.all(),g.requests.recentSummaries(4),
                    g.requests.waitingApprovals(perAgent=5),
                    schedules.reminderPage(limit=3),
                    schedules.automationPage(limit=3,filter=AutomationFilter.ENABLED),g.registry.statuses(maxAgeMs=5_000),semanticEnabledInSettings=android.provider.Settings.Secure.getString(g.context.contentResolver,android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                        .orEmpty().split(':').any {android.content.ComponentName.unflattenFromString(it)==android.content.ComponentName(g.context,dev.siconnect.app.accessibility.SemanticAccessibilityService::class.java)},
                    proposals=g.proposals.list(limit=3,states=setOf(ProposalState.PROPOSED,ProposalState.VIEWED)),pendingProposalCount=g.proposals.pendingCount(),
                    activeRequests=g.requests.historyPage(limit=50,states=setOf(RequestState.EXECUTING,RequestState.VERIFYING)),
                    attentionAutomations=schedules.automationPage(limit=3,filter=AutomationFilter.ATTENTION),countdowns=g.reminders.runningCountdowns(),
                    remoteActionsEnabled=g.settings.controls.value.remoteExecutionEnabled, latestByAgent=g.requests.latestByAgent()) }
                catch(e:CancellationException) {throw e}
                catch(e:Exception) {mutable.value=mutable.value.copy(error="Could not refresh: ${e.javaClass.simpleName}")}
                // Throttle after publishing so continuous activity cannot starve the visible UI.
                delay(100)
            }
        }
    }}
    private fun discoveryUpdates(flow: Flow<*>) = flow.map {g.registry.invalidateDiscovery();Unit}
    fun refresh() {g.registry.invalidateDiscovery();refreshes.tryEmit(Unit)}
}

internal fun botDisplayName(bot:AgentRecord,bots:List<AgentRecord>):String {
    val label=bot.grant.label
    return if(bots.count {it.grant.label==bot.grant.label}>1) "$label · ${bot.grant.agentId.takeLast(6)}" else label
}
