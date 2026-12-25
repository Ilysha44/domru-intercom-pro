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

import java.util.concurrent.atomic.AtomicInteger;

public final class SipForegroundService extends Service {
    public static final String CH_SERVICE = "domru_sip_service";
    public static final String CH_CALL = "domru_incoming_call_v2";
    public static final int NOTIF_SERVICE_ID = 101;
    public static final int NOTIF_CALL_ID = 202;
    public static final int NOTIF_AUTO_OPEN_ID = 303;

    public static final String ACTION_RESTART_SIP = "com.ilysha44.domruintercom.RESTART_SIP";
    public static final String ACTION_REFRESH_PROX = "com.ilysha44.domruintercom.REFRESH_PROX";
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

    private final Object sipLock = new Object();
    private final AtomicInteger sipGen = new AtomicInteger(0);
    private volatile DomruSipClient sipClient;
    private volatile boolean sipProvisioning = false;
    private volatile boolean destroyed = false;
    private long sipRetryBackoffMs = 5_000L;

    private ProximityGyroController proxController;
    private Vibrator vibrator;
    private Ringtone ringtone;
    private PowerManager.WakeLock callWakeLock;
    private ConnectivityManager.NetworkCallback netCallback;
    private final Object notifLock = new Object();
    private long lastNotifProxUpdateMs = 0L;
    private String lastNotifSummary = "";
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable autoStopRingRunnable = () -> {
        isRinging = false;
        stopLocalAlert(false);
        Intent ended = new Intent(ACTION_RING_ENDED);
        ended.setPackage(getPackageName());
        sendBroadcast(ended);
    };
    private final Runnable retrySipRunnable = () -> {
        if (!destroyed && sipClient == null && !sipProvisioning && Prefs.isConfigured(this)) {
            connectSipAsync();
        }
    };

    public static boolean isSipRegistered() { return sipRegistered; }
    public static boolean isCurrentlyRinging() { return isRinging; }
    public static String getLastProxStatus() { return lastTelemetry != null ? lastTelemetry.statusText : ""; }
    public static boolean isLastProxInZone() { return lastTelemetry != null && lastTelemetry.inZone; }
    public static ProximityGyroController.Telemetry getLastTelemetry() { return lastTelemetry; }

    private static void safeStartFgs(Context ctx, Intent i) {
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.getApplicationContext().startForegroundService(i);
            else ctx.getApplicationContext().startService(i);
        } catch (Exception ignored) {
            // Prevents ForegroundServiceStartNotAllowedException crash on Android 12-14 background starts
        }
    }

    public static void anchorCurrentPositionNow(Context ctx) {
        SipForegroundService svc = instance;
        if (svc != null && svc.proxController != null) {
            svc.promoteForeground(sipRegistered, true);
            svc.proxController.anchorHere();
            return;
        }
        if (!Prefs.isConfigured(ctx)) return;
        Intent i = new Intent(ctx.getApplicationContext(), SipForegroundService.class);
        i.setAction(ACTION_ANCHOR_POS);
        safeStartFgs(ctx, i);
    }

    public static void anchorHomeApartmentNow(Context ctx) {
        SipForegroundService svc = instance;
        if (svc != null && svc.proxController != null) {
            svc.promoteForeground(sipRegistered, true);
            svc.proxController.anchorHomeApartment();
            return;
        }
        if (!Prefs.isConfigured(ctx)) return;
        Intent i = new Intent(ctx.getApplicationContext(), SipForegroundService.class);
        i.setAction(ACTION_ANCHOR_HOME);
        safeStartFgs(ctx, i);
    }

    public static void forceArmForTestNow(Context ctx) {
        SipForegroundService svc = instance;
        if (svc != null && svc.proxController != null) {
            svc.promoteForeground(sipRegistered, true);
            svc.proxController.forceArmForTest();
            return;
        }
        if (!Prefs.isConfigured(ctx)) return;
        Intent i = new Intent(ctx.getApplicationContext(), SipForegroundService.class);
        i.setAction(ACTION_FORCE_ARM);
        safeStartFgs(ctx, i);
    }

    public static void startOrRefresh(Context ctx) {
        if (!Prefs.isConfigured(ctx)) return;
        Intent i = new Intent(ctx.getApplicationContext(), SipForegroundService.class);
        i.setAction(ACTION_RESTART_SIP);
        safeStartFgs(ctx, i);
    }

    /** Refreshes proximity/tracker settings ONLY, without tearing down an active SIP connection! */
    public static void refreshProxOnly(Context ctx) {
        if (!Prefs.isConfigured(ctx)) return;
        SipForegroundService svc = instance;
        if (svc != null && svc.proxController != null) {
            svc.promoteForeground(sipRegistered, true);
            svc.proxController.startOrRefresh();
            if (svc.sipClient == null && !svc.sipProvisioning) {
                svc.connectSipAsync();
            }
            return;
        }
        Intent i = new Intent(ctx.getApplicationContext(), SipForegroundService.class);
        i.setAction(ACTION_REFRESH_PROX);
        safeStartFgs(ctx, i);
    }

    /** Starts service if not alive, and recovers SIP if previous offline boot failed provisioning! */
    public static void ensureRunning(Context ctx) {
        if (!Prefs.isConfigured(ctx)) return;
        SipForegroundService svc = instance;
        if (svc != null) {
            svc.promoteForeground(sipRegistered, true);
            if (svc.sipClient == null && !svc.sipProvisioning) {
                svc.connectSipAsync();
            }
            return;
        }
        startOrRefresh(ctx);
    }

    /** Called by ProxWakeReceiver (PendingIntent.getBroadcast) — survives Android 14 background restrictions. */
    public static void dispatchWakePulse(Context ctx) {
        SipForegroundService svc = instance;
        if (svc != null && svc.proxController != null) {
            if (!svc.proxController.isRunning() && Prefs.isProxEnabled(ctx)) {
                svc.proxController.startOrRefresh();
            }
            svc.proxController.onWakePulse();
            if (svc.sipClient == null && !svc.sipProvisioning && Prefs.isConfigured(ctx)) {
                svc.connectSipAsync();
            }
            return;
        }
        if (!Prefs.isConfigured(ctx) || !Prefs.isProxEnabled(ctx)) return;
        Intent i = new Intent(ctx.getApplicationContext(), SipForegroundService.class);
        i.setAction(ProximityGyroController.ACTION_PROX_WAKE_TICK);
        safeStartFgs(ctx, i);
    }

    public static String getBgLogText() {
        return ProximityGyroController.getDiagLogText();
    }

    /** Instant 0ms kill-switch for vibration, ringtone, call notification, and apartment wall handset (SIP 200 OK + BYE)! */
    public static void stopAllRingingNow(Context ctx) {
        isRinging = false;
        SipForegroundService svc = instance;
        if (svc != null) {
            svc.stopLocalAlert(true);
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
        destroyed = false;
        instance = this;
        vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        createChannels();
        promoteForeground(false, false);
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

    /**
     * Android 14 (targetSdk 34) SAFE foreground promotion:
     * - Only adds FOREGROUND_SERVICE_TYPE_LOCATION when ACCESS_BACKGROUND_LOCATION is granted
     *   (or explicitly called while a foreground Activity is visible).
     * - On SecurityException, retries strictly with FOREGROUND_SERVICE_TYPE_DATA_SYNC (NEVER 2-arg fallback on API 29+!).
     */
    private void promoteForeground(boolean online, boolean fromForegroundActivity) {
        Notification n = buildServiceNotification(online);
        if (Build.VERSION.SDK_INT >= 29) {
            boolean allowLocType = Prefs.isProxEnabled(this) && (
                ProximityGyroController.hasBackgroundLocationPermission(this)
                    || (fromForegroundActivity && ProximityGyroController.hasLocationPermission(this))
            );
            int fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            if (allowLocType) {
                fgsType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            }
            try {
                startForeground(NOTIF_SERVICE_ID, n, fgsType);
                return;
            } catch (Exception firstErr) {
                // Retry strictly with DATA_SYNC only — never use 2-arg startForeground on API 29+!
                try {
                    startForeground(NOTIF_SERVICE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                    return;
                } catch (Exception ignored) {
                    stopSelf();
                    return;
                }
            }
        }
        try {
            startForeground(NOTIF_SERVICE_ID, n);
        } catch (Exception ignored) {
            stopSelf();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!Prefs.isConfigured(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        promoteForeground(sipRegistered, false);
        String act = (intent != null) ? intent.getAction() : null;

        if (ProximityGyroController.ACTION_PROX_WAKE_TICK.equals(act)) {
            if (proxController != null) {
                // Critical fix: if OS killed & restarted us via ProxWakeReceiver, bootstrap both prox & SIP!
                if (!proxController.isRunning() && Prefs.isProxEnabled(this)) {
                    proxController.startOrRefresh();
                }
                proxController.onWakePulse();
            }
            if (sipClient == null && !sipProvisioning) {
                connectSipAsync();
            }
            return START_STICKY;
        }

        if (ACTION_ANCHOR_POS.equals(act)) {
            if (proxController != null) proxController.anchorHere();
        } else if (ACTION_ANCHOR_HOME.equals(act)) {
            if (proxController != null) proxController.anchorHomeApartment();
        } else if (ACTION_FORCE_ARM.equals(act)) {
            if (proxController != null) proxController.forceArmForTest();
        } else if (ACTION_REFRESH_PROX.equals(act)) {
            if (proxController != null && !proxController.isCalibrating()) {
                proxController.startOrRefresh();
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
                    if (destroyed) return;
                    DomruSipClient c = sipClient;
                    if (c != null) {
                        c.reconnectNow();
                    } else if (!sipProvisioning && Prefs.isConfigured(SipForegroundService.this)) {
                        sipRetryBackoffMs = 5_000L;
                        mainHandler.post(() -> {
                            if (!destroyed && sipClient == null && !sipProvisioning) {
                                connectSipAsync();
                            }
                        });
                    }
                }
            };
            cm.registerDefaultNetworkCallback(netCallback);
        } catch (Exception ignored) {}
    }

    private void connectSipAsync() {
        if (destroyed) return;
        final int gen = sipGen.incrementAndGet();
        mainHandler.removeCallbacks(retrySipRunnable);

        synchronized (sipLock) {
            if (sipClient != null) {
                try { sipClient.stop(); } catch (Exception ignored) {}
                sipClient = null;
            }
            sipProvisioning = true;
        }
        sipRegistered = false;
        updateServiceNotification(false);

        new Thread(() -> {
            DomruApi.SipCreds creds = null;
            try {
                creds = DomruApi.provisionSipDevice(this);
            } catch (Exception ignored) {}

            synchronized (sipLock) {
                if (destroyed || gen != sipGen.get()) {
                    return;
                }
                sipProvisioning = false;
                if (creds == null) {
                    // Offline at boot or server error: schedule exponential backoff retry (5s -> 60s)!
                    long delay = sipRetryBackoffMs;
                    sipRetryBackoffMs = Math.min(sipRetryBackoffMs * 2L, 60_000L);
                    mainHandler.removeCallbacks(retrySipRunnable);
                    mainHandler.postDelayed(retrySipRunnable, delay);
                    return;
                }
                sipRetryBackoffMs = 5_000L;
                DomruSipClient client = new DomruSipClient(creds.realm, creds.login, creds.password, new DomruSipClient.Listener() {
                    @Override
                    public void onSipStatus(boolean registered) {
                        if (destroyed || gen != sipGen.get()) return;
                        sipRegistered = registered;
                        updateServiceNotification(registered);
                        Intent st = new Intent(ACTION_SIP_STATUS);
                        st.setPackage(getPackageName());
                        st.putExtra("registered", registered);
                        sendBroadcast(st);
                    }

                    @Override
                    public void onRingStart(String callId) {
                        if (destroyed || gen != sipGen.get()) return;
                        handleIncomingRing(callId);
                    }

                    @Override
                    public void onRingEnd(String callId) {
                        if (destroyed || gen != sipGen.get()) return;
                        isRinging = false;
                        stopLocalAlert(false);
                        Intent ended = new Intent(ACTION_RING_ENDED);
                        ended.setPackage(getPackageName());
                        sendBroadcast(ended);
                    }

                    @Override
                    public void onAuthFailed() {
                        if (destroyed || gen != sipGen.get()) return;
                        synchronized (sipLock) {
                            if (gen == sipGen.get()) sipClient = null;
                        }
                        mainHandler.removeCallbacks(retrySipRunnable);
                        mainHandler.postDelayed(retrySipRunnable, 8_000L);
                    }
                });
                sipClient = client;
                client.start();
            }
        }, "SipProvision-" + gen).start();
    }

    private void handleIncomingRing(String callId) {
        long courierUntil = Prefs.getCourierUntil(this);
        if (courierUntil > System.currentTimeMillis()) {
            Prefs.setCourierUntil(this, 0L);
            DomruSipClient c = sipClient;
            if (c != null) c.answerAndHangupActiveCall();
            new Thread(() -> DomruApi.openDoorFast(this), "CourierOpen").start();
            return;
        }

        if (Prefs.isDndNow(this)) {
            return;
        }

        isRinging = true;
        mainHandler.removeCallbacks(autoStopRingRunnable);
        mainHandler.postDelayed(autoStopRingRunnable, 35_000L);

        mainHandler.post(() -> {
            if (!isRinging || destroyed) return;
            try {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    if (callWakeLock == null) {
                        callWakeLock = pm.newWakeLock(
                            PowerManager.FULL_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE,
                            "domru:call"
                        );
                        callWakeLock.setReferenceCounted(false);
                    }
                    callWakeLock.acquire(15_000L);
                }
            } catch (Exception ignored) {}
        });

        startVibrationAndRingtone();
        showIncomingCallNotification();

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

    private void stopLocalAlert(boolean answerAndHangup) {
        mainHandler.removeCallbacks(autoStopRingRunnable);
        DomruSipClient c = sipClient;
        if (c != null) {
            if (answerAndHangup) c.answerAndHangupActiveCall();
            else c.declineActiveCall();
        }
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
                if (callWakeLock != null && callWakeLock.isHeld()) callWakeLock.release();
            } catch (Exception ignored) {}
        });
        // Belt-and-suspenders second vibrator cancel in case an OS waveform frame was mid-queue
        mainHandler.postDelayed(() -> {
            if (!isRinging) {
                try { if (vibrator != null) vibrator.cancel(); } catch (Exception ignored) {}
            }
        }, 150L);
    }

    private void showIncomingCallNotification() {
        Intent fullIntent = new Intent(this, IncomingCallActivity.class);
        fullIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent fullPi = PendingIntent.getActivity(this, 1, fullIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent openIntent = new Intent(this, CallActionReceiver.class);
        openIntent.setAction(CallActionReceiver.ACTION_OPEN);
        openIntent.putExtra(CallActionReceiver.EXTRA_FROM_PERSISTENT, false);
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

        boolean shouldUpdate = false;
        long now = System.currentTimeMillis();
        synchronized (notifLock) {
            if (!summary.equals(lastNotifSummary) && (now - lastNotifProxUpdateMs >= 6_000L)) {
                lastNotifSummary = summary;
                lastNotifProxUpdateMs = now;
                shouldUpdate = true;
            }
        }
        if (shouldUpdate) {
            updateServiceNotification(sipRegistered);
        }
    }

    private Notification buildServiceNotification(boolean online) {
        Intent i = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent openIntent = new Intent(this, CallActionReceiver.class);
        openIntent.setAction(CallActionReceiver.ACTION_OPEN);
        openIntent.putExtra(CallActionReceiver.EXTRA_FROM_PERSISTENT, true);
        PendingIntent openPi = PendingIntent.getBroadcast(this, 11, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String sum;
        synchronized (notifLock) { sum = lastNotifSummary; }
        String text;
        if (online) {
            text = (Prefs.isProxEnabled(this) && !sum.isEmpty())
                ? ("SIP онлайн • " + sum)
                : "SIP онлайн • Мгновенный вызов";
        } else {
            text = "Подключение к домофону...";
        }

        Notification.Action.Builder openAct = new Notification.Action.Builder(null, "🔓 Открыть", openPi);
        if (Build.VERSION.SDK_INT >= 31) {
            openAct.setAuthenticationRequired(true);
        }
        return new Notification.Builder(this, CH_SERVICE)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(Prefs.getLabel(this))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(pi)
            .addAction(openAct.build())
            .build();
    }

    private void updateServiceNotification(boolean online) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_SERVICE_ID, buildServiceNotification(online));
        } catch (Exception ignored) {}
    }

    private void createChannels() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        NotificationChannel svc = new NotificationChannel(CH_SERVICE, "Фоновый SIP домофона", NotificationManager.IMPORTANCE_LOW);
        svc.setShowBadge(false);
        svc.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        nm.createNotificationChannel(svc);

        NotificationChannel call = new NotificationChannel(CH_CALL, "Входящий звонок домофона", NotificationManager.IMPORTANCE_HIGH);
        call.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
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
        destroyed = true;
        sipGen.incrementAndGet();
        mainHandler.removeCallbacksAndMessages(null);
        stopLocalAlert(false);
        if (proxController != null) proxController.stop();
        synchronized (sipLock) {
            if (sipClient != null) {
                try { sipClient.stop(); } catch (Exception ignored) {}
                sipClient = null;
            }
        }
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
