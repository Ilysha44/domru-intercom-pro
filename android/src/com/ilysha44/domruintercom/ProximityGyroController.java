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

/**
 * Experimental Proximity (GPS/Network coordinates) + Gyroscope motion/gesture
 * auto-unlock engine for Dom.ru Smart Intercom.
 *
 * Battery-friendly design:
 *  - Gyroscope is ONLY armed when inside or close to the geofence (or in Gyro-Only mode).
 *  - Uses a double-twist gesture (like turning a key) to prevent pocket false positives.
 *  - In Auto-Approach mode, requires leaving the home area first AND recent phone motion
 *    (so GPS drift while sitting indoors never opens the door).
 */
public final class ProximityGyroController implements LocationListener, SensorEventListener {
    public interface Callback {
        void onProximityStatus(String statusText, float distanceMeters, boolean inZone, boolean gyroArmed, float lastOmega);
        void onAutoDoorTriggered(String reason);
    }

    private final Context ctx;
    private final Callback callback;
    private final LocationManager locMgr;
    private final SensorManager sensorMgr;

    private boolean running = false;
    private boolean locActive = false;
    private boolean gyroActive = false;
    private boolean usingAccelFallback = false;

    private float lastDistance = -1f;
    private float lastAccuracy = 999f;
    private boolean inZone = false;
    private boolean wasOutside = false;
    private long lastMotionMs = 0L;
    private float lastOmega = 0f;

    // Double-twist gesture state machine
    private long firstPeakMs = 0L;
    private long lastPeakMs = 0L;
    private long lastTriggerMs = 0L;
    private long lastBroadcastMs = 0L;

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

    public synchronized void startOrRefresh() {
        stop();
        if (!Prefs.isProxEnabled(ctx) || !Prefs.isConfigured(ctx)) {
            emitStatus("Выключено");
            return;
        }
        int mode = Prefs.getProxMode(ctx);
        running = true;
        firstPeakMs = 0L;
        lastPeakMs = 0L;
        wasOutside = false;
        inZone = false;
        lastDistance = -1f;

        if (mode == Prefs.PROX_MODE_GYRO_ONLY) {
            armSensor(true);
            emitStatus("Жест гироскопа активен (без GPS)");
            return;
        }

        if (!Prefs.hasHomeLocation(ctx)) {
            emitStatus("Задайте координаты подъезда в настройках");
            return;
        }

        if (!hasLocationPermission(ctx)) {
            emitStatus("Нет разрешения GPS — выдайте в настройках");
            return;
        }

        startLocationUpdates();
        emitStatus("Поиск GPS-координат...");
    }

    public synchronized void stop() {
        running = false;
        stopLocationUpdates();
        armSensor(false);
    }

    private void startLocationUpdates() {
        if (locMgr == null || locActive) return;
        try {
            boolean any = false;
            if (locMgr.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locMgr.requestLocationUpdates(LocationManager.GPS_PROVIDER, 3500L, 2f, this, Looper.getMainLooper());
                any = true;
            }
            if (locMgr.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locMgr.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000L, 4f, this, Looper.getMainLooper());
                any = true;
            }
            locActive = any;

            // Seed with freshest last-known location
            Location best = getBestLastKnown(locMgr);
            if (best != null) {
                onLocationChanged(best);
            }
        } catch (SecurityException se) {
            emitStatus("Нет доступа к геолокации");
        } catch (Exception ignored) {}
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
                if (best == null || l.getTime() > best.getTime() - 30_000L && l.getAccuracy() < best.getAccuracy()) {
                    best = l;
                }
            } catch (Exception ignored) {}
        }
        return best;
    }

    private void armSensor(boolean enable) {
        if (sensorMgr == null) return;
        if (enable == gyroActive) return;
        if (enable) {
            Sensor gyro = sensorMgr.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
            if (gyro != null) {
                usingAccelFallback = false;
                gyroActive = sensorMgr.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME);
            } else {
                Sensor acc = sensorMgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
                if (acc != null) {
                    usingAccelFallback = true;
                    gyroActive = sensorMgr.registerListener(this, acc, SensorManager.SENSOR_DELAY_GAME);
                }
            }
        } else {
            try { sensorMgr.unregisterListener(this); } catch (Exception ignored) {}
            gyroActive = false;
            lastOmega = 0f;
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
        float dist = res[0];
        float acc = loc.hasAccuracy() ? loc.getAccuracy() : 30f;
        lastDistance = dist;
        lastAccuracy = acc;

        int radius = Prefs.getProxRadiusMeters(ctx);
        int mode = Prefs.getProxMode(ctx);
        boolean nowInZone = dist <= radius && acc <= Math.max(45f, radius * 1.6f);
        inZone = nowInZone;

        // Track clean exit from home area (for auto-approach mode)
        float awayThreshold = Math.max(radius + 35f, 65f);
        if (dist >= awayThreshold && acc <= 50f) {
            wasOutside = true;
        }

        if (mode == Prefs.PROX_MODE_GPS_GYRO) {
            // Arm gyroscope only when near the entrance to save battery!
            boolean near = dist <= (radius + 20f);
            armSensor(near);
            if (nowInZone) {
                emitStatus("В зоне (" + Math.round(dist) + " м) • Поверните телефон для открытия");
            } else {
                emitStatus("До подъезда: " + formatDist(dist) + " (зона " + radius + " м)");
            }
        } else if (mode == Prefs.PROX_MODE_GPS_AUTO) {
            // Arm gyroscope/motion sensor when approaching within radius + 50m
            armSensor(dist <= (radius + 50f));
            long now = System.currentTimeMillis();
            boolean recentlyMoved = (now - lastMotionMs) <= 20_000L;
            if (nowInZone && wasOutside && recentlyMoved) {
                long cooldown = 180_000L;
                if (now - lastTriggerMs >= cooldown) {
                    wasOutside = false;
                    triggerDoorOpen("Автооткрытие по приближению (" + Math.round(dist) + " м)");
                }
            }
            if (nowInZone) {
                emitStatus(wasOutside
                    ? ("У подъезда (" + Math.round(dist) + " м) • Жду движение...")
                    : ("Дома (" + Math.round(dist) + " м) • Сработает при возвращении"));
            } else {
                emitStatus("До подъезда: " + formatDist(dist) + (wasOutside ? " • Возврат вооружён" : ""));
            }
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (!running || event == null || event.values == null || event.values.length < 3) return;
        float x = event.values[0], y = event.values[1], z = event.values[2];
        float metric;
        if (!usingAccelFallback) {
            // Angular velocity magnitude (rad/s)
            metric = (float) Math.sqrt(x * x + y * y + z * z);
        } else {
            // Linear acceleration above gravity (m/s^2), scaled to roughly match rad/s scale
            float gMag = (float) Math.sqrt(x * x + y * y + z * z);
            metric = Math.abs(gMag - 9.81f) * 0.35f;
        }
        lastOmega = metric;
        long now = System.currentTimeMillis();

        // Any walking / holding motion > 0.65 rad/s marks phone as actively carried
        if (metric > 0.65f) {
            lastMotionMs = now;
        }

        int mode = Prefs.getProxMode(ctx);
        if (mode == Prefs.PROX_MODE_GPS_AUTO) {
            // In auto-approach mode, if already inside zone and wasOutside, motion confirms arrival!
            if (inZone && wasOutside && metric > 0.85f && (now - lastTriggerMs >= 180_000L)) {
                wasOutside = false;
                triggerDoorOpen("Автооткрытие по приближению (" + Math.round(lastDistance) + " м)");
            }
            return;
        }

        // Gesture modes: GPS + Gyro OR Gyro-Only
        boolean allowed = (mode == Prefs.PROX_MODE_GYRO_ONLY) || inZone;
        if (!allowed) return;

        int sens = Prefs.getProxGyroSensitivity(ctx);
        float thresh = (sens == 0) ? 5.2f : (sens == 2 ? 2.6f : 3.8f);
        long maxWindow = (sens == 0) ? 1100L : (sens == 2 ? 1350L : 1200L);
        long minGap = (sens == 0) ? 180L : (sens == 2 ? 140L : 160L);

        if (metric >= thresh) {
            if (firstPeakMs == 0L || (now - firstPeakMs) > maxWindow) {
                firstPeakMs = now;
                lastPeakMs = now;
            } else if ((now - lastPeakMs) >= minGap) {
                // Double twist detected!
                firstPeakMs = 0L;
                lastPeakMs = 0L;
                if (now - lastTriggerMs >= 20_000L) {
                    String why = (mode == Prefs.PROX_MODE_GYRO_ONLY)
                        ? "Открыто жестом гироскопа"
                        : ("Открыто у подъезда (" + Math.round(lastDistance) + " м + жест)");
                    triggerDoorOpen(why);
                }
            }
        }

        // Periodic UI telemetry throttle while gyro is armed
        if (now - lastBroadcastMs >= 800L) {
            lastBroadcastMs = now;
            if (mode == Prefs.PROX_MODE_GYRO_ONLY) {
                emitStatus("Жест гироскопа активен • " + String.format(java.util.Locale.US, "%.1f рад/с", lastOmega));
            }
        }
    }

    private void triggerDoorOpen(String reason) {
        lastTriggerMs = System.currentTimeMillis();
        emitStatus("🔓 " + reason);
        vibrateConfirm();
        if (callback != null) callback.onAutoDoorTriggered(reason);
        new Thread(() -> {
            boolean ok = DomruApi.openDoor(ctx);
            emitStatus(ok ? ("✓ " + reason) : "✕ Ошибка открытия двери");
        }, "ProxAutoOpen").start();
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

    private void emitStatus(String text) {
        if (callback != null) {
            callback.onProximityStatus(text, lastDistance, inZone, gyroActive, lastOmega);
        }
    }

    private static String formatDist(float meters) {
        if (meters < 0) return "—";
        if (meters >= 1000f) return String.format(java.util.Locale.US, "%.1f км", meters / 1000f);
        return Math.round(meters) + " м";
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
    @Override public void onProviderEnabled(String provider) {}
    @Override public void onProviderDisabled(String provider) {}
}
