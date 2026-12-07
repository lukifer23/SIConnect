# Status

Updated December 6, 2026. This is the single current status page. Dated reports in [history](history/) keep their original versions, measurements and limits; they are not re-verification of the current source.

## Current build

| Item | Value |
| --- | --- |
| Android source build | **0.6.0-dev.31 / versionCode 39**, installed in place on the Fold on December 6 (package `dev.siconnect.app`, debug signer SHA-256 `86779d24…5f9346` matched, serial checked). |
| Main SQLite schema | **17** (adds a per-agent reminder history index and a request `outcome` projection); Termux journal **1**; Clock journal **1** |
| Phone capabilities | **113** registered descriptors (host contract test and installed registry on build 37) |
| Gateway | Deployed: Worker version `7b8f5943-0adb-4451-9ac4-59e5740c9600` (December 6, owner-approved, `wrangler deploy --keep-vars`). Previous version `fe3d1b13-dc85-4df9-937f-76e7893e6ff4`. **The receipt and observation-lane changes below are in source and tested locally, not deployed.** Deployment waits for the owner. Build 39 works with both: it advertises progress frames and the STATE view, and an older Worker ignores both. |

Build 39 and the current gateway source add:

- **Receipts say only what was observed.** After `RECEIPT_AFTER_MS` (25 s) a forwarded call returns a non-error receipt with `observation`:
  - `FORWARDED_AWAITING_PHONE_RESULT`: the gateway sent it and has no reply. It may not have arrived, may be running, or may have finished.
  - `PHONE_RECORDED`: the phone reported durably recording it. `phoneState` is the last state it reported (`RECEIVED`, `VALIDATED`, `APPROVED`, `EXECUTING` or `VERIFYING`).

  Receipts no longer carry a `state` field. A lookup that does not find the request yet is not evidence that it never ran. Progress frames are negotiated in `hello`/`hello_ack`, so an older phone or Worker keeps working unchanged.
- **Timing that means what it says.** `_meta["siconnect/timing"]` reports:
  - `bridgeMs`: the Durable Object's time from `/invoke` to its reply.
  - `phoneRoundTripMs`: only when a phone reply was actually observed.
  - `toolCallMs`: from the start of the MCP tool callback.

  None of these is the client's own latency. Timing stays outside the stored record.
- **Following held work at capacity.** Own-request lookups (`requests_get`, `requests_recent`, `requests_output`) have their own small lane: 2 per agent and 4 per device. They work while ordinary calls fill the 8-per-agent and 32-per-device caps. Each lookup is still authenticated, ownership-checked by the phone and rate-limited. It is its own request and never resends, adopts or runs the request it inspects.
- **A compact state view.** `requests_get` takes `view: "STATE"` and returns the original's state, terminal flag, outcome, approval deadline, error, verification and record size, without the result. Gateway continuations use it when the phone's catalog offers it. `view: "FULL"` (the default) and `requests_output` chunks are unchanged.
- **The approval cap holds under concurrency.** The count of waiting approvals and the winning transition commit in one transaction. The owner is notified only for a committed waiting request. The refusal now offers `requests_cancel` only when the agent may run it without approval; a default paired agent may not, because cancelling is low-impact.
- **Optional recovery cannot fail startup.** The listeners that let saved backend recovery react to the owner (Binder status, the Wireless debugging setting, Wi-Fi changes) each register once. If Android refuses one, the refusal is recorded and retried rather than thrown, and `system_recovery_status` reports it as `RECOVERY_OBSERVER_UNAVAILABLE`. Before, a refusal could fail startup readiness, and every remote call with it.
- **Codex launch phases come from evidence.** A pending child no longer claims a running process. Phases are `CHILD_CREATED`, `ADMITTED_NOT_DISPATCHED` and `DISPATCHED_NO_CALLBACK` (the Termux journal shows a dispatch with no callback), plus the existing `NOT_LAUNCHED`, `AWAITING_OWNER_APPROVAL`, `PROCESS_EXITED`, `PROCESS_FAILED` and `OUTCOME_UNKNOWN`. A child cancelled or expired after dispatch is reported as dispatched, not as not launched. Results add `dispatchAttempted`, `callbackReceived`, `processStartObserved: false` and `childDeadlineAtMs`. Activity shows stored `RUNNING` outcomes from earlier builds as "Launch receipt · no result seen".

Build 38 and the deployed Worker add:

- **Long work no longer looks like a failure.** The MCP SDK client gives up after 60 s by default, but the gateway used to wait up to 130 s. A tool call with no reply after 25 s now returns a non-error receipt with the request ID and a `requests_get` continuation. The deployed Worker labels it `state: RUNNING`, which overstates what it observed; build 39's gateway source replaces that label (above). Identical retries still see `REQUEST_IN_FLIGHT`.
- **Timing per call.** Each tool result carries `_meta["siconnect/timing"]` with the gateway-to-phone round trip and total Worker time. The phone already logs its own dispatch, invocation and serialization times per request.
- **A cap on waiting approvals.** One agent can hold at most 20 waiting approvals. Further requests needing approval are refused with `APPROVAL_QUEUE_FULL` before any prompt.
- **Agent readiness.** `system_recovery_status` now also reports the calling agent's own grant, expiry, shared-screen permission, automatic level, waiting approvals and the phone lock state. It names `WIRELESS_DEBUGGING_OFF` when that is why the backend is down.
- **Backend recovery after reboot.** A one-per-boot notice opens Developer options. SIConnect reconnects with the saved pairing as soon as Wireless debugging is back on. It still never changes secure settings itself.

Build 37 is a daily-driver reliability pass:

- **Startup.** The gateway connects once the database, identities, screen ownership, backend and in-flight executions are ready. Workflow defaults, audit history, saved automations and reminders restore afterwards, once per process. Each stage logs its duration. Boot and package-update broadcasts no longer repeat restoration.
- **Engine.** Provider availability probes and policy checks run outside the engine’s global lock. A slow document provider no longer delays other agents’ calls or the owner’s cancellations.
- **Reminders.** Restoration and `reminders.list` read only the requesting agent’s rows in SQLite. They no longer decode every agent’s history. `reminders_list` accepts `view: UPCOMING` or `HISTORY` with `limit` and an opaque `cursor`. Without `view` it returns the original array.
- **Countdowns.** The open countdown updates as it fires or settles. Cancelling reports the stored state and says “cancelled” only when the countdown was cancelled.
- **`codex.execute` launch outcomes.** The result reports an explicit `outcome`:
  - `NOT_LAUNCHED`: a denied or rejected child is a failure with nothing run.
  - `AWAITING_OWNER_APPROVAL`
  - `RUNNING` (replaced in build 39 by phases based on dispatch and callback evidence)
  - `PROCESS_FAILED`
  - `PROCESS_EXITED`: task effects are unverified.
  - `OUTCOME_UNKNOWN`

  It also reports `codexReportedTurn` from Codex’s own JSONL and a `continuation` call. Activity shows the outcome and any late Termux result.
- **Weather.** `latitude` and `longitude` must be supplied together. A lone coordinate is no longer mixed with half of the saved location.
- **Background classification.** The Tool Catalog’s Background filter now includes tools that run natively in the background for some inputs, such as `clock.timer_start` with only a duration. Workflow previews ask each step’s capability for fixed inputs. Steps whose inputs are known only at run time show as conditional. Discovery, the catalog and previews share one rule.
- **Owner review.** Home and Agents load each agent’s five oldest waiting approvals and exact counts. Before, they decoded every waiting approval on each refresh. The selected review still loads its full record.
- **Gateway failure semantics (deployed December 6).** Every `/invoke` failure carries the attempt’s `requestId`. Failures before forwarding report `executionDispatched: false` and `safeToRetry: true`. These are offline, busy, rate-limited, expired, oversized (`REQUEST_TOO_LARGE_NOT_DISPATCHED`, 413) and send failures. Failures after forwarding report `executionDispatched: true`, `outcome: UNKNOWN` and a `requests_get` recovery. A phone error that stored no record says `phoneRecordStored: false` and offers no recovery.

Build 36 and the matching Worker source negotiate per-agent discovery and acknowledged revocation pages. The phone checks the requesting agent’s existing credential and current scope when the client lists tools. The Worker retains just the connection diagnostic if it cannot confirm scope. The phone independently checks each invocation. Pairing acknowledgements belong to the socket that published the invitation. The deployment ID above identifies the previous live Worker. Build 36 has host verification only.

Build 35 sends the capability catalog once per socket and again when its contents change. An unchanged refresh skips JSON encoding. The phone reads revoked remote IDs from a bounded index. A new socket always publishes its initial catalog.

Build 34 answers an explicit `siconnect_connection` check over the existing phone socket. `RESPONDED` means the gateway received the matching reply. The gateway shares concurrent probes and waits up to four seconds. A timeout leaves the existing connection available for a retry. The check adds no periodic phone messages.

Build 33 shows each saved agent’s latest request on Home and in Agents. Its Activity tab reads up to 20 requests for that identity, including compacted outcomes. Home reads four global activity rows. Incoming updates can refresh the visible dashboard during sustained activity. Opening a saved OAuth invitation after leaving the app or recreating the activity requires owner authentication. The dialog hides expired codes.

Build 32 adds a native background countdown with a visible chronometer and a dedicated Android alarm notification channel. The existing `clock.timer_start` tool starts it when given a duration and no external package. Existing reminders grants also cover `reminders.start_countdown`. The separate external Clock tool waits for owner review if SIConnect is in the background. It replaces the Clock timer shell command with Android’s native SET_TIMER intent. New pairings include start, status and cancel. Existing owners can search for **timer** in the agent’s permissions. An unobserved start records an uncertain outcome and retains its original timer identity.

Build 31 adds combined backend, display use and availability filters in the phone’s tool catalog. Native calendar listing reads calendar metadata in one provider query. Attendee and reminder reads report overflow only when another row exists. See the [phone guide](phone-setup.md#start-with-native-features).

Build 30 fixes interrupted enrollment and reconciles pairing receipts missed while the phone was offline. Identical reconnects retain the gateway catalog revision. Fresh OAuth agents start with native scopes and read-only automatic approval. Existing agents keep their owner-selected permissions. See [connection recovery](troubleshooting.md#a-connection-stopped-working-after-restart).

Build 29 puts individual and bulk revocation in **Agents**. Resetting all agents revokes their phone grants in one SQLite transaction, clears stored bot credentials and the pending invitation, and retains local automations, audit records and device enrollment. The Worker checks revocation during pairing and OAuth token exchange and retains previously reported revocations when the phone's recent list changes.

The phone records gateway confirmation for each invitation. A delayed receipt identifies the exact code. An interrupted enrollment that returns “already registered” is finalized after the saved device credential and gateway handshake succeed. Home distinguishes retry, authentication failure, and a connected gateway with zero authorized agents.

The gateway issues one-hour OAuth access tokens. Each successful refresh now renews a 30-day idle window, including for an existing unexpired grant. A saved phone identity can outlive a provider login. After revoking the four original identities, the owner paired Dot and Grok Bot separately over OAuth on Workers Free. Native phone tools use the app’s Android permissions. The bundled shell backend still needs per-boot authorization.

The named Cloudflare Tunnel **SIConnect** showed **Healthy** with **No routes**. Its Mac connector starts at boot. Both providers use the existing Worker directly on the verified Free plan. This deployment has no public tunnel hostname.

## Verification

| Suite | Result |
| --- | --- |
| Core (JVM) | 96 pass |
| Android JVM unit | 164 pass |
| Embedded ADB | 2 pass |
| Python tools | 13 pass |
| Gateway (local SDK v1/v2 protocol, test-only device peer) | 36 pass with the exported Android catalog |
| Lint | 0 errors, 97 warnings; release debug isolation passes |
| Physical, code 39 | Installed in place (package, version 38→39, signer and serial checked). `RequestLookupDeviceTest` and `ApprovalQueueDeviceTest` pass on the phone's SQLite in disposable databases. On a 161 KB stored result, 20 `STATE` polls stored 30 KB and grew the file by 53 KB; 20 `FULL` polls stored 3.25 MB (+3.29 MB). A `STATE` reply is about 440 characters. With 19 waiting and 8 simultaneous requests, exactly one more waited and seven were refused, with no prompt and no execution. `CodexPolicyDeviceTest` passes. `CodexLaunchDeviceTest` ran one bounded do-nothing Codex prompt in a disposable Termux workspace, twice:
  - **Plain Node route:** the parent correctly reported `DISPATCHED_NO_CALLBACK`. Termux's late callback came 7 min 15 s later, with exit 1 and "error sending request" (network setup inside Termux). The same execution ID then settled as `PROCESS_FAILED`, with no second run.
  - **Owner's compatibility launcher:** `PROCESS_EXITED` in 4.2 s, exit 0, Codex reported `TURN_COMPLETED`. The workspace was removed. |
| Physical, code 39, owner UI closed | `BackgroundAvailabilityDeviceTest` ran in a process Android started with no SIConnect activity, and with Wireless debugging off (backend `DEBUGGING_DISABLED`). The gateway acknowledged the phone 544 ms after start. A disposable read-only identity's `device.battery` read succeeded natively in 7 ms. All three recovery listeners registered once, with no refusals. `RecoveryCenterDeviceTest` and `CountdownDeviceTest` (the countdown reaches its durable outcome): 7 pass. This is local evidence, not a hosted-provider pass. |
| Gateway source, December 6 | 39 local protocol tests pass, including the real exported catalog (the catalog test executed). They cover: a withheld reply after completion reported as forwarded and resolving to one write; progress frames making a receipt `PHONE_RECORDED`; socket replacement keeping one action; and four agents filling the device cap while the held agent and an idle agent still look up state, with the lane bounded and nothing re-run. |
| Core and app JVM, code 39 | Core 99 tests, app 166 tests. They include a concurrency regression that fails when the cap check moves outside the transaction. |
| Physical, code 38 | Installed in place (signer matched). The recovery notice was posted once with Wireless debugging off, and it stayed single across an instrumentation restart. `RecoveryCenterDeviceTest` (including the new agent-readiness case) and `CountdownDeviceTest` (now approving through the owner path): 7 pass. |
| Gateway, December 6 | 36 local protocol tests pass, including a `RUNNING` receipt after the configured window, a retry seeing the call still in flight, the late phone reply releasing the slot, and timing kept out of the stored record. The shipped catalog of 113 descriptors is 201,590 bytes. |
| Physical, code 37 | Installed in place on the Fold (signer SHA-256 matched before install; data preserved). Process start to gateway acknowledgement: 1036, 993 and 853 ms, against 2080, 1857 and 1567 ms for build 35 on the same boot. Startup admission was ready about 230 ms after process start. Instrumentation on disposable databases and disposable agents: reminder paging and query plans over 4,000 retained rows; the schema 16→17 upgrade; bounded waiting approvals; the Codex child-policy cases; legacy upgrades; proposals; retention; discovery; and per-input catalog classification. The Accessibility service stayed bound. |
| Host, code 36 | The Worker accepted all 113 Android descriptors, accepted the 128-entry boundary and rejected 129. Two independent credentials received different tool lists and observed a changed grant. An unavailable scope retained the connection diagnostic. Closing one socket left the replacement pairing receipt intact. A host SQLite migration replayed 603 identities in ten pages after reopening the database. |
| Physical, code 35 | The Fold acknowledged the existing Worker connection after the final in-place wireless install at 00:56:47 UTC on November 21. Both provider identities remained active and five remote identities remained revoked. Eleven device tests passed, covering revocations, credential preservation and legacy migrations. Build 35 provider-side calls are unverified. See the [matched restart measurements](performance.md). |
| Hosted status, code 34 | Grok Bot called `siconnect_connection` through its existing OAuth session. The Worker reported `UNSUPPORTED` on build 33. After an in-place update over wireless debugging, the background bridge restarted and Grok reported `RESPONDED`, `phoneSessionAcknowledged: true` and `executionDispatched: false`. SIConnect’s owner UI was not opened for the test. |
| OAuth renewal, November 20 | With the phone peer offline, the SDK rotated the token and the local Worker stored a new 30-day expiry. A subsequent owner revocation blocked refresh. Hosted health, MCP challenge and OAuth discovery agreed on the existing Worker origin after deployment. |
| Hosted reboot, code 33 | After a full Fold reboot and first unlock, the phone logged a fresh gateway acknowledgement at 23:49:16 UTC without opening SIConnect. Dot and Grok Bot each called `device_battery` through their existing OAuth sessions. At 23:49:32 and 23:50:16 UTC respectively, their new request IDs matched successful phone records under their separate identities. Both reported 99%. USB supported the reboot and diagnostics. The providers used the deployed HTTPS Worker. |
| Physical, code 33 | 14 targeted instrumentation tests passed on the Fold. A schema-13 fixture retained both credential records, a revoked grant and per-agent results across upgrade and reopen. The latest lookup used both per-agent indexes and returned a quiet agent’s compacted result behind 2,000 newer requests. Backgrounding and activity recreation invalidated outstanding pairing disclosure callbacks. After the in-place install, Home showed the gateway connected and both Dot and Grok Bot with active access. |
| Hosted timer, code 32 | Grok Bot used its existing OAuth connector and `clock_timer_start` with a duration of 480 seconds. The phone recorded success under Grok’s identity and displayed the matching live SIConnect countdown while SIConnect was in the background. A separate short countdown test verified the expiry alert. |
| Physical, code 32 | The Fold ran a real disposable Samsung Clock start, observation and cancellation test with the native intent path. Duplicate request IDs dispatched once, other agents could not cancel the timer, preexisting Clock work blocked a second start and the test observed removal of its own timer notification. |
| Physical, code 31 | Installed in place on the Fold. The catalog showed 78 of 112 tools ready, including 72 native background tools. The private-display filter showed eight tools and zero ready with the current backend state. Combined filters, the empty state and clearing filters were verified on the cover screen. A synthetic Android provider test verified one calendar-list query per call and accurate overflow for calendars, attendees and reminders at 0, 1, 99, 100 and 101 rows. |
| Physical, code 30 | Both Android Keystore enrollment tests passed on the Fold, including migration, process recreation and stale completion. After an in-place update the phone acknowledged the hosted gateway without opening the app. After killing the background process, a new process and acknowledgement were observed within 6.7 seconds. All four prior remote identities remained revoked. |
| Physical, provider reboot test | Dot and Grok Bot each called `device_battery` before a full Fold reboot and again after the first Android unlock. The phone recorded a new gateway acknowledgement at 22:21:37 UTC before opening SIConnect. Grok Bot succeeded at 22:22:12 and Dot at 22:22:45. Both clients displayed new request IDs matching successful on-device records for their separate OAuth identities. The existing sessions and grants worked without a new sign-in. USB was attached for the reboot and read-only diagnostics. The provider calls used the public HTTPS Worker. |
| Physical, code 29 | Single and bulk revoke confirmed on the Fold cover screen. Four of four remote grants revoked. Verified zero encrypted bot keys, zero pending invitations, and removal of both legacy development bearer files. An old phone bearer returned HTTP 401 on the hosted MCP endpoint. The phone recorded a fresh gateway acknowledgement after an in-place update and again after background process death. The foreground service returned in 1.2 seconds in the process-death check. Both checks ran before reopening the activity. |
| Physical, code 28 | Exact automation in forced deep Doze (screen off, unplugged): started 10 ms after its slot and succeeded (`ExactDozeAcceptanceDeviceTest`); `RuntimeDeviceTest` 13, `NotificationActionDeviceTest` 1, `FullAccessPendingContinuationDeviceTest` 1, `TermuxJournalDeviceTest` 4, `SchedulerDeviceTest` 3, `ProposalDeviceTest` 4, `AgentRenameDeviceTest` 3, `ManualAutomationDeviceTest` 2, `CalendarDeviceTest` 2, `DocumentDeviceTest` 2, `ClockJournalDeviceTest` 1, `ControlCenterDeviceTest` 1 |

The gateway test suite uses a local test peer and is never phone evidence. CI exports the host-built Android handshake to the Worker suite and checks that every registered descriptor survives tool compilation. CI also runs lint, release debug isolation, Python checks and a secret scan; it does not run instrumentation.

## Open acceptance work

Run these on the physical phone with the existing signer. Do not reset data, broaden grants or repeat personal sends to make a check pass.

- **Hosted gateway behavior with a real client.** Use a real client credential to check, against the deployed Worker:
  - revocation (`AGENT_REVOKED`);
  - the per-agent cap;
  - a mistyped pairing code that keeps the consent page usable.

  Unauthenticated health, MCP 401 and OAuth metadata were checked after the deploy.
- **Owner screens.** Check these by hand across folded/unfolded, rotation, split window, large font and light/dark:
  - the dialog error placement and approval labels;
  - Action Inbox stability;
  - automation delete;
  - the custom-workflow grant;
  - genuine biometric cancellation.
- **Native journeys.** Test Calendar writes against a dedicated writable test calendar only. Reuse the selected disposable SAF root. Verify one configured weather/reminder journey and Maps departure/arrival end to end.
- **Build 37 device tests that need owner setup:**
  - `RuntimeDeviceTest`’s three shell cases need the bundled backend authorized for this boot.
  - `ClockNativeDeviceTest` needs the owner’s coordination for a real Clock timer.
  - `HealthAlertDeviceTest`’s battery case needs the phone unplugged and at 98% or below; it was at 100% on USB.
- **Gateway deployment (owner decision).** Deploy the receipt and observation-lane source, then call through Dot and Grok. Each needs a fresh authorized read with its own matching phone record, a real long call showing `observation`, and a lookup at capacity.
- **Backend recovery after reboot.** Turn on Wireless debugging from the build 38 notice, then confirm the backend reconnects without pairing again.
- **Build-27 items still pending:**
  - `messages.recent` limits and cleanup.
  - `codex.execute`: passes on build 39 through the owner's compatibility launcher. The plain Node route fails on network setup inside Termux on this phone.
  - Recovery-center observations through recreation.
- **Connectivity and recovery.** Reproduce these transitions while preserving original request IDs and checking stored outcomes:
  - network loss and return, captive portal, deep Doze and a change of network across reboot;
  - socket replacement and enrollment retry.
- **Private execution while locked or off** needs legitimate companion/OEM provisioning. Normal private displays require an awake, unlocked phone; nothing wakes or bypasses keyguard.
- **Operating cost.** Collect matched quiet foreground/background/locked CPU, memory, network, wakeup and database-growth observations, then a long soak. No battery or availability improvement is established.
- **Distribution.** Validate the owner-signed workflow, compatible updates and the real package-installer journey. Signer custody and publication are owner decisions.
- **Clients.** Refresh existing clients' tool catalogs only after installed discovery is confirmed. Dedicated Codex phone-MCP pairing is separate from `codex.execute`.

Instrumentation can force-stop the app and leave the shared-screen Accessibility service disconnected. Restore it in Android Accessibility settings (SIConnect off, then on); nothing is changed automatically.

## Roadmap

1. Extend the verified two-provider reboot to network changes and longer idle periods. Exercise expiry and re-consent on disposable identities.
2. Introduce a shared capability builder, and owner-request/action UI holders, file by file with device re-verification. See the deferred list in [pass 23](engineering-pass-23.md#duplication-and-efficiency-pass).
3. Decide on one Android package-name validation rule. Current call sites accept different forms.
4. Measure representative retained-history workloads before designing quotas or archival. Retry identities and notification/slot claims are permanent correctness state.
5. Extend controlled startup and storage-failure coverage around the named startup stages and the Recovery center.

Previous status, roadmap and build-plan documents are preserved unchanged in [history](history/): `project-status.md`, `next-steps.md` and `build-plan.md`.
