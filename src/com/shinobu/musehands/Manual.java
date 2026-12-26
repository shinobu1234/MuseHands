package com.shinobu.musehands;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * アプリ内蔵マニュアル（v0.15）。
 * GUIDE_EN.md / REFERENCE_EN.md / RULES_EN.md / DEV_RULES.md をAPKのassetsへ同梱し、
 * APIで返す。版とマニュアルがズレないようにするための仕組み。
 */
public final class Manual {
    private Manual() {}

    public static String read(Context c, String asset) throws Exception {
        try (InputStream in = c.getAssets().open(asset);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** 見出し一覧（## と ###）。slugは見出し文字列そのまま。 */
    public static JSONArray sections(String md) throws Exception {
        JSONArray arr = new JSONArray();
        for (String line : md.split("\\r?\\n")) {
            if (line.startsWith("## ") || line.startsWith("### ")) {
                String title = line.replaceFirst("^#+\\s*", "").trim();
                arr.put(new JSONObject().put("title", title));
            }
        }
        return arr;
    }

    /**
     * 名前に合う節を返す。見出し一致を優先し、なければ本文中の
     * 出現（コマンド名・エンドポイント名など）で節を選ぶ。
     * 見つからなければnull。
     */
    public static String section(String md, String name) {
        String[] lines = md.split("\\r?\\n", -1);
        String n = name.toLowerCase();
        // よく引かれる同義語
        if (n.equals("setup")) n = "first connection";
        else if (n.equals("confirm")) n = "when to ask";
        else if (n.equals("permission")) n = "absolute rules";
        else if (n.equals("receiver")) n = "receiver";
        // 節一覧: [start, end, level]
        java.util.List<int[]> secs = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].startsWith("## ") || lines[i].startsWith("### ")) {
                int level = lines[i].startsWith("### ") ? 3 : 2;
                secs.add(new int[]{i, lines.length, level});
            }
        }
        for (int k = 0; k < secs.size(); k++) {
            for (int j = k + 1; j < secs.size(); j++) {
                if (secs.get(j)[2] <= secs.get(k)[2]) { secs.get(k)[1] = secs.get(j)[0]; break; }
            }
        }
        int best = -1, bestScore = 0;
        for (int k = 0; k < secs.size(); k++) {
            int[] sec = secs.get(k);
            String title = lines[sec[0]].replaceFirst("^#+\\s*", "").trim().toLowerCase();
            int score = 0;
            if (title.equals(n)) score += 100;
            else if (title.startsWith(n)) score += 80;
            else if (title.contains(n)) score += 50;
            int hits = 0;
            for (int i = sec[0] + 1; i < sec[1]; i++) {
                String l = lines[i].toLowerCase();
                int idx = 0;
                while ((idx = l.indexOf(n, idx)) >= 0) { hits++; idx += n.length(); }
            }
            if (n.length() >= 3) score += Math.min(hits, 20) * 3;
            if (score > 0 && sec[2] == 2) score += 5; // 大節を少し優先
            if (score > bestScore) { bestScore = score; best = k; }
        }
        if (best < 0) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = secs.get(best)[0]; i < secs.get(best)[1]; i++) {
            sb.append(lines[i]).append('\n');
        }
        return sb.toString();
    }

    /**
     * 1コマンドの解説だけを返す。箇条書きの項目に `/name`（エンドポイント）
     * または `NAME`（スクリプトコマンド）を含むものを拾う。なければnull。
     */
    public static String entry(String md, String name) {
        String[] lines = md.split("\\r?\\n", -1);
        String needle1 = "/" + name.toLowerCase();
        String needle2 = "`" + name.toUpperCase();
        StringBuilder sb = new StringBuilder();
        String sectionTitle = "";
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].startsWith("## ")) sectionTitle = lines[i];
            if (!lines[i].startsWith("- ")) continue;
            String l = lines[i].toLowerCase();
            StringBuilder block = new StringBuilder(lines[i]);
            for (int j = i + 1; j < lines.length; j++) {
                if (lines[j].startsWith("  ") && !lines[j].trim().isEmpty()) block.append(lines[j]);
                else break;
            }
            boolean defines = l.startsWith("- `get " + needle1)
                    || l.startsWith("- `post " + needle1)
                    || l.startsWith("- `get|post " + needle1)
                    || block.toString().contains(needle2 + " ")
                    || block.toString().contains(needle2 + "`");
            if (!defines) continue;
            if (sb.length() == 0 && !sectionTitle.isEmpty()) sb.append(sectionTitle).append("\n\n");
            sb.append(lines[i]).append('\n');
            for (int j = i + 1; j < lines.length; j++) {
                if (lines[j].startsWith("  ") && !lines[j].trim().isEmpty()) {
                    sb.append(lines[j]).append('\n');
                } else break;
            }
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    /** コマンド一覧: リファレンスの定義行だけを抜き出す。 */
    public static String commandList(String md) {
        StringBuilder sb = new StringBuilder("# Commands (one line each)\n\n");
        sb.append("Detail: GET /reference/<name>. Full text: GET /reference.\n");
        for (String line : md.split("\\r?\\n", -1)) {
            String l = line.toLowerCase();
            if (l.startsWith("- `get ") || l.startsWith("- `post ")
                    || l.startsWith("- `get|post ")) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    public static JSONObject index(Context c) throws Exception {
        String version;
        try {
            version = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            version = "unknown";
        }
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("app", "MuseHands");
        o.put("version", version);
        o.put("note", "Read /guide first (English). Exact calls: /reference, "
                + "one section: /reference/<name>. Short behavior rules: /rules. "
                + "Dev rules: /dev-rules.");
        JSONArray docs = new JSONArray();
        docs.put(new JSONObject().put("path", "/guide")
                .put("title", "Guide (read first, English)")
                .put("sections", sections(read(c, "GUIDE_EN.md"))));
        docs.put(new JSONObject().put("path", "/reference")
                .put("title", "Reference (English)")
                .put("sections", sections(read(c, "REFERENCE_EN.md"))));
        docs.put(new JSONObject().put("path", "/dev-rules")
                .put("title", "開発ルール・更新時回帰チェック")
                .put("sections", sections(read(c, "DEV_RULES.md"))));
        docs.put(new JSONObject().put("path", "/rules")
                .put("title", "How an AI using this app should behave (short, English)")
                .put("sections", sections(read(c, "RULES_EN.md"))));
        o.put("docs", docs);
        JSONObject caps = new JSONObject();
        caps.put("scripts", true);
        caps.put("triggerScripts", true);
        caps.put("events", true);
        caps.put("bluetoothEvents", true);
        caps.put("fileTransfer", true);
        caps.put("selfUpdate", true);
        caps.put("waivers", true);
        caps.put("overlay", false);
        caps.put("audio", false);
        o.put("capabilities", caps);
        return o;
    }
}
