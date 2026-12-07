# Gateway deployment

The implemented `gateway/` is a Cloudflare Worker and SQLite-backed Durable Object. It uses official `@modelcontextprotocol/server` 2.3.1 `createMcpHandler`, not a hand-written protocol compatibility implementation.

Before the first deployment, create your own `OAUTH_KV` namespace (`npx wrangler kv namespace create OAUTH_KV`) and replace the `kv_namespaces` id and `PUBLIC_ORIGIN` in `gateway/wrangler.jsonc` with yours. The committed values belong to the project owner's deployment; deploying them unchanged would target someone else's namespace.

```sh
cd gateway
npm ci
npm run typecheck
npm test
npm run build
npx wrangler whoami
# Confirm the selected PERSONAL account before deployment.
npx wrangler secret bulk /absolute/private/gateway-secrets.json
npm run deploy
```

For an in-place upgrade, confirm the current account, Worker, deployment and namespace bindings. Run the gateway tests above, then deploy with `npx wrangler deploy --keep-vars`. Record the returned version ID. Check `/health`, the OAuth discovery endpoints and the HTTP 401 challenge from an unauthenticated request to `/mcp`. Confirm a new phone handshake separately.

### Build 36 compatibility

Roll out the matching Worker before updating phones to build 36. Existing phone builds continue using device-wide discovery and the recent revocation list. A build 36 phone with an older Worker retains those behaviors until its next compatible handshake. On a compatible connection, the phone sends permanent revocations in pages of 64. The Worker acknowledges each page after committing its IDs. A replacement socket replays from the beginning and writes only missing markers.

A tool listing checks scope through the agent’s existing credential. Overlapping reads for the same identity, credential and phone socket share one in-flight check. The next listing after it finishes checks again. On a compiled catalog cache hit the Worker sends the known schema revision to the Durable Object, which returns the revision and current discovery mode. A changed revision returns the full catalog. Remote execution still performs the phone’s ordinary authorization and approval checks.

### Current provider address

Dot and Grok Bot both use `https://siconnect-gateway.siconnect-gateway.workers.dev/mcp`. The account dashboard shows **Workers Free** as the current plan. The phone opens its own outbound WebSocket to the Worker. The Mac can be off, and native actions require neither USB nor debugging. Keeping the same public origin also preserves the resource URL saved by both OAuth clients. Cloudflare applies plan limits to this deployment. See [Workers limits](https://developers.cloudflare.com/workers/platform/limits/).

### Optional public hostname for the named tunnel

In **Networking → Tunnels**, open **SIConnect** in the account that owns the gateway. Check **Connection Status** and its published hostname. A tunnel ID is available before a connector joins. Verify that its ingress service reaches the existing SIConnect gateway and supports the phone WebSocket. The tunnel connector must be on an always-available host for this topology to work while the development machine is off. Record the tunnel and public hostname in the deployment inventory. A Worker deployment ID alone identifies only a code version. See [Cloudflare Tunnel routing](https://developers.cloudflare.com/tunnel/concepts/routing/).

Set `PUBLIC_ORIGIN` to the verified public HTTPS origin. From `gateway/`, run `npm run check-origin -- https://YOUR-PUBLISHED-HOSTNAME`. This checks health, the unauthenticated MCP challenge, issuer, authorization, token and registration URLs against that hostname without credentials. Use the same origin for phone enrollment and both provider MCP addresses. Finish with an acknowledged phone session and a separate native read from each provider. Name the provider-side connector **SIConnect** and the phone identities **Dot** and **Grok Bot** so Activity and revocation identify the caller.

Build 30 retries registration with the same device credential after a lost response. A conflicting credential receives HTTP 409 and cannot replace the saved credential. The phone commits the gateway address, encrypted pending enrollment token and enrollment state together. On reconnect it checks the exact invitation digest against the gateway's saved or consumed receipt. Replacing a socket with the same serialized capability catalog preserves its revision, which lets a warm Worker reuse its compiled tool schemas.

Secrets: `DEVICE_ENROLL_TOKEN` for owner enrollment and `AGENTS_JSON` containing token hashes, authenticated agent IDs, target device IDs, expiration/revocation fields. See source types for exact structure. Never put values in Git, chat or shell history. Wrangler account identity must be checked before mutation; the development deployment used the owner's personal/free account.

The phone stores its device credential encrypted with Android Keystore and initiates an outbound authenticated WebSocket. Registration is `/register/<deviceId>`, device socket `/device/<deviceId>`, agent MCP endpoint `/mcp`, health `/health`. Health is not proof of phone connectivity. Device hello advertises actual registered capabilities. Offline requests fail explicitly; this implementation does not promise an offline durable execution queue. Concurrency and rate limits are enforced by the Durable Object: at most 8 in-flight calls per agent (`AGENT_BUSY`) and 32 per device (`DEVICE_BUSY`), so one agent's abandoned calls cannot starve others. A phone catalog entry with an unsupported schema or a colliding tool name is skipped (and logged) instead of failing the whole MCP endpoint. The Worker enables `enable_request_signal` so client disconnects can propagate; local `wrangler dev` did not demonstrate abort propagation to the Durable Object, which is why the per-agent cap exists.

For real-phone checks, supply a PRIVATE file with `url` and `agentToken`, then run:

```sh
npm run device-test -- /absolute/private/gateway-config.json
```

The harness uses the official MCP v2 client and writes evidence alongside that private file. `npm test` uses a test-only device peer and must never be reported as phone evidence.

For new provider connections, use one identity per client and verify a native battery read against the phone. See [phone setup](phone-setup.md#connect-dot-or-grok-bot).

OAuth is implemented with pinned `@cloudflare/workers-oauth-provider` 1.2.3 in this same Worker. Create an `OAUTH_KV` namespace, bind it in Wrangler, and set `PUBLIC_ORIGIN` to the deployment's canonical HTTPS origin. CIMD requires `global_fetch_strictly_public`. The protected resource is `/mcp`; discovery is `/.well-known/oauth-protected-resource/mcp` and `/.well-known/oauth-authorization-server`. Authorization `/authorize`, token `/token`, and dynamic registration `/oauth/register` are library-managed. Do not replace the phone endpoint or choose unauthenticated mode.

For Dots/ChatGPT: Plugins → Add → Add custom MCP server, choose the existing HTTPS `/mcp` address and OAuth. In the phone app, Agents → Pair agent creates a separately revocable agent and a one-use invitation. Renewing a code for the same stored pairing preserves that agent and its owner-selected permissions. Enter that code only on your gateway's consent page. The displayed deadline is the actual invitation expiry; codes are valid for at most ten minutes. Each invitation is encrypted on the phone using a key derived from the code; the Durable Object stores only its hash and sealed payload. Consuming it is atomic, with a replay tombstone. The phone stores its pending invitation using Android Keystore encryption.

Browser consent is separately bound to its initiating browser for ten minutes. If it expires, return to the existing plugin and choose Continue connecting; do not create duplicate plugins or disable CSRF protection. A fresh pairing code may also be needed. Official SDK integration exercises S256 PKCE, consent binding, token refresh and actual MCP invocation against a test-only device peer. Actual hosted Dots/ChatGPT authorization subsequently completed; native status and privileged identity calls matched the phone database. Initial expired browser/code attempts were resolved with fresh consent, without changing security checks.

Access tokens last one hour. The Worker gives a new refresh grant thirty days, and each successful OAuth refresh moves its expiry to thirty days from that refresh. The next successful refresh also renews an existing unexpired grant. Expired and revoked grants require owner action. Local owner grants remain durable independently of these token lifetimes. Revoking the paired agent on the phone immediately prevents further device execution, including with otherwise valid OAuth tokens; once the phone's next hello reaches the gateway, the gateway also refuses that agent's catalog and connection probe (`AGENT_REVOKED`). The gateway decrypts the forwarding credential when serving authorized calls: it remains a trusted intermediary, not an end-to-end signature boundary.

The phone reports ONLINE after an acknowledged protocol-2 hello. Build 34 also advertises support for an on-demand status frame. The authenticated MCP tool returns `RESPONDED` only after a reply with the matching ID on the same phone session. A silent socket times out after four seconds. Concurrent checks share the active probe. Pairing waits for a saved-invitation acknowledgement and shows progress/errors; a transport socket alone is insufficient proof of readiness. An authenticated private-bearer `GET /connection` returns actual socket/catalog status without exposing credentials. Deployment does not require Docker or a Mac-side server. After phone reboot, native functionality can recover; the bundled privileged service still needs authorized bootstrap.

Do not confuse online transport with tool authorization. In this checkpoint the phone was online while Dots app inspection was denied by its local grant. Resolve that on the phone using the exact blocked request's permission link, then request a fresh invocation. Multiple connections may have the same display name and independent grants.

The deployed request-expiration default was raised to fifteen minutes so the device's ten-minute approval window is not prematurely capped by the previous two-minute envelope. This does not make a synchronous tool call wait fifteen minutes: in-flight routing remains bounded to 130 seconds and an approval-required call returns its pending record. The change was deployed after rechecking the previously verified personal account; actual client retries still require the phone grant to permit their capability.

Pass 3 deployed the same Worker endpoint to version `3103541b-0f0f-4acb-8e1c-c86989f19efe` after checking the existing personal account and successful SDK/Worker tests. OAuth/KV/device identities and credentials were retained. Socket attachments now carry generation/readiness; older attached sessions reconnect through authentication/hello during rollout. Original request lookup is required after an uncertain disconnect result. The previous deployment identity is retained privately for deliberate rollback; do not create a replacement endpoint.


Pass 4 deployment: version `5cf1038d-015a-42bf-bb54-ca74e2d8ecdd`, same Worker endpoint and durable bindings, after rechecking the expected personal account. No secret upload, OAuth resource change, credential rotation or replacement endpoint was required. Previous version `3103541b-0f0f-4acb-8e1c-c86989f19efe` remains the rollback reference. This deployment adds bounded UTF-8 envelopes, explicit HTTP-disconnect unknown-outcome handling and same-agent recent/output retrieval; the phone remains the authoritative result store. Post-deployment phone smoke results are recorded in device testing rather than inferred from upload success.

Pass 23 deployment: version `ac8d435b-fbec-4f6a-b510-e4605e229f52` on November 11, 2026, to the same Worker endpoint and durable bindings. The personal account was checked first, and no secrets, OAuth resource or credentials changed. Rollback reference: `d458ed77-2118-4a13-9977-d55c7de606de`. After the Durable Object restart the phone reconnected without intervention. Health, unauthenticated `/mcp` (401) and protected-resource metadata were checked.

## Retry identity and original-result recovery

The October 26 gateway source adds optional `_siconnectOperationKey` to advertised tool arguments. It is now deployed to the existing endpoint/bindings in the previously verified account, with actual same-principal phone read/write acceptance. Refresh client tool discovery; see [pass 14](history/engineering-pass-14.md). Use this field only when the discovered schema advertises it. Existing OAuth/bearer enrollment and calls without a key remain compatible.

For one intended mutation, generate and retain a unique operation key before its first call. For example:

```json
{
  "name": "files_write",
  "arguments": {
    "path": "disposable-test.txt",
    "content": "fixture",
    "_siconnectOperationKey": "example-action-001"
  }
}
```

The example illustrates transport identity; the selected tool's live schema and the agent's current grants still apply. The key is a string of 1–100 characters and is stripped before native capability validation. It is scoped to the authenticated device and agent; reuse with the same capability/arguments returns the original device record, including after a lost response. Reusing it with changed arguments or capability produces `IDEMPOTENCY_CONFLICT`. Deliberately new work needs a new key. Never mint a new key just to recover a missing mutation result.

Retain the returned request ID. Prefer `requests_get` for approval continuation, in-flight work and uncertain results; `REQUEST_IN_FLIGHT` provides that same lookup identity. An identical keyed transport retry can recover the original record but cannot extend its original execution deadline or cause the original unknown/terminal record to execute again. An unknown outcome still needs actual verification. Calls without a key create a fresh operation on every invocation and must not be blindly retried.

The guarantee depends on the phone retaining its request/idempotency identity; it is not permanent exactly-once delivery across data clearing, re-enrollment or future identity-retention expiry. The new field's same-operation, conflict, concurrent and lost-response paths pass local official SDK v1/v2 tests against a test-only peer. The later live SDK run verified identical-key device reads, one actual shell-file write across repeated calls, conflict rejection and exact-file cleanup. A Grok keyed read also had one actual execution. Durable Object restart and the full loss/recovery matrix remain unverified.

## Failure boundaries and live acceptance

Every `/invoke` failure names the attempt’s `requestId` and whether it reached the phone. This applies from Worker version `7b8f5943-0adb-4451-9ac4-59e5740c9600`, deployed December 6.

| Reply | Meaning |
| --- | --- |
| `executionDispatched: false`, `safeToRetry: true` | The attempt was never forwarded. Nothing could have executed. Codes: `DEVICE_OFFLINE` (503), `AGENT_BUSY`/`DEVICE_BUSY`/`RATE_LIMITED` (429, `retryAfterMs` when known), `EXPIRED` (408), `REQUEST_TOO_LARGE_NOT_DISPATCHED` (413, with `limitBytes` and `envelopeBytes`; the envelope limit is 128 KiB), `DEVICE_SEND_FAILED_NOT_DISPATCHED` and `CLIENT_DISCONNECTED_NOT_DISPATCHED` (503). |
| `AGENT_REVOKED` (403) | Not forwarded. Stop; the owner revoked this agent. |
| `REQUEST_IN_FLIGHT` (409), `executionDispatched: true` | The same request ID is already running. Read it with `requests_get`. |
| `executionDispatched: true`, `outcome: UNKNOWN` (504) | Forwarded, and the reply was lost (`GATEWAY_TIMEOUT_UNKNOWN_OUTCOME`, `CLIENT_DISCONNECTED_UNKNOWN_OUTCOME`). Recover with the included `requests_get`; never resubmit a mutation. |
| Phone error with `phoneRecordStored: false` | The phone rejected the call before storing a record, so no recovery lookup is offered. |

Only attempts that were actually forwarded count toward the per-agent rate limit.

A forwarded call with no phone reply after `RECEIPT_AFTER_MS` (default 25,000 ms) returns HTTP 202 to the Worker. The agent gets a non-error receipt with `receipt: true`, `executionDispatched: true`, `forwardedAtMs`, `waitedMs` and a `requests_get` continuation. The receipt has no `state`; `observation` says what is known:

| `observation` | What it establishes |
| --- | --- |
| `FORWARDED_AWAITING_PHONE_RESULT` | The gateway sent the call. It may not have arrived, may be running, or may already have finished. A lookup that finds nothing yet is not evidence that it never ran. |
| `PHONE_RECORDED` | The phone reported durably recording it. `phoneState` and `phoneStateObservedAtMs` give the last state it reported. |

`phoneProgressSupported` says whether this phone sends progress frames. Phones advertise `progressFrames` in `hello`, and the gateway echoes it in `hello_ack`. Each side sends or accepts frames only when both agree, so rolling upgrades in either order are safe. Progress frames for unknown or finished requests are ignored.

The Durable Object keeps tracking the call until the phone replies or the 130-second hard deadline passes. Identical retries see `REQUEST_IN_FLIGHT` in the meantime, and the SDK client's default 60-second timeout never runs out first. A 504 after dispatch includes `lastPhoneState` when one was observed.

Each tool result's `_meta["siconnect/timing"]` has three fields. `bridgeMs` is the Durable Object's time from `/invoke` to its reply. `phoneRoundTripMs` appears only when a phone reply was observed. `toolCallMs` runs from the start of the MCP tool callback. None is client-observed latency. Timing stays outside the stored record, so an identical retry still returns an identical record.

Own-request lookups (`requests.get`, `requests.recent`, `requests.output`) have a separate lane: 2 in flight per agent and 4 per device. They are not counted against the 8-per-agent and 32-per-device limits, so the documented continuation works while ordinary calls fill them. A full lane returns `AGENT_BUSY` or `DEVICE_BUSY` with `observationLane: true`. Lookups still count toward the rate limit, and the phone still authenticates each one and checks ownership. When the phone's `requests.get` offers `view`, continuations add `view: "STATE"`, a compact projection that omits the result.

`DEVICE_OFFLINE` also includes `failureLayer: TRANSPORT` and `backendAvailability: UNKNOWN`. It does not establish a stopped privileged daemon. Preserve prior operation identity and use the existing connection; do not re-pair agents or add a companion based on this error.

The gateway intentionally strips `_siconnectOperationKey` before native capability validation. Stored native arguments can remain `{}` while the gateway/device request identity and idempotency key correctly deduplicate. `device_capabilities` is not the MCP tool-schema endpoint. Use fresh `tools/list` and original device request evidence when a client describes stale schemas or incorrectly calls expected stripping a failure.

Run the optional real-phone harness with a private config outside the repository:

```sh
node test/retry-device-client.mjs /absolute/private/gateway-config.json
# Explicitly authorized disposable shell-file acceptance only:
node test/retry-device-client.mjs /absolute/private/gateway-config.json --allow-disposable-write
```

The config has the same private `url`/`agentToken` shape as the existing device client. Metadata reports stay beside it. The write option uses one unique temporary shell file, checks the original identity/result and file size, then verifies deletion. It requires the existing agent's permission; it never broadens access. On interrupted work, retain the reported mutation identity/fixture path and reconcile its original outcome before cleanup or further mutation.
