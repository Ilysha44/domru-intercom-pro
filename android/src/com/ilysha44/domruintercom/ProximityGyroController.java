package com.ilysha44.domruintercom;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;

import java.util.Locale;

/**
 * Internal-Sensor Pedestrian Dead Reckoning (PDR) + Barometer + Magnetometer + Optional GPS
 * auto-unlock engine for Dom.ru Smart Intercom.
 *
 * Tracks phone position (X, Y, Z) in meters relative to a saved anchor position (0, 0, 0)
 * using purely internal phone sensors:
 *  - TYPE_ROTATION_VECTOR (Gyro + Accel + Mag hardware fusion) for precise heading
 *  - TYPE_STEP_DETECTOR (or built-in Accelerometer peak step detector fallback) for stride vector
 *  - TYPE_PRESSURE (Barometer, if present) for floor height Z relative to entrance
 *  - Optional coarse GPS only in Hybrid / GPS+Gesture modes.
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
    }

    public interface Callback {
        void onTelemetry(Telemetry t);
        void onAutoDoorTriggered(String reason);
    }

    private final Context ctx;
    private final Callback callback;
    private final LocationManager locMgr;
    private final SensorManager sensorMgr;

    private boolean running = false;
    private boolean locActive = false;
    private boolean imuActive = false;
    private boolean gyroGestureActive = false;
    private boolean usingHwStepDetector = false;

    // Internal IMU position relative to saved phone anchor (0, 0, 0)
    private boolean anchored = false;
    private float posX = 0f; // East (+) / West (-) in meters
    private float posY = 0f; // North (+) / South (-) in meters
    private float posZ = 0f; // Altitude delta in meters (barometer)
    private int totalSteps = 0;
    private float headingRad = 0f;
    private float headingDeg = 0f;
    private boolean hasHeading = false;

    // Barometer & Magnetometer anchor
    private boolean hasBarometer = false;
    private float currentPressure = 0f;
    private float anchorPressure = 0f;
    private float currentMagNorm = 0f;

    // Software step detector state (works without ACTIVITY_RECOGNITION permission!)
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

    public ProximityGyroController(Context ctx, Callback cb) {
        this.ctx = ctx.getApplicationContext();
        this.callback = cb;
        this.locMgr = (LocationManager) this.ctx.getSystemService(Context.LOCATION_SERVICE);
        this.sensorMgr = (SensorManager) this.ctx.getSystemService(Context.SENSOR_SERVICE);
    }

    public static boolean hasLocationPermission(Context ctx) {
        return ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            || ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean hasActivityPermission(Context ctx) {
        if (Build.VERSION.SDK_INT < 29) return true;
        return ctx.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED;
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

        if (mode == Prefs.PROX_MODE_IMU_ANCHOR) {
            startImuSensors();
            if (!anchored) {
                emitStatus("Встаньте у двери и нажмите «Запомнить позицию»", true);
            } else {
                emitStatus(buildImuStatusLine(), true);
            }
            return;
        }

        if (mode == Prefs.PROX_MODE_HYBRID) {
            startImuSensors();
            if (hasLocationPermission(ctx) && Prefs.hasHomeLocation(ctx)) {
                startLocationUpdates();
            }
            emitStatus(anchored ? buildImuStatusLine() : "Запомните позицию телефона у подъезда", true);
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
     * Saves the phone's current physical point as (X=0, Y=0, Z=0) anchor!
     * Also captures barometer pressure, magnetic magnitude, and best GPS fix if permitted.
     */
    public synchronized void anchorHere() {
        posX = 0f;
        posY = 0f;
        posZ = 0f;
        totalSteps = 0;
        anchored = true;
        armedForReturn = false;
        inZone = true;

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

        // Make sure sensors are actively running even if user anchored right after enabling
        if (Prefs.isProxEnabled(ctx)) {
            if (!running) running = true;
            if (!imuActive) startImuSensors();
        }
        vibrateShortTick();
        emitStatus("✓ Позиция (0, 0, 0) запомнена! Отойдите и вернитесь.", true);
    }

    public synchronized void stop() {
        running = false;
        stopLocationUpdates();
        stopImuSensors();
        armGyroGesture(false);
    }

    private void startImuSensors() {
        if (sensorMgr == null || imuActive) return;
        imuActive = true;

        // 1. Heading / Orientation (Rotation Vector = hardware gyro+accel+mag fusion)
        Sensor rot = sensorMgr.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (rot == null) rot = sensorMgr.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
        if (rot != null) {
            sensorMgr.registerListener(this, rot, SensorManager.SENSOR_DELAY_UI);
        }

        // 2. Hardware Step Detector (if available & permitted), else software Accelerometer step detector
        Sensor hwStep = hasActivityPermission(ctx) ? sensorMgr.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) : null;
        if (hwStep != null) {
            usingHwStepDetector = true;
            sensorMgr.registerListener(this, hwStep, SensorManager.SENSOR_DELAY_FASTEST);
        } else {
            usingHwStepDetector = false;
            Sensor acc = sensorMgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            if (acc != null) {
                sensorMgr.registerListener(this, acc, SensorManager.SENSOR_DELAY_GAME);
            }
        }

        // 3. Barometer (for floor altitude Z!)
        Sensor baro = sensorMgr.getDefaultSensor(Sensor.TYPE_PRESSURE);
        hasBarometer = (baro != null);
        if (baro != null) {
            sensorMgr.registerListener(this, baro, SensorManager.SENSOR_DELAY_NORMAL);
        }

        // 4. Magnetometer (for door magnetic signature)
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
                locMgr.requestLocationUpdates(LocationManager.GPS_PROVIDER, 4000L, 3f, this, Looper.getMainLooper());
                any = true;
            }
            if (locMgr.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locMgr.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 6000L, 5f, this, Looper.getMainLooper());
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
            headingRad = orient[0]; // radians, 0 = North, +PI/2 = East
            float deg = (float) Math.toDegrees(headingRad);
            if (deg < 0f) deg += 360f;
            headingDeg = deg;
            hasHeading = true;
            maybeEmitThrottled();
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

        if (type == Sensor.TYPE_ACCELEROMETER && !usingHwStepDetector && event.values.length >= 3) {
            float ax = event.values[0], ay = event.values[1], az = event.values[2];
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
            return;
        }

        if (type == Sensor.TYPE_GYROSCOPE && gyroGestureActive && event.values.length >= 3) {
            handleGyroGesture(event.values[0], event.values[1], event.values[2]);
        }
    }

    private void onStepDetected() {
        if (!anchored) return;
        int mode = Prefs.getProxMode(ctx);
        if (mode == Prefs.PROX_MODE_GPS_GYRO) return;

        float stepLen = Prefs.getProxStepMeters(ctx);
        float h = hasHeading ? headingRad : 0f;
        posX += (float) (stepLen * Math.sin(h));
        posY += (float) (stepLen * Math.cos(h));
        totalSteps++;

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
        } else if (mode == Prefs.PROX_MODE_HYBRID) {
            if (gpsDistance >= 75f && gpsAccuracy <= 50f) {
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
        if (now - lastEmitMs < 220L) return;
        emitStatus(anchored ? buildImuStatusLine() : "Нажмите «Запомнить позицию» у двери", false);
    }

    private void emitStatus(String text, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && (now - lastEmitMs < 180L)) return;
        lastEmitMs = now;
        if (callback == null) return;
        Telemetry t = new Telemetry();
        t.statusText = text;
        t.posX = posX;
        t.posY = posY;
        t.posZ = posZ;
        t.distanceMeters = (Prefs.getProxMode(ctx) == Prefs.PROX_MODE_GPS_GYRO && gpsDistance >= 0f)
            ? gpsDistance : computeImuDistance();
        t.headingDeg = headingDeg;
        t.steps = totalSteps;
        t.inZone = inZone;
        t.armedForReturn = armedForReturn;
        t.anchored = anchored;
        t.hasBarometer = hasBarometer;
        t.gpsDistMeters = gpsDistance;
        callback.onTelemetry(t);
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
    @Override public void onProviderEnabled(String provider) {}
    @Override public void onProviderDisabled(String provider) {}
}
