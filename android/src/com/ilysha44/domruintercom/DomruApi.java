package com.ilysha44.domruintercom;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;

public final class DomruApi {
    public static final String BASE = "https://myhome.proptech.ru";

    public static class HttpResult {
        public final int code;
        public final byte[] body;
        public HttpResult(int code, byte[] body) { this.code = code; this.body = body; }
        public String text() { return new String(body, StandardCharsets.UTF_8); }
    }

    public static class SipCreds {
        public final String realm, login, password;
        public SipCreds(String r, String l, String p) { realm = r; login = l; password = p; }
    }

    public static class CallEventItem {
        public final long timestamp;
        public final boolean missed;
        public CallEventItem(long ts, boolean missed) { this.timestamp = ts; this.missed = missed; }
    }

    private static String ua(String operator, String placeId) {
        String op = (operator == null || operator.isEmpty()) ? "2" : operator;
        String pid = (placeId == null || placeId.isEmpty()) ? "0" : placeId;
        return "Samsung SMA528B | Android 15 | erth | 7.7.0 (7070001) | | " + op + " | 00000000-0000-0000-0000-000000000000 | " + pid;
    }

    public static HttpResult request(String method, String path, String token, String operator, String placeId, String jsonBody) throws Exception {
        return request(method, path, token, operator, placeId, jsonBody, 7000, 8000);
    }

    public static HttpResult request(String method, String path, String token, String operator, String placeId, String jsonBody, int connectTimeoutMs, int readTimeoutMs) throws Exception {
        URL u = new URL(BASE + path);
        HttpURLConnection conn = (HttpURLConnection) u.openConnection();
        try {
            conn.setRequestMethod(method);
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("User-Agent", ua(operator, placeId));
            if (operator != null && !operator.isEmpty()) conn.setRequestProperty("Operator", operator);
            if (token != null && !token.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + token);
            if (jsonBody != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                byte[] out = jsonBody.getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) { os.write(out); }
            }
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            if (is != null) {
                try (InputStream in = is) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                }
            }
            return new HttpResult(code, bos.toByteArray());
        } finally {
            conn.disconnect();
        }
    }

    public static String normalizePhone(String raw) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= '0' && c <= '9') sb.append(c);
        }
        String d = sb.toString();
        if (d.length() == 11 && d.startsWith("8")) d = "7" + d.substring(1);
        else if (d.length() == 10) d = "7" + d;
        return d;
    }

    public static List<JSONObject> lookupPhone(String phone) throws Exception {
        String p = normalizePhone(phone);
        HttpResult r = request("GET", "/auth/v2/login/" + p, null, null, null, null);
        List<JSONObject> out = new ArrayList<>();
        if (r.code == 200 || r.code == 300) {
            String t = r.text().trim();
            if (t.startsWith("[")) {
                JSONArray arr = new JSONArray(t);
                for (int i = 0; i < arr.length(); i++) out.add(arr.getJSONObject(i));
            } else if (t.startsWith("{")) {
                JSONObject obj = new JSONObject(t);
                if (obj.has("data")) {
                    Object d = obj.get("data");
                    if (d instanceof JSONArray) {
                        JSONArray arr = (JSONArray) d;
                        for (int i = 0; i < arr.length(); i++) out.add(arr.getJSONObject(i));
                    } else if (d instanceof JSONObject) {
                        out.add((JSONObject) d);
                    }
                } else {
                    out.add(obj);
                }
            }
        }
        return out;
    }

    public static boolean sendSms(String phone, JSONObject contract) throws Exception {
        String p = normalizePhone(phone);
        String op = String.valueOf(contract.optLong("operatorId", 2));
        HttpResult r = request("POST", "/auth/v2/confirmation/" + p, null, op, null, contract.toString());
        return r.code >= 200 && r.code < 300;
    }

    public static String confirmSms(String phone, JSONObject contract, String smsCode) throws Exception {
        String p = normalizePhone(phone);
        long op = contract.optLong("operatorId", 2);
        JSONObject body = new JSONObject();
        body.put("operatorId", op);
        body.put("login", p);
        body.put("accountId", contract.optString("accountId", null));
        if (!contract.isNull("profileId")) body.put("profileId", contract.optString("profileId"));
        else body.put("profileId", JSONObject.NULL);
        body.put("confirm1", smsCode.trim());
        body.put("confirm2", smsCode.trim());
        body.put("subscriberId", contract.optString("subscriberId", ""));

        HttpResult r = request("POST", "/auth/v2/auth/" + p + "/confirmation", null, String.valueOf(op), null, body.toString());
        if (r.code >= 200 && r.code < 300) {
            JSONObject obj = new JSONObject(r.text());
            JSONObject data = obj.has("data") ? obj.optJSONObject("data") : obj;
            if (data != null) {
                String tok = data.optString("accessToken", data.optString("token", ""));
                if (!tok.isEmpty()) return tok;
            }
        }
        return null;
    }

    public static class DiscoverResult {
        public final String placeId, doorId, cameraId, operator, label;
        public final long quotaSeconds;
        public DiscoverResult(String pid, String did, String cid, String op, String lbl, long quota) {
            placeId = pid; doorId = did; cameraId = cid; operator = op; label = lbl; quotaSeconds = quota;
        }
    }

    private static String cleanOpt(JSONObject o, String key, String fallback) {
        if (o == null || o.isNull(key)) return fallback;
        String v = o.optString(key, fallback);
        if (v == null || v.trim().isEmpty() || "null".equalsIgnoreCase(v.trim())) return fallback;
        return v.trim();
    }

    public static DiscoverResult autoDiscover(String token, String operator, String preferredPlaceId) throws Exception {
        List<String[]> candidates = new ArrayList<>();
        String defOp = (operator == null || operator.trim().isEmpty() || "null".equalsIgnoreCase(operator.trim())) ? "2" : operator.trim();
        if (preferredPlaceId != null && !preferredPlaceId.trim().isEmpty() && !"null".equalsIgnoreCase(preferredPlaceId.trim())) {
            candidates.add(new String[]{preferredPlaceId.trim(), defOp});
        }
        String[] eps = {"/rest/v3/subscriber-places", "/rest/v2/subscriberplaces", "/rest/v1/subscriberplaces"};
        for (String ep : eps) {
            try {
                HttpResult r = request("GET", ep, token, defOp, preferredPlaceId, null);
                if (r.code == 200) {
                    JSONArray arr = new JSONObject(r.text()).optJSONArray("data");
                    if (arr != null) {
                        boolean foundFromApi = false;
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject item = arr.getJSONObject(i);
                            JSONObject p = item.optJSONObject("place");
                            if (p == null) p = item;
                            String pid = cleanOpt(p, "id", cleanOpt(item, "placeId", ""));
                            String op = cleanOpt(p, "operatorId", defOp);
                            if (!pid.isEmpty()) {
                                foundFromApi = true;
                                boolean exists = false;
                                for (String[] c : candidates) if (c[0].equals(pid)) exists = true;
                                if (!exists) candidates.add(new String[]{pid, op});
                            }
                        }
                        if (foundFromApi) break;
                    }
                }
            } catch (Exception ignored) {}
        }

        for (String[] cand : candidates) {
            try {
                String pid = cand[0], op = cand[1];
                HttpResult r2 = request("GET", "/rest/v1/places/" + pid + "/accesscontrols", token, op, pid, null);
                if (r2.code != 200) continue;
                JSONArray controls = new JSONObject(r2.text()).optJSONArray("data");
                if (controls == null || controls.length() == 0) continue;
                JSONObject chosen = controls.getJSONObject(0);
                for (int i = 0; i < controls.length(); i++) {
                    JSONObject c = controls.getJSONObject(i);
                    if (c.optBoolean("allowOpen") && !cleanOpt(c, "externalCameraId", "").isEmpty()) {
                        chosen = c;
                        break;
                    }
                }
                String doorId = cleanOpt(chosen, "id", "");
                String camId = cleanOpt(chosen, "externalCameraId", "");
                long quota = chosen.optLong("quota", 259200L);
                if (quota < 300L) quota = 259200L;
                String label = cleanOpt(chosen, "name", "Домофон Дом.ру").replaceAll("\\s+", " ").trim();
                if (camId.isEmpty()) {
                    HttpResult rc = request("GET", "/rest/v1/forpost/cameras", token, op, pid, null);
                    if (rc.code == 200) {
                        JSONArray cams = new JSONObject(rc.text()).optJSONArray("data");
                        if (cams != null && cams.length() > 0) {
                            JSONObject cam0 = cams.getJSONObject(0);
                            camId = cleanOpt(cam0, "ID", "");
                            long cq = cam0.optLong("Quota", quota);
                            if (cq >= 300L) quota = cq;
                        }
                    }
                }
                return new DiscoverResult(pid, doorId, camId, op, label, quota);
            } catch (Exception ignored) {}
        }
        return null;
    }

    public static long fetchQuotaSeconds(Context ctx) {
        try {
            String pid = Prefs.getPlaceId(ctx);
            String did = Prefs.getDoorId(ctx);
            HttpResult r = request("GET", "/rest/v1/places/" + pid + "/accesscontrols",
                Prefs.getToken(ctx), Prefs.getOperator(ctx), pid, null);
            if (r.code == 200) {
                JSONArray arr = new JSONObject(r.text()).optJSONArray("data");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject c = arr.getJSONObject(i);
                        if (did.equals(c.optString("id")) || arr.length() == 1) {
                            long q = c.optLong("quota", 259200L);
                            if (q >= 300L) return q;
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return Prefs.getQuotaSeconds(ctx);
    }

    public static boolean openDoor(Context ctx) {
        return openDoorWithTimeouts(ctx, 7000, 8000);
    }

    public static boolean openDoorFast(Context ctx) {
        return openDoorWithTimeouts(ctx, 4000, 4000);
    }

    private static boolean openDoorWithTimeouts(Context ctx, int connMs, int readMs) {
        try {
            String pid = Prefs.getPlaceId(ctx);
            String did = Prefs.getDoorId(ctx);
            if (pid.isEmpty() || did.isEmpty()) return false;
            HttpResult r = request(
                "POST",
                "/rest/v1/places/" + pid + "/accesscontrols/" + did + "/actions",
                Prefs.getToken(ctx),
                Prefs.getOperator(ctx),
                pid,
                "{\"name\":\"accessControlOpen\"}",
                connMs,
                readMs
            );
            return r.code >= 200 && r.code < 300;
        } catch (Exception e) {
            return false;
        }
    }

    public static byte[] getLiveSnapshot(Context ctx) {
        try {
            String pid = Prefs.getPlaceId(ctx);
            String did = Prefs.getDoorId(ctx);
            HttpResult r = request(
                "GET",
                "/rest/v1/places/" + pid + "/accesscontrols/" + did + "/videosnapshots",
                Prefs.getToken(ctx),
                Prefs.getOperator(ctx),
                pid,
                null
            );
            if (r.code == 200 && r.body.length > 500 && (r.body[0] & 0xFF) == 0xFF && (r.body[1] & 0xFF) == 0xD8) {
                return r.body;
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static String getLiveStreamUrl(Context ctx) {
        return getStreamUrl(ctx, -1L, false);
    }

    public static String getStreamUrl(Context ctx, long archiveTs, boolean lightStream) {
        return getStreamUrl(ctx, archiveTs, lightStream, 1.0f);
    }

    public static String getStreamUrl(Context ctx, long archiveTs, boolean lightStream, float speedVal) {
        try {
            String camId = Prefs.getCameraId(ctx);
            if (camId.isEmpty()) return null;
            boolean isArchive = archiveTs > 0;
            long ts = isArchive ? archiveTs : (System.currentTimeMillis() / 1000L);
            String speed = isArchive ? String.format(java.util.Locale.US, "%.1f", speedVal) : "-1.0";
            String ls = lightStream ? "1" : "0";
            int tzSec = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000;
            HttpResult r = request(
                "GET",
                "/rest/v1/forpost/cameras/" + camId + "/video?TS=" + ts + "&tz=" + tzSec + "&LightStream=" + ls + "&Format=H264&Speed=" + speed,
                Prefs.getToken(ctx),
                Prefs.getOperator(ctx),
                Prefs.getPlaceId(ctx),
                null
            );
            if (r.code == 200) {
                JSONObject data = new JSONObject(r.text()).optJSONObject("data");
                if (data != null) return data.optString("URL", null);
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static SipCreds provisionSipDevice(Context ctx) {
        try {
            String pid = Prefs.getPlaceId(ctx);
            String did = Prefs.getDoorId(ctx);
            if (pid.isEmpty() || did.isEmpty()) return null;
            JSONObject body = new JSONObject();
            body.put("installationId", Prefs.getInstallationId(ctx));
            HttpResult r = request(
                "POST",
                "/rest/v1/places/" + pid + "/accesscontrols/" + did + "/sipdevices",
                Prefs.getToken(ctx),
                Prefs.getOperator(ctx),
                pid,
                body.toString()
            );
            if (r.code >= 200 && r.code < 300) {
                JSONObject data = new JSONObject(r.text()).optJSONObject("data");
                if (data != null) {
                    String realm = data.optString("realm", "");
                    String login = data.optString("login", "");
                    String pw = data.optString("password", "");
                    if (!realm.isEmpty() && !login.isEmpty() && !pw.isEmpty()) {
                        return new SipCreds(realm, login, pw);
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static List<CallEventItem> getCallEvents(Context ctx) {
        List<CallEventItem> list = new ArrayList<>();
        try {
            String pid = Prefs.getPlaceId(ctx);
            if (pid.isEmpty()) return list;
            HttpResult r = request(
                "GET",
                "/rest/v1/places/" + pid + "/events",
                Prefs.getToken(ctx),
                Prefs.getOperator(ctx),
                pid,
                null
            );
            if (r.code == 200) {
                JSONArray arr = new JSONObject(r.text()).optJSONArray("data");
                if (arr != null) {
                    for (int i = 0; i < arr.length() && list.size() < 25; i++) {
                        try {
                            JSONObject o = arr.getJSONObject(i);
                            String t = o.optString("eventTypeName", "");
                            if ("accessControlCallAccepted".equals(t) || "accessControlCallMissed".equals(t)) {
                                long ts = Long.parseLong(o.optString("timestamp", "0"));
                                if (ts > 0L) list.add(new CallEventItem(ts, "accessControlCallMissed".equals(t)));
                            }
                        } catch (Exception ignored) {}
                    }
                }
            }
        } catch (Exception ignored) {}
        return list;
    }
}
