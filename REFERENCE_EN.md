# MuseHands Reference

Exact calls for the installed version. Read `/guide` first for judgment rules.
One command only:
`GET /reference/<name>` (e.g. `/reference/intent`, `/reference/WAITTEXT`)
returns just that command's entry; if no entry matches, it returns the
best-matching section (headings and body are searched).

## Connection

- Two ways in, same commands: direct (below) or through a relay server
  (`/reference/relay-server`).
- Direct base: `http://<phone>:8767`. Accepted sources: localhost and
  `100.64.0.0/10` (Tailscale IPv4) only.
- Query values are percent-encoded: `%` is `%25`, `+` is `%2B` (a bare
  `+` is a space). A broken `%` is answered with `400 bad_query`.
- Auth: token in `X-Token` header (preferred) or `token` query parameter.
  `/ping` needs no token. Everything else does, including the manual.
- Command deduplication: a request with `id` executes once; repeats return the
  previous response, also when that response was a failure. To try again,
  use a new `id`. `/events` and `/download` are excluded.
- `ok: true` means attempted/gesture completed, not final state reached.
  Verify with `/texts`, `/tree`, `/info`, or `/screenshot`.

## Manual

- `GET /manual` index JSON: version, docs with section titles, capabilities.
- `GET /guide` English guide. `GET /guide/<name>` section.
- `GET /reference` this document.
  `GET /reference/<name>` one command or section; 404 if absent.
  `GET /reference/list` one-line command list.
- `GET /rules` short behavior rules only.
- `GET /dev-rules` development rules and post-update regression check (Japanese).
- Manual reads are not execution-logged.

## Info and screen

- Risky commands (`/install`, `/share`, `/type`,
  script register/delete) include a natural-language `note`
  in the response stating what the command leads to. It is there so you can
  stop and reconsider even if some injected content is steering you.
  It is attached when the command was carried out, not when it failed.
- `GET /ping` `{ok, service}` no token.
- `GET /device?name=` set this device's self-introduction name
  (shown in `/ping`, `/info`, `status` events; default is the model name).
- `GET /info` version (from PackageInfo), model, sdk, foreground package,
  screenOn, serverRunning, fgsRunning, startedAt (when accessibility last
  connected), logCount, lastEventId, bootId,
  relayEnabled, relay (`enabled`, `urlSet`, `lastOk`, `lastErrorAt`,
  `lastError`: the error since the last success, e.g. `relay HTTP 404`,
  empty when it is working), maxUploadBytes, downloadsPath.
- `GET /texts` visible texts with center coordinates and clickable marks.
- `GET /tree` accessibility tree JSON: text, desc, class, id, pkg, bounds,
  clickable, enabled, focused, children (depth 25). Existence in the tree
  does not prove visibility.
- `GET /screenshot` PNG. On failure, `500` with the reason as text (the
  Android failure code, e.g. too soon after the previous one, or a window
  that does not allow screenshots).
- `GET /log?limit=N&before=<time ms>` execution log, default 50, max 200
  per call, oldest first; `before` reads further back (pass the `time` of
  the oldest entry you have). 1000 entries are kept and survive restart.
  Besides your commands it holds one line per script run (`endpoint:
  "script"`, params `uid`, `name`, `trigger` package, result `done` /
  `stopped at line N` / `error at line N: ...`); the same script ending
  the same way in a row is one line with `count` and `firstTime`.
  Token, typed text, and file bodies are never logged.
  The owner can read the same log on the phone ("記録を見る" in the app).

## Operation

- `GET /wake` wake screen. Always reports success after attempting; verify.
- `GET /keepawake?sec=` hold screen on (default 600, max 3600s) for long
  operations. Prefer this over changing the system screen-off timeout:
  nothing to restore, and it expires by itself.
- `GET /releaseawake` release the hold from `/keepawake`.
- `GET /tap?x=&y=` tap at screen coordinates.
- `GET /longtap?x=&y=` long-press at screen coordinates.
- `GET /swipe?x1=&y1=&x2=&y2=&dur=` swipe; `dur` in ms, default 300.
- `GET /taptext?text=` tap element containing text. Presence of `long`
  parameter (even `long=0`) means long-press. May act on off-screen elements.
  Empty `text` is `400 text_required`; nothing is tapped.
- `GET /global?action=` one of `back`, `home`, `recents`, `notifications`,
  `quicksettings`, `power` (power menu), `lock`, `screenshot` (the
  system's own screenshot). Anything else is `ok:false`. The script
  command `GLOBAL` takes the same values.
- `GET /launch?pkg=` launch app by package.
- `GET /intent?action=&data=&pkg=` send Intent; tries activity, then broadcast.
  Success does not prove the receiver processed it.
  Response `deliveredAs`: `activity` (ok:true), `broadcast`
  (startActivity failed, delivery unconfirmed, ok:false), or `none`.
- `GET /type?text=` type into focused field; may replace text or use clipboard.

## Notifications and events

- `GET /notifications` recent notifications retained by the listener (max 100
  since process start; not a historical inbox).
- `GET /events?since=<id>&wait=<sec,max60>&types=<csv>` long-poll.
  Returns immediately if matching events newer than `since` exist, else waits.
  Response `{ok, events:[{id,type,time,data}], lastId, gap, bootId}`.
  Queue keeps 500 events; `gap:true` means overflow loss. IDs start again
  from 1 on app restart; `bootId` changes then (also `lastId < since`):
  refetch from `since=0`.
  With `types`, only matching types end the poll; others stay cached.
- Event types: `notification`, `notification_removed` (key/id/tag/title/text),
  `bluetooth_connected`, `bluetooth_disconnected` (name in title/name,
  address in text/address/key; needs nearby-devices permission),
  `test_ping`, `service_state` (`service`: `accessibility` or
  `notification_listener`, `enabled`; posted when either is turned on or
  off), `status` (on battery %/charging change: battery, charging, screenOn,
  version; do not wake on it, fetch `types=status` to see last known state),
  script-emitted events, `script_done`, `script_error`, `script_log`,
  `call_muse` (script asks Muse to decide),
  `waiver_revoked`, `storage_error` (scripts file
  unreadable; broken file kept aside, see `backup`).
- Merged repeats: `call_muse` and `script_error` with the same script,
  line, and text are merged. The first is delivered at once; the ones
  that follow within a minute are delivered as one event when that minute
  ends, carrying `coalesced` (count of merged events, not including the
  first), `since` (time the previous one was delivered, ms) and a `note`.
  Different text is never merged. Each merge writes one `coalesced:<type>`
  line with the count to the execution log.

## Waivers

- `GET /waivers` standing permissions ("don't ask next time"), stored
  in the app where the owner can review and revoke them.
- `POST /waiver` JSON `{scope, note}` records one, in the user's language.
- `GET /waiver/delete?scope=` revokes one. Revoking, here or in the app
  UI, emits a `waiver_revoked` event; include it in your watcher types.

## Scripts

- `POST /script` JSON `{name, title, description, text, uid?}`.
  `name`, `title`, `description`, `text` are required; missing title or
  description is rejected. Write `title` and `description` in the user's
  language. `desc` is accepted and normalized to `description`.
  A `uid` that exists is replaced. Without `uid`, a new five-digit one is
  assigned, never the number of a deleted script. A `uid` you send that
  does not exist is used as given, also a deleted one: that is how a
  deleted script is restored. Stored in app-private `scripts.json`.
  Response `{ok, script:{uid, name, title, description, kind, summary, ...}}`;
  read the assigned UID from `script.uid` and check `summary` matches your
  intent. Invalid scripts are rejected with line number and correct form.
  A new script is on when registered. Replacing an existing `uid` changes
  the content and keeps on/off as it was, unless you send `enabled`. If the
  script is off, the response `note` says so, and says when the owner
  turned it off if they did it on the phone (`disabledBy`: `owner_ui` or
  `api`, `disabledAt`).
- `GET /scripts` list with text, kind (trigger/task), summary, description,
  enabled, timestamps, plus `state`.
- `GET /script/run?uid=` start async; the outcome arrives as an event.
- `GET /script/stop?uid=` stop a running script; `ok:false` if it was not
  running.
- `GET /script/enable?uid=&enabled=0|1` turn a script on or off.
  Turning on a script the owner turned off on the phone works; the
  response `note` states that the owner had turned it off, and when.
- `GET /script/delete?uid=` delete; the response carries the deleted
  script in `deleted`.
- App screen lists scripts with name, UID, description, updated time, enabled
  state; tap expands line-numbered text; disable/stop/delete from screen.
  No in-app editor.
- Format: one command per line. Free text is always quoted with ":
  screen/notification text, typed text, compared values, SET values,
  log text, regexes, INTENT URLs. Unquoted free text is rejected with
  the correct form. Commands, package names, state names, numbers, and
  UIDs are not quoted. Inside quotes, \" is a quote; other backslashes
  are literal (regex \d survives). Variables go inside the quotes:
  "$trigger:title"; expansion happens last, so " and # inside expanded
  values are plain characters. A # outside quotes starts a comment to
  end of line; the original line is stored as written. Times are seconds.
  `WAIT <sec>`, `WAITTEXT <sec> "<text>"` (timeout is an error),
  `WAIT_FOR_TEXT <sec> "<text>"` (soft wait: sets `last_waittext` to
  `found`/`timeout` and continues; then branch with
  `IF_STATE last_waittext EQUALS "found"` ... `END`),
  `FINALLY` (lines after it are cleanup: they run on normal end, on
  error, on external stop, and on `STOP`; the original error is still
  reported after cleanup),
  `IF_TEXT` / `IF_NOT_TEXT "<text>"` ... `END` (blocks nest),
  `IF_STATE <key> EQUALS|NOT_EQUALS "<value>"` ... `END`,
  `ONLY_IF <key> EQUALS|NOT_EQUALS "<value>"` (else stop),
  `RUN <uid>` (call another script; failure propagates; cycles rejected),
  `GET_TEXT <key>` (screen texts to state, max 8000 chars),
  `EXTRACT <key> "<regex>"` (capture group 1 preferred; sets `last_extract`),
  `SCREEN_ON`, `KEEP_AWAKE <sec>` (hold screen on, max 3600s),
  `RELEASE_AWAKE`, `SCREEN_OFF`, `GLOBAL <action>`, `LAUNCH <pkg>`,
  `INTENT <action> "<data>" [pkg]` (an intent that no activity accepts is
  sent as a broadcast and the script stops there with an error saying so),
  `TAP`/`LONGTAP <x> <y>`,
  `SWIPE <x1> <y1> <x2> <y2> [ms]`, `TAPTEXT "<text>"`, `TYPE "<text>"`,
  `SET <key> "<value>"`, `EMIT <event> ["<message>"]` (record an event;
  wakes Muse only if the watcher lists that name),
  `CALL_MUSE "<message>"` (cannot decide: emit `call_muse` to wake Muse
  for judgment; always include `call_muse` in watcher types),
  `LOG "<message>"`,
  `LABEL <name>`, `GOTO <name>`, `STOP`.
- Trigger header (before the blank line, only in trigger scripts):
  `ON <event>` (notification | notification_removed |
  bluetooth_connected | bluetooth_disconnected) starts the trigger;
  `CANCEL_ON <event>` cancels a waiting delayed run when it matches.
  Filter lines apply to the most recent `ON`/`CANCEL_ON`:
  `PKG <package>` exact package, `KEY "<key>"` exact notification key
  (often `"$state:nav_key"`), `CONTAINS "<text>"` title+text+sub+big,
  `TITLE_CONTAINS "<text>"`, `TEXT_CONTAINS "<text>"`.
  `COOLDOWN <sec>` minimum interval between runs;
  `DELAY <sec>` wait before running (cancellable by `CANCEL_ON`);
  `ONLY_IF <key> EQUALS|NOT_EQUALS "<value>"` checked at event time and
  again after the delay. Empty quoted match text is rejected.
- State names (`<key>`) are letters, digits and `_`. A wait is 0 to 300
  seconds. Registration refuses anything else; a script registered by an
  older version keeps running as it did and shows a `warning` in `/scripts`.
- Variables: `$state:<key>`, `$trigger:<field>` (time, pkg, title, text, sub, big, key, id, tag, name, address). Expansion is per line after
  splitting; expanded newlines become spaces.
- Limits: 10,000 steps, 300 seconds, external stop works during waits.
  Completion: `script_done` with elapsed ms. Failure: `script_error`
  with `scriptUid`, `scriptName`, `line` (the line that failed, also when
  `FINALLY` cleanup ran afterwards) and `error`. If the failure was inside
  a script called by `RUN`, `line` is the `RUN` line and `failedUid`,
  `failedName`, `failedLine` point into the called script. A script stopped
  from outside reports `error: "stopped"` with the line it was on.
  `skipped` on either event is how many times the trigger matched while
  this run was waiting or running.

## Files

- `POST /upload?name=<file>&dest=downloads|cache` raw body, Content-Length
  required, max 100 MB, no chunked transfer. Same name overwrites.
  `downloads` is `Download/MuseHands/`; `cache` is app-private `cache/shared/`
  for secrets and temporary files. Basename only; no subdirectories.
  In parts: add `offset=<bytes sent before this part>&total=<size of the
  whole file>` to every part, first part `offset=0`. Each answer has
  `received` and `complete`. When `received` reaches `total` the file is
  saved like a single upload and the answer carries the `sha256` of the
  whole file. A wrong `offset` writes nothing and answers
  `409 offset_mismatch` with `received`, which is where the next part
  starts. A part that breaks off midway is dropped; send it again with the
  same `offset`. Unfinished parts sit in the app cache and are not listed.
- `GET /files?dest=` list (with sizes).
- `GET /download?name=&dest=` stream back; `&offset=&length=` returns that
  range only (`X-Total-Size` header has the whole size).
- `GET /fileuri?name=&dest=` `content://` URI plus metadata.
- `GET|POST /share?name=&dest=&action=send|view&pkg=&type=` hand the file to
  another app with temporary read permission.
- No delete API.

## Self-update

- `GET|POST /install?name=<apk>&dest=downloads|cache[&allowOther=1]`
  Proceeds only if package matches, versionCode is not a downgrade, and the
  signing certificate matches. `allowOther=1` additionally permits
  installing a different package signed with the same certificate
  (e.g. a helper build); the certificate check still applies.
  Otherwise returns a JSON reason
  (`package_mismatch`, `signature_mismatch`, `downgrade`, `parse_failed`,
  `not_found`). Same-version reinstall is allowed and reported.
  If install permission is missing, opens settings and returns
  `403 install_permission_required`.
  The app opens the installer; it does not press Update itself.
  After updating, run the regression check in `/dev-rules`.

## Relay (default OFF)

The phone holds a 10-minute outbound long-poll to a relay server; Muse talks
to the server. Off until the owner agrees to it.

- `GET /relay?url=&enabled=0|1` (on the phone) set relay URL / on-off.
  Either parameter alone works: `enabled=0` turns it off and keeps the URL;
  `url=` alone sets the URL and turns it on. A URL without `/relay/poll`
  is `400 relay_url_form` and changes nothing. Without parameters it
  reports the current state. After turning it off through the relay
  itself, nothing more arrives that way. The answer to that command
  itself does arrive.
  Server side and the calls Muse makes: `/reference/relay-server`.
- Setup link: `musehands://setup?relay=<url-encoded relay URL>&name=<device name>`
  opens the app with a confirmation dialog showing the relay host and
  device name (never the key); on confirm it saves and enables relay.
  Specify the package when opening it if more than one MuseHands-family
  app is installed.
- Relay URL form: `https://<host>/relay/poll?key=<key>`. The path
  `/relay/poll` is required.

## relay-server: calls Muse makes to the relay

Server: `relay/relay.py` in the repository (Python standard library only).
It listens on `127.0.0.1:8898` (`RELAY_PORT`), so it needs an HTTPS front that
the phone can reach, such as Tailscale Funnel. With Funnel, Muse and the phone
use the same URL: from inside the tailnet it goes straight over Tailscale,
from the phone it comes in through Funnel. The key is read from
`~/relay-secret.txt` (`RELAY_SECRET_FILE`); with a key shorter than 16
characters the server prints why and does not start (an empty key would
let every request in). Funnel closes a silent connection
after 20 minutes (measured 2026-12-26), which is why polls are 10 minutes.

Send the key in the `X-Relay-Key` header. The phone's `X-Token` is not used;
the phone adds it by itself.

- Devices: `GET /relay/devices` lists phones by UID with name and last_seen.
  Use the UID as `device`; names are display only.
- A file too large for one relay message goes in parts: `/upload` with
  `offset` and `total`, `/download` with `offset` and `length`
  (`/reference/upload`). Each part is its own command.
- Send a command: `POST /relay/command?device=<uid>` with JSON
  `{"method":"GET","path":"/tap?x=540&y=1200"}` returns `{id}`. `path` is any
  phone call in this document, query included. For a body add `body` (text)
  or `bodyB64` (binary) and `contentType`. One relay message carries up to
  about 31 MB as JSON (a file of about 23 MB); a larger command is answered
  `413 too_large` and not queued. `/upload` and `/download` work in parts.
- Get the result: `GET /relay/result?id=<id>&wait=60` (max 120) returns
  `{status, contentType, bodyB64}`. `status` is the phone's HTTP status;
  decode `bodyB64` to get what the phone answered. It can be read again
  for an hour. Other answers:
  `pending: true` the command is queued or running, no result yet.
  `expired: true, delivered: false` the phone did not connect within 15
  minutes; the command was not run.
  `expired: true, delivered: true` the phone took the command but no result
  came back within 15 minutes; whether it ran is unknown.
  `unknown: true` the app restarted midway; whether it ran is unknown.
  `unknown_id: true` the relay has no record of this id (never issued, or
  the relay restarted); waiting will not produce a result.
  `status: 0, tooLarge: true` the command ran but its answer is over 32 MB.
  Where the outcome is unknown, the phone's `/log` and the screen show it.
- Choose event types: `POST /relay/subscribe?device=<uid>` with
  `{"types":[...]}`. Replaces the list; an empty list stops all events.
  Kept across relay restarts.
- Receive events: `GET /relay/events?device=<uid>&since=<lastSeq>&wait=120`
  returns `{events, lastSeq, more, bootId}` as soon as something arrives,
  oldest first, up to 100 per call. Use `lastSeq` as the next `since`;
  `more: true` means further events are already waiting. If `bootId` changes, or `reset: true`, the
  relay restarted and numbering began again: refetch from `since=0`.
