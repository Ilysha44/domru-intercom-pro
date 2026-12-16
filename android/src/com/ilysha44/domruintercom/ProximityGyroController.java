package com.ilysha44.domruintercom;

import android.Manifest;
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

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Bulletproof Entrance Auto-Unlock Engine v2.2.0 for Dom.ru Smart Intercom:
 *
 * ZERO GPS/GLONASS dependency (works 100% even under urban GPS jamming/spoofing!):
 *
 * 1) PROX_MODE_RF_FUSION (Recommended ★):
 *    - Permanent Wi-Fi BSSID/RSSI signature (excludes mobile hotspots) + Static/Named BLE beacons
 *      (excludes rotating Apple/Google/Samsung/MS phone RPAs).
 *    - Uses TRUE Android ScanResult.timestamp (elapsedRealtime) so stale Wi-Fi cache NEVER fools the engine!
 *    - Explicit BLE ScanFilter per saved static MAC so Android keeps scanning with SCREEN OFF in pocket!
 *    - Smart Wi-Fi scan budget (saves Android's 4-scans/2-min tokens for actual approach burst!).
 *    - Adaptive fusion: BLE boosts unlock to 1-2s when present, NEVER drags down Wi-Fi when absent!
 *    - Optional Apartment Profile + Home Wi-Fi Guard: mathematically blocks false opens while at home!
 *
 * 2) PROX_MODE_WIFI_SIMPLE:
 *    - Ultra-simple rule: arms after leaving entrance radios for 15s, unlocks immediately when >=2 strong
 *      entrance Wi-Fi APs or >=1 static entrance BLE beacon reappear (while not on Home Wi-Fi).
 *
 * 3) PROX_MODE_GPS_GYRO:
 *    - Quick wrist double-twist gesture (works WITHOUT GPS; optionally gated by RF entrance zone if calibrated).
 *
 * 4) PROX_MODE_IMU_ANCHOR / PROX_MODE_HYBRID:
 *    - Legacy 2D PCA orientation-independent IMU radar.
 */
public final class ProximityGyroController implements LocationListener, SensorEventListener {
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
        // RF Fingerprint telemetry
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
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private boolean running = false;
    private boolean locActive = false;
    private boolean imuActive = false;
    private boolean gyroGestureActive = false;
    private boolean usingHwStepDetector = false;
    private boolean hasLinearAccel = false;

    // BLE & Wi-Fi RF state
    private boolean bleScanning = false;
    private boolean bleFilteredMode = false;
    private boolean bleLowLatency = false;
    private BluetoothLeScanner bleScanner;
    private boolean wifiReceiverReg = false;
    private long lastWifiScanReqElapsedMs = 0L;
    private long lastFreshWifiElapsedMs = 0L;

    // Calibration state (1 = entrance, 2 = home apartment)
    private int calibTarget = 0; // 0 = none, 1 = entrance, 2 = apartment

    // Saved entrance fingerprint: MAC/BSSID -> mean RSSI (dBm)
    private final Map<String, Float> anchorBle = new HashMap<>();
    private final Map<String, Float> anchorWifi = new HashMap<>();
    // Optional saved apartment fingerprint + connected Home Wi-Fi guard
    private final Map<String, Float> homeWifi = new HashMap<>();
    private String homeConnectedBssid = "";
    private String homeConnectedSsid = "";

    // Calibration accumulators during 4s burst
    private final Map<String, List<Integer>> calibBle = new HashMap<>();
    private final Map<String, List<Integer>> calibWifi = new HashMap<>();
    // Live smoothed RSSI readings (timestamps in SystemClock.elapsedRealtime()!)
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

    // 2D PCA + push-off walking direction estimator (for legacy IMU mode)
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

    // Barometer & Magnetometer
    private boolean hasBarometer = false;
    private float currentPressure = 0f;
    private float anchorPressure = 0f;
    private float currentMagNorm = 0f;

    // Software step detector fallback
    private float accelGravity = 9.81f;
    private boolean stepArmedHigh = true;
    private long lastStepMs = 0L;

    // Return / Approach trigger state
    private boolean armedForReturn = false;
    private boolean inZone = false;
    private float gpsDistance = -1f;
    private float gpsAccuracy = 999f;
    private long lastTriggerMs = 0L;
    private long lastEmitMs = 0L;

    // Wrist-twist gesture state (Mode 2)
    private long firstPeakMs = 0L;
    private long lastPeakMs = 0L;

    private final float[] rotMat = new float[9];
    private final float[] orient = new float[3];

    private final Runnable rfEvalTicker = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            int mode = Prefs.getProxMode(ctx);
            if (isRfBasedMode(mode) || mode == Prefs.PROX_MODE_GPS_GYRO) {
                evaluateRfTick();
                mainHandler.postDelayed(this, 1500L);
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

            String upperMac = mac.toUpperCase(Locale.ROOT);
            if (calibTarget == 1) {
                if (!isStableBleBeacon(result)) return;
            }
            onBleSeen(upperMac, rssi);
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            if (results == null) return;
            for (ScanResult r : results) onScanResult(0, r);
        }
    };

    private final BroadcastReceiver wifiReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            ingestWifiScanResults(calibTarget != 0);
            if (running && calibTarget == 0) {
                int mode = Prefs.getProxMode(ctx);
                if (isRfBasedMode(mode)) {
                    evaluateRfTick();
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
    }

    public boolean isCalibrating() {
        return calibTarget != 0;
    }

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
        // 0 = Строгий (78%), 1 = Оптим. (66%), 2 = Чувств. (54%)
        int sens = Prefs.getProxGyroSensitivity(ctx);
        if (sens == 0) return 78;
        if (sens == 2) return 54;
        return 66;
    }

    public synchronized void startOrRefresh() {
        if (calibTarget != 0) {
            // NEVER abort an in-progress calibration!
            return;
        }
        stop();
        if (!Prefs.isProxEnabled(ctx) || !Prefs.isConfigured(ctx)) {
            emitStatus("Выключено", true);
            return;
        }
        int mode = Prefs.getProxMode(ctx);
        running = true;
        anchorPressure = Prefs.getAnchorPressure(ctx);
        firstPeakMs = 0L;
        lastPeakMs = 0L;
        highMatchStreak = 0;
        lowMatchSinceElapsedMs = 0L;
        forceTestArm = false;
        loadSavedRfFingerprint();

        if (isRfBasedMode(mode)) {
            registerWifiReceiver();
            if (!anchorWifi.isEmpty() || !anchorBle.isEmpty()) {
                anchored = true;
                startBleScan(false, true);
                ingestWifiScanResults(false);
                triggerWifiScan(true);
                mainHandler.post(rfEvalTicker);
                emitStatus(buildRfStatusLine(), true);
            } else {
                anchored = false;
                emitStatus("Встаньте у подъезда и нажмите «Запомнить подъезд»", true);
            }
            return;
        }

        if (mode == Prefs.PROX_MODE_GPS_GYRO) {
            // Double wrist-twist gesture: works WITHOUT GPS! If RF anchor exists, arms near entrance; otherwise always ready!
            registerWifiReceiver();
            if (!anchorWifi.isEmpty() || !anchorBle.isEmpty()) {
                anchored = true;
                startBleScan(false, true);
                mainHandler.post(rfEvalTicker);
                emitStatus("Жест готов • Жду приближения к подъезду (Wi-Fi/BLE)", true);
            } else {
                inZone = true;
                armGyroGesture(true);
                emitStatus("Жест активен • Быстро поверните телефон 2 раза для открытия", true);
            }
            return;
        }

        if (mode == Prefs.PROX_MODE_IMU_ANCHOR) {
            startImuSensors();
            emitStatus(anchored ? buildImuStatusLine() : "Встаньте у двери и нажмите «Запомнить подъезд»", true);
            return;
        }

        // Legacy PROX_MODE_HYBRID
        startImuSensors();
        if (hasLocationPermission(ctx) && Prefs.hasHomeLocation(ctx)) {
            startLocationUpdates();
        }
        emitStatus(anchored ? buildImuStatusLine() : "Запомните подъезд у двери", true);
    }

    /**
     * Step 1: Captures the physical entrance RF signature (4s Wi-Fi BSSID + Static BLE scan).
     * Works 100% WITHOUT GPS/GLONASS!
     */
    public synchronized void anchorHere() {
        posX = 0f;
        posY = 0f;
        posZ = 0f;
        totalSteps = 0;
        anchored = true;
        armedForReturn = false;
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

        loadSavedRfFingerprint(); // Keep existing apartment profile intact!
        if (!running) running = true;

        synchronized (calibBle) { calibBle.clear(); }
        synchronized (calibWifi) { calibWifi.clear(); }
        calibTarget = 1;

        registerWifiReceiver();
        triggerWifiScan(true);
        ingestWifiScanResults(true);
        // Unfiltered low-latency scan during 4s calibration (screen is ON!)
        startBleScan(true, false);

        vibrateShortTick();
        emitStatus("📡 Сканирую Wi-Fi и BLE подъезда (4 сек)... стойте у двери", true);

        mainHandler.removeCallbacks(rfEvalTicker);
        mainHandler.removeCallbacks(calibMidSampleRunnable);
        mainHandler.removeCallbacks(calibFinishRunnable);
        mainHandler.postDelayed(calibMidSampleRunnable, 2000L);
        mainHandler.postDelayed(calibFinishRunnable, 4000L);
    }

    /**
     * Step 2 (Optional): Captures apartment Wi-Fi signature + connected Home Wi-Fi so door NEVER opens at home!
     */
    public synchronized void anchorHomeApartment() {
        loadSavedRfFingerprint();
        if (!running) running = true;

        synchronized (calibWifi) { calibWifi.clear(); }
        calibTarget = 2;

        // Immediately record connected Wi-Fi BSSID/SSID as Home Wi-Fi Guard!
        String[] conn = getConnectedWifiIdentity();
        if (conn[0] != null && !conn[0].isEmpty()) homeConnectedBssid = conn[0];
        if (conn[1] != null && !conn[1].isEmpty()) homeConnectedSsid = conn[1];

        registerWifiReceiver();
        triggerWifiScan(true);
        ingestWifiScanResults(true);

        vibrateShortTick();
        emitStatus("🏠 Запоминаю Wi-Fi квартиры (3.5 сек) для защиты от ложных...", true);

        mainHandler.removeCallbacks(rfEvalTicker);
        mainHandler.removeCallbacks(calibMidSampleRunnable);
        mainHandler.removeCallbacks(calibFinishRunnable);
        mainHandler.postDelayed(calibMidSampleRunnable, 1800L);
        mainHandler.postDelayed(calibFinishRunnable, 3500L);
    }

    /**
     * Instant test mode: arms the trigger right now so user can test at the entrance without walking 100m away!
     */
    public synchronized void forceArmForTest() {
        if (calibTarget != 0) return;
        loadSavedRfFingerprint();
        if (anchorWifi.isEmpty() && anchorBle.isEmpty()) {
            emitStatus("⚠ Сначала нажмите «Запомнить подъезд» прямо у двери!", true);
            return;
        }
        if (!running) {
            running = true;
            registerWifiReceiver();
        }
        anchored = true;
        armedForReturn = true;
        forceTestArm = true;
        highMatchStreak = 0;
        lowMatchSinceElapsedMs = 0L;
        lastTriggerMs = 0L;

        startBleScan(true, true);
        triggerWifiScan(true);
        vibrateShortTick();
        emitStatus("⚡ ВЗВЕДЁН ДЛЯ ТЕСТА — отойдите на 3-5 м или подойдите к двери!", true);

        mainHandler.removeCallbacks(rfEvalTicker);
        mainHandler.postDelayed(rfEvalTicker, 1500L);
    }

    private synchronized void finishCalibration() {
        int target = calibTarget;
        if (target == 0) return;
        ingestWifiScanResults(true);
        calibTarget = 0;

        if (target == 1) {
            // Save ENTRANCE fingerprint
            Map<String, Float> newBle = new HashMap<>();
            synchronized (calibBle) {
                List<Map.Entry<String, Float>> ranked = new ArrayList<>();
                for (Map.Entry<String, List<Integer>> e : calibBle.entrySet()) {
                    List<Integer> vals = e.getValue();
                    if (vals.isEmpty()) continue;
                    float sum = 0f;
                    for (int v : vals) sum += v;
                    float avg = sum / vals.size();
                    if (avg >= -90f) {
                        ranked.add(new java.util.AbstractMap.SimpleEntry<>(e.getKey(), avg));
                    }
                }
                Collections.sort(ranked, (a, b) -> Float.compare(b.getValue(), a.getValue()));
                for (int i = 0; i < Math.min(12, ranked.size()); i++) {
                    newBle.put(ranked.get(i).getKey(), ranked.get(i).getValue());
                }
            }

            Map<String, Float> newWifi = new HashMap<>();
            synchronized (calibWifi) {
                List<Map.Entry<String, Float>> ranked = new ArrayList<>();
                for (Map.Entry<String, List<Integer>> e : calibWifi.entrySet()) {
                    List<Integer> vals = e.getValue();
                    if (vals.isEmpty()) continue;
                    float sum = 0f;
                    for (int v : vals) sum += v;
                    float avg = sum / vals.size();
                    if (avg >= -90f) {
                        ranked.add(new java.util.AbstractMap.SimpleEntry<>(e.getKey(), avg));
                    }
                }
                Collections.sort(ranked, (a, b) -> Float.compare(b.getValue(), a.getValue()));
                for (int i = 0; i < Math.min(22, ranked.size()); i++) {
                    newWifi.put(ranked.get(i).getKey(), ranked.get(i).getValue());
                }
            }

            anchorBle.clear();
            anchorBle.putAll(newBle);
            anchorWifi.clear();
            anchorWifi.putAll(newWifi);
            persistRfFingerprint();

            vibrateConfirm();
            int wN = anchorWifi.size();
            int bN = anchorBle.size();
            if (wN == 0 && bN == 0) {
                anchored = false;
                String diag = buildNoSignalsDiagnostic();
                emitStatus("⚠ " + diag, true);
            } else {
                anchored = true;
                rfMatchPct = 100;
                wifiMatched = wN;
                bleMatched = bN;
                emitStatus(
                    "✓ Подъезд запомнен! Wi-Fi: " + wN + " • BLE: " + bN
                        + " — отойдите от дома для авто-взвода",
                    true
                );
            }
        } else if (target == 2) {
            // Save APARTMENT fingerprint + connected Home Wi-Fi
            Map<String, Float> newHome = new HashMap<>();
            synchronized (calibWifi) {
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

        // Switch BLE to screen-off filtered mode & restart evaluation ticker
        int mode = Prefs.getProxMode(ctx);
        if (running && (isRfBasedMode(mode) || mode == Prefs.PROX_MODE_GPS_GYRO)) {
            startBleScan(false, true);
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
            JSONObject wifiObj = new JSONObject();
            for (Map.Entry<String, Float> e : anchorWifi.entrySet()) {
                wifiObj.put(e.getKey(), Math.round(e.getValue() * 10f) / 10.0);
            }
            JSONObject homeObj = new JSONObject();
            for (Map.Entry<String, Float> e : homeWifi.entrySet()) {
                homeObj.put(e.getKey(), Math.round(e.getValue() * 10f) / 10.0);
            }
            root.put("ble", bleObj);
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
        stopBleScan();
        unregisterWifiReceiver();
        stopLocationUpdates();
        stopImuSensors();
        armGyroGesture(false);
    }

    // ------------------------------------------------------------------ RADIO FILTERING HELPERS
    /** Permanent Wi-Fi router BSSID check: excludes mobile hotspots (locally administered MAC bit 0x02). */
    private static boolean isPermanentWifiBssid(String mac) {
        if (mac == null || mac.length() < 2) return false;
        if ("02:00:00:00:00:00".equals(mac) || "00:00:00:00:00:00".equals(mac)) return false;
        try {
            int b0 = Integer.parseInt(mac.substring(0, 2), 16);
            return (b0 & 0x02) == 0;
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * Filters out rotating random-MAC phones/earbuds (Apple/Google/Samsung/Microsoft unnamed adverts)
     * while keeping real intercom panels, fixed beacons, smart meters, and named devices!
     */
    private static boolean isStableBleBeacon(ScanResult sr) {
        if (sr == null) return false;
        ScanRecord rec = sr.getScanRecord();
        String name = (rec != null) ? rec.getDeviceName() : null;
        if (name != null && !name.trim().isEmpty()) {
            return true;
        }
        if (rec != null) {
            // Skip unnamed rotating phone adverts: Apple (0x004C), Google (0x00E0), Microsoft (0x0006), Samsung (0x0075)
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
    private void onBleSeen(String mac, int rssi) {
        long nowEl = SystemClock.elapsedRealtime();
        if (calibTarget == 1) {
            synchronized (calibBle) {
                List<Integer> list = calibBle.get(mac);
                if (list == null) {
                    list = new ArrayList<>();
                    calibBle.put(mac, list);
                }
                if (list.size() < 30) list.add(rssi);
            }
        }
        synchronized (liveBle) {
            RssiSample s = liveBle.get(mac);
            if (s == null) {
                liveBle.put(mac, new RssiSample(rssi, nowEl));
            } else {
                s.emaRssi = s.emaRssi * 0.55f + rssi * 0.45f;
                s.lastSeenElapsedMs = nowEl;
                s.count++;
            }
        }
    }

    /**
     * Starts BLE scanning.
     * CRITICAL ANDROID FIX: when screen-off / background monitoring (useFilters == true),
     * we pass explicit ScanFilter per saved static MAC so Android 8.1-15 keeps delivering results with screen OFF!
     */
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
                    try {
                        filters.add(new ScanFilter.Builder().setDeviceAddress(mac).build());
                    } catch (Exception ignored) {}
                }
                if (filters.isEmpty()) return;
            }

            ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(lowLatency ? ScanSettings.SCAN_MODE_LOW_LATENCY : ScanSettings.SCAN_MODE_BALANCED)
                .setReportDelay(0L)
                .build();

            bleScanner.startScan(filters, settings, bleCallback);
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

    private void registerWifiReceiver() {
        if (wifiReceiverReg) return;
        try {
            IntentFilter f = new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
            // System broadcast on Android 13+: MUST use RECEIVER_EXPORTED!
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(wifiReceiver, f, Context.RECEIVER_EXPORTED);
            else ctx.registerReceiver(wifiReceiver, f);
            wifiReceiverReg = true;
        } catch (Exception ignored) {}
    }

    private void unregisterWifiReceiver() {
        if (!wifiReceiverReg) return;
        try { ctx.unregisterReceiver(wifiReceiver); } catch (Exception ignored) {}
        wifiReceiverReg = false;
    }

    @SuppressWarnings("deprecation")
    private void triggerWifiScan(boolean force) {
        if (wifiMgr == null || !hasFineLocationPermission(ctx)) return;
        long nowEl = SystemClock.elapsedRealtime();
        long minInterval;
        if (force) {
            minInterval = 3_000L;
        } else if (onHomeWifiNow) {
            // Sitting at home on Home Wi-Fi: don't burn Android's 4/2min scan quota!
            minInterval = 60_000L;
        } else if (armedForReturn && (wifiMatched >= 1 || bleMatched >= 1 || forceTestArm)) {
            // APPROACHING ENTRANCE! Use reserved scan quota in fast burst!
            minInterval = 7_000L;
        } else if (armedForReturn) {
            // Away & armed: conserve tokens (OS auto-connect scan also runs every ~12-15s)
            minInterval = 32_000L;
        } else {
            // Recently at entrance, waiting to arm after leaving
            minInterval = 18_000L;
        }
        if ((nowEl - lastWifiScanReqElapsedMs) < minInterval) return;
        lastWifiScanReqElapsedMs = nowEl;
        try {
            wifiMgr.startScan();
        } catch (Exception ignored) {}
    }

    /**
     * Reads OS Wi-Fi scan cache using TRUE ScanResult.timestamp (elapsedRealtime)
     * so stale cached networks from 5 minutes ago NEVER masquerade as fresh signals!
     */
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

                // True scan time in elapsedRealtime ms (sr.timestamp is microseconds since boot)
                long scanEl = (sr.timestamp > 0L) ? (sr.timestamp / 1000L) : nowEl;
                if (scanEl > nowEl + 5_000L) scanEl = nowEl;
                if (scanEl > newestSeenEl) newestSeenEl = scanEl;

                // Ignore very stale cache entries (> 75s old) during live tracking!
                long ageMs = Math.max(0L, nowEl - scanEl);
                if (!forCalibration && ageMs > 75_000L) continue;

                if (forCalibration && isPermanentWifiBssid(bssid)) {
                    synchronized (calibWifi) {
                        List<Integer> vals = calibWifi.get(bssid);
                        if (vals == null) {
                            vals = new ArrayList<>();
                            calibWifi.put(bssid, vals);
                        }
                        if (vals.size() < 8) vals.add(rssi);
                    }
                }

                synchronized (liveWifi) {
                    RssiSample s = liveWifi.get(bssid);
                    if (s == null) {
                        liveWifi.put(bssid, new RssiSample(rssi, scanEl));
                    } else if (scanEl > s.lastSeenElapsedMs) {
                        // Only update EMA when we got a NEWER actual scan!
                        s.emaRssi = s.emaRssi * 0.45f + rssi * 0.55f;
                        s.lastSeenElapsedMs = scanEl;
                        s.count++;
                    }
                }
            }

            if (newestSeenEl > 0L) {
                lastFreshWifiElapsedMs = Math.max(lastFreshWifiElapsedMs, newestSeenEl);
                wifiAgeSec = (int) Math.max(0L, (nowEl - newestSeenEl) / 1000L);
            }
        } catch (SecurityException ignored) {}
    }

    /**
     * Evaluates Wi-Fi + Static BLE entrance match every 1.5s.
     * ZERO GPS dependency, ZERO weather-drifting barometer blocker, ZERO standing-still step blocker!
     */
    private void evaluateRfTick() {
        if (!running || calibTarget != 0) return;
        if (anchorWifi.isEmpty() && anchorBle.isEmpty()) return;

        long nowEl = SystemClock.elapsedRealtime();
        long nowWall = System.currentTimeMillis();

        onHomeWifiNow = isConnectedToHomeWifi();

        // Keep BLE filtered scan alive (if we have static BLE beacons) & read fresh Wi-Fi cache
        boolean approachFast = armedForReturn && (wifiMatched >= 1 || bleMatched >= 1 || forceTestArm);
        startBleScan(approachFast, true);
        ingestWifiScanResults(false);
        triggerWifiScan(false);

        if (lastFreshWifiElapsedMs > 0L) {
            wifiAgeSec = (int) Math.max(0L, (nowEl - lastFreshWifiElapsedMs) / 1000L);
        }

        // 1. Weighted Asymmetric Gaussian Wi-Fi similarity (backbone!)
        double wifiNum = 0.0, wifiDen = 0.0;
        int wMatch = 0;
        int strongWifiClose = 0;
        synchronized (liveWifi) {
            for (Map.Entry<String, Float> ref : anchorWifi.entrySet()) {
                float refRssi = ref.getValue();
                double w = clamp((refRssi + 96.0) / 42.0, 0.20, 1.0);
                wifiDen += w;
                RssiSample cur = liveWifi.get(ref.getKey());
                if (cur != null && (nowEl - cur.lastSeenElapsedMs) <= 65_000L) {
                    wMatch++;
                    float diff = cur.emaRssi - refRssi;
                    double sim;
                    if (diff >= -5.0f) {
                        sim = 1.0;
                        if (refRssi >= -80f) strongWifiClose++;
                    } else {
                        double d = diff + 5.0;
                        sim = Math.exp(-(d * d) / (2.0 * 11.5 * 11.5));
                    }
                    wifiNum += w * sim;
                }
            }
        }
        double wifiScore = (wifiDen > 0.0) ? (wifiNum / wifiDen) : 0.0;

        // 2. Weighted Asymmetric Gaussian Static BLE similarity (fast 1s booster!)
        double bleNum = 0.0, bleDen = 0.0;
        int bMatch = 0;
        int strongBleClose = 0;
        synchronized (liveBle) {
            for (Map.Entry<String, Float> ref : anchorBle.entrySet()) {
                float refRssi = ref.getValue();
                double w = clamp((refRssi + 96.0) / 42.0, 0.25, 1.0);
                bleDen += w;
                RssiSample cur = liveBle.get(ref.getKey());
                if (cur != null && (nowEl - cur.lastSeenElapsedMs) <= 10_000L) {
                    bMatch++;
                    float diff = cur.emaRssi - refRssi;
                    double sim;
                    if (diff >= -6.0f) {
                        sim = 1.0;
                        if (refRssi >= -82f) strongBleClose++;
                    } else {
                        double d = diff + 6.0;
                        sim = Math.exp(-(d * d) / (2.0 * 12.0 * 12.0));
                    }
                    bleNum += w * sim;
                }
            }
        }
        double bleScore = (bleDen > 0.0) ? (bleNum / bleDen) : 0.0;

        // 3. Optional Apartment Contrast Score (prevents false trigger inside your apartment!)
        double homeScore = 0.0;
        if (!homeWifi.isEmpty()) {
            double hNum = 0.0, hDen = 0.0;
            synchronized (liveWifi) {
                for (Map.Entry<String, Float> ref : homeWifi.entrySet()) {
                    float refRssi = ref.getValue();
                    double w = clamp((refRssi + 96.0) / 42.0, 0.20, 1.0);
                    hDen += w;
                    RssiSample cur = liveWifi.get(ref.getKey());
                    if (cur != null && (nowEl - cur.lastSeenElapsedMs) <= 65_000L) {
                        float diff = cur.emaRssi - refRssi;
                        double sim = (diff >= -5.0f) ? 1.0
                            : Math.exp(-((diff + 5.0) * (diff + 5.0)) / (2.0 * 10.5 * 10.5));
                        hNum += w * sim;
                    }
                }
            }
            homeScore = (hDen > 0.0) ? (hNum / hDen) : 0.0;
        }
        homeMatchPct = Math.max(0, Math.min(100, (int) Math.round(homeScore * 100.0)));

        // 4. Adaptive Fusion: BLE is a TURBO BOOSTER, NEVER drags down Wi-Fi!
        double fused;
        if (!anchorWifi.isEmpty() && !anchorBle.isEmpty()) {
            if (bMatch > 0) {
                fused = Math.max(wifiScore, 0.55 * bleScore + 0.45 * wifiScore);
                if (strongBleClose >= 1 && bleScore >= 0.85) {
                    fused = Math.max(fused, bleScore);
                }
            } else {
                // No BLE currently heard: rely 100% on permanent Wi-Fi BSSIDs!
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

        // Gesture mode gated by RF entrance proximity
        if (mode == Prefs.PROX_MODE_GPS_GYRO) {
            boolean near = (rfMatchPct >= 30 || wMatch >= 2 || bMatch >= 1) && !onHomeWifiNow;
            inZone = near;
            armGyroGesture(near);
            emitStatus(near
                ? ("У подъезда (RF " + rfMatchPct + "%) • Поверните телефон 2 раза")
                : ("Жест ждёт подхода (RF " + rfMatchPct + "% • Wi-Fi " + wMatch + "/" + anchorWifi.size() + ")"),
                true);
            return;
        }

        // Apartment guard: never unlock if connected to Home Wi-Fi OR clearly inside apartment!
        boolean blockedByHome = onHomeWifiNow
            || (!homeWifi.isEmpty() && homeMatchPct >= 62 && homeMatchPct >= rfMatchPct - 6);

        if (onHomeWifiNow) {
            // While connected to Home Wi-Fi, disarm so walking around apartment never fires
            if (!forceTestArm) {
                armedForReturn = false;
                lowMatchSinceElapsedMs = 0L;
            }
            highMatchStreak = 0;
            inZone = false;
            emitStatus(buildRfStatusLine(), true);
            return;
        }

        // 5. Arming state machine: arms after leaving (RF <= 20% for 15s) — NO GPS required!
        if (!forceTestArm) {
            if (rfMatchPct <= 20) {
                if (lowMatchSinceElapsedMs == 0L) lowMatchSinceElapsedMs = nowEl;
                if (!armedForReturn && (nowEl - lowMatchSinceElapsedMs) >= 15_000L) {
                    armedForReturn = true;
                }
            } else {
                lowMatchSinceElapsedMs = 0L;
            }
        }

        // 6. Trigger condition per mode
        boolean matchedNow;
        if (mode == Prefs.PROX_MODE_WIFI_SIMPLE) {
            // Simple Mode: >= 2 close entrance Wi-Fi APs OR >= 1 close static BLE beacon (or RF >= thresh - 10)
            matchedNow = !blockedByHome && (
                strongWifiClose >= 2
                || strongBleClose >= 1
                || rfMatchPct >= Math.max(45, thresh - 10)
            );
        } else {
            // RF Fingerprint Mode: RF >= threshold and not inside apartment!
            matchedNow = !blockedByHome && rfMatchPct >= thresh;
        }

        if (matchedNow) {
            highMatchStreak++;
            inZone = true;
        } else {
            highMatchStreak = 0;
            inZone = false;
        }

        // Fast 1-tick trigger if very strong match (or BLE instant hit), otherwise 2 consecutive ticks (~3s)
        int neededStreak = (strongBleClose >= 1 || rfMatchPct >= Math.min(95, thresh + 12)) ? 1 : 2;
        if (armedForReturn
            && highMatchStreak >= neededStreak
            && (nowWall - lastTriggerMs >= 40_000L)) {
            armedForReturn = false;
            forceTestArm = false;
            highMatchStreak = 0;
            String reason = "Подход к подъезду (RF " + rfMatchPct + "% • Wi-Fi "
                + wifiMatched + "/" + anchorWifi.size()
                + (anchorBle.isEmpty() ? "" : (" • BLE " + bleMatched + "/" + anchorBle.size())) + ")";
            triggerDoorOpen(reason);
        } else {
            emitStatus(buildRfStatusLine(), true);
        }
    }

    private String buildRfStatusLine() {
        if (calibTarget == 1) return "📡 Сканирую Wi-Fi + BLE подъезда (4с)...";
        if (calibTarget == 2) return "🏠 Сканирую Wi-Fi квартиры (3.5с)...";
        int thresh = getRfThresholdPct();
        if (onHomeWifiNow) {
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
            return base + " • ВЗВЕДЁН";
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
        if (rot != null) {
            sensorMgr.registerListener(this, rot, SensorManager.SENSOR_DELAY_GAME);
        }

        Sensor linAcc = sensorMgr.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION);
        hasLinearAccel = (linAcc != null);
        if (linAcc != null) {
            sensorMgr.registerListener(this, linAcc, SensorManager.SENSOR_DELAY_GAME);
        }

        Sensor hwStep = hasActivityPermission(ctx) ? sensorMgr.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) : null;
        if (hwStep != null) {
            usingHwStepDetector = true;
            sensorMgr.registerListener(this, hwStep, SensorManager.SENSOR_DELAY_FASTEST);
        } else {
            usingHwStepDetector = false;
        }
        if (!usingHwStepDetector || !hasLinearAccel) {
            Sensor acc = sensorMgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            if (acc != null) {
                sensorMgr.registerListener(this, acc, SensorManager.SENSOR_DELAY_GAME);
            }
        }

        Sensor baro = sensorMgr.getDefaultSensor(Sensor.TYPE_PRESSURE);
        hasBarometer = (baro != null);
        if (baro != null) {
            sensorMgr.registerListener(this, baro, SensorManager.SENSOR_DELAY_NORMAL);
        }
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
                if (anchorPressure > 100f) {
                    posZ = SensorManager.getAltitude(anchorPressure, currentPressure);
                }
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
            if (vx * stepPushEast + vy * stepPushNorth < 0f) {
                vx = -vx;
                vy = -vy;
            }
        } else if (hasWalkVec && (vx * walkVecX + vy * walkVecY < 0f)) {
            vx = -vx;
            vy = -vy;
        }

        outUnitXY[0] = vx;
        outUnitXY[1] = vy;
        return true;
    }

    private void onStepDetected() {
        long nowMs = System.currentTimeMillis();
        if (lastStepTimeMs > 0L && (nowMs - lastStepTimeMs) > 2500L) {
            reverseStepStreak = 0;
        }
        lastStepTimeMs = nowMs;
        totalSteps++;

        int mode = Prefs.getProxMode(ctx);
        if (isRfBasedMode(mode) || mode == Prefs.PROX_MODE_GPS_GYRO) return;

        float[] pcaDir = new float[2];
        if (extractPcaWalkingDirection(pcaDir)) {
            float ux = pcaDir[0], uy = pcaDir[1];
            if (!hasWalkVec) {
                walkVecX = ux;
                walkVecY = uy;
                hasWalkVec = true;
                reverseStepStreak = 0;
            } else {
                float dot = walkVecX * ux + walkVecY * uy;
                if (dot < -0.25f) {
                    reverseStepStreak++;
                    if (reverseStepStreak >= 2) {
                        walkVecX = ux;
                        walkVecY = uy;
                        reverseStepStreak = 0;
                    }
                } else {
                    reverseStepStreak = 0;
                    float nx = 0.55f * walkVecX + 0.45f * ux;
                    float ny = 0.55f * walkVecY + 0.45f * uy;
                    float nLen = (float) Math.hypot(nx, ny);
                    if (nLen > 0.01f) {
                        walkVecX = nx / nLen;
                        walkVecY = ny / nLen;
                    }
                }
            }
        }
        stepPushEast *= 0.25f;
        stepPushNorth *= 0.25f;

        if (!anchored) return;

        float stepLen = Prefs.getProxStepMeters(ctx);
        float dirX, dirY;
        if (hasWalkVec) {
            dirX = walkVecX;
            dirY = walkVecY;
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
        if (dist >= awayDist) armedForReturn = true;

        inZone = (dist <= triggerRad);
        long now = System.currentTimeMillis();
        if (inZone && armedForReturn && (now - lastTriggerMs >= 30_000L)) {
            armedForReturn = false;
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

        if (omega >= thresh) {
            if (firstPeakMs == 0L || (now - firstPeakMs) > maxWindow) {
                firstPeakMs = now;
                lastPeakMs = now;
            } else if ((now - lastPeakMs) >= minGap) {
                firstPeakMs = 0L;
                lastPeakMs = 0L;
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
        new Thread(() -> {
            boolean ok = DomruApi.openDoor(ctx);
            emitStatus(ok ? ("✓ " + reason) : "✕ Ошибка открытия двери", true);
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
            emitStatus(anchored ? buildRfStatusLine() : "Нажмите «Запомнить подъезд» у двери", false);
        } else {
            emitStatus(anchored ? buildImuStatusLine() : "Нажмите «Запомнить подъезд» у двери", false);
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
        callback.onTelemetry(t);
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
    @Override public void onProviderEnabled(String provider) {}
    @Override public void onProviderDisabled(String provider) {}
}
