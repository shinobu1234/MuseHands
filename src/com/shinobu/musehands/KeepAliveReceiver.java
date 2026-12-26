package com.shinobu.musehands;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 15分ごとの自己点検アラーム受け口。 */
public class KeepAliveReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        KeepAlive.selfCheck(c);
    }
}
