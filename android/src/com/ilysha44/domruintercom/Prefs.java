package com.ilysha44.domruintercom;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.UUID;

public final class Prefs {
    private static final String NAME = "domru_intercom_prefs";

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    public static String getToken(Context ctx) { return sp(ctx).getString("token", ""); }
    public static String getPlaceId(Context ctx) { return sp(ctx).getString("place_id", ""); }
    public static String getDoorId(Context ctx) { return sp(ctx).getString("door_id", ""); }
    public static String getCameraId(Context ctx) { return sp(ctx).getString("camera_id", ""); }
    public static String getOperator(Context ctx) { return sp(ctx).getString("operator", "2"); }
    public static String getLabel(Context ctx) { return sp(ctx).getString("label", "Домофон Дом.ру"); }
    public static long getCourierUntil(Context ctx) { return sp(ctx).getLong("courier_until", 0L); }

    public static String getInstallationId(Context ctx) {
        String id = sp(ctx).getString("installation_id", "");
        if (id.isEmpty()) {
            id = UUID.randomUUID().toString();
            sp(ctx).edit().putString("installation_id", id).apply();
        }
        return id;
    }

    public static boolean isConfigured(Context ctx) {
        return !getToken(ctx).trim().isEmpty()
            && !getPlaceId(ctx).trim().isEmpty()
            && !getDoorId(ctx).trim().isEmpty();
    }

    public static void saveConfig(Context ctx, String token, String placeId, String doorId, String cameraId, String operator, String label) {
        sp(ctx).edit()
            .putString("token", token.trim())
            .putString("place_id", placeId.trim())
            .putString("door_id", doorId.trim())
            .putString("camera_id", cameraId.trim())
            .putString("operator", operator.trim().isEmpty() ? "2" : operator.trim())
            .putString("label", label.trim().isEmpty() ? "Домофон Дом.ру" : label.trim())
            .apply();
    }

    public static void setCourierUntil(Context ctx, long epochMs) {
        sp(ctx).edit().putLong("courier_until", epochMs).apply();
    }
}
