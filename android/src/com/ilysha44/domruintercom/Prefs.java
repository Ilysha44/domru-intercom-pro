package com.ilysha44.domruintercom;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class Prefs {
    private static final String NAME = "domru_intercom_prefs";
    private static final Object ACCOUNTS_LOCK = new Object();

    public static class Account {
        public String id;
        public String label;
        public String token;
        public String placeId;
        public String doorId;
        public String cameraId;
        public String operator;
        public String installationId;
        public long quotaSeconds;
        public double homeLat;
        public double homeLon;
        public float anchorPressure; // hPa at entrance (barometer floor check)
        public float anchorMagNorm;  // uT magnetic field magnitude at entrance
        public String rfFingerprintJson; // Calibrated BLE + Wi-Fi BSSID/RSSI signature at entrance door

        public Account() {
            id = "acc_" + UUID.randomUUID().toString().substring(0, 6);
            label = "Домофон Дом.ру";
            token = "";
            placeId = "";
            doorId = "";
            cameraId = "";
            operator = "2";
            installationId = UUID.randomUUID().toString();
            quotaSeconds = 259200L; // 72h default
            homeLat = Double.NaN;
            homeLon = Double.NaN;
            anchorPressure = 0f;
            anchorMagNorm = 0f;
            rfFingerprintJson = "";
        }

        public boolean hasHomeLocation() {
            return !Double.isNaN(homeLat) && !Double.isNaN(homeLon)
                && Math.abs(homeLat) > 0.0001 && Math.abs(homeLon) > 0.0001;
        }

        public boolean isReady() {
            return token != null && !token.trim().isEmpty()
                && placeId != null && !placeId.trim().isEmpty()
                && doorId != null && !doorId.trim().isEmpty();
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("label", label);
                o.put("token", token);
                o.put("place_id", placeId);
                o.put("door_id", doorId);
                o.put("camera_id", cameraId);
                o.put("operator", operator);
                o.put("installation_id", installationId);
                o.put("quota_seconds", quotaSeconds);
                if (hasHomeLocation()) {
                    o.put("home_lat", homeLat);
                    o.put("home_lon", homeLon);
                }
                if (anchorPressure > 100f) o.put("anchor_pressure", anchorPressure);
                if (anchorMagNorm > 1f) o.put("anchor_mag", anchorMagNorm);
                if (rfFingerprintJson != null && !rfFingerprintJson.isEmpty()) {
                    o.put("rf_fingerprint", rfFingerprintJson);
                }
            } catch (Exception ignored) {}
            return o;
        }

        public static Account fromJson(JSONObject o) {
            Account a = new Account();
            a.id = o.optString("id", a.id);
            a.label = o.optString("label", "Домофон Дом.ру");
            a.token = o.optString("token", "");
            a.placeId = o.optString("place_id", "");
            a.doorId = o.optString("door_id", "");
            a.cameraId = o.optString("camera_id", "");
            a.operator = o.optString("operator", "2");
            a.installationId = o.optString("installation_id", a.installationId);
            a.quotaSeconds = o.optLong("quota_seconds", 259200L);
            if (a.quotaSeconds < 300L) a.quotaSeconds = 259200L;
            if (o.has("home_lat") && o.has("home_lon")) {
                a.homeLat = o.optDouble("home_lat", Double.NaN);
                a.homeLon = o.optDouble("home_lon", Double.NaN);
            }
            a.anchorPressure = (float) o.optDouble("anchor_pressure", 0.0);
            a.anchorMagNorm = (float) o.optDouble("anchor_mag", 0.0);
            a.rfFingerprintJson = o.optString("rf_fingerprint", "");
            return a;
        }
    }

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    public static List<Account> getAccounts(Context ctx) {
        synchronized (ACCOUNTS_LOCK) {
            List<Account> list = new ArrayList<>();
            String raw = sp(ctx).getString("accounts_json", "");
            boolean hadRaw = !raw.isEmpty();
            if (hadRaw) {
                try {
                    JSONArray arr = new JSONArray(raw);
                    for (int i = 0; i < arr.length(); i++) {
                        try {
                            list.add(Account.fromJson(arr.getJSONObject(i)));
                        } catch (Exception ignored) {}
                    }
                } catch (Exception ignored) {}
            }
            if (list.isEmpty()) {
                Account a = new Account();
                a.id = "acc_1";
                a.token = sp(ctx).getString("token", "");
                a.placeId = sp(ctx).getString("place_id", "");
                a.doorId = sp(ctx).getString("door_id", "");
                a.cameraId = sp(ctx).getString("camera_id", "");
                a.operator = sp(ctx).getString("operator", "2");
                a.label = sp(ctx).getString("label", "Домофон Дом.ру");
                String oldInst = sp(ctx).getString("installation_id", "");
                if (!oldInst.isEmpty()) a.installationId = oldInst;
                list.add(a);
                // Never overwrite a non-empty accounts_json that failed to parse!
                if (!hadRaw) {
                    saveAccounts(ctx, list, a.id);
                }
            }
            return list;
        }
    }

    public static void saveAccounts(Context ctx, List<Account> accounts, String activeId) {
        synchronized (ACCOUNTS_LOCK) {
            JSONArray arr = new JSONArray();
            for (Account a : accounts) arr.put(a.toJson());
            String act = activeId;
            boolean found = false;
            for (Account a : accounts) if (a.id.equals(act)) { found = true; break; }
            if (!found && !accounts.isEmpty()) act = accounts.get(0).id;
            sp(ctx).edit()
                .putString("accounts_json", arr.toString())
                .putString("active_account_id", act != null ? act : "acc_1")
                .apply();
        }
    }

    public static Account getActiveAccount(Context ctx) {
        synchronized (ACCOUNTS_LOCK) {
            List<Account> list = getAccounts(ctx);
            String activeId = sp(ctx).getString("active_account_id", "");
            for (Account a : list) {
                if (a.id.equals(activeId)) return a;
            }
            return list.get(0);
        }
    }

    public static void setActiveAccountId(Context ctx, String id) {
        synchronized (ACCOUNTS_LOCK) {
            sp(ctx).edit().putString("active_account_id", id).apply();
        }
    }

    public static void updateActiveQuota(Context ctx, long quotaSeconds) {
        if (quotaSeconds < 300L) return;
        synchronized (ACCOUNTS_LOCK) {
            List<Account> list = getAccounts(ctx);
            String aid = getActiveAccount(ctx).id;
            for (Account a : list) {
                if (a.id.equals(aid)) a.quotaSeconds = quotaSeconds;
            }
            saveAccounts(ctx, list, aid);
        }
    }

    public static void updateActiveHomeLocation(Context ctx, double lat, double lon) {
        synchronized (ACCOUNTS_LOCK) {
            List<Account> list = getAccounts(ctx);
            String aid = getActiveAccount(ctx).id;
            for (Account a : list) {
                if (a.id.equals(aid)) {
                    a.homeLat = lat;
                    a.homeLon = lon;
                }
            }
            saveAccounts(ctx, list, aid);
        }
    }

    public static void updateActiveSensorAnchor(Context ctx, float pressureHpa, float magNormUt) {
        synchronized (ACCOUNTS_LOCK) {
            List<Account> list = getAccounts(ctx);
            String aid = getActiveAccount(ctx).id;
            for (Account a : list) {
                if (a.id.equals(aid)) {
                    if (pressureHpa > 100f) a.anchorPressure = pressureHpa;
                    if (magNormUt > 1f) a.anchorMagNorm = magNormUt;
                }
            }
            saveAccounts(ctx, list, aid);
        }
    }

    public static void updateActiveRfFingerprint(Context ctx, String fpJson) {
        synchronized (ACCOUNTS_LOCK) {
            List<Account> list = getAccounts(ctx);
            String aid = getActiveAccount(ctx).id;
            for (Account a : list) {
                if (a.id.equals(aid)) {
                    a.rfFingerprintJson = fpJson != null ? fpJson : "";
                }
            }
            saveAccounts(ctx, list, aid);
        }
    }

    public static double getHomeLat(Context ctx) { return getActiveAccount(ctx).homeLat; }
    public static double getHomeLon(Context ctx) { return getActiveAccount(ctx).homeLon; }
    public static boolean hasHomeLocation(Context ctx) { return getActiveAccount(ctx).hasHomeLocation(); }
    public static float getAnchorPressure(Context ctx) { return getActiveAccount(ctx).anchorPressure; }
    public static float getAnchorMagNorm(Context ctx) { return getActiveAccount(ctx).anchorMagNorm; }
    public static String getRfFingerprintJson(Context ctx) { return getActiveAccount(ctx).rfFingerprintJson; }
    public static boolean hasRfFingerprint(Context ctx) {
        String s = getRfFingerprintJson(ctx);
        return s != null && s.length() > 10;
    }

    // Convenience accessors delegating to active account
    public static String getToken(Context ctx) { return getActiveAccount(ctx).token; }
    public static String getPlaceId(Context ctx) { return getActiveAccount(ctx).placeId; }
    public static String getDoorId(Context ctx) { return getActiveAccount(ctx).doorId; }
    public static String getCameraId(Context ctx) { return getActiveAccount(ctx).cameraId; }
    public static String getOperator(Context ctx) { return getActiveAccount(ctx).operator; }
    public static String getLabel(Context ctx) { return getActiveAccount(ctx).label; }
    public static long getQuotaSeconds(Context ctx) { return getActiveAccount(ctx).quotaSeconds; }
    public static String getInstallationId(Context ctx) { return getActiveAccount(ctx).installationId; }
    public static boolean isConfigured(Context ctx) { return getActiveAccount(ctx).isReady(); }

    // Global PC-matching behavior & notification settings
    public static boolean isConfirmOpen(Context ctx) { return sp(ctx).getBoolean("confirm_open", false); }
    public static boolean isLightStream(Context ctx) { return sp(ctx).getBoolean("light_stream", false); }
    public static boolean isSoundOnCall(Context ctx) { return sp(ctx).getBoolean("sound_on_call", true); }
    public static boolean isVibrateOnCall(Context ctx) { return sp(ctx).getBoolean("vibrate_on_call", true); }
    public static int getCourierMinutes(Context ctx) { return sp(ctx).getInt("courier_minutes", 15); }
    public static boolean isDndEnabled(Context ctx) { return sp(ctx).getBoolean("dnd_enabled", false); }
    public static int getDndStartHour(Context ctx) { return sp(ctx).getInt("dnd_start_hour", 23); }
    public static int getDndEndHour(Context ctx) { return sp(ctx).getInt("dnd_end_hour", 8); }
    public static boolean isCheckUpdatesOnStart(Context ctx) { return sp(ctx).getBoolean("check_updates_on_start", true); }
    public static long getCourierUntil(Context ctx) { return sp(ctx).getLong("courier_until", 0L); }
    public static float getUiScale(Context ctx) {
        float s = sp(ctx).getFloat("ui_scale", 1.0f);
        return Math.max(0.80f, Math.min(1.30f, s));
    }

    public static void setUiScale(Context ctx, float scale) {
        float clamped = Math.max(0.80f, Math.min(1.30f, scale));
        sp(ctx).edit().putFloat("ui_scale", clamped).apply();
    }

    public static String getThemeId(Context ctx) {
        return sp(ctx).getString("ui_theme", "obsidian");
    }

    public static void setThemeId(Context ctx, String themeId) {
        sp(ctx).edit().putString("ui_theme", themeId != null ? themeId : "obsidian").apply();
    }

    public static void setLightStream(Context ctx, boolean v) { sp(ctx).edit().putBoolean("light_stream", v).apply(); }
    public static void setCourierUntil(Context ctx, long epochMs) { sp(ctx).edit().putLong("courier_until", epochMs).apply(); }

    public static void saveGlobalSettings(
        Context ctx,
        boolean confirmOpen,
        boolean lightStream,
        boolean soundOnCall,
        boolean vibrateOnCall,
        int courierMinutes,
        boolean dndEnabled,
        int dndStartHour,
        int dndEndHour,
        boolean checkUpdatesOnStart
    ) {
        sp(ctx).edit()
            .putBoolean("confirm_open", confirmOpen)
            .putBoolean("light_stream", lightStream)
            .putBoolean("sound_on_call", soundOnCall)
            .putBoolean("vibrate_on_call", vibrateOnCall)
            .putInt("courier_minutes", courierMinutes)
            .putBoolean("dnd_enabled", dndEnabled)
            .putInt("dnd_start_hour", dndStartHour)
            .putInt("dnd_end_hour", dndEndHour)
            .putBoolean("check_updates_on_start", checkUpdatesOnStart)
            .apply();
    }

    public static boolean isDndNow(Context ctx) {
        if (!isDndEnabled(ctx)) return false;
        int h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
        int s = getDndStartHour(ctx);
        int e = getDndEndHour(ctx);
        if (s <= e) return h >= s && h < e;
        return h >= s || h < e;
    }

    // Experimental: RF Fingerprint (Wi-Fi + Static BLE, ZERO GPS dependency!) & Gesture auto-open
    public static final int PROX_MODE_RF_FUSION = 3;    // Best: Wi-Fi BSSID + Static BLE entrance fingerprint + Apartment contrast guard
    public static final int PROX_MODE_WIFI_SIMPLE = 4;  // Simple: Unlock when entrance Wi-Fi / BLE appears after leaving
    public static final int PROX_MODE_IMU_ANCHOR = 0;   // Legacy: relative (X,Y,Z) with PCA pocket heading
    public static final int PROX_MODE_HYBRID = 1;       // Legacy: GPS + IMU
    public static final int PROX_MODE_GPS_GYRO = 2;     // Wrist double-twist gesture (no GPS needed!)

    public static boolean isProxEnabled(Context ctx) { return sp(ctx).getBoolean("prox_enabled", false); }
    public static int getProxRadiusMeters(Context ctx) { return sp(ctx).getInt("prox_radius_m", 3); }
    public static int getProxAwayMeters(Context ctx) { return sp(ctx).getInt("prox_away_m", 6); }
    public static float getProxStepMeters(Context ctx) { return sp(ctx).getFloat("prox_step_m", 0.72f); }
    public static int getProxMode(Context ctx) { return sp(ctx).getInt("prox_mode", PROX_MODE_RF_FUSION); }
    public static int getProxGyroSensitivity(Context ctx) { return sp(ctx).getInt("prox_gyro_sens", 1); }
    /** Fine-grained RF unlock match threshold (35% .. 95%). Migrates seamlessly from legacy 3-preset setting. */
    public static int getProxRfThresholdPct(Context ctx) {
        int saved = sp(ctx).getInt("prox_rf_thresh_pct", -1);
        if (saved >= 35 && saved <= 95) return saved;
        int legacy = getProxGyroSensitivity(ctx);
        if (legacy == 0) return 78;
        if (legacy == 2) return 56;
        return 70;
    }
    public static void setProxRfThresholdPct(Context ctx, int pct) {
        sp(ctx).edit().putInt("prox_rf_thresh_pct", Math.max(35, Math.min(95, pct))).apply();
    }
    /** 0 = Turbo (fast), 1 = Fast (balanced default), 2 = Eco */
    public static int getProxWifiSpeed(Context ctx) { return sp(ctx).getInt("prox_wifi_speed", 1); }
    public static void setProxWifiSpeed(Context ctx, int speed) {
        sp(ctx).edit().putInt("prox_wifi_speed", Math.max(0, Math.min(2, speed))).apply();
    }
    public static boolean isProxArmed(Context ctx) {
        String aid = getActiveAccount(ctx).id;
        return sp(ctx).getBoolean("prox_armed_" + aid, false);
    }
    public static void setProxArmed(Context ctx, boolean armed) {
        String aid = getActiveAccount(ctx).id;
        sp(ctx).edit().putBoolean("prox_armed_" + aid, armed).apply();
    }

    public static void saveProxSettings(
        Context ctx, boolean enabled, int radiusMeters, int awayMeters, float stepMeters, int mode, int gyroSensitivity
    ) {
        sp(ctx).edit()
            .putBoolean("prox_enabled", enabled)
            .putInt("prox_radius_m", Math.max(1, Math.min(200, radiusMeters)))
            .putInt("prox_away_m", Math.max(3, Math.min(200, awayMeters)))
            .putFloat("prox_step_m", Math.max(0.45f, Math.min(1.1f, stepMeters)))
            .putInt("prox_mode", mode)
            .putInt("prox_gyro_sens", Math.max(0, Math.min(2, gyroSensitivity)))
            .apply();
    }

    public static String getFeedbackSurveySeenVersion(Context ctx) {
        return sp(ctx).getString("feedback_survey_seen_version", "");
    }

    public static void setFeedbackSurveySeenVersion(Context ctx, String ver) {
        sp(ctx).edit().putString("feedback_survey_seen_version", ver != null ? ver : "").apply();
    }
}
