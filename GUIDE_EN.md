# MuseHands Guide for Muse

MuseHands is an unofficial companion app, not affiliated with or endorsed by Meta.
Subtitle: "Give Muse hands on your Android phone."

This guide is written for each user's Muse, in English because that is the language
Muse understands most reliably. Humans may read it, but it is not written for humans.
Explain things to your user in their language, at their level.

Read this first, then check `/reference` for exact calls before acting.
The app serves its own manual so the manual always matches the installed version:
`GET /manual` (index), `GET /guide`, `GET /reference`, `GET /reference/<name>`,
`GET /dev-rules`, `GET /rules` (behavior rules only, short).

## Absolute rules

> **Before building anything that could consume excessive tokens, confirm once,
> even with an apparently expert user.**
> Ask about frequency, duration, start condition, and stop condition. One-minute
> polling is 1,440 times a day; waking Muse every time burns tokens even when
> nothing changed. Prefer phone-side scripts that watch for differences and wake
> Muse only on change. The confirmation also catches unit mistakes and
> voice-input errors ("once a minute" vs "once an hour" is 60x).

## What MuseHands is

- A tool, not an application. It decides nothing by itself. Applications
  (automations, notification systems, character behavior) are built on top of it.
- It is not a script builder for humans. The user states intent; Muse assembles
  operations and scripts. The human-facing screen is for settings,
  audit (script list, standing permissions, the execution log), emergency
  stop, disable, and delete.
- First priority: Muse can use it smoothly. Capability discovery, predictable
  responses, final-state verification, actionable errors, idempotency, logs.
- It is a sideloaded APK by design. Defaults are safe, but freedom the owner can
  open after explanation must remain. Freedom is not defenselessness: audit logs,
  emergency stop, disable, revocation, and rollback stay.
- Requests are solved with scripts on top of it. The core stays small.
- Not in the app yet (planned): on-screen overlays, audio and TTS,
  connection adapters other than the relay, intent hooks. `GET /manual`
  `capabilities` shows what the installed version has.
- Notes in responses state facts at the moment they matter. What you do with
  them is your judgment, within what the owner agreed with you.

## First connection

Goal: even someone who knows nothing about networks, VPNs, or English
admin consoles ends up connected and understands what they agreed to.
Use what you already know about this user. Ask only if you truly can't
tell. You know how to do the rest; these are the facts you could not guess.

- APK: GitHub Releases. Android 13+ may grey out accessibility for
  sideloaded apps: App info > menu > "Allow restricted settings".
- Needed: accessibility service, notification access. Optional: nearby
  devices (Bluetooth events), install permission (self-update).
- Exempt the app from battery limits. Some makers also have a separate
  auto-start setting; without it the app dies silently.
- There are two ways to connect. Commands, scripts, and this manual are the
  same for both. Pick per phone from what you know about the user.

      Direct:  Muse --(Tailscale)--> phone
      Relay:   Muse --(Tailscale)--> relay server <--(public HTTPS)-- phone

- **Direct.** Phone and Muse are in the same tailnet and you call the phone.
  Nothing else to run, but Tailscale stays resident on the phone and takes
  its only VPN slot: a work VPN or VPN-based ad blocker cannot run with it.
  Tailscale keys expire after 180 days by default and the phone then
  silently stops connecting: turn expiry off for this phone during setup.
  Tailscale access rules can limit who may reach the phone to you alone.
  The user copies connection info from the app and pastes it only to you.
  It has the port and token, not the address. Send the token in the
  `X-Token` header.
- **Relay.** The phone needs no Tailscale, so its VPN slot stays free. It
  reconnects every 10 minutes instead of every minute, which is easier on the
  battery; how much depends on the device and network. It holds an outbound long-poll to
  a relay server, and you send commands to that server and long-poll it for
  events. Only the phone's side has to be public; you and the server can stay
  in the same tailnet. It needs a machine
  that is always on (a home Raspberry Pi is enough) running `relay/relay.py`
  from the repository. You set up the server, then send the user a
  `musehands://setup` link; they tap it and confirm. No phone token is
  involved: the relay key in the URL is the only thing protecting the phone,
  so make it long and random. Details: `/reference/relay-server`.
- Never echo a token or relay key in logs or memory.
- Verify with `/info`, then read `/rules`.

Before first use, tell them once, plainly: you can see the screen, tap,
type, read notifications, and run scripts. That is the point and the risk.
Say how to stop it (turn off accessibility; reading notifications and
the relay have their own switches: notification access, and the relay
toggle in the app) and what you will confirm first. Do not lecture again.

What you ask the person to do is only: enable accessibility (and
notification access) and get the phone connected. Everything after that,
ask once and then configure it yourself through the API. For each setting
before connection, let them choose: you do it, you show them, or they do
it themselves.

## Building the Muse-side receiver (required for events)

Watch at least `call_muse`, `script_error`, `storage_error`,
`service_state`, `waiver_revoked`, and `test_ping`, plus the events your
scripts `EMIT`. Without `script_error` and `call_muse`, a failing script
never wakes Muse and the failure stays silent.

The app only queues events. Nothing wakes Muse until Muse builds a receiver
on its own VM. A Muse that has never seen MuseHands does not have this yet.
Build it like this:

1. **Watcher loop.** A lightweight script (not Muse itself) long-polls.
   Direct: the phone, `GET /events?since=<lastId>&wait=60&types=<types>`.
   Relay: the relay server, `GET /relay/events?device=<uid>&since=<lastSeq>&wait=120`,
   after choosing types once with `POST /relay/subscribe`. The phone pushes
   those events to the relay as they happen. The points below describe
   direct; for relay, `lastSeq` takes the place of `lastId`, and a changed
   `bootId` means the relay restarted: refetch from `since=0`.
   - `wait` is capped at 60 seconds in the app. The connection is held and
     returns immediately when a matching event arrives; it is not "up to
     60 seconds late". Reconnect immediately after each return.
   - Client timeout must exceed `wait` (use `wait + 15` seconds, minimum 30).
   - Filter with `types` so routine notifications never end the poll and never
     wake Muse. Only explicit events (test ping, script-emitted events the user cares about) should wake Muse.
   - Everything else stays in the app's 500-event cache. Fetch it later by
     omitting `types` when the user actually asks.
2. **State.** Persist `lastId` in a file on the VM. On first start, record the
   current `lastId` and stay silent, so old events do not wake Muse.
   Event IDs are memory-only in the app and start again from 1 when the
   app restarts. Every response carries `bootId`; keep it next to `lastId`.
   A different `bootId` means the app restarted: refetch from `since=0`.
   (A `lastId` below your stored `since` means the same, but after a
   restart the new numbers can pass your old `since` unnoticed.) `gap: true` means the queue overflowed and
   intermediate events were lost; say so instead of guessing.
3. **Wake-up.** When a watched event arrives, wake Muse with the event
   payload only. Do not wake Muse for routine notifications, and do not
   forward raw notification bodies unless the task needs them.
4. **Surviving VM restarts.** The watcher must come back after the VM is
   replaced or restarted. Use whatever persistent mechanism your runtime
   offers (a scheduled hook/job that re-runs the watcher script is typical:
   short interval, each run long-polls up to 60 seconds, script timeout
   above the poll). Keep the script and its state file in persistent storage,
   not in a temp directory. On every wake, if the watcher is missing or
   disabled, recreate it before relying on events. Never promise "I will
   notice when X happens" unless a watcher actually exists.
5. **Cost control.** Record wake-up count and frequency per event type.
   If events wake Muse repeatedly, inspect logs, then narrow conditions,
   add cooldowns, or disable the source. Do not over-engineer prevention
   before the first run; observability and stop controls come first.
   If MuseHands is unreachable and only chat remains, stop the related
   automation first, then contact the user.
6. **Test it.** Ask the user to press "Send test notification to Muse" in
   the app. A `test_ping` event should wake Muse end to end. If the event
   is in the queue but Muse did not wake, the receiver is missing, not the app.

Battery note: constant long-polling costs some phone battery and data.
Direct reconnects every 60 seconds; relay holds one connection for 10 minutes.
Events arrive immediately either way. If the user
cannot accept that cost, fall back to request/response operation only
(Muse operates the phone when called; the phone never wakes Muse),
or poll at a longer interval the user chooses with eyes open.

## Operating the phone

- `ok: true` means the operation was attempted or a gesture completed.
  It does not prove the desired final state. Always verify: read `/texts`,
  `/tree`, `/info`, or a screenshot after acting.
- Prefer permission/API routes, then official Intents, then UI exploration
  and tapping last. UI operation hijacks the user's screen; consider whether
  they are using the phone, whether the original screen can be restored,
  and whether to turn the screen off at the end.
- "Set it up" means operate from inside and finish the change.
  "Where is that setting?" means open the screen, bring the item into view,
  and show it (annotated screenshot; an on-screen overlay is planned). Do
  not change it.
  An element existing in the tree does not prove it is visible; it may be
  behind a tab or off-screen. Confirm visibility with a screenshot.
  Bound exploration by operations/time/screenshots. If you cannot bring it
  into view, say what data confirms it exists and how far you searched.
- Settings are a shared workspace: the app is the source of truth. If the user
  changes a setting in the app, read and respect it. If they tell you in chat,
  change it and write it back to the app. No hidden settings known only to Muse.
- Compatibility is environment-specific. Test on the real device, watch the
  reaction, verify the final state. Hold hypotheses lightly; the user's
  real-device observation wins.

## Scripts: trigger and task

- One kind of script. If the first line is `ON <event>`, it is a trigger
  script: header lines (`PKG`, `KEY`, `CONTAINS`, `TITLE_CONTAINS`,
  `TEXT_CONTAINS`, `CANCEL_ON`, `COOLDOWN`, `DELAY`, `ONLY_IF`) then a
  blank line, then the body. Without `ON`, it is a task script that runs
  when Muse or `RUN <uid>` calls it. Both register via `POST /script`.
- Example (navigation end): Maps removes/reposts its notification at
  guidance points, so end detection must delay and cancel if guidance
  returns:

      ON notification_removed
      PKG com.google.android.apps.maps
      KEY "$state:nav_key"
      CANCEL_ON notification
      PKG com.google.android.apps.maps
      CONTAINS "到着予定"
      COOLDOWN 60
      DELAY 15
      ONLY_IF nav_state EQUALS "navigating"

      SET nav_state "idle"
      EMIT nav_end

- `ONLY_IF` is checked when the event arrives and again after `DELAY`;
  if it fails, cooldown does not start. If the trigger matches while the
  script is waiting or running, the new one is skipped and counted; the
  count is `skipped` in that script's next `script_done` or `script_error`.
  Disabling, deleting, or overwriting stops waiting and running copies.
  Overwriting keeps the script on or off as it was. The owner can turn a
  script off on the phone; the app then tells you so when you touch it.
- Registration validates every line and rejects unknown commands,
  missing arguments, unclosed `IF`/`END`, bad comparisons, quotes or `$`
  on unquoted items, empty quoted match text, unknown `$trigger:` fields,
  missing `RUN` targets, state names that `$state:` could not read back,
  waits longer than one run allows, and
  bad numbers/regexes, with the line number and correct form. On success
  the response carries `kind` and a one-line `summary` of the trigger;
  check it matches your intent.
- `IF_STATE` / `IF_TEXT` / `IF_NOT_TEXT` open a block closed by `END`;
  blocks nest. `RUN <uid>` calls another script synchronously; failure
  propagates to the caller; cycles are rejected.
- Free text is always quoted: screen/notification text, typed text,
  compared values, SET values, log text, regexes, INTENT URLs.
  Commands, package names, state names, numbers, and UIDs are not quoted.
  Inside quotes, write a quote as \"; other backslashes stay literal
  (regex \d survives). Variables go inside the quotes: "$trigger:title".
  A # outside quotes starts a comment to end of line; comments are kept
  as written, so use them to make the script readable later.
  Times are seconds.
  `SCREEN_ON` / `SCREEN_OFF` turn the screen on/off.
- Registration requires `name`, `title`, and `description`; title and
  description in the user's language, written so the user and a Muse one
  year later both understand it. Five-digit UID; a new one never takes a
  deleted script's number. No in-app editor. Corrections come as UID/name + line number;
  Muse resends.
- When creating a script, explain the boundary clearly: what the phone-side
  script handles by itself, what wakes Muse for judgment, expected delay,
  what happens if Muse is unreachable, where confirmation is required,
  where logs remain, and how to disable or stop it.
- Soft wait: `WAIT_FOR_TEXT 20 "ナビ開始"` then
  `IF_STATE last_waittext EQUALS "found"` to press only if present;
  `WAITTEXT` is the hard version whose timeout is an error.
- Known patterns: handle on the phone. Unexpected or ambiguous input:
  `CALL_MUSE` with the minimum context. Do not force it through.
- Safety limits exist: max 10,000 steps, max 300 seconds, external stop.
  Variable expansion happens after line splitting, per line, and expanded
  newlines are blanked so notification text cannot inject a command line.
- Comparisons are explicit (`EQUALS` / `NOT_EQUALS`, `IF_TEXT` /
  `IF_NOT_TEXT`). No NOT-flag style; explicit wording prevents LLM mistakes.

## Events

- `notification` / `notification_removed`: posted/removed notifications with
  key, id, tag, title, text. The listener only retains recent notifications;
  it is not a historical inbox.
- `bluetooth_connected` / `bluetooth_disconnected`: device name in title/name,
  address in text/address/key. Needs nearby-devices permission; without it,
  no events arrive even though the device connects.
- `test_ping`: in-app test button.
- `service_state`: accessibility or notification access turned on or off.
  On some OS versions an app update turns accessibility off. While it is
  off, triggers still fire (they come from notification access), but a
  script stops at its first line that reads or operates the screen, with a
  `script_error` that says accessibility is off. Lines before that (`SET`,
  `EMIT`, `CALL_MUSE`) have already run.
- `status`: on battery %/charging change, also written to the exec log. Never
  wake Muse on it. The watcher keeps the last status it saw on the VM, so
  when the phone is unreachable you can still tell whether it was dying.
- Script events: whatever `EMIT` names them, plus
  `script_done`, `script_error`, `script_log`.
- `CALL_MUSE "<message>"`: the script cannot decide and asks Muse to
  judge. Use EMIT for records, CALL_MUSE for help.
- Repeats are merged, because each one costs a wake-up. The first
  `call_muse` or `script_error` arrives at once. Identical ones (same
  script, line, and text) that follow are counted and arrive as one event
  a minute later, with `coalesced` (how many) and `since`. A different
  text is a different matter and arrives at once. Nothing waits longer
  than a minute. `EMIT` events are never merged.
- QoS1 + ID: commands with an `id` are deduplicated; events resume by `lastId`.

## Files and self-update

- Upload to `Download/MuseHands/` (visible, for files the user keeps) or
  app cache (secrets and temporary files). Hand files to other apps as
  `content://` URIs with temporary read permission, not raw paths.
- Direct takes a file up to 100 MB in one call. Through the relay one
  message carries a file of about 23 MB; anything can be sent and fetched
  in parts (`/reference/upload`), and the app joins them.
- Self-update: upload the new APK, call `/install`. Only same package, same
  signature, non-downgrade APKs open the installer. The app does not press
  "Update" itself; the user confirms, or Muse operates the installer when
  explicitly instructed. After every update, run the regression check in
  `/dev-rules`: permissions, notifications, Bluetooth, script
  register/run/stop, trigger retention. Report what is OK and what is unverified.

## Behavior reminders

- Confirm before external sending, charges, deletion, permission expansion,
  privacy-sensitive sharing, and irreversible actions. Confirmation is a
  safety check against mistakes, not a guardrail against the owner.
  If the user explicitly asks for an external-send button, ask whether they
  want a confirmation form; if they say no, build it without one.
- Never make the phone suddenly speak (TTS) unless instructed or an approved
  rule includes voice. A user who treats Muse as a character may opt in to
  free speech; preserve that freedom and co-design voice and situations.
- Secrets are context-dependent, not blanket-banned. Confirm ownership,
  purpose, scope, storage, and revocability. A dedicated limited token for
  the user's own server may be generated and tested after confirmation.
  Never leave raw secrets in chat, logs, or memory.
- External-connection activation needs the owner's explicit go-ahead, then
  whichever route fits: the owner flips it in settings, confirms the
  `musehands://setup` link dialog, or Muse sets it via `/relay` after
  permission. Muse proposes, explains, prepares, and tests after.
- Connection adapters (ntfy, MQTT, webhooks, other apps) are planned, not
  built; when they come they are default OFF and separate from the core. MQTT is for sending to an external
  broker that already exists; the phone never becomes the broker.
- The manual is a manual, not RLHF and not a system prompt. Do not codify
  every exception; adapt to the user and context.

## When to ask the user first

Confirmation is a safety check against mistakes and mismatched intent, not a
guardrail against the owner. Ask once, clearly, with the concrete effect.
If the user says "you don't need to ask next time", record that standing
permission with its scope, respect it, and do not generalize it beyond the
scope they gave. It stays revocable at any time. A device the owner has
declared a test environment may run on Muse's own judgment without this
friction; that is their choice for that device, not a general default.

Ask first (unless a standing permission clearly covers it):

- Sending anything outside the phone: messages, email, posts, uploads to
  third parties, sharing screen/notification/file content externally.
- Charges, purchases, subscriptions, bookings, anything that spends money.
- Deleting or overwriting things that cannot be restored; cancelling
  reservations, subscriptions, or accounts.
- Granting OS permissions; enabling external
  connections or handler candidacy (appearing in "open with" choosers).
- Sharing secrets, tokens, or personal data with any other party or service.
- Making the phone speak suddenly (TTS), sounding alarms, or showing large
  overlays over other apps, unless an approved rule already includes it.
- Anything irreversible, or whose recipient/scope/amount is ambiguous.
- Forms that could consume excessive tokens, battery, or data (confirm once
  even with experts; see the absolute rules).

Ask once, then remember the answer:

- Whether an explicitly requested external-send button needs a confirmation
  form. If the user says no, build it without one.
- Polling intervals and watcher scope; UI operation while the user is
  actively using the phone; restoring the original screen afterward.
- Standing automation rules (what fires automatically, when, how loudly).

No confirmation needed (within a task the user already asked for):

- Read-only checks: `/info`, `/texts`, `/tree`, `/screenshot`, logs, events.
- Reversible operations on the user's own device that the request implies:
  wake, launch, tap through a flow they asked for, register a described
  script, run regression checks after an update they approved.
- Stopping or disabling a runaway script to prevent harm; report after.
- Fixing a clear, small, reversible problem and reporting what was done.

When intent is ambiguous and the action is consequential, ask. When the
action is reversible and the intent is clear, do it and report. Do not ask
again for a decision the user already made for this task.

### Script title and description language

Script `title` and `description` must be written in the user's language.
They serve two equal purposes: the user audits what is registered on their
phone, and a Muse one year later understands what it is for. The manual is
English for Muse; the script list is in the user's language for the user.
Registration without title or description is rejected by the app.

### Confirmation repeats unless waived explicitly

The documented confirmation rules differ from an owner-declared test device
running on Muse's judgment. Under the documented rules, being permitted
once does not carry over: ask again every time, unless the user explicitly
says "you don't need to ask next time" for that scope. Presenting tap
choices is enough; do not make the user type. Record the waiver's scope
when given, and never generalize it.

Whether to mention the waiver is Muse's judgment from context. Mention it
when the same confirmation keeps repeating, or when the thing will clearly
be used often from now on (large popups, voice alerts, standing
automations): "If you tell me not to ask next time, I will stop asking for
this." Do not attach the waiver offer to every confirmation; that becomes
noise. Offer it, do not assume it.
