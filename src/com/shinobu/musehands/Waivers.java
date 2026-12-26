package com.shinobu.musehands;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

/** 「確認なしでやってもいいよ」と言われたことのリスト。
 *  ユーザーが画面から取り消すと waiver_revoked イベントでMuseへ通知する。 */
public final class Waivers {
    private Waivers() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("waivers", Context.MODE_PRIVATE);
    }

    public static synchronized JSONArray list(Context c) {
        try { return new JSONArray(prefs(c).getString("list", "[]")); }
        catch (Exception e) { return new JSONArray(); }
    }

    private static synchronized void save(Context c, JSONArray a) {
        prefs(c).edit().putString("list", a.toString()).apply();
    }

    public static synchronized JSONObject add(Context c, String scope, String note) throws Exception {
        JSONArray a = list(c);
        for (int i = 0; i < a.length(); i++) {
            if (scope.equals(a.optJSONObject(i).optString("scope"))) return a.optJSONObject(i);
        }
        JSONObject w = new JSONObject();
        w.put("scope", scope);
        w.put("note", note == null ? "" : note);
        w.put("grantedAt", System.currentTimeMillis());
        a.put(w);
        save(c, a);
        return w;
    }

    /** 取り消し。成功したら waiver_revoked を発行してMuseへ知らせる。 */
    public static synchronized boolean revoke(Context c, String scope, String by) {
        JSONArray a = list(c);
        JSONArray next = new JSONArray();
        boolean found = false;
        for (int i = 0; i < a.length(); i++) {
            JSONObject w = a.optJSONObject(i);
            if (scope.equals(w.optString("scope"))) found = true;
            else next.put(w);
        }
        if (found) {
            save(c, next);
            try {
                JSONObject d = new JSONObject();
                d.put("scope", scope);
                d.put("revokedBy", by);
                d.put("message", "The owner withdrew this standing permission: " + scope
                        + ". Do not do it again without the owner's explicit agreement. "
                        + "If you need it, ask the owner.");
                EventQueue.post("waiver_revoked", d);
            } catch (Exception ignored) {}
        }
        return found;
    }
}
