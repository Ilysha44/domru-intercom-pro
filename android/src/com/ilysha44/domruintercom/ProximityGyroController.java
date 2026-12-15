package com.ilysha44.domruintercom;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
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
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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
 * Multi-Sensor Auto-Unlock Engine for Dom.ru Smart Intercom:
 *
 * 1) PROX_MODE_RF_FUSION (Recommended, Nuki/August-grade accuracy 2-4m, ZERO drift, phone-in-pocket!):
 *    - 3-second entrance calibration captures BLE beacons + Wi-Fi BSSID/RSSI map + GPS + Barometer.
 *    - Weighted Asymmetric Gaussian RF Similarity (0..100%) across BLE (1s real-time) + Wi-Fi APs.
 *    - State machine: AT_DOOR -> AWAY (armed when RF <= 22% for 10s or GPS >= 70m) -> APPROACHING -> UNLOCK.
 *    - Anti-false-open guards: 2 consecutive ticks above threshold + recent step detected + barometer floor check + 35s cooldown.
 *    - Battery saver: pauses BLE scanning automatically when GPS confirms > 140m away from home.
 *
 * 2) PROX_MODE_IMU_ANCHOR / PROX_MODE_HYBRID:
 *    - Orientation-independent 2D PCA (Principal Component Analysis) on world-projected horizontal acceleration
 *      disambiguated by push-off impulse (aUp > 0.35) + Barometer floor altitude Z.
 *
 * 3) PROX_MODE_GPS_GYRO:
 *    - GPS geofence + wrist double-twist gesture.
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
        public int rfThresholdPct = 72;
        public int bleMatched = 0;
        public int bleTotal = 0;
        public int wifiMatched = 0;
        public int wifiTotal = 0;
    }

    public interface Callback {
        void onTelemetry(Telemetry t);
        void onAutoDoorTriggered(String reason);
    }

    private static final class RssiSample {
        float emaRssi;
        long lastSeenMs;
        int count;
        RssiSample(float rssi, long now) {
            this.emaRssi = rssi;
            this.lastSeenMs = now;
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

    // BLE & Wi-Fi RF Fusion state
    private boolean bleScanning = false;
    private boolean bleLowLatency = false;
    private BluetoothLeScanner bleScanner;
    private boolean wifiReceiverReg = false;
    private long lastWifiScanReqMs = 0L;
    private boolean calibrating = false;
    private long calibEndMs = 0L;

    // Saved anchor RF fingerprint: MAC/BSSID -> reference mean RSSI (dBm)
    private final Map<String, Float> anchorBle = new HashMap<>();
    private final Map<String, Float> anchorWifi = new HashMap<>();
    // Calibration accumulators during 3s burst
    private final Map<String, List<Integer>> calibBle = new HashMap<>();
    private final Map<String, List<Integer>> calibWifi = new HashMap<>();
    // Live smoothed RSSI readings
    private final Map<String, RssiSample> liveBle = new HashMap<>();
    private final Map<String, RssiSample> liveWifi = new HashMap<>();

    private int rfMatchPct = 0;
    private int bleMatched = 0;
    private int wifiMatched = 0;
    private int highMatchStreak = 0;
    private long lowMatchSinceMs = 0L;
    private long lastLowBeforeApproachMs = 0L;

    // Internal IMU position relative to saved phone anchor (0, 0, 0)
    private boolean anchored = false;
    private float posX = 0f;
    private float posY = 0f;
    private float posZ = 0f;
    private int totalSteps = 0;
    private float deviceHeadingRad = 0f;
    private float headingDeg = 0f;
    private boolean hasHeading = false;

    // 2D PCA + push-off orientation-independent walking direction estimator
    private static final int PCA_BUF_MAX = 48;
    private final float[] pcaEast = new float[PCA_BUF_MAX];
    private final float[] pcaNorth = new float[PCA_BUF_MAX];
    private int pcaCount = 0;
    private int pcaCursor = 0;
    private float stepPushEast = 0f;
    private float stepPushNorth = 0f;
    private float stepPushWeight = 0f;
    private float walkVecX = 0f;
    private float walkVecY = 1f;
    private boolean hasWalkVec = false;
    private int reverseStepStreak = 0;
    private long lastStepTimeMs = 0L;

    // Barometer & Magnetometer anchor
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
            if (mode == Prefs.PROX_MODE_RF_FUSION || calibrating) {
                evaluateRfTick();
                mainHandler.postDelayed(this, 1000L);
            }
        }
    };

    private final ScanCallback bleCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (result == null || result.getDevice() == null) return;
            String mac = result.getDevice().getAddress();
            if (mac == null || mac.isEmpty()) return;
            int rssi = result.getRssi();
            if (rssi < -100 || rssi > -10) return;
            onBleSeen(mac.toUpperCase(Locale.ROOT), rssi);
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
            ingestWifiScanResults();
        }
    };

    public ProximityGyroController(Context ctx, Callback cb) {
        this.ctx = ctx.getApplicationContext();
        this.callback = cb;
        this.locMgr = (LocationManager) this.ctx.getSystemService(Context.LOCATION_SERVICE);
        this.sensorMgr = (SensorManager) this.ctx.getSystemService(Context.SENSOR_SERVICE);
        this.wifiMgr = (WifiManager) this.ctx.getSystemService(Context.WIFI_SERVICE);
    }

    public static boolean hasLocationPermission(Context ctx) {
        return ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            || ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean hasFineLocationPermission(Context ctx) {
        return ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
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

    private int getRfThresholdPct() {
        // Reuse sensitivity spinner cleanly: 0=Строгий (82%), 1=Оптимальный (72%), 2=Чувствительный (62%)
        int sens = Prefs.getProxGyroSensitivity(ctx);
        if (sens == 0) return 82;
        if (sens == 2) return 62;
        return 72;
    }

    public synchronized void startOrRefresh() {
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
        lowMatchSinceMs = 0L;
        loadSavedRfFingerprint();

        if (mode == Prefs.PROX_MODE_RF_FUSION) {
            startImuSensors();
            if (hasLocationPermission(ctx)) {
                startLocationUpdates();
            }
            registerWifiReceiver();
            if (!anchorBle.isEmpty() || !anchorWifi.isEmpty()) {
                anchored = true;
                startBleScan(false);
                triggerWifiScanThrottled(true);
                mainHandler.post(rfEvalTicker);
                emitStatus(buildRfStatusLine(), true);
            } else {
                anchored = false;
                emitStatus("Встаньте у подъезда и нажмите «Запомнить подъезд»", true);
            }
            return;
        }

        if (mode == Prefs.PROX_MODE_IMU_ANCHOR) {
            startImuSensors();
            emitStatus(anchored ? buildImuStatusLine() : "Встаньте у двери и нажмите «Запомнить подъезд»", true);
            return;
        }

        if (mode == Prefs.PROX_MODE_HYBRID) {
            startImuSensors();
            if (hasLocationPermission(ctx) && Prefs.hasHomeLocation(ctx)) {
                startLocationUpdates();
            }
            emitStatus(anchored ? buildImuStatusLine() : "Запомните подъезд у двери", true);
            return;
        }

        // Mode 2: GPS + wrist-twist gesture
        if (!Prefs.hasHomeLocation(ctx)) {
            emitStatus("Задайте точку подъезда в настройках", true);
            return;
        }
        if (!hasLocationPermission(ctx)) {
            emitStatus("Нет разрешения GPS — выдайте в настройках", true);
            return;
        }
        startLocationUpdates();
        emitStatus("Поиск GPS-координат...", true);
    }

    /**
     * Captures the phone's current physical entrance spot:
     * - Resets IMU (0, 0, 0), saves barometer ground pressure & GPS coordinates
     * - Runs a 3-second high-precision BLE + Wi-Fi RF fingerprint calibration burst!
     */
    public synchronized void anchorHere() {
        posX = 0f;
        posY = 0f;
        posZ = 0f;
        totalSteps = 0;
        anchored = true;
        armedForReturn = false;
        inZone = true;
        highMatchStreak = 0;
        lowMatchSinceMs = 0L;
        pcaCount = 0;
        pcaCursor = 0;
        stepPushEast = 0f;
        stepPushNorth = 0f;
        stepPushWeight = 0f;
        hasWalkVec = false;
        reverseStepStreak = 0;

        if (currentPressure > 100f) {
            anchorPressure = currentPressure;
        }
        Prefs.updateActiveSensorAnchor(ctx, anchorPressure, currentMagNorm);

        if (hasLocationPermission(ctx) && locMgr != null) {
            Location best = getBestLastKnown(locMgr);
            if (best != null) {
                Prefs.updateActiveHomeLocation(ctx, best.getLatitude(), best.getLongitude());
                gpsDistance = 0f;
            }
        }

        if (Prefs.isProxEnabled(ctx)) {
            if (!running) running = true;
            if (!imuActive) startImuSensors();
        }

        // Start 3-second RF Fingerprint calibration burst (BLE + Wi-Fi)!
        synchronized (calibBle) { calibBle.clear(); }
        synchronized (calibWifi) { calibWifi.clear(); }
        calibrating = true;
        calibEndMs = System.currentTimeMillis() + 3200L;
        registerWifiReceiver();
        ingestWifiScanResults();
        triggerWifiScanThrottled(true);
        startBleScan(true);

        vibrateShortTick();
        emitStatus("📡 Сканирую BLE + Wi-Fi подъезда (3 сек)... стойте у двери", true);

        mainHandler.removeCallbacks(rfEvalTicker);
        mainHandler.postDelayed(this::finishRfCalibration, 3200L);
    }

    private synchronized void finishRfCalibration() {
        if (!calibrating) return;
        calibrating = false;
        ingestWifiScanResults();

        Map<String, Float> newBle = new HashMap<>();
        synchronized (calibBle) {
            List<Map.Entry<String, Float>> ranked = new ArrayList<>();
            for (Map.Entry<String, List<Integer>> e : calibBle.entrySet()) {
                List<Integer> vals = e.getValue();
                if (vals.isEmpty()) continue;
                float sum = 0f;
                for (int v : vals) sum += v;
                float avg = sum / vals.size();
                // Prefer stable beacons advertising >=2 times in 3s, or strong nearby beacons (>=-82 dBm)
                if (vals.size() >= 2 || avg >= -82f) {
                    ranked.add(new java.util.AbstractMap.SimpleEntry<>(e.getKey(), avg));
                }
            }
            Collections.sort(ranked, (a, b) -> Float.compare(b.getValue(), a.getValue()));
            for (int i = 0; i < Math.min(14, ranked.size()); i++) {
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
                if (avg >= -88f) {
                    ranked.add(new java.util.AbstractMap.SimpleEntry<>(e.getKey(), avg));
                }
            }
            Collections.sort(ranked, (a, b) -> Float.compare(b.getValue(), a.getValue()));
            for (int i = 0; i < Math.min(18, ranked.size()); i++) {
                newWifi.put(ranked.get(i).getKey(), ranked.get(i).getValue());
            }
        }

        anchorBle.clear();
        anchorBle.putAll(newBle);
        anchorWifi.clear();
        anchorWifi.putAll(newWifi);

        // Persist calibrated fingerprint JSON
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
            root.put("ble", bleObj);
            root.put("wifi", wifiObj);
            root.put("capturedAt", System.currentTimeMillis());
            Prefs.updateActiveRfFingerprint(ctx, root.toString());
        } catch (Exception ignored) {}

        // Switch BLE back to balanced mode & begin evaluation ticker
        if (running && Prefs.getProxMode(ctx) == Prefs.PROX_MODE_RF_FUSION) {
            startBleScan(false);
            mainHandler.removeCallbacks(rfEvalTicker);
            mainHandler.postDelayed(rfEvalTicker, 1000L);
        } else {
            stopBleScan();
        }

        vibrateConfirm();
        int bN = anchorBle.size();
        int wN = anchorWifi.size();
        if (bN == 0 && wN == 0) {
            emitStatus("⚠ Не найдены BLE/Wi-Fi — включите Bluetooth, Wi-Fi и выдайте права!", true);
        } else {
            rfMatchPct = 100;
            bleMatched = bN;
            wifiMatched = wN;
            emitStatus(
                "✓ Подъезд запомнен! BLE: " + bN + " • Wi-Fi: " + wN
                    + (hasBarometer ? " • Баро ✓" : "") + " — отойдите для взвода",
                true
            );
        }
    }

    private void loadSavedRfFingerprint() {
        anchorBle.clear();
        anchorWifi.clear();
        String raw = Prefs.getRfFingerprintJson(ctx);
        if (raw == null || raw.length() < 5) return;
        try {
            JSONObject root = new JSONObject(raw);
            JSONObject bleObj = root.optJSONObject("ble");
            if (bleObj != null) {
                Iterator<String> it = bleObj.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    anchorBle.put(k, (float) bleObj.optDouble(k, -80.0));
                }
            }
            JSONObject wifiObj = root.optJSONObject("wifi");
            if (wifiObj != null) {
                Iterator<String> it = wifiObj.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    anchorWifi.put(k, (float) wifiObj.optDouble(k, -75.0));
                }
            }
        } catch (Exception ignored) {}
    }

    public synchronized void stop() {
        running = false;
        calibrating = false;
        mainHandler.removeCallbacksAndMessages(null);
        stopBleScan();
        unregisterWifiReceiver();
        stopLocationUpdates();
        stopImuSensors();
        armGyroGesture(false);
    }

    // ------------------------------------------------------------------ BLE & WI-FI ENGINE
    private void onBleSeen(String mac, int rssi) {
        long now = System.currentTimeMillis();
        if (calibrating) {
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
                liveBle.put(mac, new RssiSample(rssi, now));
            } else {
                s.emaRssi = s.emaRssi * 0.55f + rssi * 0.45f;
                s.lastSeenMs = now;
                s.count++;
            }
        }
    }

    private void startBleScan(boolean lowLatency) {
        if (!hasBleScanPermission(ctx)) return;
        if (bleScanning && bleLowLatency == lowLatency) return;
        stopBleScan();
        try {
            BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = (bm != null) ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled()) return;
            bleScanner = adapter.getBluetoothLeScanner();
            if (bleScanner == null) return;
            ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(lowLatency ? ScanSettings.SCAN_MODE_LOW_LATENCY : ScanSettings.SCAN_MODE_BALANCED)
                .setReportDelay(0L)
                .build();
            bleScanner.startScan(null, settings, bleCallback);
            bleScanning = true;
            bleLowLatency = lowLatency;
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
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(wifiReceiver, f, Context.RECEIVER_NOT_EXPORTED);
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
    private void triggerWifiScanThrottled(boolean force) {
        if (wifiMgr == null || !hasFineLocationPermission(ctx)) return;
        long now = System.currentTimeMillis();
        if (!force && (now - lastWifiScanReqMs < 24_000L)) return;
        lastWifiScanReqMs = now;
        try {
            wifiMgr.startScan();
        } catch (Exception ignored) {}
        ingestWifiScanResults();
    }

    private void ingestWifiScanResults() {
        if (wifiMgr == null || !hasFineLocationPermission(ctx)) return;
        try {
            List<android.net.wifi.ScanResult> list = wifiMgr.getScanResults();
            if (list == null) return;
            long now = System.currentTimeMillis();
            for (android.net.wifi.ScanResult sr : list) {
                if (sr == null || sr.BSSID == null || sr.BSSID.isEmpty()) continue;
                String bssid = sr.BSSID.toUpperCase(Locale.ROOT);
                int rssi = sr.level;
                if (rssi < -100 || rssi > -10) continue;
                if (calibrating) {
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
                    if (s == null) liveWifi.put(bssid, new RssiSample(rssi, now));
                    else {
                        s.emaRssi = s.emaRssi * 0.50f + rssi * 0.50f;
                        s.lastSeenMs = now;
                        s.count++;
                    }
                }
            }
        } catch (SecurityException ignored) {}
    }

    /**
     * Evaluates BLE + Wi-Fi RF fingerprint similarity every 1.0s and runs the Nuki-grade state machine.
     */
    private void evaluateRfTick() {
        if (!running || calibrating) return;
        if (anchorBle.isEmpty() && anchorWifi.isEmpty()) return;

        long now = System.currentTimeMillis();

        // Battery saver: if GPS confirms we are > 140m from home, pause BLE/Wi-Fi scans and arm for return!
        boolean farByGps = (Prefs.hasHomeLocation(ctx) && gpsDistance >= 140f && gpsAccuracy <= 60f);
        if (farByGps) {
            stopBleScan();
            armedForReturn = true;
            inZone = false;
            rfMatchPct = 0;
            bleMatched = 0;
            wifiMatched = 0;
            highMatchStreak = 0;
            lastLowBeforeApproachMs = now;
            emitStatus("Вдали от дома (" + Math.round(gpsDistance) + " м) • Взведён (режим экономии)", false);
            return;
        }

        // Near home (<= 140m or no GPS): ensure BLE & periodic Wi-Fi scans are active
        boolean fastApproach = armedForReturn && (rfMatchPct >= 30 || (gpsDistance >= 0f && gpsDistance <= 65f));
        startBleScan(fastApproach);
        triggerWifiScanThrottled(false);
        ingestWifiScanResults();

        // 1. Compute Weighted Asymmetric Gaussian BLE similarity
        double bleNum = 0.0, bleDen = 0.0;
        int bMatch = 0;
        int strongBleClose = 0;
        synchronized (liveBle) {
            for (Map.Entry<String, Float> ref : anchorBle.entrySet()) {
                float refRssi = ref.getValue();
                double w = clamp((refRssi + 95.0) / 45.0, 0.25, 1.0);
                bleDen += w;
                RssiSample cur = liveBle.get(ref.getKey());
                if (cur != null && (now - cur.lastSeenMs) <= 8_500L) {
                    bMatch++;
                    float diff = cur.emaRssi - refRssi;
                    double sim;
                    if (diff >= -4.0f) {
                        sim = 1.0;
                        if (refRssi >= -78f) strongBleClose++;
                    } else {
                        double d = diff + 4.0;
                        sim = Math.exp(-(d * d) / (2.0 * 11.0 * 11.0));
                    }
                    bleNum += w * sim;
                }
            }
        }
        double bleScore = (bleDen > 0.0) ? (bleNum / bleDen) : 0.0;

        // 2. Compute Weighted Asymmetric Gaussian Wi-Fi similarity
        double wifiNum = 0.0, wifiDen = 0.0;
        int wMatch = 0;
        synchronized (liveWifi) {
            for (Map.Entry<String, Float> ref : anchorWifi.entrySet()) {
                float refRssi = ref.getValue();
                double w = clamp((refRssi + 95.0) / 45.0, 0.25, 1.0);
                wifiDen += w;
                RssiSample cur = liveWifi.get(ref.getKey());
                if (cur != null && (now - cur.lastSeenMs) <= 55_000L) {
                    wMatch++;
                    float diff = cur.emaRssi - refRssi;
                    double sim;
                    if (diff >= -4.0f) {
                        sim = 1.0;
                    } else {
                        double d = diff + 4.0;
                        sim = Math.exp(-(d * d) / (2.0 * 10.0 * 10.0));
                    }
                    wifiNum += w * sim;
                }
            }
        }
        double wifiScore = (wifiDen > 0.0) ? (wifiNum / wifiDen) : 0.0;

        // 3. Fuse BLE + Wi-Fi scores
        double fused;
        if (!anchorBle.isEmpty() && !anchorWifi.isEmpty()) {
            fused = 0.62 * bleScore + 0.38 * wifiScore;
            // If >=2 strong entrance BLE beacons are right next to phone, don't let throttled Wi-Fi lag the unlock!
            if (strongBleClose >= 2 && bleScore >= 0.86) {
                fused = Math.max(fused, bleScore);
            }
        } else if (!anchorBle.isEmpty()) {
            fused = bleScore;
        } else {
            fused = wifiScore;
        }

        rfMatchPct = Math.max(0, Math.min(100, (int) Math.round(fused * 100.0)));
        bleMatched = bMatch;
        wifiMatched = wMatch;

        int thresh = getRfThresholdPct();

        // 4. Arming state machine: arm when signal drops <= 22% for 10s (or GPS >= 70m)
        if (rfMatchPct <= 22) {
            lastLowBeforeApproachMs = now;
            if (lowMatchSinceMs == 0L) lowMatchSinceMs = now;
            if (!armedForReturn && (now - lowMatchSinceMs) >= 10_000L) {
                armedForReturn = true;
            }
        } else {
            lowMatchSinceMs = 0L;
            if (rfMatchPct < thresh - 14) {
                lastLowBeforeApproachMs = now;
            }
        }
        if (!armedForReturn && Prefs.hasHomeLocation(ctx) && gpsDistance >= 70f && gpsAccuracy <= 55f) {
            armedForReturn = true;
        }

        // 5. Anti-false-trigger guards: floor altitude + recent walking step + rising approach + 2 consecutive ticks
        boolean floorOk = (!hasBarometer || anchorPressure < 100f || Math.abs(posZ) <= 2.4f);
        boolean recentStep = (lastStepTimeMs > 0L && (now - lastStepTimeMs) <= 12_000L);
        boolean wasApproaching = (lastLowBeforeApproachMs > 0L && (now - lastLowBeforeApproachMs) <= 45_000L) || recentStep;

        if (rfMatchPct >= thresh && floorOk) {
            highMatchStreak++;
            inZone = true;
        } else {
            highMatchStreak = 0;
            inZone = false;
        }

        if (armedForReturn
            && highMatchStreak >= 2
            && recentStep
            && wasApproaching
            && floorOk
            && (now - lastTriggerMs >= 35_000L)) {
            armedForReturn = false;
            highMatchStreak = 0;
            String reason = "Подход к подъезду (RF " + rfMatchPct + "% • BLE "
                + bleMatched + "/" + anchorBle.size() + " • Wi-Fi " + wifiMatched + "/" + anchorWifi.size() + ")";
            triggerDoorOpen(reason);
        } else {
            emitStatus(buildRfStatusLine(), true);
        }
    }

    private String buildRfStatusLine() {
        if (calibrating) return "📡 Сканирую BLE + Wi-Fi подъезда...";
        int thresh = getRfThresholdPct();
        String base = "RF " + rfMatchPct + "% (порог " + thresh + "%) • BLE "
            + bleMatched + "/" + anchorBle.size() + " • Wi-Fi " + wifiMatched + "/" + anchorWifi.size();
        if (armedForReturn) {
            if (rfMatchPct >= thresh) {
                return base + " • Сделайте шаг к двери";
            }
            return base + " • Взведён";
        }
        return base + " • Отойдите от подъезда";
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    // ------------------------------------------------------------------ IMU SENSORS & PCA PDR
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

        Sensor mag = sensorMgr.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
        if (mag != null) {
            sensorMgr.registerListener(this, mag, SensorManager.SENSOR_DELAY_NORMAL);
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

        if (type == Sensor.TYPE_MAGNETIC_FIELD && event.values.length >= 3) {
            float mx = event.values[0], my = event.values[1], mz = event.values[2];
            currentMagNorm = (float) Math.sqrt(mx * mx + my * my + mz * mz);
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
            return;
        }

        if (type == Sensor.TYPE_GYROSCOPE && gyroGestureActive && event.values.length >= 3) {
            handleGyroGesture(event.values[0], event.values[1], event.values[2]);
        }
    }

    /**
     * Projects device linear acceleration into Earth's horizontal world frame (East, North, Up)
     * and feeds both the 2D PCA covariance window and the push-off sign disambiguator!
     */
    private void accumulateWorldStepImpulse(float lx, float ly, float lz) {
        if (!hasHeading) return;
        float aEast  = rotMat[0] * lx + rotMat[1] * ly + rotMat[2] * lz;
        float aNorth = rotMat[3] * lx + rotMat[4] * ly + rotMat[5] * lz;
        float aUp    = rotMat[6] * lx + rotMat[7] * ly + rotMat[8] * lz;

        // Ring buffer for 2D PCA walking axis extraction (orientation-independent even in pocket!)
        pcaEast[pcaCursor] = aEast;
        pcaNorth[pcaCursor] = aNorth;
        pcaCursor = (pcaCursor + 1) % PCA_BUF_MAX;
        if (pcaCount < PCA_BUF_MAX) pcaCount++;

        stepPushEast  *= 0.93f;
        stepPushNorth *= 0.93f;
        stepPushWeight *= 0.93f;

        if (aUp > 0.35f) {
            float w = Math.min(aUp, 5.0f);
            stepPushEast  += aEast * w;
            stepPushNorth += aNorth * w;
            stepPushWeight += w;
        }
    }

    /**
     * Extracts dominant horizontal walking axis via exact 2x2 PCA eigenvector,
     * and resolves 180-degree sign ambiguity using push-off impulse + continuity!
     */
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
        double trace = cxx + cyy;
        if (trace < 1.2) return false;

        // Exact principal eigenvector angle for symmetric 2x2 matrix
        double theta = 0.5 * Math.atan2(2.0 * cxy, cxx - cyy);
        float vx = (float) Math.cos(theta);
        float vy = (float) Math.sin(theta);

        // Resolve 180-degree ambiguity using push-off vector (and fallback to continuity)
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
        if (mode == Prefs.PROX_MODE_GPS_GYRO) return;

        // In RF Fusion mode, steps confirm active walking AND still update IMU pos for fallback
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
        stepPushWeight *= 0.25f;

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

        if (mode == Prefs.PROX_MODE_RF_FUSION) {
            // In RF Fusion mode, evaluateRfTick handles unlocking; step just confirms motion
            return;
        }

        float dist = computeImuDistance();
        int triggerRad = Prefs.getProxRadiusMeters(ctx);
        int awayDist = Math.max(triggerRad + 2, Prefs.getProxAwayMeters(ctx));

        if (dist >= awayDist) {
            armedForReturn = true;
        }

        boolean floorOk = (!hasBarometer || anchorPressure < 100f || Math.abs(posZ) <= 2.3f);
        boolean gpsOk = true;
        if (mode == Prefs.PROX_MODE_HYBRID && Prefs.hasHomeLocation(ctx) && gpsDistance >= 0f && gpsAccuracy <= 50f) {
            gpsOk = (gpsDistance <= 75f);
        }

        inZone = (dist <= triggerRad && floorOk && gpsOk);

        long now = System.currentTimeMillis();
        if (inZone && armedForReturn && (now - lastTriggerMs >= 30_000L)) {
            armedForReturn = false;
            triggerDoorOpen("Возврат в точку двери (" + String.format(Locale.US, "%.1f м", dist) + ")");
        } else {
            emitStatus(buildImuStatusLine(), true);
        }
    }

    private float computeImuDistance() {
        double d2 = (double) posX * posX + (double) posY * posY;
        if (hasBarometer && anchorPressure > 100f) {
            d2 += (double) posZ * posZ;
        }
        return (float) Math.sqrt(d2);
    }

    private String buildImuStatusLine() {
        float dist = computeImuDistance();
        String dStr = String.format(Locale.US, "%.1f м", dist);
        if (armedForReturn) {
            return "До точки: " + dStr + " • Возврат вооружён (шагов: " + totalSteps + ")";
        }
        if (inZone) {
            return "В точке (0,0) • " + dStr + " • Отойдите на " + Prefs.getProxAwayMeters(ctx) + " м";
        }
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
                if (now - lastTriggerMs >= 20_000L) {
                    triggerDoorOpen("Открыто у подъезда (GPS + жест)");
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

        int mode = Prefs.getProxMode(ctx);
        if (mode == Prefs.PROX_MODE_GPS_GYRO) {
            int radius = Math.max(15, Prefs.getProxRadiusMeters(ctx));
            inZone = gpsDistance <= radius && gpsAccuracy <= Math.max(45f, radius * 1.6f);
            armGyroGesture(gpsDistance <= radius + 20f);
            emitStatus(inZone
                ? ("В GPS-зоне (" + Math.round(gpsDistance) + " м) • Поверните телефон")
                : ("GPS до подъезда: " + Math.round(gpsDistance) + " м"), true);
        } else if (mode == Prefs.PROX_MODE_HYBRID || mode == Prefs.PROX_MODE_RF_FUSION) {
            if (gpsDistance >= 70f && gpsAccuracy <= 55f) {
                armedForReturn = true;
            }
            maybeEmitThrottled();
        }
    }

    private void triggerDoorOpen(String reason) {
        lastTriggerMs = System.currentTimeMillis();
        emitStatus("🔓 " + reason, true);
        vibrateConfirm();
        if (callback != null) callback.onAutoDoorTriggered(reason);
        new Thread(() -> {
            boolean ok = DomruApi.openDoor(ctx);
            emitStatus(ok ? ("✓ " + reason) : "✕ Ошибка открытия двери", true);
        }, "ImuAutoOpen").start();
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
        if (mode == Prefs.PROX_MODE_RF_FUSION) {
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
        t.distanceMeters = (mode == Prefs.PROX_MODE_GPS_GYRO && gpsDistance >= 0f)
            ? gpsDistance : computeImuDistance();
        t.headingDeg = headingDeg;
        t.steps = totalSteps;
        t.inZone = inZone;
        t.armedForReturn = armedForReturn;
        t.anchored = anchored;
        t.hasBarometer = hasBarometer;
        t.gpsDistMeters = gpsDistance;
        t.rfMode = (mode == Prefs.PROX_MODE_RF_FUSION);
        t.calibrating = calibrating;
        t.rfMatchPct = rfMatchPct;
        t.rfThresholdPct = getRfThresholdPct();
        t.bleMatched = bleMatched;
        t.bleTotal = anchorBle.size();
        t.wifiMatched = wifiMatched;
        t.wifiTotal = anchorWifi.size();
        callback.onTelemetry(t);
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
    @Override public void onProviderEnabled(String provider) {}
    @Override public void onProviderDisabled(String provider) {}
}
