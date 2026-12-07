# Performance and resource evidence

## December 6 status polling on a large result (build 39)

This was measured on the Fold's SQLite through a real engine in a disposable database (`RequestLookupDeviceTest`). The stored record was 161,437 bytes: a Unicode file-read result. Each lookup is its own stored request.

| 20 polls | Bytes stored by the lookups | Database file growth | Reply |
| --- | --- | --- | --- |
| `requests_get` `view: "STATE"` | 30,120 | +53,248 | about 440 characters |
| `requests_get` `view: "FULL"` | 3,250,040 | +3,293,184 | the full record each time |

The STATE view reads indexed columns, plus a few small fields that SQLite extracts from the stored JSON. The result never enters the app or the lookup's record. Poll with STATE, and read the full record once it is terminal.

## December 6 startup admission and request paths

Builds 35 and 37 were measured on the Fold on the same boot, in place, awake, on USB power. The owner UI process was killed with `kill -9` and relaunched. Times are from Android’s process start (`Process.getStartElapsedRealtime`) to the phone logging the gateway’s acknowledgement. Each build was measured three times.

| Build | Gateway acknowledgement after process start |
| --- | --- |
| 35 | 2080, 1857, 1567 ms |
| 37 | 1036, 993, 853 ms |

On build 37, startup admission (database, identities, screen ownership, backend, executions) was ready at 227 and 232 ms. Restoration finished 13 ms later. The database stage took 31–58 ms. The rest of the interval is network and socket setup. Three runs establish direction, not a distribution.

Request-path changes in build 37:

- **Reminders.** Restoration reads only actionable reminders, in pages of 64. With 4,000 retained terminal rows and six live rows, it decoded six. A per-agent history page decodes only its rows. Its query uses `reminders_agent_history` without a temporary sort (checked with `EXPLAIN QUERY PLAN` on the device).
- **Workflows.** A finished child request looks up its parent run by ID instead of decoding every active run. `skill_runs` updates no longer rewrite the unread `step_results` table. Scheduler completion skips rewriting unchanged JSON.
- **Overview screens.** Home and Agents decode at most five waiting approvals per agent. With 40 waiting approvals per agent, the device test found that rows outside each agent’s oldest five were never read.
- **Engine lock.** The global lock no longer covers provider availability probes. Two JVM tests stall a probe on a real thread. One shows another agent’s read and an owner cancellation completing meanwhile. The other shows a cancellation during the stall winning, with nothing executed.

## November 21 gateway discovery

For the exported build 36 catalog (113 descriptors), the internal full catalog response serialized to **200,580 bytes**. The response for a matching revision serialized to **119 bytes**. A cold lookup followed by a matching lookup read the stored descriptors once. These are local UTF-8 JSON body sizes between the MCP Worker and its Durable Object. Production latency, traffic and billing remain unmeasured.

The host concurrency test filled 32 pending permission checks, then added 64 overlapping readers for one of them. Those readers shared the original frame. A new read after completion sent a new frame and observed the changed grant. Socket replacement clears pending checks before the new session is accepted.

## November 20 matched restart on the Fold

Each build was installed in place over wireless ADB. Sampling started about 20 seconds into the new process and took ten observations over 90 seconds. Android reported foreground-service importance at every sample. The phone was awake, on battery, with the keyguard hidden. The owner UI stayed closed.

| Android build | Process age at first sample | App CPU time | CPU as fraction of one core | App PSS min / median / max |
| --- | ---: | ---: | ---: | ---: |
| 34 | 20.2 s | 1.91 s | 2.12% | 75.5 / 81.6 / 88.9 MiB |
| 35 | 20.9 s | 1.43 s | 1.59% | 74.8 / 77.0 / 79.5 MiB |

Build 35 compares the capability and revocation snapshots before encoding an update. Each connection owns its snapshot and releases it on disconnect. Revoked-agent discovery reads at most 500 IDs from an indexed SQLite query. Median PSS was 4.6 MiB lower in this pair of runs. Longer observations and repeated trials would be needed to quantify steady-state memory, battery use or a typical saving.

## November 20 wireless background observations

The Fold was awake and on battery during both collections. Android reported foreground-service importance for SIConnect at every sample. The owner UI stayed closed. The collector read process counters and proportional set size (PSS) over wireless ADB.

| Build | Samples | Valid CPU interval | App CPU seconds | CPU, percent of one core | App PSS |
| --- | ---: | ---: | ---: | ---: | ---: |
| 33, existing process | 10 | 89.981 s | 0.34 s | 0.38% | 41.6–42.5 MiB |
| 34, after update and hosted reachability check | 9 | 89.366 s | 0.38 s | 0.43% | 74.6–75.1 MiB |

The second collection observed a freshly restarted process. The matched restart comparison above controls for that difference. Battery drain and long-term memory growth require longer observations.

## November 6 host review

Code 21 uses the existing bounded process supervisor for private app launches, avoiding wait-before-drain pipe stalls and unbounded `readText()` allocation. This is a source-level resource fix, not a measured phone speedup. No matched quiet CPU/memory/network profile or battery study was collected in this pass. Disposable SQLite fixtures exercised real growth/compaction; they are not a production workload measurement. Lint/build checks and remaining scaling concerns are recorded in [the audit](source-audit-2026-11-06.md). Full reminder/automation hydration and permanent identity growth remain targets for measured work. All device observations below are historical; no old collector is assumed to still be running.

## Pass 18 background observation

Code 20 recorded 301.074 seconds and 11 samples with continuous process/start/boot/version identity: app CPU 0.41 seconds over 299.955 valid seconds (0.1367% of one core), daemon 0.00 seconds at 100-Hz counter resolution, PSS 56,166–60,373 KiB. Foreground-service importance (125) and keyguard showing were observed throughout. This was an operator-annotated background development interval, with ADB observation and no issued app test jobs, not a matched comparison, battery study or long soak. The old power-dump bound truncated this OEM dump; unknown fields remain unknown. Methodology revision 3 raises only that bound to 256 KiB and records probe bounds. See [pass 18](history/engineering-pass-18.md).

## Pass 12 development observations

At pass 12, the debug APK was 45,297,886 bytes; unsigned minified release: 4,814,882; locally signed minified preview: 4,860,033. Build configuration differs from previous checkpoints, so size differences alone are not a performance improvement claim.

Three scheduled native scans completed in 132, 156 and 63 ms. Their start delays relative to saved slots were 26 ms, 38,634 ms and 7 ms. Only the first was verified screen-off/locked. Android deferrable dispatch timing is not guaranteed.

A 60.741-second development interval recorded app PSS 69,835–74,262 KiB and RSS 177,192–180,324 KiB. A process change excluded the whole-interval app CPU estimate; valid subintervals used 0.15 CPU seconds over 43.894 seconds. Privileged-process CPU was 0.01 seconds over 59.923 seconds. Final seven hosted calls took 161–310 ms each. This is not quiet idle, a matched before/after experiment, a battery-drain estimate or a completed soak. Private raw evidence stays outside Git.

## Pass 11 observations

Code 10 Settings loads only the visible section's data, replacing its earlier all-subsystem refresh on every request. No numeric performance improvement is claimed without matched measurements. `device.runtime` now accepts optional `checkDatabase=true`; ordinary sampling omits SQLite integrity work. One debug snapshot measured 145,852 KiB PSS and no system low-memory condition. This is a development snapshot, not a quiet battery/idle study. See [pass 11](history/engineering-pass-11.md).

## Pass 9 checkpoint — October 21, 2026

Pass-9 agent-use observation: 61.011 seconds/five samples, app CPU 0.42 seconds over 59.983 valid seconds (0.7002% of one core), daemon 0.01/59.965 seconds (0.0167%), PSS 82,630–88,557 KiB. This was not a quiet-idle or before/after comparison. Metadata-only Inbox queries avoid decoding private argument payloads; no quantified speedup/token saving is claimed. The retained 24-hour soak is still incomplete; see [pass 9](history/engineering-pass-9.md) for interim counts and limitations.

## October 21, 2026 checkpoint

Pass 8 development sample: 61.423 seconds, five observations; app CPU 0.45 s / 60.347 valid seconds (0.7457% of one core), daemon 0.02 s / 60.382 s (0.0331%); app PSS 65,864–88,913 KiB and RSS 200,528–222,124 KiB. Hosted calls overlapped collection. This is not idle/battery evidence or a controlled before/after comparison. At that checkpoint, sparse collection was still running and unfinished; see [pass 8](history/engineering-pass-8.md).

Measurements below are short development observations on the actual Fold. They are not a battery-life study or a guarantee of continuous Android background execution.

| Observation | Result | Limits |
| --- | --- | --- |
| Installed Activity-checkpoint debug APK | 48,955,141 bytes | Debug build; subsequent source/build changes can alter size |
| Deterministic Hermes install flow | Five successful MCP calls: 681, 809, 2661, 706 and 790 ms; one bounded three-second installation check interval | About nine seconds for measured calls plus interval; excludes agent startup/reasoning; official app package/version/Play installer verified |
| Short Hermes agent trace | 35 tool results; 21 ordinary operations p50 717 ms / p95 927 ms | One mixed interactive run, not controlled idle profiling |
| Scripts containing UI hierarchy capture | 14 samples p50 7076 ms, maximum 120223 ms | These scripts also contained sleeps/other work; do not attribute the combined delay to Android hierarchy capture alone |
| Ordinary process recovery | New unattended shell succeeded 1.65 seconds after tested app process death/restart | One recovery check, not force-stop/reboot or long-duration uptime |

`tools/profile_trace.py --input /absolute/private/run.jsonl --out /absolute/private/profile.json` aggregates Hermes timings without copying prompts, arguments or results. Output must be outside this public repository, is created with mode 0600, and cannot overwrite an existing file. Categories describe observed scripts, not isolated backend stages. Agent/orchestration gaps can include reasoning and human interaction.

Current implementation uses one outbound WebSocket with a 90-second protocol ping and jittered exponential reconnect backoff, plus a one-minute in-process expiration sweep. Home refreshes from request/connection events rather than continuously polling. Exact reminders use AlarmManager; deferrable work uses WorkManager. A foreground service or absence of a permanent wakelock does not establish low battery cost. Network-switch reconnection behavior, Doze, Samsung background restrictions, memory/CPU, radio traffic and log growth still need controlled measurements.

Next measurements should record connected idle foreground/background/screen-off intervals, process identity, CPU deltas, memory, network bytes, wakeups/reconnection count and retained log growth. Preserve raw captures privately. Record other bot activity so it is not mislabeled idle. Compare equivalent intervals before optimizing; do not extrapolate one short sample into 24-hour battery drain.

After the approval-window gateway deployment, an official MCP v2 read-only device-status call succeeded on the real phone in 258 ms. Its stored request deadline was approximately fifteen minutes after creation, confirming the new live envelope. One call does not establish a latency percentile.

A separate 60.487-second connected foreground observation collected seven process samples through `tools/profile_device.py`. The app used 0.24 CPU-seconds (0.4% of one CPU core across that interval); the bundled daemon's counters did not increase. App PSS ranged from 127,060 to 127,960 KiB. A passive UI hierarchy read occurred during this interval. This establishes a short observed CPU/memory baseline only; it does not establish screen-off behavior, network/radio cost, idle battery drain or a before/after optimization comparison.

To repeat on an explicitly selected authorized device:

```sh
python3 tools/profile_device.py --serial <serial> --out /absolute/private/connected-profile.json --duration-seconds 60 --interval-seconds 10
```

The harness reads actual process CPU counters and memory, records process changes instead of inferring deltas across them, and writes outside the repository with mode 0600. It does not change phone settings, acquire a device wakelock or claim to measure battery drain. Sampling itself has overhead. Annotate foreground/background/screen state and other activity separately.

The subsequent Activity update avoids deserializing full request results during Home refresh. It reads indexed recent metadata, defers full output to an explicit selection, and reuses one agent-list query per refresh. The physical UI and SQLite projection were exercised. A controlled equivalent before/after memory or power comparison has not been completed, so no measured savings are claimed.

## Sparse hosted collection

`device.runtime` returns actual on-demand process CPU milliseconds, process start time, PSS/private-dirty KiB, app UID receive/transmit counters, database/WAL bytes, charging/screen state and gateway/backend health. Unsupported Android network counters can be -1. Counter differences are valid only within the same process/boot/counter lifetime. Connection-event counts follow retained event history, not lifetime totals.

Run `node gateway/test/soak-client.mjs /absolute/private/gateway-config.json /absolute/private/new-soak.jsonl 24 900` for real hosted read-only samples every 15 minutes. Config and output must be outside the public repository; output is exclusive-create mode 0600. The collector uses the official MCP client, invokes actual tools and records failures rather than substituting fixtures. It neither wakes the screen nor posts notifications. Normal owner use, APK updates and other agents must be considered when interpreting counters. SIGTERM/SIGINT records a stopped interval; do not describe it as completed. A Mac running this measurement client is not a gateway/runtime server.

Pass 3 actual hosted calls after the first gateway update succeeded in 167–346 ms for six native tools and 235 ms for shell identity in one seven-call run. Separate fresh Hermes calls took 370/437/262 ms for device status, shell identity and package inspection. During the locked-phone workflow, the successful state/package/disposable shell/reminder calls were recorded privately with their request IDs and timings. These are individual development observations, not controlled percentile comparisons or proof of low battery cost. The subprocess implementation removes two unconditional 100 ms waits on successful execution; no battery saving is inferred from that code change.

The collector has started and initial samples succeeded, including actual runtime CPU/PSS/network/database measurements. It remains in progress and includes normal development/owner activity. Version/process/boot changes must be separated before calculating deltas.

The 0.3.0 debug APK measures 36,703,377 bytes in this build. One real structured package result was 323 JSON bytes (output only), rather than a full package dump. Two locked-phone shell fixture commands reported backend durations of 111 and 76 ms; their Hermes round trips were 426 and 398 ms. These are two observations, not a percentile or controlled optimization comparison.


Pass 4 adds an on-demand Home resource card using the same authorized `device.runtime` capability. It reports process PSS, cumulative CPU time and app code/data/cache storage through Android APIs; opening Home does not start continuous resource polling. One actual Hermes observation on 0.4.1 reported 87,141 KiB PSS, 2,505 ms cumulative process CPU, 37,235,200 code bytes, 7,401,472 data bytes and 204,800 cache bytes. This was mixed owner/development activity, not a controlled idle or battery measurement. Native runtime and detailed package calls took 493 and 409 ms in that sample.

The earlier sparse collector lost its output during host cleanup. Its observed samples are not a completed retained soak result. A new, separate 24-hour interval was started with 15-minute read-only sampling; it must be analyzed from its own timestamps and marked interrupted if stopped. Do not delete active collector output or Gradle caches as disposable cleanup. The new brand uses vector resources and the platform font, adding no image/font runtime dependency.


A fresh 60.552-second connected interval after app-process recovery sampled five times: app CPU increased by 0.17 seconds (0.2833% of one core), daemon CPU by 0.00 seconds at the available counter resolution; app PSS ranged 48,393–49,161 KiB. This interval is not an equivalent before/after comparison. Foreground/idle classification was not independently captured per sample, so the file name does not establish controlled foreground idle. No battery/radio/24-hour inference follows. The observation harness should add per-sample process importance and screen state before comparing lifecycle modes.


The installed 0.4.2 checkpoint debug APK measured 36,529,327 bytes before the subsequent small catalog/layout-only increment. Debug artifact size is build-specific. The real Hermes chain highlighted a raw package result of approximately 71k characters; registry descriptions now direct normal package checks to the existing compact typed operation. No end-to-end latency/token saving is claimed until that workflow is repeated with the compact operation.


The compact native package check against the installed 0.4.2 app returned a 323-byte output object and a 3,100-byte complete MCP result in 211 ms in one hosted observation. Updated raw-tool selection guidance was confirmed through live discovery. The earlier Hermes raw-result character count is a different measurement boundary, so no percentage/token reduction is calculated from those two numbers.


## Pass 6 resource observation and methodology

One 61.161-second collection was annotated `owner-use`; five actual samples reported foreground-service importance (125). Across four continuous process/boot/version intervals, app CPU increased by 0.09 seconds over 60.023 counter-observed seconds (0.1499% of one core). App PSS was 43,613–46,570 KiB. Daemon counters increased by 0.0 seconds over 60.066 seconds. This is a short background-service observation during normal owner use, not controlled idle, an optimization comparison or battery consumption. Missing OEM screen/power fields remain unknown; keyguard-showing false is not proof of `isDeviceLocked=false`.

`profile_device.py` retains report-v1 compatibility with methodology revision 2. It now records bounded probe diagnostics, exact version code, process importance/RSS, available power/keyguard flags and salted boot-session brackets. CPU summaries validate every adjacent interval across PID/start/boot/version/counter and host clock/sleep continuity. Flushed JSONL checkpoints survive interruption; interrupted/failed/complete collection states are explicit. Six added parser/counter tests and four existing Python tests pass.

At pass 6, the 24-hour sparse collector was still running. At that checkpoint seven 15-minute samples contained fifteen successful read-only calls and six `DEVICE_OFFLINE` results during active upgrade/instrumentation work. This approximately 90-minute, development-contaminated span is not a completed 24-hour soak or a daily-driver availability estimate. Outputs were preserved and not restarted.

Overview metadata refresh is event-driven and unsubscribes while the owner screen is not collecting it. Semantic waits use accessibility events rather than persistent tree polling. No before/after resource improvement or agent-token saving is claimed without matched measurements.


## Pass 10 observations

A 60.812-second development interval with five samples recorded 0.21 app CPU-seconds over 59.959 valid counter seconds (0.3502% of one core). The privileged daemon was absent during that interval. This is neither a quiet-idle study nor a comparable optimization baseline. The retained collector completed at 25.13 hours, but 50 samples span only 17.83 hours, with a 150.22-minute maximum gap and a 7.31-hour tail gap; continuous 24-hour coverage is not established. Of 147 calls, 128 succeeded, 6 were DEVICE_OFFLINE and 13 shell identity calls failed UNAVAILABLE. Successful median 335 ms, maximum 1961 ms. No daily battery estimate, completed quiet soak or pairing/bootstrap performance improvement is claimed. Evidence remains private.


## Background operations milestone

Code 11 health scans perform six native reads per configured run, plus at most one opt-in warning step. They reuse the existing scheduler and do not add polling, a persistent ADB session or continuous screen observation. Connection history queries at most ten retained events when opened or when a gateway event is committed. Two owner-confirmed manual scans succeeded; future screen-off scheduling and quiet resource cost remain unverified in this increment.

One fresh seven-call hosted sequence reported six native round trips of 276/295/298/212/154/254 ms and a Binder identity round trip of 356 ms. The final debug APK measured 45,219,622 bytes; the local unsigned minified release measured 4,782,114 bytes. These are development build observations, not a matched performance comparison or battery benchmark. Earlier soak limitations remain unchanged.

## Code-14 measured checkpoint

[Pass 14](history/engineering-pass-14.md) separates native execution from network/client time. The initial real native status/battery lifecycles were 41/36 ms even while response delivery was interrupted. The final Grok native battery reads recorded 21/15 ms, actual shell identity 56 ms and runtime 80 ms. A separate official-SDK hosted sample measured ordinary calls at 141–206 ms and runtime with SQLite integrity checking at 517 ms. This small, uncontrolled sample is not a speedup percentage or latency percentile. Whole Grok conversation time included unrelated owner work and UI orchestration.

Discovery now shares one provider-access measurement across nine document tools for the tested selected root; twenty metadata refreshes reuse the bounded UI snapshot. Execution-time authorization remains fresh. Validated-network callbacks wake timed reconnect backoff, but the cause of the baseline socket interruption and the full network/Doze matrix remain open. The optimized APK is 4,896,897 bytes; its smaller size is not proof of lower CPU, PSS or battery use. Next measure gateway catalog/schema construction, unavailable providers, connection transitions and matched quiet resource/database growth.
