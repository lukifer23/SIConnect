// Test-only device peer. Physical phone evidence is collected separately by device-client.mjs.
import { test, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { randomBytes, createHash, createCipheriv } from 'node:crypto';
import { mkdtemp, readFile, writeFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { promisify } from 'node:util';
import { execFile, spawn } from 'node:child_process';
import WebSocket from 'ws';
import { checkPublicOrigin } from '../scripts/check-public-origin.mjs';
import { Client, StreamableHTTPClientTransport, auth } from '@modelcontextprotocol/client';
import { Client as LegacyClient } from '@modelcontextprotocol/sdk/client/index.js';
import { StreamableHTTPClientTransport as LegacyTransport } from '@modelcontextprotocol/sdk/client/streamableHttp.js';

const secret=()=>randomBytes(32).toString('base64url');
const replayAgent=secret(), capacityAgent=secret(), loadAgentA=secret(), loadAgentB=secret(), idleAgent=secret();
const agent=secret(), otherAgent=secret(), revokedAgent=secret(), device=secret(), enrollment=secret();
const hash=x=>createHash('sha256').update(x).digest('hex');
const base='http://127.0.0.1:8788';
let dir, worker, socket;
let executions=0;
let writes=0;
let output='';
const storedResults=new Map();
const storedOperations=new Map();
const receivedInvocations=new Map();
let cancellationMessages=0;
let progressAcknowledged=false;
const capabilities=()=>[
  {descriptor:{id:'test.echo',version:1,title:'Fixture echo',description:'Test-only protocol peer',risk:'READ_ONLY',inputSchema:{type:'object',properties:{value:{type:'string'}},required:['value'],additionalProperties:false}},availability:'IMPLEMENTED'},
  {descriptor:{id:'test.write',version:1,title:'Fixture write',description:'Test-only disposable memory record',risk:'LOW_IMPACT',inputSchema:{type:'object',properties:{value:{type:'string'}},required:['value'],additionalProperties:false}},availability:'IMPLEMENTED'},
  {descriptor:{id:'requests.get',version:1,title:'Fixture stored request',description:'Test-only result reconciliation',risk:'READ_ONLY',inputSchema:{type:'object',properties:{requestId:{type:'string'},view:{type:'string',enum:['FULL','STATE']}},required:['requestId'],additionalProperties:false}},availability:'IMPLEMENTED'}
];
// The requests.get of phones built before the STATE view.
const legacyCapabilities=()=>capabilities().map(c=>c.descriptor.id!=='requests.get'?c:{...c,descriptor:{...c.descriptor,inputSchema:{type:'object',properties:{requestId:{type:'string'}},required:['requestId'],additionalProperties:false}}});
function respond(peer) {
  peer.on('message',raw=>{
    const m=JSON.parse(raw);
    if(m.type==='cancel') cancellationMessages++;
    if(m.type!=='invoke') return;
    receivedInvocations.set(m.id,m.request);
    const operation=JSON.stringify([m.request.capabilityId,m.request.arguments,m.request.expiresAtMs ?? null]);
    if(storedOperations.has(m.id)) {
      if(storedOperations.get(m.id)!==operation) peer.send(JSON.stringify({type:'error',id:m.id,requestId:m.id,code:'IDEMPOTENCY_CONFLICT'}));
      else peer.send(JSON.stringify({type:'result',id:m.id,record:storedResults.get(m.id)}));
      return;
    }
    // A lookup the phone has not answered yet, to occupy the observation lane.
    if(m.request.capabilityId==='requests.get' && m.request.arguments.requestId==='hold-lookup') return;
    executions++;
    if(m.request.capabilityId==='test.write') writes++;
    const target=m.request.arguments.requestId, stored=storedResults.get(target);
    const output=m.request.capabilityId!=='requests.get'?{value:m.request.arguments.value}
      :m.request.arguments.view==='STATE'?(stored?{view:'STATE',requestId:target,state:stored.state,terminal:true}:undefined):stored;
    const record={requestId:m.id,state:'SUCCEEDED',result:{output,backend:'TEST_ONLY'}};
    if(m.request.capabilityId==='test.write' || m.request.idempotencyKey) {storedResults.set(m.id,record);storedOperations.set(m.id,operation)}
    if(m.request.arguments.value==='lose-after-commit') {peer.close();return;}
    if(m.request.arguments.value==='hold-after-commit') return;
    // A phone that durably recorded the request and is still executing, then withholds its reply.
    if(m.request.arguments.value==='progress-then-hold') {
      if(progressAcknowledged) for(const state of ['RECEIVED','EXECUTING']) peer.send(JSON.stringify({type:'progress',id:m.id,state}));
      return;
    }
    peer.send(JSON.stringify({type:'result',id:m.id,record}));
  });
}
async function reconnectPeer() {
  const peer=new WebSocket(base.replace('http:','ws:')+'/device/test-device',{headers:{Authorization:`Bearer ${device}`}});
  await new Promise((resolve,reject)=>{peer.once('open',resolve);peer.once('error',reject)});
  const ack=new Promise(resolve=>peer.on('message',raw=>{if(JSON.parse(raw).type==='hello_ack') resolve()}));
  peer.send(JSON.stringify({type:'hello',capabilities:capabilities()}));
  await ack;respond(peer);socket=peer;return peer;
}
before(async()=>{
  dir=await mkdtemp(join(tmpdir(),'siconnect-protocol-'));
  const config={name:'siconnect-protocol-test',main:resolve('src/index.ts'),compatibility_date:'2026-10-20',compatibility_flags:['nodejs_compat','global_fetch_strictly_public','enable_request_signal'],
    kv_namespaces:[{binding:'OAUTH_KV',id:'00000000000000000000000000000000'}],
    durable_objects:{bindings:[{name:'DEVICES',class_name:'DeviceBridge'}]},migrations:[{tag:'v1',new_sqlite_classes:['DeviceBridge']}],
    vars:{PUBLIC_ORIGIN:base,DEVICE_ENROLL_TOKEN:enrollment,RECEIPT_AFTER_MS:'1500',AGENTS_JSON:JSON.stringify([{id:'test-agent',deviceId:'test-device',tokenSha256:hash(agent),expiresAt:Date.now()+3600000},{id:'revoked-agent',deviceId:'test-device',tokenSha256:hash(revokedAgent),expiresAt:Date.now()+3600000},{id:'replay-agent',deviceId:'test-device',tokenSha256:hash(replayAgent),expiresAt:Date.now()+3600000},{id:'second-agent',deviceId:'test-device',tokenSha256:hash(otherAgent),expiresAt:Date.now()+3600000},{id:'capacity-agent',deviceId:'test-device',tokenSha256:hash(capacityAgent),expiresAt:Date.now()+3600000},{id:'load-a',deviceId:'test-device',tokenSha256:hash(loadAgentA),expiresAt:Date.now()+3600000},{id:'load-b',deviceId:'test-device',tokenSha256:hash(loadAgentB),expiresAt:Date.now()+3600000},{id:'idle-agent',deviceId:'test-device',tokenSha256:hash(idleAgent),expiresAt:Date.now()+3600000}])}};
  await writeFile(join(dir,'wrangler.json'),JSON.stringify(config),{mode:0o600});
  worker=spawn(resolve('node_modules/.bin/wrangler'),['dev','--config',join(dir,'wrangler.json'),'--port','8788','--ip','127.0.0.1','--local'],{env:{...process.env,WRANGLER_SEND_METRICS:'false'},stdio:['ignore','pipe','pipe']});
  worker.stdout.on('data',b=>{output+=b}); worker.stderr.on('data',b=>{output+=b});
  let online=false;
  for(let i=0;i<150;i++) { try { online=(await fetch(base+'/health')).ok } catch {} if(online) break; await new Promise(r=>setTimeout(r,100)); }
  assert.ok(online,output.replaceAll(agent,'<redacted>').replaceAll(enrollment,'<redacted>'));
  const registered=await fetch(base+'/register/test-device',{method:'POST',headers:{Authorization:`Bearer ${enrollment}`,'Content-Type':'application/json'},body:JSON.stringify({deviceToken:device})});
  assert.equal(registered.status,200);
  socket=new WebSocket(base.replace('http:','ws:')+'/device/test-device',{headers:{Authorization:`Bearer ${device}`}});
  await new Promise((resolve,reject)=>{socket.once('open',resolve);socket.once('error',reject)});
  socket.send(JSON.stringify({type:'hello',deviceId:'test-device',capabilities:capabilities()}));
  respond(socket);
  await new Promise(r=>setTimeout(r,100));
});
after(async()=>{socket?.close();worker?.kill('SIGTERM');if(dir) await rm(dir,{recursive:true,force:true});});

async function client(legacy=false,token=agent){
  const c=legacy?new LegacyClient({name:'SIConnect-v1-test',version:'1'}):new Client({name:'SIConnect-v2-test',version:'1'});
  const Transport=legacy?LegacyTransport:StreamableHTTPClientTransport;
  await c.connect(new Transport(new URL(base+'/mcp'),{requestInit:{headers:{Authorization:`Bearer ${token}`}}}));
  return c;
}
test('unauthenticated MCP and device connections are refused',async()=>{
  assert.equal((await fetch(base+'/mcp',{method:'POST',body:'{}'})).status,401);
  assert.equal((await fetch(base+'/device/test-device')).status,401);
});
test('public origin agrees across health, challenge, resource and OAuth discovery', async () => {
  assert.equal(await checkPublicOrigin(base), base);
});
test('enrollment retries with the original credential and rejects a different one', async()=>{
  const register=value=>fetch(base+'/register/test-device',{method:'POST',headers:{
    Authorization:`Bearer ${enrollment}`,'Content-Type':'application/json'
  },body:JSON.stringify({deviceToken:value})});
  assert.equal((await register(device)).status,200);
  assert.equal((await register(secret())).status,409);
  assert.equal((await register(device)).status,200);
});

async function pairingReceipt(code,agentId) {
  const hashValue=hash(code);
  const peer=socket;
  return new Promise((resolve,reject)=>{
    const listener=raw=>{
      const message=JSON.parse(raw);
      if(message.type!=='pairing_status' || message.hash!==hashValue) return;
      clearTimeout(timer);
      peer.off('message',listener);
      resolve(message.status);
    };
    const timer=setTimeout(()=>{peer.off('message',listener);reject(new Error('No pairing status receipt'));},2000);
    peer.on('message',listener);
    peer.send(JSON.stringify({type:'pairing_check',agentId,hash:hashValue}));
  });
}

test('official v1 client initializes 2025-era, lists and calls structured tools',async()=>{
  const c=await client(true);
  try { assert.equal((await c.listTools()).tools[0].name,'test_echo'); const r=await c.callTool({name:'test_echo',arguments:{value:'legacy'}});assert.equal(r.structuredContent.result.output.value,'legacy'); }
  finally {await c.close()}
});
test('official v2 client discovers statelessly and handles concurrent calls',async()=>{
  const c=await client();
  try {
    assert.equal((await c.listTools()).tools.length,4);
    const before=executions;
    const values=await Promise.all([1,2,3,4].map(n=>c.callTool({name:'test_echo',arguments:{value:String(n)}})));
    assert.equal(executions-before,4);assert.equal(values[2].structuredContent.result.output.value,'3');
  } finally {await c.close()}
});
test('SDK validates arguments and unknown tools without device execution',async()=>{
  const c=await client();const before=executions;
  try {
    const bad=await c.callTool({name:'test_echo',arguments:{value:42}});assert.equal(bad.isError,true);
    await assert.rejects(c.callTool({name:'unknown',arguments:{}}),{code:-32602});
    assert.equal(executions,before);
  } finally {await c.close()}
});
for(const legacy of [true,false]) test(`official v${legacy?1:2} client retries an immutable operation without a second execution`,async()=>{
  const c=await client(legacy);const before=executions;
  const key=secret(),arguments_={value:'retry-fixture',_siconnectOperationKey:key};
  try {
    const schema=(await c.listTools()).tools.find(t=>t.name==='test_write').inputSchema;
    assert.equal(schema.properties._siconnectOperationKey.maxLength,100);
    const first=await c.callTool({name:'test_write',arguments:arguments_});
    const id=first.structuredContent.requestId;
    assert.equal(first.isError,false);
    assert.equal(id,'mcp:'+hash(JSON.stringify(['test-device','test-agent',key])));
    assert.deepEqual(receivedInvocations.get(id).arguments,{value:'retry-fixture'});
    assert.equal(receivedInvocations.get(id).expiresAtMs,undefined);
    assert.equal(receivedInvocations.get(id).idempotencyKey,id);
    // A later transport attempt must not turn the original deadline into a new operation.
    await new Promise(r=>setTimeout(r,5));
    const repeat=await c.callTool({name:'test_write',arguments:arguments_});
    assert.deepEqual(repeat.structuredContent,first.structuredContent);
    assert.equal(executions,before+1);
    for(const changed of [{name:'test_write',arguments:{...arguments_,value:'changed'}},{name:'test_echo',arguments:arguments_}]) {
      const conflict=await c.callTool(changed);
      assert.equal(conflict.isError,true);assert.equal(conflict.structuredContent.error,'IDEMPOTENCY_CONFLICT');
    }
    assert.equal(executions,before+1);
    const fresh=await c.callTool({name:'test_write',arguments:{...arguments_,_siconnectOperationKey:secret()}});
    assert.notEqual(fresh.structuredContent.requestId,id);
    const unkeyed=await c.callTool({name:'test_write',arguments:{value:'unkeyed'}});
    const next=await c.callTool({name:'test_write',arguments:{value:'unkeyed'}});
    assert.notEqual(unkeyed.structuredContent.requestId,next.structuredContent.requestId);
    assert.ok(receivedInvocations.get(next.structuredContent.requestId).expiresAtMs>Date.now());
    assert.equal(executions,before+4);
  } finally {await c.close()}
});
test('invalid retry keys never reach the device',async()=>{
  const c=await client();const before=executions;
  try {
    for(const key of ['', 'x'.repeat(101),42,null]) {
      assert.equal((await c.callTool({name:'test_write',arguments:{value:'invalid',_siconnectOperationKey:key}})).isError,true);
    }
    assert.equal(executions,before);
  } finally {await c.close()}
});
test('concurrent keyed retries identify the original in-flight request', {timeout:5000},async()=>{
  const c=await client();const peer=socket;const before=executions;
  const arguments_={value:'hold-after-commit',_siconnectOperationKey:secret()};
  const received=new Promise(resolve=>{
    const listener=raw=>{const m=JSON.parse(raw);if(m.type==='invoke' && m.request.arguments.value==='hold-after-commit'){peer.off('message',listener);resolve(m)}};
    peer.on('message',listener);
  });
  let first,invocation;
  try {
    first=c.callTool({name:'test_write',arguments:arguments_});invocation=await received;
    const duplicate=await c.callTool({name:'test_write',arguments:arguments_});
    assert.equal(duplicate.isError,true);
    assert.equal(duplicate.structuredContent.error,'REQUEST_IN_FLIGHT');
    assert.equal(duplicate.structuredContent.requestId,invocation.id);
    assert.equal(duplicate.structuredContent.recovery.arguments.requestId,invocation.id);
    assert.equal(duplicate.structuredContent.recovery.doNotResubmitMutation,true);
    assert.equal(executions,before+1);
  } finally {
    if(invocation) peer.send(JSON.stringify({type:'result',id:invocation.id,record:storedResults.get(invocation.id)}));
    if(first) await first;
    await c.close();
  }
});
test('a keyed retry after a lost mutation response returns its original committed record',async()=>{
  const c=await client();const before=executions;
  const arguments_={value:'lose-after-commit',_siconnectOperationKey:secret()};
  try {
    const lost=await c.callTool({name:'test_write',arguments:arguments_});
    assert.equal(lost.structuredContent.error,'DEVICE_DISCONNECTED_UNKNOWN_OUTCOME');
    await reconnectPeer();
    const recovered=await c.callTool({name:'test_write',arguments:arguments_});
    assert.equal(recovered.isError,false);
    assert.equal(recovered.structuredContent.requestId,lost.structuredContent.requestId);
    assert.equal(recovered.structuredContent.state,'SUCCEEDED');
    assert.equal(executions,before+1);
  } finally {await c.close()}
});
test('OAuth SDK authorization, browser consent, single-use pairing, PKCE, refresh and tool invocation',async()=>{
  const code='test-device.pair_'+randomBytes(18).toString('base64url');
  const expiresAt=Date.now()+600000,agentId='oauth-test-agent';
  const iv=randomBytes(12), cipher=createCipheriv('aes-256-gcm',createHash('sha256').update(code).digest(),iv);
  cipher.setAAD(Buffer.from(`test-device|${agentId}|${expiresAt}`));
  const payload=Buffer.from(JSON.stringify({agentId,deviceId:'test-device',agentToken:agent}));
  const encrypted=Buffer.concat([cipher.update(payload),cipher.final(),cipher.getAuthTag()]);
  const saved=new Promise((resolve,reject)=>{
    const timer=setTimeout(()=>reject(new Error('Pairing acknowledgement missing')),3000);
    const listener=raw=>{const m=JSON.parse(raw);if(m.type==='pairing_saved' && m.hash===hash(code)){clearTimeout(timer);socket.off('message',listener);resolve()}};
    socket.on('message',listener);
  });
  socket.send(JSON.stringify({type:'pairing',invitation:{hash:hash(code),agentId,expiresAt,sealed:Buffer.concat([iv,encrypted]).toString('base64url')}}));
  await saved;
  let registration,tokens,verifier,authorizationUrl,discovery;
  const provider={redirectUrl:'http://127.0.0.1:49152/callback',clientMetadata:{client_name:'SIConnect OAuth integration',redirect_uris:['http://127.0.0.1:49152/callback'],grant_types:['authorization_code','refresh_token'],response_types:['code'],token_endpoint_auth_method:'none'},
    clientInformation:()=>registration,saveClientInformation:v=>{registration=v},tokens:()=>tokens,saveTokens:v=>{tokens=v},saveCodeVerifier:v=>{verifier=v},codeVerifier:()=>verifier,
    redirectToAuthorization:v=>{authorizationUrl=v},state:()=> 'integration-state',saveDiscoveryState:v=>{discovery=v},discoveryState:()=>discovery,
    validateResourceURL:async(server,resource)=>{if(resource) assert.equal(resource,base+'/mcp');return new URL(base+'/mcp')}};
  assert.equal(await auth(provider,{serverUrl:base+'/mcp',scope:'phone:control offline_access'}),'REDIRECT');
  assert.equal(authorizationUrl.searchParams.get('code_challenge_method'),'S256');
  const page=await fetch(authorizationUrl);assert.equal(page.status,200);
  const html=await page.text();assert.ok(html.includes('SIConnect OAuth integration'));
  const handle=/name="handle" value="([^"]+)"/.exec(html)[1];
  const cookie=page.headers.getSetCookie().map(x=>x.split(';')[0]).join('; ');
  const form=new URLSearchParams({handle,code,decision:'approve'});
  // A forged browser cannot consume the valid phone invitation.
  assert.equal((await fetch(base+'/authorize',{method:'POST',body:form,redirect:'manual'})).status,400);
  assert.equal(await pairingReceipt(code,agentId),'saved');
  const disconnected = new Promise(resolve=>socket.once('close',resolve));
  socket.close(); await disconnected;
  const approved=await fetch(base+'/authorize',{method:'POST',headers:{Cookie:cookie},body:form,redirect:'manual'});
  assert.equal(approved.status,302,await approved.text());
  // The phone missed the push. Its persisted hash recovers the receipt without republishing the code.
  await reconnectPeer();
  assert.equal(await pairingReceipt(code,agentId),'consumed');
  const callback=new URL(approved.headers.get('Location'));assert.equal(callback.searchParams.get('state'),'integration-state');
  const exchangeStart = Math.floor(Date.now()/1000);
  assert.equal(await auth(provider,{serverUrl:base+'/mcp',authorizationCode:callback.searchParams.get('code'),iss:callback.searchParams.get('iss')}),'AUTHORIZED');
  assert.ok(tokens.access_token);assert.ok(tokens.refresh_token);
  // Inspect only key expiry in this test worker's disposable local KV namespace.
  async function storedGrantExpiry() {
    const { stdout } = await promisify(execFile)(resolve('node_modules/.bin/wrangler'), [
      'kv', 'key', 'list', '--local', '--config', join(dir, 'wrangler.json'),
      '--binding', 'OAUTH_KV', '--prefix', 'grant:' + agentId + ':',
    ], {env:{...process.env, WRANGLER_SEND_METRICS:'false'}});
    const keys = JSON.parse(stdout);
    assert.equal(keys.length, 1);
    assert.ok(Number.isInteger(keys[0].expiration));
    return keys[0].expiration;
  }
  const windowSeconds = 30 * 86400;
  const initialExpiry = await storedGrantExpiry();
  assert.ok(initialExpiry >= exchangeStart + windowSeconds && initialExpiry <= Math.floor(Date.now()/1000) + windowSeconds);
  const c=new Client({name:'OAuth SDK integration',version:'1'});
  try {await c.connect(new StreamableHTTPClientTransport(new URL(base+'/mcp'),{authProvider:provider}));assert.equal((await c.callTool({name:'test_echo',arguments:{value:'oauth'}})).structuredContent.result.output.value,'oauth');}
  finally {await c.close()}
  // Replay is refused: the used code is rejected before the spent consent is even consulted.
  assert.equal((await fetch(base+'/authorize',{method:'POST',headers:{Cookie:cookie},body:form,redirect:'manual'})).status,401);
  const offline=new Promise(resolve=>socket.once('close',resolve));
  socket.close();await offline;
  // KV measures in whole seconds. Cross one boundary before exercising an offline refresh.
  const waitMs = (initialExpiry - windowSeconds + 1) * 1000 - Date.now();
  if (waitMs > 0) await new Promise(resolve => setTimeout(resolve, waitMs));
  const refreshStart = Math.floor(Date.now()/1000);
  const oldRefresh = tokens.refresh_token;
  const old=tokens.access_token;assert.equal(await auth(provider,{serverUrl:base+'/mcp'}),'AUTHORIZED');assert.notEqual(tokens.access_token,old);
  assert.ok(tokens.refresh_token !== oldRefresh, 'Refresh token should rotate');
  const renewedExpiry = await storedGrantExpiry();
  assert.ok(renewedExpiry > initialExpiry);
  assert.ok(renewedExpiry >= refreshStart + windowSeconds && renewedExpiry <= Math.floor(Date.now()/1000) + windowSeconds);
  const restarted=new Client({name:'Restarted OAuth client',version:'1'});
  try {
    await restarted.connect(new StreamableHTTPClientTransport(new URL(base+'/mcp'),{authProvider:provider}));
    assert.equal((await restarted.callTool({name:'siconnect_connection',arguments:{}})).structuredContent.phoneSessionAcknowledged,false);
    await reconnectPeer();
    assert.equal((await restarted.callTool({name:'test_echo',arguments:{value:'after restart'}})).structuredContent.result.output.value,'after restart');
  } finally { await restarted.close(); }
  await rehello({revokedAgents:[agentId]});
  const rejected=await fetch(base+'/token',{method:'POST',body:new URLSearchParams({
    grant_type:'refresh_token',client_id:registration.client_id,refresh_token:tokens.refresh_token
  })});
  assert.equal((await rejected.json()).error,'invalid_grant');
});
test('authenticated socket replacement rejects old in-flight ownership and requires hello',async()=>{
  const old=socket;
  const c=await client();
  // Temporarily suppress the test peer response, leaving one real SDK call in flight.
  old.removeAllListeners('message');
  const received=new Promise(resolve=>old.on('message',raw=>{const m=JSON.parse(raw);if(m.type==='invoke') resolve(m)}));
  const call=c.callTool({name:'test_echo',arguments:{value:'replacement-test'}});
  await received;
  const next=new WebSocket(base.replace('http:','ws:')+'/device/test-device',{headers:{Authorization:`Bearer ${device}`}});
  await new Promise((resolve,reject)=>{next.once('open',resolve);next.once('error',reject)});
  const result=await call;
  assert.equal(result.isError,true);assert.equal(result.structuredContent.error,'DEVICE_REPLACED_UNKNOWN_OUTCOME');
  assert.equal(result.structuredContent.recovery.doNotResubmitMutation,true);
  assert.equal((await (await fetch(base+'/connection',{headers:{Authorization:`Bearer ${agent}`}})).json()).online,false);
  const disconnected=await c.callTool({name:'siconnect_connection',arguments:{}});
  assert.equal(disconnected.isError,false);
  assert.equal(disconnected.structuredContent.phoneSessionAcknowledged,false);
  assert.equal(disconnected.structuredContent.phoneReachability,'NO_SESSION');
  assert.equal(disconnected.structuredContent.executionDispatched,false);
  const ack=new Promise(resolve=>next.on('message',raw=>{if(JSON.parse(raw).type==='hello_ack') resolve()}));
  next.send(JSON.stringify({type:'hello',capabilities:capabilities()}));
  await ack;respond(next);
  socket=next;
  assert.equal((await c.callTool({name:'siconnect_connection',arguments:{}})).structuredContent.phoneSessionAcknowledged,true);
  assert.equal((await c.callTool({name:'test_echo',arguments:{value:'new-session'}})).structuredContent.result.output.value,'new-session');
  await c.close();
});
test('client transport abort does not issue execution cancellation after fixture commit', {timeout:5000}, async()=>{
  const c=await client();const controller=new AbortController();const peer=socket;
  const received=new Promise(resolve=>{
    const listener=raw=>{const m=JSON.parse(raw);if(m.type==='invoke' && m.request.arguments.value==='hold-after-commit'){peer.off('message',listener);resolve(m)}};
    peer.on('message',listener);
  });
  try {
    const call=c.callTool({name:'test_write',arguments:{value:'hold-after-commit'}},{signal:controller.signal});
    const rejected=assert.rejects(call);
    const invocation=await received;controller.abort();await rejected;
    await new Promise(resolve=>setTimeout(resolve,100));
    assert.equal(cancellationMessages,0);
    peer.send(JSON.stringify({type:'result',id:invocation.id,record:storedResults.get(invocation.id)}));
    const lookup=await c.callTool({name:'requests_get',arguments:{requestId:invocation.id}});
    assert.equal(lookup.structuredContent.result.output.state,'SUCCEEDED');
    assert.equal(lookup.structuredContent.result.output.requestId,invocation.id);
  } finally {await c.close()}
});
test('lost mutation result reconciles the original stored record without a second write',async()=>{
  const c=await client();const before=storedResults.size;
  try {
    const result=await c.callTool({name:'test_write',arguments:{value:'lose-after-commit'}});
    assert.equal(result.isError,true);
    assert.equal(result.structuredContent.error,'DEVICE_DISCONNECTED_UNKNOWN_OUTCOME');
    const original=result.structuredContent.requestId;
    assert.equal(result.structuredContent.recovery.arguments.requestId,original);
    assert.equal(storedResults.size,before+1);
    await reconnectPeer();
    const lookup=await c.callTool({name:'requests_get',arguments:{requestId:original}});
    assert.equal(lookup.structuredContent.result.output.requestId,original);
    assert.equal(lookup.structuredContent.result.output.state,'SUCCEEDED');
    assert.equal(storedResults.size,before+1);
    assert.equal(cancellationMessages,0);
  } finally {await c.close()}
});
test('device output error preserves original request ID and bounded retrieval guidance',async()=>{
  const c=await client();const peer=socket;
  peer.removeAllListeners('message');
  peer.on('message',raw=>{const m=JSON.parse(raw);if(m.type==='invoke') peer.send(JSON.stringify({type:'error',id:m.id,requestId:m.id,code:'RESULT_TOO_LARGE',executionState:'SUCCEEDED',recovery:{tool:'requests_output',arguments:{requestId:m.id,offset:0},doNotResubmitMutation:true}}))});
  try {
    const result=await c.callTool({name:'test_echo',arguments:{value:'oversize'}});
    assert.equal(result.isError,true);assert.equal(result.structuredContent.error,'RESULT_TOO_LARGE');
    assert.equal(result.structuredContent.executionState,'SUCCEEDED');
    assert.equal(result.structuredContent.recovery.tool,'requests_output');
    assert.equal(result.structuredContent.recovery.arguments.requestId,result.structuredContent.requestId);
  } finally {peer.removeAllListeners('message');respond(peer);await c.close()}
});
test('device disconnect is reported as offline rather than synthetic success',async()=>{
  socket.close();await new Promise(r=>setTimeout(r,100));
  const c=await client();
  try {
    const r=await c.callTool({name:'test_echo',arguments:{value:'offline'}});
    assert.equal(r.isError,true);assert.equal(r.structuredContent.error,'DEVICE_OFFLINE');
    assert.equal(r.structuredContent.failureLayer,'TRANSPORT');assert.equal(r.structuredContent.executionDispatched,false);
    assert.equal(r.structuredContent.backendAvailability,'UNKNOWN');
    assert.equal(r.structuredContent.safeToRetry,true);assert.ok(r.structuredContent.requestId,'the attempt identity is reported');
    assert.equal(r.structuredContent.recovery,undefined,'nothing was stored to reconcile');
  }
  finally {await c.close()}
});

async function rehello(extra={}) {
  if(socket.readyState!==WebSocket.OPEN) await reconnectPeer();
  const ack=new Promise(resolve=>{const l=raw=>{const m=JSON.parse(raw);if(m.type==='hello_ack'){socket.off('message',l);resolve(m)}};socket.on('message',l)});
  socket.send(JSON.stringify({type:'hello',capabilities:capabilities(),...extra}));
  // The peer sends progress only when the gateway acknowledged it, as the phone does.
  progressAcknowledged=(await ack).progressFrames===true;
}

test('status distinguishes handshake, silent socket and correlated phone reply without executing a tool', async () => {
  await rehello();
  const c = await client();
  const status = async () => {
    const response = await c.callTool({name: 'siconnect_connection', arguments: {}});
    assert.equal(response.isError, false);
    assert.equal(response.structuredContent.executionDispatched, false);
    return response.structuredContent;
  };
  const frames = [];
  const observe = raw => {
    const frame = JSON.parse(raw);
    if (frame.type === 'connection_probe') frames.push(frame.id);
  };
  const peer = socket;
  peer.on('message', observe);
  const before = executions;
  try {
    assert.equal((await status()).phoneReachability, 'UNSUPPORTED');
    assert.deepEqual(frames, []);
    await rehello({connectionProbe: true});
    const silent = await Promise.all([status(), status()]);
    assert.equal(frames.length, 1, 'Simultaneous checks should share one frame');
    for (const observation of silent) {
      assert.equal(observation.phoneReachability, 'UNCONFIRMED');
      assert.equal(observation.phoneSessionAcknowledged, true);
    }
    const staleId = frames[0];
    peer.once('message', raw => {
      const frame = JSON.parse(raw);
      assert.equal(frame.type, 'connection_probe');
      assert.notEqual(frame.id, staleId);
      peer.send(JSON.stringify({type: 'connection_probe_ack', id: staleId}));
    });
    assert.equal((await status()).phoneReachability, 'UNCONFIRMED');
    peer.once('message', raw => {
      const frame = JSON.parse(raw);
      peer.send(JSON.stringify({type: 'connection_probe_ack', id: frame.id}));
    });
    assert.equal((await status()).phoneReachability, 'RESPONDED');
    const checking = status();
    await new Promise(resolve => peer.once('message', resolve));
    await reconnectPeer();
    assert.notEqual((await checking).phoneReachability, 'RESPONDED');
    assert.equal(executions, before);
  } finally {
    peer.off('message', observe);
    await c.close();
  }
});

test('identical reconnect catalogs retain their revision and changed catalogs get a new revision',async()=>{
  const catalog=async()=>await (await fetch(base+'/connection',{headers:{Authorization:`Bearer ${agent}`}})).json();
  await rehello();
  const before=await catalog();
  await reconnectPeer();
  assert.equal((await catalog()).revision,before.revision);
  try {
    const changed=capabilities();changed[0].descriptor.title='Updated title';
    await rehello({capabilities:changed});
    const next=await catalog();
    assert.notEqual(next.revision,before.revision);
    assert.equal(next.capabilities[0].descriptor.title,'Updated title');
  } finally {await rehello();}
});

test('warm MCP catalog follows changed descriptors and scope mode across socket replacement', {timeout:10000}, async () => {
  await rehello();
  const c = await client();
  try {
    const title = async () => (await c.listTools()).tools.find(t => t.name === 'test_echo')?.title;
    assert.equal(await title(), capabilities()[0].descriptor.title);
    const changed = capabilities();
    changed[0].descriptor.title = 'Newly announced echo';
    await rehello({capabilities:changed});
    assert.equal(await title(), 'Newly announced echo');

    // Scope negotiation can change independently of the schema hash.
    await rehello({capabilities:changed, scopedDiscovery:true});
    const scopeRequested = new Promise(resolve => socket.once('message', raw => resolve(JSON.parse(raw))));
    const listing = c.listTools();
    assert.equal((await scopeRequested).type, 'discovery_scope');
    await reconnectPeer();
    const interrupted = await listing;
    assert.equal(interrupted._meta['dev.siconnect/scopeStatus'], 'UNCONFIRMED');
    assert.deepEqual(interrupted.tools.map(t => t.name), ['siconnect_connection']);

    await rehello({capabilities:changed});
    assert.equal(await title(), 'Newly announced echo');
    const status = await c.callTool({name:'siconnect_connection', arguments:{}});
    assert.equal(status.structuredContent.nativeCatalogTools, changed.length);
    const pub = await fetch(base + '/connection', {headers: {Authorization:'Bearer ' + agent,
      'X-SIConnect-Catalog-Revision':'fixture'}});
    assert.equal((await pub.json()).capabilities.length, changed.length);
  } finally { await c.close(); await rehello(); }
});

test('one malformed or colliding phone descriptor does not break the MCP endpoint',async()=>{
  const bad=[...capabilities(),
    {descriptor:{id:'test.bad_schema',version:1,title:'Bad',description:'x',risk:'READ_ONLY',inputSchema:{type:'object',properties:{_siconnectOperationKey:{type:'string'}}}},availability:'IMPLEMENTED'},
    {descriptor:{id:'test.echo',version:2,title:'Duplicate echo',description:'x',risk:'READ_ONLY',inputSchema:{type:'object',properties:{}}},availability:'IMPLEMENTED'},
    {descriptor:{id:'siconnect.connection',version:1,title:'Shadow',description:'x',risk:'READ_ONLY',inputSchema:{type:'object',properties:{}}},availability:'IMPLEMENTED'}];
  if(socket.readyState!==WebSocket.OPEN) await reconnectPeer();
  const ack=new Promise(resolve=>{const l=raw=>{if(JSON.parse(raw).type==='hello_ack'){socket.off('message',l);resolve()}};socket.on('message',l)});
  socket.send(JSON.stringify({type:'hello',capabilities:bad}));await ack;
  const c=await client();
  try {
    const names=(await c.listTools()).tools.map(t=>t.name);
    assert.ok(names.includes('test_echo') && names.includes('test_write') && names.includes('siconnect_connection'));
    assert.ok(!names.includes('test_bad_schema'));
    assert.equal(names.filter(n=>n==='test_echo').length,1);
    assert.equal(names.filter(n=>n==='siconnect_connection').length,1);
    assert.equal((await c.callTool({name:'test_echo',arguments:{value:'still works'}})).structuredContent.result.output.value,'still works');
  } finally {await c.close();await rehello()}
});

async function exchange(frame, expected, peer = socket) {
  return new Promise((resolve, reject) => {
    const finish = (value, error) => {
      clearTimeout(timer);
      peer.off('close', close); peer.off('message', message);
      if (error) reject(error); else resolve(value);
    };
    const message = raw => {
      const reply = JSON.parse(raw);
      if (reply.type === expected && (!frame.id || frame.id === reply.id)) finish(reply);
    };
    const close = code => finish({closed:code});
    const timer = setTimeout(() => finish(null, new Error('Missing reply to ' + frame.type)), 4000);
    peer.on('message', message); peer.once('close', close);
    peer.send(JSON.stringify(frame));
  });
}

test('catalog at the supported limit handshakes and one additional capability is rejected', async () => {
  const cap = capabilities()[0];
  const rows = Array.from({length:129}, (_, i) => ({...cap, descriptor:{...cap.descriptor,id:'fixture.tool_' + i}}));
  try {
    assert.equal((await exchange({type:'hello',capabilities:rows.slice(0,128)}, 'hello_ack')).type,'hello_ack');
    assert.equal((await exchange({type:'hello',capabilities:rows}, 'hello_ack')).closed,1008);
  } finally { await reconnectPeer(); }
});

const shippedFrame = process.env.SICONNECT_TEST_CATALOG;
test('shipped Android catalog handshakes and every descriptor survives MCP schema compilation', {skip:!shippedFrame}, async () => {
  const frame = JSON.parse(await readFile(shippedFrame, 'utf8'));
  const ids = frame.capabilities.map(cap => cap.descriptor.id);
  const listener = raw => {
    const m = JSON.parse(raw);
    if (m.type === 'discovery_scope') socket.send(JSON.stringify({type:'discovery_scope_result',id:m.id,allowed:ids}));
  };
  socket.on('message', listener);
  try {
    assert.equal((await exchange(frame, 'hello_ack')).type,'hello_ack', 'Worker rejected ' + ids.length + ' Android descriptors');
    const c = await client();
    try { assert.deepEqual((await c.listTools()).tools.map(t=>t.name).sort(),
      [...ids.map(id=>id.replaceAll('.', '_')),'siconnect_connection'].sort()); }
    finally { await c.close(); }
  } finally { socket.off('message',listener); await rehello(); }
});

test('existing clients see independent live discovery scopes, readiness and reductions without reconnecting', async () => {
  let first = ['test.echo'];
  const listener = raw => {
    const m = JSON.parse(raw);
    if (m.type === 'discovery_scope') socket.send(JSON.stringify({type:'discovery_scope_result',id:m.id,
      allowed:m.agentToken === agent ? first : ['test.write']}));
  };
  socket.on('message',listener);
  const a = await client(), b = await client(false,otherAgent);
  try {
    await rehello({scopedDiscovery:true});
    const [one,two] = await Promise.all([a.listTools(),b.listTools()]);
    assert.equal(one._meta['dev.siconnect/scopeStatus'],'OBSERVED');
    assert.deepEqual(one.tools.map(t=>t.name), ['test_echo','siconnect_connection']);
    assert.equal(one.tools[0]._meta['dev.siconnect/availability'],'IMPLEMENTED');
    assert.deepEqual(two.tools.map(t=>t.name), ['test_write','siconnect_connection']);
    first = [];
    assert.deepEqual((await a.listTools()).tools.map(t=>t.name), ['siconnect_connection']);
    const response = await fetch(base+'/connection',{headers:{Authorization:'Bearer '+agent}});
    assert.deepEqual((await response.json()).capabilities,[]);
  } finally { await a.close(); await b.close(); socket.off('message',listener); await rehello(); }
});

test('scope timeout and offline discovery retain only connection diagnostics', {timeout:10000}, async () => {
  await rehello({scopedDiscovery:true});
  const c = await client();
  try {
    const silent = await c.listTools();
    assert.equal(silent._meta['dev.siconnect/scopeStatus'],'UNCONFIRMED');
    assert.deepEqual(silent.tools.map(t=>t.name),['siconnect_connection']);
    const closed = new Promise(resolve=>socket.once('close',resolve));
    socket.close(1000); await closed;
    const offline = await c.listTools();
    assert.equal(offline._meta['dev.siconnect/scopeStatus'],'NO_SESSION');
    assert.deepEqual(offline.tools.map(t=>t.name),['siconnect_connection']);
  } finally { await c.close(); await reconnectPeer(); }
});

test('acknowledged revocation pages survive replacement and duplicate delivery', async () => {
  await rehello({revocationReplay:true});
  const page = {type:'revocations', id:crypto.randomUUID(), agents:['replay-agent']};
  for (let n=0; n<2; n++) assert.equal((await exchange(page,'revocations_saved')).id,page.id);
  await reconnectPeer();
  const response = await fetch(base+'/connection',{headers:{Authorization:'Bearer '+replayAgent}});
  assert.equal(response.status,403);
});

test('revocation survives a reconnect and rollover of the phone revocation list',async()=>{
  await rehello({revokedAgents:['revoked-agent']});
  const headers={Authorization:`Bearer ${revokedAgent}`,'Content-Type':'application/json',Accept:'application/json, text/event-stream'};
  const list=()=>fetch(base+'/mcp',{method:'POST',headers,body:JSON.stringify({jsonrpc:'2.0',id:1,method:'tools/list',params:{}})});
  const mcp=await list();
  assert.equal(mcp.status,403);
  assert.equal((await mcp.json()).error,'AGENT_REVOKED');
  await reconnectPeer();
  await rehello({revokedAgents:[]});
  assert.equal((await list()).status,403);
  assert.equal((await fetch(base+'/connection',{headers})).status,403);
  const c=await client();
  try {assert.ok((await c.listTools()).tools.length>0)} finally {await c.close()}
});

test('an oversized phone request is refused before send with its identity and no reconciliation',async()=>{
  await rehello();
  const c=await client();const before=executions;
  try {
    // Fits the 131,072-byte MCP body limit but not the gateway-to-phone frame once wrapped with credentials.
    const r=await c.callTool({name:'test_echo',arguments:{value:'x'.repeat(131072-160)}});
    assert.equal(r.isError,true);
    const body=r.structuredContent;
    assert.equal(body.error,'REQUEST_TOO_LARGE_NOT_DISPATCHED');
    assert.equal(body.executionDispatched,false);assert.equal(body.safeToRetry,true);
    assert.equal(body.limitBytes,131072);assert.ok(body.envelopeBytes>131072);
    assert.equal(body.recovery,undefined,'requests_get would only return NOT_FOUND');
    assert.equal(receivedInvocations.has(body.requestId),false);assert.equal(executions,before);
  } finally {await c.close()}
});
test('a phone error without a stored record offers no lookup; a stored conflict keeps its recovery',async()=>{
  await rehello();
  const c=await client();const peer=socket;
  peer.removeAllListeners('message');
  peer.on('message',raw=>{const m=JSON.parse(raw);if(m.type!=='invoke') return;
    const stored=m.request.arguments.value==='conflict';
    peer.send(JSON.stringify({type:'error',id:m.id,requestId:m.id,code:stored?'IDEMPOTENCY_CONFLICT':'INVALID_REQUEST',recordStored:stored}))});
  try {
    const invalid=(await c.callTool({name:'test_echo',arguments:{value:'malformed'}})).structuredContent;
    assert.equal(invalid.error,'INVALID_REQUEST');assert.equal(invalid.phoneRecordStored,false);assert.equal(invalid.recovery,undefined);
    const conflict=(await c.callTool({name:'test_echo',arguments:{value:'conflict'}})).structuredContent;
    assert.equal(conflict.error,'IDEMPOTENCY_CONFLICT');assert.equal(conflict.recovery.tool,'requests_get');
    assert.equal(conflict.recovery.arguments.requestId,conflict.requestId);
  } finally {peer.removeAllListeners('message');respond(peer);await c.close()}
});
test('a keyed retry reaching a still-running original is a receipt with the original identity',async()=>{
  await rehello();
  const c=await client();const peer=socket;
  peer.removeAllListeners('message');
  peer.on('message',raw=>{const m=JSON.parse(raw);if(m.type==='invoke') peer.send(JSON.stringify({type:'result',id:m.id,record:{requestId:m.id,state:'EXECUTING'}}))});
  try {
    const r=await c.callTool({name:'test_write',arguments:{value:'long',_siconnectOperationKey:'still-running'}});
    assert.equal(r.isError,false,'in progress is not a failure');
    assert.equal(r.structuredContent.continuation.tool,'requests_get');
    assert.equal(r.structuredContent.continuation.arguments.requestId,r.structuredContent.requestId);
    assert.equal(r.structuredContent.continuation.doNotResubmitMutation,true);
    assert.equal(r.structuredContent.continuation.arguments.view,'STATE','a phone offering the compact view is polled with it');
    // An older phone's requests.get would reject the unknown argument, so its continuation omits it.
    await rehello({capabilities:legacyCapabilities()});
    const legacy=await client();
    try {
      const old=await legacy.callTool({name:'test_write',arguments:{value:'long',_siconnectOperationKey:'still-running-legacy'}});
      assert.deepEqual(old.structuredContent.continuation.arguments,{requestId:old.structuredContent.requestId});
    } finally {await legacy.close()}
  } finally {peer.removeAllListeners('message');respond(peer);await c.close();await rehello()}
});
async function timed(c,args){const started=Date.now();const r=await c.callTool({name:'test_write',arguments:args});return {r,elapsed:Date.now()-started}}
const lookup={tool:'requests_get',doNotResubmitMutation:true};
test('a reply withheld after the phone completed is reported as forwarded, never as running, and resolves to one action',{timeout:15000},async()=>{
  await rehello();
  const c=await client(false,otherAgent);const peer=socket;
  try {
    const before=writes;
    const {r,elapsed}=await timed(c,{value:'hold-after-commit',_siconnectOperationKey:'withheld-reply'});
    assert.ok(elapsed>=1400 && elapsed<6000,`receipt after the configured window, not the 130 s hard wait (${elapsed} ms)`);
    const receipt=r.structuredContent;
    assert.equal(r.isError,false,'an early receipt is not a failure');
    assert.equal(receipt.receipt,true);assert.equal(receipt.executionDispatched,true);
    assert.equal(receipt.observation,'FORWARDED_AWAITING_PHONE_RESULT');
    assert.equal(receipt.state,undefined,'the gateway never invents a phone execution state');
    assert.equal(receipt.phoneState,undefined);assert.equal(receipt.phoneProgressSupported,false);
    assert.match(receipt.detail,/may already have finished/);assert.doesNotMatch(receipt.detail,/still working|accepted/i);
    assert.deepEqual(receipt.continuation,{...lookup,arguments:{requestId:receipt.requestId,view:'STATE'}});
    assert.equal(writes,before+1,'the fixture phone already completed the action');
    // The documented continuation reads the completed original while its reply is still withheld.
    const read=await c.callTool({name:'requests_get',arguments:{requestId:receipt.requestId}});
    assert.equal(read.structuredContent.result.output.state,'SUCCEEDED');
    assert.notEqual(read.structuredContent.requestId,receipt.requestId,'the lookup has its own identity');
    const retry=await c.callTool({name:'test_write',arguments:{value:'hold-after-commit',_siconnectOperationKey:'withheld-reply'}});
    assert.equal(retry.structuredContent.error,'REQUEST_IN_FLIGHT','the gateway still tracks the forwarded original');
    // The late reply releases the slot; the next identical retry reaches the stored record without executing again.
    peer.send(JSON.stringify({type:'result',id:receipt.requestId,record:storedResults.get(receipt.requestId)}));
    await new Promise(r=>setTimeout(r,200));
    const after=await c.callTool({name:'test_write',arguments:{value:'hold-after-commit',_siconnectOperationKey:'withheld-reply'}});
    assert.equal(after.structuredContent.state,'SUCCEEDED');assert.equal(after.structuredContent.requestId,receipt.requestId);
    assert.equal(writes,before+1,'one write across receipt, lookup, retries and late reply; the lookup is its own read request');
    const timing=after._meta['siconnect/timing'];
    assert.equal(typeof timing.phoneRoundTripMs,'number');assert.ok(timing.bridgeMs>=timing.phoneRoundTripMs);assert.ok(timing.toolCallMs>=timing.bridgeMs);
    assert.equal(after.structuredContent.gatewayTiming,undefined,'timing never enters the stored record');
    assert.equal(r._meta['siconnect/timing'].phoneRoundTripMs,undefined,'no round trip is claimed for a receipt');
  } finally {await c.close()}
});
test('a phone that reports progress makes the receipt say what it recorded',{timeout:15000},async()=>{
  await rehello({progressFrames:true});
  assert.equal(progressAcknowledged,true,'the gateway acknowledged progress frames');
  const c=await client(false,otherAgent);const peer=socket;
  try {
    const {r}=await timed(c,{value:'progress-then-hold',_siconnectOperationKey:'admitted-running'});
    const receipt=r.structuredContent;
    assert.equal(receipt.observation,'PHONE_RECORDED');assert.equal(receipt.phoneState,'EXECUTING');
    assert.equal(receipt.phoneProgressSupported,true);assert.equal(typeof receipt.phoneStateObservedAtMs,'number');
    assert.match(receipt.detail,/durably recorded/);
    // A progress frame for an unknown or finished request is ignored, not adopted.
    peer.send(JSON.stringify({type:'progress',id:'not-in-flight',state:'EXECUTING'}));
    peer.send(JSON.stringify({type:'result',id:receipt.requestId,record:{requestId:receipt.requestId,state:'SUCCEEDED',result:{output:{value:'done'},backend:'TEST_ONLY'}}}));
    await new Promise(r=>setTimeout(r,200));
    assert.equal(socket.readyState,WebSocket.OPEN,'a stray progress frame does not drop the phone');
  } finally {await c.close();await rehello()}
});
test('socket replacement after a receipt keeps one action and the original identity',{timeout:15000},async()=>{
  await rehello();
  const c=await client(false,otherAgent);
  try {
    const before=writes;
    const {r}=await timed(c,{value:'hold-after-commit',_siconnectOperationKey:'replaced-socket'});
    const id=r.structuredContent.requestId;
    assert.equal(r.structuredContent.observation,'FORWARDED_AWAITING_PHONE_RESULT');
    await reconnectPeer();
    // The replaced socket's in-flight entry is released; the identical keyed retry reaches the phone's stored record.
    const retry=await c.callTool({name:'test_write',arguments:{value:'hold-after-commit',_siconnectOperationKey:'replaced-socket'}});
    assert.equal(retry.structuredContent.requestId,id);assert.equal(retry.structuredContent.state,'SUCCEEDED');
    assert.equal(writes,before+1,'the reconnect did not repeat the action');
  } finally {await c.close()}
});
test('an identical keyed retry learns its call is in flight even when the agent is at capacity',{timeout:20000},async()=>{
  await rehello();
  const c=await client(false,capacityAgent);const held=[];
  try {
    for(let i=0;i<8;i++) {
      const controller=new AbortController();
      held.push({controller,outcome:c.callTool({name:'test_write',arguments:{value:'hold-after-commit',_siconnectOperationKey:`held-${i}`}},{signal:controller.signal}).then(r=>({resolved:r}),e=>({rejected:e}))});
    }
    await new Promise(r=>setTimeout(r,300));
    const retry=await c.callTool({name:'test_write',arguments:{value:'hold-after-commit',_siconnectOperationKey:'held-3'}});
    assert.equal(retry.structuredContent.error,'REQUEST_IN_FLIGHT');assert.equal(retry.structuredContent.executionDispatched,true);
    const busy=await c.callTool({name:'test_echo',arguments:{value:'ninth'}});
    assert.equal(busy.structuredContent.error,'AGENT_BUSY');assert.equal(busy.structuredContent.safeToRetry,true);
    assert.ok(busy.structuredContent.requestId);
  } finally {held.forEach(h=>h.controller.abort());await Promise.all(held.map(h=>h.outcome));await c.close()}
});
test('one agent with abandoned in-flight calls cannot lock other agents out of the phone',{timeout:20000},async()=>{
  await rehello();
  const c=await client();
  const other=await client(false,otherAgent);
  try {
    for(let i=0;i<8;i++) {
      const controller=new AbortController();
      const outcome=c.callTool({name:'test_echo',arguments:{value:'hold-after-commit'}},{signal:controller.signal}).then(r=>({resolved:r}),e=>({rejected:e}));
      await new Promise(r=>setTimeout(r,60));controller.abort();
      assert.ok((await outcome).rejected,`call ${i} should still be waiting on the phone when aborted`);
    }
    const own=await c.callTool({name:'test_echo',arguments:{value:'ninth'}});
    assert.ok(['AGENT_BUSY','DEVICE_BUSY'].includes(own.structuredContent?.error) || own.structuredContent?.result?.output?.value==='ninth',
      'Either the abort released the slot or the cap is scoped to this agent');
    const result=await other.callTool({name:'test_echo',arguments:{value:'other agent'}});
    assert.equal(result.structuredContent.result.output.value,'other agent');
  } finally {await c.close();await other.close()}
});
test('the documented lookup works while held calls fill the agent and device caps, and never runs the original',{timeout:30000},async()=>{
  await reconnectPeer();
  const clients=[];const held=[];
  const hold=async(token,label)=>{const c=await client(false,token);clients.push(c);
    for(let i=0;i<8;i++) held.push(c.callTool({name:'test_write',arguments:{value:'hold-after-commit',_siconnectOperationKey:`${label}-${i}`}}));
    return c};
  try {
    const before=writes;
    const owner=await hold(capacityAgent,'cap-owner');
    await hold(loadAgentA,'cap-a');await hold(loadAgentB,'cap-b');await hold(agent,'cap-c');
    const receipts=(await Promise.all(held)).map(r=>r.structuredContent);
    assert.equal(receipts.filter(r=>r.observation==='FORWARDED_AWAITING_PHONE_RESULT').length,32,'32 forwarded calls are held at the device cap');
    assert.equal(writes,before+32);
    // Ordinary work is refused at both caps and nothing is forwarded.
    assert.equal((await owner.callTool({name:'test_echo',arguments:{value:'ninth'}})).structuredContent.error,'AGENT_BUSY');
    const idle=await client(false,idleAgent);clients.push(idle);
    const refused=(await idle.callTool({name:'test_echo',arguments:{value:'idle'}})).structuredContent;
    assert.equal(refused.error,'DEVICE_BUSY');assert.equal(refused.executionDispatched,false);assert.match(refused.detail,/own small allowance/);
    // The held agent follows its receipt's continuation exactly as given.
    const {tool,arguments:args}=receipts[0].continuation;
    assert.deepEqual(args,{requestId:receipts[0].requestId,view:'STATE'});
    const state=await owner.callTool({name:tool,arguments:args});
    assert.equal(state.isError,false);
    assert.equal(state.structuredContent.result.output.state,'SUCCEEDED');
    assert.equal(state.structuredContent.result.output.requestId,receipts[0].requestId,'the output names the inspected original');
    assert.notEqual(state.structuredContent.requestId,receipts[0].requestId,'the lookup has its own identity');
    // An unrelated idle agent's own lookup also proceeds; the phone, not the gateway, decides ownership.
    const idleLookup=(await idle.callTool({name:'requests_get',arguments:{requestId:'unknown-to-idle',view:'STATE'}})).structuredContent;
    assert.equal(idleLookup.error,undefined,'forwarded to the phone despite the full device cap');assert.equal(idleLookup.state,'SUCCEEDED');
    // The lane is bounded: two unanswered lookups fill this agent's share, a third is refused unforwarded.
    const pendingLookups=[0,1].map(()=>owner.callTool({name:'requests_get',arguments:{requestId:'hold-lookup',view:'STATE'}}));
    await new Promise(r=>setTimeout(r,300));
    const third=(await owner.callTool({name:'requests_get',arguments:{requestId:receipts[1].requestId,view:'STATE'}})).structuredContent;
    assert.equal(third.error,'AGENT_BUSY');assert.equal(third.observationLane,true);assert.equal(third.executionDispatched,false);
    assert.equal(writes,before+32,'no lookup resent, adopted or executed a held action');
    await Promise.all(pendingLookups);
  } finally {await reconnectPeer();await Promise.all(clients.map(c=>c.close()))}
});
