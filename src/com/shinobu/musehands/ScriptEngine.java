package com.shinobu.musehands;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * スクリプトエンジン。トリガーもタスクも同じスクリプト。
 * 先頭に ON があればトリガースクリプト（イベントで起動）、
 * なければタスクスクリプト（MuseやRUNで起動）。
 * 1行1コマンド。自由文は " で囲む。囲みの外の # から行末はコメント。
 */
public final class ScriptEngine {
    public interface Host {
        boolean tap(float x, float y, boolean lng);
        boolean swipe(float x1, float y1, float x2, float y2, long dur);
        boolean tapText(String text, boolean lng);
        boolean global(String action);
        boolean launch(String pkg);
        /** 届き方を返す: "activity"（画面が開いた） / "broadcast"（開けず、放送として送った） / "none"。 */
        String intent(String action, String data, String pkg);
        boolean type(String text);
        void wake();
        void keepAwake(long sec);
        void releaseAwake();
        String screenTexts();
        /** ユーザー補助サービスがつながっていて、画面を読んだり操作したりできる状態か。 */
        boolean ready();
    }

    private static Context app;
    private static Host host;
    private static JSONArray scripts = new JSONArray();
    private static final SecureRandom random = new SecureRandom();
    private static final Map<Integer, Thread> running = new HashMap<>();
    private static final Set<Integer> stopRequested = new HashSet<>();
    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static final Map<Integer, Runnable> pending = new HashMap<>();
    /** 実行中・待機中に同じトリガーが来て見送った回数。次の完了・失敗イベントに載せる。 */
    private static final Map<Integer, Integer> skipped = new HashMap<>();
    private static final ThreadLocal<List<Integer>> callStack = new ThreadLocal<>();
    public static final int MAX_STEPS = 10000;
    public static final long MAX_DURATION_MS = 300000;
    private static final Set<String> TRIGGER_FIELDS = new HashSet<>(java.util.Arrays.asList(
            "time", "pkg", "title", "text", "sub", "big", "key", "id", "tag", "name", "address"));
    private static final Set<String> EVENTS = new HashSet<>(java.util.Arrays.asList(
            "notification", "notification_removed", "bluetooth_connected", "bluetooth_disconnected"));

    private ScriptEngine() {}

    private static boolean loaded = false;
    public static synchronized void init(Context c, Host h) {
        app = c.getApplicationContext();
        ExecLog.ensure(app);
        if (h != null) host = h;
        if (!loaded) { load(); loaded = true; migrate(); }
    }

    private static File file() { return new File(app.getFilesDir(), "scripts.json"); }
    private static SharedPreferences prefs() {
        return app.getSharedPreferences("macro_state", Context.MODE_PRIVATE);
    }

    private static boolean loadFailed = false;
    private static synchronized void load() {
        File f = file();
        if (!f.exists()) { scripts = new JSONArray(); return; }
        try {
            byte[] b = new byte[(int) f.length()];
            try (FileInputStream in = new FileInputStream(f)) {
                int off = 0, n;
                while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
            }
            scripts = new JSONArray(new String(b, StandardCharsets.UTF_8));
        } catch (Exception e) {
            scripts = new JSONArray();
            String backup = "scripts.json.broken-" + System.currentTimeMillis();
            boolean moved = f.renameTo(new File(app.getFilesDir(), backup));
            if (!moved) loadFailed = true;
            try {
                JSONObject d = new JSONObject();
                d.put("file", "scripts.json");
                d.put("backup", moved ? backup : "");
                d.put("error", String.valueOf(e.getMessage()));
                EventQueue.post("storage_error", d);
            } catch (Exception ignored) {}
        }
    }

    private static synchronized void save() throws Exception {
        if (loadFailed) throw new IllegalStateException(
                "scripts.json is unreadable and could not be moved aside; not overwriting");
        File tmp = new File(app.getFilesDir(), "scripts.json.tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(scripts.toString(2).getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (!tmp.renameTo(file())) throw new IllegalStateException("scripts.json replace failed");
    }

    public static JSONObject state() throws Exception {
        JSONObject o = new JSONObject();
        for (Map.Entry<String, ?> e : prefs().getAll().entrySet()) {
            if (!e.getKey().startsWith("lastRun:") && !e.getKey().startsWith("migrated_")
                    && !e.getKey().equals("deleted_script_uids")) {
                o.put(e.getKey(), String.valueOf(e.getValue()));
            }
        }
        return o;
    }

    // ---------- 解析 ----------

    static final class Filter {
        String event = "", pkg = "", key = "", contains = "", titleContains = "", textContains = "";
    }
    static final class Parsed {
        boolean trigger;
        Filter on, cancelOn;
        long cooldownSec, delaySec;
        final List<String[]> onlyIf = new ArrayList<>(); // {key, EQUALS|NOT_EQUALS, value}
        int bodyStart; // 行index
        String summary = "";
    }

    private static String cmdOf(String line) {
        String t = stripComment(line).trim();
        int sp = 0;
        while (sp < t.length() && !Character.isWhitespace(t.charAt(sp))) sp++;
        return t.substring(0, sp).toUpperCase();
    }
    private static String restOf(String line) {
        String t = stripComment(line).trim();
        int sp = 0;
        while (sp < t.length() && !Character.isWhitespace(t.charAt(sp))) sp++;
        return sp < t.length() ? t.substring(sp + 1).trim() : "";
    }
    /** 先頭トークンを除いた残り（引用符はただの文字）。 */
    private static String remainder(String s) {
        String t = s.trim();
        int sp = 0;
        while (sp < t.length() && !Character.isWhitespace(t.charAt(sp))) sp++;
        return sp < t.length() ? t.substring(sp + 1).trim() : "";
    }
    private static List<String> tokens(String s) {
        List<String> out = new ArrayList<>();
        for (String p : s.trim().split("\\s+")) if (!p.isEmpty()) out.add(p);
        return out;
    }

    /** 囲みの外の # から行末までをコメントとして落とす。元の文は保存側に残る。 */
    private static String stripComment(String line) {
        boolean inQ = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQ && c == '\\' && i + 1 < line.length() && line.charAt(i + 1) == '"') { i++; continue; }
            if (c == '"') inQ = !inQ;
            else if (c == '#' && !inQ) return line.substring(0, i);
        }
        return line;
    }
    /** " で囲まれた自由文を1つ読む。\" だけを " に戻し、他の \ はそのまま。 */
    private static String quoted(String rest, int i, String correct) {
        String t = rest.trim();
        if (!t.startsWith("\"")) throw err(i + 1, "free text must be quoted", correct);
        StringBuilder sb = new StringBuilder();
        for (int k = 1; k < t.length(); k++) {
            char c = t.charAt(k);
            if (c == '\\' && k + 1 < t.length() && t.charAt(k + 1) == '"') { sb.append('"'); k++; continue; }
            if (c == '"') {
                if (!t.substring(k + 1).trim().isEmpty()) {
                    throw err(i + 1, "extra text after closing quote", correct);
                }
                return sb.toString();
            }
            sb.append(c);
        }
        throw err(i + 1, "unclosed quote", correct);
    }
    /** 引用符部分と、その後ろの残りを返す（INTENT用）。 */
    private static String[] quotedPrefix(String rest, int i, String correct) {
        String t = rest.trim();
        if (!t.startsWith("\"")) throw err(i + 1, "free text must be quoted", correct);
        StringBuilder sb = new StringBuilder();
        for (int k = 1; k < t.length(); k++) {
            char c = t.charAt(k);
            if (c == '\\' && k + 1 < t.length() && t.charAt(k + 1) == '"') { sb.append('"'); k++; continue; }
            if (c == '"') return new String[]{sb.toString(), t.substring(k + 1).trim()};
            sb.append(c);
        }
        throw err(i + 1, "unclosed quote", correct);
    }
    private static String quote(String v) { return "\"" + v.replace("\"", "\\\"") + "\""; }

    private static IllegalArgumentException err(int line, String msg, String correct) {
        return new IllegalArgumentException("line " + line + ": " + msg
                + (correct != null ? ". Correct form: " + correct : ""));
    }

    /** 登録時検査。通れば Parsed、だめなら行番号付きで例外。 */
    static Parsed parse(String text, Set<Integer> knownUids) {
        return parse(text, knownUids, false);
    }

    /**
     * strict は登録時だけ true。登録済みのスクリプトを実行時に読み直すときは false にして、
     * 検査を厳しくした版へ更新しても、前から動いていたスクリプトが黙って止まらないようにする。
     */
    static Parsed parse(String text, Set<Integer> knownUids, boolean strict) {
        String[] lines = text.split("\\r?\\n", -1);
        Parsed p = new Parsed();
        int first = -1;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            if (!t.isEmpty() && !t.startsWith("#")) { first = i; break; }
        }
        if (first < 0) throw err(1, "script is empty", "WAIT 1");
        p.trigger = cmdOf(lines[first]).equals("ON");
        int i = first;
        if (p.trigger) {
            Filter cur = null;
            for (; i < lines.length; i++) {
                String t = lines[i].trim();
                if (t.isEmpty()) { i++; break; }
                if (t.startsWith("#")) continue;
                checkLineCommon(lines[i], i + 1);
                String cmd = cmdOf(t), rest = restOf(t);
                switch (cmd) {
                    case "ON":
                        bare(rest, i, "ON notification");
                        if (p.on != null) throw err(i + 1, "ON appears twice", "one ON at the top");
                        if (!EVENTS.contains(rest)) throw err(i + 1, "unknown event " + rest,
                                "ON notification | notification_removed | bluetooth_connected | bluetooth_disconnected");
                        p.on = new Filter(); p.on.event = rest; cur = p.on; break;
                    case "CANCEL_ON":
                        bare(rest, i, "CANCEL_ON notification");
                        if (p.cancelOn != null) throw err(i + 1, "CANCEL_ON appears twice", "one CANCEL_ON");
                        if (!EVENTS.contains(rest)) throw err(i + 1, "unknown event " + rest,
                                "CANCEL_ON notification");
                        p.cancelOn = new Filter(); p.cancelOn.event = rest; cur = p.cancelOn; break;
                    case "PKG": need(cur, i); needArg(rest, i, "PKG com.example.app");
                        bare(rest, i, "PKG com.example.app");
                        noExtra(tokens(rest), 1, i, "PKG com.example.app");
                        cur.pkg = rest; break;
                    case "KEY": need(cur, i); cur.key = quoted(rest, i, "KEY \"$state:nav_key\"");

                        nonEmptyQuoted(cur.key, i, "KEY \"text\""); break;
                    case "CONTAINS": need(cur, i); cur.contains = quoted(rest, i, "CONTAINS \"到着予定\"");

                        nonEmptyQuoted(cur.contains, i, "CONTAINS \"text\""); break;
                    case "TITLE_CONTAINS": need(cur, i); cur.titleContains = quoted(rest, i, "TITLE_CONTAINS \"運転モード\"");

                        nonEmptyQuoted(cur.titleContains, i, "TITLE_CONTAINS \"text\""); break;
                    case "TEXT_CONTAINS": need(cur, i); cur.textContains = quoted(rest, i, "TEXT_CONTAINS \"text\"");

                        nonEmptyQuoted(cur.textContains, i, "TEXT_CONTAINS \"text\""); break;
                    case "COOLDOWN": p.cooldownSec = parseSec(rest, i, "COOLDOWN 60"); break;
                    case "DELAY": p.delaySec = parseSec(rest, i, "DELAY 15"); break;
                    case "ONLY_IF": {
                        String[] c = parseOnlyIf(rest, i);
                        if (strict) stateKey(c[0], i, "ONLY_IF nav_state EQUALS \"navigating\"");
                        p.onlyIf.add(c);
                        break;
                    }
                    default:
                        throw err(i + 1, cmd + " is not a header line; end the header with a blank line",
                                "ON notification_removed\\nPKG com.example.app\\n\\nSET nav_state \"idle\"");
                }
            }
            p.bodyStart = i;
        } else {
            p.bodyStart = 0;
        }
        validateBody(lines, p.bodyStart, knownUids, strict);
        p.summary = summarize(p);
        return p;
    }

    private static void need(Filter cur, int i) {
        if (cur == null) throw err(i + 1, "filter line before ON", "ON notification first");
    }
    private static void needArg(String rest, int i, String correct) {
        if (rest.isEmpty()) throw err(i + 1, "missing argument", correct);
    }
    private static long parseSec(String rest, int i, String correct) {
        try {
            long v = Long.parseLong(rest.trim());
            if (v < 0) throw new NumberFormatException();
            return v;
        } catch (Exception e) { throw err(i + 1, "seconds must be a whole number: " + rest, correct); }
    }
    private static String[] parseOnlyIf(String rest, int i) {
        List<String> tk = tokens(rest);
        if (tk.size() < 3 || !(tk.get(1).equals("EQUALS") || tk.get(1).equals("NOT_EQUALS"))) {
            throw err(i + 1, "needs EQUALS or NOT_EQUALS and a quoted value",
                    "ONLY_IF nav_state EQUALS \"navigating\"");
        }
        bare(tk.get(0), i, "ONLY_IF nav_state EQUALS \"navigating\"");
        return new String[]{tk.get(0), tk.get(1),
                quoted(remainder(remainder(rest)), i, "ONLY_IF nav_state EQUALS \"navigating\"")};
    }
    private static void checkLineCommon(String raw, int lineNo) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\$trigger:([A-Za-z0-9_]+)").matcher(raw);
        while (m.find()) {
            if (!TRIGGER_FIELDS.contains(m.group(1))) throw err(lineNo,
                    "unknown $trigger field " + m.group(1),
                    "$trigger:" + String.join(" | $trigger:", TRIGGER_FIELDS));
        }
    }

    /** 囲まない項目: " と $ は拒否（変数は囲んだ文字の中だけ）。 */
    private static void bare(String v, int i, String correct) {
        if (v.contains("\"")) throw err(i + 1,
                "do not quote this item; quotes are only for free text", correct);
        if (v.contains("$")) throw err(i + 1,
                "variables only work inside quoted text", correct);
    }
    private static void noExtra(List<String> tk, int max, int i, String correct) {
        if (tk.size() > max) throw err(i + 1, "too many arguments", correct);
    }
    private static void nonEmptyQuoted(String v, int i, String correct) {
        if (v.isEmpty()) throw err(i + 1,
                "empty text matches everything; write the actual text", correct);
    }

    /** 状態名は $state:<名前> で読める文字だけ。内部で使う名前は断る。 */
    private static void stateKey(String key, int i, String correct) {
        if (!key.matches("[A-Za-z0-9_]+")) throw err(i + 1,
                "state name \"" + key + "\" cannot be read back with $state: "
                + "(letters, digits and _ only)", correct);
        if (key.equals("deleted_script_uids") || key.startsWith("migrated_")) throw err(i + 1,
                "state name \"" + key + "\" is used by the app itself", correct);
    }
    /** 待ち時間: 0以上、1回の実行上限（300秒）以内の数。 */
    private static void waitSec(List<String> tk, int i, String correct) {
        double v = parseNum(tk, 0, i, correct);
        if (Double.isNaN(v) || Double.isInfinite(v) || v < 0) throw err(i + 1,
                "seconds must be a number from 0 to " + (MAX_DURATION_MS / 1000) + ": " + tk.get(0), correct);
        if (v * 1000 > MAX_DURATION_MS) throw err(i + 1,
                "a wait of " + tk.get(0) + " seconds can never finish: one run is limited to "
                + (MAX_DURATION_MS / 1000) + " seconds", correct);
    }
    private static void coord(List<String> tk, int idx, int i, String correct) {
        double v = parseNum(tk, idx, i, correct);
        if (Double.isNaN(v) || Double.isInfinite(v) || v < 0) throw err(i + 1,
                "coordinate must be a number 0 or greater: " + tk.get(idx), correct);
    }

    private static void validateBody(String[] lines, int start, Set<Integer> knownUids,
                                     boolean strict) {
        Set<String> labels = new HashSet<>();
        int ifDepth = 0;
        boolean finallySeen = false;
        for (int i = start; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            checkLineCommon(lines[i], i + 1);
            String cmd = cmdOf(t), rest = restOf(t);
            List<String> tk = tokens(rest);
            switch (cmd) {
                case "WAIT": parseNum(tk, 0, i, "WAIT 5"); noExtra(tk, 1, i, "WAIT 5");
                    bare(rest, i, "WAIT 5");
                    if (strict) waitSec(tk, i, "WAIT 5"); break;
                case "WAITTEXT": case "WAIT_FOR_TEXT": parseNum(tk, 0, i, cmd + " 20 \"ナビ開始\"");
                    if (strict) waitSec(tk, i, cmd + " 20 \"ナビ開始\"");
                    nonEmptyQuoted(quoted(remainder(rest), i, cmd + " 20 \"ナビ開始\""),
                            i, cmd + " 20 \"ナビ開始\""); break;
                case "SCREEN_ON": case "SCREEN_OFF": case "RELEASE_AWAKE":
                case "STOP": case "FINALLY":
                    noExtra(tk, 0, i, cmd);
                    if (cmd.equals("FINALLY")) {
                        if (finallySeen) throw err(i + 1, "FINALLY appears twice", "one FINALLY");
                        if (ifDepth > 0) throw err(i + 1,
                                "FINALLY inside IF never runs as cleanup",
                                "close the IF with END before FINALLY");
                        finallySeen = true;
                    }
                    break;
                case "WAKE": throw err(i + 1, "WAKE was renamed", "SCREEN_ON");
                case "LOCK": throw err(i + 1, "LOCK was renamed", "SCREEN_OFF");
                case "KEEP_AWAKE": if (!tk.isEmpty()) parseSec(tk.get(0), i, "KEEP_AWAKE 600");
                    noExtra(tk, 1, i, "KEEP_AWAKE 600"); break;
                case "GLOBAL": needArg(rest, i, "GLOBAL back");
                    bare(rest, i, "GLOBAL back"); noExtra(tk, 1, i, "GLOBAL back");
                    if (!java.util.Arrays.asList("back","home","recents","notifications",
                            "quicksettings","power","lock","screenshot").contains(rest)) {
                        throw err(i + 1, "unknown GLOBAL value " + rest,
                                "GLOBAL back | home | recents | notifications | "
                                + "quicksettings | power | lock | screenshot");
                    }
                    break;
                case "LAUNCH": needArg(rest, i, "LAUNCH com.example.app");
                    bare(rest, i, "LAUNCH com.example.app");
                    noExtra(tk, 1, i, "LAUNCH com.example.app"); break;
                case "INTENT": {
                    if (tk.isEmpty()) throw err(i + 1, "INTENT needs an action",
                            "INTENT android.intent.action.VIEW \"geo:0,0?q=place\"");
                    bare(tk.get(0), i, "INTENT android.intent.action.VIEW \"geo:0,0?q=place\"");
                    String afterAction = remainder(rest);
                    // 引用符の後ろにパッケージ名が続いてよいので、閉じ引用符まで読む
                    String[] qp = quotedPrefix(afterAction, i,
                            "INTENT android.intent.action.VIEW \"geo:0,0?q=place\"");
                    if (!qp[1].isEmpty()) {
                        bare(qp[1], i, "INTENT android.intent.action.VIEW \"geo:...\" com.example.app");
                        noExtra(tokens(qp[1]), 1, i,
                                "INTENT android.intent.action.VIEW \"geo:...\" com.example.app");
                    }
                    break;
                }
                case "TAP": case "LONGTAP":
                    parseNum(tk, 0, i, cmd + " 540 1200"); parseNum(tk, 1, i, cmd + " 540 1200");
                    noExtra(tk, 2, i, cmd + " 540 1200");
                    if (strict) { coord(tk, 0, i, cmd + " 540 1200"); coord(tk, 1, i, cmd + " 540 1200"); }
                    break;
                case "SWIPE":
                    for (int k = 0; k < 4; k++) {
                        parseNum(tk, k, i, "SWIPE 540 1600 540 600");
                        if (strict) coord(tk, k, i, "SWIPE 540 1600 540 600");
                    }
                    if (tk.size() > 4) parseSec(tk.get(4), i, "SWIPE 540 1600 540 600 300");
                    noExtra(tk, 5, i, "SWIPE 540 1600 540 600 300"); break;
                case "TAPTEXT": nonEmptyQuoted(quoted(rest, i, "TAPTEXT \"ナビ開始\""),
                        i, "TAPTEXT \"ナビ開始\""); break;
                case "TYPE": quoted(rest, i, "TYPE \"hello\""); break;
                case "SET":
                    if (tk.isEmpty()) throw err(i + 1, "SET needs a key", "SET nav_state \"idle\"");
                    bare(tk.get(0), i, "SET nav_state \"idle\"");
                    if (strict) stateKey(tk.get(0), i, "SET nav_state \"idle\"");
                    quoted(remainder(rest), i, "SET nav_state \"idle\""); break;
                case "EMIT":
                    if (tk.isEmpty()) throw err(i + 1, "EMIT needs an event name", "EMIT nav_start");
                    bare(tk.get(0), i, "EMIT nav_start");
                    if (!remainder(rest).isEmpty()) quoted(remainder(rest), i, "EMIT nav_start \"message\"");
                    break;
                case "CALL_MUSE": quoted(rest, i, "CALL_MUSE \"cannot decide: $trigger:title\""); break;
                case "LOG": quoted(rest, i, "LOG \"done\""); break;
                case "GET_TEXT": needArg(rest, i, "GET_TEXT nav_screen");
                    bare(rest, i, "GET_TEXT nav_screen");
                    noExtra(tk, 1, i, "GET_TEXT nav_screen");
                    if (strict) stateKey(tk.get(0), i, "GET_TEXT nav_screen"); break;
                case "EXTRACT":
                    if (tk.size() < 2) throw err(i + 1, "EXTRACT needs key and quoted regex",
                            "EXTRACT eta \"(\\d+)分\"");
                    bare(tk.get(0), i, "EXTRACT eta \"(\\d+)分\"");
                    if (strict) stateKey(tk.get(0), i, "EXTRACT eta \"(\\d+)分\"");
                    String regex = quoted(remainder(rest), i, "EXTRACT eta \"(\\d+)分\"");
                    try { java.util.regex.Pattern.compile(regex); }
                    catch (java.util.regex.PatternSyntaxException e) {
                        throw err(i + 1, "bad regex: " + e.getDescription(),
                                "EXTRACT eta \"(\\d+)分\"");
                    }
                    break;
                case "IF_STATE": {
                    String[] c = parseOnlyIf(rest, i);
                    if (strict) stateKey(c[0], i, "IF_STATE nav_state EQUALS \"navigating\"");
                    ifDepth++; break;
                }
                case "IF_TEXT": case "IF_NOT_TEXT":
                    nonEmptyQuoted(quoted(rest, i, cmd + " \"ナビ開始\""),
                            i, cmd + " \"ナビ開始\""); ifDepth++; break;
                case "END":
                    noExtra(tk, 0, i, "END");
                    if (ifDepth == 0) throw err(i + 1, "END without IF",
                            "IF_TEXT \"x\"\\nTAPTEXT \"x\"\\nEND");
                    ifDepth--; break;
                case "ONLY_IF": {
                    String[] c = parseOnlyIf(rest, i);
                    if (strict) stateKey(c[0], i, "ONLY_IF nav_state EQUALS \"navigating\"");
                    break;
                }
                case "LABEL":
                    needArg(rest, i, "LABEL retry");
                    bare(rest, i, "LABEL retry"); noExtra(tk, 1, i, "LABEL retry");
                    if (!labels.add(rest)) throw err(i + 1, "duplicate LABEL " + rest, "unique LABEL names");
                    break;
                case "GOTO": needArg(rest, i, "GOTO retry");
                    bare(rest, i, "GOTO retry"); noExtra(tk, 1, i, "GOTO retry"); break;
                case "RUN": {
                    bare(rest, i, "RUN 12345"); noExtra(tk, 1, i, "RUN 12345");
                    int uid;
                    try { uid = Integer.parseInt(rest.trim()); }
                    catch (Exception e) { throw err(i + 1, "RUN needs a script uid", "RUN 12345"); }
                    if (knownUids != null && !knownUids.contains(uid)) {
                        throw err(i + 1, "RUN target uid " + uid + " is not registered",
                                "register it first, then RUN its uid");
                    }
                    break;
                }
                case "ON": case "CANCEL_ON": case "PKG": case "KEY": case "CONTAINS":
                case "TITLE_CONTAINS": case "TEXT_CONTAINS": case "COOLDOWN": case "DELAY":
                    throw err(i + 1, cmd + " belongs in the header before the blank line",
                            "ON notification\\n" + cmd + " ...\\n\\n(body)");
                default:
                    throw err(i + 1, "unknown command " + cmd,
                            "see GET /reference/list");
            }
        }
        if (ifDepth > 0) throw err(lines.length, "IF without END (" + ifDepth + " open)",
                "close every IF with END");
        for (int i = start; i < lines.length; i++) {
            String t = lines[i].trim();
            if (cmdOf(t).equals("GOTO") && !labels.contains(restOf(t))) {
                throw err(i + 1, "GOTO target LABEL " + restOf(t) + " not found",
                        "LABEL " + restOf(t));
            }
        }
    }
    private static double parseNum(List<String> tk, int idx, int i, String correct) {
        if (idx >= tk.size()) throw err(i + 1, "missing number", correct);
        try { return Double.parseDouble(tk.get(idx)); }
        catch (Exception e) { throw err(i + 1, "not a number: " + tk.get(idx), correct); }
    }

    private static String summarize(Parsed p) {
        if (!p.trigger) return "task script (runs when called)";
        StringBuilder sb = new StringBuilder("trigger: ").append(p.on.event);
        if (!p.on.pkg.isEmpty()) sb.append(" from ").append(p.on.pkg);
        if (!p.on.contains.isEmpty()) sb.append(" containing \"").append(p.on.contains).append('"');
        if (!p.on.titleContains.isEmpty()) sb.append(" title containing \"").append(p.on.titleContains).append('"');
        if (!p.on.textContains.isEmpty()) sb.append(" text containing \"").append(p.on.textContains).append('"');
        if (!p.on.key.isEmpty()) sb.append(" key=").append(p.on.key);
        for (String[] c : p.onlyIf) sb.append("; only if ").append(c[0]).append(' ')
                .append(c[1].equals("EQUALS") ? "=" : "!=").append(' ').append(c[2]);
        if (p.delaySec > 0) sb.append("; after ").append(p.delaySec).append('s');
        if (p.cancelOn != null) {
            sb.append("; cancelled by ").append(p.cancelOn.event);
            if (!p.cancelOn.contains.isEmpty()) sb.append(" containing \"").append(p.cancelOn.contains).append('"');
        }
        if (p.cooldownSec > 0) sb.append("; cooldown ").append(p.cooldownSec).append('s');
        return sb.toString();
    }

    // ---------- 登録 ----------

    public static synchronized JSONArray list() {
        try {
            JSONArray out = new JSONArray(scripts.toString());
            for (int i = 0; i < out.length(); i++) {
                JSONObject s = out.optJSONObject(i);
                try {
                    Parsed p = parse(s.optString("text"), null);
                    s.put("kind", p.trigger ? "trigger" : "task");
                    s.put("summary", p.summary);
                    try { parse(s.optString("text"), null, true); }
                    catch (Exception strictFail) {
                        // 前の版で登録され、今の登録時検査には通らないもの。動きは前のまま
                        s.put("warning", "Registered before a stricter check; it still runs as before, "
                                + "but registering it again will be refused: " + strictFail.getMessage());
                    }
                } catch (Exception e) {
                    s.put("kind", "invalid");
                    s.put("summary", String.valueOf(e.getMessage()));
                }
            }
            return out;
        } catch (Exception e) { return new JSONArray(); }
    }

    private static int newUid() {
        Set<Integer> used = new HashSet<>();
        for (int i = 0; i < scripts.length(); i++) used.add(scripts.optJSONObject(i).optInt("uid"));
        for (String d : prefs().getString("deleted_script_uids", "").split(",")) {
            try { used.add(Integer.parseInt(d.trim())); } catch (Exception ignored) {}
        }
        int uid;
        do { uid = 10000 + random.nextInt(90000); } while (used.contains(uid));
        return uid;
    }

    private static Set<Integer> knownUids(int selfUid) {
        Set<Integer> u = new HashSet<>();
        for (int i = 0; i < scripts.length(); i++) u.add(scripts.optJSONObject(i).optInt("uid"));
        if (selfUid > 0) u.add(selfUid);
        return u;
    }

    public static synchronized JSONObject upsert(JSONObject script) throws Exception {
        String name = script.optString("name").trim();
        String title = script.optString("title").trim();
        String text = script.optString("text");
        String description = script.optString("description").trim();
        if (description.isEmpty()) description = script.optString("desc").trim();
        if (name.isEmpty()) throw new IllegalArgumentException("name required");
        if (title.isEmpty()) throw new IllegalArgumentException(
                "title required: ユーザーの言語でタイトルを書いてください"
                + " (write the title in the user's language)");
        if (description.isEmpty()) throw new IllegalArgumentException(
                "description required: 何をするためのスクリプトかユーザーの言語で書いてください"
                + " (write the description in the user's language)");
        if (text.isEmpty()) throw new IllegalArgumentException("text required");
        int uid = script.optInt("uid", 0);
        Parsed p = parse(text, knownUids(uid), true); // 検査に落ちたら登録しない
        script.put("name", name);
        script.put("title", title);
        script.put("description", description);
        script.remove("desc");
        script.put("syntaxVersion", 1);
        script.put("kind", p.trigger ? "trigger" : "task");
        if (p.trigger && p.cooldownSec == 0 && text.contains("CALL_MUSE")) {
            script.put("warning", "No COOLDOWN: every matching event calls Muse."
                    + " Identical calls are merged into one per minute; different ones are not.");
        } else {
            script.remove("warning");
        }
        script.put("summary", p.summary);
        boolean saidEnabled = script.has("enabled");
        if (!saidEnabled) script.put("enabled", true);
        // 誰がいつ止めたかは、アプリが持つ事実。送られてきた値では上書きさせない
        script.remove("disabledBy");
        script.remove("disabledAt");
        if (saidEnabled && !script.optBoolean("enabled", true)) {
            script.put("disabledBy", "api");
            script.put("disabledAt", System.currentTimeMillis());
        }
        script.put("updatedAt", System.currentTimeMillis());
        if (uid > 0) {
            for (int i = 0; i < scripts.length(); i++) {
                if (scripts.optJSONObject(i).optInt("uid") == uid) {
                    cancelPending(uid);
                    stop(uid);
                    JSONObject old = scripts.optJSONObject(i);
                    if (!saidEnabled) {
                        // 上書きは中身の差し替え。オン・オフは、言われない限り前のまま
                        // （本人が画面で止めたものを、修正の送り直しで勝手に動かさない）
                        script.put("enabled", old.optBoolean("enabled", true));
                        if (old.has("disabledBy")) script.put("disabledBy", old.optString("disabledBy"));
                        if (old.has("disabledAt")) script.put("disabledAt", old.optLong("disabledAt"));
                    }
                    long created = scripts.optJSONObject(i).optLong("createdAt", 0);
                    script.put("createdAt", created > 0 ? created : System.currentTimeMillis());
                    scripts.put(i, script);
                    save();
                    return script;
                }
            }
        } else {
            script.put("uid", newUid());
            script.put("createdAt", System.currentTimeMillis());
        }
        scripts.put(script);
        save();
        return script;
    }

    public static synchronized JSONObject delete(int uid) throws Exception {
        JSONArray next = new JSONArray();
        JSONObject deleted = null;
        for (int i = 0; i < scripts.length(); i++) {
            JSONObject s = scripts.optJSONObject(i);
            if (s.optInt("uid") == uid) deleted = s;
            else next.put(s);
        }
        scripts = next;
        if (deleted != null) {
            cancelPending(uid);
            stop(uid);
            save();
            String gone = prefs().getString("deleted_script_uids", "");
            prefs().edit().putString("deleted_script_uids",
                    gone.isEmpty() ? String.valueOf(uid) : gone + "," + uid).apply();
        }
        return deleted;
    }

    public static boolean setEnabled(int uid, boolean enabled) throws Exception {
        return setEnabled(uid, enabled, "api");
    }

    /** by: "owner_ui"（本人がアプリの画面で）または "api"（Museから）。 */
    public static synchronized boolean setEnabled(int uid, boolean enabled, String by) throws Exception {
        for (int i = 0; i < scripts.length(); i++) {
            JSONObject s = scripts.optJSONObject(i);
            if (s.optInt("uid") == uid) {
                if (!enabled) { cancelPending(uid); stop(uid); }
                if (enabled) {
                    s.remove("disabledBy");
                    s.remove("disabledAt");
                } else if (s.optBoolean("enabled", true) || !s.has("disabledBy")) {
                    s.put("disabledBy", by);
                    s.put("disabledAt", System.currentTimeMillis());
                }
                s.put("enabled", enabled);
                save();
                return true;
            }
        }
        return false;
    }

    /**
     * オフになっているスクリプトについて、応答に添える事実。オンなら null。
     * 本人が画面で止めたものは、そのことと時刻を言う。どうするかはMuseと本人の間で決める。
     */
    public static synchronized String offNote(int uid) {
        JSONObject s = find(uid);
        if (s == null || s.optBoolean("enabled", true)) return null;
        if ("owner_ui".equals(s.optString("disabledBy"))) {
            String at = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                    .format(new java.util.Date(s.optLong("disabledAt")));
            return "The owner turned this script off on the phone at " + at + ".";
        }
        return "This script is off.";
    }

    public static synchronized JSONObject find(int uid) {
        for (int i = 0; i < scripts.length(); i++) {
            JSONObject s = scripts.optJSONObject(i);
            if (s.optInt("uid") == uid) return s;
        }
        return null;
    }

    // ---------- トリガー ----------

    private static void cancelPending(int uid) {
        Runnable r = pending.remove(uid);
        if (r != null) handler.removeCallbacks(r);
    }

    private static String allText(JSONObject d) {
        return d.optString("title") + "\n" + d.optString("text") + "\n"
                + d.optString("sub") + "\n" + d.optString("big");
    }
    private static boolean matches(Filter f, String eventType, JSONObject d) {
        if (f == null || !f.event.equals(eventType)) return false;
        if (!f.pkg.isEmpty() && !f.pkg.equals(d.optString("pkg"))) return false;
        if (!f.contains.isEmpty()) {
            String n = expand(f.contains, d);
            if (n.isEmpty() || !allText(d).contains(n)) return false;
        }
        if (!f.titleContains.isEmpty()) {
            String n = expand(f.titleContains, d);
            if (n.isEmpty() || !d.optString("title").contains(n)) return false;
        }
        if (!f.textContains.isEmpty()) {
            String n = expand(f.textContains, d);
            if (n.isEmpty() || !d.optString("text").contains(n)) return false;
        }
        if (!f.key.isEmpty()) {
            String want = expand(f.key, d);
            if (want.isEmpty() || !want.equals(d.optString("key"))) return false;
        }
        return true;
    }
    private static boolean onlyIfOk(Parsed p, JSONObject trigger) {
        for (String[] c : p.onlyIf) {
            String cur = prefs().getString(c[0], "");
            boolean eq = cur.equals(expand(c[2], trigger));
            if (c[1].equals("EQUALS") != eq) return false;
        }
        return true;
    }

    /** 通知・Bluetoothイベントを受けてトリガースクリプトを評価する。 */
    public static synchronized void onEvent(String eventType, JSONObject data) {
        if (app == null) return;
        try {
            JSONArray snapshot = new JSONArray(scripts.toString());
            for (int i = 0; i < snapshot.length(); i++) {
                JSONObject s = snapshot.optJSONObject(i);
                Parsed p;
                try { p = parse(s.optString("text"), null); } catch (Exception e) { continue; }
                if (!p.trigger) continue;
                int uid = s.optInt("uid");
                if (matches(p.cancelOn, eventType, data)) cancelPending(uid);
                if (!s.optBoolean("enabled", true)) continue;
                if (!matches(p.on, eventType, data)) continue;
                if (!onlyIfOk(p, data)) continue; // 外れたらクールダウンは始めない
                long now = System.currentTimeMillis();
                long last = prefs().getLong("lastRun:" + uid, 0);
                if (p.cooldownSec > 0 && now - last < p.cooldownSec * 1000L) continue;
                synchronized (ScriptEngine.class) {
                    if (running.containsKey(uid) || pending.containsKey(uid)) {
                        // 1回ごとにイベントを積むと、毎秒更新される通知でキューが埋まる。数えるだけにする
                        Integer n = skipped.get(uid);
                        skipped.put(uid, n == null ? 1 : n + 1);
                        continue;
                    }
                }
                final JSONObject scriptCopy = s;
                final JSONObject dataCopy = new JSONObject(data.toString());
                if (p.delaySec > 0) {
                    Runnable r = () -> {
                        synchronized (ScriptEngine.class) { pending.remove(uid); }
                        try {
                            JSONObject cur = find(uid);
                            if (cur == null || !cur.optBoolean("enabled", true)) return;
                            Parsed p2 = parse(cur.optString("text"), null);
                            if (!onlyIfOk(p2, dataCopy)) return; // クールダウンも始めない
                            prefs().edit().putLong("lastRun:" + uid,
                                    System.currentTimeMillis()).apply();
                            run(uid, dataCopy);
                        } catch (Exception ignored) {}
                    };
                    synchronized (ScriptEngine.class) { pending.put(uid, r); }
                    handler.postDelayed(r, p.delaySec * 1000L);
                } else {
                    prefs().edit().putLong("lastRun:" + uid, now).apply();
                    run(uid, dataCopy);
                }
            }
        } catch (Exception ignored) {}
    }

    // ---------- 実行 ----------

    public static String run(int uid, JSONObject trigger) {
        JSONObject script;
        Thread t;
        synchronized (ScriptEngine.class) {
            script = find(uid);
            if (script == null) return "script_not_found";
            if (!script.optBoolean("enabled", true)) return "script_disabled";
            if (running.containsKey(uid)) return "already_running";
            final JSONObject sc = script;
            t = new Thread(() -> executeTop(sc, trigger), "musehands-script-" + uid);
            stopRequested.remove(uid);
            running.put(uid, t);
        }
        t.start();
        return null;
    }

    public static boolean stop(int uid) {
        Thread t;
        synchronized (ScriptEngine.class) {
            stopRequested.add(uid);
            t = running.get(uid);
        }
        if (t != null) t.interrupt();
        return t != null;
    }

    public static boolean isRunning(int uid) {
        synchronized (ScriptEngine.class) { return running.containsKey(uid); }
    }

    private static final ThreadLocal<Integer> cleanupDepth = new ThreadLocal<>();
    /** 最初に失敗した場所 {uid, 行}。RUNで呼ばれた子の中なら子のuid。 */
    private static final ThreadLocal<int[]> failOrigin = new ThreadLocal<>();
    /** 一番外のスクリプトから見た失敗行 {uid, 行}。子の失敗なら RUN の行。 */
    private static final ThreadLocal<int[]> failTop = new ThreadLocal<>();
    private static boolean stopRequestedForStack() {
        Integer cd = cleanupDepth.get();
        if (cd != null && cd > 0) return false; // FINALLY実行中は停止で打ち切らない
        List<Integer> stack = callStack.get();
        synchronized (ScriptEngine.class) {
            if (stack == null) return false;
            for (int u : stack) if (stopRequested.contains(u)) return true;
            return false;
        }
    }

    private static String expand(String s, JSONObject trigger) {
        if (s == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\$(state|trigger):([A-Za-z0-9_]+)").matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String v;
            if (m.group(1).equals("state")) v = prefs().getString(m.group(2), "");
            else v = trigger != null ? trigger.optString(m.group(2)) : "";
            v = v.replace('\r', ' ').replace('\n', ' ');
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(v));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** 実行時: 引用符で囲まれていれば中身、なければそのまま（移行前互換）。 */
    private static String unquote(String rest, int pc) {
        String t = rest.trim();
        if (!t.startsWith("\"")) return t;
        try { return quoted(t, pc, "\"text\""); }
        catch (Exception e) { return quotedPrefix(t, pc, "\"text\"")[0]; }
    }
    /**
     * 画面を読む・操作するコマンド用。ユーザー補助が切れているときは、
     * 「文字が無い」「タップに失敗した」と取り違えないよう、理由を言って止める。
     */
    private static Host hands(int pc) {
        Host h = host;
        if (h == null || !h.ready()) throw new IllegalStateException(
                "Accessibility is off, so the screen cannot be read or operated (line "
                + (pc + 1) + "). It is turned on in Android settings by the owner.");
        return h;
    }
    private static void require(boolean ok, String cmd, int pc) {
        if (!ok) throw new IllegalStateException(cmd + " failed line " + (pc + 1));
    }

    private static void executeTop(JSONObject script, JSONObject trigger) {
        int uid = script.optInt("uid");
        String name = script.optString("name");
        long started = System.currentTimeMillis();
        List<Integer> stack = new ArrayList<>();
        stack.add(uid);
        callStack.set(stack);
        failOrigin.remove();
        failTop.remove();
        try {
            executeBody(script, trigger, started);
            JSONObject d = new JSONObject();
            d.put("scriptUid", uid);
            d.put("scriptName", name);
            d.put("elapsedMs", System.currentTimeMillis() - started);
            int sk = takeSkipped(uid);
            if (sk > 0) d.put("skipped", sk);
            EventQueue.post("script_done", d);
            logRun(uid, name, trigger, "done");
        } catch (InterruptedException e) {
            postError(uid, name, "stopped");
            logRun(uid, name, trigger, "stopped at line " + failLine(uid));
        } catch (Exception e) {
            postError(uid, name, String.valueOf(e.getMessage()));
            logRun(uid, name, trigger, "error at line " + failLine(uid) + ": " + e.getMessage());
        } finally {
            cleanupDepth.remove();
            callStack.remove();
            synchronized (ScriptEngine.class) {
                running.remove(uid);
                stopRequested.remove(uid);
            }
        }
    }
    private static int failLine(int uid) {
        int[] top = failTop.get();
        return top != null && top[0] == uid ? top[1] : 0;
    }

    /** 実行1回を実行ログへ1行。本人とMuseが、後から「いつ何が動いたか」を見られるように。 */
    private static void logRun(int uid, String name, JSONObject trigger, String result) {
        try {
            Map<String, String> params = new java.util.LinkedHashMap<>();
            params.put("uid", String.valueOf(uid));
            params.put("name", name);
            if (trigger != null) params.put("trigger", trigger.optString("pkg"));
            ExecLog.record("", "script", params, result);
        } catch (Exception ignored) {}
    }

    private static int takeSkipped(int uid) {
        synchronized (ScriptEngine.class) {
            Integer n = skipped.remove(uid);
            return n == null ? 0 : n;
        }
    }

    private static void postError(int uid, String name, String error) {
        try {
            JSONObject d = new JSONObject();
            int[] top = failTop.get(), origin = failOrigin.get();
            d.put("scriptUid", uid);
            d.put("scriptName", name);
            d.put("line", top != null && top[0] == uid ? top[1] : 0);
            if (origin != null && origin[0] != uid) {
                // RUNで呼んだ子の中で失敗した。親の行は上の line（RUNの行）
                JSONObject child = find(origin[0]);
                d.put("failedUid", origin[0]);
                d.put("failedName", child != null ? child.optString("name") : "");
                d.put("failedLine", origin[1]);
            }
            d.put("error", error);
            int sk = takeSkipped(uid);
            if (sk > 0) d.put("skipped", sk);
            EventQueue.post("script_error", d);
        } catch (Exception ignored) {}
    }

    private static void executeBody(JSONObject script, JSONObject trigger, long started)
            throws Exception {
        Integer entryDepth = cleanupDepth.get();
        try {
            executeBodyInner(script, trigger, started);
        } finally {
            if (entryDepth == null) cleanupDepth.remove();
            else cleanupDepth.set(entryDepth);
        }
    }

    private static void executeBodyInner(JSONObject script, JSONObject trigger, long started)
            throws Exception {
        int syntax = script.optInt("syntaxVersion", 1);
        if (syntax != 1) {
            JSONObject d = new JSONObject();
            d.put("scriptUid", script.optInt("uid"));
            d.put("scriptName", script.optString("name"));
            d.put("message", "script syntax version " + syntax
                    + " is not understood by this app version; not run");
            EventQueue.post("call_muse", d);
            throw new IllegalStateException("unknown script syntax version " + syntax);
        }
        int uid = script.optInt("uid");
        String name = script.optString("name");
        String[] lines = script.optString("text").split("\\r?\\n", -1);
        Parsed p = parse(script.optString("text"), null);
        Map<String, Integer> labels = new HashMap<>();
        for (int i = p.bodyStart; i < lines.length; i++) {
            if (cmdOf(lines[i]).equals("LABEL")) labels.put(restOf(lines[i]), i);
        }
        int finallyIdx = -1;
        for (int i = p.bodyStart; i < lines.length; i++) {
            if (cmdOf(lines[i]).equals("FINALLY")) { finallyIdx = i; break; }
        }
        boolean finallyDone = false;
        String pendingError = null;
        boolean pendingStopped = false;
        int skipDepth = 0;
        int steps = 0;
        long deadlineBase = started;
        boolean failRecorded = false;
        for (int pc = p.bodyStart; pc < lines.length; pc++) {
          try {
            if (stopRequestedForStack()) throw new InterruptedException("stopped");
            if (System.currentTimeMillis() - deadlineBase > MAX_DURATION_MS) {
                throw new IllegalStateException("duration limit exceeded (300s)");
            }
            if (++steps > MAX_STEPS) throw new IllegalStateException("step limit exceeded (10000)");
            String line = lines[pc].trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String cmd = cmdOf(line);
            String restRaw = restOf(line);
            if (skipDepth > 0) {
                if (cmd.equals("IF_STATE") || cmd.equals("IF_TEXT") || cmd.equals("IF_NOT_TEXT")) skipDepth++;
                else if (cmd.equals("END")) skipDepth--;
                continue;
            }
            List<String> a = new ArrayList<>();
            a.add(cmd);
            for (String arg : tokens(restRaw)) a.add(expand(arg, trigger));
            String rest = expand(unquote(restRaw, pc), trigger);
            String restAfter1 = expand(unquote(remainder(restRaw), pc), trigger);
            switch (cmd) {
                case "LABEL": case "END": break;
                case "STOP":
                    pc = (finallyIdx >= 0 && !finallyDone && pc < finallyIdx)
                            ? finallyIdx - 1 : lines.length;
                    break;
                case "GOTO": {
                    Integer target = labels.get(a.get(1));
                    if (target == null) throw new IllegalArgumentException("label not found: " + a.get(1));
                    pc = target;
                    break;
                }
                case "IF_STATE": {
                    String[] c = parseOnlyIf(restRaw, pc);
                    boolean eq = prefs().getString(c[0], "").equals(expand(c[2], trigger));
                    if (c[1].equals("EQUALS") != eq) skipDepth = 1;
                    break;
                }
                case "IF_TEXT":
                    if (rest.isEmpty() || !hands(pc).screenTexts().contains(rest)) skipDepth = 1;
                    break;
                case "IF_NOT_TEXT":
                    if (!rest.isEmpty() && hands(pc).screenTexts().contains(rest)) skipDepth = 1;
                    break;
                case "ONLY_IF": {
                    String[] c = parseOnlyIf(restRaw, pc);
                    boolean eq = prefs().getString(c[0], "").equals(expand(c[2], trigger));
                    if (c[1].equals("EQUALS") != eq) {
                        pc = (finallyIdx >= 0 && !finallyDone && pc < finallyIdx)
                                ? finallyIdx - 1 : lines.length;
                    }
                    break;
                }
                case "RUN": {
                    int targetUid = Integer.parseInt(a.get(1));
                    List<Integer> stack = callStack.get();
                    if (stack == null) { stack = new ArrayList<>(); callStack.set(stack); }
                    if (stack.contains(targetUid)) {
                        throw new IllegalStateException("RUN cycle at line " + (pc + 1)
                                + ": uid " + targetUid);
                    }
                    if (stack.size() >= 8) {
                        throw new IllegalStateException("RUN nested too deep at line " + (pc + 1));
                    }
                    JSONObject target;
                    synchronized (ScriptEngine.class) {
                        target = find(targetUid);
                        if (target == null) throw new IllegalStateException(
                                "RUN failed line " + (pc + 1) + ": script_not_found");
                        if (!target.optBoolean("enabled", true)) throw new IllegalStateException(
                                "RUN failed line " + (pc + 1) + ": script_disabled");
                        if (running.containsKey(targetUid)) throw new IllegalStateException(
                                "RUN failed line " + (pc + 1) + ": already_running");
                        running.put(targetUid, Thread.currentThread());
                        stopRequested.remove(targetUid);
                    }
                    stack.add(targetUid);
                    try {
                        executeBody(target, trigger, started);
                    } catch (InterruptedException e) {
                        throw e;
                    } catch (Exception e) {
                        throw new IllegalStateException("RUN uid " + targetUid
                                + " failed (called from line " + (pc + 1) + "): "
                                + e.getMessage());
                    } finally {
                        stack.remove(stack.size() - 1);
                        synchronized (ScriptEngine.class) {
                            running.remove(targetUid);
                            stopRequested.remove(targetUid);
                        }
                    }
                    break;
                }
                case "WAIT": {
                    long waitMs = (long) (Double.parseDouble(a.get(1)) * 1000);
                    long waitEnd = System.currentTimeMillis() + waitMs;
                    if (waitEnd - deadlineBase > MAX_DURATION_MS) {
                        throw new IllegalStateException("duration limit exceeded (300s)");
                    }
                    while (System.currentTimeMillis() < waitEnd) {
                        if (stopRequestedForStack()) throw new InterruptedException("stopped");
                        try {
                            Thread.sleep(Math.min(250, Math.max(1, waitEnd - System.currentTimeMillis())));
                        } catch (InterruptedException ie) {
                            Integer cd = cleanupDepth.get();
                            if (cd != null && cd > 0) { Thread.interrupted(); break; }
                            throw ie;
                        }
                    }
                    break;
                }
                case "WAITTEXT": case "WAIT_FOR_TEXT": {
                    double sec = Double.parseDouble(a.get(1));
                    String needle = restAfter1;
                    long deadline = System.currentTimeMillis() + (long) (sec * 1000);
                    if (deadline - deadlineBase > MAX_DURATION_MS) {
                        throw new IllegalStateException("duration limit exceeded (300s)");
                    }
                    boolean found = false;
                    while (System.currentTimeMillis() <= deadline) {
                        if (stopRequestedForStack()) throw new InterruptedException("stopped");
                        if (!needle.isEmpty()
                                && hands(pc).screenTexts().contains(needle)) { found = true; break; }
                        try { Thread.sleep(500); }
                        catch (InterruptedException ie) {
                            Integer cd = cleanupDepth.get();
                            if (cd != null && cd > 0) { Thread.interrupted(); break; }
                            throw ie;
                        }
                    }
                    prefs().edit().putString("last_waittext", found ? "found" : "timeout").apply();
                    if (!found && cmd.equals("WAITTEXT")) throw new IllegalStateException(
                            "WAITTEXT timeout line " + (pc + 1) + ": " + needle);
                    break;
                }
                case "GET_TEXT": {
                    String texts = hands(pc).screenTexts();
                    if (texts.length() > 8000) texts = texts.substring(0, 8000);
                    prefs().edit().putString(a.get(1), texts).apply();
                    break;
                }
                case "EXTRACT": {
                    String texts = hands(pc).screenTexts();
                    java.util.regex.Matcher mm = java.util.regex.Pattern
                            .compile(restAfter1).matcher(texts);
                    String value = "";
                    boolean found = mm.find();
                    if (found) value = mm.groupCount() >= 1 && mm.group(1) != null
                            ? mm.group(1) : mm.group();
                    prefs().edit().putString(a.get(1), value)
                            .putString("last_extract", found ? "found" : "not_found").apply();
                    break;
                }
                case "SCREEN_ON": if (host != null) host.wake(); break;
                case "KEEP_AWAKE": if (host != null) host.keepAwake(a.size() > 1 ? Long.parseLong(a.get(1)) : 600); break;
                case "RELEASE_AWAKE": if (host != null) host.releaseAwake(); break;
                case "SCREEN_OFF": require(hands(pc).global("lock"), cmd, pc); break;
                case "GLOBAL": require(hands(pc).global(a.get(1)), cmd, pc); break;
                case "LAUNCH": require(hands(pc).launch(a.get(1)), cmd, pc); break;
                case "INTENT": {
                    String[] qp = quotedPrefix(remainder(restRaw), pc,
                            "INTENT android.intent.action.VIEW \"geo:0,0?q=place\"");
                    String how = hands(pc).intent(a.get(1), expand(qp[0], trigger), qp[1]);
                    // 「失敗」とだけ言うと、何も送られていないように読める。起きたことを言う
                    if ("broadcast".equals(how)) throw new IllegalStateException(
                            "INTENT line " + (pc + 1) + ": no activity accepted it, so it was sent as a "
                            + "broadcast. Whether anything received it is unknown.");
                    if (!"activity".equals(how)) throw new IllegalStateException(
                            "INTENT line " + (pc + 1) + ": it could not be sent at all.");
                    break;
                }
                case "TAP":
                    require(hands(pc).tap(Float.parseFloat(a.get(1)), Float.parseFloat(a.get(2)), false), cmd, pc);
                    break;
                case "LONGTAP":
                    require(hands(pc).tap(Float.parseFloat(a.get(1)), Float.parseFloat(a.get(2)), true), cmd, pc);
                    break;
                case "SWIPE":
                    require(hands(pc).swipe(Float.parseFloat(a.get(1)), Float.parseFloat(a.get(2)),
                            Float.parseFloat(a.get(3)), Float.parseFloat(a.get(4)),
                            a.size() > 5 ? Long.parseLong(a.get(5)) : 300), cmd, pc);
                    break;
                case "TAPTEXT": require(hands(pc).tapText(rest, false), cmd, pc); break;
                case "TYPE": require(hands(pc).type(rest), cmd, pc); break;
                case "SET":
                    prefs().edit().putString(a.get(1), restAfter1).apply();
                    break;
                case "EMIT": {
                    JSONObject d = new JSONObject();
                    d.put("scriptUid", uid);
                    d.put("scriptName", name);
                    d.put("message", restAfter1);
                    if (trigger != null) d.put("trigger", trigger);
                    EventQueue.post(a.get(1), d);
                    break;
                }
                case "CALL_MUSE": {
                    JSONObject d = new JSONObject();
                    d.put("scriptUid", uid);
                    d.put("scriptName", name);
                    d.put("message", rest);
                    d.put("line", pc + 1);
                    if (trigger != null) d.put("trigger", trigger);
                    EventQueue.post("call_muse", d);
                    break;
                }
                case "LOG": {
                    JSONObject d = new JSONObject();
                    d.put("scriptUid", uid);
                    d.put("scriptName", name);
                    d.put("message", rest);
                    EventQueue.post("script_log", d);
                    break;
                }
                case "FINALLY":
                    finallyDone = true;
                    cleanupDepth.set((cleanupDepth.get() == null ? 0 : cleanupDepth.get()) + 1);
                    break;
                default:
                    throw new IllegalArgumentException("unknown command line " + (pc + 1) + ": " + cmd);
            }
          } catch (Exception e) {
            // 外から止められた最中の失敗（タップ待ちが割り込みで false になる等）は、
            // 「TAP failed」ではなく「止められた」と報告する
            if (!(e instanceof InterruptedException) && stopRequestedForStack()) {
                e = new InterruptedException("stopped");
            }
            // 失敗した行は、ここで一度だけ覚える。FINALLY の後始末を走らせた後でも変わらない
            if (!failRecorded) {
                failRecorded = true;
                if (failOrigin.get() == null) failOrigin.set(new int[]{uid, pc + 1});
                failTop.set(new int[]{uid, pc + 1});
            }
            if (finallyIdx >= 0 && !finallyDone && pc < finallyIdx) {
                finallyDone = true;
                if (e instanceof InterruptedException) pendingStopped = true;
                else pendingError = String.valueOf(e.getMessage());
                synchronized (ScriptEngine.class) { stopRequested.remove(uid); }
                Thread.interrupted();
                cleanupDepth.set((cleanupDepth.get() == null ? 0 : cleanupDepth.get()) + 1);
                skipDepth = 0;
                steps = 0;
                deadlineBase = System.currentTimeMillis();
                pc = finallyIdx;
                continue;
            }
            throw e;
          }
        }
        if (finallyDone && (pendingStopped || pendingError != null)) {
            Integer cd = cleanupDepth.get();
            if (cd != null && cd > 0) cleanupDepth.set(cd - 1);
        }
        if (pendingStopped) throw new InterruptedException("stopped");
        if (pendingError != null) throw new IllegalStateException(pendingError);
    }

    // ---------- 移行（旧マクロ・旧スクリプト） ----------

    private static synchronized void migrate() {
        try {
            boolean v1 = prefs().getBoolean("migrated_unified_v1", false);
            boolean v2 = prefs().getBoolean("migrated_quoted_v2", false);
            if (v1 && v2) return;
            boolean changed = false;
            // 旧スクリプト: WAKE/LOCK改名、IF次の1行→IF〜END
            for (int i = 0; i < scripts.length(); i++) {
                JSONObject s = scripts.optJSONObject(i);
                String text = s.optString("text");
                String converted = convertOldScript(text);
                if (!converted.equals(text)) { s.put("text", converted); changed = true; }
            }
            // 旧マクロ→トリガースクリプト（macros.json自体は残す）
            File mf = new File(app.getFilesDir(), "macros.json");
            if (!v1 && mf.exists()) {
                byte[] b = new byte[(int) mf.length()];
                try (FileInputStream in = new FileInputStream(mf)) {
                    int off = 0, n;
                    while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
                }
                JSONArray macros = new JSONArray(new String(b, StandardCharsets.UTF_8));
                for (int i = 0; i < macros.length(); i++) {
                    JSONObject m = macros.optJSONObject(i);
                    if (m == null) continue;
                    String name = m.optString("name");
                    boolean exists = false;
                    for (int j = 0; j < scripts.length(); j++) {
                        if (name.equals(scripts.optJSONObject(j).optString("name"))) exists = true;
                    }
                    if (exists) continue;
                    JSONObject s = new JSONObject();
                    s.put("name", name);
                    s.put("title", m.optString("title", name));
                    String desc = m.optString("description");
                    s.put("description", desc.isEmpty() ? "旧マクロから移行: " + name : desc);
                    s.put("text", convertMacro(m));
                    s.put("enabled", m.optBoolean("enabled", true));
                    s.put("uid", newUid());
                    s.put("createdAt", System.currentTimeMillis());
                    s.put("updatedAt", System.currentTimeMillis());
                    scripts.put(s);
                    changed = true;
                }
            }
            if (!v2) {
                for (int i = 0; i < scripts.length(); i++) {
                    JSONObject sc = scripts.optJSONObject(i);
                    String text = sc.optString("text");
                    String converted = convertToQuoted(text);
                    if (!converted.equals(text)) { sc.put("text", converted); changed = true; }
                }
            }
            if (changed) save();
            prefs().edit().putBoolean("migrated_unified_v1", true)
                    .putBoolean("migrated_quoted_v2", true).apply();
        } catch (Exception e) {
            try {
                JSONObject d = new JSONObject();
                d.put("file", "migration");
                d.put("error", String.valueOf(e.getMessage()));
                EventQueue.post("storage_error", d);
            } catch (Exception ignored) {}
        }
    }

    private static String convertOldScript(String text) {
        String[] lines = text.split("\\r?\\n", -1);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            String cmd = cmdOf(t);
            if (cmd.equals("WAKE")) { out.add("SCREEN_ON"); continue; }
            if (cmd.equals("LOCK")) { out.add("SCREEN_OFF"); continue; }
            if (cmd.equals("IF_STATE") || cmd.equals("IF_TEXT") || cmd.equals("IF_NOT_TEXT")) {
                // 次の非空・非コメント行を包む（既にENDが続く新形式ならそのまま）
                int j = i + 1;
                while (j < lines.length && (lines[j].trim().isEmpty()
                        || lines[j].trim().startsWith("#"))) j++;
                boolean alreadyBlock = false;
                for (int k = j; k < lines.length; k++) {
                    if (lines[k].trim().equalsIgnoreCase("END")) { alreadyBlock = true; break; }
                    if (cmdOf(lines[k]).startsWith("IF_")) break;
                }
                out.add(lines[i]);
                if (!alreadyBlock && j < lines.length) {
                    for (int k = i + 1; k <= j; k++) out.add(lines[k]);
                    out.add("END");
                    i = j;
                }
                continue;
            }
            out.add(lines[i]);
        }
        return String.join("\n", out);
    }

    /** 旧形式（引用符なし）の自由文を引用符で囲む。既に囲まれていればそのまま。 */
    private static String convertToQuoted(String text) {
        String[] lines = text.split("\r?\n", -1);
        List<String> out = new ArrayList<>();
        for (String line : lines) {
            String t = stripComment(line).trim();
            String cmd = cmdOf(line);
            String rest = restOf(line);
            String converted = line;
            try {
                switch (cmd) {
                    case "CONTAINS": case "TITLE_CONTAINS": case "TEXT_CONTAINS":
                    case "KEY": case "TAPTEXT": case "TYPE": case "CALL_MUSE": case "LOG":
                    case "IF_TEXT": case "IF_NOT_TEXT":
                        if (!rest.startsWith("\"")) converted = cmd + " " + quote(rest);
                        break;
                    case "SET": case "EXTRACT":
                        if (!remainder(rest).startsWith("\""))
                            converted = cmd + " " + tokens(rest).get(0) + " " + quote(remainder(rest));
                        break;
                    case "EMIT":
                        if (!remainder(rest).isEmpty() && !remainder(rest).startsWith("\""))
                            converted = cmd + " " + tokens(rest).get(0) + " " + quote(remainder(rest));
                        break;
                    case "WAITTEXT": case "WAIT_FOR_TEXT":
                        if (!remainder(rest).startsWith("\""))
                            converted = cmd + " " + tokens(rest).get(0) + " " + quote(remainder(rest));
                        break;
                    case "ONLY_IF": case "IF_STATE": {
                        List<String> tk = tokens(rest);
                        if (tk.size() >= 3 && !remainder(remainder(rest)).startsWith("\""))
                            converted = cmd + " " + tk.get(0) + " " + tk.get(1) + " "
                                    + quote(remainder(remainder(rest)));
                        break;
                    }
                    case "INTENT": {
                        List<String> tk = tokens(rest);
                        if (tk.size() >= 2 && !remainder(rest).startsWith("\"")) {
                            converted = cmd + " " + tk.get(0) + " " + quote(tk.get(1))
                                    + (tk.size() > 2 ? " " + tk.get(2) : "");
                        }
                        break;
                    }
                    default: break;
                }
            } catch (Exception ignored) {}
            out.add(converted);
        }
        return String.join("\n", out);
    }

    private static String convertMacro(JSONObject m) throws Exception {
        StringBuilder sb = new StringBuilder();
        JSONObject trigger = m.optJSONObject("trigger");
        appendFilter(sb, "ON", trigger);
        JSONObject cancel = m.optJSONObject("cancelTrigger");
        if (cancel != null) appendFilter(sb, "CANCEL_ON", cancel);
        if (m.optLong("cooldownSec", 0) > 0) sb.append("COOLDOWN ").append(m.optLong("cooldownSec")).append('\n');
        if (m.optLong("delaySec", 0) > 0) sb.append("DELAY ").append(m.optLong("delaySec")).append('\n');
        JSONObject cond = m.optJSONObject("condition");
        if (cond != null) {
            for (String kind : new String[]{"stateEquals", "stateNotEquals"}) {
                JSONObject mm = cond.optJSONObject(kind);
                if (mm == null) continue;
                Iterator<String> ks = mm.keys();
                while (ks.hasNext()) {
                    String k = ks.next();
                    sb.append("ONLY_IF ").append(k).append(' ')
                      .append(kind.equals("stateEquals") ? "EQUALS" : "NOT_EQUALS")
                      .append(' ').append(quote(mm.optString(k))).append('\n');
                }
            }
        }
        sb.append('\n');
        JSONArray actions = m.optJSONArray("actions");
        if (actions != null) {
            for (int i = 0; i < actions.length(); i++) {
                JSONObject a = actions.optJSONObject(i);
                if (a == null) continue;
                String type = a.optString("type");
                if (type.equals("set_state")) {
                    String v = a.optString("value");
                    if (v.equals("$key")) v = "$trigger:key";
                    else if (v.equals("$title")) v = "$trigger:title";
                    else if (v.equals("$text")) v = "$trigger:text";
                    sb.append("SET ").append(a.optString("key")).append(' ').append(quote(v)).append('\n');
                } else if (type.equals("emit")) {
                    sb.append("EMIT ").append(a.optString("event", "macro_event")).append('\n');
                } else if (type.equals("run_script")) {
                    sb.append("RUN ").append(a.optInt("uid")).append('\n');
                }
            }
        }
        return sb.toString();
    }
    private static void appendFilter(StringBuilder sb, String head, JSONObject f) {
        if (f == null) { sb.append(head).append(" notification\n"); return; }
        sb.append(head).append(' ').append(f.optString("event", "notification")).append('\n');
        if (!f.optString("pkg").isEmpty()) sb.append("PKG ").append(f.optString("pkg")).append('\n');
        if (!f.optString("keyEqualsState").isEmpty())
            sb.append("KEY ").append(quote("$state:" + f.optString("keyEqualsState"))).append('\n');
        if (!f.optString("contains").isEmpty()) sb.append("CONTAINS ").append(quote(f.optString("contains"))).append('\n');
        if (!f.optString("titleContains").isEmpty()) sb.append("TITLE_CONTAINS ").append(quote(f.optString("titleContains"))).append('\n');
        if (!f.optString("textContains").isEmpty()) sb.append("TEXT_CONTAINS ").append(quote(f.optString("textContains"))).append('\n');
    }
}
