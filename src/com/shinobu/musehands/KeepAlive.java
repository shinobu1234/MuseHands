package com.shinobu.musehands;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;

/** FGS開始・15分自己点検アラーム・状態記録の共通処理。 */
public final class KeepAlive {
    public static final String PREFS = "abridge";
    public static final String KEY_LAST_SELF_CHECK = "lastSelfCheck";
    public static final String KEY_RELAY_ENABLED = "relayEnabled";
    public static final String KEY_RELAY_URL = "relayUrl";
    public static final long SELF_CHECK_INTERVAL_MS = 15L * 60L * 1000L;

    private KeepAlive() {}

    public static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Android 12+のFGS開始制限で失敗しても落ちないよう、例外はすべて飲む。 */
    public static boolean startFgs(Context c) {
        try {
            Intent i = new Intent(c, KeepAliveService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static void scheduleSelfCheck(Context c) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(c, KeepAliveReceiver.class);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(c, 8767, i, flags);
            long at = System.currentTimeMillis() + SELF_CHECK_INTERVAL_MS;
            boolean exact = false;
            if (Build.VERSION.SDK_INT >= 31) {
                try { exact = am.canScheduleExactAlarms(); } catch (Throwable ignored) {}
            } else if (Build.VERSION.SDK_INT >= 23) {
                exact = true;
            }
            if (exact && Build.VERSION.SDK_INT >= 23) {
                try {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
                    return;
                } catch (Throwable ignored) {
                    // 権限不足等は通常アラームへフォールバック
                }
            }
            if (Build.VERSION.SDK_INT >= 23) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else {
                am.set(AlarmManager.RTC_WAKEUP, at, pi);
            }
        } catch (Throwable ignored) {}
    }

    /** 自己点検本体。時刻を記録し、FGS・サーバー・中継ポーリングを立て直して次回を予約する。 */
    public static void selfCheck(Context c) {
        try {
            prefs(c).edit().putLong(KEY_LAST_SELF_CHECK, System.currentTimeMillis()).apply();
        } catch (Throwable ignored) {}
        startFgs(c);
        BridgeService.ensureServer();
        RelayPoller.refreshIfNeeded(c);
        scheduleSelfCheck(c);
    }

    public static void startAll(Context c) {
        startFgs(c);
        scheduleSelfCheck(c);
        RelayPoller.refresh(c);
    }

    public static long lastSelfCheck(Context c) {
        try { return prefs(c).getLong(KEY_LAST_SELF_CHECK, 0L); }
        catch (Throwable t) { return 0L; }
    }
}
