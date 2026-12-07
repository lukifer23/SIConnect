package dev.siconnect.app.transport

import android.app.*
import android.content.*
import dev.siconnect.app.R
import dev.siconnect.app.RuntimeGraph
import dev.siconnect.app.graph
import dev.siconnect.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import java.util.concurrent.TimeUnit
import kotlin.random.Random

enum class ConnectionState { DISABLED, CONNECTING, AUTHENTICATING, ONLINE, BACKOFF, AUTH_FAILED, BACKGROUND_BLOCKED }

/** Outbound authenticated device socket. Each invocation additionally carries its agent credential. */
/** Recorded and unfinished. AWAITING_APPROVAL is never sent: submit returns it as the final reply at once. */
private val PROGRESS_STATES=setOf(RequestState.RECEIVED,RequestState.VALIDATED,RequestState.APPROVED,RequestState.EXECUTING,RequestState.VERIFYING)

class GatewayConnection(private val g: RuntimeGraph) {
    val state=MutableStateFlow(ConnectionState.DISABLED)
    val detail=MutableStateFlow("Remote connection disabled")
    val historyRevision=MutableStateFlow(0L)
    private data class ResultObserver(val requestId:String,val changed:()->Unit)
    private val resultObservers=java.util.concurrent.CopyOnWriteArrayList<ResultObserver>()
    /** Only active detail views retain observers. Conflate after matching the request identity:
     * unrelated results cannot replace a selected request's pending refresh. SQLite is authoritative. */
    fun requestResultUpdates(requestId:String):Flow<Unit> = callbackFlow {
        val observer=ResultObserver(requestId) {trySend(Unit)}
        resultObservers.add(observer)
        trySend(Unit)
        awaitClose {resultObservers.remove(observer)}
    }.buffer(Channel.CONFLATED)
    private fun recordEvent(event:Event) {
        g.events.emit(event)
        if(event.eventType.startsWith("gateway.")) historyRevision.update {it+1}
        // Delivery-failure audits may be appended after the queue outcome; keep an open
        // request's trail current for every matching persisted event, without reloading its result.
        if(event.requestId!=null) {
            resultObservers.forEach {if(it.requestId==event.requestId) it.changed()}
        }
    }
    private val client=OkHttpClient.Builder().pingInterval(90,TimeUnit.SECONDS).build()
    suspend fun publishPairing(invitation: PairingInvitation) {
        val active = session.get()
        check(active != null && generation.get() == active.epoch && state.value == ConnectionState.ONLINE) { "Phone is offline" }
        val hash = dev.siconnect.app.data.Settings.sha256Hex(invitation.code)
        active.receipts.awaitReceipt(hash) {
            active.socket.send(buildJsonObject { put("type","pairing");put("invitation",buildJsonObject {
                put("hash",hash);put("agentId",invitation.agentId);put("expiresAt",invitation.expiresAt);put("sealed",invitation.sealed)
            }) }.toString())
        }
    }
    private val generation=java.util.concurrent.atomic.AtomicLong()
    /** Refresh discovery after backend/permission changes using the same authoritative registry. */
    // Permission, backend, accessibility and Termux callbacks often fire together. Coalesce them
    // into one probe/encode/send, and skip resending an unchanged catalog on the same socket.
    private val helloRequests=kotlinx.coroutines.flow.MutableSharedFlow<Unit>(replay=1,onBufferOverflow=kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    private val catalogChanges=java.util.concurrent.atomic.AtomicLong()
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private val helloSender by lazy {g.scope.launch {helloRequests.debounce(250).collect {runCatching {sendHello()}}}}
    fun refreshCatalog() {
        g.registry.invalidateDiscovery()
        catalogChanges.incrementAndGet()
        if(state.value!=ConnectionState.ONLINE) return
        helloSender
        helloRequests.tryEmit(Unit)
    }
    private suspend fun sendHello() {
        val active = session.get() ?: return
        if (generation.get() != active.epoch) return
        active.publisher.publish(::hello, active.socket::send)
        active.replay.drain(active.socket, active.receipts, g.agents::revocationsAfter)
    }

    private fun hello() = GatewayHello(
        deviceId = g.settings.deviceId,
        capabilities = g.registry.statuses(),
        revokedAgents = g.agents.revokedRemoteIds(),
    )

    private data class Session(val epoch: Long, val socket: WebSocket, val publisher: GatewayHelloPublisher,
        val receipts: GatewayReceipts, val replay: RevocationReplay)
    private val session = java.util.concurrent.atomic.AtomicReference<Session?>()
    private val socket get() = session.get()?.socket
    private var loop: Job?=null
    @Synchronized fun stop() {
        generation.incrementAndGet()
        loop?.cancel()
        loop=null
        session.getAndSet(null)?.socket?.close(1000,"Owner disabled connection")
        detail.value="Remote access paused"
        state.value=ConnectionState.DISABLED
    }
    /** Local owner restriction; does not remove enrollment, identities or outstanding results. */
    @Synchronized fun pauseFromOwner() {
        stop()
        g.settings.setGateway(g.settings.gateway.value.copy(enabled=false))
        recordEvent(Event(System.currentTimeMillis(),eventType="gateway.paused",deviceId=g.settings.deviceId))
    }
    internal fun backgroundStartBlocked(error:String) {
        if(!g.settings.gateway.value.enabled || state.value !in setOf(ConnectionState.DISABLED,ConnectionState.BACKGROUND_BLOCKED)) return
        val first=state.value!=ConnectionState.BACKGROUND_BLOCKED
        detail.value="Android blocked background reconnection. Open SIConnect and review background access. Native schedules remain available."
        state.value=ConnectionState.BACKGROUND_BLOCKED
        if(first) g.scope.launch {g.ready.await();recordEvent(Event(System.currentTimeMillis(),eventType="gateway.recovery.blocked",deviceId=g.settings.deviceId,errorCode=error,detail="Android prevented the saved gateway service from starting"))}
    }
    @Synchronized fun start() {
        if(loop?.isActive==true) return
        loop=g.scope.launch {
            g.ready.await(); var attempt=0
            val wake=GatewayReconnectWake()
            val monitor=GatewayNetworkMonitor(g.context.getSystemService(android.net.ConnectivityManager::class.java),wake::usableNetworkChanged)
            // Missing observer access must not disable the existing timed retry path.
            runCatching {monitor.start()}.onFailure {error->
                runCatching {recordEvent(Event(System.currentTimeMillis(),eventType="gateway.network_observer_unavailable",
                    deviceId=g.settings.deviceId,errorCode=error.javaClass.simpleName,
                    detail="Network observation unavailable; timed reconnect remains active"))}
            }
            try {
            while(isActive && g.settings.gateway.value.enabled) {
                val networkGeneration=wake.generation()
                try {
                val config=g.settings.gateway.value
                val base=config.baseUrl.trimEnd('/')
                if(!base.startsWith("https://") && !(dev.siconnect.app.BuildConfig.DEBUG && base.startsWith("http://127.0.0.1:"))) {
                    state.value=ConnectionState.AUTH_FAILED; detail.value="HTTPS gateway required"; break
                }
                detail.value="Connecting to the saved gateway…"
                state.value=ConnectionState.CONNECTING
                var existingEnrollment=false
                val enrollmentToken=g.settings.pendingEnrollment(config)
                if(enrollmentToken!=null) {
                    state.value=ConnectionState.AUTHENTICATING
                    val registration=withContext(Dispatchers.IO) {
                        client.newCall(Request.Builder().url(base+"/register/${g.settings.deviceId}")
                            .header("Authorization","Bearer $enrollmentToken")
                            .post(buildJsonObject { put("deviceToken",g.settings.deviceSecret()) }.toString().toRequestBody("application/json".toMediaType())).build()).execute().use { r -> r.code }
                    }
                    when(EnrollmentOutcome.of(registration)) {
                        EnrollmentOutcome.ENROLLED -> g.settings.completeEnrollment(config,enrollmentToken)
                        EnrollmentOutcome.ALREADY_REGISTERED -> existingEnrollment=true
                        EnrollmentOutcome.REJECTED -> { state.value=ConnectionState.AUTH_FAILED; detail.value="Gateway enrollment was rejected ($registration). Check the gateway address and enrollment token."; break }
                        EnrollmentOutcome.RETRY -> throw java.io.IOException("Gateway enrollment temporarily unavailable ($registration)")
                    }
                }
                val done=CompletableDeferred<Unit>()
                val epoch=generation.incrementAndGet()
                val interruptionRecorded=java.util.concurrent.atomic.AtomicBoolean()
                fun interrupted(reason:GatewayFailure) {
                    if(generation.get()!=epoch || !interruptionRecorded.compareAndSet(false,true)) return
                    detail.value=reason.guidance
                    state.value=ConnectionState.BACKOFF
                    g.scope.launch {
                        runCatching {recordEvent(Event(System.currentTimeMillis(),eventType="gateway.interrupted",deviceId=g.settings.deviceId,errorCode=reason.name,detail=reason.guidance))}
                    }
                }
                val request=Request.Builder().url(base.replaceFirst("https://","wss://").replaceFirst("http://","ws://")+"/device/${g.settings.deviceId}")
                    .header("Authorization","Bearer ${g.settings.deviceSecret()}").build()
                val handshakeCatalog=catalogChanges.get()
                val publisher = GatewayHelloPublisher()
                val receipts = GatewayReceipts()
                val replay = RevocationReplay()
                // Set only by this socket's hello_ack: older gateways never receive progress frames.
                val progressAccepted = java.util.concurrent.atomic.AtomicBoolean()
                val connectedSocket=client.newWebSocket(request,object:WebSocketListener() {
                    override fun onOpen(ws: WebSocket,r: Response) {
                        if(generation.get()!=epoch) {ws.cancel();done.complete(Unit);return}
                        detail.value="Waiting for the gateway to confirm this phone…"
                        state.value=ConnectionState.AUTHENTICATING
                        publisher.publish(::hello, ws::send)
                        g.scope.launch {
                            delay(10_000)
                            if(socket===ws && state.value==ConnectionState.AUTHENTICATING) { detail.value="Gateway did not confirm connection";ws.close(1002,"Handshake timeout");done.complete(Unit) }
                        }
                    }
                    override fun onMessage(ws: WebSocket,text: String) {
                        val receivedAt=android.os.SystemClock.elapsedRealtimeNanos()
                        if(generation.get()!=epoch) return
                        if(text.toByteArray(Charsets.UTF_8).size>131072) { ws.close(1009,"Envelope too large"); return }
                        g.scope.launch {
                            if(generation.get()!=epoch) return@launch
                            runCatching {
                                val msg=Json.parseToJsonElement(text).jsonObject
                                val type=msg["type"]?.jsonPrimitive?.content
                                if(type=="hello_ack") {
                                    require(msg.getValue("protocol").jsonPrimitive.int>=2) { "Gateway update required" }
                                    progressAccepted.set(msg["progressFrames"]?.jsonPrimitive?.booleanOrNull==true)
                                    if(existingEnrollment) synchronized(this@GatewayConnection) {
                                        if(generation.get()!=epoch) return@launch
                                        g.settings.completeEnrollment(config,requireNotNull(enrollmentToken))
                                    }
                                    if (!replay.enabled && msg["revocationReplay"]?.jsonPrimitive?.booleanOrNull == true) {
                                        replay.enabled = true
                                        g.scope.launch { replay.drain(ws, receipts, g.agents::revocationsAfter) }
                                    }
                                    val reconnect=state.value!=ConnectionState.ONLINE
                                    state.value=ConnectionState.ONLINE;detail.value="Connected";attempt=0
                                    if(reconnect) {
                                        // Reconcile changes made after the handshake catalog was sampled.
                                        if(catalogChanges.get()!=handshakeCatalog) {
                                            helloSender
                                            helloRequests.tryEmit(Unit)
                                        }
                                        recordEvent(Event(System.currentTimeMillis(),eventType="gateway.connected",deviceId=g.settings.deviceId))
                                        android.util.Log.i("SIConnect","gateway acknowledged ${g.processAgeMs()} ms after process start")
                                        g.settings.pendingPairing()?.let { pending ->
                                            ws.send(buildJsonObject {
                                                put("type","pairing_check")
                                                put("agentId",pending.agentId)
                                                put("hash",dev.siconnect.app.data.Settings.sha256Hex(pending.code))
                                            }.toString())
                                        }
                                    }
                                } else if (type == "revocations_saved") {
                                    receipts.acknowledge("revocations:" + msg.getValue("id").jsonPrimitive.content)
                                } else if (type == "discovery_scope") {
                                    val id = msg.getValue("id").jsonPrimitive.content
                                    require(id.length == 36)
                                    val grant = g.authenticate(msg.getValue("agentToken").jsonPrimitive.content)?.grant
                                    val allowed = if (grant == null || grant.agentId.startsWith("local-") ||
                                        !g.settings.controls.value.remoteExecutionEnabled) emptyList() else
                                        g.registry.all().mapNotNull { capability ->
                                            val descriptor = capability.descriptor
                                            if (grant.discovers(descriptor)) JsonPrimitive(descriptor.id) else null
                                        }
                                    ws.send(buildJsonObject {
                                        put("type", "discovery_scope_result"); put("id", id); put("allowed", JsonArray(allowed))
                                    }.toString())
                                } else if(type=="connection_probe") {
                                    val id = msg.getValue("id").jsonPrimitive.content
                                    require(id.length == 36) { "Invalid connection probe ID" }
                                    ws.send(buildJsonObject { put("type","connection_probe_ack");put("id",id) }.toString())
                                } else if(type=="pairing_status") {
                                    val agentId=msg.getValue("agentId").jsonPrimitive.content
                                    val hash=msg.getValue("hash").jsonPrimitive.content
                                    when(msg.getValue("status").jsonPrimitive.content) {
                                        "saved" -> g.pairing.confirmSaved(agentId,hash)
                                        "consumed" -> g.pairing.consumed(agentId,hash)
                                    }
                                } else if(type=="pairing_saved") {
                                    receipts.acknowledge(msg.getValue("hash").jsonPrimitive.content)
                                } else if(type=="pairing_consumed") {
                                    val agentId=msg.getValue("agentId").jsonPrimitive.content
                                    val hash=msg["hash"]?.jsonPrimitive?.content
                                    if(hash!=null) {
                                        // publishPairing waits while holding the pairing mutex.
                                        receipts.reject(hash, "This pairing code was already used.")
                                        g.pairing.consumed(agentId,hash)
                                    } else {
                                        // Older gateways omit the hash on first consumption. Reannounce
                                        // the current invitation to get an exact saved/used acknowledgement.
                                        val pending=g.settings.pendingPairing()
                                        if(pending?.agentId==agentId && pending.expiresAt>System.currentTimeMillis())
                                            runCatching {publishPairing(pending)}
                                    }
                                } else if(type=="invoke") {
                                    val dispatchedAt=android.os.SystemClock.elapsedRealtimeNanos()
                                    val correlation=msg.getValue("id").jsonPrimitive.content
                                    val token=msg.getValue("agentToken").jsonPrimitive.content
                                    // Progress frames report the phone's own durable state while the final result is pending:
                                    // first right after the record is inserted, then on each committed in-progress transition.
                                    fun progress(state:RequestState) {
                                        if(state in PROGRESS_STATES) ws.send(buildJsonObject {put("type","progress");put("id",correlation);put("state",state.name)}.toString())
                                    }
                                    val progressWatcher=if(progressAccepted.get()) g.scope.launch(start=CoroutineStart.UNDISPATCHED) {
                                        g.engine.recordUpdates.collect {if(it.requestId==correlation) progress(it.state)}
                                    } else null
                                    val result=try {
                                        g.remoteInvoke(msg.getValue("request").jsonObject,token,onAdmitted=if(progressAccepted.get()) {record->progress(record.state)} else null)
                                    } finally {progressWatcher?.cancel()}
                                    val completedAt=android.os.SystemClock.elapsedRealtimeNanos()
                                    val envelope=ResultEnvelope.result(correlation,result)
                                    val encodedAt=android.os.SystemClock.elapsedRealtimeNanos()
                                    val queued=ws.send(envelope)
                                    val queuedAt=android.os.SystemClock.elapsedRealtimeNanos()
                                    // send() confirms local WebSocket enqueue only, never remote receipt.
                                    // Monotonic durations contain no arguments, credentials or result bodies.
                                    runCatching {recordEvent(Event(System.currentTimeMillis(),eventType=if(queued) "transport.result_queued" else "transport.result_queue_rejected",
                                        requestId=result.requestId,traceId=result.traceId,agentId=result.agentId,deviceId=g.settings.deviceId,
                                        capabilityId=result.capabilityId,executionStatus=result.state.name,
                                        durationMs=TimeUnit.NANOSECONDS.toMillis(queuedAt-receivedAt),detail=buildJsonObject {
                                            put("dispatchWaitMs",TimeUnit.NANOSECONDS.toMillis(dispatchedAt-receivedAt))
                                            put("invocationMs",TimeUnit.NANOSECONDS.toMillis(completedAt-dispatchedAt))
                                            put("serializationMs",TimeUnit.NANOSECONDS.toMillis(encodedAt-completedAt))
                                            put("socketEnqueueMs",TimeUnit.NANOSECONDS.toMillis(queuedAt-encodedAt))
                                            put("remoteReceiptConfirmed",false)
                                        }.toString()))}
                                    if(!queued) {
                                        runCatching {recordEvent(Event(System.currentTimeMillis(),eventType="gateway.result_delivery_failed",requestId=result.requestId,traceId=result.traceId,agentId=result.agentId,deviceId=g.settings.deviceId,capabilityId=result.capabilityId,errorCode="RESULT_NOT_DELIVERED",executionStatus=result.state.name,detail="Stored request remains authoritative; retrieve the original request ID"))}
                                        ws.cancel();done.complete(Unit)
                                    }
                                } else if(type=="cancel") {
                                    val token=msg.getValue("agentToken").jsonPrimitive.content
                                    val agent=g.authenticate(token) ?: throw SecurityException()
                                    val id=msg.getValue("requestId").jsonPrimitive.content
                                    if(g.requests.get(id)?.agentId==agent.grant.agentId) g.engine.cancel(id,agent.grant.agentId)
                                }
                            }.onFailure { e ->
                                if(e is CancellationException) throw e
                                val code=when(e) {is CapabilityException->e.code;is SecurityException->"UNAUTHORIZED";is IllegalArgumentException->"INVALID_REQUEST";else->"UNKNOWN_OUTCOME"}
                                runCatching {recordEvent(Event(System.currentTimeMillis(),eventType="gateway.protocol_error",deviceId=g.settings.deviceId,errorCode=code,detail="Incoming gateway message could not be processed"))}
                                val id=runCatching {Json.parseToJsonElement(text).jsonObject["id"]?.jsonPrimitive?.content}.getOrNull()
                                // Tell the gateway whether a request record exists to reconcile (for example an
                                // idempotency conflict names the stored original; malformed input stores nothing).
                                // Unauthenticated callers learn nothing about stored identities.
                                val stored=if(code=="UNAUTHORIZED" || id==null) null else runCatching {g.requests.get(id)!=null}.getOrNull()
                                ws.send(buildJsonObject {put("type","error");put("id",id);put("requestId",id);put("code",code);stored?.let {put("recordStored",it)}}.toString())
                            }
                        }
                    }
                    override fun onClosing(ws:WebSocket,code:Int,reason:String) {
                        interrupted(GatewayFailure.closed(reason))
                        ws.close(code,reason);done.complete(Unit)
                    }
                    override fun onClosed(ws: WebSocket,code: Int,reason: String) { interrupted(GatewayFailure.closed(reason));done.complete(Unit) }
                    override fun onFailure(ws: WebSocket,t: Throwable,r: Response?) {
                        if(generation.get()==epoch) {
                            interrupted(GatewayFailure.failure(t,r?.code))
                            if(r?.code==401 || r?.code==403) state.value=ConnectionState.AUTH_FAILED
                        }
                        done.complete(Unit)
                    }
                })
                val active = Session(epoch, connectedSocket, publisher, receipts, replay)
                synchronized(this@GatewayConnection) {
                    if (isActive && generation.get() == epoch) session.set(active)
                    else { connectedSocket.cancel(); done.complete(Unit) }
                }
                try { done.await() } finally {
                    generation.compareAndSet(epoch,epoch+1)
                    connectedSocket.cancel()
                    session.compareAndSet(active, null)
                    receipts.close()
                }
                ensureActive()
                if(state.value==ConnectionState.AUTH_FAILED) break
                state.value=ConnectionState.BACKOFF
                val cap=minOf(300_000L,1000L shl attempt.coerceAtMost(8)); attempt++
                wake.awaitBackoff(Random.nextLong(cap/2,cap+1),networkGeneration)
                } catch(e: CancellationException) { throw e }
                  catch(e: Exception) {
                    state.value=ConnectionState.BACKOFF
                    detail.value=if(e.message?.startsWith("Gateway enrollment temporarily unavailable")==true) "${e.message}. Retrying with backoff." else "Connection unavailable: ${e.javaClass.simpleName}"
                    val cap=minOf(300_000L,1000L shl attempt.coerceAtMost(8));attempt++
                    wake.awaitBackoff(Random.nextLong(cap/2,cap+1),networkGeneration)
                }
            }
            } finally {
                monitor.close()
                if(state.value==ConnectionState.AUTH_FAILED) ConnectionService.showAttentionNeeded(g,detail.value)
            }
        }
    }
}
class ConnectionService: Service() {
    override fun onBind(i: Intent?)=null
    override fun onStartCommand(i: Intent?,flags: Int,startId: Int): Int {
        if(!graph.settings.gateway.value.enabled) {stopSelf(startId);return START_NOT_STICKY}
        startForeground(880,Notification.Builder(this,"connection").setSmallIcon(R.drawable.ic_stat).setContentTitle("SIConnect remote bridge")
            .setContentText("Owner-enabled authenticated gateway connection").setOngoing(true).build())
        running=true;graph.gateway.start(); return START_STICKY
    }
    override fun onDestroy() { running=false;graph.gateway.stop(); super.onDestroy() }
    companion object {
        @Volatile private var running=false
        private val assistanceLock=Mutex()
        private val lastAssisted=java.util.concurrent.atomic.AtomicLong()
        /** Replace the ongoing-connection text: the loop has stopped and needs the owner. */
        internal fun showAttentionNeeded(g:RuntimeGraph,reason:String) {
            if(!running) return
            runCatching {
                g.context.getSystemService(NotificationManager::class.java).notify(880,Notification.Builder(g.context,"connection").setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle("SIConnect remote bridge stopped").setContentText(reason).setStyle(Notification.BigTextStyle().bigText(reason))
                    .setContentIntent(PendingIntent.getActivity(g.context,880,g.context.packageManager.getLaunchIntentForPackage(g.context.packageName),PendingIntent.FLAG_IMMUTABLE))
                    .setOngoing(true).build())
            }
        }
        internal fun requestSavedStart(g:RuntimeGraph) {g.context.startForegroundService(Intent(g.context,ConnectionService::class.java))}
        /** Restore only the already owner-enabled bridge. Privilege assistance is fixed to
         * this app, ten seconds, current selected authority and existing advanced controls. */
        fun restoreOwnerEnabled(g:RuntimeGraph) {
            if(!g.settings.gateway.value.enabled || running) return
            try {g.context.startForegroundService(Intent(g.context,ConnectionService::class.java))}
            catch(e:RuntimeException) {
                g.gateway.backgroundStartBlocked(e.javaClass.simpleName)
                if(e !is ForegroundServiceStartNotAllowedException) return
                g.scope.launch {assistanceLock.withLock {
                    try {
                        g.ready.await()
                        if(!g.settings.gateway.value.enabled || running || !g.settings.controls.value.privilegedEnabled || !g.privileged.available()) return@withLock
                        val now=android.os.SystemClock.elapsedRealtime();val previous=lastAssisted.get()
                        if(previous!=0L && now-previous<30_000) return@withLock
                        lastAssisted.set(now)
                        val result=g.engine.submit(InvocationRequest(agentId="local-owner",capabilityId="system.restore_bridge"),Origin.LOCAL_OWNER)
                        if(result.state!=RequestState.SUCCEEDED) g.gateway.backgroundStartBlocked(result.errorCode ?: "BRIDGE_START_NOT_CONFIRMED")
                    } catch(cancelled:CancellationException) {throw cancelled}
                    catch(error:Exception) {
                        g.events.emit(Event(System.currentTimeMillis(),eventType="gateway.background_start.assistance_failed",deviceId=g.settings.deviceId,
                            errorCode=error.javaClass.simpleName,detail="Selected backend could not restore the existing bridge; owner recovery may be required"))
                    }
                }}
            }
        }
    }
}
