package com.ilysha44.domruintercom;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class IncomingCallActivity extends Activity {
    private TextView statusLbl, titleLbl;
    private Button openBtn;
    private SurfaceView sv;
    private FlvHardwarePlayer player;
    private volatile boolean active = true;
    private volatile boolean openingDoor = false;
    private volatile boolean surfaceReady = false;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final BroadcastReceiver endReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            // Do NOT auto-close while our own "Открываю..." HTTP request is in flight!
            if (openingDoor) return;
            if (!isFinishing()) finish();
        }
    };

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private GradientDrawable pill(int bg, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bg);
        gd.setCornerRadius(dp(radiusDp));
        return gd;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Always keep screen on during an incoming call; show over lockscreen WITHOUT forcing PIN prompt!
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            );
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#090b10"));
        root.setPadding(dp(16), dp(28), dp(16), dp(28));

        TextView badge = new TextView(this);
        badge.setText("● ВХОДЯЩИЙ ЗВОНОК");
        badge.setTextColor(Color.parseColor("#fca5a5"));
        badge.setTextSize(12);
        badge.setTypeface(null, Typeface.BOLD);
        badge.setBackground(pill(Color.parseColor("#2b1218"), 20));
        badge.setPadding(dp(14), dp(6), dp(14), dp(6));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        badgeLp.gravity = Gravity.CENTER_HORIZONTAL;
        root.addView(badge, badgeLp);

        titleLbl = new TextView(this);
        titleLbl.setText(Prefs.getLabel(this));
        titleLbl.setTextColor(Color.parseColor("#f1f5f9"));
        titleLbl.setTextSize(22);
        titleLbl.setTypeface(null, Typeface.BOLD);
        titleLbl.setGravity(Gravity.CENTER);
        titleLbl.setPadding(0, dp(12), 0, dp(4));
        root.addView(titleLbl);

        statusLbl = new TextView(this);
        statusLbl.setText("Подключаю живое видео...");
        statusLbl.setTextColor(Color.parseColor("#94a3b8"));
        statusLbl.setTextSize(14);
        statusLbl.setGravity(Gravity.CENTER);
        statusLbl.setPadding(0, 0, 0, dp(16));
        root.addView(statusLbl);

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int playerH = Math.round((screenW - dp(32)) * 9f / 16f);
        FrameLayout vidWrap = new FrameLayout(this);
        vidWrap.setBackgroundColor(Color.parseColor("#050608"));
        sv = new SurfaceView(this);
        vidWrap.addView(sv, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout spacerTop = new LinearLayout(this);
        spacerTop.setGravity(Gravity.CENTER);
        spacerTop.addView(vidWrap, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, playerH));
        root.addView(spacerTop, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        openBtn = new Button(this);
        openBtn.setText("ОТКРЫТЬ ДВЕРЬ");
        openBtn.setTextColor(Color.WHITE);
        openBtn.setTextSize(17);
        openBtn.setTypeface(null, Typeface.BOLD);
        openBtn.setBackground(pill(Color.parseColor("#10b981"), 16));
        openBtn.setAllCaps(false);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(60));
        btnLp.topMargin = dp(18);
        btnLp.bottomMargin = dp(12);
        root.addView(openBtn, btnLp);

        Button declineBtn = new Button(this);
        declineBtn.setText("Отклонить и выключить звонок");
        declineBtn.setTextColor(Color.parseColor("#fda4af"));
        declineBtn.setTextSize(14);
        declineBtn.setTypeface(null, Typeface.BOLD);
        declineBtn.setBackground(pill(Color.parseColor("#2b1218"), 14));
        declineBtn.setAllCaps(false);
        root.addView(declineBtn, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(50)));

        player = new FlvHardwarePlayer(new FlvHardwarePlayer.Callback() {
            @Override
            public void onStateChanged(String stateText, boolean playing) {
                if (active && !openingDoor) {
                    ui.post(() -> {
                        if (!isFinishing() && !openingDoor) {
                            statusLbl.setText(playing ? "● Прямой эфир с подъезда" : stateText);
                        }
                    });
                }
            }
            @Override
            public void onVideoSize(int width, int height) {}
        });
        player.setMuted(true);

        sv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                surfaceReady = true;
                player.setSurface(holder.getSurface());
                startLivePreviewAsync();
            }
            @Override
            public void surfaceChanged(SurfaceHolder holder, int f, int w, int h) {
                player.setSurface(holder.getSurface());
            }
            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                surfaceReady = false;
                player.stopAndWait(300L);
                player.setSurface(null);
            }
        });

        openBtn.setOnClickListener(v -> {
            // Set openingDoor BEFORE stopAllRingingNow so endReceiver doesn't kill us prematurely!
            openingDoor = true;
            active = false;
            SipForegroundService.stopAllRingingNow(this);
            openBtn.setEnabled(false);
            openBtn.setText("Открываю...");
            openBtn.setBackground(pill(Color.parseColor("#059669"), 16));
            statusLbl.setText("Вибрация остановлена, открываю дверь...");
            new Thread(() -> {
                boolean ok = DomruApi.openDoorFast(this);
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (ok) {
                        openBtn.setText("✓ ДВЕРЬ ОТКРЫТА");
                        openBtn.setBackground(pill(Color.parseColor("#10b981"), 16));
                        statusLbl.setText("Замок открыт!");
                        ui.postDelayed(() -> {
                            if (!isFinishing()) finish();
                        }, 1000L);
                    } else {
                        openingDoor = false;
                        openBtn.setEnabled(true);
                        openBtn.setText("↻ Повторить открытие");
                        openBtn.setBackground(pill(Color.parseColor("#e11d48"), 16));
                        statusLbl.setText("✕ Не удалось открыть — нажмите ещё раз");
                    }
                });
            }, "CallOpenDoor").start();
        });

        declineBtn.setOnClickListener(v -> {
            openingDoor = false;
            active = false;
            SipForegroundService.stopAllRingingNow(this);
            finish();
        });

        setContentView(root);

        IntentFilter f = new IntentFilter(SipForegroundService.ACTION_RING_ENDED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(endReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(endReceiver, f);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        ui.removeCallbacksAndMessages(null);
        active = true;
        openingDoor = false;
        titleLbl.setText(Prefs.getLabel(this));
        statusLbl.setText("Подключаю живое видео...");
        openBtn.setEnabled(true);
        openBtn.setText("ОТКРЫТЬ ДВЕРЬ");
        openBtn.setBackground(pill(Color.parseColor("#10b981"), 16));
        if (surfaceReady) startLivePreviewAsync();
    }

    private void startLivePreviewAsync() {
        new Thread(() -> {
            String url = DomruApi.getStreamUrl(IncomingCallActivity.this, -1L, false);
            if (!active) return;
            if (url != null) {
                player.playUrl(url);
            } else {
                ui.post(() -> {
                    if (active && !openingDoor && !isFinishing()) {
                        statusLbl.setText("Видео недоступно (можно открыть дверь)");
                    }
                });
            }
        }, "CallVidStart").start();
    }

    @Override
    protected void onDestroy() {
        active = false;
        openingDoor = false;
        ui.removeCallbacksAndMessages(null);
        if (player != null) player.stopAndWait(300L);
        try { unregisterReceiver(endReceiver); } catch (Exception ignored) {}
        super.onDestroy();
    }
}
