package com.ilysha44.domruintercom;

import android.app.Activity;
import android.app.KeyguardManager;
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
    private TextView statusLbl;
    private Button openBtn;
    private FlvHardwarePlayer player;
    private volatile boolean active = true;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final BroadcastReceiver endReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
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

        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            if (km != null) km.requestDismissKeyguard(this, null);
        } else {
            getWindow().addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                    | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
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

        TextView title = new TextView(this);
        title.setText(Prefs.getLabel(this));
        title.setTextColor(Color.parseColor("#f1f5f9"));
        title.setTextSize(22);
        title.setTypeface(null, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(12), 0, dp(4));
        root.addView(title);

        statusLbl = new TextView(this);
        statusLbl.setText("Подключаю живое видео...");
        statusLbl.setTextColor(Color.parseColor("#94a3b8"));
        statusLbl.setTextSize(14);
        statusLbl.setGravity(Gravity.CENTER);
        statusLbl.setPadding(0, 0, 0, dp(16));
        root.addView(statusLbl);

        // Live hardware H.264 16:9 SurfaceView right on the lockscreen!
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int playerH = Math.round((screenW - dp(32)) * 9f / 16f);
        FrameLayout vidWrap = new FrameLayout(this);
        vidWrap.setBackgroundColor(Color.parseColor("#050608"));
        SurfaceView sv = new SurfaceView(this);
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
                if (active) {
                    ui.post(() -> statusLbl.setText(playing ? "● Прямой эфир с подъезда" : stateText));
                }
            }
            @Override
            public void onVideoSize(int width, int height) {}
        });
        player.setMuted(true); // Muted while phone is ringing so audio doesn't clash

        sv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                player.setSurface(holder.getSurface());
                new Thread(() -> {
                    String url = DomruApi.getStreamUrl(IncomingCallActivity.this, -1L, false);
                    if (url != null && active) player.playUrl(url);
                }, "CallVidStart").start();
            }
            @Override
            public void surfaceChanged(SurfaceHolder holder, int f, int w, int h) { player.setSurface(holder.getSurface()); }
            @Override
            public void surfaceDestroyed(SurfaceHolder holder) { player.stop(); player.setSurface(null); }
        });

        openBtn.setOnClickListener(v -> {
            // 0ms INSTANT stop of vibration + ringtone + SIP call BEFORE HTTP even finishes!
            active = false;
            SipForegroundService.stopAllRingingNow(this);
            openBtn.setEnabled(false);
            openBtn.setText("Открываю...");
            statusLbl.setText("Вибрация остановлена, открываю дверь...");
            new Thread(() -> {
                boolean ok = DomruApi.openDoor(this);
                ui.post(() -> {
                    openBtn.setText(ok ? "✓ ДВЕРЬ ОТКРЫТА" : "Ошибка открытия");
                    statusLbl.setText(ok ? "Замок открыт!" : "Не удалось открыть");
                    ui.postDelayed(this::finish, 1000);
                });
            }).start();
        });

        declineBtn.setOnClickListener(v -> {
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
    protected void onDestroy() {
        active = false;
        if (player != null) player.stop();
        try { unregisterReceiver(endReceiver); } catch (Exception ignored) {}
        super.onDestroy();
    }
}
