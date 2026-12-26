package com.shinobu.musehands;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ロングポーリング用イベントキュー（QoS1＋ID）。
 * イベントには単調増加IDを付け、since より新しいものだけを返す。
 * クライアントは受け取った最大IDを次回 since に渡すことで、
 * 再接続・再送しても重複なく続きから受け取れる。
 */
public final class EventQueue {
    private static final int MAX_EVENTS = 500;
    private static final Object LOCK = new Object();
    private static final Deque<JSONObject> events = new ArrayDeque<>();
    private static final AtomicLong seq = new AtomicLong(0);
    private static final long BOOT_ID = System.currentTimeMillis();

    /** プロセス起動ごとのID。再起動でイベントIDが振り直されたことを検知する。 */
    public static long bootId() { return BOOT_ID; }

    private EventQueue() {}

    // 同じ内容の call_muse / script_error の連打をまとめる（費用だけは例外としてアプリが抑える）。
    // 1件目はすぐ出す。続く「同じ内容」は数えておき、前に出してから1分後に1件で出す。
    // 内容が違えば別の用件なので、まとめずにすぐ出す。遅れは最大1分。
    static long coalesceMs = 60000;
    private static final class Co { long lastEmit; long count; JSONObject last; }
    private static final java.util.Map<String, Co> coalesce = new java.util.HashMap<>();
    private static final java.util.concurrent.ScheduledExecutorService coalesceTimer =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "coalesce-flush");
                t.setDaemon(true);
                return t;
            });

    private static String coalesceKey(String type, JSONObject data) {
        if (data == null) return null;
        if (!type.equals("call_muse") && !type.equals("script_error")) return null;
        return type + ":" + data.optInt("scriptUid") + ":" + data.optInt("line") + ":"
                + data.optString("message") + "\u0000" + data.optString("error");
    }

    private static void scheduleFlush(String key, String type, long delayMs) {
        coalesceTimer.schedule(() -> {
            synchronized (LOCK) {
                Co st = coalesce.get(key);
                if (st == null || st.count == 0) return;
                long remain = coalesceMs - (System.currentTimeMillis() - st.lastEmit);
                if (remain > 0) { scheduleFlush(key, type, remain); return; }
                flushLocked(type, st);
            }
        }, Math.max(1, delayMs), java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /** 数えていた分を1件にして出す。LOCK を持って呼ぶ。 */
    private static void flushLocked(String type, Co st) {
        JSONObject summary;
        try {
            summary = new JSONObject(st.last.toString());
            summary.put("coalesced", st.count);
            summary.put("since", st.lastEmit);
            summary.put("note", "The same event happened " + st.count
                    + " more time(s) after the one delivered at `since`.");
        } catch (Exception e) { summary = st.last; }
        ExecLog.record("", "coalesced:" + type, null, "count=" + st.count);
        st.lastEmit = System.currentTimeMillis();
        st.count = 0;
        st.last = null;
        postLocked(type, summary);
    }

    /** イベントを積み、待機中の /events リクエストを起こす。付けたIDを返す。 */
    public static long post(String type, JSONObject data) {
        String key = coalesceKey(type, data);
        if (key != null) {
            synchronized (LOCK) {
                long now = System.currentTimeMillis();
                Co st = coalesce.get(key);
                // 1分が過ぎたのにまだ出していない分があれば、先に出す
                if (st != null && st.count > 0 && now - st.lastEmit >= coalesceMs) flushLocked(type, st);
                if (st != null && now - st.lastEmit < coalesceMs) {
                    st.count++;
                    st.last = data;
                    if (st.count == 1) scheduleFlush(key, type, coalesceMs - (now - st.lastEmit));
                    return seq.get();
                }
                if (coalesce.size() > 200) {
                    coalesce.values().removeIf(c -> c.count == 0 && now - c.lastEmit >= coalesceMs);
                }
                Co fresh = new Co();
                fresh.lastEmit = now;
                coalesce.put(key, fresh);
            }
        }
        return postLocked(type, data);
    }

    private static long postLocked(String type, JSONObject data) {
        // 採番とキューへの追加は同じロックの中で行う。外で採番すると、待ち受け側が
        // 「まだ積まれていないID」を lastId として返し、その1件が二度と届かなくなる。
        synchronized (LOCK) {
            long id = seq.incrementAndGet();
            try {
                JSONObject e = new JSONObject();
                e.put("id", id);
                e.put("type", type);
                e.put("time", System.currentTimeMillis());
                e.put("data", data != null ? data : new JSONObject());
                events.addLast(e);
                while (events.size() > MAX_EVENTS) events.removeFirst();
            } catch (Exception ignored) {}
            LOCK.notifyAll();
            return id;
        }
    }

    /** 購読種類が変わったとき、待ち中の awaitSince を起こして見直させる。 */
    private static long wakeGen = 0;
    public static void wakeWaiters() {
        synchronized (LOCK) { wakeGen++; LOCK.notifyAll(); }
    }

    public static long lastId() {
        return seq.get();
    }

    /**
     * since より新しいイベントを返す。なければ waitSec 秒（上限60）まで待つ。
     * 戻り値: {ok, events:[...], lastId, gap}
     * gap=true は since が古すぎて途中のイベントがキューから溢れた場合。
     */
    public static JSONObject awaitSince(long since, long waitSec) throws Exception {
        return awaitSince(since, waitSec, null);
    }

    /**
     * types が指定された場合は、その種別のイベントだけを返し、
     * それ以外のイベントではロングポーリングを終了しない。
     * 全イベントは最大500件のキャッシュに残り、typesなしで後から取得できる。
     */
    public static JSONObject awaitSince(long since, long waitSec, Set<String> types) throws Exception {
        // 再起動でIDが戻った場合: 待たずに現在値を返して再同期させる
        if (since > seq.get()) return result(new JSONArray(), 0, -1);
        if (waitSec < 0) waitSec = 0;
        if (waitSec > 60) waitSec = 60;
        long deadline = System.currentTimeMillis() + waitSec * 1000L;
        synchronized (LOCK) {
            long gen0 = wakeGen;
            while (true) {
                if (wakeGen != gen0) return result(new JSONArray(), since, -1);
                JSONArray out = new JSONArray();
                long oldest = -1;
                for (JSONObject e : events) {
                    long id = e.optLong("id");
                    if (oldest < 0) oldest = id;
                    if (id > since && (types == null
                            || types.contains(e.optString("type")))) out.put(e);
                }
                if (out.length() > 0 || waitSec == 0) {
                    return result(out, since, oldest);
                }
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) {
                    return result(out, since, oldest);
                }
                LOCK.wait(remain);
            }
        }
    }

    private static JSONObject result(JSONArray out, long since, long oldest) throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("events", out);
        o.put("lastId", seq.get());
        // アプリが再起動するとIDは1から振り直される。bootId が変わったらそれと分かる
        o.put("bootId", BOOT_ID);
        // キュー最古より前に未受信分がある＝溢れて欠落した
        o.put("gap", oldest > 0 && since > 0 && oldest > since + 1);
        return o;
    }
}
