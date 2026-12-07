package dev.siconnect.app.ui.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.siconnect.app.R
import dev.siconnect.app.ui.*
import dev.siconnect.app.transport.ConnectionState
import dev.siconnect.core.*
import kotlinx.serialization.json.JsonObject

@Composable fun HomeDashboard(state:ControlCenterSnapshot,wide:Boolean,connection:ConnectionState,detail:String,
    nativeReady:Boolean,privilegedReady:Boolean,controls:DeviceControls,
    measurements:JsonObject?,busy:Boolean,onReview:(RequestRecord)->Unit,onRequest:(String)->Unit,
    onAgent:(String)->Unit,onAgents:()->Unit,onConnect:()->Unit,onRestore:()->Unit,onAutomations:()->Unit,
    onActivity:()->Unit,onHealth:()->Unit,onStop:()->Unit,onResume:()->Unit,
    onInbox:()->Unit,onSetup:()->Unit,onReminder:(String)->Unit) {
    val remote=state.agents.filterNot {it.grant.agentId.startsWith("local-")}
    val paired=remote.filterNot {it.grant.revoked}
    val active=paired.filter {it.grant.expiresAtMs?.let {expiry->expiry>System.currentTimeMillis()} ?: true}
    val failedSchedules=state.attentionAutomations
    val labels=state.agents.associate {it.grant.agentId to botDisplayName(it,state.agents)}
    val titles=state.capabilities.associate {it.descriptor.id to it.descriptor.title}
    val online=connection==ConnectionState.ONLINE
    val paused=!controls.remoteExecutionEnabled
    PageLayout {
        PageHeader(if(wide) "Overview" else "Your phone, connected.",if(wide) "Your phone, on your terms." else "Manage your agents, review their work, and stay in control.","SIConnect")
        if(state.countdowns.isNotEmpty()) {
            Panel {
                SectionHeading("SIConnect countdowns")
                state.countdowns.forEach { timer ->
                    val remaining by produceState(initialValue=0L,key1=timer.deadlineElapsedMs) {
                        do {
                            val left=(timer.deadlineElapsedMs-android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0)
                            value=(left+999)/1000
                            if(left>0) kotlinx.coroutines.delay((left-1)%1000+1)
                        } while(left>0)
                    }
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(timer.label,style=MaterialTheme.typography.titleMedium)
                            Text(if(remaining>0) android.text.format.DateUtils.formatElapsedTime(remaining)+" remaining" else "Time is up",
                                style=MaterialTheme.typography.headlineSmall)
                        }
                        TextButton(onClick={onReminder(timer.id)}) {Text("Details")}
                    }
                }
            }
        }
        @Composable fun connectionPanel() {
            Card(colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.primaryContainer)) {
                Column(Modifier.fillMaxWidth().padding(if(wide) 20.dp else 24.dp),verticalArrangement=Arrangement.spacedBy(if(wide) 12.dp else 16.dp)) {
                    FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        GatewayStatus(connection)
                        if(paused) StatusPill("Actions paused",StatusTone.ATTENTION)
                        if(state.activeRequests.isNotEmpty()) StatusPill("${state.activeRequests.size} running")
                    }
                    Text(when {
                        paused -> "Remote actions paused"
                        !nativeReady -> "Starting local tools…"
                        !online -> "Local tools ready"
                        active.isEmpty() -> "No authorized agents"
                        else -> "Agents with access · ${active.size}"
                    },style=MaterialTheme.typography.headlineMedium)
                    Text(if(paused) "New remote actions are paused. Local schedules and work already running continue." else if(online && active.isEmpty()) "Open Agents to pair a bot." else if(online) "Each request uses the agent’s saved permissions and the phone access available below." else detail,
                        style=MaterialTheme.typography.bodyMedium)
                    FlowRow(horizontalArrangement=Arrangement.spacedBy(10.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                        Button(onClick=onConnect) {Text("Connection details")}
                        TextButton(onClick=if(paused) onResume else onStop) {Text(if(paused) "Resume agent actions" else "Pause agent actions")}
                    }
                }
            }
        }
        @Composable fun accessPanel() {
            Panel {
                SectionHeading("Phone readiness")
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {Text("Local runtime",style=MaterialTheme.typography.titleSmall);Text(if(nativeReady) "Ready for native background tools" else "Starting…",style=MaterialTheme.typography.bodySmall)}
                    TextButton(onClick=onSetup) {Text("Review")}
                }
                HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant.copy(alpha=.4f))
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {Text("Advanced device control",style=MaterialTheme.typography.titleSmall);Text(if(privilegedReady) "Selected backend available" else "Unavailable · native tools work without this backend",style=MaterialTheme.typography.bodySmall)}
                    TextButton(onClick=onRestore) {Text(if(privilegedReady) "Manage" else "Set up")}
                }
                HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant.copy(alpha=.4f))
                listOf("ui.inspect" to "Shared-screen access","notifications.actions" to "Notification actions").forEach {(id,label)->
                    val capability=state.capabilities.firstOrNull {it.descriptor.id==id}
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                            Text(label,style=MaterialTheme.typography.titleSmall)
                            Text(when {
                                capability==null->"Checking availability…"
                                capability.availability.isExecutable->"Available"
                                capability.availability==Availability.PERMISSION_REQUIRED->"Enable this access in Android settings."
                                capability.availability==Availability.TEMPORARILY_UNAVAILABLE->if(id=="ui.inspect" && state.semanticEnabledInSettings) "Permission retained · service disconnected. Restore in Android settings." else "Service unavailable · review Android access."
                                capability.availability==Availability.UNSUPPORTED->"Not supported on this phone."
                                else->"Review Android access."
                            },
                                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if(capability!=null && !capability.availability.isExecutable) TextButton(onClick=onSetup) {Text("Review")}
                    }
                }
                Text("Availability is separate from each agent’s saved permissions. Native background tools can work without screen access.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
            @Composable fun review() {
                // Always reachable: completed and problem proposals and their linked executions live in the inbox too.
                SectionHeading("Needs your attention",if(state.pendingProposalCount>0) "Open inbox" else "Inbox history",onInbox)
                if(state.pending.isEmpty() && state.pendingProposalCount==0 && failedSchedules.isEmpty()) {
                    if(wide) Panel {StatusPill("All caught up",StatusTone.GOOD);Text("No approvals or suggestions waiting.",style=MaterialTheme.typography.bodySmall)}
                    else EmptyState("You’re all caught up","Requests that need approval and agent suggestions will appear here.",R.drawable.ic_nav_activity)
                }
                if(state.pendingProposalCount>0) NavigationCard("${state.pendingProposalCount} agent suggestions","Review proposed follow-ups. They wait for you to accept.",onInbox,icon=R.drawable.ic_nav_activity)
                state.pending.forEach {r->Panel {
                    StatusPill("Approval needed",StatusTone.ATTENTION)
                    Text(labels[r.agentId] ?: "Agent",style=MaterialTheme.typography.titleMedium)
                    Text(r.assessment?.summary ?: titles[r.capabilityId] ?: r.capabilityId,style=MaterialTheme.typography.bodyMedium)
                    Text("Expires ${time(r.approvalExpiresAtMs ?: r.expiresAtMs)}",style=MaterialTheme.typography.bodySmall)
                    Button(onClick={onReview(r)}) {Text("Review action")}
                }}
                if(state.waiting.total>state.pending.size) NavigationCard("${state.waiting.total-state.pending.size} more approvals waiting",
                    "Oldest shown first. The rest are under Needs attention in Activity.",onActivity,icon=R.drawable.ic_nav_activity)
                failedSchedules.take(3).forEach {a->
                    NavigationCard(a.label.ifBlank {"Automation needs attention"},a.scheduleState.lowercase().replace('_',' '),onAutomations,icon=R.drawable.ic_nav_automations)
                }
        }
        @Composable fun agentsPanel() {
                SectionHeading("Your agents · ${paired.size}","Manage",onAgents)
                if(paired.isEmpty()) EmptyState("Connect your first agent","Pair an AI agent, then choose what it can do on this phone.",R.drawable.ic_nav_agents,"Pair an agent",onAgents)
                paired.take(3).forEach {a->Card(onClick={onAgent(a.grant.agentId)},modifier=Modifier.fillMaxWidth(),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surfaceContainerLow)) {
                    Column(Modifier.padding(18.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                        Text(labels[a.grant.agentId] ?: a.grant.label,style=MaterialTheme.typography.titleMedium)
                        FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                            StatusPill(if(a in active) "Access active" else "Access expired",if(a in active) StatusTone.GOOD else StatusTone.ATTENTION)
                            StatusPill(if(a.grant.fullControl) "Full control" else "Custom permissions")
                        }
                        if(a.grant.fullControl && a.grant.expiresAtMs==null) Text("Saved · no expiry · automatic SIConnect actions",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(state.latestByAgent[a.grant.agentId]?.let {"${actionStateLabel(it.state)} · ${time(it.updatedAtMs)}"} ?: "No recorded requests",style=MaterialTheme.typography.bodySmall)
                    }
                }}
                if(paired.isNotEmpty()) Text("${active.size} with active access. Pairing and saved permissions do not indicate a live client connection.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            @Composable fun updates() {
                SectionHeading("Coming up","Automations",onAutomations)
                if(state.reminders.isEmpty() && state.automations.isEmpty()) EmptyState("Make room for a routine","Schedule a reminder, health check, or commute forecast.",R.drawable.ic_nav_automations,"Create automation",onAutomations)
                state.reminders.take(3).forEach {r->NavigationCard(r.title,time(r.fireAtMs),{onReminder(r.id)},icon=R.drawable.ic_nav_automations)}
                state.automations.forEach {a->NavigationCard(a.label.ifBlank {"Scheduled automation"},a.nextAtMs?.let(::time) ?: "Timing unavailable",onAutomations,icon=R.drawable.ic_nav_automations)}
        }
        @Composable fun recentPanel() {
                SectionHeading("Recent activity","View all",onActivity)
                if(state.recent.isEmpty()) EmptyState("A clear view of every action","Completed work and results will appear here.")
                state.recent.take(4).forEach {r->Card(onClick={onRequest(r.requestId)},modifier=Modifier.fillMaxWidth(),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surfaceContainerLow)) {
                    Column(Modifier.padding(18.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        Text(titles[r.capabilityId] ?: r.capabilityId,style=MaterialTheme.typography.titleMedium)
                        Text("${labels[r.agentId] ?: "Local workflow"} · ${time(r.updatedAtMs)}",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        StatusPill(actionStateLabel(r.state),requestTone(r.state))
                    }
                }}
            }
        state.error?.let {Notice(it,true)}
        if(wide) Row(Modifier.weight(1f),horizontalArrangement=Arrangement.spacedBy(20.dp)) {
            Column(Modifier.weight(.44f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(18.dp)) {
                connectionPanel();accessPanel();updates()
                ExpandablePanel("Device health","On-demand runtime diagnostics") {RuntimeHealthCard(measurements,busy,onHealth)}
                Spacer(Modifier.height(8.dp))
            }
            Column(Modifier.weight(.56f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(14.dp)) {
                review();agentsPanel();recentPanel();Spacer(Modifier.height(8.dp))
            }
        } else Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(20.dp)) {
            connectionPanel();accessPanel();review();agentsPanel();updates();recentPanel()
            ExpandablePanel("Device health","On-demand runtime diagnostics") {RuntimeHealthCard(measurements,busy,onHealth)}
            Spacer(Modifier.height(8.dp))
        }
    }
}
private fun time(ms:Long)=java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.SHORT).format(java.util.Date(ms))
