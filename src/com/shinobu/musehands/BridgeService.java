package com.shinobu.musehands;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class BridgeService extends AccessibilityService implements ScriptEngine.Host {
    public static BridgeService instance;
    private ServerSocket server;
    private Thread serverThread;
    private volatile boolean running;
    private static volatile boolean serverAlive;
    private volatile long lastEnsureCheck = 0L;
    public static final int PORT = 8767;

    // QoS1＋ID: id付きコマンドの結果キャッシュ（直近100件）。同じIDの再送は実行せず前回結果を返す。
    private static final int CMD_CACHE_MAX = 100;
    private static final int CMD_CACHE_MAX_BYTES = 2 * 1024 * 1024;
    private static final LinkedHashMap<String, byte[]> cmdCache =
            new LinkedHashMap<String, byte[]>(CMD_CACHE_MAX, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, byte[]> e) {
                    return size() > CMD_CACHE_MAX;
                }
            };

    /** 端末の自己紹介名。未設定ならモデル名。複数端末で誰か分かるように。 */
    public static String deviceName(Context c) {
        String n = c.getSharedPreferences("abridge", MODE_PRIVATE)
                .getString("device_name", "");
        return n.isEmpty() ? Build.MODEL : n;
    }
    /** 安定した端末UID（自動生成）。名前は表示用、識別はこれ。 */
    public static String deviceUid(Context c) {
        SharedPreferences p = c.getSharedPreferences("abridge", MODE_PRIVATE);
        String uid = p.getString("device_uid", "");
        if (uid.isEmpty()) {
            uid = java.util.UUID.randomUUID().toString();
            p.edit().putString("device_uid", uid).apply();
        }
        return uid;
    }
    public static String token(Context c) {
        SharedPreferences p = c.getSharedPreferences("abridge", MODE_PRIVATE);
        String t = p.getString("token", null);
        if (t == null) {
            t = UUID.randomUUID().toString().replace("-", "");
            p.edit().putString("token", t).apply();
        }
        return t;
    }

    public static void postServiceState(Context c, String service, boolean enabled) {
        try {
            JSONObject o = new JSONObject();
            o.put("service", service);
            o.put("enabled", enabled);
            o.put("device", deviceName(c));
            o.put("deviceUid", deviceUid(c));
            EventQueue.post("service_state", o);
            ExecLog.ensure(c);
            java.util.Map<String,String> params = new java.util.HashMap<>();
            params.put("service", service);
            ExecLog.record(null, "service_state", params,
                    service + (enabled ? " enabled" : " disabled"));
        } catch (Exception ignored) {}
    }

    @Override public void onServiceConnected() {
        instance = this;
        postServiceState(this, "accessibility", true);
        token(this);
        ExecLog.init(this);
        startServer();
        KeepAlive.startAll(this);
        BluetoothReceiver.register(this);
        startStatusEmitter();
    }

    @Override public boolean onUnbind(android.content.Intent intent) {
        if (instance == this) instance = null;
        postServiceState(this, "accessibility", false);
        return super.onUnbind(intent);
    }

    private boolean statusEmitterStarted = false;
    private android.content.BroadcastReceiver batteryReceiver;
    private int lastBattery = -1;
    private boolean lastCharging = false;
    /** 電池1%変化・充電状態変化をログとstatusイベントへ。見張りは起こさず、
     *  後からログや /events?types=status で最後の状態を確認できる。 */
    private synchronized void startStatusEmitter() {
        if (statusEmitterStarted) return;
        statusEmitterStarted = true;
        android.content.BroadcastReceiver r = new android.content.BroadcastReceiver() {
            @Override public void onReceive(Context c, android.content.Intent bat) {
                try {
                    int level = bat.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
                    int scale = bat.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
                    int pct = scale > 0 ? level * 100 / scale : -1;
                    int st = bat.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
                    boolean charging = st == android.os.BatteryManager.BATTERY_STATUS_CHARGING
                            || st == android.os.BatteryManager.BATTERY_STATUS_FULL;
                    if (pct == lastBattery && charging == lastCharging) return;
                    lastBattery = pct; lastCharging = charging;
                    java.util.Map<String,String> params = new java.util.HashMap<>();
                    params.put("battery", String.valueOf(pct));
                    params.put("charging", String.valueOf(charging));
                    ExecLog.record(null, "battery", params, pct + "%" + (charging ? " charging" : ""));
                    EventQueue.post("status", statusJson());
                } catch (Exception ignored) {}
            }
        };
        batteryReceiver = r;
        registerReceiver(r, new android.content.IntentFilter(
                android.content.Intent.ACTION_BATTERY_CHANGED));
    }
    private JSONObject statusJson() throws Exception {
        JSONObject o = new JSONObject();
        android.content.Intent bat = registerReceiver(null,
                new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
        if (bat != null) {
            int level = bat.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
            int scale = bat.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
            o.put("battery", scale > 0 ? level * 100 / scale : -1);
            int st = bat.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
            o.put("charging", st == android.os.BatteryManager.BATTERY_STATUS_CHARGING
                    || st == android.os.BatteryManager.BATTERY_STATUS_FULL);
        }
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        o.put("screenOn", pm != null && pm.isInteractive());
        try { o.put("version", getPackageManager().getPackageInfo(getPackageName(), 0).versionName); }
        catch (Exception e) { o.put("version", "unknown"); }
        o.put("device", deviceName(this)).put("deviceUid", deviceUid(this));
        return o;
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        long now = System.currentTimeMillis();
        if (now - lastEnsureCheck > 60000L) {
            lastEnsureCheck = now;
            startServer();
        }
    }
    @Override public void onInterrupt() {}

    @Override public void onDestroy() {
        running = false;
        if (batteryReceiver != null) {
            try { unregisterReceiver(batteryReceiver); } catch (Exception ignored) {}
            batteryReceiver = null;
            statusEmitterStarted = false;
        }
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        if (instance == this) instance = null;
        super.onDestroy();
    }

    /** 冪等。受付スレッドが生きていれば何もしない。bindは同期区間で行い二重起動を防ぐ。 */
    public synchronized void startServer() {
        if (serverThread != null && serverThread.isAlive()
                && server != null && !server.isClosed()) return;
        final ServerSocket sock;
        try {
            sock = new ServerSocket(PORT);
            sock.setReuseAddress(true);
        } catch (Exception e) {
            running = false;
            serverAlive = false;
            return;
        }
        server = sock;
        running = true;
        serverAlive = true;
        serverThread = new Thread(() -> {
            try {
                while (running) {
                    Socket s = sock.accept();
                    new Thread(() -> handle(s)).start();
                }
            } catch (Exception e) {
                // 受付終了。下のfinallyで必ず閉じる
            } finally {
                running = false;
                serverAlive = false;
                try { sock.close(); } catch (Exception ignored) {}
            }
        }, "abridge-http");
        serverThread.setDaemon(true);
        serverThread.start();
    }

    public static void ensureServer() {
        BridgeService b = instance;
        if (b != null) b.startServer();
    }

    public static boolean isServerRunning() {
        return serverAlive;
    }

    private boolean allowedIp(String ip) {
        if (ip == null) return false;
        if (ip.startsWith("127.") || ip.equals("::1")) return true;
        // Tailscale CGNAT 100.64.0.0/10
        if (ip.startsWith("100.")) {
            try {
                int second = Integer.parseInt(ip.split("\\.")[1]);
                return second >= 64 && second <= 127;
            } catch (Exception e) { return false; }
        }
        return false;
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(15000);
            String ip = s.getInetAddress().getHostAddress();
            BufferedInputStream in = new BufferedInputStream(s.getInputStream());
            String headText = readHeaders(in);
            if (headText == null) { s.close(); return; }
            String[] lines = headText.split("\r?\n");
            if (lines.length == 0) { s.close(); return; }
            String[] parts = lines[0].split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String target = parts.length > 1 ? parts[1] : "/";
            Map<String,String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int idx = lines[i].indexOf(':');
                if (idx > 0) headers.put(lines[i].substring(0, idx).trim().toLowerCase(),
                        lines[i].substring(idx + 1).trim());
            }
            String path = target;
            Map<String,String> q = new HashMap<>();
            boolean badQuery = false;
            int qi = target.indexOf('?');
            if (qi >= 0) {
                path = target.substring(0, qi);
                for (String kv : target.substring(qi + 1).split("&")) {
                    int eq = kv.indexOf('=');
                    // 「100%」のような壊れた %XX は例外になる。応答なしで切らず、後で400を返す
                    try {
                        if (eq > 0) q.put(URLDecoder.decode(kv.substring(0, eq), "UTF-8"),
                                          URLDecoder.decode(kv.substring(eq + 1), "UTF-8"));
                    } catch (IllegalArgumentException bad) { badQuery = true; }
                }
            }
            OutputStream out = s.getOutputStream();
            if (!allowedIp(ip)) { send(out, 403, "text/plain", "forbidden ip".getBytes(StandardCharsets.UTF_8)); s.close(); return; }
            String tok = q.getOrDefault("token", headers.getOrDefault("x-token", ""));
            if (!path.equals("/ping") && !tok.equals(token(this))) {
                send(out, 401, "text/plain", "bad token".getBytes(StandardCharsets.UTF_8)); s.close(); return;
            }
            if (badQuery) {
                sendJson(out, 400, new JSONObject().put("ok", false).put("error", "bad_query")
                        .put("message", "A % in the query is not followed by two hex digits; nothing was done. "
                                + "Write % as %25 and + as %2B (a bare + is read as a space)."));
                s.close();
                return;
            }
            long contentLength = -1;
            if (headers.containsKey("content-length")) {
                try { contentLength = Long.parseLong(headers.get("content-length")); }
                catch (Exception e) { contentLength = -2; }
            }
            boolean chunked = headers.getOrDefault("transfer-encoding", "")
                    .toLowerCase().contains("chunked");
            if (path.equals("/upload") || path.equals("/download")) s.setSoTimeout(120000);

            String cmdId = q.get("id");
            boolean loggable = !path.equals("/ping") && !path.equals("/events")
                    && !path.equals("/log") && !path.equals("/info")
                    && !path.equals("/manual") && !path.equals("/guide")
                    && !path.equals("/dev-rules") && !path.equals("/rules")
                    && !path.startsWith("/reference") && !path.startsWith("/guide");
            String logId = (cmdId != null && !cmdId.isEmpty()) ? cmdId : ExecLog.nextAutoId();

            // /download は大きな応答をバッファしないため直書きし、ID重複排除の対象外にする
            if (path.equals("/download")) {
                String result = "ok";
                try { result = routeDownload(method, q, out); }
                catch (Exception e) { result = "error"; }
                finally { ExecLog.record(logId, path, q, result); }
                s.close();
                return;
            }

            if (cmdId != null && !cmdId.isEmpty() && !path.equals("/events")) {
                // 同じIDの同時再送でも二重実行しないよう、実行〜キャッシュを直列化する
                synchronized (cmdCache) {
                    byte[] cached = cmdCache.get(cmdId);
                    if (cached != null) {
                        drainBody(in, contentLength);
                        if (loggable) ExecLog.record(logId, path, q, "duplicate");
                        out.write(cached);
                        out.flush();
                    } else {
                        maybeSend100Continue(headers, path, contentLength, chunked, out);
                        byte[] requestBody = null;
                        if ((path.equals("/script") || path.equals("/waiver")) && contentLength > 0 && contentLength <= 1048576) {
                            requestBody = readBody(in, contentLength);
                        } else if (!path.equals("/upload") && contentLength > 0 && contentLength <= 1048576) drainBody(in, contentLength);
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        String result = "ok";
                        try { route(method, path, q, headers, in, contentLength, chunked, bos, requestBody); result = resultOf(bos); }
                        catch (Exception e) { result = "error"; writeErrorIfEmpty(bos, e); }
                        finally { if (loggable) ExecLog.record(logId, path, q, result); }
                        byte[] resp = bos.toByteArray();
                        if (resp.length <= CMD_CACHE_MAX_BYTES) cmdCache.put(cmdId, resp);
                        out.write(resp);
                        out.flush();
                    }
                }
            } else if (loggable) {
                maybeSend100Continue(headers, path, contentLength, chunked, out);
                byte[] requestBody = null;
                if ((path.equals("/script") || path.equals("/waiver")) && contentLength > 0 && contentLength <= 1048576) {
                    requestBody = readBody(in, contentLength);
                } else if (!path.equals("/upload") && contentLength > 0 && contentLength <= 1048576) drainBody(in, contentLength);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                String result = "ok";
                try { route(method, path, q, headers, in, contentLength, chunked, bos, requestBody); result = resultOf(bos); }
                catch (Exception e) { result = "error"; writeErrorIfEmpty(bos, e); }
                finally { ExecLog.record(logId, path, q, result); }
                out.write(bos.toByteArray());
                out.flush();
            } else {
                try { route(method, path, q, headers, in, contentLength, chunked, out, null); }
                catch (Exception e) {
                    try { sendError(out, 500, "internal_error"); } catch (Exception ignored) {}
                }
            }
            s.close();
        } catch (Exception e) {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    /** ヘッダ終端までを生バイトで読む。body を先読みして壊さないため BufferedReader は使わない。 */
    private String readHeaders(BufferedInputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) >= 0) {
            bos.write(b);
            if (bos.size() > 65536) return null;
            byte[] a = bos.toByteArray();
            int n = a.length;
            boolean crlfEnd = n >= 4 && a[n-4] == '\r' && a[n-3] == '\n' && a[n-2] == '\r' && a[n-1] == '\n';
            boolean lfEnd = n >= 2 && a[n-2] == '\n' && a[n-1] == '\n';
            if (crlfEnd || lfEnd) break;
        }
        if (bos.size() == 0) return null;
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private void drainBody(InputStream in, long contentLength) {
        if (contentLength <= 0 || contentLength > FileStore.MAX_UPLOAD_BYTES) return;
        try {
            byte[] buf = new byte[8192];
            long remaining = contentLength;
            while (remaining > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                if (n < 0) break;
                remaining -= n;
            }
        } catch (Exception ignored) {}
    }

    private byte[] readBody(InputStream in, long contentLength) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long remaining = contentLength;
        while (remaining > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n < 0) break;
            bos.write(buf, 0, n);
            remaining -= n;
        }
        return bos.toByteArray();
    }

    private void maybeSend100Continue(Map<String,String> headers, String path,
                                      long contentLength, boolean chunked,
                                      OutputStream out) throws Exception {
        String expect = headers.getOrDefault("expect", "").toLowerCase();
        if (!expect.contains("100-continue")) return;
        // 拒否が確定している場合は最終応答を直接返すため 100 は送らない
        if (path.equals("/upload") && (chunked || contentLength < 0
                || contentLength > FileStore.MAX_UPLOAD_BYTES)) return;
        out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private void writeErrorIfEmpty(ByteArrayOutputStream bos, Exception e) {
        if (bos.size() > 0) return;
        try {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", "internal_error");
            o.put("message", String.valueOf(e.getMessage()));
            sendJson(bos, 500, o);
        } catch (Exception ignored) {}
    }

    private void send(OutputStream out, int code, String type, byte[] body) throws Exception {
        String head = "HTTP/1.1 " + code + " OK\r\nContent-Type: " + type +
            "\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }
    private void sendJson(OutputStream out, JSONObject o) throws Exception {
        sendJson(out, 200, o);
    }
    private void sendJson(OutputStream out, int code, JSONObject o) throws Exception {
        send(out, code, "application/json; charset=utf-8", o.toString().getBytes(StandardCharsets.UTF_8));
    }
    private void sendError(OutputStream out, int code, String error) throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", false);
        o.put("error", error);
        sendJson(out, code, o);
    }
    private static final ThreadLocal<String> currentPath = new ThreadLocal<>();
    private static final java.util.concurrent.atomic.AtomicInteger commandCount =
            new java.util.concurrent.atomic.AtomicInteger();
    private JSONObject ok(boolean v) throws Exception {
        JSONObject o = new JSONObject().put("ok", v);
        // 注意書きは、その操作が行われたときの事実。行われなかったときは付けない
        String note = v ? riskNote(currentPath.get()) : null;
        // 定期的にルールを読み直させる。古い文脈へ追いやられた決まりを手元へ戻す仕組みで、
        // ほかの注意書き（事実を渡すだけ）と違い、これは必須。
        int n = commandCount.incrementAndGet();
        if (n % 50 == 0) {
            String remind = "Required: reread GET /rules now. Rules read long ago fade from context.";
            note = note == null ? remind : note + " " + remind;
        }
        if (note != null) o.put("note", note);
        return o;
    }
    /** リスクのあるコマンドの応答に自然文の注意書きを添える。
     *  インジェクションで操られていても、ここで一度止まれるように。 */
    private static String riskNote(String path) {
        if (path == null) return null;
        switch (path) {
            case "/install":
                return "The installer changes the apps on this device. After a self-update, some OS versions turn accessibility off and it has to be enabled again. While accessibility is off, direct connections get no answer.";
            case "/share":
                return "Confirming on the next screen sends this content outside the phone.";
            case "/type":
                return "Typed text leaves the phone once a message is sent or a form is submitted.";
            case "/script":
                return "A trigger script runs unattended every time its condition matches, until it is disabled or deleted.";
            case "/script/delete":
                return "Registering the returned content again restores a deleted script.";
            default:
                return null;
        }
    }

    private void route(String method, String path, Map<String,String> q,
                       Map<String,String> headers, InputStream body,
                       long contentLength, boolean chunked,
                       OutputStream out, byte[] requestBody) throws Exception {
        currentPath.set(path);
        switch (path) {
            case "/ping": sendJson(out, ok(true).put("service","musehands").put("device", deviceName(this)).put("deviceUid", deviceUid(this))); break;
            case "/tree": sendJson(out, treeJson()); break;
            case "/texts": send(out,200,"text/plain; charset=utf-8", texts().getBytes(StandardCharsets.UTF_8)); break;
            case "/screenshot": screenshot(out); break;
            case "/tap": sendJson(out, ok(gesture(f(q,"x"),f(q,"y"),f(q,"x"),f(q,"y"),60))); break;
            case "/longtap": sendJson(out, ok(gesture(f(q,"x"),f(q,"y"),f(q,"x"),f(q,"y"),700))); break;
            case "/swipe": sendJson(out, ok(gesture(f(q,"x1"),f(q,"y1"),f(q,"x2"),f(q,"y2"),
                    q.containsKey("dur")?Long.parseLong(q.get("dur")):300))); break;
            case "/taptext":
                // 空の文字はどの要素にも「含まれる」ので、最初に見つかった要素を押してしまう
                if (q.getOrDefault("text", "").isEmpty()) {
                    sendJson(out, 400, new JSONObject().put("ok", false).put("error", "text_required")
                            .put("message", "text is empty; nothing was tapped."));
                    break;
                }
                sendJson(out, ok(tapTextInternal(q.get("text"), q.containsKey("long")))); break;
            case "/global": sendJson(out, ok(globalInternal(q.getOrDefault("action","")))); break;
            case "/launch": sendJson(out, ok(launchInternal(q.getOrDefault("pkg","")))); break;
            case "/intent": sendJson(out, intentResult(q)); break;
            case "/type": sendJson(out, ok(typeInternal(q.getOrDefault("text","")))); break;
            case "/wake": wakeInternal(); sendJson(out, ok(true)); break;
            case "/keepawake": {
                long sec = parseLong(q.get("sec"), 600);
                keepAwake(sec);
                sendJson(out, ok(true).put("sec", Math.min(Math.max(sec, 1), 3600)));
                break;
            }
            case "/releaseawake": releaseAwake(); sendJson(out, ok(true)); break;
            case "/notifications": sendJson(out, new JSONObject().put("items", NotifService.dump())); break;
            case "/events": sendJson(out, EventQueue.awaitSince(
                    parseLong(q.get("since"), 0), parseLong(q.get("wait"), 0),
                    parseTypes(q.get("types")))); break;
            case "/log": sendJson(out, ok(true)
                    .put("startedAt", ExecLog.startedAt)
                    .put("count", ExecLog.count())
                    .put("entries", ExecLog.recent(
                            (int) Math.min(parseLong(q.get("limit"), 50), ExecLog.MAX_PER_READ),
                            parseLong(q.get("before"), 0)))); break;
            case "/info": sendJson(out, info()); break;
            case "/relay": {
                String url = q.getOrDefault("url", "").trim();
                SharedPreferences rp = KeepAlive.prefs(this);
                if (!url.isEmpty() && !url.contains("/relay/poll")) {
                    sendJson(out, 400, new JSONObject().put("ok", false).put("error", "relay_url_form")
                            .put("message", "The relay URL has the form https://<host>/relay/poll?key=<key>; "
                                    + "this one has no /relay/poll. Nothing was changed."));
                    break;
                }
                boolean wasOn = rp.getBoolean(KeepAlive.KEY_RELAY_ENABLED, false);
                // url だけ、enabled だけ、どちらでも変えられる。url を渡して enabled が無ければオンにする
                if (!url.isEmpty() || q.containsKey("enabled")) {
                    SharedPreferences.Editor ed = rp.edit();
                    if (!url.isEmpty()) ed.putString(KeepAlive.KEY_RELAY_URL, url);
                    ed.putBoolean(KeepAlive.KEY_RELAY_ENABLED, !"0".equals(q.getOrDefault("enabled", "1")));
                    ed.apply();
                    RelayPoller.refresh(this);
                }
                boolean nowOn = rp.getBoolean(KeepAlive.KEY_RELAY_ENABLED, false);
                boolean urlSet = !rp.getString(KeepAlive.KEY_RELAY_URL, "").isEmpty();
                JSONObject ro = ok(true).put("relayEnabled", nowOn).put("relayUrlSet", urlSet);
                if (wasOn && !nowOn) ro.put("note", "Relay is off. If this command came through the relay, "
                        + "nothing more will arrive that way.");
                else if (nowOn && !urlSet) ro.put("note", "Relay is on but no URL is set, so nothing connects.");
                sendJson(out, ro);
                break;
            }
            case "/device": {
                String n = q.getOrDefault("name", "").trim();
                if (!n.isEmpty()) getSharedPreferences("abridge", MODE_PRIVATE)
                        .edit().putString("device_name", n).apply();
                sendJson(out, ok(true).put("device", deviceName(this)).put("deviceUid", deviceUid(this)));
                break;
            }
            case "/manual": sendJson(out, Manual.index(this)); break;
            case "/guide":
                send(out, 200, "text/markdown; charset=utf-8",
                        Manual.read(this, "GUIDE_EN.md").getBytes(StandardCharsets.UTF_8));
                break;
            case "/dev-rules":
                send(out, 200, "text/markdown; charset=utf-8",
                        Manual.read(this, "DEV_RULES.md").getBytes(StandardCharsets.UTF_8));
                break;
            case "/reference":
                send(out, 200, "text/markdown; charset=utf-8",
                        Manual.read(this, "REFERENCE_EN.md").getBytes(StandardCharsets.UTF_8));
                break;
            case "/rules":
                send(out, 200, "text/markdown; charset=utf-8",
                        Manual.read(this, "RULES_EN.md").getBytes(StandardCharsets.UTF_8));
                break;
            case "/upload": upload(method, q, headers, body, contentLength, chunked, out); break;
            case "/files": files(method, q, out); break;
            case "/fileuri": fileUri(method, q, out); break;
            case "/share": share(method, q, out); break;
            case "/install": install(method, q, out); break;
            case "/waivers":
                sendJson(out, ok(true).put("waivers", Waivers.list(this))
                        .put("note", "Standing permissions the owner granted. "
                                + "Each one covers only the scope written in it. "
                                + "If one is revoked you get a waiver_revoked event."));
                break;
            case "/waiver": {
                if (requestBody == null) { sendError(out, 400, "body_required"); break; }
                JSONObject w = new JSONObject(new String(requestBody, StandardCharsets.UTF_8));
                String scope = w.optString("scope");
                if (scope.isEmpty()) { sendError(out, 400, "scope_required"); break; }
                sendJson(out, ok(true).put("waiver", Waivers.add(this, scope, w.optString("note")))
                        .put("note", "Recorded. The owner can revoke this in the app; "
                                + "you will be notified by a waiver_revoked event."));
                break;
            }
            case "/waiver/delete":
                sendJson(out, ok(Waivers.revoke(this, q.getOrDefault("scope", ""), "api")));
                break;
            case "/scripts":
                ScriptEngine.init(this, this);
                sendJson(out, ok(true).put("scripts", ScriptEngine.list()).put("state", ScriptEngine.state()));
                break;
            case "/script": {
                ScriptEngine.init(this, this);
                if (requestBody == null) { sendError(out, 400, "body_required"); break; }
                JSONObject script = new JSONObject(new String(requestBody, StandardCharsets.UTF_8));
                String wasOff = ScriptEngine.offNote(script.optInt("uid", 0));
                JSONObject saved = ScriptEngine.upsert(script);
                JSONObject o = ok(true).put("script", saved);
                String off = ScriptEngine.offNote(saved.optInt("uid"));
                if (off != null) o.put("note", (o.optString("note") + " " + off
                        + " Registering it again did not turn it on.").trim());
                else if (wasOff != null) o.put("note", (o.optString("note") + " " + wasOff
                        + " It is on again now.").trim());
                sendJson(out, o);
                break;
            }
            case "/script/run": {
                ScriptEngine.init(this, this);
                String runErr = ScriptEngine.run((int) parseLong(q.get("uid"), 0), null);
                JSONObject o = ok(runErr == null);
                if (runErr != null) o.put("error", runErr);
                sendJson(out, o);
                break;
            }
            case "/script/stop":
                ScriptEngine.init(this, this);
                sendJson(out, ok(ScriptEngine.stop((int) parseLong(q.get("uid"), 0))));
                break;
            case "/script/delete": {
                ScriptEngine.init(this, this);
                JSONObject deleted = ScriptEngine.delete((int) parseLong(q.get("uid"), 0));
                JSONObject o = ok(deleted != null);
                if (deleted != null) o.put("deleted", deleted);
                sendJson(out, o);
                break;
            }
            case "/script/enable": {
                ScriptEngine.init(this, this);
                int enUid = (int) parseLong(q.get("uid"), 0);
                boolean en = !"0".equals(q.getOrDefault("enabled", "1"));
                // オンにする前の事実（本人が止めていたか）を、応答に添える
                String was = en ? ScriptEngine.offNote(enUid) : null;
                JSONObject o = ok(ScriptEngine.setEnabled(enUid, en));
                if (was != null && o.optBoolean("ok")) o.put("note", was + " It is on again now.");
                sendJson(out, o);
                break;
            }
            default:
                if (path.startsWith("/reference/")) {
                    String name = java.net.URLDecoder.decode(
                            path.substring("/reference/".length()), "UTF-8");
                    String refMd = Manual.read(this, "REFERENCE_EN.md");
                    String sec = name.equals("list") ? Manual.commandList(refMd)
                            : Manual.entry(refMd, name);
                    if (sec == null) sec = Manual.section(refMd, name);
                    if (sec == null) {
                        sendError(out, 404, "section_not_found: " + name
                                + "（/manual の sections を確認）");
                    } else {
                        send(out, 200, "text/markdown; charset=utf-8",
                                sec.getBytes(StandardCharsets.UTF_8));
                    }
                } else if (path.startsWith("/guide/")) {
                    String name = java.net.URLDecoder.decode(
                            path.substring("/guide/".length()), "UTF-8");
                    String sec = Manual.section(Manual.read(this, "GUIDE_EN.md"), name);
                    if (sec == null) {
                        sendError(out, 404, "section_not_found: " + name
                                + "（/manual の sections を確認）");
                    } else {
                        send(out, 200, "text/markdown; charset=utf-8",
                                sec.getBytes(StandardCharsets.UTF_8));
                    }
                } else {
                    send(out,404,"text/plain","not found".getBytes(StandardCharsets.UTF_8));
                }
        }
    }

    // ---- ファイル転送 ----

    private String destOf(Map<String,String> q, String def) {
        return q.getOrDefault("dest", def);
    }

    private void upload(String method, Map<String,String> q, Map<String,String> headers,
                        InputStream body, long contentLength, boolean chunked,
                        OutputStream out) throws Exception {
        // Expect: 100-continue のクライアントはまだbodyを送っていないので読み捨てない。
        // そうでない場合は、エラー応答がRSTで消えないよう上限内のbodyを読み捨てる。
        boolean expectContinue = headers.getOrDefault("expect", "").toLowerCase().contains("100-continue");
        java.util.function.Supplier<Boolean> drain = () -> {
            if (!expectContinue && contentLength > 0
                    && contentLength <= FileStore.MAX_UPLOAD_BYTES) drainBody(body, contentLength);
            return true;
        };
        if (!method.equals("POST")) { drain.get(); sendError(out, 405, "method_not_allowed"); return; }
        String name = FileStore.validateName(q.get("name"));
        String dest = destOf(q, FileStore.DEST_DOWNLOADS);
        if (name == null) { drain.get(); sendError(out, 400, "invalid_name"); return; }
        if (!FileStore.isValidDest(dest)) { drain.get(); sendError(out, 400, "invalid_dest"); return; }
        if (chunked) { drain.get(); sendError(out, 501, "chunked_not_supported"); return; }
        if (contentLength < 0) { drain.get(); sendError(out, 411, "content_length_required"); return; }
        if (contentLength > FileStore.MAX_UPLOAD_BYTES) { sendError(out, 413, "too_large"); return; }
        if (q.containsKey("offset")) {
            uploadPart(q, name, dest, body, contentLength, drain, out);
            return;
        }
        try {
            FileStore.UploadResult r = FileStore.upload(this, dest, name, body, contentLength);
            JSONObject o = r.entry.toJson();
            o.put("ok", true);
            o.put("sha256", r.sha256);
            sendJson(out, o);
        } catch (Exception e) {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", "upload_failed");
            o.put("message", String.valueOf(e.getMessage()));
            sendJson(out, 500, o);
        }
    }

    /** 分けて送られてきた1回分。offset と total は呼ぶ側が毎回付ける。 */
    private void uploadPart(Map<String,String> q, String name, String dest, InputStream body,
                            long contentLength, java.util.function.Supplier<Boolean> drain,
                            OutputStream out) throws Exception {
        long offset = parseLong(q.get("offset"), -1);
        long total = parseLong(q.get("total"), -1);
        if (offset < 0 || total <= 0) {
            drain.get();
            sendJson(out, 400, new JSONObject().put("ok", false).put("error", "offset_total_required")
                    .put("message", "A part needs offset (bytes sent before this part, 0 for the first) "
                            + "and total (size of the whole file). Nothing was written."));
            return;
        }
        if (total > FileStore.MAX_UPLOAD_BYTES) {
            drain.get();
            sendJson(out, 413, new JSONObject().put("ok", false).put("error", "too_large")
                    .put("message", "total is over " + (FileStore.MAX_UPLOAD_BYTES / 1024 / 1024) + " MB."));
            return;
        }
        try {
            FileStore.PartResult r = FileStore.uploadPart(this, dest, name, body, contentLength, offset, total);
            if (r.offsetMismatch || r.overTotal) {
                drain.get();
                sendJson(out, 409, new JSONObject().put("ok", false)
                        .put("error", r.offsetMismatch ? "offset_mismatch" : "over_total")
                        .put("received", r.received).put("total", total)
                        .put("message", r.offsetMismatch
                                ? "offset is " + offset + " but " + r.received + " bytes have arrived for this file so far. "
                                        + "Nothing was written. The next part starts at " + r.received
                                        + "; offset=0 starts the file over."
                                : "This part would make " + (r.received + contentLength) + " bytes, more than total "
                                        + total + ". Nothing was written."));
                return;
            }
            JSONObject o;
            if (r.done != null) {
                o = r.done.entry.toJson();
                o.put("sha256", r.done.sha256);
            } else {
                o = new JSONObject().put("name", name).put("dest", dest);
            }
            o.put("ok", true).put("complete", r.done != null).put("received", r.received).put("total", total);
            sendJson(out, o);
        } catch (Exception e) {
            sendJson(out, 500, new JSONObject().put("ok", false).put("error", "upload_failed")
                    .put("message", String.valueOf(e.getMessage())));
        }
    }

    private void files(String method, Map<String,String> q, OutputStream out) throws Exception {
        if (!method.equals("GET")) { sendError(out, 405, "method_not_allowed"); return; }
        String dest = destOf(q, FileStore.DEST_DOWNLOADS);
        if (!FileStore.isValidDest(dest)) { sendError(out, 400, "invalid_dest"); return; }
        JSONObject o = ok(true);
        o.put("dest", dest);
        o.put("items", FileStore.list(this, dest));
        sendJson(out, o);
    }

    private void fileUri(String method, Map<String,String> q, OutputStream out) throws Exception {
        if (!method.equals("GET")) { sendError(out, 405, "method_not_allowed"); return; }
        String name = FileStore.validateName(q.get("name"));
        String dest = destOf(q, FileStore.DEST_CACHE);
        if (name == null) { sendError(out, 400, "invalid_name"); return; }
        if (!FileStore.isValidDest(dest)) { sendError(out, 400, "invalid_dest"); return; }
        FileStore.Entry e = FileStore.find(this, dest, name);
        if (e == null) { sendError(out, 404, "not_found"); return; }
        JSONObject o = e.toJson();
        o.put("ok", true);
        sendJson(out, o);
    }

    private void share(String method, Map<String,String> q, OutputStream out) throws Exception {
        if (!method.equals("GET") && !method.equals("POST")) {
            sendError(out, 405, "method_not_allowed"); return;
        }
        String name = FileStore.validateName(q.get("name"));
        String dest = destOf(q, FileStore.DEST_CACHE);
        String action = q.getOrDefault("action", "send");
        if (name == null) { sendError(out, 400, "invalid_name"); return; }
        if (!FileStore.isValidDest(dest)) { sendError(out, 400, "invalid_dest"); return; }
        if (!action.equals("send") && !action.equals("view")) {
            sendError(out, 400, "invalid_action"); return;
        }
        FileStore.Entry e = FileStore.find(this, dest, name);
        if (e == null) { sendError(out, 404, "not_found"); return; }
        String type = q.getOrDefault("type", e.mime);
        Intent intent;
        if (action.equals("send")) {
            intent = new Intent(Intent.ACTION_SEND);
            intent.setType(type);
            intent.putExtra(Intent.EXTRA_STREAM, e.uri);
        } else {
            intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(e.uri, type);
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setClipData(ClipData.newUri(getContentResolver(), name, e.uri));
        if (q.containsKey("pkg")) intent.setPackage(q.get("pkg"));
        try {
            startActivity(intent);
        } catch (Exception ex) {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", "no_activity");
            o.put("message", String.valueOf(ex.getMessage()));
            o.put("uri", e.uri.toString());
            sendJson(out, 400, o);
            return;
        }
        JSONObject o = e.toJson();
        o.put("ok", true);
        o.put("note", riskNote("/share"));
        o.put("action", action);
        o.put("type", type);
        if (q.containsKey("pkg")) o.put("pkg", q.get("pkg"));
        sendJson(out, o);
    }

    private void install(String method, Map<String,String> q, OutputStream out) throws Exception {
        if (!method.equals("GET") && !method.equals("POST")) {
            sendError(out, 405, "method_not_allowed"); return;
        }
        String name = FileStore.validateName(q.get("name"));
        String dest = destOf(q, FileStore.DEST_DOWNLOADS);
        if (name == null) { sendError(out, 400, "invalid_name"); return; }
        if (!FileStore.isValidDest(dest)) { sendError(out, 400, "invalid_dest"); return; }
        JSONObject o = SelfUpdate.install(this, dest, name, "1".equals(q.getOrDefault("allowOther", "0")));
        if (o.optBoolean("ok", false)) o.put("note", riskNote("/install"));
        int code = 200;
        if (!o.optBoolean("ok", false)) {
            String err = o.optString("error", "");
            if (err.equals("not_found")) code = 404;
            else if (err.equals("install_permission_required")) code = 403;
            else code = 400;
        }
        sendJson(out, code, o);
    }

    /** /download 専用。応答をバッファせずストリームする。戻り値は実行ログ用 result。 */
    private String routeDownload(String method, Map<String,String> q, OutputStream out) throws Exception {
        if (!method.equals("GET")) { sendError(out, 405, "method_not_allowed"); return "fail"; }
        String name = FileStore.validateName(q.get("name"));
        String dest = destOf(q, FileStore.DEST_DOWNLOADS);
        if (name == null) { sendError(out, 400, "invalid_name"); return "fail"; }
        if (!FileStore.isValidDest(dest)) { sendError(out, 400, "invalid_dest"); return "fail"; }
        FileStore.DownloadHandle h = FileStore.openDownload(this, dest, name);
        if (h == null) { sendError(out, 404, "not_found"); return "fail"; }
        try (InputStream in = h.stream) {
            // offset / length で、ファイルの一部だけを取り出せる（大きなファイルを分けて運ぶため）
            long offset = parseLong(q.get("offset"), 0);
            long length = parseLong(q.get("length"), -1);
            if (offset < 0 || offset > h.size) {
                sendJson(out, 416, new JSONObject().put("ok", false).put("error", "offset_out_of_range")
                        .put("size", h.size)
                        .put("message", "offset is " + offset + " but the file has " + h.size + " bytes."));
                return "fail";
            }
            long send = h.size - offset;
            if (length >= 0 && length < send) send = length;
            long toSkip = offset;
            while (toSkip > 0) {
                long n = in.skip(toSkip);
                if (n <= 0) { if (in.read() < 0) break; n = 1; }
                toSkip -= n;
            }
            String fallback = h.name.replaceAll("[^A-Za-z0-9._-]", "_");
            String encoded = URLEncoder.encode(h.name, "UTF-8").replace("+", "%20");
            String head = "HTTP/1.1 200 OK\r\nContent-Type: " + h.mime
                    + "\r\nContent-Length: " + send
                    + "\r\nX-Total-Size: " + h.size
                    + "\r\nContent-Disposition: attachment; filename=\"" + fallback
                    + "\"; filename*=UTF-8''" + encoded
                    + "\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.UTF_8));
            byte[] buf = new byte[64 * 1024];
            long left = send;
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                out.write(buf, 0, n);
                left -= n;
            }
            out.flush();
        }
        return "ok";
    }

    /** 応答ボディから成否を判定する（JSONの ok:false やHTTPエラーは fail）。 */
    private static String resultOf(ByteArrayOutputStream bos) {
        try {
            String s = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            if (s.startsWith("HTTP/1.1 4") || s.startsWith("HTTP/1.1 5")) return "fail";
            int i = s.indexOf("\r\n\r\n");
            String body = i >= 0 ? s.substring(i + 4) : s;
            if (body.contains("\"ok\":false")) return "fail";
            return "ok";
        } catch (Exception e) { return "ok"; }
    }

    private float f(Map<String,String> q, String k) { return Float.parseFloat(q.getOrDefault(k,"0")); }

    private static long parseLong(String v, long def) {
        try { return v != null ? Long.parseLong(v) : def; }
        catch (Exception e) { return def; }
    }

    private static java.util.Set<String> parseTypes(String v) {
        if (v == null || v.trim().isEmpty()) return null;
        java.util.Set<String> out = new java.util.HashSet<>();
        for (String t : v.split(",")) {
            String x = t.trim();
            if (!x.isEmpty()) out.add(x);
        }
        return out.isEmpty() ? null : out;
    }

    private JSONObject info() throws Exception {
        JSONObject o = ok(true);
        o.put("sdk", Build.VERSION.SDK_INT);
        o.put("model", Build.MODEL);
        o.put("device", deviceName(this)).put("deviceUid", deviceUid(this));
        AccessibilityNodeInfo root = getRootInActiveWindow();
        o.put("package", root != null ? String.valueOf(root.getPackageName()) : "");
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        o.put("screenOn", pm != null && pm.isInteractive());
        try { o.put("version", getPackageManager().getPackageInfo(getPackageName(), 0).versionName); }
        catch (Exception e) { o.put("version", "unknown"); }
        o.put("startedAt", ExecLog.startedAt);
        o.put("logCount", ExecLog.count());
        o.put("serverRunning", isServerRunning());
        o.put("fgsRunning", KeepAliveService.running);
        o.put("keepaliveEnabled", KeepAliveService.running);
        o.put("lastSelfCheck", KeepAlive.lastSelfCheck(this));
        o.put("relayEnabled", KeepAlive.prefs(this)
                .getBoolean(KeepAlive.KEY_RELAY_ENABLED, false));
        o.put("relay", RelayPoller.status(this));
        o.put("lastEventId", EventQueue.lastId());
        o.put("bootId", EventQueue.bootId());
        o.put("status", statusJson());
        o.put("maxUploadBytes", FileStore.MAX_UPLOAD_BYTES);
        o.put("downloadsPath", "Download/MuseHands");
        return o;
    }

    private JSONObject treeJson() throws Exception {
        JSONObject o = ok(true);
        JSONArray wins = new JSONArray();
        List<AccessibilityWindowInfo> ws = getWindows();
        if (ws != null) for (AccessibilityWindowInfo w : ws) {
            AccessibilityNodeInfo r = w.getRoot();
            if (r != null) wins.put(nodeJson(r, 0));
        }
        if (wins.length() == 0) {
            AccessibilityNodeInfo r = getRootInActiveWindow();
            if (r != null) wins.put(nodeJson(r, 0));
        }
        o.put("windows", wins);
        return o;
    }

    private JSONObject nodeJson(AccessibilityNodeInfo n, int depth) throws Exception {
        JSONObject o = new JSONObject();
        Rect b = new Rect(); n.getBoundsInScreen(b);
        o.put("text", n.getText() != null ? n.getText().toString() : "");
        o.put("desc", n.getContentDescription() != null ? n.getContentDescription().toString() : "");
        o.put("class", n.getClassName() != null ? n.getClassName().toString() : "");
        o.put("id", n.getViewIdResourceName() != null ? n.getViewIdResourceName() : "");
        o.put("pkg", n.getPackageName() != null ? n.getPackageName().toString() : "");
        o.put("bounds", new JSONArray().put(b.left).put(b.top).put(b.right).put(b.bottom));
        o.put("clickable", n.isClickable());
        o.put("enabled", n.isEnabled());
        o.put("focused", n.isFocused());
        if (depth < 25 && n.getChildCount() > 0) {
            JSONArray ch = new JSONArray();
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) ch.put(nodeJson(c, depth+1));
            }
            o.put("children", ch);
        }
        return o;
    }

    private String texts() {
        StringBuilder sb = new StringBuilder();
        List<AccessibilityWindowInfo> ws = getWindows();
        if (ws != null) for (AccessibilityWindowInfo w : ws) {
            AccessibilityNodeInfo r = w.getRoot();
            if (r != null) collectTexts(r, sb);
        }
        if (sb.length() == 0) {
            AccessibilityNodeInfo r = getRootInActiveWindow();
            if (r != null) collectTexts(r, sb);
        }
        return sb.toString();
    }
    private void collectTexts(AccessibilityNodeInfo n, StringBuilder sb) {
        CharSequence t = n.getText();
        CharSequence d = n.getContentDescription();
        if ((t != null && t.length() > 0) || (d != null && d.length() > 0)) {
            Rect b = new Rect(); n.getBoundsInScreen(b);
            sb.append(b.centerX()).append(",").append(b.centerY())
              .append(n.isClickable() ? " [click] " : " ")
              .append(t != null ? t : "").append(d != null ? " <"+d+">" : "").append("\n");
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c != null) collectTexts(c, sb);
        }
    }

    private boolean gesture(float x1,float y1,float x2,float y2,long dur) {
        Path p = new Path(); p.moveTo(x1,y1); p.lineTo(x2,y2);
        GestureDescription g = new GestureDescription.Builder()
            .addStroke(new GestureDescription.StrokeDescription(p, 0, dur)).build();
        final boolean[] result = {false};
        CountDownLatch latch = new CountDownLatch(1);
        boolean sent = dispatchGesture(g, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription gd) { result[0]=true; latch.countDown(); }
            @Override public void onCancelled(GestureDescription gd) { latch.countDown(); }
        }, null);
        if (!sent) return false;
        // ジェスチャーが終わるまで待つ。固定3秒だと、長いスワイプが実行中なのに「失敗」と返る
        try { latch.await(dur + 3000, TimeUnit.MILLISECONDS); } catch (Exception ignored) {}
        return result[0];
    }

    private boolean tapTextInternal(String text, boolean lng) {
        AccessibilityNodeInfo found = findText(getRootInActiveWindow(), text);
        if (found == null) {
            List<AccessibilityWindowInfo> ws = getWindows();
            if (ws != null) for (AccessibilityWindowInfo w : ws) {
                found = findText(w.getRoot(), text);
                if (found != null) break;
            }
        }
        if (found == null) return false;
        AccessibilityNodeInfo n = found;
        while (n != null && !n.isClickable()) n = n.getParent();
        if (n != null && n.performAction(lng ?
                AccessibilityNodeInfo.ACTION_LONG_CLICK : AccessibilityNodeInfo.ACTION_CLICK)) return true;
        Rect b = new Rect(); found.getBoundsInScreen(b);
        return gesture(b.centerX(), b.centerY(), b.centerX(), b.centerY(), lng?700:60);
    }
    private AccessibilityNodeInfo findText(AccessibilityNodeInfo n, String text) {
        if (n == null) return null;
        CharSequence t = n.getText(), d = n.getContentDescription();
        if ((t != null && t.toString().contains(text)) || (d != null && d.toString().contains(text))) return n;
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo r = findText(n.getChild(i), text);
            if (r != null) return r;
        }
        return null;
    }

    private boolean globalInternal(String a) {
        int act;
        switch (a) {
            case "back": act = GLOBAL_ACTION_BACK; break;
            case "home": act = GLOBAL_ACTION_HOME; break;
            case "recents": act = GLOBAL_ACTION_RECENTS; break;
            case "notifications": act = GLOBAL_ACTION_NOTIFICATIONS; break;
            case "quicksettings": act = GLOBAL_ACTION_QUICK_SETTINGS; break;
            case "power": act = GLOBAL_ACTION_POWER_DIALOG; break;
            case "lock": act = GLOBAL_ACTION_LOCK_SCREEN; break;
            case "screenshot": act = GLOBAL_ACTION_TAKE_SCREENSHOT; break;
            default: return false;
        }
        return performGlobalAction(act);
    }

    private boolean launchInternal(String pkg) {
        Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
        if (i == null) return false;
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
        return true;
    }

    private String intentInternal(Map<String,String> q) {
        Intent i = new Intent(q.getOrDefault("action", Intent.ACTION_VIEW));
        if (q.containsKey("data")) i.setData(Uri.parse(q.get("data")));
        if (q.containsKey("pkg")) i.setPackage(q.get("pkg"));
        if (q.containsKey("component")) {
            String[] c = q.get("component").split("/", 2);
            if (c.length == 2) i.setComponent(new ComponentName(c[0], c[1].startsWith(".") ? c[0]+c[1] : c[1]));
        }
        for (Map.Entry<String,String> e : q.entrySet()) {
            if (e.getKey().startsWith("extra_")) i.putExtra(e.getKey().substring(6), e.getValue());
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try { startActivity(i); return "activity"; }
        catch (Exception e) {
            try { sendBroadcast(i); return "broadcast"; } catch (Exception e2) { return "none"; }
        }
    }

    private JSONObject intentResult(Map<String,String> q) throws Exception {
        String how = intentInternal(q);
        JSONObject o = ok("activity".equals(how));
        o.put("deliveredAs", how);
        if ("broadcast".equals(how)) o.put("error",
            "startActivity failed; sent as broadcast instead. Delivery is not confirmed.");
        else if ("none".equals(how)) o.put("error", "intent could not be delivered");
        return o;
    }

    private boolean typeInternal(String text) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        AccessibilityNodeInfo focus = root != null ? root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) : null;
        if (focus != null) {
            Bundle b = new Bundle();
            b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            if (focus.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) return true;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null && focus != null) {
            cm.setPrimaryClip(ClipData.newPlainText("abridge", text));
            return focus.performAction(AccessibilityNodeInfo.ACTION_PASTE);
        }
        return false;
    }

    // ---- ScriptEngine.Host ----
    public boolean tap(float x, float y, boolean lng) { return gesture(x, y, x, y, lng ? 700 : 60); }
    public boolean swipe(float x1, float y1, float x2, float y2, long dur) { return gesture(x1, y1, x2, y2, dur); }
    public boolean tapText(String text, boolean lng) { return tapTextInternal(text, lng); }
    public boolean global(String action) { return globalInternal(action); }
    public boolean launch(String pkg) { return launchInternal(pkg); }
    public String intent(String action, String data, String pkg) {
        Map<String,String> q = new HashMap<>();
        q.put("action", action);
        if (data != null && !data.isEmpty()) q.put("data", data);
        if (pkg != null && !pkg.isEmpty()) q.put("pkg", pkg);
        return intentInternal(q);
    }
    public boolean type(String text) { return typeInternal(text); }
    public void wake() { wakeScreen(this); }
    private static PowerManager.WakeLock keepLock;
    public synchronized void keepAwake(long sec) {
        try {
            releaseAwake();
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            keepLock = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "musehands:keepawake");
            keepLock.setReferenceCounted(false);
            long ms = Math.min(Math.max(sec, 1), 3600) * 1000L;
            keepLock.acquire(ms);
        } catch (Throwable ignored) {}
    }
    public synchronized void releaseAwake() {
        try { if (keepLock != null && keepLock.isHeld()) keepLock.release(); } catch (Throwable ignored) {}
        keepLock = null;
    }
    public String screenTexts() { return texts(); }
    /** 切られた後もスクリプト側に古い参照が残るので、今つながっているかをここで答える。 */
    public boolean ready() { return instance == this; }

    private void wakeInternal() { wakeScreen(this); }

    public static void wakeScreen(Context c) {
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                PowerManager.WakeLock wl = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "abridge:wake");
                wl.acquire(3000);
            }
        } catch (Throwable ignored) {}
    }

    private void screenshot(OutputStream out) throws Exception {
        if (Build.VERSION.SDK_INT < 30) {
            send(out, 501, "text/plain", "screenshot needs Android 11+".getBytes(StandardCharsets.UTF_8));
            return;
        }
        final byte[][] png = {null};
        final int[] failCode = {0};
        CountDownLatch latch = new CountDownLatch(1);
        takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
            @Override public void onSuccess(ScreenshotResult r) {
                try {
                    HardwareBuffer hb = r.getHardwareBuffer();
                    Bitmap bmp = Bitmap.wrapHardwareBuffer(hb, r.getColorSpace());
                    if (bmp != null) {
                        Bitmap copy = bmp.copy(Bitmap.Config.ARGB_8888, false);
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        copy.compress(Bitmap.CompressFormat.PNG, 100, bos);
                        png[0] = bos.toByteArray();
                    }
                    hb.close();
                } catch (Exception ignored) {}
                latch.countDown();
            }
            @Override public void onFailure(int code) { failCode[0] = code; latch.countDown(); }
        });
        boolean answered = latch.await(5, TimeUnit.SECONDS);
        if (png[0] == null) {
            String why;
            if (!answered) why = "the system did not answer within 5 seconds";
            else switch (failCode[0]) {
                case 2: why = "code 2 (no accessibility access)"; break;
                case 3: why = "code 3 (too soon after the previous screenshot; they need about half a second between them)"; break;
                case 4: why = "code 4 (invalid display)"; break;
                case 6: why = "code 6 (the window on screen does not allow screenshots)"; break;
                case 0: why = "the image could not be read"; break;
                default: why = "code " + failCode[0]; break;
            }
            send(out, 500, "text/plain", ("screenshot failed: " + why).getBytes(StandardCharsets.UTF_8));
        } else send(out, 200, "image/png", png[0]);
    }
}
