package com.ilysha44.domruintercom;

import android.Manifest;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.TriggerEvent;
import android.hardware.TriggerEventListener;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Hardened Entrance Auto-Unlock Engine v2.4.0 for Dom.ru Smart Intercom:
 *  - Thread-safe (all BLE/Sensor/Wi-Fi state mutations marshaled onto mainHandler).
 *  - Zero GPS/GLONASS dependency (Wi-Fi BSSID + Static BLE hardware-filtered ScanFilter).
 *  - Smart Home Wi-Fi transition window (auto-connecting to home Wi-Fi near the entrance does NOT block arrival unlock!).
 *  - Battery-safe bounded WakeLocks / WifiLocks (bursts on motion & approach only — never held all day!).
 *  - Per-account armed state & clean state reset on account switch.
 */
public final class ProximityGyroController implements LocationListener, SensorEventListener {
    public static final String ACTION_PROX_WAKE_TICK = "com.ilysha44.domruintercom.PROX_WAKE_TICK";

    public static class Telemetry {
        public String statusText = "Выключено";
        public float posX = 0f;
        public float posY = 0f;
        public float posZ = 0f;
        public float distanceMeters = 0f;
        public float headingDeg = 0f;
        public int steps = 0;
        public boolean inZone = false;
        public boolean armedForReturn = false;
        public boolean anchored = false;
        public boolean hasBarometer = false;
        public float gpsDistMeters = -1f;
        public boolean rfMode = false;
        public boolean calibrating = false;
        public int rfMatchPct = 0;
        public int rfThresholdPct = 66;
        public int bleMatched = 0;
        public int bleTotal = 0;
        public int wifiMatched = 0;
        public int wifiTotal = 0;
        public int homeMatchPct = 0;
        public boolean hasHomeProfile = false;
        public boolean onHomeWifi = false;
        public int wifiAgeSec = -1;
        public boolean wifiThrottled = false;
    }

    public interface Callback {
        void onTelemetry(Telemetry t);
        void onAutoDoorTriggered(String reason);
    }

    private static final class RssiSample {
        float emaRssi;
        long lastSeenElapsedMs;
        int count;
        RssiSample(float rssi, long elapsedMs) {
            this.emaRssi = rssi;
            this.lastSeenElapsedMs = elapsedMs;
            this.count = 1;
        }
    }

    private final Context ctx;
    private final Callback callback;
    private final LocationManager locMgr;
    private final SensorManager sensorMgr;
    private final WifiManager wifiMgr;
    private final PowerManager powerMgr;
    private final AlarmManager alarmMgr;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object wakeLockSync = new Object();

    private PowerManager.WakeLock pocketWakeLock;
    private PowerManager.WakeLock pulseWakeLock;
    private WifiManager.WifiLock approachWifiLock;
    private PendingIntent alarmWakePi;
    private Object modernWifiScanCallback;

    private static final Deque<String> DIAG_LOG = new ArrayDeque<>();
    private static void addDiagLog(String msg) {
        try {
            String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
            synchronized (DIAG_LOG) {
                DIAG_LOG.addFirst(ts + " " + msg);
                while (DIAG_LOG.size() > 28) DIAG_LOG.removeLast();
            }
        } catch (Exception ignored) {}
    }

    public static String getDiagLogText() {
        synchronized (DIAG_LOG) {
            if (DIAG_LOG.isEmpty()) return "Лог пуст — события фона появятся здесь";
            StringBuilder sb = new StringBuilder();
            for (String line : DIAG_LOG) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
            return sb.toString();
        }
    }

    private volatile boolean running = false;
    private volatile int calibTarget = 0; // 0 = none, 1 = entrance, 2 = apartment
    private volatile boolean armedForReturn = false;
    private boolean locActive = false;
    private boolean imuActive = false;
    private boolean gyroGestureActive = false;
    private boolean usingHwStepDetector = false;
    private boolean hasLinearAccel = false;

    private String lastAccountId = "";

    // BLE & Wi-Fi RF state (accessed on mainHandler)
    private boolean bleScanning = false;
    private boolean bleFilteredMode = false;
    private boolean bleLowLatency = false;
    private BluetoothLeScanner bleScanner;
    private boolean receiversReg = false;
    private long lastWifiScanReqElapsedMs = 0L;
    private long lastFreshWifiElapsedMs = 0L;
    private long lastMotionElapsedMs = 0L;
    private long lastAnyAnchorSeenElapsedMs = 0L;
    private boolean wifiThrottled = false;
    private boolean prevOnHomeWifi = false;
    private long leftHomeWifiElapsedMs = 0L;
    private long homeWifiConnectedSinceEl = 0L;

    private final Map<String, Float> anchorBle = new HashMap<>();
    private final Map<String, String> anchorBleNames = new HashMap<>();
    private final Map<String, Float> anchorWifi = new HashMap<>();
    private final Map<String, Float> homeWifi = new HashMap<>();
    private String homeConnectedBssid = "";
    private String homeConnectedSsid = "";

    private final Map<String, List<Integer>> calibBle = new HashMap<>();
    private final Map<String, String> calibBleNames = new HashMap<>();
    private final Map<String, List<Integer>> calibWifi = new HashMap<>();
    private final Map<String, Long> calibWifiLastTs = new HashMap<>();
    private final Map<String, RssiSample> liveBle = new HashMap<>();
    private final Map<String, RssiSample> liveWifi = new HashMap<>();

    private int rfMatchPct = 0;
    private int homeMatchPct = 0;
    private boolean onHomeWifiNow = false;
    private int bleMatched = 0;
    private int wifiMatched = 0;
    private int wifiAgeSec = -1;
    private int highMatchStreak = 0;
    private long lowMatchSinceElapsedMs = 0L;
    private boolean forceTestArm = false;

    // Internal IMU position relative to saved phone anchor (0, 0, 0)
    private boolean anchored = false;
    private float posX = 0f;
    private float posY = 0f;
    private float posZ = 0f;
    private int totalSteps = 0;
    private float deviceHeadingRad = 0f;
    private float headingDeg = 0f;
    private boolean hasHeading = false;

    private static final int PCA_BUF_MAX = 48;
    private final float[] pcaEast = new float[PCA_BUF_MAX];
    private final float[] pcaNorth = new float[PCA_BUF_MAX];
    private int pcaCount = 0;
    private int pcaCursor = 0;
    private float stepPushEast = 0f;
    private float stepPushNorth = 0f;
    private float walkVecX = 0f;
    private float walkVecY = 1f;
    private boolean hasWalkVec = false;
    private int reverseStepStreak = 0;
    private long lastStepTimeMs = 0L;

    private boolean hasBarometer = false;
    private float currentPressure = 0f;
    private float anchorPressure = 0f;

    private float accelGravity = 9.81f;
    private boolean stepArmedHigh = true;
    private long lastStepMs = 0L;

    private boolean inZone = false;
    private float gpsDistance = -1f;
    private float gpsAccuracy = 999f;
    private long lastTriggerMs = 0L;
    private long lastEmitMs = 0L;

    // Wrist-twist gesture state (requires valley between peak 1 and peak 2!)
    private long firstPeakMs = 0L;
    private long lastPeakMs = 0L;
    private boolean gyroValleySeen = false;

    private final float[] rotMat = new float[9];
    private final float[] orient = new float[3];

    private final TriggerEventListener sigMotionListener = new TriggerEventListener() {
        @Override
        public void onTrigger(TriggerEvent event) {
            if (!running) return;
            acquirePulseWakeLock(10_000L);
            mainHandler.post(() -> {
                if (!running) return;
                lastMotionElapsedMs = SystemClock.elapsedRealtime();
                armSignificantMotionTrigger();
                if (calibTarget == 0 && isRfBasedMode(Prefs.getProxMode(ctx))) {
                    updatePocketWakeLock();
                    triggerWifiScan(false);
                    evaluateRfTick();
                }
            });
        }
    };

    private final Runnable rfEvalTicker = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            int mode = Prefs.getProxMode(ctx);
            if (isRfBasedMode(mode) || mode == Prefs.PROX_MODE_GPS_GYRO) {
                evaluateRfTick();
                long nextMs = onHomeWifiNow ? 6_000L : (armedForReturn ? 1_500L : 2_500L);
                mainHandler.postDelayed(this, nextMs);
            }
        }
    };

    private final Runnable calibMidSampleRunnable = new Runnable() {
        @Override
        public void run() {
            if (calibTarget != 0) {
                ingestWifiScanResults(true);
            }
        }
    };

    private final Runnable calibFinishRunnable = new Runnable() {
        @Override
        public void run() {
            finishCalibration();
        }
    };

    private final ScanCallback bleCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (result == null || result.getDevice() == null) return;
            String mac = result.getDevice().getAddress();
            if (mac == null || mac.isEmpty()) return;
            int rssi = result.getRssi();
            if (rssi < -96 || rssi > -10) return;

            final String upperMac = mac.toUpperCase(Locale.ROOT);
            ScanRecord rec = result.getScanRecord();
            final String devName = (rec != null && rec.getDeviceName() != null) ? rec.getDeviceName().trim() : "";
            final boolean stable = isStableBleBeacon(result);

            // Marshal onto mainHandler so HashMaps are NEVER mutated concurrently!
            mainHandler.post(() -> {
                if (!running) return;
                if (calibTarget == 1 && !stable) return;
                onBleSeenOnMain(upperMac, devName, rssi);
            });
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            if (results == null) return;
            for (ScanResult r : results) onScanResult(0, r);
        }
    };

    private final BroadcastReceiver systemReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            if (!running || intent == null) return;
            String act = intent.getAction();
            if (WifiManager.SCAN_RESULTS_AVAILABLE_ACTION.equals(act)) {
                acquirePulseWakeLock(6_000L);
                ingestWifiScanResults(calibTarget != 0);
                if (calibTarget == 0 && isRfBasedMode(Prefs.getProxMode(ctx))) {
                    evaluateRfTick();
                }
            } else if (Intent.ACTION_SCREEN_ON.equals(act) || Intent.ACTION_USER_PRESENT.equals(act)) {
                lastMotionElapsedMs = SystemClock.elapsedRealtime();
                addDiagLog("Экран ВКЛ • RF " + rfMatchPct + "% • " + (armedForReturn ? "ВЗВЕДЁН" : "не взв."));
                if (calibTarget == 0 && isRfBasedMode(Prefs.getProxMode(ctx))) {
                    triggerWifiScan(true);
                    ingestWifiScanResults(false);
                    evaluateRfTick();
                }
            } else if (Intent.ACTION_SCREEN_OFF.equals(act)) {
                addDiagLog("Экран ВЫКЛ • " + (onHomeWifiNow ? "Дом. Wi-Fi (сон)" : "Фон активен"));
                if (calibTarget == 0 && isRfBasedMode(Prefs.getProxMode(ctx))) {
                    armSignificantMotionTrigger();
                    scheduleNextWakeAlarm();
                    updatePocketWakeLock();
                }
            }
        }
    };

    public ProximityGyroController(Context ctx, Callback cb) {
        this.ctx = ctx.getApplicationContext();
        this.callback = cb;
        this.locMgr = (LocationManager) this.ctx.getSystemService(Context.LOCATION_SERVICE);
        this.sensorMgr = (SensorManager) this.ctx.getSystemService(Context.SENSOR_SERVICE);
        this.wifiMgr = (WifiManager) this.ctx.getSystemService(Context.WIFI_SERVICE);
        this.powerMgr = (PowerManager) this.ctx.getSystemService(Context.POWER_SERVICE);
        this.alarmMgr = (AlarmManager) this.ctx.getSystemService(Context.ALARM_SERVICE);
    }

    public boolean isRunning() { return running; }
    public boolean isCalibrating() { return calibTarget != 0; }

    private static boolean isRfBasedMode(int mode) {
        return mode == Prefs.PROX_MODE_RF_FUSION || mode == Prefs.PROX_MODE_WIFI_SIMPLE;
    }

    public static boolean hasLocationPermission(Context ctx) {
        return ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            || ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean hasFineLocationPermission(Context ctx) {
        return ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean hasBackgroundLocationPermission(Context ctx) {
        if (Build.VERSION.SDK_INT < 29) return hasFineLocationPermission(ctx);
        return ctx.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean hasBleScanPermission(Context ctx) {
        if (Build.VERSION.SDK_INT >= 31) {
            return ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED;
        }
        return hasLocationPermission(ctx);
    }

    public static boolean hasActivityPermission(Context ctx) {
        if (Build.VERSION.SDK_INT < 29) return true;
        return ctx.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean isIgnoringBatteryOptimizations(Context ctx) {
        if (Build.VERSION.SDK_INT < 23) return true;
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    private int getRfThresholdPct() {
        return Prefs.getProxRfThresholdPct(ctx);
    }

    // ------------------------------------------------------------------ BATTERY-SAFE WAKE ENGINE
    private void acquirePulseWakeLock(long timeoutMs) {
        if (powerMgr == null) return;
        synchronized (wakeLockSync) {
            try {
                if (pulseWakeLock == null) {
                    pulseWakeLock = powerMgr.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "domru:prox_pulse");
                    pulseWakeLock.setReferenceCounted(false);
                }
                pulseWakeLock.acquire(timeoutMs);
            } catch (Exception ignored) {}
        }
    }

    @SuppressWarnings("deprecation")
    private void updatePocketWakeLock() {
        if (powerMgr == null) return;
        long nowEl = SystemClock.elapsedRealtime();
        int mode = Prefs.getProxMode(ctx);
        int spd = Prefs.getProxWifiSpeed(ctx);
        // Bounded bursts ONLY: never hold WakeLock/WifiLock continuously for hours while sitting at work!
        boolean recentMotionBurst = (lastMotionElapsedMs > 0L && (nowEl - lastMotionElapsedMs) <= (spd == 0 ? 45_000L : 25_000L));
        boolean recentLeftHome = (leftHomeWifiElapsedMs > 0L && (nowEl - leftHomeWifiElapsedMs) <= 60_000L);
        boolean approaching = armedForReturn && (wifiMatched >= 1 || bleMatched >= 1 || forceTestArm);
        boolean settledAtHome = onHomeWifiNow && !armedForReturn;

        boolean wantHold = running && anchored && isRfBasedMode(mode) && !settledAtHome
            && (approaching || recentMotionBurst || recentLeftHome || forceTestArm);

        synchronized (wakeLockSync) {
            try {
                if (wantHold) {
                    if (pocketWakeLock == null) {
                        pocketWakeLock = powerMgr.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "domru:prox_pocket");
                        pocketWakeLock.setReferenceCounted(false);
                    }
                    pocketWakeLock.acquire(45_000L);
                } else if (pocketWakeLock != null && pocketWakeLock.isHeld()) {
                    pocketWakeLock.release();
                }
            } catch (Exception ignored) {}

            try {
                boolean wantWifiLock = running && anchored && isRfBasedMode(mode) && !settledAtHome
                    && (approaching || forceTestArm || (spd == 0 && recentMotionBurst));
                if (wantWifiLock && wifiMgr != null) {
                    if (approachWifiLock == null) {
                        int lockType = (Build.VERSION.SDK_INT >= 29)
                            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                        approachWifiLock = wifiMgr.createWifiLock(lockType, "domru:wifi_approach");
                        approachWifiLock.setReferenceCounted(false);
                    }
                    if (!approachWifiLock.isHeld()) approachWifiLock.acquire();
                } else if (approachWifiLock != null && approachWifiLock.isHeld()) {
                    approachWifiLock.release();
                }
            } catch (Exception ignored) {}
        }
    }

    private void releaseAllWakeLocks() {
        synchronized (wakeLockSync) {
            try { if (pocketWakeLock != null && pocketWakeLock.isHeld()) pocketWakeLock.release(); } catch (Exception ignored) {}
            try { if (pulseWakeLock != null && pulseWakeLock.isHeld()) pulseWakeLock.release(); } catch (Exception ignored) {}
            try { if (approachWifiLock != null && approachWifiLock.isHeld()) approachWifiLock.release(); } catch (Exception ignored) {}
        }
    }

    private void armSignificantMotionTrigger() {
        if (sensorMgr == null || !running) return;
        try {
            Sensor sig = sensorMgr.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION);
            if (sig != null) sensorMgr.requestTriggerSensor(sigMotionListener, sig);
        } catch (Exception ignored) {}
    }

    private void cancelSignificantMotionTrigger() {
        if (sensorMgr == null) return;
        try {
            Sensor sig = sensorMgr.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION);
            if (sig != null) sensorMgr.cancelTriggerSensor(sigMotionListener, sig);
        } catch (Exception ignored) {}
    }

    private PendingIntent getWakeAlarmPi() {
        if (alarmWakePi == null) {
            Intent i = new Intent(ctx, ProxWakeReceiver.class);
            i.setAction(ACTION_PROX_WAKE_TICK);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            alarmWakePi = PendingIntent.getBroadcast(ctx, 404, i, flags);
        }
        return alarmWakePi;
    }

    private void scheduleNextWakeAlarm() {
        if (alarmMgr == null || !running || !anchored) return;
        int mode = Prefs.getProxMode(ctx);
        if (!isRfBasedMode(mode)) return;
        int spd = Prefs.getProxWifiSpeed(ctx);
        long armedWake = (spd == 0) ? 12_000L : (spd == 1 ? 20_000L : 35_000L);
        long delayMs = (onHomeWifiNow && !armedForReturn) ? 60_000L : (armedForReturn ? armedWake : 20_000L);
        long triggerAt = SystemClock.elapsedRealtime() + delayMs;
        PendingIntent pi = getWakeAlarmPi();
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                alarmMgr.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            } else {
                alarmMgr.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            }
        } catch (Exception ignored) {}
    }

    private void cancelWakeAlarm() {
        if (alarmMgr != null && alarmWakePi != null) {
            try { alarmMgr.cancel(alarmWakePi); } catch (Exception ignored) {}
        }
    }

    public synchronized void onWakePulse() {
        if (!running || calibTarget != 0) return;
        acquirePulseWakeLock(8_000L);
        int mode = Prefs.getProxMode(ctx);
        if (!isRfBasedMode(mode)) return;

        ingestWifiScanResults(false);
        triggerWifiScan(false);
        evaluateRfTick();
        addDiagLog("⏰ Импульс • RF " + rfMatchPct + "% • Wi-Fi " + wifiMatched + "/" + anchorWifi.size()
            + " (" + wifiAgeSec + "с)" + (wifiThrottled ? " ⚠лимит" : ""));
        updatePocketWakeLock();
        scheduleNextWakeAlarm();
        mainHandler.removeCallbacks(rfEvalTicker);
        mainHandler.postDelayed(rfEvalTicker, armedForReturn ? 1_500L : 2_500L);
    }

    // ------------------------------------------------------------------ LIFECYCLE
    private void resetTransientRfState() {
        liveWifi.clear();
        liveBle.clear();
        rfMatchPct = 0;
        homeMatchPct = 0;
        wifiMatched = 0;
        bleMatched = 0;
        wifiAgeSec = -1;
        onHomeWifiNow = false;
        prevOnHomeWifi = false;
        homeWifiConnectedSinceEl = 0L;
        leftHomeWifiElapsedMs = 0L;
        lastAnyAnchorSeenElapsedMs = 0L;
        highMatchStreak = 0;
        lowMatchSinceElapsedMs = 0L;
        forceTestArm = false;
        inZone = false;
    }

    public synchronized void startOrRefresh() {
        if (calibTarget != 0) return;
        stop();
        if (!Prefs.isProxEnabled(ctx) || !Prefs.isConfigured(ctx)) {
            emitStatus("Выключено", true);
            return;
        }
        String curAccId = Prefs.getActiveAccount(ctx).id;
        if (!curAccId.equals(lastAccountId)) {
            lastAccountId = curAccId;
            resetTransientRfState();
            lastTriggerMs = 0L;
        }

        int mode = Prefs.getProxMode(ctx);
        running = true;
        anchorPressure = Prefs.getAnchorPressure(ctx);
        firstPeakMs = 0L;
        lastPeakMs = 0L;
        gyroValleySeen = false;
        highMatchStreak = 0;
        lowMatchSinceElapsedMs = 0L;
        forceTestArm = false;
        armedForReturn = Prefs.isProxArmed(ctx);
        lastMotionElapsedMs = SystemClock.elapsedRealtime();
        loadSavedRfFingerprint();
        addDiagLog("Старт • " + (armedForReturn ? "ВЗВЕДЁН" : "у двери") + " • Wi-Fi:" + anchorWifi.size() + " BLE:" + anchorBle.size());

        if (isRfBasedMode(mode)) {
            registerSystemReceivers();
            if (!anchorWifi.isEmpty() || !anchorBle.isEmpty()) {
                anchored = true;
                startBleScan(false, true);
                ingestWifiScanResults(false);
                triggerWifiScan(true);
                armSignificantMotionTrigger();
                scheduleNextWakeAlarm();
                updatePocketWakeLock();
                mainHandler.post(rfEvalTicker);
                emitStatus(buildRfStatusLine(), true);
            } else {
                anchored = false;
                emitStatus("Встаньте у подъезда и нажмите «1. Запомнить подъезд»", true);
            }
            return;
        }

        if (mode == Prefs.PROX_MODE_GPS_GYRO) {
            registerSystemReceivers();
            if (!anchorWifi.isEmpty() || !anchorBle.isEmpty()) {
                anchored = true;
                startBleScan(false, true);
                mainHandler.post(rfEvalTicker);
                emitStatus("Жест готов • Жду приближения к подъезду (Wi-Fi/BLE)", true);
            } else {
                anchored = false;
                inZone = false;
                armGyroGesture(false);
                emitStatus("Сначала нажмите «1. Запомнить подъезд», чтобы жест работал только у двери", true);
            }
            return;
        }

        if (mode == Prefs.PROX_MODE_IMU_ANCHOR) {
            startImuSensors();
            emitStatus(anchored ? buildImuStatusLine() : "Встаньте у двери и нажмите «1. Запомнить подъезд»", true);
            return;
        }

        startImuSensors();
        if (hasLocationPermission(ctx) && Prefs.hasHomeLocation(ctx)) {
            startLocationUpdates();
        }
        emitStatus(anchored ? buildImuStatusLine() : "Запомните подъезд у двери", true);
    }

    public synchronized void anchorHere() {
        posX = 0f;
        posY = 0f;
        posZ = 0f;
        totalSteps = 0;
        anchored = true;
        armedForReturn = false;
        Prefs.setProxArmed(ctx, false);
        forceTestArm = false;
        inZone = true;
        highMatchStreak = 0;
        lowMatchSinceElapsedMs = 0L;
        pcaCount = 0;
        pcaCursor = 0;
        stepPushEast = 0f;
        stepPushNorth = 0f;
        hasWalkVec = false;
        reverseStepStreak = 0;
        lastMotionElapsedMs = SystemClock.elapsedRealtime();

        if (currentPressure > 100f) {
            anchorPressure = currentPressure;
            Prefs.updateActiveSensorAnchor(ctx, anchorPressure, 0f);
        }

        loadSavedRfFingerprint();
        if (!running) running = true;

        calibBle.clear();
        calibBleNames.clear();
        calibWifi.clear();
        calibWifiLastTs.clear();
        calibTarget = 1;

        registerSystemReceivers();
        // Trigger a FRESH scan — do NOT ingest minutes-old cache immediately before startScan() completes!
        triggerWifiScan(true);
        startBleScan(true, false);

        vibrateShortTick();
        emitStatus("📡 Сканирую Wi-Fi и BLE подъезда (4 сек)... стойте у двери", true);

        mainHandler.removeCallbacks(rfEvalTicker);
        mainHandler.removeCallbacks(calibMidSampleRunnable);
        mainHandler.removeCallbacks(calibFinishRunnable);
        mainHandler.postDelayed(calibMidSampleRunnable, 2200L);
        mainHandler.postDelayed(calibFinishRunnable, 4200L);
    }

    public synchronized void anchorHomeApartment() {
        loadSavedRfFingerprint();
        if (!running) running = true;

        calibWifi.clear();
        calibWifiLastTs.clear();
        calibTarget = 2;

        // Clear stale connected Wi-Fi identity before sampling current home Wi-Fi!
        homeConnectedBssid = "";
        homeConnectedSsid = "";
        String[] conn = getConnectedWifiIdentity();
        if (conn[0] != null && !conn[0].isEmpty()) homeConnectedBssid = conn[0];
        if (conn[1] != null && !conn[1].isEmpty()) homeConnectedSsid = conn[1];

        registerSystemReceivers();
        triggerWifiScan(true);

        vibrateShortTick();
        emitStatus("🏠 Запоминаю Wi-Fi квартиры (3.5 сек) для защиты от ложных...", true);

        mainHandler.removeCallbacks(rfEvalTicker);
        mainHandler.removeCallbacks(calibMidSampleRunnable);
        mainHandler.removeCallbacks(calibFinishRunnable);
        mainHandler.postDelayed(calibMidSampleRunnable, 1800L);
        mainHandler.postDelayed(calibFinishRunnable, 3600L);
    }

    public synchronized void forceArmForTest() {
        if (calibTarget != 0) return;
        loadSavedRfFingerprint();
        if (anchorWifi.isEmpty() && anchorBle.isEmpty()) {
            emitStatus("⚠ Сначала нажмите «1. Запомнить подъезд» прямо у двери!", true);
            return;
        }
        if (!running) {
            running = true;
            registerSystemReceivers();
        }
        anchored = true;
        armedForReturn = true;
        Prefs.setProxArmed(ctx, true);
        forceTestArm = true;
        addDiagLog("⚡ Ручной тест-взвод");
        highMatchStreak = 0;
        lowMatchSinceElapsedMs = 0L;
        lastTriggerMs = 0L;
        lastMotionElapsedMs = SystemClock.elapsedRealtime();

        startBleScan(true, true);
        triggerWifiScan(true);
        armSignificantMotionTrigger();
        scheduleNextWakeAlarm();
        updatePocketWakeLock();
        vibrateShortTick();
        emitStatus("⚡ ВЗВЕДЁН ДЛЯ ТЕСТА — положите в карман и подойдите к двери!", true);

        mainHandler.removeCallbacks(rfEvalTicker);
        mainHandler.postDelayed(rfEvalTicker, 1500L);
    }

    private synchronized void finishCalibration() {
        int target = calibTarget;
        if (target == 0) return;
        ingestWifiScanResults(true);
        calibTarget = 0;

        if (target == 1) {
            Map<String, Float> newBle = new HashMap<>();
            Map<String, String> newBleNames = new HashMap<>();
            List<Map.Entry<String, Float>> rankedBle = new ArrayList<>();
            for (Map.Entry<String, List<Integer>> e : calibBle.entrySet()) {
                List<Integer> vals = e.getValue();
                if (vals.isEmpty()) continue;
                float sum = 0f;
                for (int v : vals) sum += v;
                float avg = sum / vals.size();
                String nm = calibBleNames.get(e.getKey());
                boolean hasName = (nm != null && !nm.isEmpty());
                // Require >=2 sightings across 4s burst OR strong nearby named beacon
                if ((vals.size() >= 2 && avg >= -88f) || (hasName && avg >= -78f)) {
                    rankedBle.add(new java.util.AbstractMap.SimpleEntry<>(e.getKey(), avg));
                }
            }
            Collections.sort(rankedBle, (a, b) -> Float.compare(b.getValue(), a.getValue()));
            for (int i = 0; i < Math.min(12, rankedBle.size()); i++) {
                String mac = rankedBle.get(i).getKey();
                newBle.put(mac, rankedBle.get(i).getValue());
                String nm = calibBleNames.get(mac);
                if (nm != null && !nm.isEmpty()) newBleNames.put(mac, nm);
            }

            Map<String, Float> newWifi = new HashMap<>();
            List<Map.Entry<String, Float>> strongWifi = new ArrayList<>();
            List<Map.Entry<String, Float>> fallbackWifi = new ArrayList<>();
            for (Map.Entry<String, List<Integer>> e : calibWifi.entrySet()) {
                List<Integer> vals = e.getValue();
                if (vals.isEmpty()) continue;
                float sum = 0f;
                for (int v : vals) sum += v;
                float avg = sum / vals.size();
                // Prefer nearby routers (>= -84 dBm) so distant courtyard networks don't trigger from 50m away
                if (avg >= -84f) {
                    strongWifi.add(new java.util.AbstractMap.SimpleEntry<>(e.getKey(), avg));
                } else if (avg >= -90f) {
                    fallbackWifi.add(new java.util.AbstractMap.SimpleEntry<>(e.getKey(), avg));
                }
            }
            Collections.sort(strongWifi, (a, b) -> Float.compare(b.getValue(), a.getValue()));
            Collections.sort(fallbackWifi, (a, b) -> Float.compare(b.getValue(), a.getValue()));
            List<Map.Entry<String, Float>> chosenWifi = new ArrayList<>(strongWifi);
            if (chosenWifi.size() < 6) {
                for (Map.Entry<String, Float> e : fallbackWifi) {
                    chosenWifi.add(e);
                    if (chosenWifi.size() >= 8) break;
                }
            }
            for (int i = 0; i < Math.min(14, chosenWifi.size()); i++) {
                newWifi.put(chosenWifi.get(i).getKey(), chosenWifi.get(i).getValue());
            }

            anchorBle.clear();
            anchorBle.putAll(newBle);
            anchorBleNames.clear();
            anchorBleNames.putAll(newBleNames);
            anchorWifi.clear();
            anchorWifi.putAll(newWifi);
            persistRfFingerprint();

            vibrateConfirm();
            int wN = anchorWifi.size();
            int bN = anchorBle.size();
            int mode = Prefs.getProxMode(ctx);
            if (wN == 0 && bN == 0 && isRfBasedMode(mode)) {
                anchored = false;
                emitStatus("⚠ " + buildNoSignalsDiagnostic(), true);
            } else {
                anchored = true;
                rfMatchPct = 100;
                wifiMatched = wN;
                bleMatched = bN;
                lastAnyAnchorSeenElapsedMs = SystemClock.elapsedRealtime();
                emitStatus(
                    "✓ Подъезд запомнен! Wi-Fi: " + wN + " • BLE: " + bN
                        + " — отойдите от дома для авто-взвода",
                    true
                );
            }
        } else if (target == 2) {
            Map<String, Float> newHome = new HashMap<>();
            List<Map.Entry<String, Float>> ranked = new ArrayList<>();
            for (Map.Entry<String, List<Integer>> e : calibWifi.entrySet()) {
                List<Integer> vals = e.getValue();
                if (vals.isEmpty()) continue;
                float sum = 0f;
                for (int v : vals) sum += v;
                float avg = sum / vals.size();
                if (avg >= -88f) {
                    ranked.add(new java.util.AbstractMap.SimpleEntry<>(e.getKey(), avg));
                }
            }
            Collections.sort(ranked, (a, b) -> Float.compare(b.getValue(), a.getValue()));
            for (int i = 0; i < Math.min(18, ranked.size()); i++) {
                newHome.put(ranked.get(i).getKey(), ranked.get(i).getValue());
            }
            homeWifi.clear();
            homeWifi.putAll(newHome);
            persistRfFingerprint();

            vibrateConfirm();
            String ssidTxt = (homeConnectedSsid != null && !homeConnectedSsid.isEmpty())
                ? (" • Дом. Wi-Fi: " + homeConnectedSsid) : "";
            emitStatus(
                "✓ Квартира запомнена (Wi-Fi: " + homeWifi.size() + ssidTxt + ") — дома не откроет!",
                true
            );
        }

        // Critical fix: if proximity auto-unlock is OFF, stop all scanners/locks after calibration!
        if (!Prefs.isProxEnabled(ctx)) {
            stop();
            return;
        }

        int mode = Prefs.getProxMode(ctx);
        if (running && (isRfBasedMode(mode) || mode == Prefs.PROX_MODE_GPS_GYRO)) {
            startBleScan(false, true);
            armSignificantMotionTrigger();
            scheduleNextWakeAlarm();
            updatePocketWakeLock();
            mainHandler.removeCallbacks(rfEvalTicker);
            mainHandler.postDelayed(rfEvalTicker, 1500L);
        } else {
            stopBleScan();
        }
    }

    private String buildNoSignalsDiagnostic() {
        if (!hasFineLocationPermission(ctx)) {
            return "Нет права «Точная геолокация» — Android скрывает Wi-Fi сети! Нажмите «Выдать права»";
        }
        if (wifiMgr != null && !wifiMgr.isWifiEnabled()) {
            return "Выключен Wi-Fi! Включите Wi-Fi и Геолокацию в шторке телефона";
        }
        if (locMgr != null) {
            boolean locOn = false;
            try {
                locOn = locMgr.isProviderEnabled(LocationManager.GPS_PROVIDER)
                    || locMgr.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
            } catch (Exception ignored) {}
            if (!locOn) {
                return "Выключена «Геолокация» в шторке телефона — Android без неё не отдаёт список Wi-Fi!";
            }
        }
        return "Не найдены Wi-Fi/BLE — включите Wi-Fi, Bluetooth и Геолокацию и повторите";
    }

    private void persistRfFingerprint() {
        try {
            JSONObject root = new JSONObject();
            JSONObject bleObj = new JSONObject();
            for (Map.Entry<String, Float> e : anchorBle.entrySet()) {
                bleObj.put(e.getKey(), Math.round(e.getValue() * 10f) / 10.0);
            }
            JSONObject bleNamesObj = new JSONObject();
            for (Map.Entry<String, String> e : anchorBleNames.entrySet()) {
                bleNamesObj.put(e.getKey(), e.getValue());
            }
            JSONObject wifiObj = new JSONObject();
            for (Map.Entry<String, Float> e : anchorWifi.entrySet()) {
                wifiObj.put(e.getKey(), Math.round(e.getValue() * 10f) / 10.0);
            }
            JSONObject homeObj = new JSONObject();
            for (Map.Entry<String, Float> e : homeWifi.entrySet()) {
                homeObj.put(e.getKey(), Math.round(e.getValue() * 10f) / 10.0);
            }
            root.put("ble", bleObj);
            root.put("bleNames", bleNamesObj);
            root.put("wifi", wifiObj);
            root.put("homeWifi", homeObj);
            root.put("homeBssid", homeConnectedBssid != null ? homeConnectedBssid : "");
            root.put("homeSsid", homeConnectedSsid != null ? homeConnectedSsid : "");
            root.put("capturedAt", System.currentTimeMillis());
            Prefs.updateActiveRfFingerprint(ctx, root.toString());
        } catch (Exception ignored) {}
    }

    private void loadSavedRfFingerprint() {
        anchorBle.clear();
        anchorBleNames.clear();
        anchorWifi.clear();
        homeWifi.clear();
        homeConnectedBssid = "";
        homeConnectedSsid = "";
        String raw = Prefs.getRfFingerprintJson(ctx);
        if (raw == null || raw.length() < 5) return;
        try {
            JSONObject root = new JSONObject(raw);
            JSONObject bleObj = root.optJSONObject("ble");
            if (bleObj != null) {
                Iterator<String> it = bleObj.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    anchorBle.put(k.toUpperCase(Locale.ROOT), (float) bleObj.optDouble(k, -80.0));
                }
            }
            JSONObject bleNamesObj = root.optJSONObject("bleNames");
            if (bleNamesObj != null) {
                Iterator<String> it = bleNamesObj.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    String v = bleNamesObj.optString(k, "").trim();
                    if (!v.isEmpty()) anchorBleNames.put(k.toUpperCase(Locale.ROOT), v);
                }
            }
            JSONObject wifiObj = root.optJSONObject("wifi");
            if (wifiObj != null) {
                Iterator<String> it = wifiObj.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    anchorWifi.put(k.toUpperCase(Locale.ROOT), (float) wifiObj.optDouble(k, -75.0));
                }
            }
            JSONObject homeObj = root.optJSONObject("homeWifi");
            if (homeObj != null) {
                Iterator<String> it = homeObj.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    homeWifi.put(k.toUpperCase(Locale.ROOT), (float) homeObj.optDouble(k, -70.0));
                }
            }
            homeConnectedBssid = root.optString("homeBssid", "").toUpperCase(Locale.ROOT);
            homeConnectedSsid = root.optString("homeSsid", "");
        } catch (Exception ignored) {}
    }

    public synchronized void stop() {
        running = false;
        calibTarget = 0;
        mainHandler.removeCallbacksAndMessages(null);
        cancelWakeAlarm();
        cancelSignificantMotionTrigger();
        releaseAllWakeLocks();
        stopBleScan();
        unregisterSystemReceivers();
        stopLocationUpdates();
        stopImuSensors();
        armGyroGesture(false);
    }

    // ------------------------------------------------------------------ RADIO FILTERING HELPERS
    /** Keeps permanent & modern mesh/multi-SSID routers; filters out placeholder MACs & phone hotspots. */
    private static boolean isPermanentWifiBssid(String mac, String ssid) {
        if (mac == null || mac.length() < 12) return false;
        if ("02:00:00:00:00:00".equals(mac) || "00:00:00:00:00:00".equals(mac)) return false;
        if (ssid != null && !ssid.isEmpty()) {
            String low = ssid.toLowerCase(Locale.ROOT);
            if (low.contains("iphone") || low.contains("androidap") || low.contains("galaxy")
                || low.contains("redmi") || low.contains("poco") || low.contains("hotspot")
                || low.contains("pixel_") || low.contains("модем")) {
                return false;
            }
        }
        return true;
    }

    private static boolean isStableBleBeacon(ScanResult sr) {
        if (sr == null) return false;
        ScanRecord rec = sr.getScanRecord();
        if (rec != null) {
            // Skip rotating phone adverts (Apple, Google, Microsoft, Samsung phones)
            if (rec.getManufacturerSpecificData(0x004C) != null) return false;
            if (rec.getManufacturerSpecificData(0x00E0) != null) return false;
            if (rec.getManufacturerSpecificData(0x0006) != null) return false;
            if (rec.getManufacturerSpecificData(0x0075) != null) return false;
        }
        return true;
    }

    @SuppressWarnings("deprecation")
    private String[] getConnectedWifiIdentity() {
        String[] res = new String[]{"", ""};
        if (wifiMgr == null || !hasFineLocationPermission(ctx)) return res;
        try {
            WifiInfo wi = wifiMgr.getConnectionInfo();
            if (wi != null && wi.getNetworkId() != -1) {
                String bssid = wi.getBSSID();
                if (bssid != null && !bssid.equals("02:00:00:00:00:00") && !bssid.equals("00:00:00:00:00:00")) {
                    res[0] = bssid.toUpperCase(Locale.ROOT);
                }
                String ssid = wi.getSSID();
                if (ssid != null) {
                    ssid = ssid.replace("\"", "").trim();
                    if (!ssid.isEmpty() && !"<unknown ssid>".equalsIgnoreCase(ssid)) {
                        res[1] = ssid;
                    }
                }
            }
        } catch (Exception ignored) {}
        return res;
    }

    private boolean isConnectedToHomeWifi() {
        if ((homeConnectedBssid == null || homeConnectedBssid.isEmpty())
            && (homeConnectedSsid == null || homeConnectedSsid.isEmpty())) {
            return false;
        }
        String[] cur = getConnectedWifiIdentity();
        if (homeConnectedBssid != null && !homeConnectedBssid.isEmpty()
            && homeConnectedBssid.equalsIgnoreCase(cur[0])) {
            return true;
        }
        return homeConnectedSsid != null && !homeConnectedSsid.isEmpty()
            && homeConnectedSsid.equals(cur[1]);
    }

    // ------------------------------------------------------------------ BLE & WI-FI ENGINE
    private void onBleSeenOnMain(String mac, String devName, int rssi) {
        long nowEl = SystemClock.elapsedRealtime();
        if (calibTarget == 1) {
            List<Integer> list = calibBle.get(mac);
            if (list == null) {
                list = new ArrayList<>();
                calibBle.put(mac, list);
            }
            if (list.size() < 30) list.add(rssi);
            if (devName != null && !devName.isEmpty()) {
                calibBleNames.put(mac, devName);
            }
            return;
        }

        String matchedKey = mac;
        if (!anchorBle.containsKey(mac) && devName != null && !devName.isEmpty()) {
            for (Map.Entry<String, String> ne : anchorBleNames.entrySet()) {
                if (devName.equals(ne.getValue())) {
                    matchedKey = ne.getKey();
                    break;
                }
            }
        }
        if (!anchorBle.containsKey(matchedKey)) return;

        RssiSample s = liveBle.get(matchedKey);
        if (s == null) {
            liveBle.put(matchedKey, new RssiSample(rssi, nowEl));
        } else {
            s.emaRssi = (rssi > s.emaRssi) ? (s.emaRssi * 0.25f + rssi * 0.75f) : (s.emaRssi * 0.50f + rssi * 0.50f);
            s.lastSeenElapsedMs = nowEl;
            s.count++;
        }

        if (running && calibTarget == 0 && armedForReturn) {
            acquirePulseWakeLock(6_000L);
            lastMotionElapsedMs = nowEl;
            if (isRfBasedMode(Prefs.getProxMode(ctx))) {
                evaluateRfTick();
            }
        }
    }

    private void startBleScan(boolean lowLatency, boolean useFilters) {
        if (!hasBleScanPermission(ctx)) return;
        if (useFilters && anchorBle.isEmpty()) {
            stopBleScan();
            return;
        }
        if (bleScanning && bleLowLatency == lowLatency && bleFilteredMode == useFilters) return;
        stopBleScan();
        try {
            BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = (bm != null) ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled()) return;
            bleScanner = adapter.getBluetoothLeScanner();
            if (bleScanner == null) return;

            List<ScanFilter> filters = null;
            if (useFilters) {
                filters = new ArrayList<>();
                for (String mac : anchorBle.keySet()) {
                    try { filters.add(new ScanFilter.Builder().setDeviceAddress(mac).build()); } catch (Exception ignored) {}
                }
                for (String nm : anchorBleNames.values()) {
                    if (nm != null && !nm.isEmpty()) {
                        try { filters.add(new ScanFilter.Builder().setDeviceName(nm).build()); } catch (Exception ignored) {}
                    }
                }
                if (filters.isEmpty()) return;
            }

            ScanSettings.Builder sb = new ScanSettings.Builder()
                .setScanMode(lowLatency ? ScanSettings.SCAN_MODE_LOW_LATENCY : ScanSettings.SCAN_MODE_BALANCED)
                .setReportDelay(0L)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT);

            bleScanner.startScan(filters, sb.build(), bleCallback);
            bleScanning = true;
            bleLowLatency = lowLatency;
            bleFilteredMode = useFilters;
        } catch (SecurityException | IllegalStateException ignored) {
            bleScanning = false;
        }
    }

    private void stopBleScan() {
        if (bleScanning && bleScanner != null) {
            try { bleScanner.stopScan(bleCallback); } catch (Exception ignored) {}
        }
        bleScanning = false;
    }

    private void registerSystemReceivers() {
        if (receiversReg) return;
        boolean modernWifiOk = false;
        // Android 11+ (API 30+): prefer modern WifiManager.ScanResultsCallback (prevents double-callback!)
        if (Build.VERSION.SDK_INT >= 30 && wifiMgr != null && modernWifiScanCallback == null) {
            try {
                WifiManager.ScanResultsCallback cb = new WifiManager.ScanResultsCallback() {
                    @Override
                    public void onScanResultsAvailable() {
                        if (!running) return;
                        acquirePulseWakeLock(6_000L);
                        ingestWifiScanResults(calibTarget != 0);
                        if (calibTarget == 0 && isRfBasedMode(Prefs.getProxMode(ctx))) {
                            evaluateRfTick();
                        }
                    }
                };
                wifiMgr.registerScanResultsCallback(ctx.getMainExecutor(), cb);
                modernWifiScanCallback = cb;
                modernWifiOk = true;
            } catch (Exception ignored) {}
        }

        try {
            IntentFilter f = new IntentFilter();
            if (!modernWifiOk) {
                f.addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
            }
            f.addAction(Intent.ACTION_SCREEN_ON);
            f.addAction(Intent.ACTION_SCREEN_OFF);
            f.addAction(Intent.ACTION_USER_PRESENT);
            // Protected system broadcasts deliver properly with RECEIVER_NOT_EXPORTED on Android 13+!
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(systemReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            else ctx.registerReceiver(systemReceiver, f);
            receiversReg = true;
        } catch (Exception ignored) {}
    }

    private void unregisterSystemReceivers() {
        if (receiversReg) {
            try { ctx.unregisterReceiver(systemReceiver); } catch (Exception ignored) {}
            receiversReg = false;
        }
        if (Build.VERSION.SDK_INT >= 30 && wifiMgr != null && modernWifiScanCallback != null) {
            try {
                wifiMgr.unregisterScanResultsCallback((WifiManager.ScanResultsCallback) modernWifiScanCallback);
            } catch (Exception ignored) {}
            modernWifiScanCallback = null;
        }
    }

    @SuppressWarnings("deprecation")
    private void triggerWifiScan(boolean force) {
        if (wifiMgr == null || !hasFineLocationPermission(ctx)) return;
        long nowEl = SystemClock.elapsedRealtime();
        int spd = Prefs.getProxWifiSpeed(ctx); // 0=Turbo, 1=Fast, 2=Eco
        long minInterval;
        if (force) {
            minInterval = 1_800L;
        } else if (onHomeWifiNow && !armedForReturn) {
            minInterval = 60_000L;
        } else if (wifiThrottled) {
            minInterval = (armedForReturn && (wifiMatched >= 1 || bleMatched >= 1 || forceTestArm)) ? 12_000L : 25_000L;
        } else if (armedForReturn && (wifiMatched >= 1 || bleMatched >= 1 || forceTestArm)) {
            minInterval = (spd == 0) ? 2_500L : (spd == 1 ? 5_000L : 10_000L);
        } else if (armedForReturn) {
            minInterval = (spd == 0) ? 5_000L : (spd == 1 ? 10_000L : 20_000L);
        } else {
            minInterval = (spd == 0) ? 6_000L : (spd == 1 ? 12_000L : 20_000L);
        }
        if ((nowEl - lastWifiScanReqElapsedMs) < minInterval) return;
        lastWifiScanReqElapsedMs = nowEl;
        try {
            boolean accepted = wifiMgr.startScan();
            boolean prevThr = wifiThrottled;
            wifiThrottled = !accepted;
            if (wifiThrottled && !prevThr) {
                addDiagLog("⚠ startScan() отклонён Android (лимит сканов!)");
            }
        } catch (Exception ignored) {}
    }

    @SuppressWarnings("deprecation")
    private void ingestWifiScanResults(boolean forCalibration) {
        if (wifiMgr == null || !hasFineLocationPermission(ctx)) return;
        try {
            List<android.net.wifi.ScanResult> list = wifiMgr.getScanResults();
            if (list == null || list.isEmpty()) return;

            long nowEl = SystemClock.elapsedRealtime();
            long newestSeenEl = 0L;

            for (android.net.wifi.ScanResult sr : list) {
                if (sr == null || sr.BSSID == null || sr.BSSID.isEmpty()) continue;
                String bssid = sr.BSSID.toUpperCase(Locale.ROOT);
                int rssi = sr.level;
                if (rssi < -96 || rssi > -10) continue;

                long scanEl = (sr.timestamp > 0L) ? (sr.timestamp / 1000L) : nowEl;
                if (scanEl > nowEl + 5_000L) scanEl = nowEl;
                if (scanEl > newestSeenEl) newestSeenEl = scanEl;

                long ageMs = Math.max(0L, nowEl - scanEl);
                if (forCalibration) {
                    // Reject stale cached networks (> 30s old) during calibration!
                    if (ageMs > 30_000L) continue;
                    String ssid = (sr.SSID != null) ? sr.SSID : "";
                    if (isPermanentWifiBssid(bssid, ssid)) {
                        Long prevTs = calibWifiLastTs.get(bssid);
                        if (prevTs == null || scanEl > prevTs) {
                            calibWifiLastTs.put(bssid, scanEl);
                            List<Integer> vals = calibWifi.get(bssid);
                            if (vals == null) {
                                vals = new ArrayList<>();
                                calibWifi.put(bssid, vals);
                            }
                            if (vals.size() < 8) vals.add(rssi);
                        }
                    }
                    continue;
                }

                if (ageMs > 75_000L) continue;
                // Only track known entrance/home BSSIDs to prevent unbounded memory growth!
                if (!anchorWifi.containsKey(bssid) && !homeWifi.containsKey(bssid)) continue;

                RssiSample s = liveWifi.get(bssid);
                if (s == null) {
                    liveWifi.put(bssid, new RssiSample(rssi, scanEl));
                } else if (scanEl > s.lastSeenElapsedMs) {
                    long gapMs = scanEl - s.lastSeenElapsedMs;
                    if (rssi > s.emaRssi && (gapMs >= 10_000L || (rssi - s.emaRssi) >= 7.0f)) {
                        s.emaRssi = rssi;
                    } else if (rssi > s.emaRssi) {
                        s.emaRssi = s.emaRssi * 0.20f + rssi * 0.80f;
                    } else {
                        s.emaRssi = s.emaRssi * 0.35f + rssi * 0.65f;
                    }
                    s.lastSeenElapsedMs = scanEl;
                    s.count++;
                }
            }

            if (newestSeenEl > 0L) {
                lastFreshWifiElapsedMs = Math.max(lastFreshWifiElapsedMs, newestSeenEl);
                wifiAgeSec = (int) Math.max(0L, (nowEl - newestSeenEl) / 1000L);
            }
        } catch (SecurityException ignored) {}
    }

    private void evaluateRfTick() {
        if (!running || calibTarget != 0) return;
        if (anchorWifi.isEmpty() && anchorBle.isEmpty()) return;

        long nowEl = SystemClock.elapsedRealtime();
        long nowWall = System.currentTimeMillis();

        onHomeWifiNow = isConnectedToHomeWifi();
        if (prevOnHomeWifi && !onHomeWifiNow) {
            leftHomeWifiElapsedMs = nowEl;
            lastMotionElapsedMs = nowEl;
            homeWifiConnectedSinceEl = 0L;
        } else if (!prevOnHomeWifi && onHomeWifiNow) {
            homeWifiConnectedSinceEl = nowEl;
        } else if (!onHomeWifiNow) {
            homeWifiConnectedSinceEl = 0L;
        }
        prevOnHomeWifi = onHomeWifiNow;

        boolean approachFast = armedForReturn && (wifiMatched >= 1 || bleMatched >= 1 || forceTestArm);
        startBleScan(approachFast, true);
        ingestWifiScanResults(false);
        triggerWifiScan(false);

        if (lastFreshWifiElapsedMs > 0L) {
            wifiAgeSec = (int) Math.max(0L, (nowEl - lastFreshWifiElapsedMs) / 1000L);
        }

        long wifiExpiryMs = (!wifiThrottled && wifiAgeSec >= 0 && wifiAgeSec <= 12) ? 20_000L : 65_000L;

        // 1. Power-Law Weighted Two-Sided Gaussian Wi-Fi similarity:
        //    - Close entrance routers (-55..-72 dBm) dominate over distant courtyard networks (-84 dBm).
        //    - Penalizes BOTH too-weak signals (far away) AND way-too-strong signals (+12 dB courtyard LOS to upper floors).
        double wifiNum = 0.0, wifiDen = 0.0;
        int wMatch = 0;
        int strongWifiClose = 0;
        for (Map.Entry<String, Float> ref : anchorWifi.entrySet()) {
            float refRssi = ref.getValue();
            double baseW = clamp((refRssi + 92.0) / 36.0, 0.14, 1.0);
            double w = baseW * baseW; // quadratic emphasis on closest entrance APs
            wifiDen += w;
            RssiSample cur = liveWifi.get(ref.getKey());
            if (cur != null && (nowEl - cur.lastSeenElapsedMs) <= wifiExpiryMs) {
                wMatch++;
                float diff = cur.emaRssi - refRssi;
                double sim;
                if (diff >= -6.0f && diff <= 6.0f) {
                    // Pocket / hand attenuation tolerance plateau
                    sim = 1.0;
                    if (refRssi >= -78f) strongWifiClose++;
                } else if (diff < -6.0f) {
                    // Farther away: sharp decay (sigma = 7.5 dB) prevents 30-50m false opens
                    double d = diff + 6.0;
                    sim = Math.exp(-(d * d) / (2.0 * 7.5 * 7.5));
                } else {
                    // Much stronger than at porch (open courtyard LOS to upper floors): upper penalty
                    double d = diff - 6.0;
                    sim = Math.exp(-(d * d) / (2.0 * 9.0 * 9.0));
                }
                wifiNum += w * sim;
            }
        }
        double wifiScore = (wifiDen > 0.0) ? (wifiNum / wifiDen) : 0.0;
        // Single stray router out of 3+ anchor APs cannot trigger an unlock from 50m away
        if (anchorWifi.size() >= 3 && wMatch == 1) {
            wifiScore = Math.min(wifiScore, 0.45);
        }

        // 2. Power-Law Weighted Two-Sided Gaussian Static BLE similarity
        double bleNum = 0.0, bleDen = 0.0;
        int bMatch = 0;
        int strongBleClose = 0;
        for (Map.Entry<String, Float> ref : anchorBle.entrySet()) {
            float refRssi = ref.getValue();
            double baseW = clamp((refRssi + 92.0) / 36.0, 0.20, 1.0);
            double w = baseW * baseW;
            bleDen += w;
            RssiSample cur = liveBle.get(ref.getKey());
            if (cur != null && (nowEl - cur.lastSeenElapsedMs) <= 10_000L) {
                bMatch++;
                float diff = cur.emaRssi - refRssi;
                double sim;
                if (diff >= -7.0f && diff <= 7.0f) {
                    sim = 1.0;
                    if (refRssi >= -80f) strongBleClose++;
                } else if (diff < -7.0f) {
                    double d = diff + 7.0;
                    sim = Math.exp(-(d * d) / (2.0 * 8.0 * 8.0));
                } else {
                    double d = diff - 7.0;
                    sim = Math.exp(-(d * d) / (2.0 * 9.5 * 9.5));
                }
                bleNum += w * sim;
            }
        }
        double bleScore = (bleDen > 0.0) ? (bleNum / bleDen) : 0.0;

        if (wMatch > 0 || bMatch > 0) {
            lastAnyAnchorSeenElapsedMs = nowEl;
        }

        // 3. Optional Apartment Contrast Score
        double homeScore = 0.0;
        if (!homeWifi.isEmpty()) {
            double hNum = 0.0, hDen = 0.0;
            for (Map.Entry<String, Float> ref : homeWifi.entrySet()) {
                float refRssi = ref.getValue();
                double w = clamp((refRssi + 96.0) / 42.0, 0.20, 1.0);
                hDen += w;
                RssiSample cur = liveWifi.get(ref.getKey());
                if (cur != null && (nowEl - cur.lastSeenElapsedMs) <= wifiExpiryMs) {
                    float diff = cur.emaRssi - refRssi;
                    double sim = (diff >= -5.0f) ? 1.0
                        : Math.exp(-((diff + 5.0) * (diff + 5.0)) / (2.0 * 10.5 * 10.5));
                    hNum += w * sim;
                }
            }
            homeScore = (hDen > 0.0) ? (hNum / hDen) : 0.0;
        }
        homeMatchPct = Math.max(0, Math.min(100, (int) Math.round(homeScore * 100.0)));

        // 4. Adaptive Fusion (require Wi-Fi corroboration when Wi-Fi anchor exists so 1 stray BLE packet can't fire at 50m)
        double fused;
        if (!anchorWifi.isEmpty() && !anchorBle.isEmpty()) {
            if (bMatch >= 1 && (wifiScore >= 0.35 || bMatch >= 2)) {
                fused = Math.max(wifiScore, 0.45 * bleScore + 0.55 * wifiScore);
                if (strongBleClose >= 1 && bleScore >= 0.85 && wifiScore >= 0.30) {
                    fused = Math.max(fused, 0.70 * bleScore + 0.30 * wifiScore);
                }
            } else {
                fused = wifiScore;
            }
        } else if (!anchorWifi.isEmpty()) {
            fused = wifiScore;
        } else {
            fused = bleScore;
        }

        rfMatchPct = Math.max(0, Math.min(100, (int) Math.round(fused * 100.0)));
        wifiMatched = wMatch;
        bleMatched = bMatch;

        int mode = Prefs.getProxMode(ctx);
        int thresh = getRfThresholdPct();

        // CRITICAL FIX: Smart Home Wi-Fi transition window!
        // If phone auto-connects to Home Wi-Fi while walking up to the entrance (floors 1-4),
        // keep armed for 55s while entrance RF dominates so arrival unlock STILL fires!
        long homeDwellMs = (onHomeWifiNow && homeWifiConnectedSinceEl > 0L) ? (nowEl - homeWifiConnectedSinceEl) : 0L;
        boolean insideApartmentByProfile = !homeWifi.isEmpty() && homeMatchPct >= 62 && homeMatchPct >= rfMatchPct - 6;
        boolean settledOnHomeWifi = onHomeWifiNow && (!armedForReturn || (homeDwellMs >= 55_000L && (homeWifi.isEmpty() || homeMatchPct >= rfMatchPct)));
        boolean blockedByHome = settledOnHomeWifi || insideApartmentByProfile;

        if (mode == Prefs.PROX_MODE_GPS_GYRO) {
            boolean near = (rfMatchPct >= 30 || wMatch >= 2 || bMatch >= 1) && !blockedByHome;
            inZone = near;
            armGyroGesture(near);
            emitStatus(near
                ? ("У подъезда (RF " + rfMatchPct + "%) • Поверните телефон 2 раза")
                : ("Жест ждёт подхода (RF " + rfMatchPct + "% • Wi-Fi " + wMatch + "/" + anchorWifi.size() + ")"),
                true);
            return;
        }

        if (settledOnHomeWifi) {
            if (!forceTestArm && armedForReturn) {
                armedForReturn = false;
                Prefs.setProxArmed(ctx, false);
                addDiagLog("🏠 Дома на Wi-Fi (>55с) → снят со взвода");
            }
            lowMatchSinceElapsedMs = 0L;
            highMatchStreak = 0;
            inZone = false;
            updatePocketWakeLock();
            emitStatus(buildRfStatusLine(), true);
            return;
        }

        // 5. Bulletproof Arming (supports both Wi-Fi+BLE and BLE-only anchors!)
        if (!forceTestArm && !armedForReturn) {
            boolean bleOnly = anchorWifi.isEmpty() && !anchorBle.isEmpty();
            boolean freshLow = bleOnly
                ? (bleMatched == 0 && rfMatchPct <= 15)
                : (rfMatchPct <= 20 && wifiAgeSec >= 0 && wifiAgeSec <= 55);
            boolean goneLongEnough = (lastAnyAnchorSeenElapsedMs > 0L
                && (nowEl - lastAnyAnchorSeenElapsedMs) >= 120_000L && rfMatchPct <= 15);
            boolean leftHomeAndGone = (leftHomeWifiElapsedMs > 0L
                && (nowEl - leftHomeWifiElapsedMs) >= 45_000L && rfMatchPct <= 25);

            if (freshLow) {
                if (lowMatchSinceElapsedMs == 0L) lowMatchSinceElapsedMs = nowEl;
                if ((nowEl - lowMatchSinceElapsedMs) >= 15_000L) {
                    armedForReturn = true;
                    Prefs.setProxArmed(ctx, true);
                    addDiagLog("⚡ АВТО-ВЗВОД (RF " + rfMatchPct + "% • Wi-Fi " + wifiMatched + "/" + anchorWifi.size() + ")");
                }
            } else if (goneLongEnough || leftHomeAndGone) {
                armedForReturn = true;
                Prefs.setProxArmed(ctx, true);
                addDiagLog("⚡ АВТО-ВЗВОД (" + (leftHomeAndGone ? "уход с дом. Wi-Fi" : "нет сетей 2 мин") + ")");
            } else if (rfMatchPct > 30) {
                lowMatchSinceElapsedMs = 0L;
            }
        }

        // 6. Trigger condition with 2-hit borderline stability (instant if clearly >= thresh+10%, confirmed if borderline)
        boolean matchedNow;
        if (mode == Prefs.PROX_MODE_WIFI_SIMPLE) {
            matchedNow = !blockedByHome && (
                rfMatchPct >= thresh
                || (strongWifiClose >= 2 && rfMatchPct >= Math.max(40, thresh - 8))
                || (strongBleClose >= 1 && (anchorWifi.isEmpty() || wifiScore >= 0.35))
            );
        } else {
            matchedNow = !blockedByHome && rfMatchPct >= thresh;
        }

        if (matchedNow) {
            highMatchStreak++;
            inZone = true;
        } else {
            highMatchStreak = 0;
            inZone = false;
        }

        int neededStreak = (forceTestArm || rfMatchPct >= Math.min(98, thresh + 10)) ? 1 : 2;
        if (armedForReturn
            && highMatchStreak >= neededStreak
            && (nowWall - lastTriggerMs >= 40_000L)) {
            armedForReturn = false;
            Prefs.setProxArmed(ctx, false);
            forceTestArm = false;
            highMatchStreak = 0;
            String reason = "Подход к подъезду (RF " + rfMatchPct + "% • Wi-Fi "
                + wifiMatched + "/" + anchorWifi.size()
                + (anchorBle.isEmpty() ? "" : (" • BLE " + bleMatched + "/" + anchorBle.size())) + ")";
            addDiagLog("🔓 " + reason);
            triggerDoorOpen(reason);
        } else {
            emitStatus(buildRfStatusLine(), true);
        }
        updatePocketWakeLock();
    }

    private String buildRfStatusLine() {
        if (calibTarget == 1) return "📡 Сканирую Wi-Fi + BLE подъезда (4с)...";
        if (calibTarget == 2) return "🏠 Сканирую Wi-Fi квартиры (3.5с)...";
        int thresh = getRfThresholdPct();
        if (onHomeWifiNow && !armedForReturn) {
            return "🏠 Подключён к дом. Wi-Fi (защита дома) • RF " + rfMatchPct + "%";
        }
        String base = "RF " + rfMatchPct + "% (порог " + thresh + "%) • Wi-Fi "
            + wifiMatched + "/" + anchorWifi.size()
            + (anchorBle.isEmpty() ? "" : (" • BLE " + bleMatched + "/" + anchorBle.size()));
        if (!homeWifi.isEmpty() && homeMatchPct >= 62 && homeMatchPct >= rfMatchPct - 6) {
            return base + " • 🏠 В квартире (" + homeMatchPct + "%)";
        }
        if (armedForReturn) {
            if (forceTestArm) return base + " • ⚡ ВЗВЕДЁН (ТЕСТ)";
            return base + (wifiThrottled ? " • ВЗВЕДЁН (⚠ лимит Wi-Fi)" : " • ВЗВЕДЁН");
        }
        if (lowMatchSinceElapsedMs > 0L) {
            long secLeft = Math.max(1L, 15L - ((SystemClock.elapsedRealtime() - lowMatchSinceElapsedMs) / 1000L));
            return base + " • Взвод через " + secLeft + "с...";
        }
        return base + " • У двери (отойдите для взвода)";
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    // ------------------------------------------------------------------ LEGACY IMU & GESTURE SENSORS
    private void startImuSensors() {
        if (sensorMgr == null || imuActive) return;
        imuActive = true;

        Sensor rot = sensorMgr.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (rot == null) rot = sensorMgr.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
        if (rot != null) sensorMgr.registerListener(this, rot, SensorManager.SENSOR_DELAY_GAME);

        Sensor linAcc = sensorMgr.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION);
        hasLinearAccel = (linAcc != null);
        if (linAcc != null) sensorMgr.registerListener(this, linAcc, SensorManager.SENSOR_DELAY_GAME);

        Sensor hwStep = hasActivityPermission(ctx) ? sensorMgr.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) : null;
        if (hwStep != null) {
            usingHwStepDetector = true;
            sensorMgr.registerListener(this, hwStep, SensorManager.SENSOR_DELAY_FASTEST);
        } else {
            usingHwStepDetector = false;
        }
        if (!usingHwStepDetector || !hasLinearAccel) {
            Sensor acc = sensorMgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            if (acc != null) sensorMgr.registerListener(this, acc, SensorManager.SENSOR_DELAY_GAME);
        }

        Sensor baro = sensorMgr.getDefaultSensor(Sensor.TYPE_PRESSURE);
        hasBarometer = (baro != null);
        if (baro != null) sensorMgr.registerListener(this, baro, SensorManager.SENSOR_DELAY_NORMAL);
    }

    private void stopImuSensors() {
        if (sensorMgr != null && (imuActive || gyroGestureActive)) {
            try { sensorMgr.unregisterListener(this); } catch (Exception ignored) {}
        }
        imuActive = false;
        gyroGestureActive = false;
    }

    private void armGyroGesture(boolean enable) {
        if (sensorMgr == null || enable == gyroGestureActive) return;
        if (enable) {
            Sensor gyro = sensorMgr.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
            if (gyro != null) {
                gyroGestureActive = sensorMgr.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME);
            }
        } else {
            Sensor gyro = sensorMgr.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
            if (gyro != null) {
                try { sensorMgr.unregisterListener(this, gyro); } catch (Exception ignored) {}
            }
            gyroGestureActive = false;
        }
    }

    private void startLocationUpdates() {
        if (locMgr == null || locActive) return;
        try {
            boolean any = false;
            if (locMgr.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locMgr.requestLocationUpdates(LocationManager.GPS_PROVIDER, 6000L, 5f, this, Looper.getMainLooper());
                any = true;
            }
            if (locMgr.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locMgr.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 8000L, 8f, this, Looper.getMainLooper());
                any = true;
            }
            locActive = any;
            Location best = getBestLastKnown(locMgr);
            if (best != null) onLocationChanged(best);
        } catch (SecurityException ignored) {}
    }

    private void stopLocationUpdates() {
        if (locMgr != null && locActive) {
            try { locMgr.removeUpdates(this); } catch (Exception ignored) {}
        }
        locActive = false;
    }

    public static Location getBestLastKnown(LocationManager lm) {
        if (lm == null) return null;
        Location best = null;
        String[] provs = {LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER};
        for (String p : provs) {
            try {
                Location l = lm.getLastKnownLocation(p);
                if (l == null) continue;
                if (best == null || (l.getTime() > best.getTime() - 30_000L && l.getAccuracy() < best.getAccuracy())) {
                    best = l;
                }
            } catch (Exception ignored) {}
        }
        return best;
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (!running || event == null || event.values == null) return;
        int type = event.sensor.getType();

        if (type == Sensor.TYPE_GYROSCOPE && gyroGestureActive && event.values.length >= 3) {
            handleGyroGesture(event.values[0], event.values[1], event.values[2]);
            return;
        }

        if (type == Sensor.TYPE_ROTATION_VECTOR || type == Sensor.TYPE_GAME_ROTATION_VECTOR) {
            SensorManager.getRotationMatrixFromVector(rotMat, event.values);
            SensorManager.getOrientation(rotMat, orient);
            deviceHeadingRad = orient[0];
            if (!hasWalkVec) {
                float deg = (float) Math.toDegrees(deviceHeadingRad);
                if (deg < 0f) deg += 360f;
                headingDeg = deg;
            }
            hasHeading = true;
            maybeEmitThrottled();
            return;
        }

        if (type == Sensor.TYPE_LINEAR_ACCELERATION && event.values.length >= 3) {
            accumulateWorldStepImpulse(event.values[0], event.values[1], event.values[2]);
            return;
        }

        if (type == Sensor.TYPE_PRESSURE && event.values.length > 0) {
            float raw = event.values[0];
            if (raw > 100f) {
                currentPressure = (currentPressure < 100f) ? raw : (currentPressure * 0.85f + raw * 0.15f);
                if (anchorPressure > 100f) posZ = SensorManager.getAltitude(anchorPressure, currentPressure);
            }
            return;
        }

        if (type == Sensor.TYPE_STEP_DETECTOR && usingHwStepDetector) {
            onStepDetected();
            return;
        }

        if (type == Sensor.TYPE_ACCELEROMETER && event.values.length >= 3) {
            float ax = event.values[0], ay = event.values[1], az = event.values[2];
            if (!hasLinearAccel && hasHeading) {
                float lx = ax - 9.80665f * rotMat[6];
                float ly = ay - 9.80665f * rotMat[7];
                float lz = az - 9.80665f * rotMat[8];
                accumulateWorldStepImpulse(lx, ly, lz);
            }
            if (!usingHwStepDetector) {
                float mag = (float) Math.sqrt(ax * ax + ay * ay + az * az);
                accelGravity = 0.90f * accelGravity + 0.10f * mag;
                float dyn = mag - accelGravity;
                long now = System.currentTimeMillis();
                if (stepArmedHigh && dyn > 1.35f) {
                    if (now - lastStepMs >= 340L) {
                        lastStepMs = now;
                        stepArmedHigh = false;
                        onStepDetected();
                    }
                } else if (!stepArmedHigh && dyn < 0.50f) {
                    stepArmedHigh = true;
                }
            }
        }
    }

    private void accumulateWorldStepImpulse(float lx, float ly, float lz) {
        if (!hasHeading) return;
        float aEast  = rotMat[0] * lx + rotMat[1] * ly + rotMat[2] * lz;
        float aNorth = rotMat[3] * lx + rotMat[4] * ly + rotMat[5] * lz;
        float aUp    = rotMat[6] * lx + rotMat[7] * ly + rotMat[8] * lz;

        pcaEast[pcaCursor] = aEast;
        pcaNorth[pcaCursor] = aNorth;
        pcaCursor = (pcaCursor + 1) % PCA_BUF_MAX;
        if (pcaCount < PCA_BUF_MAX) pcaCount++;

        stepPushEast  *= 0.93f;
        stepPushNorth *= 0.93f;
        if (aUp > 0.35f) {
            float w = Math.min(aUp, 5.0f);
            stepPushEast  += aEast * w;
            stepPushNorth += aNorth * w;
        }
    }

    private boolean extractPcaWalkingDirection(float[] outUnitXY) {
        if (pcaCount < 8) return false;
        double meanE = 0.0, meanN = 0.0;
        for (int i = 0; i < pcaCount; i++) {
            meanE += pcaEast[i];
            meanN += pcaNorth[i];
        }
        meanE /= pcaCount;
        meanN /= pcaCount;

        double cxx = 0.0, cyy = 0.0, cxy = 0.0;
        for (int i = 0; i < pcaCount; i++) {
            double de = pcaEast[i] - meanE;
            double dn = pcaNorth[i] - meanN;
            cxx += de * de;
            cyy += dn * dn;
            cxy += de * dn;
        }
        if (cxx + cyy < 1.2) return false;

        double theta = 0.5 * Math.atan2(2.0 * cxy, cxx - cyy);
        float vx = (float) Math.cos(theta);
        float vy = (float) Math.sin(theta);

        float pushMag = (float) Math.hypot(stepPushEast, stepPushNorth);
        if (pushMag > 0.35f) {
            if (vx * stepPushEast + vy * stepPushNorth < 0f) { vx = -vx; vy = -vy; }
        } else if (hasWalkVec && (vx * walkVecX + vy * walkVecY < 0f)) {
            vx = -vx; vy = -vy;
        }
        outUnitXY[0] = vx;
        outUnitXY[1] = vy;
        return true;
    }

    private void onStepDetected() {
        long nowMs = System.currentTimeMillis();
        if (lastStepTimeMs > 0L && (nowMs - lastStepTimeMs) > 2500L) reverseStepStreak = 0;
        lastStepTimeMs = nowMs;
        totalSteps++;

        int mode = Prefs.getProxMode(ctx);
        if (isRfBasedMode(mode) || mode == Prefs.PROX_MODE_GPS_GYRO) return;

        float[] pcaDir = new float[2];
        if (extractPcaWalkingDirection(pcaDir)) {
            float ux = pcaDir[0], uy = pcaDir[1];
            if (!hasWalkVec) {
                walkVecX = ux; walkVecY = uy; hasWalkVec = true; reverseStepStreak = 0;
            } else {
                float dot = walkVecX * ux + walkVecY * uy;
                if (dot < -0.25f) {
                    reverseStepStreak++;
                    if (reverseStepStreak >= 2) { walkVecX = ux; walkVecY = uy; reverseStepStreak = 0; }
                } else {
                    reverseStepStreak = 0;
                    float nx = 0.55f * walkVecX + 0.45f * ux;
                    float ny = 0.55f * walkVecY + 0.45f * uy;
                    float nLen = (float) Math.hypot(nx, ny);
                    if (nLen > 0.01f) { walkVecX = nx / nLen; walkVecY = ny / nLen; }
                }
            }
        }
        stepPushEast *= 0.25f;
        stepPushNorth *= 0.25f;
        if (!anchored) return;

        float stepLen = Prefs.getProxStepMeters(ctx);
        float dirX, dirY;
        if (hasWalkVec) {
            dirX = walkVecX; dirY = walkVecY;
            float deg = (float) Math.toDegrees(Math.atan2(dirX, dirY));
            if (deg < 0f) deg += 360f;
            headingDeg = deg;
        } else {
            float h = hasHeading ? deviceHeadingRad : 0f;
            dirX = (float) Math.sin(h);
            dirY = (float) Math.cos(h);
        }

        posX += stepLen * dirX;
        posY += stepLen * dirY;

        float dist = computeImuDistance();
        int triggerRad = Prefs.getProxRadiusMeters(ctx);
        int awayDist = Math.max(triggerRad + 2, Prefs.getProxAwayMeters(ctx));
        if (dist >= awayDist) {
            armedForReturn = true;
            Prefs.setProxArmed(ctx, true);
        }

        inZone = (dist <= triggerRad);
        long now = System.currentTimeMillis();
        if (inZone && armedForReturn && (now - lastTriggerMs >= 30_000L)) {
            armedForReturn = false;
            Prefs.setProxArmed(ctx, false);
            triggerDoorOpen("Возврат в точку двери (" + String.format(Locale.US, "%.1f м", dist) + ")");
        } else {
            emitStatus(buildImuStatusLine(), true);
        }
    }

    private float computeImuDistance() {
        return (float) Math.hypot(posX, posY);
    }

    private String buildImuStatusLine() {
        float dist = computeImuDistance();
        String dStr = String.format(Locale.US, "%.1f м", dist);
        if (armedForReturn) return "До точки: " + dStr + " • Возврат вооружён (шагов: " + totalSteps + ")";
        if (inZone) return "В точке (0,0) • " + dStr + " • Отойдите на " + Prefs.getProxAwayMeters(ctx) + " м";
        return "До точки: " + dStr + " (шагов: " + totalSteps + ")";
    }

    private void handleGyroGesture(float gx, float gy, float gz) {
        if (!inZone) return;
        float omega = (float) Math.sqrt(gx * gx + gy * gy + gz * gz);
        int sens = Prefs.getProxGyroSensitivity(ctx);
        float thresh = (sens == 0) ? 5.2f : (sens == 2 ? 2.6f : 3.8f);
        long maxWindow = (sens == 0) ? 1100L : (sens == 2 ? 1350L : 1200L);
        long minGap = (sens == 0) ? 180L : (sens == 2 ? 140L : 160L);
        long now = System.currentTimeMillis();

        // Require angular velocity valley between peaks so a single continuous turn never triggers double-twist!
        if (firstPeakMs > 0L && omega < thresh * 0.42f) {
            gyroValleySeen = true;
        }
        if (omega >= thresh) {
            if (firstPeakMs == 0L || (now - firstPeakMs) > maxWindow) {
                firstPeakMs = now;
                lastPeakMs = now;
                gyroValleySeen = false;
            } else if (gyroValleySeen && (now - lastPeakMs) >= minGap) {
                firstPeakMs = 0L;
                lastPeakMs = 0L;
                gyroValleySeen = false;
                if (now - lastTriggerMs >= 15_000L) {
                    triggerDoorOpen("Открыто жестом (двойной поворот)");
                }
            }
        }
    }

    @Override
    public void onLocationChanged(Location loc) {
        if (!running || loc == null || !Prefs.hasHomeLocation(ctx)) return;
        float[] res = new float[1];
        Location.distanceBetween(
            loc.getLatitude(), loc.getLongitude(),
            Prefs.getHomeLat(ctx), Prefs.getHomeLon(ctx),
            res
        );
        gpsDistance = res[0];
        gpsAccuracy = loc.hasAccuracy() ? loc.getAccuracy() : 30f;
    }

    private void triggerDoorOpen(String reason) {
        lastTriggerMs = System.currentTimeMillis();
        emitStatus("🔓 " + reason, true);
        vibrateConfirm();
        if (callback != null) callback.onAutoDoorTriggered(reason);

        PowerManager.WakeLock openWl = null;
        if (powerMgr != null) {
            try {
                openWl = powerMgr.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "domru:door_http");
                openWl.acquire(12_000L);
            } catch (Exception ignored) {}
        }
        final PowerManager.WakeLock wlFinal = openWl;
        new Thread(() -> {
            try {
                boolean ok = DomruApi.openDoor(ctx);
                addDiagLog(ok ? "✓ API openDoor: УСПЕХ" : "✕ API openDoor: ОШИБКА");
                mainHandler.post(() -> emitStatus(ok ? ("✓ " + reason) : "✕ Ошибка открытия двери", true));
            } finally {
                if (wlFinal != null) {
                    try { if (wlFinal.isHeld()) wlFinal.release(); } catch (Exception ignored) {}
                }
            }
        }, "AutoDoorOpen").start();
    }

    private void vibrateConfirm() {
        try {
            Vibrator v = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) {
                long[] pat = new long[]{0, 65, 75, 110};
                if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(pat, -1));
                else v.vibrate(pat, -1);
            }
        } catch (Exception ignored) {}
    }

    private void vibrateShortTick() {
        try {
            Vibrator v = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(45, VibrationEffect.DEFAULT_AMPLITUDE));
                else v.vibrate(45);
            }
        } catch (Exception ignored) {}
    }

    private void maybeEmitThrottled() {
        long now = System.currentTimeMillis();
        if (now - lastEmitMs < 240L) return;
        int mode = Prefs.getProxMode(ctx);
        if (isRfBasedMode(mode)) {
            emitStatus(anchored ? buildRfStatusLine() : "Нажмите «1. Запомнить подъезд» у двери", false);
        } else {
            emitStatus(anchored ? buildImuStatusLine() : "Нажмите «1. Запомнить подъезд» у двери", false);
        }
    }

    private void emitStatus(String text, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && (now - lastEmitMs < 180L)) return;
        lastEmitMs = now;
        if (callback == null) return;
        int mode = Prefs.getProxMode(ctx);
        Telemetry t = new Telemetry();
        t.statusText = text;
        t.posX = posX;
        t.posY = posY;
        t.posZ = posZ;
        t.distanceMeters = computeImuDistance();
        t.headingDeg = headingDeg;
        t.steps = totalSteps;
        t.inZone = inZone;
        t.armedForReturn = armedForReturn;
        t.anchored = anchored;
        t.hasBarometer = hasBarometer;
        t.gpsDistMeters = gpsDistance;
        t.rfMode = isRfBasedMode(mode) || (mode == Prefs.PROX_MODE_GPS_GYRO && anchored);
        t.calibrating = (calibTarget != 0);
        t.rfMatchPct = rfMatchPct;
        t.rfThresholdPct = getRfThresholdPct();
        t.bleMatched = bleMatched;
        t.bleTotal = anchorBle.size();
        t.wifiMatched = wifiMatched;
        t.wifiTotal = anchorWifi.size();
        t.homeMatchPct = homeMatchPct;
        t.hasHomeProfile = !homeWifi.isEmpty() || (homeConnectedBssid != null && !homeConnectedBssid.isEmpty());
        t.onHomeWifi = onHomeWifiNow;
        t.wifiAgeSec = wifiAgeSec;
        t.wifiThrottled = wifiThrottled;
        callback.onTelemetry(t);
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
    @Override public void onProviderEnabled(String provider) {}
    @Override public void onProviderDisabled(String provider) {}
}
