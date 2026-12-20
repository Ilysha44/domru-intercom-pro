package com.ilysha44.domruintercom;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.widget.Toast;

/**
 * Receives PackageInstaller commit results:
 * - Launches system confirmation dialog AND posts a fallback tap-to-install notification (survives Android 10-14 BAL!).
 * - Persists final status in InAppUpdater so Activities resuming from onPause() always update their UI!
 */
public final class UpdateInstallReceiver extends BroadcastReceiver {
    private static final int NOTIF_INSTALL_ID = 404;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1);
        String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                // Always post a fallback notification in case Android 10-14 BAL silently drops startActivity()!
                try {
                    PendingIntent pi = PendingIntent.getActivity(
                        context, NOTIF_INSTALL_ID, confirm,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                    );
                    Notification n = new Notification.Builder(context, SipForegroundService.CH_CALL)
                        .setSmallIcon(R.mipmap.ic_launcher)
                        .setContentTitle("Обновление готово к установке")
                        .setContentText("Нажмите, чтобы установить новую версию Дом.ру Интерком Pro")
                        .setAutoCancel(true)
                        .setContentIntent(pi)
                        .build();
                    NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm != null) nm.notify(NOTIF_INSTALL_ID, n);
                } catch (Exception ignored) {}

                try {
                    context.startActivity(confirm);
                } catch (Exception e) {
                    InAppUpdater.markIdle();
                    InAppUpdater.cleanupCachedApks(context);
                    broadcastUi(context, false, "Нажмите уведомление в шторке для установки обновления");
                }
            } else {
                InAppUpdater.markIdle();
                InAppUpdater.cleanupCachedApks(context);
            }
            return;
        }

        // Cancel fallback install notification once finished/aborted
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_INSTALL_ID);
        } catch (Exception ignored) {}

        InAppUpdater.markIdle();
        InAppUpdater.cleanupCachedApks(context);

        if (status == PackageInstaller.STATUS_SUCCESS) {
            Toast.makeText(context, "✓ Обновление успешно установлено!", Toast.LENGTH_LONG).show();
            broadcastUi(context, true, "✓ Обновление установлено, временный файл удалён");
        } else if (status == PackageInstaller.STATUS_FAILURE_ABORTED) {
            broadcastUi(context, false, "Установка отменена (временный файл удалён)");
        } else {
            String err = (msg != null && !msg.isEmpty()) ? msg : ("код " + status);
            broadcastUi(context, false, "Не удалось установить: " + err);
        }
    }

    private static void broadcastUi(Context ctx, boolean ok, String text) {
        InAppUpdater.recordFinalStatus(ok, text);
        Intent i = new Intent(InAppUpdater.ACTION_UPDATE_PROGRESS);
        i.setPackage(ctx.getPackageName());
        i.putExtra("ok", ok);
        i.putExtra("text", text);
        ctx.sendBroadcast(i);
    }
}
