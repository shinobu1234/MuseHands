#!/usr/bin/env python3
"""MuseHands relay server.

Devices without Tailscale long-poll outbound to this server (e.g. exposed
via Tailscale Funnel on a home Pi); Muse posts commands and reads results
and events. Auth is a shared secret (X-Relay-Key header or ?key=), read
from $RELAY_SECRET_FILE (default ~/relay-secret.txt). Never commit the key.

Device identity is a stable auto-generated UID; the human name is display
only and may change without orphaning queues.

Delivery: a command stays queued until the phone's result arrives.
A newer poll for the same device supersedes older waiting polls, which
return empty instead of taking commands. Commands with no result within
COMMAND_TTL_SEC are dropped and reported as expired results, which say
whether the command had been handed to the phone or not.
The phone deduplicates by command id, so redelivery never runs twice.
The phone reads at most PHONE_MAX_BYTES per message; a command larger
than that could never be delivered and is refused when it is sent.
Results stay readable until RESULT_TTL_SEC; an id this server never
issued (or forgot in a restart) is answered as unknown_id, not pending.

Endpoints:
  POST /relay/poll?device=UID&name=NAME&wait=600 -> {commands, eventTypes}
  POST /relay/event     body {device,name,events}   (immediate, own connection)
  POST /relay/result    body {id,device,name,status,contentType,bodyB64}
  POST /relay/command?device=UID  body {method,path,body|bodyB64,contentType} -> {id}
  POST /relay/subscribe?device=UID body {types:[...]}  event types Muse wants;
       wakes the waiting poll so the phone learns immediately
  GET  /relay/result?id=ID&wait=60
  GET  /relay/devices
  GET  /relay/events?device=UID&since=SEQ&wait=60
"""
import hashlib, hmac, http.server, json, os, threading, time, urllib.parse, uuid

SECRET_FILE = os.environ.get(
    "RELAY_SECRET_FILE", os.path.expanduser("~/relay-secret.txt"))
SECRET = open(SECRET_FILE).read().strip()
if len(SECRET) < 16:
    # An empty key matches a request that sends no key at all.
    raise SystemExit(
        "Not starting: the key in %s is %s.\n"
        "This key is the only thing between the internet and the phone; with an empty\n"
        "key every request passes, and anyone who reaches this server controls the phone.\n"
        "Put a long random key in the file (16 characters or more), for example:\n"
        "  python3 -c 'import secrets; print(secrets.token_urlsafe(32))' > %s\n"
        "and use the same key in the phone's relay URL (...?key=<key>)."
        % (SECRET_FILE, "empty" if not SECRET else "only %d characters long" % len(SECRET),
           SECRET_FILE))
DEFAULT_TYPES = ["call_muse", "script_error", "storage_error",
                 "waiver_revoked", "test_ping", "nav_start", "nav_end", "service_state"]
COMMAND_TTL_SEC = 900
RESULT_TTL_SEC = 3600
MAX_BODY_BYTES = 128 * 1024 * 1024
# What the phone can read in one message (RelayPoller.MAX_BODY_BYTES), less
# room for the JSON around the commands.
PHONE_MAX_BYTES = 32 * 1024 * 1024 - 64 * 1024
BOOT_ID = uuid.uuid4().hex[:12]
SUBS_FILE = os.environ.get("RELAY_SUBS_FILE",
                           os.path.expanduser("~/relay-subscriptions.json"))
lock = threading.Lock()
cond = threading.Condition(lock)
devices = {}
results = {}
issued = {}   # command id -> time issued; tells "pending" from "never heard of it"

try:
    subscriptions = json.load(open(SUBS_FILE))
except Exception:
    subscriptions = {}

def save_subscriptions():
    try:
        tmp = SUBS_FILE + ".tmp"
        with open(tmp, "w") as f:
            json.dump(subscriptions, f)
        os.replace(tmp, SUBS_FILE)
    except Exception:
        pass

def dev(uid):
    return devices.setdefault(uid, {"name": "", "last_seen": 0, "events": [],
                                    "event_seq": 0, "commands": [],
                                    "types": list(subscriptions.get(uid, DEFAULT_TYPES)),
                                    "poll_gen": 0, "types_gen": 0})

def expire_locked(d):
    now = time.time()
    keep = []
    for c in d["commands"]:
        if now - c["queued_at"] > COMMAND_TTL_SEC:
            if c.get("delivered_at"):
                r = {"id": c["id"], "expired": True, "delivered": True, "status": 0,
                     "error": "handed to the phone %d s after it was sent, but no result "
                              "came back within %d s. Whether it ran is unknown; the "
                              "phone's /log shows what it did."
                              % (c["delivered_at"] - c["queued_at"], COMMAND_TTL_SEC)}
            else:
                r = {"id": c["id"], "expired": True, "delivered": False, "status": 0,
                     "error": "not delivered: the phone did not connect within %d s. "
                              "It was not run." % COMMAND_TTL_SEC}
            results[c["id"]] = (time.time(), r)
        else:
            keep.append(c)
    d["commands"] = keep

def purge_results_locked():
    now = time.time()
    for rid in [k for k, (ts, _) in results.items() if now - ts > RESULT_TTL_SEC]:
        del results[rid]
    for cid in [k for k, ts in issued.items()
                if now - ts > COMMAND_TTL_SEC + RESULT_TTL_SEC]:
        del issued[cid]

class H(http.server.BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass
    def auth(self, q):
        given = self.headers.get("X-Relay-Key") or q.get("key", [""])[0]
        return hmac.compare_digest(given, SECRET)
    def send_json(self, obj, code=200):
        body = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)
    def read_json(self):
        n = int(self.headers.get("Content-Length", 0))
        if n > MAX_BODY_BYTES:
            raise ValueError("body too large")
        return json.loads(self.rfile.read(n) or b"{}")
    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        q = urllib.parse.parse_qs(u.query)
        if not self.auth(q):
            return self.send_json({"ok": False, "error": "auth"}, 401)
        if u.path == "/relay/devices":
            with lock:
                return self.send_json({k: {"name": v["name"],
                    "last_seen": v["last_seen"], "queued": len(v["commands"]),
                    "events": len(v["events"]), "types": v["types"]}
                    for k, v in devices.items()})
        if u.path == "/relay/events":
            uid = q.get("device", [""])[0]
            try:
                since = int(float(q.get("since", ["0"])[0]))
                wait = min(float(q.get("wait", ["0"])[0]), 120)
            except ValueError:
                return self.send_json({"ok": False, "error": "bad_parameter",
                                       "message": "since and wait are numbers"}, 400)
            deadline = time.time() + wait
            if not uid:
                return self.send_json({"ok": False, "error": "device required"}, 400)
            with cond:
                d = dev(uid)
                if since > d["event_seq"]:
                    # 中継再起動で番号が戻った。待たずに返して再同期させる
                    return self.send_json({"events": [], "lastSeq": d["event_seq"],
                                           "bootId": BOOT_ID, "reset": True})
                while d["event_seq"] <= since and time.time() < deadline:
                    cond.wait(timeout=max(0.1, deadline - time.time()))
                evs = [e for e in d["events"] if e.get("_seq", 0) > since]
                # oldest first, 100 per call; lastSeq is the last one returned so
                # the next call continues from there instead of skipping the rest
                page = evs[:100]
                return self.send_json({"events": page,
                                       "lastSeq": page[-1]["_seq"] if page else d["event_seq"],
                                       "more": len(evs) > len(page),
                                       "bootId": BOOT_ID})
        if u.path == "/relay/result":
            rid = q.get("id", [""])[0]
            try:
                wait = min(float(q.get("wait", ["60"])[0]), 120)
            except ValueError:
                return self.send_json({"ok": False, "error": "bad_parameter",
                                       "message": "wait is a number"}, 400)
            deadline = time.time() + wait
            with cond:
                for d in devices.values():
                    expire_locked(d)
                purge_results_locked()
                if rid not in results and rid not in issued:
                    return self.send_json({
                        "unknown_id": True, "id": rid,
                        "note": "This relay has no record of this id: it was never issued "
                                "here, or the relay restarted, or the result is older than "
                                "%d s. Waiting will not produce a result. If it was a "
                                "command, the phone's /log shows whether it ran."
                                % RESULT_TTL_SEC})
                while rid not in results and time.time() < deadline:
                    cond.wait(timeout=max(0.1, deadline - time.time()))
                    for d in devices.values():
                        expire_locked(d)
                if rid in results:
                    # kept until RESULT_TTL_SEC so a reader whose connection
                    # dropped can read it again
                    return self.send_json(results[rid][1])
            return self.send_json({"pending": True, "id": rid})
        self.send_json({"ok": False, "error": "not_found"}, 404)
    def do_POST(self):
        u = urllib.parse.urlparse(self.path)
        q = urllib.parse.parse_qs(u.query)
        if not self.auth(q):
            return self.send_json({"ok": False, "error": "auth"}, 401)
        try:
            body = self.read_json()
        except Exception:
            return self.send_json({"ok": False, "error": "bad_json"}, 400)
        if not isinstance(body, dict):
            return self.send_json({"ok": False, "error": "bad_json",
                                   "message": "the body is a JSON object"}, 400)
        if u.path == "/relay/poll":
            uid = q.get("device", [body.get("device", "")])[0]
            if not uid:
                return self.send_json({"ok": False, "error": "device required"}, 400)
            try:
                wait = min(float(q.get("wait", ["600"])[0]), 900)
            except ValueError:
                wait = 600
            deadline = time.time() + wait
            with cond:
                d = dev(uid)
                d["name"] = q.get("name", [body.get("name", d["name"])])[0]
                d["last_seen"] = time.time()
                d["poll_gen"] += 1
                gen = d["poll_gen"]
                types_gen = d["types_gen"]
                cond.notify_all()  # supersede older polls
                print(time.strftime("%H:%M:%S"), "poll", d["name"], uid[:8], flush=True)
                while True:
                    expire_locked(d)
                    if gen != d["poll_gen"]:
                        return self.send_json({"commands": [],
                                               "eventTypes": list(d["types"]),
                                               "superseded": True})
                    if d["commands"] or d["types_gen"] != types_gen \
                            or time.time() >= deadline:
                        break
                    cond.wait(timeout=max(0.1, min(30, deadline - time.time())))
                    d["last_seen"] = time.time()
                # hand out copies; originals stay until result arrives.
                # Stop before the response would be more than the phone can read.
                cmds, total = [], 0
                for c in d["commands"]:
                    if cmds and total + c["size"] > PHONE_MAX_BYTES:
                        break
                    cmds.append({k: v for k, v in c.items()
                                 if k not in ("queued_at", "size", "delivered_at")})
                    total += c["size"]
                    c.setdefault("delivered_at", time.time())
                types = list(d["types"])
            return self.send_json({"commands": cmds, "eventTypes": types})
        if u.path == "/relay/event":
            with cond:
                d = dev(body.get("device", ""))
                d["name"] = body.get("name", d["name"])
                d["last_seen"] = time.time()
                for e in body.get("events") or []:
                    d["event_seq"] += 1
                    e["_seq"] = d["event_seq"]
                    d["events"].append(e)
                    print(time.strftime("%H:%M:%S"), "event", d["name"],
                          e.get("type"), flush=True)
                d["events"] = d["events"][-500:]
                cond.notify_all()
            return self.send_json({"ok": True})
        if u.path == "/relay/result":
            with cond:
                rid = body.get("id", "")
                if not (body.get("unknown") and rid in results
                        and not results[rid][1].get("unknown")):
                    results[rid] = (time.time(), body)
                    d = dev(body.get("device", ""))
                    d["commands"] = [c for c in d["commands"]
                                     if c["id"] != body.get("id")]
                    print(time.strftime("%H:%M:%S"), "result", body.get("name"),
                          body.get("status"), flush=True)
                    cond.notify_all()
            return self.send_json({"ok": True})
        if u.path == "/relay/command":
            uid = q.get("device", [""])[0]
            if not uid:
                return self.send_json({"ok": False, "error": "device required"}, 400)
            cid = uuid.uuid4().hex[:12]
            with cond:
                cmd = {"id": cid, "method": body.get("method", "GET"),
                       "path": body.get("path", "/ping"),
                       "body": body.get("body", ""),
                       "contentType": body.get("contentType", "application/json"),
                       "queued_at": time.time()}
                if body.get("bodyB64") is not None:
                    cmd["bodyB64"] = body["bodyB64"]
                cmd["size"] = len(json.dumps(cmd))
                if cmd["size"] > PHONE_MAX_BYTES:
                    return self.send_json({
                        "ok": False, "error": "too_large",
                        "message": "This command is %.1f MB as it would be sent to the phone. "
                                   "The phone reads at most %d MB per relay message, so it "
                                   "could never be delivered; it was not queued. /upload "
                                   "accepts a file in parts (offset)."
                                   % (cmd["size"] / 1048576.0, PHONE_MAX_BYTES // 1048576)}, 413)
                issued[cid] = time.time()
                dev(uid)["commands"].append(cmd)
                print(time.strftime("%H:%M:%S"), "command",
                      dev(uid)["name"] or uid[:8], body.get("path"), flush=True)
                cond.notify_all()
            return self.send_json({"id": cid})
        if u.path == "/relay/subscribe":
            uid = q.get("device", [""])[0]
            if not uid:
                return self.send_json({"ok": False, "error": "device required"}, 400)
            with cond:
                d = dev(uid)
                types = body.get("types")
                d["types"] = list(types) if isinstance(types, list) else []
                subscriptions[uid] = list(d["types"])
                save_subscriptions()
                d["types_gen"] += 1
                cond.notify_all()  # waiting poll returns at once with new types
            return self.send_json({"ok": True, "types": d["types"]})
        self.send_json({"ok": False, "error": "not_found"}, 404)

if __name__ == "__main__":
    port = int(os.environ.get("RELAY_PORT", "8898"))
    http.server.ThreadingHTTPServer(("127.0.0.1", port), H).serve_forever()
