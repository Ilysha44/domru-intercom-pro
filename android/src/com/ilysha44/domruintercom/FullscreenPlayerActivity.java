package com.ilysha44.domruintercom;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

public final class FullscreenPlayerActivity extends Activity {
    public static final String EXTRA_ARCHIVE_TS = "archive_ts";
    public static final String EXTRA_LIGHT_STREAM = "light_stream";
    public static final String EXTRA_MUTED = "muted";

    private static final int SEEK_MAX = 1000;

    private TextureView textureView;
    private Surface videoSurface;
    private ZoomableVideoHelper zoomHelper;
    private LinearLayout topHud, bottomHud;
    private TextView statusPill, zoomPill, leftTimeLbl, centerTimeLbl, rightTimeLbl;
    private Button hdBtn, muteBtn, openBtn, speedBtn, liveBtn;
    private Button win1hBtn, win6hBtn, win24hBtn, winAllBtn;
    private SeekBar seekBar;

    private FlvHardwarePlayer player;
    private final AtomicInteger streamReqGen = new AtomicInteger(0);
    private volatile boolean surfaceReady = false;
    private volatile boolean resumed = false;
    private boolean hudVisible = true;
    private boolean isDragging = false;
    private volatile boolean isPlaying = false;

    private boolean lightStream = false;
    private boolean muted = false;
    private long activeArchiveTs = -1L; // -1 == LIVE
    private long currentPlayTs = -1L;
    private float speed = 1.0f;

    private long quotaSeconds = 259200L; // refreshed from API & Prefs
    private long selectedWindowSec = 3600L; // default 1h view; clamped to quota

    private long openConfirmDeadline = 0L;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat fmtFull = new SimpleDateFormat("dd MMM, HH:mm:ss", new Locale("ru"));
    private final SimpleDateFormat fmtShort = new SimpleDateFormat("dd MMM HH:mm", new Locale("ru"));

    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            onOneSecondTick();
            ui.postDelayed(this, 1000L);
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
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        applyImmersiveUi();

        Intent in = getIntent();
        activeArchiveTs = in.getLongExtra(EXTRA_ARCHIVE_TS, -1L);
        currentPlayTs = activeArchiveTs;
        lightStream = in.getBooleanExtra(EXTRA_LIGHT_STREAM, Prefs.isLightStream(this));
        muted = in.getBooleanExtra(EXTRA_MUTED, false);
        quotaSeconds = Math.max(300L, Prefs.getQuotaSeconds(this));

        if (activeArchiveTs > 0) {
            long now = System.currentTimeMillis() / 1000L;
            long age = Math.max(0L, now - activeArchiveTs);
            if (age > 24 * 3600L) selectedWindowSec = quotaSeconds;
            else if (age > 6 * 3600L) selectedWindowSec = 24 * 3600L;
            else if (age > 3600L) selectedWindowSec = 6 * 3600L;
            else selectedWindowSec = 3600L;
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.setClipChildren(true);

        textureView = new TextureView(this);
        FrameLayout.LayoutParams svLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        svLp.gravity = Gravity.CENTER;
        root.addView(textureView, svLp);

        zoomPill = new TextView(this);
        zoomPill.setText("🔍 1.0x • 2× тап сброс");
        zoomPill.setTextColor(Color.parseColor("#93c5fd"));
        zoomPill.setTextSize(11);
        zoomPill.setTypeface(null, Typeface.BOLD);
        zoomPill.setBackground(box(Color.parseColor("#cc090b10"), Color.parseColor("#3b82f6"), 12));
        zoomPill.setPadding(dp(10), dp(4), dp(10), dp(4));
        zoomPill.setVisibility(View.GONE);
        FrameLayout.LayoutParams zpLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        zpLp.gravity = Gravity.TOP | Gravity.END;
        zpLp.setMargins(0, dp(58), dp(14), 0);
        root.addView(zoomPill, zpLp);

        // Pinch-to-zoom (1x..5x), pan, double-tap reset, single-tap HUD toggle
        zoomHelper = new ZoomableVideoHelper(this, textureView, new ZoomableVideoHelper.Listener() {
            @Override
            public void onZoomChanged(float scale) {
                if (scale > 1.05f) {
                    zoomPill.setText(String.format(Locale.US, "🔍 %.1fx • 2× тап сброс", scale));
                    zoomPill.setVisibility(View.VISIBLE);
                } else {
                    zoomPill.setVisibility(View.GONE);
                }
            }
            @Override
            public void onSingleTap() {
                toggleHud();
            }
        });
        textureView.setOnTouchListener(zoomHelper);

        // --- TOP HUD ---
        topHud = new LinearLayout(this);
        topHud.setOrientation(LinearLayout.HORIZONTAL);
        topHud.setGravity(Gravity.CENTER_VERTICAL);
        topHud.setBackgroundColor(Color.parseColor("#cc090b10"));
        topHud.setPadding(dp(14), dp(8), dp(14), dp(8));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);

        TextView camName = new TextView(this);
        camName.setText(Prefs.getLabel(this));
        camName.setTextColor(Color.parseColor("#f1f5f9"));
        camName.setTextSize(14);
        camName.setTypeface(null, Typeface.BOLD);
        camName.setSingleLine(true);
        titleCol.addView(camName);

        statusPill = new TextView(this);
        statusPill.setText("◌ Подключение...");
        statusPill.setTextColor(Color.parseColor("#fcd34d"));
        statusPill.setTextSize(11);
        statusPill.setTypeface(null, Typeface.BOLD);
        titleCol.addView(statusPill);

        topHud.addView(titleCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        hdBtn = hudBtn(lightStream ? "SD" : "HD", "#112240", "#3b82f6", "#93c5fd");
        hdBtn.setOnClickListener(v -> toggleQuality());
        topHud.addView(hdBtn, hudBtnLp(true));

        muteBtn = hudBtn(muted ? "🔇" : "🔊", "#161b26", "#232a3b", muted ? "#fb7185" : "#f1f5f9");
        muteBtn.setOnClickListener(v -> toggleMute());
        topHud.addView(muteBtn, hudBtnLp(true));

        openBtn = hudBtn("🔓 Открыть", "#e11d48", null, "#ffffff");
        openBtn.setOnClickListener(v -> triggerOpenDoor());
        topHud.addView(openBtn, hudBtnLp(true));

        Button closeBtn = hudBtn("✕", "#1e2536", "#2c364d", "#f1f5f9");
        closeBtn.setOnClickListener(v -> finishWithResult());
        topHud.addView(closeBtn, hudBtnLp(false));

        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        topLp.gravity = Gravity.TOP;
        root.addView(topHud, topLp);

        // --- BOTTOM HUD (Quota-Clamped Archive Timeline) ---
        bottomHud = new LinearLayout(this);
        bottomHud.setOrientation(LinearLayout.VERTICAL);
        bottomHud.setBackgroundColor(Color.parseColor("#d9090b10"));
        bottomHud.setPadding(dp(16), dp(8), dp(16), dp(10));

        // Time bounds & live scrubbing label
        LinearLayout timeRow = new LinearLayout(this);
        timeRow.setOrientation(LinearLayout.HORIZONTAL);
        timeRow.setGravity(Gravity.CENTER_VERTICAL);

        leftTimeLbl = new TextView(this);
        leftTimeLbl.setTextColor(Color.parseColor("#94a3b8"));
        leftTimeLbl.setTextSize(11);
        timeRow.addView(leftTimeLbl, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        centerTimeLbl = new TextView(this);
        centerTimeLbl.setTextColor(Color.parseColor("#f1f5f9"));
        centerTimeLbl.setTextSize(12);
        centerTimeLbl.setTypeface(null, Typeface.BOLD);
        centerTimeLbl.setGravity(Gravity.CENTER);
        timeRow.addView(centerTimeLbl, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f));

        rightTimeLbl = new TextView(this);
        rightTimeLbl.setText("Сейчас");
        rightTimeLbl.setTextColor(Color.parseColor("#fca5a5"));
        rightTimeLbl.setTextSize(11);
        rightTimeLbl.setTypeface(null, Typeface.BOLD);
        rightTimeLbl.setGravity(Gravity.END);
        timeRow.addView(rightTimeLbl, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        bottomHud.addView(timeRow);

        // SeekBar strictly clamped to [now - effectiveWindow, now] inside real quota
        seekBar = new SeekBar(this);
        seekBar.setMax(SEEK_MAX);
        seekBar.setProgress(SEEK_MAX);
        if (seekBar.getProgressDrawable() != null) {
            seekBar.getProgressDrawable().setColorFilter(Color.parseColor("#3b82f6"), PorterDuff.Mode.SRC_IN);
        }
        if (seekBar.getThumb() != null) {
            seekBar.getThumb().setColorFilter(Color.parseColor("#93c5fd"), PorterDuff.Mode.SRC_IN);
        }
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sbLp.topMargin = dp(4);
        sbLp.bottomMargin = dp(4);
        bottomHud.addView(seekBar, sbLp);

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (!fromUser) return;
                long nowSec = System.currentTimeMillis() / 1000L;
                long target = progressToTs(progress, nowSec);
                if (nowSec - target <= 25L) {
                    centerTimeLbl.setText("● LIVE (Сейчас)");
                    centerTimeLbl.setTextColor(Color.parseColor("#fca5a5"));
                } else {
                    centerTimeLbl.setText("⏪ " + fmtFull.format(new Date(target * 1000L)));
                    centerTimeLbl.setTextColor(Color.parseColor("#93c5fd"));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
                isDragging = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                isDragging = false;
                long nowSec = System.currentTimeMillis() / 1000L;
                long target = progressToTs(sb.getProgress(), nowSec);
                if (nowSec - target <= 25L) {
                    seekToLive();
                } else {
                    seekToArchive(target);
                }
            }
        });

        // Bottom controls row: zoom windows on left, step/speed/LIVE on right
        LinearLayout ctrlRow = new LinearLayout(this);
        ctrlRow.setOrientation(LinearLayout.HORIZONTAL);
        ctrlRow.setGravity(Gravity.CENTER_VERTICAL);

        win1hBtn = miniBtn("1ч");
        win1hBtn.setOnClickListener(v -> setWindow(3600L));
        ctrlRow.addView(win1hBtn, miniLp(true));

        win6hBtn = miniBtn("6ч");
        win6hBtn.setOnClickListener(v -> setWindow(6 * 3600L));
        ctrlRow.addView(win6hBtn, miniLp(true));

        win24hBtn = miniBtn("24ч");
        win24hBtn.setOnClickListener(v -> setWindow(24 * 3600L));
        ctrlRow.addView(win24hBtn, miniLp(true));

        winAllBtn = miniBtn(formatQuotaLabel(quotaSeconds));
        winAllBtn.setOnClickListener(v -> setWindow(quotaSeconds));
        ctrlRow.addView(winAllBtn, miniLp(true));

        View spacer = new View(this);
        ctrlRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        Button back1m = miniBtn("-1м");
        back1m.setOnClickListener(v -> stepArchive(-60L));
        ctrlRow.addView(back1m, miniLp(true));

        Button back15 = miniBtn("-15с");
        back15.setOnClickListener(v -> stepArchive(-15L));
        ctrlRow.addView(back15, miniLp(true));

        Button fwd15 = miniBtn("+15с");
        fwd15.setOnClickListener(v -> stepArchive(15L));
        ctrlRow.addView(fwd15, miniLp(true));

        speedBtn = miniBtn("1x");
        speedBtn.setOnClickListener(v -> cycleSpeed());
        ctrlRow.addView(speedBtn, miniLp(true));

        liveBtn = miniBtn("● LIVE");
        liveBtn.setOnClickListener(v -> seekToLive());
        ctrlRow.addView(liveBtn, miniLp(false));

        bottomHud.addView(ctrlRow);

        FrameLayout.LayoutParams botLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        botLp.gravity = Gravity.BOTTOM;
        root.addView(bottomHud, botLp);

        setContentView(root);

        player = new FlvHardwarePlayer(new FlvHardwarePlayer.Callback() {
            @Override
            public void onStateChanged(String stateText, boolean playing) {
                isPlaying = playing;
                ui.post(() -> updateStatusBadge(stateText, playing));
            }

            @Override
            public void onVideoSize(int width, int height) {
                ui.post(() -> fitSurfaceAspect(width, height));
            }
        });
        player.setMuted(muted);

        textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                surfaceReady = true;
                videoSurface = new Surface(surface);
                player.setSurface(videoSurface);
                if (resumed) startStream();
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {}

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                surfaceReady = false;
                streamReqGen.incrementAndGet();
                player.stopAndWait(350L);
                player.setSurface(null);
                if (videoSurface != null) {
                    videoSurface.release();
                    videoSurface = null;
                }
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture surface) {}
        });

        refreshQuotaAsync();
        refreshTimelineUi();
    }

    private Button hudBtn(String text, String bgHex, String strokeHex, String fgHex) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.parseColor(fgHex));
        b.setTextSize(12);
        b.setTypeface(null, Typeface.BOLD);
        b.setAllCaps(false);
        b.setPadding(dp(11), 0, dp(11), 0);
        b.setMinimumWidth(0);
        b.setMinWidth(0);
        int stroke = (strokeHex == null || strokeHex.isEmpty()) ? 0 : Color.parseColor(strokeHex);
        b.setBackground(box(Color.parseColor(bgHex), stroke, 8));
        return b;
    }

    private LinearLayout.LayoutParams hudBtnLp(boolean rightGap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34));
        if (rightGap) lp.rightMargin = dp(6);
        return lp;
    }

    private Button miniBtn(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.parseColor("#f1f5f9"));
        b.setTextSize(11);
        b.setTypeface(null, Typeface.BOLD);
        b.setAllCaps(false);
        b.setPadding(dp(9), 0, dp(9), 0);
        b.setMinimumWidth(0);
        b.setMinWidth(0);
        b.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 7));
        return b;
    }

    private LinearLayout.LayoutParams miniLp(boolean rightGap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32));
        if (rightGap) lp.rightMargin = dp(5);
        return lp;
    }

    private void applyImmersiveUi() {
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        );
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersiveUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        applyImmersiveUi();
        ui.removeCallbacks(tickRunnable);
        ui.postDelayed(tickRunnable, 1000L);
        if (surfaceReady) startStream();
    }

    @Override
    protected void onPause() {
        resumed = false;
        streamReqGen.incrementAndGet();
        ui.removeCallbacks(tickRunnable);
        player.stop();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        streamReqGen.incrementAndGet();
        ui.removeCallbacksAndMessages(null);
        player.stop();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        finishWithResult();
    }

    private void finishWithResult() {
        Intent res = new Intent();
        res.putExtra(EXTRA_ARCHIVE_TS, activeArchiveTs > 0 ? currentPlayTs : -1L);
        res.putExtra(EXTRA_LIGHT_STREAM, lightStream);
        res.putExtra(EXTRA_MUTED, muted);
        setResult(RESULT_OK, res);
        finish();
    }

    private void fitSurfaceAspect(int videoW, int videoH) {
        if (videoW <= 0 || videoH <= 0) return;
        View parent = (View) textureView.getParent();
        if (parent == null || parent.getWidth() <= 0 || parent.getHeight() <= 0) return;
        int pw = parent.getWidth();
        int ph = parent.getHeight();
        float vRatio = (float) videoW / (float) videoH;
        float pRatio = (float) pw / (float) ph;
        int targetW, targetH;
        if (vRatio > pRatio) {
            targetW = pw;
            targetH = Math.round(pw / vRatio);
        } else {
            targetH = ph;
            targetW = Math.round(ph * vRatio);
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(targetW, targetH);
        lp.gravity = Gravity.CENTER;
        textureView.setLayoutParams(lp);
    }

    private void toggleHud() {
        hudVisible = !hudVisible;
        int vis = hudVisible ? View.VISIBLE : View.GONE;
        topHud.setVisibility(vis);
        bottomHud.setVisibility(vis);
    }

    private long maxAllowedRetentionSec() {
        return Math.max(300L, quotaSeconds - 60L);
    }

    private long effectiveWindowSec() {
        return Math.min(Math.max(300L, selectedWindowSec), maxAllowedRetentionSec());
    }

    private long hardMinTs(long nowSec) {
        return nowSec - maxAllowedRetentionSec();
    }

    private long progressToTs(int progress, long nowSec) {
        long win = effectiveWindowSec();
        long minTs = Math.max(nowSec - win, hardMinTs(nowSec));
        long span = Math.max(1L, nowSec - minTs);
        long ts = minTs + Math.round((progress / (double) SEEK_MAX) * span);
        return Math.max(hardMinTs(nowSec), Math.min(nowSec, ts));
    }

    private int tsToProgress(long ts, long nowSec) {
        if (ts <= 0) return SEEK_MAX;
        long win = effectiveWindowSec();
        long minTs = Math.max(nowSec - win, hardMinTs(nowSec));
        long span = Math.max(1L, nowSec - minTs);
        long clamped = Math.max(minTs, Math.min(nowSec, ts));
        return (int) Math.round(((clamped - minTs) / (double) span) * SEEK_MAX);
    }

    private String formatQuotaLabel(long qSec) {
        long hrs = Math.max(1L, Math.round(qSec / 3600.0));
        if (hrs >= 48 && hrs % 24 == 0) return "Весь (" + (hrs / 24) + "д)";
        return "Весь (" + hrs + "ч)";
    }

    private void refreshQuotaAsync() {
        new Thread(() -> {
            long q = DomruApi.fetchQuotaSeconds(this);
            if (q >= 300L) {
                Prefs.updateActiveQuota(this, q);
                ui.post(() -> {
                    quotaSeconds = q;
                    winAllBtn.setText(formatQuotaLabel(q));
                    if (selectedWindowSec > maxAllowedRetentionSec()) {
                        selectedWindowSec = maxAllowedRetentionSec();
                    }
                    refreshTimelineUi();
                });
            }
        }, "FsQuotaFetch").start();
    }

    private void setWindow(long reqWindowSec) {
        selectedWindowSec = Math.min(reqWindowSec, maxAllowedRetentionSec());
        refreshTimelineUi();
    }

    private void seekToLive() {
        activeArchiveTs = -1L;
        currentPlayTs = -1L;
        speed = 1.0f;
        startStream();
        refreshTimelineUi();
    }

    private void seekToArchive(long targetTs) {
        long nowSec = System.currentTimeMillis() / 1000L;
        long minAllowed = hardMinTs(nowSec);
        long clamped = Math.max(minAllowed, Math.min(nowSec - 10L, targetTs));
        if (nowSec - clamped <= 8L) {
            seekToLive();
            return;
        }
        activeArchiveTs = clamped;
        currentPlayTs = clamped;
        // Expand window automatically if user stepped past current zoom window
        long age = nowSec - clamped;
        if (age > effectiveWindowSec()) {
            selectedWindowSec = Math.min(maxAllowedRetentionSec(), Math.max(age + 300L, selectedWindowSec));
        }
        startStream();
        refreshTimelineUi();
    }

    private void stepArchive(long deltaSec) {
        long nowSec = System.currentTimeMillis() / 1000L;
        long base = (activeArchiveTs > 0 && currentPlayTs > 0) ? currentPlayTs : nowSec;
        long target = base + deltaSec;
        if (target >= nowSec - 5L) {
            seekToLive();
        } else {
            seekToArchive(target);
        }
    }

    private void cycleSpeed() {
        if (activeArchiveTs <= 0) {
            // If in LIVE, stepping speed doesn't apply; jump back 30s or keep 1x
            speed = 1.0f;
            refreshTimelineUi();
            return;
        }
        if (speed < 1.5f) speed = 2.0f;
        else if (speed < 3.0f) speed = 4.0f;
        else speed = 1.0f;
        activeArchiveTs = Math.max(hardMinTs(System.currentTimeMillis() / 1000L), currentPlayTs);
        startStream();
        refreshTimelineUi();
    }

    private void toggleMute() {
        muted = !muted;
        player.setMuted(muted);
        muteBtn.setText(muted ? "🔇" : "🔊");
        muteBtn.setTextColor(Color.parseColor(muted ? "#fb7185" : "#f1f5f9"));
    }

    private void toggleQuality() {
        lightStream = !lightStream;
        Prefs.setLightStream(this, lightStream);
        hdBtn.setText(lightStream ? "SD" : "HD");
        hdBtn.setTextColor(Color.parseColor(lightStream ? "#94a3b8" : "#93c5fd"));
        if (activeArchiveTs > 0 && currentPlayTs > 0) activeArchiveTs = currentPlayTs;
        startStream();
    }

    private void triggerOpenDoor() {
        long nowMs = System.currentTimeMillis();
        if (Prefs.isConfirmOpen(this) && nowMs > openConfirmDeadline) {
            openConfirmDeadline = nowMs + 3200L;
            openBtn.setText("Точно?");
            openBtn.setBackground(box(Color.parseColor("#d97706"), 0, 8));
            ui.postDelayed(() -> {
                if (System.currentTimeMillis() >= openConfirmDeadline && openBtn.isEnabled()) {
                    openBtn.setText("🔓 Открыть");
                    openBtn.setBackground(box(Color.parseColor("#e11d48"), 0, 8));
                }
            }, 3300L);
            return;
        }
        openConfirmDeadline = 0L;
        SipForegroundService.stopAllRingingNow(this);
        openBtn.setEnabled(false);
        openBtn.setText("Открываю...");
        openBtn.setBackground(box(Color.parseColor("#10b981"), 0, 8));
        new Thread(() -> {
            boolean ok = DomruApi.openDoor(this);
            ui.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                openBtn.setText(ok ? "✓ Открыто" : "Ошибка");
                openBtn.setBackground(box(Color.parseColor(ok ? "#10b981" : "#e11d48"), 0, 8));
                ui.postDelayed(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    openBtn.setEnabled(true);
                    openBtn.setText("🔓 Открыть");
                    openBtn.setBackground(box(Color.parseColor("#e11d48"), 0, 8));
                }, 2000L);
            });
        }, "FsOpenDoor").start();
    }

    private void startStream() {
        final int gen = streamReqGen.incrementAndGet();
        player.stop();
        isPlaying = false;
        long reqTs = activeArchiveTs;
        float reqSpeed = reqTs > 0 ? speed : 1.0f;
        updateStatusBadge(reqTs > 0 ? "Загрузка архива..." : "Подключение LIVE...", false);
        new Thread(() -> {
            String url = DomruApi.getStreamUrl(this, reqTs, lightStream, reqSpeed);
            if (gen != streamReqGen.get() || !surfaceReady || !resumed || isFinishing() || isDestroyed()) {
                return;
            }
            if (url != null) {
                player.playUrl(url);
            } else {
                ui.post(() -> {
                    if (gen != streamReqGen.get() || isFinishing() || isDestroyed()) return;
                    statusPill.setText("✕ Поток недоступен");
                    statusPill.setTextColor(Color.parseColor("#fb7185"));
                });
            }
        }, "FsStreamFetch").start();
    }

    private void updateStatusBadge(String stateText, boolean playing) {
        if (playing) {
            if (activeArchiveTs > 0 && currentPlayTs > 0) {
                String spd = (speed == 1.0f) ? "1x" : (Math.round(speed) + "x");
                statusPill.setText("⏪ АРХИВ • " + fmtFull.format(new Date(currentPlayTs * 1000L)) + " • " + spd);
                statusPill.setTextColor(Color.parseColor("#93c5fd"));
            } else {
                statusPill.setText("● LIVE • " + (lightStream ? "SD" : "HD"));
                statusPill.setTextColor(Color.parseColor("#fca5a5"));
            }
        } else {
            statusPill.setText("◌ " + stateText);
            statusPill.setTextColor(Color.parseColor("#fcd34d"));
        }
    }

    private void onOneSecondTick() {
        long nowSec = System.currentTimeMillis() / 1000L;
        if (activeArchiveTs > 0 && currentPlayTs > 0 && isPlaying) {
            currentPlayTs += Math.max(1L, Math.round(speed));
            if (currentPlayTs >= nowSec - 3L) {
                seekToLive();
                return;
            }
            updateStatusBadge("", true);
        }
        if (!isDragging) {
            refreshTimelineUi();
        }
    }

    private void refreshTimelineUi() {
        long nowSec = System.currentTimeMillis() / 1000L;
        long win = effectiveWindowSec();
        long minTs = Math.max(nowSec - win, hardMinTs(nowSec));
        long maxHrs = Math.max(1L, Math.round(quotaSeconds / 3600.0));

        leftTimeLbl.setText(fmtShort.format(new Date(minTs * 1000L)) + " (лимит " + maxHrs + "ч)");
        if (!isDragging) {
            if (activeArchiveTs > 0 && currentPlayTs > 0) {
                seekBar.setProgress(tsToProgress(currentPlayTs, nowSec));
                centerTimeLbl.setText("⏪ " + fmtFull.format(new Date(currentPlayTs * 1000L)));
                centerTimeLbl.setTextColor(Color.parseColor("#93c5fd"));
            } else {
                seekBar.setProgress(SEEK_MAX);
                centerTimeLbl.setText("● LIVE (Сейчас)");
                centerTimeLbl.setTextColor(Color.parseColor("#fca5a5"));
            }
        }

        // Style zoom pills (disable windows larger than quota except "Весь")
        long maxRet = maxAllowedRetentionSec();
        boolean has6h = quotaSeconds >= 6 * 3600L;
        boolean has24h = quotaSeconds >= 24 * 3600L;
        styleWinBtn(win1hBtn, Math.abs(win - Math.min(3600L, maxRet)) < 60L && selectedWindowSec <= 3600L, true);
        styleWinBtn(win6hBtn, selectedWindowSec == 6 * 3600L && has6h, has6h);
        styleWinBtn(win24hBtn, selectedWindowSec == 24 * 3600L && has24h, has24h);
        styleWinBtn(winAllBtn, selectedWindowSec >= maxRet - 60L, true);

        // Speed & LIVE button highlight
        String spdTxt = (speed == 1.0f) ? "1x" : (Math.round(speed) + "x");
        speedBtn.setText(spdTxt);
        speedBtn.setAlpha(activeArchiveTs > 0 ? 1.0f : 0.45f);
        if (activeArchiveTs <= 0) {
            liveBtn.setTextColor(Color.parseColor("#fca5a5"));
            liveBtn.setBackground(box(Color.parseColor("#3a121b"), Color.parseColor("#ef4444"), 7));
        } else {
            liveBtn.setTextColor(Color.parseColor("#f1f5f9"));
            liveBtn.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 7));
        }
    }

    private void styleWinBtn(Button b, boolean active, boolean available) {
        b.setEnabled(available);
        b.setAlpha(available ? 1.0f : 0.35f);
        if (active) {
            b.setTextColor(Color.parseColor("#93c5fd"));
            b.setBackground(box(Color.parseColor("#112240"), Color.parseColor("#3b82f6"), 7));
        } else {
            b.setTextColor(Color.parseColor("#cbd5e1"));
            b.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 7));
        }
    }
}
