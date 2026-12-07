package dev.siconnect.app.ui.agents

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import dev.siconnect.app.graph
import dev.siconnect.app.data.RequestSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.*
import dev.siconnect.app.R
import dev.siconnect.app.ui.*
import dev.siconnect.app.data.AgentRecord
import dev.siconnect.app.data.AgentStore
import dev.siconnect.core.*

@Composable fun AgentsScreen(state:ControlCenterSnapshot,wide:Boolean,initialAgentId:String?,onPair:()->Unit,onDisconnectAll:()->Unit,
    onFamily:(String,String,Boolean)->Unit,onShell:(AgentRecord)->Unit,onReconnect:(AgentRecord)->Unit,
    onRevoke:(AgentRecord)->Unit,onRequest:(String)->Unit,onSemanticApp:(String,String,Boolean)->Unit,onHeadlessApp:(String,String,Boolean)->Unit,onSharedScreen:(String,Boolean)->Unit,
    onFullControl:(AgentRecord,Boolean)->Unit,onRename:(AgentRecord,String)->Unit,busy:Boolean=false,onInitialAgentConsumed:()->Unit={}) {
    var selected by rememberSaveable {mutableStateOf(initialAgentId)}
    var query by rememberSaveable {mutableStateOf("")}
    LaunchedEffect(initialAgentId) {if(initialAgentId!=null) {selected=initialAgentId;onInitialAgentConsumed()}}
    val agents=state.agents.filterNot {it.grant.agentId.startsWith("local-")}
    var showRevoked by rememberSaveable { mutableStateOf(false) }
    var confirmReset by rememberSaveable { mutableStateOf(false) }
    val revokedCount=agents.count {it.grant.revoked}
    val current=agents.firstOrNull {it.grant.agentId==selected}
    BackHandler(current!=null) {selected=null}
    @Composable fun list() {
        OutlinedTextField(query,{query=it},label={Text("Find an agent")},singleLine=true,modifier=Modifier.fillMaxWidth())
        if(agents.size>revokedCount || showRevoked) TextButton(onClick={confirmReset=true},enabled=!busy) {Text("Disconnect all agents")}
        if(revokedCount>0) TextButton(onClick={showRevoked=!showRevoked}) {
            Text(if(showRevoked) "Hide revoked agents" else "Show revoked agents ($revokedCount)")
        }
        val visible=if(showRevoked) agents else agents.filterNot {it.grant.revoked}
        val filtered=visible.filter {"${botDisplayName(it,agents)} ${it.grant.agentId} ${credentialType(it)}".contains(query,true)}
        if(filtered.isEmpty()) EmptyState(if(visible.isEmpty()) "No agents with access" else "No matching agents",
            if(visible.isEmpty()) "Pair a bot and give it access to the tools you choose." else "Try a different name.",R.drawable.ic_nav_agents)
        filtered.forEach {a->Card(onClick={selected=a.grant.agentId},modifier=Modifier.fillMaxWidth(),
            colors=CardDefaults.cardColors(containerColor=if(selected==a.grant.agentId) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow)) {
            Column(Modifier.padding(20.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    IconBadge(R.drawable.ic_nav_agents)
                    Column(Modifier.weight(1f)) {
                        Text(botDisplayName(a,agents),style=MaterialTheme.typography.titleMedium)
                        Text("Identity …${a.grant.agentId.takeLast(6)}",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(credentialType(a),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    StatusPill("Grant ${agentState(a).lowercase()}",if(agentState(a)=="Active") StatusTone.GOOD else StatusTone.NEUTRAL)
                    if(!a.grant.revoked) StatusPill(if(a.grant.fullControl) "Full control" else "Custom access",if(a.grant.fullControl) StatusTone.ATTENTION else StatusTone.NEUTRAL)
                }
                Text(state.latestByAgent[a.grant.agentId]?.let {"Last request: ${actionStateLabel(it.state)}"} ?: "No recorded requests",style=MaterialTheme.typography.bodySmall)
            }
        }}
        if(confirmReset) AlertDialog(onDismissRequest={confirmReset=false},title={Text("Disconnect all remote agents?")},
            text={Text("Revoke remote access for every saved agent and clear pairing codes and bot keys from this phone. Each bot will need a new connection. Local schedules and activity history stay available.")},
            confirmButton={TextButton(onClick={confirmReset=false;selected=null;onDisconnectAll()},enabled=!busy) {Text("Disconnect all")}},
            dismissButton={TextButton(onClick={confirmReset=false}) {Text("Cancel")}})
    }
    PageLayout {
        PageHeader("Agents","One place for your bots and their permissions.") {Button(onClick=onPair,enabled=!busy) {Text("Pair agent")}}
        if(wide) Row(Modifier.weight(1f),horizontalArrangement=Arrangement.spacedBy(24.dp)) {
            Column(Modifier.weight(.36f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {list()}
            Column(Modifier.weight(.64f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(16.dp)) {
                current?.let {key(it.grant.agentId) {AgentDetail(it,state,onFamily,onShell,onReconnect,onRevoke,onRequest,onSemanticApp,onHeadlessApp,onSharedScreen,onFullControl,onRename,busy)}}
                    ?: EmptyState("Choose an agent","Review its tools, app access, connection, and recent work.",R.drawable.ic_nav_agents)
            }
        } else Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(14.dp)) {
            if(current==null) list() else {
                TextButton(onClick={selected=null}) {Text("‹ All agents")}
                key(current.grant.agentId) {AgentDetail(current,state,onFamily,onShell,onReconnect,onRevoke,onRequest,onSemanticApp,onHeadlessApp,onSharedScreen,onFullControl,onRename,busy)}
            }
        }
    }
}

@Composable private fun AgentDetail(a:AgentRecord,state:ControlCenterSnapshot,onFamily:(String,String,Boolean)->Unit,
    onShell:(AgentRecord)->Unit,onReconnect:(AgentRecord)->Unit,onRevoke:(AgentRecord)->Unit,onRequest:(String)->Unit,onSemanticApp:(String,String,Boolean)->Unit,onHeadlessApp:(String,String,Boolean)->Unit,onSharedScreen:(String,Boolean)->Unit,
    onFullControl:(AgentRecord,Boolean)->Unit,onRename:(AgentRecord,String)->Unit,busy:Boolean) {
    var tab by rememberSaveable(a.grant.agentId) {mutableStateOf("Permissions")}
    var query by rememberSaveable(a.grant.agentId) {mutableStateOf("")}
    var revoke by rememberSaveable(a.grant.agentId) {mutableStateOf(false)}
    var rename by rememberSaveable(a.grant.agentId) {mutableStateOf(false)}
    var renameDraft by rememberSaveable(a.grant.agentId) {mutableStateOf(a.grant.label)}
    var originalLabel by rememberSaveable(a.grant.agentId) {mutableStateOf(a.grant.label)}
    val usable=agentState(a)=="Active"
    val fullControl=a.grant.fullControl
    val editable=usable && !busy && !fullControl && a.fullAccessPreviousGrant==null
    Panel {
        Text(botDisplayName(a,state.agents),style=MaterialTheme.typography.headlineSmall)
        if(!a.grant.revoked) FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            TextButton(onClick={renameDraft=a.grant.label;originalLabel=a.grant.label;rename=true},enabled=!busy) {Text("Rename agent")}
            OutlinedButton(onClick={revoke=true},enabled=!busy) {Text("Revoke access",color=MaterialTheme.colorScheme.error)}
        }
        StatusPill("Grant ${agentState(a).lowercase()}",if(usable) StatusTone.GOOD else StatusTone.NEUTRAL)
        Text(credentialType(a),style=MaterialTheme.typography.titleSmall)
        Text("Identity …${a.grant.agentId.takeLast(8)}",style=MaterialTheme.typography.bodySmall)
    }
    if(!a.grant.revoked) FullControlCard(a,botDisplayName(a,state.agents),usable,fullControl,busy,
        state.waiting.byAgent[a.grant.agentId].orEmpty(),state.waiting.counts[a.grant.agentId] ?: 0,state.capabilities.associate {it.descriptor.id to it.descriptor.title},onFullControl)
    if(!a.grant.revoked && !fullControl && a.fullAccessPreviousGrant!=null) Panel {
        Text("An earlier broad-access profile is saved. Enable Full control above to upgrade it, or restore your custom permissions before editing individual options.",style=MaterialTheme.typography.bodyMedium)
        OutlinedButton(onClick={onFullControl(a,false)},enabled=!busy) {Text("Restore custom access")}
    }
    FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        (if(a.grant.revoked) listOf("Activity") else listOf("Permissions","App access","Activity","Connection")).forEach {name->FilterChip(a.grant.revoked || tab==name,{tab=name},label={Text(name)})}
    }
    when(if(a.grant.revoked) "Activity" else tab) {
        "Permissions" -> {
            val scoped = remember(a.grant, state.capabilities, state.remoteActionsEnabled, usable) {
                if (usable && state.remoteActionsEnabled) state.capabilities.filter { a.grant.discovers(it.descriptor) }
                else emptyList()
            }
            var showTools by rememberSaveable(a.grant.agentId) { mutableStateOf(false) }
            OutlinedButton(onClick = { showTools = !showTools }) {
                Text(if (showTools) "Hide agent tools" else "View agent tools (${scoped.size})")
            }
            if (showTools) Panel {
                when {
                    !state.remoteActionsEnabled -> Text("Remote actions are paused on Home.")
                    scoped.isEmpty() -> Text("No phone tools are available to this agent.")
                    else -> {
                        var filter by rememberSaveable { mutableStateOf("") }
                        OutlinedTextField(filter, { filter = it }, singleLine = true, label = { Text("Find an agent tool") })
                        val matches = scoped.filter { it.descriptor.toolName.contains(filter.trim(), true) ||
                            it.descriptor.title.contains(filter.trim(), true) }
                        if (matches.isEmpty()) Text("No matching tools.")
                        matches.forEach { tool ->
                            Text(tool.descriptor.toolName, style = MaterialTheme.typography.titleSmall)
                            Text("${tool.descriptor.title} · ${tool.availability.name.lowercase().replace('_', ' ')}",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            if(fullControl) FullControlCoverage(a,busy,onFullControl)
            else {

            Text("Choose what this agent can do.",style=MaterialTheme.typography.titleMedium)
            Text("Android access and your agent’s allowance work together. Actions that need approval still ask you.",style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
            Panel {
                SwitchRow(a.grant.allowSharedScreen,{onSharedScreen(a.grant.agentId,it)},enabled=editable) {
                    Column(Modifier.weight(1f)) {Text("Shared-screen actions",style=MaterialTheme.typography.titleMedium);Text("Allow this agent to work on your visible screen.",style=MaterialTheme.typography.bodySmall)}
                }
                if(!a.grant.allowSharedScreen) Text("Native background tools and permitted private displays remain available. Shared-screen launches and arbitrary shell are blocked.",style=MaterialTheme.typography.bodySmall)
            }
            OutlinedTextField(query,{query=it},label={Text("Find a permission")},singleLine=true,modifier=Modifier.fillMaxWidth())
            val groups=state.capabilities.filterNot {it.descriptor.ownerOnly}.groupBy {it.descriptor.id.substringBefore('.')}.toSortedMap()
                .filter { (family, tools) -> family != "shell" && (familyLabel(family).contains(query.trim(),true) ||
                    tools.any { it.descriptor.id.contains(query.trim(),true) || it.descriptor.title.contains(query.trim(),true) }) }
            if(groups.isEmpty()) EmptyState("No matching permissions","Try a tool category such as calendar, apps, or files.")
            groups.forEach {(family,caps)->
                val count=caps.count {usable && a.grant.includesInScope(it.descriptor.id)}
                val ready=caps.count {usable && state.remoteActionsEnabled && a.grant.discovers(it.descriptor) && it.availability.isExecutable}
                Panel {
                    SwitchRow(count==caps.size && usable,{onFamily(a.grant.agentId,family,it)},enabled=editable) {
                        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                            Text(familyLabel(family),style=MaterialTheme.typography.titleMedium)
                            Text("$count of ${caps.size} allowed · $ready ready",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    caps.filter {usable && a.grant.discovers(it.descriptor) && !it.availability.isExecutable}.take(3).forEach {
                        Text("${it.descriptor.title}: ${it.availability.name.lowercase().replace('_',' ')}",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
                    }
                }
            }
            ExpandablePanel("Privileged shell",if(a.grant.shellMode==ShellMode.BROAD) "Broad automatic access enabled" else "Commands follow your approval policy") {
                Text("Shell access can change apps, settings, and data. Review this permission separately from individual tool categories.")
                if(usable) OutlinedButton(onClick={onShell(a)},enabled=editable) {Text("Review shell permission")}
                Text("${a.grant.shellStandingCommands.size} standing shell commands",style=MaterialTheme.typography.bodySmall)
            }
            ExpandablePanel("Standing actions & deny rules","Detailed policy for this identity") {
                Text("${a.grant.standing.count {it.actionHash!=null}} exact standing actions",style=MaterialTheme.typography.titleSmall)
                a.grant.standing.take(20).forEach {Text("${it.capabilityId} · ${if(it.actionHash!=null) "Exact reviewed action" else "Selected allowance"}",style=MaterialTheme.typography.bodySmall)}
                Text("Explicit deny rules: ${a.grant.denied.joinToString().ifBlank {"None"}}",style=MaterialTheme.typography.bodySmall)
            }
                    }
        }
        "App access" -> {
            if(fullControl) {
                Panel {
                    Text("Full control covers supported apps",style=MaterialTheme.typography.titleMedium)
                    Text("This agent can use available screen, private-workspace, and shell tools across apps without adding separate app allowances or receiving per-action SIConnect approval prompts. Android permissions, fingerprint/PIN, app sign-in, and protected owner controls remain in place.",style=MaterialTheme.typography.bodyMedium)
                    Text("Switch to custom access to return to your previous per-app permissions.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedButton(onClick={onFullControl(a,false)},enabled=!busy) {Text("Switch to custom access")}
                }
            } else {

            Notice("Per-app allowances can authorize clicks, text entry, sends, or deletes without another prompt. Protected authentication and owner screens stay excluded.")
            val appAllowances=a.grant.standing.filter {it.capabilityId=="ui.click" && it.backend==BackendKind.ACCESSIBILITY && it.actionHash==null && it.constraints.keys==setOf("packageName")}
                .mapNotNull {(it.constraints["packageName"] as? kotlinx.serialization.json.JsonPrimitive)?.content}
            val privateAllowances=a.grant.standing.filter {it.capabilityId=="headless.open" && it.actionHash==null && it.constraints.keys==setOf("packageName")}
                .mapNotNull {rule->(rule.constraints["packageName"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.let {it to rule.backend}}
            SectionHeading("Screen allowances")
            if(appAllowances.isEmpty()) Text("No apps have automatic screen access.",style=MaterialTheme.typography.bodyMedium)
            appAllowances.forEach {pkg->Panel {Text(pkg,style=MaterialTheme.typography.titleSmall);TextButton(onClick={onSemanticApp(a.grant.agentId,pkg,false)},enabled=editable) {Text("Remove screen access")}}}
            SectionHeading("Private workspaces")
            Text("Uses the app’s existing account on a separate display. Requires advanced control and an awake, unlocked phone.",style=MaterialTheme.typography.bodyMedium)
            if(privateAllowances.isEmpty()) Text("No apps have automatic private access.",style=MaterialTheme.typography.bodyMedium)
            privateAllowances.forEach {(pkg,backend)->Panel {Text(pkg,style=MaterialTheme.typography.titleSmall);Text("Backend: $backend",style=MaterialTheme.typography.bodySmall);TextButton(onClick={onHeadlessApp(a.grant.agentId,pkg,false)},enabled=editable) {Text("Remove private access")}}}
            var appPackage by rememberSaveable(a.grant.agentId) {mutableStateOf("")}
            var appLabel by rememberSaveable(a.grant.agentId) {mutableStateOf("")}
            var chooseApp by rememberSaveable(a.grant.agentId) {mutableStateOf(false)}
            var manual by rememberSaveable(a.grant.agentId) {mutableStateOf(false)}
            if(usable) Panel {
                Text("Add an app allowance",style=MaterialTheme.typography.titleMedium)
                OutlinedButton(onClick={chooseApp=true},enabled=editable) {Text("Choose installed app")}
                if(appPackage.isNotBlank()) Text("${appLabel.ifBlank {appPackage}}\n$appPackage",style=MaterialTheme.typography.bodySmall)
                TextButton(onClick={manual=!manual},enabled=editable) {Text(if(manual) "Hide package entry" else "Enter package manually")}
                if(manual) OutlinedTextField(appPackage,{appPackage=it.take(200);appLabel=""},label={Text("Android package")},singleLine=true,modifier=Modifier.fillMaxWidth(),enabled=editable)
                Button(onClick={onSemanticApp(a.grant.agentId,appPackage.trim(),true)},enabled=editable && appPackage.isNotBlank()) {Text("Allow screen actions")}
                OutlinedButton(onClick={onHeadlessApp(a.grant.agentId,appPackage.trim(),true)},enabled=editable && appPackage.isNotBlank()) {Text("Allow private actions")}
            }
            if(chooseApp) InstalledAppPicker(appAllowances.toSet(),onSelect={appPackage=it.packageName;appLabel="${it.label} · ${it.version}";chooseApp=false},onClose={chooseApp=false})
                    }
        }
        "Activity" -> {
            val context = LocalContext.current
            val agentId = a.grant.agentId
            var recent by remember(agentId) { mutableStateOf<List<RequestSummary>?>(null) }
            var failed by remember(agentId) { mutableStateOf(false) }
            var retry by remember(agentId) { mutableIntStateOf(0) }
            LaunchedEffect(agentId, state.revision, retry) {
                try {
                    recent = withContext(Dispatchers.IO) { context.graph.requests.historyPage(limit = 20, agentId = agentId) }
                    failed = false
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { failed = true }
            }
            when {
                failed -> TextButton(onClick = { retry++ }) { Text("Couldn’t refresh activity. Retry") }
                recent == null -> Text("Loading activity…")
                recent.isNullOrEmpty() -> EmptyState("No recorded requests", "Actions from this agent will appear here.")
                else -> SectionHeading("Latest requests")
            }
            recent.orEmpty().forEach { r ->
                NavigationCard(state.capabilities.firstOrNull { it.descriptor.id == r.capabilityId }?.descriptor?.title ?: r.capabilityId,
                    "${actionStateLabel(r.state)} · ${formatDateTime(context, r.updatedAtMs)}",
                    { onRequest(r.requestId) }, icon = R.drawable.ic_nav_activity)
            }
        }
        "Connection" -> {
            Panel {
                Text("Identity and credential",style=MaterialTheme.typography.titleMedium)
                Text(credentialType(a),style=MaterialTheme.typography.titleSmall)
                androidx.compose.foundation.text.selection.SelectionContainer {Text(a.grant.agentId,style=MaterialTheme.typography.bodySmall)}
                if(isLegacyShared(a)) {
                    Text("This legacy credential can be shared by more than one bot. Those clients share this identity’s permissions and history. A display name does not separate them. Pair each bot separately when you want independent access.",style=MaterialTheme.typography.bodyMedium)
                    Text("SIConnect records this credential identity, not which client application used it.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                } else if(isOAuthPaired(a)) {
                    Text("This saved identity was created through OAuth pairing. Reconnect this exact identity to keep its existing access.",style=MaterialTheme.typography.bodyMedium)
                } else Text("The original pairing type was not recorded for this saved credential. Its identity and permissions are retained.",style=MaterialTheme.typography.bodyMedium)
                Text("A saved credential does not prove that a client is connected now.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                if(usable && a.grant.agentId.startsWith("bot_")) Button(onClick={onReconnect(a)},enabled=!busy) {Text("Reconnect this agent")}
                else if(usable) Text("Use this identity’s existing saved credential. Gateway connection details are available from Home.",style=MaterialTheme.typography.bodySmall)
            }
            Panel {
                Text("Current grant",style=MaterialTheme.typography.titleMedium)
                StatusPill(agentState(a),if(usable) StatusTone.GOOD else StatusTone.NEUTRAL)
                Text(if(fullControl) "Full control · automatic SIConnect actions" else "Custom permissions and approval policy",style=MaterialTheme.typography.bodyMedium)
                Text("Grant expiry: ${a.grant.expiresAtMs?.let {formatDateTime(androidx.compose.ui.platform.LocalContext.current,it)} ?: "No expiry configured"}",style=MaterialTheme.typography.bodySmall)
            }

        }
    }
    if(revoke) AlertDialog(onDismissRequest={revoke=false},title={Text("Revoke ${botDisplayName(a,state.agents)}?")},
        text={Text("This identity will no longer be allowed to request actions. Already running work must be reviewed separately in Activity.")},
        confirmButton={TextButton(onClick={revoke=false;onRevoke(a)},enabled=!busy) {Text("Revoke access")}},dismissButton={TextButton(onClick={revoke=false}) {Text("Keep agent")}})
    if(rename) {
        val validated=runCatching {AgentStore.validatedLabel(renameDraft)}
        val nameChanged=originalLabel!=a.grant.label
        AlertDialog(onDismissRequest={if(!busy) rename=false},title={Text("Rename agent")},text={Column(Modifier.heightIn(max=with(androidx.compose.ui.platform.LocalDensity.current) {androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.height.toDp()}*.55f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text("Choose the saved display name for this identity. Its credential, permissions and Full control choice stay with the same identity.",style=MaterialTheme.typography.bodyMedium)
            Text("Identity …${a.grant.agentId.takeLast(8)} · ${credentialType(a)}",style=MaterialTheme.typography.bodySmall)
            OutlinedTextField(renameDraft,{renameDraft=it.take(120)},label={Text("Agent name")},singleLine=true,isError=validated.isFailure,
                supportingText={Text(validated.exceptionOrNull()?.message ?: "${renameDraft.trim().length}/60 characters")},modifier=Modifier.fillMaxWidth(),enabled=!busy)
            if(nameChanged) Text("This agent’s name changed while you were editing. Close and reopen Rename to use the latest name.",color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
            if(isLegacyShared(a)) Text("This remains one shared credential identity after renaming.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }},confirmButton={Button(onClick={validated.getOrNull()?.let {label->rename=false;onRename(a,label)}},enabled=!busy && !nameChanged && validated.isSuccess && validated.getOrNull()!=a.grant.label) {Text("Save name")}},
            dismissButton={TextButton(onClick={rename=false},enabled=!busy) {Text("Cancel")}})
    }
}
/** The checked state comes only from the saved AgentRecord, never an optimistic local toggle. */
@Composable private fun FullControlCard(a:AgentRecord,label:String,usable:Boolean,enabled:Boolean,busy:Boolean,
    pending:List<RequestRecord>,waitingCount:Int,capabilityTitles:Map<String,String>,onChange:(AgentRecord,Boolean)->Unit) {
    var review by rememberSaveable(a.grant.agentId) {mutableStateOf(false)}
    Card(colors=CardDefaults.cardColors(containerColor=if(enabled) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.fillMaxWidth().padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text("Access mode",style=MaterialTheme.typography.labelLarge)
            Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    Text("Full control",style=MaterialTheme.typography.titleLarge)
                    Text(if(enabled && usable) "On · saved with no expiry" else if(enabled) "Saved · agent ${agentState(a).lowercase()}" else "Off · using custom permissions",style=MaterialTheme.typography.bodySmall)
                }
                Switch(checked=enabled,onCheckedChange={next->if(next) review=true else onChange(a,false)},enabled=(!a.grant.revoked || enabled) && !busy,
                    modifier=Modifier.semantics {contentDescription="Full control for $label"})
            }
            Text(if(enabled && usable) "All SIConnect actions available to this agent run automatically, without per-action SIConnect approval. Full control stays enabled across restarts with no expiry until you turn it off or revoke the agent."
                else if(enabled) "This profile is saved, but the agent is currently ${agentState(a).lowercase()} and cannot run actions. Turning full control off restores its previous custom permissions without reactivating the agent."
                else "Authorize this agent once for automatic access to all available SIConnect tools, including screen control, private app workspaces, and arbitrary shell commands.",style=MaterialTheme.typography.bodyMedium)
            Text("Includes reading, changing, and deleting apps or data, sending messages, changing accounts, and arbitrary shell commands. Android fingerprint/PIN, permission and sign-in prompts, protected owner controls, and your remote pause control remain in place.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            if(enabled) Text("Turning this off restores the custom permissions saved before full control was enabled.",style=MaterialTheme.typography.bodySmall)
            if(busy) {LinearProgressIndicator(Modifier.fillMaxWidth());Text("Applying your change…",style=MaterialTheme.typography.bodySmall)}
        }
    }
    if(review) AlertDialog(onDismissRequest={if(!busy) review=false},title={Text("Give $label full control?")},
        text={Column(Modifier.heightIn(max=with(androidx.compose.ui.platform.LocalDensity.current) {androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.height.toDp()}*.55f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text("This agent will be able to read, change, and delete apps or data, control the shared screen, use private app workspaces, and run arbitrary shell commands. SIConnect will not ask for per-action approval.")
            Text("This includes sending messages, deleting content, installing or removing apps, and changing settings. Grant this only to an agent you trust.")
            Text("Authenticate once on this phone. This choice has no expiry and remains saved until you disable it or revoke this agent. Turning it off restores its previous custom permissions and expiry. Android’s own fingerprint/PIN, permission and app sign-in prompts, and protected owner controls still apply.",style=MaterialTheme.typography.bodySmall)
            HorizontalDivider()
            Text("Waiting requests · $waitingCount",style=MaterialTheme.typography.titleMedium)
            Text("Eligible requests already waiting for this agent will continue under the new profile. Expired or unavailable requests will not be restarted.",style=MaterialTheme.typography.bodyMedium)
            if(pending.isEmpty()) Text("No requests are currently waiting for this agent.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            pending.take(5).forEach {request->
                Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    Text(capabilityTitles[request.capabilityId] ?: request.capabilityId,style=MaterialTheme.typography.titleSmall)
                    request.assessment?.summary?.let {summary->
                        Text(summary,style=MaterialTheme.typography.bodySmall,maxLines=3,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                }
            }
            if(waitingCount>pending.size) Text("${waitingCount-pending.size} more waiting requests for this agent.",style=MaterialTheme.typography.bodySmall)

        }},confirmButton={Button(onClick={review=false;onChange(a,true)},enabled=!a.grant.revoked && !busy) {Text("Authenticate and enable")}},
        dismissButton={TextButton(onClick={review=false},enabled=!busy) {Text("Keep custom access")}})
}

@Composable private fun FullControlCoverage(a:AgentRecord,busy:Boolean,onChange:(AgentRecord,Boolean)->Unit) {
    Panel {
        Text("One saved permission profile",style=MaterialTheme.typography.titleMedium)
        listOf("All available capability families","Shared-screen and private app actions","Broad shell access","No per-action SIConnect approvals","No expiry until you disable access or revoke the agent").forEach {Text("• $it",style=MaterialTheme.typography.bodyMedium)}
        Text("Individual permission controls are managed in custom mode. Switching back restores the profile you had before enabling full control.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedButton(onClick={onChange(a,false)},enabled=!busy) {Text("Switch to custom access")}
    }
}
private fun agentState(a:AgentRecord)=when {a.grant.revoked->"Revoked";a.grant.expiresAtMs?.let {it<=System.currentTimeMillis()}==true->"Expired";else->"Active"}
private fun isLegacyShared(a:AgentRecord)=a.grant.agentId=="development-client"
private fun isOAuthPaired(a:AgentRecord)=a.grant.agentId.startsWith("bot_") && a.tokenHint=="OAuth pairing"
private fun credentialType(a:AgentRecord)=when {isLegacyShared(a)->"Legacy shared credential";isOAuthPaired(a)->"OAuth-paired identity";else->"Saved credential · pairing type unrecorded"}
private fun familyLabel(f:String)=mapOf("device" to "Device diagnostics","apps" to "Apps","notifications" to "Notifications","messages" to "Messaging","calendar" to "Calendar","reminders" to "Reminders","weather" to "Weather","location" to "Phone location","commute" to "Maps commute","files" to "Managed files","documents" to "Selected documents","ui" to "UI interaction","headless" to "Private app workspaces","termux" to "Termux commands","requests" to "Request results","system" to "System commands","settings" to "System settings","alarms" to "Clock information","clock" to "Clock timers")[f] ?: f.replaceFirstChar {it.uppercase()}
