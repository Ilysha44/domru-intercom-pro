package com.ilysha44.domruintercom;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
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
import java.util.List;

/**
 * In-app APK downloader & installer using Android's native PackageInstaller Session API.
 * - Downloads into private app cacheDir (never clutters public Downloads folder).
 * - Streams into a PackageInstaller session and immediately deletes the temporary APK file.
 * - Cleans up any leftover cache APKs on launch and after install completion/cancellation.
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

    public static boolean isBusy() {
        return busy;
    }

    public static void markIdle() {
        busy = false;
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
        if (!canInstallPackages(activity)) {
            openUnknownSourcesSettings(activity);
            if (listener != null) {
                listener.onError("Разрешите «Установку неизвестных приложений» для Дом.ру Интерком Pro и нажмите ещё раз");
            }
            return;
        }
        if (busy) {
            if (listener != null) listener.onProgress("Обновление уже загружается...", -1);
            return;
        }
        busy = true;
        final Context appCtx = activity.getApplicationContext();

        new Thread(() -> {
            File tmpApk = new File(appCtx.getCacheDir(), "domru_update_" + System.currentTimeMillis() + ".apk");
            PackageInstaller.Session session = null;
            int sessionId = -1;
            try {
                cleanupCachedApks(appCtx);
                cleanupStaleSessions(appCtx);

                notifyProgress(listener, "Подключаюсь к GitHub...", 0);

                // Follow HTTP redirects manually too (GitHub -> objects.githubusercontent.com)
                HttpURLConnection conn = openWithRedirects(apkUrl);
                int code = conn.getResponseCode();
                if (code != 200) {
                    conn.disconnect();
                    throw new Exception("Сервер вернул HTTP " + code);
                }

                long total = conn.getContentLengthLong();
                long downloaded = 0;
                int lastPct = -1;

                try (InputStream is = conn.getInputStream();
                     FileOutputStream fos = new FileOutputStream(tmpApk)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                        downloaded += n;
                        int pct = (total > 0) ? (int) Math.min(100, (downloaded * 100L) / total) : -1;
                        if (pct != lastPct) {
                            lastPct = pct;
                            String kb = (downloaded / 1024) + " КБ";
                            String msg = (pct >= 0)
                                ? ("Скачивание APK: " + pct + "% (" + kb + ")")
                                : ("Скачивание APK: " + kb + "...");
                            notifyProgress(listener, msg, pct);
                        }
                    }
                } finally {
                    conn.disconnect();
                }

                // Sanity check: valid APK is a ZIP archive starting with PK\x03\x04
                if (!tmpApk.exists() || tmpApk.length() < 10_000) {
                    throw new Exception("Файл обновления повреждён или слишком мал");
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

                // Delete temp APK immediately — PackageInstaller now holds its own staged copy!
                //noinspection ResultOfMethodCallIgnored
                tmpApk.delete();

                Intent cbIntent = new Intent(appCtx, UpdateInstallReceiver.class);
                cbIntent.setAction(ACTION_INSTALL_RESULT);
                int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 31) {
                    piFlags |= PendingIntent.FLAG_MUTABLE;
                }
                PendingIntent statusPi = PendingIntent.getBroadcast(appCtx, sessionId, cbIntent, piFlags);

                session.commit(statusPi.getIntentSender());
                session.close();
                session = null;

                if (listener != null) {
                    listener.onWaitingUserConfirm("📦 Подтвердите установку в системном окне...");
                }
            } catch (Exception e) {
                busy = false;
                try { if (session != null) session.abandon(); } catch (Exception ignored) {}
                if (sessionId >= 0) {
                    try { appCtx.getPackageManager().getPackageInstaller().abandonSession(sessionId); } catch (Exception ignored) {}
                }
                cleanupCachedApks(appCtx);
                if (listener != null) {
                    listener.onError("Ошибка обновления: " + e.getMessage());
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
                current = new URL(u, loc).toString();
                continue;
            }
            return c;
        }
        throw new Exception("Слишком много редиректов при скачивании");
    }
}
