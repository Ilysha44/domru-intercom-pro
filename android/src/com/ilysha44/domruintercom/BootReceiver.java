package com.ilysha44.domruintercom;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Prefs.isConfigured(context)) {
            SipForegroundService.startOrRefresh(context);
        }
    }
}
