package com.shinobu.musehands;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * 中継ロングポーリング（既定OFF）。Tailscaleなしの端末が中継サーバーへ
 * 外向き接続を保持し、コマンドを受けてローカルAPIで実行する。
 * - 待ちは10分（Funnelの20分制限の内側）
 * - イベントは待ち受けとは別接続で、起きた時点で即送る。
 *   送るのはMuseが指定した種類だけ（中継サーバーが poll 応答で伝える）。
 * - オフ/URL変更/回線切替で待ち中の接続をすぐ切る。
 * - バイナリ（スクショ/ファイル）は base64 でそのまま通す。
 */
public final class RelayPoller {
    private static Thread pollThread;
    private static Thread eventThread;
    private static volatile int generation = 0;
    private static volatile HttpURLConnection activeConn;
    private static volatile Set<String> eventTypes = new HashSet<>(Arrays.asList(
            "call_muse", "script_error", "storage_error", "waiver_revoked",
            "test_ping", "nav_start", "nav_end", "service_state"));
    private static boolean networkCallbackRegistered = false;
    private static Network lastNetwork;
    private static String activeConfig = "";
    private static final java.util.Map<String, java.util.concurrent.CountDownLatch> inFlight =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, JSONObject> doneResults =
            new java.util.LinkedHashMap<>();

    /** 中継とのやりとりの最新の様子。/info とメイン画面に出す（黙って失敗し続けないように）。 */
    public static volatile long lastOkAt = 0L;
    public static volatile long lastErrorAt = 0L;
    public static volatile String lastError = "";

    private RelayPoller() {}

    private static void noteOk() { lastOkAt = System.currentTimeMillis(); }
    private static void noteError(Throwable t) {
        lastErrorAt = System.currentTimeMillis();
        String m = t.getMessage();
        lastError = m != null && !m.isEmpty() ? m : t.getClass().getSimpleName();
    }

    public static JSONObject status(Context c) throws Exception {
        SharedPreferences p = KeepAlive.prefs(c);
        JSONObject o = new JSONObject();
        o.put("enabled", p.getBoolean(KeepAlive.KEY_RELAY_ENABLED, false));
        o.put("urlSet", !p.getString(KeepAlive.KEY_RELAY_URL, "").isEmpty());
        o.put("lastOk", lastOkAt);
        o.put("lastErrorAt", lastErrorAt);
        // 最後の成功より後に起きたエラーだけを「今のエラー」として出す
        o.put("lastError", lastErrorAt > lastOkAt ? lastError : "");
        return o;
    }

    /** 自己点検用。設定が同じでスレッドが生きていればつなぎ直さない。 */
    public static synchronized void refreshIfNeeded(Context c) {
        SharedPreferences p = KeepAlive.prefs(c);
        String cfg = p.getBoolean(KeepAlive.KEY_RELAY_ENABLED, false) + "|"
                + p.getString(KeepAlive.KEY_RELAY_URL, "");
        boolean alive = pollThread != null && pollThread.isAlive()
                && eventThread != null && eventThread.isAlive();
        if (cfg.equals(activeConfig) && (alive
                || !p.getBoolean(KeepAlive.KEY_RELAY_ENABLED, false))) return;
        refresh(c);
    }

    public static synchronized void refresh(Context c) {
        generation++;
        if (activeConn != null) {
            try { activeConn.disconnect(); } catch (Throwable ignored) {}
            activeConn = null;
        }
        if (pollThread != null) pollThread.interrupt();
        if (eventThread != null) eventThread.interrupt();
        pollThread = null;
        eventThread = null;
        SharedPreferences p = KeepAlive.prefs(c);
        boolean enabled = p.getBoolean(KeepAlive.KEY_RELAY_ENABLED, false);
        String url = p.getString(KeepAlive.KEY_RELAY_URL, "");
        activeConfig = enabled + "|" + (url == null ? "" : url);
        if (url == null) url = "";
        url = url.trim();
        if (!enabled || url.isEmpty()) return;
        final Context app = c.getApplicationContext();
        final String base = url;
        final int gen = generation;
        loadEventTypes(app);
        try {
            SharedPreferences.Editor e = KeepAlive.prefs(app).edit();
            for (String k : KeepAlive.prefs(app).getAll().keySet()) {
                if (k.startsWith("relayResult:")) e.remove(k);
            }
            e.apply();
        } catch (Throwable ignored) {}
        registerNetworkCallback(app);
        pollThread = new Thread(() -> pollLoop(app, base, gen), "musehands-relay-poll");
        pollThread.setDaemon(true);
        pollThread.start();
        eventThread = new Thread(() -> eventLoop(app, base, gen), "musehands-relay-events");
        eventThread.setDaemon(true);
        eventThread.start();
    }

    private static void loadEventTypes(Context app) {
        try {
            String saved = KeepAlive.prefs(app).getString("relayEventTypes", null);
            if (saved != null) {
                JSONArray arr = new JSONArray(saved);
                Set<String> set = new HashSet<>();
                for (int i = 0; i < arr.length(); i++) set.add(arr.optString(i));
                eventTypes = set;
            }
        } catch (Throwable ignored) {}
    }

    private static boolean alive(Context app, int gen) {
        return gen == generation
                && KeepAlive.prefs(app).getBoolean(KeepAlive.KEY_RELAY_ENABLED, false);
    }

    private static void registerNetworkCallback(Context app) {
        if (networkCallbackRegistered) return;
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    app.getSystemService(Context.CONNECTIVITY_SERVICE);
            cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    // 登録直後にも呼ばれる。前と同じ回線なら何もしない
                    if (network.equals(lastNetwork)) return;
                    boolean first = lastNetwork == null;
                    lastNetwork = network;
                    if (first) return;
                    if (KeepAlive.prefs(app).getBoolean(KeepAlive.KEY_RELAY_ENABLED, false)) {
                        refresh(app);
                    }
                }
            });
            networkCallbackRegistered = true;
        } catch (Throwable t) {
            ExecLog.record(null, "relay_network_callback_failed", null,
                    String.valueOf(t.getMessage()));
        }
    }

    private static void pollLoop(Context app, String base, int gen) {
        long backoffMs = 5000L;
        while (alive(app, gen)) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("device", BridgeService.deviceUid(app));
                payload.put("name", BridgeService.deviceName(app));
                String url = base + (base.contains("?") ? "&" : "?")
                        + "device=" + URLEncoder.encode(BridgeService.deviceUid(app), "UTF-8")
                        + "&name=" + URLEncoder.encode(BridgeService.deviceName(app), "UTF-8")
                        + "&wait=600";
                String body = post(url, payload.toString(), 660000, true);
                if (!alive(app, gen)) return;
                JSONObject resp = new JSONObject(body);
                noteOk();
                JSONArray types = resp.optJSONArray("eventTypes");
                if (types != null) {
                    Set<String> set = new HashSet<>();
                    for (int i = 0; i < types.length(); i++) set.add(types.optString(i));
                    if (!set.equals(eventTypes)) {
                        eventTypes = set;
                        KeepAlive.prefs(app).edit()
                                .putString("relayEventTypes", types.toString()).apply();
                        EventQueue.wakeWaiters();
                    }
                }
                backoffMs = 5000L;
                JSONArray cmds = resp.optJSONArray("commands");
                if (cmds != null) {
                    for (int i = 0; i < cmds.length(); i++) {
                        if (!alive(app, gen)) return;
                        JSONObject cmd = cmds.optJSONObject(i);
                        if (cmd != null) executeAndReport(app, base, cmd);
                    }
                }
            } catch (Throwable t) {
                if (!alive(app, gen)) return;
                noteError(t);
                sleep(backoffMs);
                backoffMs = Math.min(backoffMs * 2, 60000L);
            }
        }
    }

    private static void eventLoop(Context app, String base, int gen) {
        SharedPreferences p = KeepAlive.prefs(app);
        long bootId = p.getLong("relayEventBootId", 0);
        long lastSent;
        if (bootId == EventQueue.bootId()) {
            lastSent = p.getLong("relayEventLastSent", 0);
        } else {
            // 再起動でイベントIDが振り直された。古い番号は捨て、溜まっている分は送る
            lastSent = 0;
            p.edit().putLong("relayEventBootId", EventQueue.bootId())
                    .putLong("relayEventLastSent", 0).apply();
        }
        long backoffMs = 5000L;
        while (alive(app, gen)) {
            try {
                Set<String> typesSnapshot = eventTypes;
                JSONObject ev = EventQueue.awaitSince(lastSent, 60, typesSnapshot);
                if (!alive(app, gen)) return;
                if (!typesSnapshot.equals(eventTypes)) continue; // 新しい一覧で見直す
                JSONArray events = ev.optJSONArray("events");
                long lastId = ev.optLong("lastId");
                if (events != null && events.length() > 0) {
                    JSONObject payload = new JSONObject();
                    payload.put("device", BridgeService.deviceUid(app));
                    payload.put("name", BridgeService.deviceName(app));
                    payload.put("events", events);
                    post(base.replace("/relay/poll", "/relay/event"),
                            payload.toString(), 30000, false);
                    noteOk();
                }
                backoffMs = 5000L;
                if (lastId > lastSent) {
                    lastSent = lastId;
                    p.edit().putLong("relayEventLastSent", lastSent).apply();
                }
            } catch (Throwable t) {
                if (!alive(app, gen)) return;
                noteError(t);
                // 中継が落ちている間、5秒おきに接続し続けない（ポーリング側と同じ間隔の延ばし方）
                sleep(backoffMs);
                backoffMs = Math.min(backoffMs * 2, 60000L);
            }
        }
    }

    private static void executeAndReport(Context app, String base, JSONObject cmd) {
        String id = cmd.optString("id");
        java.util.concurrent.CountDownLatch running = inFlight.get(id);
        if (running != null) {
            // 同じプロセスで実行中。終わるまで待って本当の結果を返す
            try { running.await(180, java.util.concurrent.TimeUnit.SECONDS); }
            catch (Throwable ignored) {}
            JSONObject done = loadResult(app, id);
            if (done != null) { postResult(app, base, done); return; }
        }
        JSONObject prev = loadResult(app, id);
        if (prev != null) {
            // 再送された同じ命令は実行せず、前の結果をもう一度送る
            postResult(app, base, prev);
            return;
        }
        if (KeepAlive.prefs(app).getBoolean("relaySent:" + id, false)) {
            return; // 送信済み。何も送らない
        }
        if (wasStarted(app, id)) {
            // 実行途中で落ちた命令。再実行せず、不明として返す
            try {
                JSONObject result = new JSONObject();
                result.put("id", id);
                result.put("device", BridgeService.deviceUid(app));
                result.put("name", BridgeService.deviceName(app));
                result.put("status", 0);
                result.put("unknown", true);
                result.put("bodyB64", Base64.encodeToString(
                        "command started but the app restarted before it finished; outcome unknown, not re-run"
                                .getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
                rememberResult(app, id, result);
                postResult(app, base, result);
            } catch (Throwable ignored) {}
            return;
        }
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        inFlight.put(id, latch);
        markStarted(app, id);
        try {
            String path = cmd.optString("path", "/ping");
            String method = cmd.optString("method", "GET");
            byte[] reqBytes;
            if (cmd.has("bodyB64")) {
                reqBytes = Base64.decode(cmd.optString("bodyB64"), Base64.DEFAULT);
            } else {
                reqBytes = cmd.optString("body", "").getBytes(StandardCharsets.UTF_8);
            }
            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://127.0.0.1:" + BridgeService.PORT + path).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(120000);
            conn.setRequestProperty("X-Token", BridgeService.token(app));
            if (reqBytes.length > 0) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type",
                        cmd.optString("contentType", "application/json"));
                try (OutputStream out = conn.getOutputStream()) { out.write(reqBytes); }
            }
            int code = conn.getResponseCode();
            String contentType = conn.getContentType();
            byte[] respBytes = readAllBytes(code >= 200 && code < 400
                    ? conn.getInputStream() : conn.getErrorStream());
            conn.disconnect();
            JSONObject result = new JSONObject();
            result.put("id", id);
            result.put("device", BridgeService.deviceUid(app));
            result.put("name", BridgeService.deviceName(app));
            result.put("status", code);
            result.put("contentType", contentType == null ? "" : contentType);
            result.put("bodyB64", Base64.encodeToString(respBytes, Base64.NO_WRAP));
            rememberResult(app, id, result);
            postResult(app, base, result);
        } catch (Throwable t) {
            try {
                JSONObject result = new JSONObject();
                result.put("id", id);
                result.put("device", BridgeService.deviceUid(app));
                result.put("name", BridgeService.deviceName(app));
                result.put("status", 0);
                String why = String.valueOf(t.getMessage());
                if (BridgeService.instance == null) {
                    why = "Accessibility is off on this device, so it cannot"
                            + " answer commands. It is turned on in Android"
                            + " settings by the owner.";
                } else if (t instanceof TooLargeException) {
                    // 命令は実行済み。答えが大きすぎて中継の1通に載らない
                    result.put("tooLarge", true);
                    why = "The command ran, but its answer is over " + (MAX_BODY_BYTES / 1024 / 1024)
                            + " MB, more than one relay message carries. Nothing was cut and sent. "
                            + "/download takes offset and length to fetch a file in parts.";
                }
                result.put("bodyB64", Base64.encodeToString(
                        why.getBytes(StandardCharsets.UTF_8),
                        Base64.NO_WRAP));
                rememberResult(app, id, result);
                postResult(app, base, result);
            } catch (Throwable ignored) {}
        } finally {
            inFlight.remove(id);
            latch.countDown();
        }
    }

    private static void postResult(Context app, String base, JSONObject result) {
        try {
            post(base.replace("/relay/poll", "/relay/result"),
                    result.toString(), 60000, false);
            // 中継が受け取ったら本文は消し、idだけ残す
            String id = result.optString("id");
            synchronized (doneResults) { doneResults.remove(id); }
            resultFile(app, id).delete();
            KeepAlive.prefs(app).edit().remove("relayDone:" + id)
                    .putBoolean("relaySent:" + id, true).apply();
        } catch (Throwable t) {
            // 結果送信の失敗で間を空けずに再送を繰り返さない
            sleep(5000L);
        }
    }

    // 実行開始と結果を保存し、再起動をまたいでも同じidを2回実行しない
    private static JSONObject loadResult(Context app, String id) {
        synchronized (doneResults) {
            JSONObject r = doneResults.get(id);
            if (r != null) return r;
        }
        try {
            java.io.File f = resultFile(app, id);
            if (f.exists()) {
                String saved = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                        StandardCharsets.UTF_8);
                JSONObject r = new JSONObject(saved);
                synchronized (doneResults) { doneResults.put(id, r); }
                return r;
            }
            if (KeepAlive.prefs(app).getBoolean("relayDone:" + id, false)) {
                JSONObject r = new JSONObject();
                r.put("id", id);
                r.put("device", BridgeService.deviceUid(app));
                r.put("name", BridgeService.deviceName(app));
                r.put("status", 0);
                r.put("bodyB64", Base64.encodeToString(
                        "already executed; result was too large to keep, re-fetch it"
                                .getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
                return r;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean wasStarted(Context app, String id) {
        return KeepAlive.prefs(app).getBoolean("relayStarted:" + id, false);
    }

    private static void markStarted(Context app, String id) {
        SharedPreferences p = KeepAlive.prefs(app);
        java.util.List<String> ids = new java.util.ArrayList<>(
                Arrays.asList(p.getString("relayStartedIds", "").split(",")));
        ids.remove("");
        ids.add(id);
        SharedPreferences.Editor e = p.edit().putBoolean("relayStarted:" + id, true);
        while (ids.size() > 100) {
            String old = ids.remove(0);
            e.remove("relayStarted:" + old).remove("relayDone:" + old)
                    .remove("relaySent:" + old);
            resultFile(app, old).delete();
        }
        e.putString("relayStartedIds", String.join(",", ids)).commit();
    }

    private static void rememberResult(Context app, String id, JSONObject result) {
        synchronized (doneResults) {
            doneResults.put(id, result);
            while (doneResults.size() > 100) {
                java.util.Iterator<String> it = doneResults.keySet().iterator();
                it.next(); it.remove();
            }
        }
        String text = result.toString();
        if (text.length() <= 262144) {
            try {
                java.io.File f = resultFile(app, id);
                f.getParentFile().mkdirs();
                java.nio.file.Files.write(f.toPath(),
                        text.getBytes(StandardCharsets.UTF_8));
            } catch (Throwable ignored) {}
        } else {
            KeepAlive.prefs(app).edit().putBoolean("relayDone:" + id, true).apply();
            synchronized (doneResults) { doneResults.remove(id); }
        }
    }

    private static java.io.File resultFile(Context app, String id) {
        return new java.io.File(new java.io.File(app.getFilesDir(), "relay-results"),
                id.replaceAll("[^A-Za-z0-9-]", "_") + ".json");
    }

    private static String post(String url, String json, int readTimeoutMs, boolean track)
            throws Exception {
        String key = relayKey(url);
        String clean = url.replaceAll("([?&])key=[^&]*&?", "$1")
                .replaceAll("[?&]$", "");
        HttpURLConnection conn = (HttpURLConnection) new URL(clean).openConnection();
        if (track) activeConn = conn;
        try {
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("X-Relay-Key", key);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(json.getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            String body = new String(readAllBytes(code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream()), StandardCharsets.UTF_8);
            if (code < 200 || code >= 300) throw new IllegalStateException("relay HTTP " + code);
            return body;
        } finally {
            if (track && activeConn == conn) activeConn = null;
            conn.disconnect();
        }
    }

    private static String relayKey(String url) {
        int i = url.indexOf("key=");
        if (i < 0) return "";
        String rest = url.substring(i + 4);
        int amp = rest.indexOf('&');
        return amp >= 0 ? rest.substring(0, amp) : rest;
    }

    /** 中継の1通に載せて丸ごとメモリで扱う上限。 */
    static final int MAX_BODY_BYTES = 32 * 1024 * 1024;

    /** 上限を超えた本文。黙って途中で切らず、超えたと分かるようにする。 */
    static final class TooLargeException extends java.io.IOException {
        TooLargeException() { super("body is over " + (MAX_BODY_BYTES / 1024 / 1024) + " MB"); }
    }

    private static byte[] readAllBytes(InputStream in) throws Exception {
        if (in == null) return new byte[0];
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        try {
            while ((n = in.read(buf)) > 0) {
                if (bos.size() + n > MAX_BODY_BYTES) throw new TooLargeException();
                bos.write(buf, 0, n);
            }
        } finally {
            in.close();
        }
        return bos.toByteArray();
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
