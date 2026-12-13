package com.ilysha44.domruintercom;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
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
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public final class MainActivity extends Activity {
    private TextView titleLbl, sipBadge, streamBadge;
    private SurfaceView surfaceView;
    private Button openBtn, courierBtn, muteBtn, hdBtn, liveBtn;
    private LinearLayout eventsBox;

    private FlvHardwarePlayer player;
    private boolean surfaceReady = false;
    private boolean lightStream = false;
    private long activeArchiveTs = -1L;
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
        hdr.setPadding(dp(14), dp(12), dp(14), dp(12));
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

        // Embedded Hardware Video Player (16:9 SurfaceView + Live/Archive badge)
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int playerH = Math.round((screenW - dp(24)) * 9f / 16f);
        FrameLayout playerWrap = new FrameLayout(this);
        playerWrap.setBackgroundColor(Color.parseColor("#050608"));
        LinearLayout.LayoutParams wrapLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, playerH);
        wrapLp.setMargins(dp(12), dp(10), dp(12), dp(8));

        surfaceView = new SurfaceView(this);
        playerWrap.addView(surfaceView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        streamBadge = new TextView(this);
        streamBadge.setText("◌ Подключение...");
        streamBadge.setTextColor(Color.parseColor("#fcd34d"));
        streamBadge.setTextSize(11);
        streamBadge.setTypeface(null, Typeface.BOLD);
        streamBadge.setBackground(box(Color.parseColor("#cc0f121a"), Color.parseColor("#232a3b"), 14));
        streamBadge.setPadding(dp(10), dp(4), dp(10), dp(4));
        FrameLayout.LayoutParams sbLp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        sbLp.gravity = Gravity.TOP | Gravity.START;
        sbLp.setMargins(dp(10), dp(10), 0, 0);
        playerWrap.addView(streamBadge, sbLp);
        root.addView(playerWrap, wrapLp);

        // Compact Controls Row: [Звук] [HD/SD] [● LIVE] [Курьер]
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(12), 0, dp(12), dp(10));

        muteBtn = smallBtn("🔊 Звук");
        muteBtn.setOnClickListener(v -> toggleMute());
        row.addView(muteBtn, rowLp(true));

        hdBtn = smallBtn("HD");
        hdBtn.setTextColor(Color.parseColor("#93c5fd"));
        hdBtn.setBackground(box(Color.parseColor("#112240"), Color.parseColor("#3b82f6"), 9));
        hdBtn.setOnClickListener(v -> toggleQuality());
        row.addView(hdBtn, rowLp(true));

        liveBtn = smallBtn("● LIVE");
        liveBtn.setTextColor(Color.parseColor("#fca5a5"));
        liveBtn.setBackground(box(Color.parseColor("#2b1218"), Color.parseColor("#ef4444"), 9));
        liveBtn.setOnClickListener(v -> startStream(-1L));
        row.addView(liveBtn, rowLp(true));

        courierBtn = smallBtn("Курьер");
        courierBtn.setOnClickListener(v -> toggleCourier());
        row.addView(courierBtn, rowLp(false));
        root.addView(row);

        // Hero Open Door button
        openBtn = new Button(this);
        openBtn.setText("ОТКРЫТЬ ДВЕРЬ");
        openBtn.setTextColor(Color.WHITE);
        openBtn.setTextSize(16);
        openBtn.setTypeface(null, Typeface.BOLD);
        openBtn.setAllCaps(false);
        openBtn.setBackground(box(Color.parseColor("#e11d48"), 0, 14));
        LinearLayout.LayoutParams openLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52));
        openLp.setMargins(dp(12), 0, dp(12), dp(10));
        openBtn.setOnClickListener(v -> triggerOpenDoor());
        root.addView(openBtn, openLp);

        // Events Header
        TextView evHdr = new TextView(this);
        evHdr.setText("Последние звонки (нажмите для просмотра архива 72ч)");
        evHdr.setTextColor(Color.parseColor("#94a3b8"));
        evHdr.setTextSize(11);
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

        player = new FlvHardwarePlayer(new FlvHardwarePlayer.Callback() {
            @Override
            public void onStateChanged(String stateText, boolean playing) {
                ui.post(() -> {
                    if (playing) {
                        if (activeArchiveTs > 0) {
                            SimpleDateFormat f = new SimpleDateFormat("dd MMM, HH:mm", new Locale("ru"));
                            streamBadge.setText("⏪ АРХИВ • " + f.format(new Date(activeArchiveTs * 1000L)));
                            streamBadge.setTextColor(Color.parseColor("#93c5fd"));
                        } else {
                            streamBadge.setText("● LIVE • " + (lightStream ? "SD" : "HD"));
                            streamBadge.setTextColor(Color.parseColor("#fca5a5"));
                        }
                    } else {
                        streamBadge.setText("◌ " + stateText);
                        streamBadge.setTextColor(Color.parseColor("#fcd34d"));
                    }
                });
            }

            @Override
            public void onVideoSize(int width, int height) {}
        });

        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                surfaceReady = true;
                player.setSurface(holder.getSurface());
                if (Prefs.isConfigured(MainActivity.this)) startStream(activeArchiveTs);
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                player.setSurface(holder.getSurface());
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                surfaceReady = false;
                player.stop();
                player.setSurface(null);
            }
        });

        requestPermissionsIfNeeded();
    }

    private Button smallBtn(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.parseColor("#f1f5f9"));
        b.setTextSize(11);
        b.setTypeface(null, Typeface.BOLD);
        b.setAllCaps(false);
        b.setPadding(dp(4), 0, dp(4), 0);
        b.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 9));
        return b;
    }

    private LinearLayout.LayoutParams rowLp(boolean rightGap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(38), 1f);
        if (rightGap) lp.rightMargin = dp(6);
        return lp;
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
        if (surfaceReady) startStream(activeArchiveTs);
        loadCallEvents();
    }

    @Override
    protected void onPause() {
        player.stop();
        try { unregisterReceiver(sipReceiver); } catch (Exception ignored) {}
        super.onPause();
    }

    private void startStream(long archiveTs) {
        activeArchiveTs = archiveTs;
        player.stop();
        streamBadge.setText(archiveTs > 0 ? "◌ Загрузка архива..." : "◌ Подключение LIVE...");
        streamBadge.setTextColor(Color.parseColor("#fcd34d"));
        new Thread(() -> {
            String url = DomruApi.getStreamUrl(this, archiveTs, lightStream);
            if (url != null && surfaceReady) {
                player.playUrl(url);
            } else {
                ui.post(() -> {
                    streamBadge.setText("✕ Поток недоступен");
                    streamBadge.setTextColor(Color.parseColor("#fb7185"));
                });
            }
        }, "StreamUrlFetch").start();
    }

    private void toggleMute() {
        boolean m = !player.isMuted();
        player.setMuted(m);
        muteBtn.setText(m ? "🔇 Тихо" : "🔊 Звук");
        muteBtn.setTextColor(Color.parseColor(m ? "#fb7185" : "#f1f5f9"));
    }

    private void toggleQuality() {
        lightStream = !lightStream;
        hdBtn.setText(lightStream ? "SD" : "HD");
        hdBtn.setTextColor(Color.parseColor(lightStream ? "#94a3b8" : "#93c5fd"));
        startStream(activeArchiveTs);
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

    private void triggerOpenDoor() {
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
            courierBtn.setText("Курьер ВКЛ");
            courierBtn.setTextColor(Color.parseColor("#f59e0b"));
            courierBtn.setBackground(box(Color.parseColor("#2c200b"), Color.parseColor("#f59e0b"), 9));
        } else {
            courierBtn.setText("Курьер");
            courierBtn.setTextColor(Color.parseColor("#f1f5f9"));
            courierBtn.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 9));
        }
    }

    private void loadCallEvents() {
        new Thread(() -> {
            List<DomruApi.CallEventItem> list = DomruApi.getCallEvents(this);
            SimpleDateFormat fmt = new SimpleDateFormat("dd MMM, HH:mm:ss", new Locale("ru"));
            long nowSec = System.currentTimeMillis() / 1000L;
            ui.post(() -> {
                eventsBox.removeAllViews();
                for (DomruApi.CallEventItem ev : list) {
                    boolean inArchive = (nowSec - ev.timestamp) <= 259200L;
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
                    tsLbl.setPadding(dp(10), 0, 0, 0);
                    card.addView(tsLbl, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

                    TextView tag = new TextView(this);
                    tag.setText(inArchive ? "▶ Архив" : ">72ч");
                    tag.setTextColor(Color.parseColor(inArchive ? "#93c5fd" : "#5d6a82"));
                    tag.setTextSize(11);
                    tag.setTypeface(null, Typeface.BOLD);
                    card.addView(tag);

                    if (inArchive) {
                        card.setOnClickListener(v -> startStream(Math.max(1L, ev.timestamp - 5L)));
                    }
                    eventsBox.addView(card, lp);
                }
            });
        }).start();
    }
}
