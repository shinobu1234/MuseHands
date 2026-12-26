package com.shinobu.musehands;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 実行ログ。直近1000件をメモリ＋アプリ内ファイル（exec-log.jsonl）に保持し、
 * 再起動（キル→再バインド）をまたいで「何が起きたか」を確認できるようにする。
 * Museからの命令のほか、スクリプトの実行結果も1回1行で残す。
 * ファイルは2000行を超えたら直近1000件へ切り詰める（ローテーション）。
 */
public class ExecLog {
    private static final int MAX_ENTRIES = 1000;
    private static final int ROTATE_LINES = 2000;
    /** /log が一度に返す上限。古い分は before でさかのぼる。 */
    public static final int MAX_PER_READ = 200;
    private static final String FILE_NAME = "exec-log.jsonl";

    private static final ArrayDeque<JSONObject> entries = new ArrayDeque<>();
    private static File file;
    private static int fileLines = 0;
    private static long autoSeq = 0;
    public static volatile long startedAt = 0L;

    /** サービス接続時（起動・再バインド）に呼ぶ。既存ログを読み込み started を記録する。 */
    public static synchronized void init(Context c) {
        startedAt = System.currentTimeMillis();
        ensure(c);
        record(null, "started", null, "started");
    }

    /** 記録先を用意するだけ。startedAt は変えず、started の行も足さない。 */
    public static synchronized void ensure(Context c) {
        if (file == null) {
            file = new File(c.getFilesDir(), FILE_NAME);
            load();
        }
        if (startedAt == 0L) startedAt = System.currentTimeMillis();
    }

    /**
     * 1件足す。同じスクリプトが同じ結果で続いたときは、行を増やさず回数を数える
     * （毎秒動くトリガーが、ほかの記録を押し出さないように）。
     */
    private static void add(JSONObject o) {
        JSONObject last = entries.peekLast();
        try {
            if (last != null && "script".equals(o.optString("endpoint"))
                    && "script".equals(last.optString("endpoint"))
                    && o.optString("result").equals(last.optString("result"))
                    && String.valueOf(o.opt("params")).equals(String.valueOf(last.opt("params")))) {
                if (!last.has("firstTime")) last.put("firstTime", last.optLong("time"));
                last.put("count", last.optInt("count", 1) + o.optInt("count", 1));
                last.put("time", o.optLong("time"));
                return;
            }
        } catch (Exception ignored) {}
        entries.addLast(o);
        while (entries.size() > MAX_ENTRIES) entries.pollFirst();
    }

    private static void load() {
        entries.clear();
        fileLines = 0;
        if (file == null || !file.exists()) return;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                fileLines++;
                try { add(new JSONObject(line)); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    public static synchronized String nextAutoId() {
        return "auto-" + startedAt + "-" + (++autoSeq);
    }

    /**
     * 1件記録する。params は token を除き、値は100文字で切り詰める。
     * result: ok / duplicate / error / started など。
     */
    public static synchronized void record(String cmdId, String endpoint,
                                           Map<String, String> params, String result) {
        try {
            JSONObject o = new JSONObject();
            // time は before でさかのぼる鍵にもなるので、同じミリ秒でも必ず増やす
            JSONObject newest = entries.peekLast();
            long t = Math.max(System.currentTimeMillis(),
                    newest != null ? newest.optLong("time") + 1 : 0L);
            o.put("time", t);
            o.put("cmdId", cmdId != null ? cmdId : "");
            o.put("endpoint", endpoint);
            o.put("result", result != null && result.length() > 300
                    ? result.substring(0, 300) + "..." : result);
            if (params != null && !params.isEmpty()) {
                JSONObject p = new JSONObject();
                for (Map.Entry<String, String> e : params.entrySet()) {
                    if ("token".equals(e.getKey())) continue;
                    String v = e.getValue() != null ? e.getValue() : "";
                    if ("/type".equals(endpoint) && "text".equals(e.getKey())) {
                        v = "<" + v.length() + " chars>";
                    } else if (v.length() > 100) v = v.substring(0, 100) + "...";
                    p.put(e.getKey(), v);
                }
                o.put("params", p);
            }
            // ファイルへは元の1行を書く（読み込み時に add がまとめ直す）
            String line = o.toString();
            add(o);
            append(line);
        } catch (Exception ignored) {}
    }

    private static void append(String line) {
        if (file == null) return;
        try {
            if (fileLines >= ROTATE_LINES) {
                // ローテーション: 直近200件だけ書き直す
                try (FileOutputStream fos = new FileOutputStream(file, false)) {
                    for (JSONObject e : entries) {
                        fos.write((e.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                    }
                }
                fileLines = entries.size();
            } else {
                try (FileOutputStream fos = new FileOutputStream(file, true)) {
                    fos.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                }
                fileLines++;
            }
        } catch (Exception ignored) {}
    }

    public static synchronized int count() {
        return entries.size();
    }

    /** 直近 limit 件を古い順に返す。 */
    public static synchronized JSONArray recent(int limit) {
        return recent(limit, 0L);
    }

    /** before（ミリ秒）より前の記録から、新しい方の limit 件を古い順に返す。before が0以下なら最新から。 */
    public static synchronized JSONArray recent(int limit, long before) {
        if (limit <= 0) limit = 50;
        if (limit > MAX_ENTRIES) limit = MAX_ENTRIES;
        List<JSONObject> all = new ArrayList<>();
        for (JSONObject e : entries) {
            if (before <= 0 || e.optLong("time") < before) all.add(e);
        }
        JSONArray a = new JSONArray();
        for (int i = Math.max(0, all.size() - limit); i < all.size(); i++) {
            a.put(all.get(i));
        }
        return a;
    }
}
