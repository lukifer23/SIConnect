package dev.siconnect.app.ui

import android.Manifest
import android.app.*
import android.content.*
import android.net.Uri
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import androidx.lifecycle.*
import dev.siconnect.app.ui.navigation.*
import dev.siconnect.app.ui.home.HomeDashboard
import dev.siconnect.app.ui.agents.AgentsScreen
import dev.siconnect.app.ui.automations.AutomationsScreen
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Alignment
import androidx.compose.foundation.shape.RoundedCornerShape
import dev.siconnect.app.*
import dev.siconnect.app.data.*
import dev.siconnect.app.automation.Automation
import dev.siconnect.app.transport.ConnectionService
import dev.siconnect.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*

open class MainActivity: androidx.fragment.app.FragmentActivity() {
    private lateinit var controlModel:ControlCenterState
    internal lateinit var ownerAuthentication:dev.siconnect.app.approvals.OwnerAuthentication
    internal var documentStatus by mutableStateOf("")
    internal val documentPicker=registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) {uri ->
        if(uri!=null) graph.scope.launch {
            try {graph.ready.await();val root=DocumentRoots(this@MainActivity,graph.db).add(uri)
                withContext(Dispatchers.Main) {documentStatus="Folder ${root.label} is connected";permissionRevision++}}
            catch(e:Exception) {withContext(Dispatchers.Main) {documentStatus="Folder access failed: ${e.javaClass.simpleName}";permissionRevision++}}
        }
    }
    internal var permissionRevision by mutableIntStateOf(0)
    internal var permissionStatus by mutableStateOf("")
    internal val permission=registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        permissionStatus=if(grants.isEmpty()) "Android access request cancelled." else if(grants.values.all {it}) "Requested Android access is granted." else "Android did not grant all requested access. Open app permissions to review denied or restricted access; other features remain available."
        getSharedPreferences("android_access_requests",MODE_PRIVATE).edit().apply {grants.keys.forEach {putBoolean(it,true)}}.apply()
        permissionRevision++;graph.gateway.refreshCatalog()
    }
    internal fun requestNativeAccess(requested:Array<String>) {
        val missing=requested.filter {checkSelfPermission(it)!=android.content.pm.PackageManager.PERMISSION_GRANTED}
        if(missing.isEmpty()) return
        val history=getSharedPreferences("android_access_requests",MODE_PRIVATE)
        if(missing.any {history.getBoolean(it,false) && !shouldShowRequestPermissionRationale(it)}) {
            permissionStatus="Android requires you to change this access in app permissions. Other ready tools remain available."
            startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:$packageName")))
        } else permission.launch(if(Manifest.permission.ACCESS_FINE_LOCATION in missing)
            (missing+Manifest.permission.ACCESS_COARSE_LOCATION).distinct().toTypedArray() else missing.toTypedArray())
    }
    override fun onResume() { super.onResume(); permissionStatus="";permissionRevision++;graph.gateway.refreshCatalog();if(::controlModel.isInitialized) controlModel.refresh() }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent);setIntent(intent);permissionRevision++
        // A launcher intent can reach this existing root while an Android Settings page
        // remains on top of its task. Restore the saved bridge even without onStart.
        ConnectionService.restoreOwnerEnabled(graph)
    }
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        ownerAuthentication=dev.siconnect.app.approvals.OwnerAuthentication(this)
        controlModel=ViewModelProvider(this,object:ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST") override fun <T:ViewModel> create(modelClass:Class<T>):T=ControlCenterState(graph) as T
        })[ControlCenterState::class.java]
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window,false)
        setContent {
            val appearance by graph.settings.appearance.collectAsState()
            SIConnectTheme(appearance) {dark ->
                SideEffect {
                    androidx.core.view.WindowCompat.getInsetsController(window,window.decorView).apply {
                        isAppearanceLightStatusBars=!dark;isAppearanceLightNavigationBars=!dark
                    }
                }
                // The Surface paints behind the transparent system bars; only its content is inset,
                // so bar icons always sit on the app's own background in light and dark themes.
                Surface(Modifier.fillMaxSize()) { Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                    var initialized by remember { mutableStateOf(false) }
                    var startupError by remember { mutableStateOf<String?>(null) }
                    LaunchedEffect(graph) {
                        try { graph.ready.await(); initialized = true }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { startupError = e.javaClass.simpleName }
                    }
                    // Do not launch data-dependent effects against a failed initialization.
                    // A preserved database must remain diagnosable instead of crashing the UI.
                    if (initialized) Home() else Column(
                        Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Text("SIConnect", style = MaterialTheme.typography.headlineMedium)
                        if (startupError == null) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text("Starting the local runtime…")
                        } else {
                            Text("Local runtime could not start", style = MaterialTheme.typography.titleLarge)
                            val stages by graph.startup.stages.collectAsState()
                            stages.filter {it.state in setOf("FAILED","INTERRUPTED")}.forEach {stage->
                                Text("${stage.title}: ${stage.state.lowercase()} · ${stage.errorType ?: "Outcome unavailable"}",style=MaterialTheme.typography.bodyMedium)
                            }
                            Text("Saved data and permissions have not been reset. Restart SIConnect from Android app settings, then open it again. Keep its stored data; if this continues, it is needed for diagnosis.")
                            OutlinedButton(onClick = {
                                startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
                            }) { Text("Open Android app settings") }
                            Text("Failure: $startupError", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                } }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        graph.ownerScreenStarted()
        graph.gateway.refreshCatalog()
        ConnectionService.restoreOwnerEnabled(graph)
    }

    internal val pairingDisclosure = PairingDisclosure()

    override fun onStop() {
        pairingDisclosure.close()
        graph.ownerScreenStopped()
        super.onStop()
    }

    @Composable private fun Home() {
        val g=graph
        var activityUsesPane by remember {mutableStateOf(false)}
        val scope=rememberCoroutineScope()
        val config by g.settings.gateway.collectAsState()
        val connection by g.gateway.state.collectAsState()
        val connectionDetail by g.gateway.detail.collectAsState()
        val connectionHistoryRevision by g.gateway.historyRevision.collectAsState()
        val direct by g.privileged.directStatus.collectAsState()
        val shizuku by g.shizuku.status.collectAsState()
        val controls by g.settings.controls.collectAsState()
        val health by g.health.collectAsState()
        var snapshot by remember {mutableStateOf(controlModel.state.value)}
        LaunchedEffect(lifecycle) {lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {controlModel.state.collect {snapshot=it}}}
        var destination by rememberSaveable {mutableStateOf(Destination.HOME)}
        var selectedAgentId by rememberSaveable {mutableStateOf<String?>(null)}
        LaunchedEffect(destination) {controlModel.refresh()}
        var changed by remember { mutableIntStateOf(0) }
        val pending=snapshot.pending

        var inbox by rememberSaveable {mutableStateOf(false)}
        var note by remember { mutableStateOf("") }
        val snackbarHostState=remember {SnackbarHostState()}
        LaunchedEffect(note) {
            if(note.isNotBlank()) {
                val message=note
                snackbarHostState.showSnackbar(message,withDismissAction=true,duration=SnackbarDuration.Long)
                if(note==message) note=""
            }
        }
        LaunchedEffect(snapshot.error) {snapshot.error?.let {note=it}}
        var measurements by remember {mutableStateOf<JsonObject?>(null)}
        var busy by remember { mutableStateOf(false) }
        var setup by rememberSaveable { mutableStateOf(false) }
        var controlHelp by rememberSaveable { mutableStateOf(false) }
        var nativeSetup by rememberSaveable {mutableStateOf(!getSharedPreferences("owner_setup",MODE_PRIVATE).getBoolean("reviewed",false) && g.settings.gateway.value.baseUrl.isBlank())}
        var connectionCode by remember { mutableStateOf("") }
        var pairName by rememberSaveable { mutableStateOf("") }
        var pairError by remember { mutableStateOf("") }
        val pairDialog = pairingDisclosure.visible
        var pairCode by remember(pairDialog) { mutableStateOf<dev.siconnect.app.transport.PairingInvitation?>(null) }
        var hasBotKey by remember { mutableStateOf(false) }
        var legacyCredential by remember {mutableStateOf(false)}
        var replaceGateway by remember {mutableStateOf(false)}
        var gatewayError by remember {mutableStateOf("")}
        var showConnectionHistory by rememberSaveable {mutableStateOf(false)}
        var connectionHistory by remember {mutableStateOf(emptyList<Event>())}
        var historyError by remember {mutableStateOf("")}
        LaunchedEffect(setup,showConnectionHistory,connectionHistoryRevision) {
            if(setup && showConnectionHistory) {
                try {
                    connectionHistory=withContext(Dispatchers.IO) {g.ready.await();g.events.query(eventTypePrefix="gateway.",limit=10)}
                    historyError=""
                } catch(e:CancellationException) {throw e}
                  catch(_:Exception) {historyError="Connection history is temporarily unavailable"}
            }
        }
        // Saved by ID so fold/unfold or rotation keeps the dialog; the record reloads from the snapshot.
        var allowBotId by rememberSaveable { mutableStateOf<String?>(null) }
        val allowBot=allowBotId?.let {id->snapshot.agents.firstOrNull {it.grant.agentId==id}}
        var reviewId by rememberSaveable { mutableStateOf<String?>(null) }
        var review by remember { mutableStateOf<RequestRecord?>(null) }
        var inspectedId by rememberSaveable {mutableStateOf<String?>(null)}
        var inspected by remember { mutableStateOf<RequestRecord?>(null) }
        var inspectedEvents by remember { mutableStateOf(emptyList<Event>()) }
        var inspectionError by remember {mutableStateOf<String?>(null)}
        var inspectionLoading by remember {mutableStateOf(false)}
        var inspectionRetry by remember {mutableIntStateOf(0)}
        fun closeInspection() {inspectedId=null;inspected=null;inspectedEvents=emptyList();inspectionError=null;inspectionLoading=false}
        fun inspectRequest(id:String) {inspected=null;inspectedEvents=emptyList();inspectionError=null;inspectionLoading=true;inspectedId=id;inspectionRetry++}
        val bots=snapshot.agents.filterNot {it.grant.agentId.startsWith("local-")}
        val labels=snapshot.agents.associate {it.grant.agentId to botDisplayName(it,snapshot.agents)}
        val reminders=snapshot.reminders
        var reminderId by rememberSaveable { mutableStateOf<String?>(null) }
        var reminder by remember { mutableStateOf<dev.siconnect.app.capabilities.Reminder?>(null) }
        var exactAccess by remember { mutableStateOf(false) }
        // Errors from an action started inside a dialog must render in that dialog: the snackbar sits beneath modal dialogs.
        var approvalError by remember {mutableStateOf("")}
        var shellError by remember {mutableStateOf("")}
        var reminderError by remember {mutableStateOf("")}
        fun work(onError:(String)->Unit={note=it},block: suspend ()->Unit) { scope.launch { busy=true; try { withContext(Dispatchers.IO) { g.ready.await(); block() }; changed++ } catch(e: CancellationException) {throw e} catch(e: Exception) { onError(e.message ?: "Action failed") } finally { busy=false } } }
        LaunchedEffect(changed,permissionRevision) {
            controlModel.refresh();exactAccess=g.reminders.canScheduleExact()
            reminder=withContext(Dispatchers.IO) {reminderId?.let {g.reminders.get(it)}}
        }
        LaunchedEffect(reviewId,changed) {
            review=withContext(Dispatchers.IO) { g.ready.await();reviewId?.let(g.requests::get) }
        }
        LaunchedEffect(Unit) { g.engine.recordUpdates.collect { record -> if(reviewId==record.requestId) review=record } }
        // An open reminder reflects the stored record as its timer fires or a cancellation settles.
        LaunchedEffect(Unit) { g.ready.await();g.reminders.updates.collect { id -> if(reminderId==id) reminder=withContext(Dispatchers.IO) {g.reminders.get(id)} } }
        LaunchedEffect(pending,permissionRevision) {
            if(intent.action=="dev.siconnect.app.SHOW_COUNTDOWNS") {
                closeInspection();destination=Destination.HOME
                intent.action=null
            }
            val target=intent.getStringExtra("requestId")
            if(target!=null) {
                val stored=withContext(Dispatchers.IO) { g.ready.await();g.requests.get(target) }
                if(stored!=null) {
                    closeInspection();destination=Destination.HOME;reviewId=stored.requestId;review=stored
                    // Consume this delivery, not the request identity: a later notification tap
                    // must reopen the same action, including its resolved/expired result.
                    intent.removeExtra("requestId")
                }
            }
        }
        LaunchedEffect(inspectedId,inspectionRetry,lifecycle) {
            val id=inspectedId
            if(id==null) {inspected=null;inspectedEvents=emptyList()}
            else lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                coroutineScope {
                    inspectionLoading=inspected==null
                    val refreshes=Channel<Unit>(Channel.CONFLATED)
                    val contentDirty=java.util.concurrent.atomic.AtomicBoolean(true)
                    // Register before the initial read. Collectors never wait for SQLite; an
                    // update during a load leaves both a dirty flag and a pending wake-up.
                    launch(start=CoroutineStart.UNDISPATCHED) {
                        g.engine.recordUpdates.collect {record->if(record.requestId==id) {
                            contentDirty.set(true);refreshes.trySend(Unit)
                        }}
                    }
                    launch(start=CoroutineStart.UNDISPATCHED) {
                        g.gateway.requestResultUpdates(id).collect {refreshes.trySend(Unit)}
                    }
                    refreshes.trySend(Unit)
                    try {
                        for(wake in refreshes) {
                            val reloadContent=contentDirty.getAndSet(false)
                            try {
                                val loaded=withContext(Dispatchers.IO) {
                                    g.ready.await()
                                    (if(reloadContent) g.requests.get(id) else null) to g.events.query(requestId=id,limit=30)
                                }
                                if(inspectedId==id) {
                                    if(reloadContent) inspected=loaded.first
                                    inspectedEvents=loaded.second
                                    if(reloadContent || inspected!=null) inspectionError=if(reloadContent && loaded.first==null) "This action is not available in the saved history." else null
                                    inspectionLoading=false
                                }
                            } catch(e:CancellationException) {throw e}
                              catch(_:Exception) {
                                if(reloadContent) contentDirty.set(true)
                                if(inspectedId==id) {inspectionLoading=false;inspectionError="Could not load this action. Its saved record is unchanged."}
                              }
                        }
                    } finally {refreshes.close()}
                }
            }
        }
        LaunchedEffect(pairDialog) {
            if(pairDialog) g.settings.pairingRevision.collect {
                val pending=withContext(Dispatchers.IO) {g.ready.await();g.settings.pendingPairing()}
                if(pending==null && pairCode!=null) pairingDisclosure.close()
                pairCode=pending
                if(pending!=null) pairName=pending.label
            }
        }
        LaunchedEffect(setup,changed) { if(setup) withContext(Dispatchers.IO) { g.ready.await(); val key=g.botKeyForOwner(); hasBotKey=key!=null } }
        LaunchedEffect(setup) {if(setup) {replaceGateway=false;legacyCredential=false;gatewayError=""}}
        /** Expanding access requires owner authentication; reducing it never does. */
        fun authIfEnabling(enabling:Boolean,title:String,apply:()->Unit) {
            if(enabling) ownerAuthentication.authenticate(title,apply,{note=it}) else apply()
        }
        fun copyForBot(value: String, secret: Boolean, pairing: Boolean = false) {
            val clip=android.content.ClipData.newPlainText(if(pairing) "SIConnect pairing code" else if(secret) "SIConnect bot key" else "SIConnect MCP address",value)
            if(secret && android.os.Build.VERSION.SDK_INT>=33) clip.description.extras=android.os.PersistableBundle().apply {
                putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE,true)
            }
            getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(clip)
            note=if(pairing) "Pairing code copied. Paste it into the SIConnect OAuth sign-in page." else if(secret) "Bot key copied. Paste it into your bot's secure token field." else "MCP address copied."
        }
        @Composable fun resultDetails(r:RequestRecord) {
            val privatePackage=(r.arguments["packageName"] as? JsonPrimitive)?.contentOrNull?.takeIf {
                r.state==RequestState.DENIED && r.capabilityId=="headless.open" && r.policy?.rule in setOf("agent_scope","agent_denylist") && bots.any {bot->bot.grant.agentId==r.agentId && !bot.grant.revoked}
            }
            val privateLabel by produceState(privatePackage,privatePackage) {
                value=privatePackage?.let {pkg->withContext(Dispatchers.IO) {runCatching {packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg,0)).toString()}.getOrDefault(pkg)}}
            }
            // Termux can report after the core request stopped waiting. Show the journal's late
            // callback on the original record instead of leaving "check outcome" unexplained.
            val lateResult by produceState<String?>(null,r.requestId,r.state) {
                val output=r.result?.output as? kotlinx.serialization.json.JsonObject
                val executionId=when(r.capabilityId) {
                    "termux.execute"->r.requestId.takeIf {r.state==RequestState.UNKNOWN_OUTCOME}
                    "codex.execute"->(output?.get("executionId") as? kotlinx.serialization.json.JsonPrimitive)?.content
                        ?.takeIf {output["outcome"]?.let {(it as? kotlinx.serialization.json.JsonPrimitive)?.content} in dev.siconnect.app.termux.CODEX_UNSETTLED_OUTCOMES}
                    else->null
                } ?: return@produceState
                val bridge=dev.siconnect.app.termux.TermuxBridge.get(g.context)
                bridge.updates.collect {
                    value=withContext(Dispatchers.IO) {runCatching {bridge.result(r.agentId,executionId)}.getOrNull()}?.let(::lateTermuxResult)
                }
            }
            key(r.requestId) {RequestDetails(r,labels[r.agentId] ?: "Agent",inspectedEvents,
                r.state==RequestState.DENIED && r.policy?.rule in setOf("agent_scope","agent_denylist") && bots.any {it.grant.agentId==r.agentId},busy,
                onPermissions={closeInspection();note="";selectedAgentId=r.agentId;destination=Destination.AGENTS},
                onCancel={ownerAuthentication.authenticate("Cancel active request",{work {
                    val cancelled=g.engine.cancel(r.requestId,"local-owner")
                    withContext(Dispatchers.Main) {if(inspectedId==r.requestId) inspected=cancelled}
                    note="Cancellation requested. Review the recorded outcome before repeating the action."
                }},{note=it})},privateApp=privateLabel,lateResult=lateResult,onAllowPrivateApp={
                    val pkg=privatePackage
                    if(pkg!=null) {
                        val backend=g.privileged.kind
                        ownerAuthentication.authenticate("Allow private access for ${privateLabel ?: pkg}",{if(inspectedId==r.requestId) work {
                            val stored=requireNotNull(g.requests.get(r.requestId)) {"This request is no longer available; review current agent permissions."}
                            require(stored.agentId==r.agentId && stored.state==RequestState.DENIED && stored.capabilityId=="headless.open" && stored.argsHash==r.argsHash && (stored.arguments["packageName"] as? JsonPrimitive)?.contentOrNull==pkg) {"The request changed; review it again."}
                            g.enablePrivateAppAccessFromOwner(r.agentId,pkg,backend)
                            withContext(Dispatchers.Main) {closeInspection();note="Private app access saved. Ask this agent to submit a fresh request; the earlier blocked action has not been rerun."}
                        }},{note=it})
                    }
                })}
        }
        @Composable fun inspectionContent() {
            Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                if(inspectionLoading) {LinearProgressIndicator(Modifier.fillMaxWidth());Text("Loading saved action…")}
                inspectionError?.let {Notice(it,true);OutlinedButton(onClick={inspectionRetry++},enabled=!inspectionLoading) {Text("Retry loading action")}}
                inspected?.let {r->Box(Modifier.weight(1f,fill=false)) {resultDetails(r)}}
            }
        }
        ControlCenterNavigation(destination,{next->
            if(destination==Destination.ACTIVITY && activityUsesPane) closeInspection()
            destination=next
        },snackbarHostState) {wide ->
            SideEffect {activityUsesPane=wide}
            when(destination) {
                Destination.HOME -> HomeDashboard(snapshot,wide,connection,connectionDetail,health.startsWith("Ready"),g.privileged.available(),controls,
                    measurements,busy,onReview={reviewId=it.requestId;review=it},onRequest={id->inspectRequest(id)},
                    onAgent={selectedAgentId=it;destination=Destination.AGENTS},onAgents={destination=Destination.AGENTS},
                    onConnect={setup=true},onRestore={controlHelp=true},onAutomations={destination=Destination.AUTOMATIONS},onActivity={destination=Destination.ACTIVITY},
                    onHealth={work {val r=g.engine.submit(InvocationRequest(agentId="local-owner",capabilityId="device.runtime"),Origin.LOCAL_OWNER);require(r.state==RequestState.SUCCEEDED) {r.errorMessage ?: "Health unavailable"};measurements=r.result!!.output.jsonObject}},
                    onStop={g.settings.setControls(g.settings.controls.value.copy(remoteExecutionEnabled=false))},
                    onResume={ownerAuthentication.authenticate("Resume remote requests",{g.settings.setControls(g.settings.controls.value.copy(remoteExecutionEnabled=true))},{note=it})},
                    onInbox={inbox=true},onSetup={destination=Destination.SETTINGS},onReminder={id->reminderError="";reminderId=id;changed++})
                Destination.AGENTS -> AgentsScreen(snapshot,wide,selectedAgentId,
                    onPair={ownerAuthentication.authenticate("Pair new agent",{pairError="";pairName="";pairCode=null;pairingDisclosure.show(pairingDisclosure.ticket)},{note=it})},
                    onDisconnectAll={work { val count=g.pairing.disconnectAllFromOwner();note="Remote agents revoked: $count" }},
                    onFamily={id,family,enabled->
                        val apply={work {g.setCapabilityFamilyFromOwner(id,family,enabled)}}
                        authIfEnabling(enabled,"Allow $family access",apply)
                    },onShell={shellError="";allowBotId=it.grant.agentId},onReconnect={bot->ownerAuthentication.authenticate("Reconnect selected identity",{
                        val ticket = pairingDisclosure.ticket
                        work {
                            g.pairing.reconnect(bot.grant.agentId)
                            withContext(Dispatchers.Main) {
                                if (pairingDisclosure.current(ticket) && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                                    pairName=bot.grant.label;pairError="";pairingDisclosure.show(ticket)
                                }
                            }
                        }
                    },{note=it})},
                    onRevoke={bot->work {g.pairing.disconnectFromOwner(bot.grant.agentId)}},onRequest={id->inspectRequest(id)},
                    onSemanticApp={id,pkg,enabled->
                        val apply={work {g.setSemanticPackagePermissionFromOwner(id,pkg,enabled)}}
                        authIfEnabling(enabled,"Allow screen actions in $pkg",apply)
                    },onHeadlessApp={id,pkg,enabled->
                        val selected=g.privileged.kind
                        val apply={work {g.setHeadlessPackagePermissionFromOwner(id,pkg,enabled,selected)}}
                        authIfEnabling(enabled,"Allow private app actions in $pkg via $selected",apply)
                    },onSharedScreen={id,allowed->
                        val apply={work {g.setSharedScreenPermissionFromOwner(id,allowed)}}
                        authIfEnabling(allowed,"Allow shared-screen actions",apply)
                    },onFullControl={agent,enabled->
                        val apply={work {
                            g.setFullAccessFromOwner(agent.grant.agentId,enabled)
                            if(enabled) {
                                val continuation=runCatching {g.resumeEligiblePendingForFullAccessFromOwner(agent.grant.agentId)}
                                    .onFailure {if(it is CancellationException) throw it}
                                note=continuation.fold(
                                    onSuccess={result->"Full control saved. Rechecked ${result.examined} waiting requests; ${result.records.size} continued with their original identities. ${if(result.morePending) "More waiting work remains in Activity." else "Review outcomes in Activity."}"},
                                    onFailure={"Full control saved. Some waiting work could not continue; review Activity before retrying."})
                            } else note="Previous custom permissions restored."
                        }}
                        authIfEnabling(enabled,"Enable full control for ${botDisplayName(agent,bots)}",apply)
                    },onRename={agent,label->work {g.renameAgentFromOwner(agent.grant.agentId,label,agent.grant.label);note="Agent name saved. Connection and permissions are unchanged."}},busy=busy,onInitialAgentConsumed={selectedAgentId=null})
                Destination.AUTOMATIONS -> AutomationsScreen(g,authenticate={title,yes,no->ownerAuthentication.authenticate(title,yes,no)},onChanged={controlModel.refresh()},modifier=Modifier)
                Destination.ACTIVITY -> ActivityScreen(g.requests,snapshot.revision,labels,{id->g.registry.get(id)?.descriptor?.title ?: id},detail={
                    if(inspectedId!=null) {
                        SectionHeading(inspected?.let {g.registry.get(it.capabilityId)?.descriptor?.title ?: it.capabilityId} ?: "Saved action","Close",{closeInspection()})
                        inspectionContent()
                    } else EmptyState("Select an action","Keep your activity list in view while you inspect a result and its audit trail.")
                }) {id->inspectRequest(id)}
                Destination.SETTINGS -> Management("Settings",onSetup={nativeSetup=true},onGateway={setup=true},onAdvancedControl={controlHelp=true})
            }
        }
        if(inbox) ActionInbox(g,snapshot.revision,{title,yes,no->ownerAuthentication.authenticate(title,yes,no)},onClose={inbox=false},onRequest={id->work {
            val r=requireNotNull(g.requests.get(id));inbox=false
            if(r.state==RequestState.AWAITING_APPROVAL) {reviewId=id;review=r} else inspectRequest(id)
        }})
        if(nativeSetup) NativeSetup(onClose={nativeSetup=false},onGateway={nativeSetup=false;setup=true},onAgents={nativeSetup=false;destination=Destination.AGENTS},onAdvanced={nativeSetup=false;controlHelp=true})
        if(controlHelp) AdvancedControlSetup {controlHelp=false}
        if(setup) AlertDialog(onDismissRequest={setup=false;connectionCode=""},title={Text("Your connection")},text={Column(
            Modifier.heightIn(max=with(androidx.compose.ui.platform.LocalDensity.current) {androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.height.toDp()}*.6f).verticalScroll(rememberScrollState()),
            verticalArrangement=Arrangement.spacedBy(12.dp)) {
            GatewayStatus(connection)
            Text(if(connection==dev.siconnect.app.transport.ConnectionState.ONLINE) "The gateway acknowledged this phone. Manage each bot’s access in Agents." else connectionDetail,style=MaterialTheme.typography.bodyLarge)
            if(connection!=dev.siconnect.app.transport.ConnectionState.ONLINE && config.enabled)
                Text("Native schedules continue using available Android access. Interrupted actions are not automatically resubmitted.",style=MaterialTheme.typography.bodySmall)
            TextButton(onClick={showConnectionHistory=!showConnectionHistory}) {Text(if(showConnectionHistory) "Hide connection history" else "Connection history")}
            if(showConnectionHistory) {
                if(historyError.isNotBlank()) Text(historyError,color=MaterialTheme.colorScheme.error)
                else if(connectionHistory.isEmpty()) Text("No retained connection events",style=MaterialTheme.typography.bodySmall)
                connectionHistory.forEach {event->
                    val time=java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.SHORT).format(java.util.Date(event.timestampMs))
                    Text("$time · "+when(event.eventType) {
                        "gateway.connected"->"Connected"
                        "gateway.paused"->"Remote access paused by owner"
                        "gateway.recovery.blocked"->"Android blocked background reconnection. Open SIConnect and review background access."
                        "gateway.interrupted"->event.detail ?: "Connection interrupted"
                        "gateway.result_delivery_failed"->"Result delivery interrupted. Retrieve the original request outcome before retrying."
                        else->"Gateway message could not be processed"
                    },style=MaterialTheme.typography.bodySmall)
                }
                Text("Stored on this phone under the existing event retention policy. Pairing codes and credentials are excluded.",style=MaterialTheme.typography.bodySmall)
            }
            if(config.baseUrl.isNotBlank()) {
                Text("Agent connection address",style=MaterialTheme.typography.titleSmall)
                Text(config.baseUrl.trimEnd('/')+"/mcp",style=MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick={copyForBot(config.baseUrl.trimEnd('/')+"/mcp",false)}) {Text("Copy MCP address")}
                if(connection!=dev.siconnect.app.transport.ConnectionState.ONLINE) Button(onClick={
                    val reconnect={work({gatewayError=it}) {
                        g.gateway.stop();g.settings.setGateway(g.settings.gateway.value.copy(enabled=true))
                        withContext(Dispatchers.Main) {startForegroundService(Intent(this@MainActivity,ConnectionService::class.java))}
                    }}
                    if(config.enabled) reconnect() else ownerAuthentication.authenticate("Enable existing gateway",reconnect,{gatewayError=it})
                },enabled=!busy) {Text("Connect saved gateway")}
                if(config.enabled) OutlinedButton(onClick={work({gatewayError=it}) {
                    g.gateway.pauseFromOwner()
                    withContext(Dispatchers.Main) {stopService(Intent(this@MainActivity,ConnectionService::class.java))}
                    gatewayError=""
                }},enabled=!busy) {Text("Disconnect remote gateway")}
                Text("Disconnecting keeps your agents and credentials. Running actions and local schedules continue.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick={setup=false;destination=Destination.AGENTS}) {Text("Manage AI agents")}
                TextButton(onClick={replaceGateway=!replaceGateway}) {Text(if(replaceGateway) "Keep existing gateway" else "Use a different gateway")}
            }
            if(config.baseUrl.isBlank() || replaceGateway) {
                Text("Paste the secure setup code from your existing gateway. Cloudflare provisioning is separate.")
                OutlinedTextField(connectionCode,{connectionCode=it;gatewayError=""},label={Text("Gateway setup code")},visualTransformation=androidx.compose.ui.text.input.PasswordVisualTransformation(),maxLines=3,modifier=Modifier.fillMaxWidth())
                Button(onClick={
                    val parsed=runCatching {dev.siconnect.app.bootstrap.GatewaySetupCode.parse(connectionCode)}
                    if(parsed.isFailure) gatewayError=parsed.exceptionOrNull()?.message ?: "Invalid setup code"
                    else ownerAuthentication.authenticate("Enroll with this gateway",{work({gatewayError=it}) {
                        val code=parsed.getOrThrow()
                        g.gateway.stop()
                        g.settings.beginEnrollment(GatewayConfig(code.endpoint,true),code.enrollment)
                        withContext(Dispatchers.Main) {startForegroundService(Intent(this@MainActivity,ConnectionService::class.java))}
                        connectionCode="";setup=false;note="Connecting your phone…"
                    }},{gatewayError=it})
                },enabled=connectionCode.isNotBlank() && !busy) {Text("Connect gateway")}
            }
            if(gatewayError.isNotBlank()) Text(gatewayError,color=MaterialTheme.colorScheme.error)
            if(hasBotKey) {
                TextButton(onClick={legacyCredential=!legacyCredential}) {Text(if(legacyCredential) "Hide legacy credential" else "Advanced: existing bearer credential")}
                if(legacyCredential) {
                    Text("This is the existing shared bearer identity. Manage its permissions in Agents. Copying it does not create another agent.",style=MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick={ownerAuthentication.authenticate("Copy existing bearer credential",{work({gatewayError=it}) {
                        val token=requireNotNull(g.botKeyForOwner()) {"Existing credential is unavailable; inspect Agents"}
                        withContext(Dispatchers.Main) {copyForBot(token,true)}
                    }},{gatewayError=it})},enabled=!busy) {Text("Copy existing credential")}
                }
            }
        }},confirmButton={TextButton(onClick={setup=false;connectionCode="";gatewayError=""}) {Text("Done")}})
        val invitation=pairCode
        val disclosureTicket = pairingDisclosure.ticket
        var codeExpired by remember(invitation) { mutableStateOf(invitation != null && invitation.expiresAt <= System.currentTimeMillis()) }
        LaunchedEffect(invitation) {
            if (invitation != null) {
                delay((invitation.expiresAt - System.currentTimeMillis()).coerceAtLeast(0L))
                codeExpired = true
            }
        }
        if(pairDialog) AlertDialog(properties=androidx.compose.ui.window.DialogProperties(
            securePolicy=androidx.compose.ui.window.SecureFlagPolicy.SecureOn),onDismissRequest={pairingDisclosure.close()},title={Text(if(invitation==null) "Pair an agent" else "Connect ${invitation.label}")},text={Column(Modifier.heightIn(max=with(androidx.compose.ui.platform.LocalDensity.current) {androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.height.toDp()}*.6f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            if(busy) { LinearProgressIndicator(Modifier.fillMaxWidth());Text("Preparing your secure pairing code…") }
            if(pairError.isNotBlank()) Text(pairError,color=MaterialTheme.colorScheme.error)
            if(invitation==null) {
                Text("New agents start with native phone tools. Reads such as battery status can run immediately. Changes such as posting a notification ask for approval.")
                Text("Already paired this bot? Open its agent card and choose Reconnect this agent to keep its identity and permissions.")
                OutlinedTextField(pairName,{pairName=it.take(60)},label={Text("Bot name")},placeholder={Text("For example, Work assistant")},singleLine=true)
                Text("Add SIConnect’s MCP address in your bot, choose OAuth, and enter the temporary code on the SIConnect sign-in page.")
            } else {
                Text("Bot ID: …${invitation.agentId.takeLast(8)}")
                Text("Expires at ${java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(invitation.expiresAt))}. Works once. Paste it only into your gateway’s SIConnect sign-in page.")
                if(codeExpired) Text("This code expired. Renew it to continue with the same agent.")
                else if(invitation.published) Text(invitation.code,style=MaterialTheme.typography.bodySmall)
                else Text("Waiting for gateway confirmation. Retry this invitation to keep the same agent.")
                Text("Closing this screen preserves the invitation. Renewing an expired code preserves this exact bot and its permissions.")
                TextButton(onClick={work({pairError=it}) {g.pairing.dismissInvitation(invitation.agentId);withContext(Dispatchers.Main) {if(pairingDisclosure.current(disclosureTicket)) pairingDisclosure.close()}}},enabled=!busy) {Text("Dismiss invitation (published code expires normally)")}
            }
        }},confirmButton={Button(onClick={
            work({pairError=it}) {
                pairError=""
                try {
                    val pending=g.settings.pendingPairing()
                    when {
                        invitation==null -> g.pairing.create(pairName.trim())
                        pending?.code!=invitation.code -> pairError="The invitation changed. Review the current pairing code."
                        else -> {
                            val confirmed=if(pending.readyToCopy(System.currentTimeMillis())) pending
                                else g.pairing.renew(pending.agentId)
                            withContext(Dispatchers.Main) {
                                if (pairingDisclosure.visible && pairingDisclosure.current(disclosureTicket) &&
                                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                                    confirmed.readyToCopy(System.currentTimeMillis())) {
                                    copyForBot(confirmed.code,true,pairing=true)
                                }
                            }
                        }
                    }
                } catch(e:TimeoutCancellationException) {
                    pairError="Gateway did not confirm the code. Retry this invitation."
                }
            }
        },enabled=!busy && pairName.isNotBlank()) {Text(if(invitation==null) "Create new bot" else if(codeExpired) "Renew and copy code" else if(!invitation.published) "Retry invitation" else "Copy pairing code")}},dismissButton={TextButton(onClick={pairingDisclosure.close()}) {Text("Close")}})
        review?.let { r ->
            val actionTitle=g.registry.get(r.capabilityId)?.descriptor?.title ?: r.capabilityId
            OwnerApprovalDialog(r,busy=busy,error=approvalError,agentLabel=labels[r.agentId] ?: r.agentId,actionTitle=actionTitle,
                onClose={reviewId=null;review=null;approvalError=""},onDeny={approvalError="";work({approvalError=it}) {review=g.engine.resolveApproval(r.requestId,false,"local-owner",r.argsHash)}},onApprove={always,broad ->
                approvalError=""
                ownerAuthentication.authenticate("Approve: $actionTitle",{
                    if(reviewId==r.requestId) work({approvalError=it}) {review=g.approveFromOwner(r.requestId,r.argsHash,always,broad)}
                },{approvalError=it})
            })
        }
        if((destination!=Destination.ACTIVITY || !activityUsesPane) && inspectedId!=null) {
            AlertDialog(onDismissRequest={closeInspection()},title={Text(inspected?.let {g.registry.get(it.capabilityId)?.descriptor?.title ?: it.capabilityId} ?: "Saved action")},
                text={Box(Modifier.heightIn(max=480.dp)) {inspectionContent()}},confirmButton={TextButton(onClick={closeInspection()}) {Text("Close")}})
        }
        allowBot?.let { a -> ShellPermissionDialog(botDisplayName(a,bots),busy=busy,allowed=a.grant.shellMode==ShellMode.BROAD,error=shellError,onClose={allowBotId=null;shellError=""},onReduce={work({shellError=it}) {g.setShellPermissionFromOwner(a.grant.agentId,false)}},onAllow={
            ownerAuthentication.authenticate("Always allow arbitrary shell",{
                if(allowBotId==a.grant.agentId) work({shellError=it}) {g.setShellPermissionFromOwner(a.grant.agentId,true)}
            },{shellError=it})
        }) }
        reminder?.takeIf {reminderId==it.id}?.let { r -> AlertDialog(onDismissRequest={reminderId=null;reminder=null},title={Text(r.title)},
            text={Column(Modifier.heightIn(max=with(androidx.compose.ui.platform.LocalDensity.current) {androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.height.toDp()}*.6f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                if(r.countdownSeconds==null) Text(r.text)
                Text(dev.siconnect.app.automation.ReminderOutcome.describe(r),style=MaterialTheme.typography.titleSmall)
                Text(java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM,java.text.DateFormat.MEDIUM).format(java.util.Date(r.fireAtMs)))
                Text(if(r.exact) "Precise timing through Android AlarmManager" else "Flexible timing through Android WorkManager")
                if(reminderError.isNotBlank()) Text(reminderError,color=MaterialTheme.colorScheme.error)
            }},confirmButton={Column {
                if(r.countdownSeconds!=null && r.state=="SCHEDULED") OutlinedButton(enabled=!busy,onClick={
                    work({reminderError=it}) {
                        val result=g.engine.submit(InvocationRequest(agentId="local-owner",capabilityId="reminders.cancel",
                            arguments=buildJsonObject {put("id",r.id)}),Origin.LOCAL_OWNER)
                        check(result.state==RequestState.SUCCEEDED) {result.errorMessage ?: "Could not cancel countdown"}
                        // The cancel request succeeds even when the timer had already fired; report the stored outcome.
                        val stored=g.reminders.get(r.id)
                        if(stored?.state=="CANCELLED") {reminderId=null;reminder=null;note=dev.siconnect.app.automation.ReminderOutcome.afterCancel(stored)}
                        else reminder=stored
                    }
                }) {Text("Cancel countdown")}
                if(r.countdownSeconds==null && r.state in setOf("SCHEDULED","BLOCKED") && (!r.exact || r.state=="BLOCKED")) Button(onClick={
                    if(!exactAccess) startActivity(Intent(AndroidSettings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,Uri.parse("package:$packageName")))
                    else work({reminderError=it}) {
                        val result=g.engine.submit(InvocationRequest(agentId="local-owner",capabilityId="reminders.update",arguments=buildJsonObject {put("id",r.id);put("exact",true)}),Origin.LOCAL_OWNER)
                        check(result.state==RequestState.SUCCEEDED) {result.errorMessage ?: "Could not schedule precise reminder"}
                        note="Precise reminder saved. Its time and content are unchanged.";reminderId=null;reminder=null
                    }
                }) {Text(if(exactAccess) "Use precise time" else "Enable precise reminders")}
                TextButton(onClick={reminderId=null;reminder=null;reminderError=""}) {Text("Close")}
            }}) }

    }

}

/** A pending invitation survives restarts. Permission to display or copy its code lasts one foreground visit. */
internal class PairingDisclosure {
    var visible by mutableStateOf(false)
        private set
    var ticket = Any()
        private set

    fun current(candidate: Any) = ticket === candidate

    fun show(candidate: Any) {
        if (current(candidate)) visible = true
    }

    fun close() {
        ticket = Any()
        visible = false
    }
}
