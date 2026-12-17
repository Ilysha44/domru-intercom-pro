package com.ilysha44.domruintercom;

import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Samsung One UI / Android Quick Settings Tile:
 * One-tap "Открыть подъезд" right from the notification shade (even without opening the app!).
 */
public final class DoorQuickTileService extends TileService {
    @Override
    public void onStartListening() {
        super.onStartListening();
        Tile t = getQsTile();
        if (t == null) return;
        boolean ready = Prefs.isConfigured(this);
        t.setState(ready ? Tile.STATE_INACTIVE : Tile.STATE_UNAVAILABLE);
        t.setLabel(ready ? "Открыть подъезд" : "Домофон (не настроен)");
        if (Build.VERSION.SDK_INT >= 29) {
            t.setSubtitle(ready ? Prefs.getLabel(this) : "Настройте в приложении");
        }
        t.setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher));
        t.updateTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (!Prefs.isConfigured(this)) return;
        Tile t = getQsTile();
        if (t != null) {
            t.setState(Tile.STATE_ACTIVE);
            t.setLabel("Открываю...");
            t.updateTile();
        }
        new Thread(() -> {
            boolean ok = DomruApi.openDoor(getApplicationContext());
            try {
                Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
                if (v != null && v.hasVibrator()) {
                    long[] pat = ok ? new long[]{0, 60, 70, 90} : new long[]{0, 180};
                    if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(pat, -1));
                    else v.vibrate(pat, -1);
                }
            } catch (Exception ignored) {}
            Tile tile = getQsTile();
            if (tile != null) {
                tile.setState(ok ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
                tile.setLabel(ok ? "✓ Открыто!" : "✕ Ошибка");
                tile.updateTile();
            }
            try { Thread.sleep(2200L); } catch (InterruptedException ignored) {}
            Tile reset = getQsTile();
            if (reset != null) {
                reset.setState(Tile.STATE_INACTIVE);
                reset.setLabel("Открыть подъезд");
                reset.updateTile();
            }
        }, "QuickTileOpen").start();
    }
}
