package com.ilysha44.domruintercom;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public final class MainActivity extends Activity {
    private TextView titleLbl, sipBadge;
    private ImageView cameraView;
    private Button openBtn, courierBtn;
    private LinearLayout eventsBox;
    private volatile boolean previewActive = false;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final BroadcastReceiver sipReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            updateSipBadge(intent.getBooleanExtra("registered", false));
        }
    };

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private GradientDrawable box(int bg, int stroke, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bg);
        gd.setCornerRadius(dp(radiusDp));
        if (stroke != 0) gd.setStroke(dp(1), stroke);
        return gd;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#090b10"));

        // Header
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setBackgroundColor(Color.parseColor("#0f121a"));
        hdr.setPadding(dp(14), dp(14), dp(14), dp(14));
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleLbl = new TextView(this);
        titleLbl.setText(Prefs.getLabel(this));
        titleLbl.setTextColor(Color.parseColor("#f1f5f9"));
        titleLbl.setTextSize(16);
        titleLbl.setTypeface(null, Typeface.BOLD);
        titleCol.addView(titleLbl);

        sipBadge = new TextView(this);
        sipBadge.setText("○ Подключение SIP...");
        sipBadge.setTextColor(Color.parseColor("#f59e0b"));
        sipBadge.setTextSize(11);
        sipBadge.setTypeface(null, Typeface.BOLD);
        titleCol.addView(sipBadge);

        hdr.addView(titleCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button settingsBtn = new Button(this);
        settingsBtn.setText("Настройки");
        settingsBtn.setTextColor(Color.parseColor("#f1f5f9"));
        settingsBtn.setTextSize(12);
        settingsBtn.setAllCaps(false);
        settingsBtn.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 9));
        settingsBtn.setPadding(dp(12), 0, dp(12), 0);
        settingsBtn.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        hdr.addView(settingsBtn, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)));
        root.addView(hdr);

        // Camera Viewport
        cameraView = new ImageView(this);
        cameraView.setBackgroundColor(Color.parseColor("#050608"));
        cameraView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams camLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(235));
        camLp.setMargins(dp(12), dp(10), dp(12), dp(10));
        root.addView(cameraView, camLp);

        // Quick action row (Stream in player + Courier Mode)
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(12), 0, dp(12), dp(10));

        Button streamBtn = new Button(this);
        streamBtn.setText("▶ Видеопоток (VLC)");
        streamBtn.setTextColor(Color.parseColor("#93c5fd"));
        streamBtn.setTextSize(12);
        streamBtn.setAllCaps(false);
        streamBtn.setBackground(box(Color.parseColor("#112240"), Color.parseColor("#3b82f6"), 10));
        streamBtn.setOnClickListener(v -> openExternalStream());
        LinearLayout.LayoutParams r1 = new LinearLayout.LayoutParams(0, dp(42), 1f);
        r1.rightMargin = dp(8);
        row.addView(streamBtn, r1);

        courierBtn = new Button(this);
        courierBtn.setText("Курьер 15м");
        courierBtn.setTextColor(Color.parseColor("#f1f5f9"));
        courierBtn.setTextSize(12);
        courierBtn.setAllCaps(false);
        courierBtn.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 10));
        courierBtn.setOnClickListener(v -> toggleCourier());
        row.addView(courierBtn, new LinearLayout.LayoutParams(0, dp(42), 1f));
        root.addView(row);

        // Hero Open Door button
        openBtn = new Button(this);
        openBtn.setText("ОТКРЫТЬ ДВЕРЬ");
        openBtn.setTextColor(Color.WHITE);
        openBtn.setTextSize(16);
        openBtn.setTypeface(null, Typeface.BOLD);
        openBtn.setAllCaps(false);
        openBtn.setBackground(box(Color.parseColor("#e11d48"), 0, 14));
        LinearLayout.LayoutParams openLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(54));
        openLp.setMargins(dp(12), 0, dp(12), dp(12));
        openBtn.setOnClickListener(v -> triggerOpenDoor());
        root.addView(openBtn, openLp);

        // Events Header
        TextView evHdr = new TextView(this);
        evHdr.setText("Последние звонки");
        evHdr.setTextColor(Color.parseColor("#94a3b8"));
        evHdr.setTextSize(12);
        evHdr.setTypeface(null, Typeface.BOLD);
        evHdr.setPadding(dp(14), dp(2), dp(14), dp(6));
        root.addView(evHdr);

        // Scrollable Call Events
        ScrollView sv = new ScrollView(this);
        eventsBox = new LinearLayout(this);
        eventsBox.setOrientation(LinearLayout.VERTICAL);
        eventsBox.setPadding(dp(12), 0, dp(12), dp(14));
        sv.addView(eventsBox);
        root.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        requestPermissionsIfNeeded();
    }

    private void requestPermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 10);
            }
        }
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
            }
        } catch (Exception ignored) {}
    }

    @Override
    protected void onResume() {
        super.onResume();
        titleLbl.setText(Prefs.getLabel(this));
        updateCourierBtn();
        updateSipBadge(SipForegroundService.isSipRegistered());

        IntentFilter f = new IntentFilter(SipForegroundService.ACTION_SIP_STATUS);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(sipReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(sipReceiver, f);

        if (!Prefs.isConfigured(this)) {
            startActivity(new Intent(this, SettingsActivity.class));
            return;
        }
        SipForegroundService.startOrRefresh(this);
        startCameraRefreshLoop();
        loadCallEvents();
    }

    @Override
    protected void onPause() {
        previewActive = false;
        try { unregisterReceiver(sipReceiver); } catch (Exception ignored) {}
        super.onPause();
    }

    private void updateSipBadge(boolean online) {
        ui.post(() -> {
            if (online) {
                sipBadge.setText("● SIP онлайн • Мгновенный вызов");
                sipBadge.setTextColor(Color.parseColor("#10b981"));
            } else {
                sipBadge.setText("○ Подключение SIP...");
                sipBadge.setTextColor(Color.parseColor("#f59e0b"));
            }
        });
    }

    private void startCameraRefreshLoop() {
        if (previewActive) return;
        previewActive = true;
        new Thread(() -> {
            while (previewActive) {
                byte[] jpg = DomruApi.getLiveSnapshot(this);
                if (jpg != null && previewActive) {
                    Bitmap bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
                    if (bmp != null) ui.post(() -> cameraView.setImageBitmap(bmp));
                }
                try { Thread.sleep(750); } catch (InterruptedException ignored) {}
            }
        }, "MainSnapLoop").start();
    }

    private void triggerOpenDoor() {
        // Also immediately kill any active ring/vibration!
        SipForegroundService.stopAllRingingNow(this);
        openBtn.setEnabled(false);
        openBtn.setText("Открываю...");
        openBtn.setBackground(box(Color.parseColor("#10b981"), 0, 14));
        new Thread(() -> {
            boolean ok = DomruApi.openDoor(this);
            ui.post(() -> {
                openBtn.setText(ok ? "✓ ДВЕРЬ ОТКРЫТА" : "Ошибка открытия");
                ui.postDelayed(() -> {
                    openBtn.setEnabled(true);
                    openBtn.setText("ОТКРЫТЬ ДВЕРЬ");
                    openBtn.setBackground(box(Color.parseColor("#e11d48"), 0, 14));
                }, 2200);
            });
        }).start();
    }

    private void toggleCourier() {
        long cur = Prefs.getCourierUntil(this);
        if (cur > System.currentTimeMillis()) {
            Prefs.setCourierUntil(this, 0L);
            Toast.makeText(this, "Режим курьера выключен", Toast.LENGTH_SHORT).show();
        } else {
            Prefs.setCourierUntil(this, System.currentTimeMillis() + 15 * 60_000L);
            Toast.makeText(this, "Режим курьера включён на 15 мин", Toast.LENGTH_SHORT).show();
        }
        updateCourierBtn();
    }

    private void updateCourierBtn() {
        boolean on = Prefs.getCourierUntil(this) > System.currentTimeMillis();
        if (on) {
            courierBtn.setText("Курьер: ВКЛ");
            courierBtn.setTextColor(Color.parseColor("#f59e0b"));
            courierBtn.setBackground(box(Color.parseColor("#2c200b"), Color.parseColor("#f59e0b"), 10));
        } else {
            courierBtn.setText("Курьер 15м");
            courierBtn.setTextColor(Color.parseColor("#f1f5f9"));
            courierBtn.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 10));
        }
    }

    private void openExternalStream() {
        Toast.makeText(this, "Получаю HD-поток...", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String url = DomruApi.getLiveStreamUrl(this);
            ui.post(() -> {
                if (url == null) {
                    Toast.makeText(this, "Не удалось получить URL видео", Toast.LENGTH_SHORT).show();
                    return;
                }
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(Uri.parse(url), "video/*");
                    startActivity(i);
                } catch (Exception e) {
                    Toast.makeText(this, "Установите VLC для просмотра потока", Toast.LENGTH_LONG).show();
                }
            });
        }).start();
    }

    private void loadCallEvents() {
        new Thread(() -> {
            List<DomruApi.CallEventItem> list = DomruApi.getCallEvents(this);
            SimpleDateFormat fmt = new SimpleDateFormat("dd MMM, HH:mm:ss", new Locale("ru"));
            ui.post(() -> {
                eventsBox.removeAllViews();
                for (DomruApi.CallEventItem ev : list) {
                    LinearLayout card = new LinearLayout(this);
                    card.setOrientation(LinearLayout.HORIZONTAL);
                    card.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 10));
                    card.setPadding(dp(12), dp(10), dp(12), dp(10));
                    card.setGravity(Gravity.CENTER_VERTICAL);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    lp.bottomMargin = dp(6);

                    TextView badge = new TextView(this);
                    badge.setText(ev.missed ? "Пропущен" : "Принят");
                    badge.setTextColor(Color.parseColor(ev.missed ? "#fb7185" : "#34d399"));
                    badge.setBackground(box(Color.parseColor(ev.missed ? "#35131f" : "#0d2b22"), 0, 6));
                    badge.setPadding(dp(8), dp(3), dp(8), dp(3));
                    badge.setTextSize(11);
                    badge.setTypeface(null, Typeface.BOLD);
                    card.addView(badge);

                    TextView tsLbl = new TextView(this);
                    tsLbl.setText(fmt.format(new Date(ev.timestamp * 1000L)));
                    tsLbl.setTextColor(Color.parseColor("#f1f5f9"));
                    tsLbl.setTextSize(13);
                    tsLbl.setTypeface(null, Typeface.BOLD);
                    tsLbl.setPadding(dp(12), 0, 0, 0);
                    card.addView(tsLbl);

                    eventsBox.addView(card, lp);
                }
            });
        }).start();
    }
}
