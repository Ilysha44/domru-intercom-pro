package com.ilysha44.domruintercom;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;

public final class SipForegroundService extends Service {
    public static final String CH_SERVICE = "domru_sip_service";
    public static final String CH_CALL = "domru_incoming_call_v2";
    public static final int NOTIF_SERVICE_ID = 101;
    public static final int NOTIF_CALL_ID = 202;
    public static final int NOTIF_AUTO_OPEN_ID = 303;

    public static final String ACTION_RESTART_SIP = "com.ilysha44.domruintercom.RESTART_SIP";
    public static final String ACTION_ANCHOR_POS = "com.ilysha44.domruintercom.ANCHOR_POS";
    public static final String ACTION_ANCHOR_HOME = "com.ilysha44.domruintercom.ANCHOR_HOME";
    public static final String ACTION_FORCE_ARM = "com.ilysha44.domruintercom.FORCE_ARM";
    public static final String ACTION_RING_ENDED = "com.ilysha44.domruintercom.RING_ENDED";
    public static final String ACTION_SIP_STATUS = "com.ilysha44.domruintercom.SIP_STATUS";
    public static final String ACTION_PROX_STATUS = "com.ilysha44.domruintercom.PROX_STATUS";

    private static volatile SipForegroundService instance;
    private static volatile boolean sipRegistered = false;
    private static volatile boolean isRinging = false;
    private static volatile ProximityGyroController.Telemetry lastTelemetry = new ProximityGyroController.Telemetry();

    private DomruSipClient sipClient;
    private ProximityGyroController proxController;
    private Vibrator vibrator;
    private Ringtone ringtone;
    private PowerManager.WakeLock wakeLock;
    private ConnectivityManager.NetworkCallback netCallback;
    private long lastNotifProxUpdateMs = 0L;
    private String lastNotifSummary = "";
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable autoStopRingRunnable = () -> stopAllRingingNow(this);

    public static boolean isSipRegistered() { return sipRegistered; }
    public static boolean isCurrentlyRinging() { return isRinging; }
    public static String getLastProxStatus() { return lastTelemetry != null ? lastTelemetry.statusText : ""; }
    public static boolean isLastProxInZone() { return lastTelemetry != null && lastTelemetry.inZone; }
    public static ProximityGyroController.Telemetry getLastTelemetry() { return lastTelemetry; }

    public static void anchorCurrentPositionNow(Context ctx) {
        SipForegroundService svc = instance;
        if (svc != null && svc.proxController != null) {
            svc.promoteForeground(sipRegistered);
            svc.proxController.anchorHere();
            return;
        }
        if (!Prefs.isConfigured(ctx)) return;
        Intent i = new Intent(ctx.getApplicationContext(), SipForegroundService.class);
        i.setAction(ACTION_ANCHOR_POS);
        if (Build.VERSION.SDK_INT >= 26) ctx.getApplicationContext().startForegroundService(i);
        else ctx.getApplicationContext().startService(i);
    }

    public static void anchorHomeApartmentNow(Context ctx) {
        SipForegroundService svc = instance;
        if (svc != null && svc.proxController != null) {
            svc.promoteForeground(sipRegistered);
            svc.proxController.anchorHomeApartment();
            return;
        }
        if (!Prefs.isConfigured(ctx)) return;
        Intent i = new Intent(ctx.getApplicationContext(), SipForegroundService.class);
        i.setAction(ACTION_ANCHOR_HOME);
        if (Build.VERSION.SDK_INT >= 26) ctx.getApplicationContext().startForegroundService(i);
        else ctx.getApplicationContext().startService(i);
    }

    public static void forceArmForTestNow(Context ctx) {
        SipForegroundService svc = instance;
        if (svc != null && svc.proxController != null) {
            svc.promoteForeground(sipRegistered);
            svc.proxController.forceArmForTest();
            return;
        }
        if (!Prefs.isConfigured(ctx)) return;
        Intent i = new Intent(ctx.getApplicationContext(), SipForegroundService.class);
        i.setAction(ACTION_FORCE_ARM);
        if (Build.VERSION.SDK_INT >= 26) ctx.getApplicationContext().startForegroundService(i);
        else ctx.getApplicationContext().startService(i);
    }

    public static void startOrRefresh(Context ctx) {
        if (!Prefs.isConfigured(ctx)) return;
        Intent i = new Intent(ctx.getApplicationContext(), SipForegroundService.class);
        i.setAction(ACTION_RESTART_SIP);
        if (Build.VERSION.SDK_INT >= 26) ctx.getApplicationContext().startForegroundService(i);
        else ctx.getApplicationContext().startService(i);
    }

    /** Starts service ONLY if not already alive (never resets armed/RF state on MainActivity.onResume!). */
    public static void ensureRunning(Context ctx) {
        if (!Prefs.isConfigured(ctx)) return;
        SipForegroundService svc = instance;
        if (svc != null) {
            svc.promoteForeground(sipRegistered);
            return;
        }
        startOrRefresh(ctx);
    }

    /** Called directly by ProxWakeReceiver (PendingIntent.getBroadcast) — NEVER blocked on Android 14! */
    public static void dispatchWakePulse(Context ctx) {
        SipForegroundService svc = instance;
        if (svc != null && svc.proxController != null) {
            svc.proxController.onWakePulse();
            return;
        }
        if (!Prefs.isConfigured(ctx) || !Prefs.isProxEnabled(ctx)) return;
        try {
            Intent i = new Intent(ctx.getApplicationContext(), SipForegroundService.class);
            i.setAction(ProximityGyroController.ACTION_PROX_WAKE_TICK);
            if (Build.VERSION.SDK_INT >= 26) ctx.getApplicationContext().startForegroundService(i);
            else ctx.getApplicationContext().startService(i);
        } catch (Exception ignored) {}
    }

    public static String getBgLogText() {
        return ProximityGyroController.getDiagLogText();
    }

    /** Instant 0ms kill-switch for vibration, ringtone, call notification, and SIP INVITE! */
    public static void stopAllRingingNow(Context ctx) {
        isRinging = false;
        SipForegroundService svc = instance;
        if (svc != null) {
            svc.stopLocalAlertAndDecline();
        } else {
            try {
                Vibrator v = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
                if (v != null) v.cancel();
                NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(NOTIF_CALL_ID);
            } catch (Exception ignored) {}
        }
        Intent ended = new Intent(ACTION_RING_ENDED);
        ended.setPackage(ctx.getPackageName());
        ctx.sendBroadcast(ended);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        createChannels();
        promoteForeground(false);
        registerNetworkCallback();
        proxController = new ProximityGyroController(this, new ProximityGyroController.Callback() {
            @Override
            public void onTelemetry(ProximityGyroController.Telemetry t) {
                lastTelemetry = t;
                Intent st = new Intent(ACTION_PROX_STATUS);
                st.setPackage(getPackageName());
                st.putExtra("status", t.statusText);
                st.putExtra("x", t.posX);
                st.putExtra("y", t.posY);
                st.putExtra("z", t.posZ);
                st.putExtra("distance", t.distanceMeters);
                st.putExtra("heading", t.headingDeg);
                st.putExtra("steps", t.steps);
                st.putExtra("in_zone", t.inZone);
                st.putExtra("armed", t.armedForReturn);
                st.putExtra("anchored", t.anchored);
                st.putExtra("has_baro", t.hasBarometer);
                st.putExtra("gps_dist", t.gpsDistMeters);
                st.putExtra("rf_mode", t.rfMode);
                st.putExtra("calibrating", t.calibrating);
                st.putExtra("rf_pct", t.rfMatchPct);
                st.putExtra("rf_thresh", t.rfThresholdPct);
                st.putExtra("ble_m", t.bleMatched);
                st.putExtra("ble_t", t.bleTotal);
                st.putExtra("wifi_m", t.wifiMatched);
                st.putExtra("wifi_t", t.wifiTotal);
                st.putExtra("home_pct", t.homeMatchPct);
                st.putExtra("has_home_rf", t.hasHomeProfile);
                st.putExtra("on_home_wifi", t.onHomeWifi);
                st.putExtra("wifi_age_s", t.wifiAgeSec);
                st.putExtra("wifi_throttled", t.wifiThrottled);
                sendBroadcast(st);
                maybeUpdateNotifWithTelemetry(t);
            }

            @Override
            public void onAutoDoorTriggered(String reason) {
                showAutoOpenNotification(reason);
            }
        });
    }

    private void promoteForeground(boolean online) {
        Notification n = buildServiceNotification(online);
        if (Build.VERSION.SDK_INT >= 29) {
            int fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            if (Prefs.isProxEnabled(this) && ProximityGyroController.hasLocationPermission(this)) {
                fgsType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            }
            try {
                startForeground(NOTIF_SERVICE_ID, n, fgsType);
                return;
            } catch (Exception ignored) {}
        }
        startForeground(NOTIF_SERVICE_ID, n);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!Prefs.isConfigured(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        promoteForeground(sipRegistered);
        String act = (intent != null) ? intent.getAction() : null;
        if (ProximityGyroController.ACTION_PROX_WAKE_TICK.equals(act)) {
            if (proxController != null) {
                proxController.onWakePulse();
            }
            return START_STICKY;
        }
        if (ACTION_ANCHOR_POS.equals(act)) {
            if (proxController != null) {
                proxController.anchorHere();
            }
        } else if (ACTION_ANCHOR_HOME.equals(act)) {
            if (proxController != null) {
                proxController.anchorHomeApartment();
            }
        } else if (ACTION_FORCE_ARM.equals(act)) {
            if (proxController != null) {
                proxController.forceArmForTest();
            }
        } else if (proxController != null && !proxController.isCalibrating()) {
            proxController.startOrRefresh();
        }
        if (sipClient == null || ACTION_RESTART_SIP.equals(act)) {
            connectSipAsync();
        }
        return START_STICKY;
    }

    private void registerNetworkCallback() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            netCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    if (sipClient != null) sipClient.reconnectNow();
                }
            };
            cm.registerDefaultNetworkCallback(netCallback);
        } catch (Exception ignored) {}
    }

    private void connectSipAsync() {
        if (sipClient != null) {
            sipClient.stop();
            sipClient = null;
        }
        sipRegistered = false;
        updateServiceNotification(false);

        new Thread(() -> {
            DomruApi.SipCreds creds = DomruApi.provisionSipDevice(this);
            if (creds == null) return;
            DomruSipClient client = new DomruSipClient(creds.realm, creds.login, creds.password, new DomruSipClient.Listener() {
                @Override
                public void onSipStatus(boolean registered) {
                    sipRegistered = registered;
                    updateServiceNotification(registered);
                    Intent st = new Intent(ACTION_SIP_STATUS);
                    st.setPackage(getPackageName());
                    st.putExtra("registered", registered);
                    sendBroadcast(st);
                }

                @Override
                public void onRingStart(String callId) {
                    handleIncomingRing(callId);
                }

                @Override
                public void onRingEnd(String callId) {
                    stopAllRingingNow(SipForegroundService.this);
                }
            });
            sipClient = client;
            client.start();
        }, "SipProvision").start();
    }

    private void handleIncomingRing(String callId) {
        // Courier Mode auto-open!
        long courierUntil = Prefs.getCourierUntil(this);
        if (courierUntil > System.currentTimeMillis()) {
            Prefs.setCourierUntil(this, 0L);
            if (sipClient != null) sipClient.declineActiveCall();
            new Thread(() -> DomruApi.openDoor(this), "CourierOpen").start();
            return;
        }

        // Quiet hours (DND): suppress ringtone, vibration & full-screen wake at night
        if (Prefs.isDndNow(this)) {
            return;
        }

        isRinging = true;
        mainHandler.removeCallbacks(autoStopRingRunnable);
        mainHandler.postDelayed(autoStopRingRunnable, 35_000L);

        // Wake screen briefly
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.FULL_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE, "domru:call");
                wakeLock.acquire(10_000L);
            }
        } catch (Exception ignored) {}

        startVibrationAndRingtone();
        showIncomingCallNotification();

        // Also launch full-screen incoming call activity immediately!
        try {
            Intent callIntent = new Intent(this, IncomingCallActivity.class);
            callIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(callIntent);
        } catch (Exception ignored) {}
    }

    private void startVibrationAndRingtone() {
        mainHandler.post(() -> {
            if (!isRinging) return;
            if (Prefs.isVibrateOnCall(this)) {
                try {
                    if (vibrator != null && vibrator.hasVibrator()) {
                        long[] pattern = new long[]{0, 450, 350, 450, 800};
                        if (Build.VERSION.SDK_INT >= 26) {
                            vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0));
                        } else {
                            vibrator.vibrate(pattern, 0);
                        }
                    }
                } catch (Exception ignored) {}
            }
            if (Prefs.isSoundOnCall(this)) {
                try {
                    Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
                    if (ringtone != null && ringtone.isPlaying()) ringtone.stop();
                    ringtone = RingtoneManager.getRingtone(this, uri);
                    if (ringtone != null) {
                        if (Build.VERSION.SDK_INT >= 28) ringtone.setLooping(true);
                        ringtone.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build());
                        ringtone.play();
                    }
                } catch (Exception ignored) {}
            }
        });
    }

    private void stopLocalAlertAndDecline() {
        mainHandler.removeCallbacks(autoStopRingRunnable);
        if (sipClient != null) sipClient.declineActiveCall();
        try {
            if (vibrator != null) vibrator.cancel();
        } catch (Exception ignored) {}
        mainHandler.post(() -> {
            try {
                if (vibrator != null) vibrator.cancel();
            } catch (Exception ignored) {}
            try {
                if (ringtone != null) {
                    ringtone.stop();
                    ringtone = null;
                }
            } catch (Exception ignored) {}
            try {
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(NOTIF_CALL_ID);
            } catch (Exception ignored) {}
            try {
                if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
            } catch (Exception ignored) {}
        });
    }

    private void showIncomingCallNotification() {
        Intent fullIntent = new Intent(this, IncomingCallActivity.class);
        fullIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent fullPi = PendingIntent.getActivity(this, 1, fullIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent openIntent = new Intent(this, CallActionReceiver.class);
        openIntent.setAction(CallActionReceiver.ACTION_OPEN);
        PendingIntent openPi = PendingIntent.getBroadcast(this, 2, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent declineIntent = new Intent(this, CallActionReceiver.class);
        declineIntent.setAction(CallActionReceiver.ACTION_DECLINE);
        PendingIntent declinePi = PendingIntent.getBroadcast(this, 3, declineIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification n = new Notification.Builder(this, CH_CALL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Звонок в домофон!")
            .setContentText(Prefs.getLabel(this))
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setAutoCancel(false)
            .setFullScreenIntent(fullPi, true)
            .setContentIntent(fullPi)
            .addAction(new Notification.Action.Builder(null, "Открыть дверь", openPi).build())
            .addAction(new Notification.Action.Builder(null, "Сбросить", declinePi).build())
            .build();

        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_CALL_ID, n);
    }

    private void maybeUpdateNotifWithTelemetry(ProximityGyroController.Telemetry t) {
        if (t == null || !Prefs.isProxEnabled(this) || !t.rfMode) return;
        String summary;
        if (t.onHomeWifi) summary = "🏠 Дом. Wi-Fi (защита)";
        else if (t.armedForReturn) summary = "⚡ ВЗВЕДЁН • RF " + t.rfMatchPct + "% • Wi-Fi " + t.wifiMatched + "/" + t.wifiTotal;
        else summary = "RF " + t.rfMatchPct + "% • Wi-Fi " + t.wifiMatched + "/" + t.wifiTotal;

        long now = System.currentTimeMillis();
        if (!summary.equals(lastNotifSummary) && (now - lastNotifProxUpdateMs >= 6_000L)) {
            lastNotifSummary = summary;
            lastNotifProxUpdateMs = now;
            updateServiceNotification(sipRegistered);
        }
    }

    private Notification buildServiceNotification(boolean online) {
        Intent i = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent openIntent = new Intent(this, CallActionReceiver.class);
        openIntent.setAction(CallActionReceiver.ACTION_OPEN);
        PendingIntent openPi = PendingIntent.getBroadcast(this, 11, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String text;
        if (online) {
            text = (Prefs.isProxEnabled(this) && !lastNotifSummary.isEmpty())
                ? ("SIP онлайн • " + lastNotifSummary)
                : "SIP онлайн • Мгновенный вызов";
        } else {
            text = "Подключение к домофону...";
        }
        return new Notification.Builder(this, CH_SERVICE)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(Prefs.getLabel(this))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .addAction(new Notification.Action.Builder(null, "🔓 Открыть", openPi).build())
            .build();
    }

    private void updateServiceNotification(boolean online) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_SERVICE_ID, buildServiceNotification(online));
    }

    private void createChannels() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        NotificationChannel svc = new NotificationChannel(CH_SERVICE, "Фоновый SIP домофона", NotificationManager.IMPORTANCE_LOW);
        svc.setShowBadge(false);
        nm.createNotificationChannel(svc);

        NotificationChannel call = new NotificationChannel(CH_CALL, "Входящий звонок домофона", NotificationManager.IMPORTANCE_HIGH);
        call.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        // Ringtone & vibration are controlled directly so we can kill them in 0ms!
        call.setSound(null, null);
        call.enableVibration(false);
        nm.createNotificationChannel(call);
    }

    private void showAutoOpenNotification(String reason) {
        try {
            Notification n = new Notification.Builder(this, CH_SERVICE)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("🔓 Дверь открыта")
                .setContentText(reason)
                .setAutoCancel(true)
                .build();
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_AUTO_OPEN_ID, n);
        } catch (Exception ignored) {}
    }

    @Override
    public void onDestroy() {
        stopLocalAlertAndDecline();
        if (proxController != null) proxController.stop();
        if (sipClient != null) sipClient.stop();
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null && netCallback != null) cm.unregisterNetworkCallback(netCallback);
        } catch (Exception ignored) {}
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
