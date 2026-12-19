package com.ilysha44.domruintercom;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Reliable AlarmManager wake receiver for Android 12-15 / Samsung One UI.
 * Uses PendingIntent.getBroadcast() (NEVER blocked by Android 14 FGS background start restrictions!).
 */
public final class ProxWakeReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        SipForegroundService.dispatchWakePulse(context);
    }
}
