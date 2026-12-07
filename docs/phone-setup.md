# Phone setup and advanced control

Current version, verification and open acceptance work are kept in one place: [status](status.md).

## Start with native features

Install an APK signed with the certificate already trusted by the existing installation. Open **Settings** or choose **Review** under **Home → Phone readiness**. Use Guided setup and verification for the optional walkthrough. The setup screen separates welcome, Android access, native readiness, gateway enrollment, AI-agent connection, optional advanced control, background operation and verification. Request only the access needed for the intended workflow. Notification listener, Accessibility, exact alarms and selected document folders use their Android special-access/picker screens; a runtime permission does not grant those services.

Calendar access requires the appropriate runtime permissions. SAF access requires an owner-selected folder. Weather requires an explicitly configured location. Native diagnostics and permitted native operations remain usable while advanced control is unavailable.

Open **Settings → Developer tools → Capabilities** to see what the phone can run. Select **Native APIs**, **Background**, and **Ready to use** together to find native operations that run without opening an app screen. Choose **Private display** to inspect tools that use an isolated workspace. **Shared screen** includes tools that may open the foreground app. Expand a family to see each tool’s backend, display use, and availability.

## Connect Dot or Grok Bot

1. Open **Home → Connection details**. If an enrolled phone is offline, choose **Connect saved gateway** and wait for **Connected**. Choose **Copy MCP address**. On the project's Workers Free deployment the address ends in `siconnect-gateway.siconnect-gateway.workers.dev/mcp`. Both providers use the same HTTPS address. A separately published tunnel deployment has its own hostname.
2. In the provider's custom MCP setup, name the connector **SIConnect**, enter that address and select OAuth if offered. In Dot, open **Plugins → Add → Add custom MCP server**. In Grok Bot, open **Connect Apps → Add a custom connector**. A client that offers only bearer authentication needs a separately provisioned credential. Pairing codes belong on the gateway's OAuth consent page.
3. On the phone, open **Agents → Pair agent**, authenticate, enter a distinct name such as **Dot** or **Grok Bot**, then choose **Create new bot**. Once the gateway acknowledges the invitation, choose **Copy pairing code**. Enter it on the consent page for the same HTTPS origin within the displayed ten-minute window. Copy the code before switching apps. When you return, open **Pair agent** and authenticate to resume any pending invitation. If the code expired, choose **Renew and copy code** to keep the same agent. Finish one connection before creating the second. A successful connector refresh keeps the OAuth session renewable for the next 30 days. After 30 days without refresh, use **Reconnect this agent** to sign in to the same identity.
4. In that client, run `siconnect_connection`, then `device_battery`. With build 34 or later, `phoneReachability: RESPONDED` confirms the phone answered the status check. The battery call separately verifies a native action. Check that **Agents → [agent] → Activity** shows the battery request for the intended identity. Repeat for the second provider. Native actions use Android permissions and can run with USB disconnected and debugging disabled.
5. To sign an existing OAuth agent back in, open its **Connection** tab and choose **Reconnect this agent**. This preserves its permissions and request history. After **Revoke access**, a new pairing creates a new identity. **Disconnect all agents** revokes every remote identity on this phone.

New OAuth agents can read device status, inspect apps and use a bounded set of native tools. Actions above read-only risk require approval. The owner can review each grant in **Agents**. For initial gateway enrollment or a deliberate gateway change, use the secure setup code issued by the gateway administrator. Check the HTTPS origin before owner authentication.

Open **Agents → [agent] → Permissions → View agent tools** to search that identity’s tools and see their reported availability. With build 36 and the matching Worker, refreshing the provider tool list asks the phone for this agent’s current scope. Each listed phone tool includes its last reported availability. Android permissions, request arguments and owner approvals are checked again when the tool runs. If the phone is offline or cannot confirm scope within four seconds, discovery returns the connection diagnostic. Providers can cache an earlier listing.

### Start a Clock timer

| Where the timer appears | How to start | What confirms the result |
| --- | --- | --- |
| SIConnect Home and its countdown notification | Call `clock_timer_start` with a duration and omit the package. Enable precise reminders and the countdown and alert notifications. | `SICONNECT_COUNTDOWN`, a saved timer ID and a deadline. Status reads the saved state. Cancel reads back the updated state. |
| The selected Clock app, including Samsung Clock | Supply its package name. Keep SIConnect visible for the launch and enable notification access. | `EXTERNAL_CLOCK`, the package and the matching notification observation. Check `timerStartVerified` for countdown evidence. An uncertain dispatch retains its ID for status lookup. |

For an eight-minute countdown, pass `durationSeconds: 480`. The background-only `reminders_start_countdown` is also available to agents with that scope. Sound follows the **Timer alerts** channel, phone volume and Do Not Disturb. Read or cancel a timer with `clock_timer_status` or `clock_timer_cancel` using its returned ID. SIConnect countdowns also appear in `reminders_list`. In **Automations**, a workflow step that starts a countdown from a fixed duration is labelled background. When the step's inputs are filled in at run time, its label says the route depends on those inputs. **Settings → Developer tools → Capabilities → Background** lists these mixed-route tools with a note that some inputs open the shared screen.

Manage access under **Agents → [agent] → Permissions → Clock timers**. External Clock requires shared-screen permission. If SIConnect is in the background, open the owner-review notification to continue the original request. Samsung Clock can publish a matching label without exposing remaining seconds. Look up an uncertain start by its original ID before starting another timer.

### Verify after a phone restart

Unlock Android once, leave SIConnect closed and ask each provider for a fresh `device_battery` result and request ID. Then open **Activity** to confirm two new successful requests under the expected agent names. On build 30 this passed on a physical Fold with the existing Dot and Grok Bot sessions. No one restarted the service manually or paired either bot again. See [verification](status.md#verification).

## Enable advanced device control

Android Wireless debugging authorizes a separate **phone-local ADB host identity**. This is unrelated to connecting an AI agent to MCP. The app never grants itself shell identity merely by opening Developer options.

1. Open Settings → Advanced device control. If control is already working but no local pairing is saved, choose **Set up phone-only recovery**.
2. Enable Developer options and Wireless debugging on a trusted Wi-Fi network. Use **Open Settings beside SIConnect** for Android’s supported adjacent-window flow. The system/OEM decides the final layout.
3. In Wireless debugging, open **Pair device with pairing code**. Keep that temporary dialog open beside SIConnect or in a supported pop-up. Closing/reopening it can invalidate the old endpoint/code.
4. In SIConnect choose **Find this phone**, select this phone’s pairing service if Android asks, and enter the current six-digit code. Do not send the code to an AI agent, chat or gateway. Android 17’s system service picker avoids broad local-network access; Advanced options also offer a contextual local-discovery permission request and manual pairing port when needed.
5. Tap **Pair and enable** and complete the local owner confirmation. SIConnect performs TLS/SPAKE2 pairing, resolves the separate connection service, verifies ADB `id -u`, checks its installed package/UID/APK path, launches the existing bundled daemon only when absent, closes temporary ADB, and verifies a fresh command through Binder. **Only the final verified state is advanced-control success.**

Pairing and connection ports are different and dynamic. Never use a remembered port or default insecure TCP/5555. A Settings dialog saying paired is insufficient evidence of authenticated ADB and Binder startup. Actual pairing and Binder startup now passed on Samsung. The earlier reported pairing failure’s original cause was not established; the subsequent daemon-start failure was traced to legacy PTY shell transport and corrected using raw shell v2.

## Recovery and durability

The private RSA host key is nonexportable in Android Keystore. A successful pairing timestamp and owner recovery preference persist locally. Reuse the identity rather than repeatedly pairing; **Authorize this phone again** re-pairs the same key if Android has forgotten it. **Forget local pairing** is a separate explicit owner-authenticated reset and does not reset gateway/agent identities.

After successful pairing, **Restore control** finds the current connection endpoint. The opt-in **Reconnect automatically** setting attempts bounded recovery on runtime initialization, Binder loss and Wi-Fi transition, using only the saved identity. It never enables debugging, pairs with a new code, modifies secure settings or switches backend silently. Retries use delays of 0, 15 and 60 seconds; exhausted attempts require owner action. There is no continuously running ADB client/server for ordinary tool execution.

An app-process restart, APK replacement, privileged-daemon death, Android force-stop and phone reboot are different events. Reboot destroys the shell daemon. Android may disable Wireless debugging or require trusted-network confirmation; enable it through Android Settings and restore from the phone. No universal unattended reboot recovery is promised. The tested trusted-Wi-Fi reboot restored the gateway and shell after owner unlock. Ordinary app-process death and repeated daemon loss also recovered. Force-stop, new-network/cellular transition and additional revocation cases remain open.

## If pairing fails

Keep the current Android pairing dialog visible. Confirm that **Find this phone** resolved the pairing service and that the code belongs to that same open dialog. After reopening Android’s dialog, find the phone again: the old pairing endpoint may be stale. Clear/re-enter the current code locally. Check local-network permission only when using manual/broad discovery, and distinguish permission failure, service-discovery timeout, TLS rejection, SPAKE/code rejection and Binder-attachment failure. An error is not evidence that the previous agent connection was deleted.

If bundled control is already available, Check connection verifies a fresh `id -u` command through Binder; full identity output is in Advanced options. If control is missing, native tools remain available. The existing authorized-workstation recovery script remains available for development diagnostics; see [development setup](development-setup.md). Do not rotate keys, uninstall the app or clear app data as routine troubleshooting.

## Install and update

See [installation and signing](installation.md). Never install a differently signed APK over the current installation by uninstalling first: that would remove durable app state. The package installer requires Android’s own owner authorization. Updating the APK alone does not prove gateway or privileged readiness; check actual health and shell identity afterward.

## Background work and connection history

Automations identifies workflows that run without opening the screen and retains readable device-health results. Home → Connection details offers local connection history and Disconnect remote gateway; reconnect preserves existing enrollment and agents. See [background operations and scheduling limits](background-operations.md).


## Background operation and current verification

Saving a native schedule is separate from remote gateway connectivity. A future native health scan ran with the screen off and locked and advanced its recurrence; the test schedule was disabled afterward. Existing standing access supports background execution without repeating owner authentication on every run. See [background controls and warning cooldowns](background-operations.md).

An in-place development update restored the saved bridge without opening an Activity, followed by hosted UID 2000 verification. Android can still reject foreground-service startup after instrumentation/force-stop or under background restrictions. The app reports this blocked state; it cannot promise uninterrupted service under every Android state or require an external computer to clear a normal owner-action condition. Broader network and new reboot checks remain pending. No new pairing, key reset or external daemon bootstrap was performed for pass 12.
