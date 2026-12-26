package com.shinobu.musehands;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;

import org.json.JSONObject;

/** Bluetooth接続・切断をイベント化し、トリガースクリプトへ渡す（v0.12）。 */
public final class BluetoothReceiver extends BroadcastReceiver {
    private static BluetoothReceiver instance;

    public static synchronized void register(Context c) {
        if (instance != null) return;
        instance = new BluetoothReceiver();
        IntentFilter f = new IntentFilter();
        f.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        f.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        try { c.getApplicationContext().registerReceiver(instance, f); }
        catch (Exception ignored) { instance = null; }
    }

    @Override public void onReceive(Context context, Intent intent) {
        try {
            BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            String name = "";
            String address = "";
            if (device != null) {
                address = device.getAddress() != null ? device.getAddress() : "";
                try { name = device.getName() != null ? device.getName() : ""; }
                catch (SecurityException ignored) {}
            }
            boolean connected = BluetoothDevice.ACTION_ACL_CONNECTED.equals(intent.getAction());
            JSONObject o = new JSONObject();
            o.put("time", System.currentTimeMillis());
            o.put("pkg", "bluetooth");
            o.put("title", name);
            o.put("text", address);
            o.put("name", name);
            o.put("address", address);
            o.put("key", address);
            String type = connected ? "bluetooth_connected" : "bluetooth_disconnected";
            EventQueue.post(type, o);
            ScriptEngine.init(context, BridgeService.instance);
            ScriptEngine.onEvent(type, o);
        } catch (Exception ignored) {}
    }
}
