package com.ilysha44.domruintercom;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.widget.Toast;

/**
 * Receives PackageInstaller commit results:
 * - Launches system confirmation dialog when STATUS_PENDING_USER_ACTION is returned.
 * - Cleans up cached APKs and notifies UI on completion, cancellation, or error.
 */
public final class UpdateInstallReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1);
        String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    context.startActivity(confirm);
                } catch (Exception e) {
                    InAppUpdater.markIdle();
                    InAppUpdater.cleanupCachedApks(context);
                    broadcastUi(context, false, "Не удалось открыть окно установки: " + e.getMessage());
                }
            } else {
                InAppUpdater.markIdle();
                InAppUpdater.cleanupCachedApks(context);
            }
            return;
        }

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
        Intent i = new Intent(InAppUpdater.ACTION_UPDATE_PROGRESS);
        i.setPackage(ctx.getPackageName());
        i.putExtra("ok", ok);
        i.putExtra("text", text);
        ctx.sendBroadcast(i);
    }
}
