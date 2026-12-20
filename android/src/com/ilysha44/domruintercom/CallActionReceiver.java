package com.ilysha44.domruintercom;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.widget.Toast;

public final class CallActionReceiver extends BroadcastReceiver {
    public static final String ACTION_OPEN = "com.ilysha44.domruintercom.ACTION_OPEN";
    public static final String ACTION_DECLINE = "com.ilysha44.domruintercom.ACTION_DECLINE";
    public static final String EXTRA_FROM_PERSISTENT = "from_persistent";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        boolean fromPersistent = intent.getBooleanExtra(EXTRA_FROM_PERSISTENT, false);

        // Security: persistent 24/7 notification button must not open door while device is locked
        if (ACTION_OPEN.equals(action) && fromPersistent) {
            try {
                KeyguardManager km = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
                if (km != null && km.isKeyguardLocked()) {
                    Toast.makeText(context, "Разблокируйте телефон для открытия двери", Toast.LENGTH_SHORT).show();
                    return;
                }
            } catch (Exception ignored) {}
        }

        // 0ms instant stop of vibration, ringtone, notification & SIP INVITE!
        SipForegroundService.stopAllRingingNow(context);

        if (ACTION_OPEN.equals(action)) {
            final PendingResult pr = goAsync();
            final Context appCtx = context.getApplicationContext();
            PowerManager.WakeLock wl = null;
            try {
                PowerManager pm = (PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "domru:notif_open");
                    wl.acquire(9_000L);
                }
            } catch (Exception ignored) {}
            final PowerManager.WakeLock wlFinal = wl;
            new Thread(() -> {
                try {
                    boolean ok = DomruApi.openDoorFast(appCtx);
                    new Handler(Looper.getMainLooper()).post(() ->
                        Toast.makeText(appCtx, ok ? "Дверь открыта!" : "Ошибка открытия двери", Toast.LENGTH_SHORT).show()
                    );
                } finally {
                    if (wlFinal != null) {
                        try { if (wlFinal.isHeld()) wlFinal.release(); } catch (Exception ignored) {}
                    }
                    pr.finish();
                }
            }, "NotifDoorOpen").start();
        }
    }
}
