package com.ilysha44.domruintercom;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.widget.Toast;

public final class CallActionReceiver extends BroadcastReceiver {
    public static final String ACTION_OPEN = "com.ilysha44.domruintercom.ACTION_OPEN";
    public static final String ACTION_DECLINE = "com.ilysha44.domruintercom.ACTION_DECLINE";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        // 0ms instant stop of vibration, ringtone, notification & SIP INVITE!
        SipForegroundService.stopAllRingingNow(context);

        if (ACTION_OPEN.equals(intent.getAction())) {
            final PendingResult pr = goAsync();
            new Thread(() -> {
                boolean ok = DomruApi.openDoor(context);
                new android.os.Handler(android.os.Looper.getMainLooper()).post(() ->
                    Toast.makeText(context, ok ? "Дверь открыта!" : "Ошибка открытия двери", Toast.LENGTH_SHORT).show()
                );
                pr.finish();
            }).start();
        }
    }
}
