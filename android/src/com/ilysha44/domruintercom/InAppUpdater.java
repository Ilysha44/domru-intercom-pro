package com.ilysha44.domruintercom;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * In-app APK downloader & installer using Android's native PackageInstaller Session API.
 * - Strictly enforces HTTPS on all redirects.
 * - Persists last update status so Activities recovering from onPause() never lose UI state.
 * - Provides numeric semver comparison & installed version lookup from PackageManager.
 */
public final class InAppUpdater {
    public static final String ACTION_INSTALL_RESULT = "com.ilysha44.domruintercom.INSTALL_RESULT";
    public static final String ACTION_UPDATE_PROGRESS = "com.ilysha44.domruintercom.UPDATE_PROGRESS";

    public interface Listener {
        void onProgress(String text, int percent);
        void onWaitingUserConfirm(String text);
        void onError(String errText);
    }

    private static volatile boolean busy = false;
    private static volatile long busySinceMs = 0L;
    private static volatile String lastStatusText = "";
    private static volatile boolean lastStatusOk = false;
    private static volatile long lastStatusAtMs = 0L;

    public static boolean isBusy() {
        // Safety valve: if confirmation dialog was silently dropped by OS BAL > 90s ago, unlock updater!
        if (busy && busySinceMs > 0L && (System.currentTimeMillis() - busySinceMs > 90_000L)) {
            busy = false;
        }
        return busy;
    }

    public static void markIdle() {
        busy = false;
        busySinceMs = 0L;
    }

    public static void recordFinalStatus(boolean ok, String text) {
        lastStatusOk = ok;
        lastStatusText = (text != null) ? text : "";
        lastStatusAtMs = System.currentTimeMillis();
    }

    public static String getRecentStatusText() {
        if (lastStatusAtMs > 0L && (System.currentTimeMillis() - lastStatusAtMs) < 120_000L) {
            return lastStatusText;
        }
        return "";
    }

    public static boolean isRecentStatusOk() {
        return lastStatusOk;
    }

    public static String getInstalledVersionName(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (pi != null && pi.versionName != null && !pi.versionName.trim().isEmpty()) {
                return pi.versionName.trim();
            }
        } catch (Exception ignored) {}
        return SettingsActivity.APP_VERSION;
    }

    /** Returns > 0 if remote is newer than local, 0 if equal, < 0 if remote is older. */
    public static int compareVersions(String remoteTag, String localVer) {
        int[] r = parseVersionParts(remoteTag);
        int[] l = parseVersionParts(localVer);
        int max = Math.max(r.length, l.length);
        for (int i = 0; i < max; i++) {
            int rv = (i < r.length) ? r[i] : 0;
            int lv = (i < l.length) ? l[i] : 0;
            if (rv != lv) return Integer.compare(rv, lv);
        }
        return 0;
    }

    private static int[] parseVersionParts(String ver) {
        if (ver == null) return new int[]{0};
        String s = ver.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        List<Integer> nums = new ArrayList<>();
        Matcher m = Pattern.compile("\\d+").matcher(s);
        while (m.find() && nums.size() < 4) {
            try { nums.add(Integer.parseInt(m.group())); } catch (Exception ignored) {}
        }
        if (nums.isEmpty()) return new int[]{0};
        int[] out = new int[nums.size()];
        for (int i = 0; i < nums.size(); i++) out[i] = nums.get(i);
        return out;
    }

    /** Deletes any cached *.apk files in app private cache directory. */
    public static void cleanupCachedApks(Context ctx) {
        try {
            File dir = ctx.getApplicationContext().getCacheDir();
            if (dir != null && dir.isDirectory()) {
                File[] files = dir.listFiles();
                if (files != null) {
                    for (File f : files) {
                        if (f.isFile() && f.getName().toLowerCase().endsWith(".apk")) {
                            //noinspection ResultOfMethodCallIgnored
                            f.delete();
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    /** Aborts any stale PackageInstaller sessions owned by this app. */
    public static void cleanupStaleSessions(Context ctx) {
        try {
            PackageInstaller pi = ctx.getApplicationContext().getPackageManager().getPackageInstaller();
            List<PackageInstaller.SessionInfo> sessions = pi.getMySessions();
            if (sessions != null) {
                for (PackageInstaller.SessionInfo si : sessions) {
                    try { pi.abandonSession(si.getSessionId()); } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {}
    }

    public static boolean canInstallPackages(Context ctx) {
        if (Build.VERSION.SDK_INT >= 26) {
            return ctx.getPackageManager().canRequestPackageInstalls();
        }
        return true;
    }

    public static void openUnknownSourcesSettings(Activity act) {
        if (Build.VERSION.SDK_INT >= 26) {
            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + act.getPackageName()));
            act.startActivity(i);
        }
    }

    public static void downloadAndInstall(Activity activity, String apkUrl, Listener listener) {
        if (apkUrl == null || apkUrl.trim().isEmpty()) {
            if (listener != null) listener.onError("Не указана ссылка на APK");
            return;
        }
        if (!apkUrl.toLowerCase().startsWith("https://")) {
            if (listener != null) listener.onError("Разрешена загрузка обновлений только по HTTPS");
            return;
        }
        if (!canInstallPackages(activity)) {
            openUnknownSourcesSettings(activity);
            if (listener != null) {
                listener.onError("Разрешите «Установку неизвестных приложений» для Дом.ру Интерком Pro и нажмите ещё раз");
            }
            return;
        }
        if (isBusy()) {
            if (listener != null) listener.onProgress("Обновление уже загружается...", -1);
            return;
        }
        busy = true;
        busySinceMs = System.currentTimeMillis();
        lastStatusText = "";
        lastStatusAtMs = 0L;
        final Context appCtx = activity.getApplicationContext();

        new Thread(() -> {
            File tmpApk = new File(appCtx.getCacheDir(), "domru_update_" + System.currentTimeMillis() + ".apk");
            PackageInstaller.Session session = null;
            int sessionId = -1;
            try {
                cleanupCachedApks(appCtx);
                cleanupStaleSessions(appCtx);

                notifyProgress(listener, "Подключаюсь к GitHub...", 0);

                HttpURLConnection conn = openWithRedirects(apkUrl);
                int code = conn.getResponseCode();
                if (code != 200) {
                    conn.disconnect();
                    throw new Exception("Сервер вернул HTTP " + code);
                }

                long total = conn.getContentLengthLong();
                long downloaded = 0;
                int lastPct = -1;
                long lastUnknownNotifyBytes = 0;

                try (InputStream is = conn.getInputStream();
                     FileOutputStream fos = new FileOutputStream(tmpApk)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                        downloaded += n;
                        if (total > 0) {
                            int pct = (int) Math.min(100, (downloaded * 100L) / total);
                            if (pct != lastPct) {
                                lastPct = pct;
                                notifyProgress(listener, "Скачивание APK: " + pct + "% (" + (downloaded / 1024) + " КБ)", pct);
                            }
                        } else if (downloaded - lastUnknownNotifyBytes >= 65536L) {
                            lastUnknownNotifyBytes = downloaded;
                            notifyProgress(listener, "Скачивание APK: " + (downloaded / 1024) + " КБ...", -1);
                        }
                    }
                } finally {
                    conn.disconnect();
                }

                if (!tmpApk.exists() || tmpApk.length() < 10_000 || (total > 0 && tmpApk.length() != total)) {
                    throw new Exception("Файл обновления повреждён или скачался не полностью");
                }
                byte[] magic = new byte[4];
                try (FileInputStream fis = new FileInputStream(tmpApk)) {
                    if (fis.read(magic) != 4 || magic[0] != 'P' || magic[1] != 'K') {
                        throw new Exception("Загруженный файл не является APK");
                    }
                }

                notifyProgress(listener, "Подготовка установки...", 100);

                PackageInstaller pi = appCtx.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(appCtx.getPackageName());
                if (Build.VERSION.SDK_INT >= 31) {
                    params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
                }

                sessionId = pi.createSession(params);
                session = pi.openSession(sessionId);

                try (InputStream in = new FileInputStream(tmpApk);
                     OutputStream out = session.openWrite("base.apk", 0, tmpApk.length())) {
                    byte[] buf = new byte[32768];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                    session.fsync(out);
                }

                //noinspection ResultOfMethodCallIgnored
                tmpApk.delete();

                Intent cbIntent = new Intent(appCtx, UpdateInstallReceiver.class);
                cbIntent.setAction(ACTION_INSTALL_RESULT);
                int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 31) {
                    piFlags |= PendingIntent.FLAG_MUTABLE;
                }
                PendingIntent statusPi = PendingIntent.getBroadcast(appCtx, sessionId, cbIntent, piFlags);

                busySinceMs = System.currentTimeMillis();
                session.commit(statusPi.getIntentSender());
                session.close();
                session = null;

                if (listener != null) {
                    listener.onWaitingUserConfirm("📦 Подтвердите установку в системном окне...");
                }
            } catch (Exception e) {
                markIdle();
                try { if (session != null) session.abandon(); } catch (Exception ignored) {}
                if (sessionId >= 0) {
                    try { appCtx.getPackageManager().getPackageInstaller().abandonSession(sessionId); } catch (Exception ignored) {}
                }
                cleanupCachedApks(appCtx);
                String errMsg = "Ошибка обновления: " + e.getMessage();
                recordFinalStatus(false, errMsg);
                if (listener != null) {
                    listener.onError(errMsg);
                }
            }
        }, "InAppApkUpdater").start();
    }

    private static void notifyProgress(Listener l, String text, int pct) {
        if (l != null) l.onProgress(text, pct);
    }

    private static HttpURLConnection openWithRedirects(String urlStr) throws Exception {
        String current = urlStr;
        for (int hops = 0; hops < 6; hops++) {
            URL u = new URL(current);
            if (!"https".equalsIgnoreCase(u.getProtocol())) {
                throw new Exception("Небезопасный редирект (требуется HTTPS)");
            }
            HttpURLConnection c = (HttpURLConnection) u.openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(10000);
            c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", "DomruIntercomProAndroid/" + SettingsActivity.APP_VERSION);
            int code = c.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.isEmpty()) throw new Exception("Пустой редирект");
                URL next = new URL(u, loc);
                if (!"https".equalsIgnoreCase(next.getProtocol())) {
                    throw new Exception("Отклонён редирект на HTTP");
                }
                current = next.toString();
                continue;
            }
            return c;
        }
        throw new Exception("Слишком много редиректов при скачивании");
    }
}
