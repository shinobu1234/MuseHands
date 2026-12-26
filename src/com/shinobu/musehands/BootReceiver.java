package com.shinobu.musehands;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        // AccessibilityService and NotificationListener are bound by the system
        // after boot if enabled. FGS開始はAndroid 12+の制限で失敗する場合があるため
        // try/catch済みのKeepAlive経由で試み、自己点検アラームも予約する。
        BridgeService.token(c);
        KeepAlive.startAll(c);
    }
}
