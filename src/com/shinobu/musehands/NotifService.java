package com.shinobu.musehands;

import android.app.Notification;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.Deque;

public class NotifService extends NotificationListenerService {
    private static final Deque<JSONObject> items = new ArrayDeque<>();
    public static NotifService instance;

    @Override public void onListenerConnected() {
        instance = this;
        BridgeService.postServiceState(this, "notification_listener", true);
        BridgeService.ensureServer();
        KeepAlive.startAll(this);
    }

    @Override public void onListenerDisconnected() {
        BridgeService.postServiceState(this, "notification_listener", false);
        instance = null;
    }

    @Override public void onNotificationPosted(StatusBarNotification sbn) {
        try {
            Notification n = sbn.getNotification();
            Bundle ex = n.extras;
            JSONObject o = new JSONObject();
            o.put("time", sbn.getPostTime());
            o.put("pkg", sbn.getPackageName());
            o.put("title", (ex.getCharSequence(Notification.EXTRA_TITLE) == null ? "" : ex.getCharSequence(Notification.EXTRA_TITLE).toString()));
            o.put("text", (ex.getCharSequence(Notification.EXTRA_TEXT) == null ? "" : ex.getCharSequence(Notification.EXTRA_TEXT).toString()));
            o.put("sub", (ex.getCharSequence(Notification.EXTRA_SUB_TEXT) == null ? "" : ex.getCharSequence(Notification.EXTRA_SUB_TEXT).toString()));
            o.put("big", (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) == null ? "" : ex.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()));
            o.put("key", sbn.getKey());
            o.put("id", sbn.getId());
            o.put("tag", sbn.getTag() == null ? "" : sbn.getTag());
            synchronized (items) {
                items.addLast(o);
                while (items.size() > 100) items.removeFirst();
            }
            EventQueue.post("notification", o);
            ScriptEngine.init(this, BridgeService.instance);
            ScriptEngine.onEvent("notification", o);
        } catch (Exception ignored) {}
    }

    @Override public void onNotificationRemoved(StatusBarNotification sbn) {
        try {
            Notification n = sbn.getNotification();
            Bundle ex = n.extras;
            JSONObject o = new JSONObject();
            o.put("time", System.currentTimeMillis());
            o.put("pkg", sbn.getPackageName());
            o.put("title", (ex.getCharSequence(Notification.EXTRA_TITLE) == null ? "" : ex.getCharSequence(Notification.EXTRA_TITLE).toString()));
            o.put("text", (ex.getCharSequence(Notification.EXTRA_TEXT) == null ? "" : ex.getCharSequence(Notification.EXTRA_TEXT).toString()));
            o.put("sub", (ex.getCharSequence(Notification.EXTRA_SUB_TEXT) == null ? "" : ex.getCharSequence(Notification.EXTRA_SUB_TEXT).toString()));
            o.put("big", (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) == null ? "" : ex.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()));
            o.put("key", sbn.getKey());
            o.put("id", sbn.getId());
            o.put("tag", sbn.getTag() == null ? "" : sbn.getTag());
            EventQueue.post("notification_removed", o);
            ScriptEngine.init(this, BridgeService.instance);
            ScriptEngine.onEvent("notification_removed", o);
        } catch (Exception ignored) {}
    }

    public static JSONArray dump() {
        JSONArray a = new JSONArray();
        synchronized (items) { for (JSONObject o : items) a.put(o); }
        return a;
    }
}
