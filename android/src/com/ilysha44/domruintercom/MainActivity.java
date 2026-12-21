package com.ilysha44.domruintercom;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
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
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

public final class MainActivity extends Activity {
    private static final int REQ_FULLSCREEN = 44;
    private static boolean checkedUpdatesThisLaunch = false;

    private TextView titleLbl, sipBadge, streamBadge, zoomBadge, evHdr, updateBanner, proxBanner;
    private TextureView textureView;
    private Surface videoSurface;
    private ZoomableVideoHelper zoomHelper;
    private Button openBtn, courierBtn, muteBtn, hdBtn, liveBtn, fsBtn;
    private LinearLayout eventsBox, titleCol;

    private FlvHardwarePlayer player;
    private final AtomicInteger streamReqGen = new AtomicInteger(0);
    private volatile boolean surfaceReady = false;
    private volatile boolean resumed = false;
    private boolean feedbackPromptScheduled = false;
    private boolean lightStream = false;
    private long activeArchiveTs = -1L;
    private long openConfirmDeadline = 0L;
    private String lastAccountId = "";
    private String pendingUpdateUrl = "";
    private float appliedUiScale = 1.0f;
    private String appliedThemeId = "obsidian";
    private UiKit.Theme theme;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final BroadcastReceiver sipReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (InAppUpdater.ACTION_UPDATE_PROGRESS.equals(intent.getAction())) {
                String txt = intent.getStringExtra("text");
                boolean ok = intent.getBooleanExtra("ok", false);
                if (txt != null && updateBanner != null) {
                    updateBanner.setText(txt);
                    updateBanner.setTextColor(Color.parseColor(ok ? "#34d399" : "#fcd34d"));
                    updateBanner.setVisibility(View.VISIBLE);
                }
            } else if (SipForegroundService.ACTION_PROX_STATUS.equals(intent.getAction())) {
                updateProxBanner(
                    intent.getStringExtra("status"),
                    intent.getBooleanExtra("in_zone", false)
                );
            } else {
                updateSipBadge(intent.getBooleanExtra("registered", false));
            }
        }
    };

    private int dp(int v) { return UiKit.dp(this, v); }
    private float sp(float v) { return UiKit.sp(this, v); }

    private GradientDrawable box(int bg, int stroke, int radiusDp) {
        return UiKit.box(this, bg, stroke, radiusDp);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Clean up any temporary APK left over after an in-app self-update (only when idle!)
        if (!InAppUpdater.isBusy()) {
            InAppUpdater.cleanupCachedApks(this);
            InAppUpdater.cleanupStaleSessions(this);
        }

        appliedUiScale = Prefs.getUiScale(this);
        appliedThemeId = Prefs.getThemeId(this);
        theme = UiKit.theme(this);
        lightStream = Prefs.isLightStream(this);
        lastAccountId = Prefs.getActiveAccount(this).id;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor(theme.bg));

        // Header
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setBackgroundColor(Color.parseColor(theme.surface));
        hdr.setPadding(dp(12), dp(10), dp(12), dp(10));
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setBackground(UiKit.boxHex(this, theme.inputBg, theme.border, 11));
        titleCol.setPadding(dp(11), dp(7), dp(11), dp(7));
        titleCol.setOnClickListener(v -> showAccountSwitcher());

        titleLbl = new TextView(this);
        titleLbl.setText(Prefs.getLabel(this) + " ▾");
        titleLbl.setTextColor(Color.parseColor(theme.text));
        titleLbl.setTextSize(sp(15));
        titleLbl.setTypeface(null, Typeface.BOLD);
        titleLbl.setSingleLine(true);
        titleCol.addView(titleLbl);

        sipBadge = new TextView(this);
        sipBadge.setText("○ Подключение SIP...");
        sipBadge.setTextColor(Color.parseColor("#f59e0b"));
        sipBadge.setTextSize(sp(10.5f));
        sipBadge.setTypeface(null, Typeface.BOLD);
        titleCol.addView(sipBadge);

        LinearLayout.LayoutParams tcLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tcLp.rightMargin = dp(8);
        hdr.addView(titleCol, tcLp);

        Button settingsBtn = new Button(this);
        settingsBtn.setText("⚙ Настройки");
        settingsBtn.setTextColor(Color.parseColor(theme.text));
        settingsBtn.setTextSize(sp(12));
        settingsBtn.setTypeface(null, Typeface.BOLD);
        settingsBtn.setAllCaps(false);
        settingsBtn.setBackground(UiKit.boxHex(this, theme.inputBg, theme.border, 10));
        settingsBtn.setPadding(dp(12), 0, dp(12), 0);
        settingsBtn.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        hdr.addView(settingsBtn, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)));
        root.addView(hdr);

        // Optional Startup Update Banner
        updateBanner = new TextView(this);
        updateBanner.setTextColor(Color.parseColor("#93c5fd"));
        updateBanner.setTextSize(sp(12));
        updateBanner.setTypeface(null, Typeface.BOLD);
        updateBanner.setGravity(Gravity.CENTER);
        updateBanner.setBackgroundColor(Color.parseColor("#112240"));
        updateBanner.setPadding(dp(12), dp(7), dp(12), dp(7));
        updateBanner.setVisibility(View.GONE);
        updateBanner.setOnClickListener(v -> {
            if (!pendingUpdateUrl.isEmpty() && !InAppUpdater.isBusy()) {
                InAppUpdater.downloadAndInstall(this, pendingUpdateUrl, new InAppUpdater.Listener() {
                    @Override
                    public void onProgress(String text, int percent) {
                        ui.post(() -> {
                            updateBanner.setText("⬇ " + text);
                            updateBanner.setTextColor(Color.parseColor("#93c5fd"));
                        });
                    }
                    @Override
                    public void onWaitingUserConfirm(String text) {
                        ui.post(() -> {
                            updateBanner.setText(text);
                            updateBanner.setTextColor(Color.parseColor("#34d399"));
                        });
                    }
                    @Override
                    public void onError(String errText) {
                        ui.post(() -> {
                            updateBanner.setText("⚠ " + errText + " (нажмите снова)");
                            updateBanner.setTextColor(Color.parseColor("#fb7185"));
                        });
                    }
                });
            }
        });
        root.addView(updateBanner, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // Optional Experimental Proximity + Gyro Live Strip
        proxBanner = new TextView(this);
        proxBanner.setTextColor(Color.parseColor("#93c5fd"));
        proxBanner.setTextSize(sp(11));
        proxBanner.setTypeface(null, Typeface.BOLD);
        proxBanner.setGravity(Gravity.CENTER);
        proxBanner.setBackgroundColor(Color.parseColor("#0c1829"));
        proxBanner.setPadding(dp(12), dp(6), dp(12), dp(6));
        proxBanner.setVisibility(View.GONE);
        proxBanner.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        root.addView(proxBanner, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // Embedded Hardware Video Player (16:9 Zoomable TextureView + Live/Archive badge + Fullscreen button)
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int playerH = Math.round((screenW - dp(24)) * 9f / 16f);
        FrameLayout playerWrap = new FrameLayout(this);
        playerWrap.setBackgroundColor(Color.parseColor("#050608"));
        playerWrap.setClipChildren(true);
        playerWrap.setClipToPadding(true);
        LinearLayout.LayoutParams wrapLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, playerH);
        wrapLp.setMargins(dp(12), dp(10), dp(12), dp(8));

        textureView = new TextureView(this);
        playerWrap.addView(textureView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        streamBadge = new TextView(this);
        streamBadge.setText("◌ Подключение...");
        streamBadge.setTextColor(Color.parseColor("#fcd34d"));
        streamBadge.setTextSize(sp(11));
        streamBadge.setTypeface(null, Typeface.BOLD);
        streamBadge.setBackground(box(Color.parseColor("#cc0f121a"), Color.parseColor("#232a3b"), 14));
        streamBadge.setPadding(dp(10), dp(4), dp(10), dp(4));
        FrameLayout.LayoutParams sbLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        sbLp.gravity = Gravity.TOP | Gravity.START;
        sbLp.setMargins(dp(10), dp(10), 0, 0);
        playerWrap.addView(streamBadge, sbLp);

        zoomBadge = new TextView(this);
        zoomBadge.setText("🔍 1.0x • 2× тап сброс");
        zoomBadge.setTextColor(Color.parseColor("#93c5fd"));
        zoomBadge.setTextSize(sp(10.5f));
        zoomBadge.setTypeface(null, Typeface.BOLD);
        zoomBadge.setBackground(box(Color.parseColor("#cc0f121a"), Color.parseColor("#3b82f6"), 12));
        zoomBadge.setPadding(dp(9), dp(4), dp(9), dp(4));
        zoomBadge.setVisibility(View.GONE);
        FrameLayout.LayoutParams zbLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        zbLp.gravity = Gravity.TOP | Gravity.END;
        zbLp.setMargins(0, dp(10), dp(10), 0);
        playerWrap.addView(zoomBadge, zbLp);

        zoomHelper = new ZoomableVideoHelper(this, textureView, new ZoomableVideoHelper.Listener() {
            @Override
            public void onZoomChanged(float scale) {
                if (scale > 1.05f) {
                    zoomBadge.setText(String.format(Locale.US, "🔍 %.1fx • 2× тап", scale));
                    zoomBadge.setVisibility(View.VISIBLE);
                } else {
                    zoomBadge.setVisibility(View.GONE);
                }
            }
            @Override public void onSingleTap() {}
        });
        textureView.setOnTouchListener(zoomHelper);

        fsBtn = new Button(this);
        fsBtn.setText("⛶ Архив / Экран");
        fsBtn.setTextColor(Color.parseColor("#f1f5f9"));
        fsBtn.setTextSize(sp(11));
        fsBtn.setTypeface(null, Typeface.BOLD);
        fsBtn.setAllCaps(false);
        fsBtn.setPadding(dp(10), 0, dp(10), 0);
        fsBtn.setMinimumWidth(0);
        fsBtn.setMinWidth(0);
        fsBtn.setBackground(box(Color.parseColor("#cc161b26"), Color.parseColor("#3b82f6"), 10));
        fsBtn.setOnClickListener(v -> openFullscreenPlayer());
        FrameLayout.LayoutParams fsLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, dp(32));
        fsLp.gravity = Gravity.BOTTOM | Gravity.END;
        fsLp.setMargins(0, 0, dp(10), dp(10));
        playerWrap.addView(fsBtn, fsLp);

        root.addView(playerWrap, wrapLp);

        // Compact Controls Row: [Звук] [HD/SD] [● LIVE] [Курьер]
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(12), 0, dp(12), dp(10));

        muteBtn = smallBtn("🔊 Звук");
        muteBtn.setOnClickListener(v -> toggleMute());
        row.addView(muteBtn, rowLp(true));

        hdBtn = smallBtn(lightStream ? "SD" : "HD");
        hdBtn.setTextColor(Color.parseColor(lightStream ? theme.textSub : theme.accentText));
        hdBtn.setBackground(UiKit.boxHex(this, theme.accentBg, theme.accent, 9));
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
        openBtn.setTextSize(sp(16));
        openBtn.setTypeface(null, Typeface.BOLD);
        openBtn.setAllCaps(false);
        openBtn.setBackground(box(Color.parseColor("#e11d48"), 0, 14));
        LinearLayout.LayoutParams openLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52));
        openLp.setMargins(dp(12), 0, dp(12), dp(10));
        openBtn.setOnClickListener(v -> triggerOpenDoor());
        root.addView(openBtn, openLp);

        // Events Header
        evHdr = new TextView(this);
        evHdr.setText("Последние звонки (нажмите для просмотра архива)");
        evHdr.setTextColor(Color.parseColor("#94a3b8"));
        evHdr.setTextSize(sp(11));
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

        textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                surfaceReady = true;
                videoSurface = new Surface(surface);
                player.setSurface(videoSurface);
                if (resumed && Prefs.isConfigured(MainActivity.this)) startStream(activeArchiveTs);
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

        requestPermissionsIfNeeded();
    }

    private Button smallBtn(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.parseColor(theme.text));
        b.setTextSize(sp(11));
        b.setTypeface(null, Typeface.BOLD);
        b.setAllCaps(false);
        b.setPadding(dp(4), 0, dp(4), 0);
        b.setBackground(UiKit.boxHex(this, theme.inputBg, theme.border, 9));
        return b;
    }

    private LinearLayout.LayoutParams rowLp(boolean rightGap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(38), 1f);
        if (rightGap) lp.rightMargin = dp(6);
        return lp;
    }

    private void requestPermissionsIfNeeded() {
        boolean askedNotif = false;
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 10);
                askedNotif = true;
            }
        }
        // Avoid colliding with POST_NOTIFICATIONS or first-run SettingsActivity launch
        if (!askedNotif && Prefs.isConfigured(this)) {
            try {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    i.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                }
            } catch (Exception ignored) {}
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FULLSCREEN && resultCode == RESULT_OK && data != null) {
            activeArchiveTs = data.getLongExtra(FullscreenPlayerActivity.EXTRA_ARCHIVE_TS, -1L);
            lightStream = data.getBooleanExtra(FullscreenPlayerActivity.EXTRA_LIGHT_STREAM, lightStream);
            boolean m = data.getBooleanExtra(FullscreenPlayerActivity.EXTRA_MUTED, player.isMuted());
            player.setMuted(m);
            muteBtn.setText(m ? "🔇 Тихо" : "🔊 Звук");
            muteBtn.setTextColor(Color.parseColor(m ? "#e11d48" : theme.text));
            hdBtn.setText(lightStream ? "SD" : "HD");
            hdBtn.setTextColor(Color.parseColor(lightStream ? theme.textSub : theme.accentText));
        }
    }

    private void openFullscreenPlayer() {
        if (!Prefs.isConfigured(this)) return;
        player.stop();
        Intent i = new Intent(this, FullscreenPlayerActivity.class);
        i.putExtra(FullscreenPlayerActivity.EXTRA_ARCHIVE_TS, activeArchiveTs);
        i.putExtra(FullscreenPlayerActivity.EXTRA_LIGHT_STREAM, lightStream);
        i.putExtra(FullscreenPlayerActivity.EXTRA_MUTED, player.isMuted());
        startActivityForResult(i, REQ_FULLSCREEN);
    }

    private void refreshHeaderTitle() {
        String lbl = Prefs.getLabel(this);
        titleLbl.setText("🏠 " + lbl + " ▾");
    }

    private void showAccountSwitcher() {
        UiKit.showAccountPickerDialog(this, new UiKit.AccountPickListener() {
            @Override
            public void onAccountSelected(Prefs.Account sel) {
                Prefs.setActiveAccountId(MainActivity.this, sel.id);
                lastAccountId = sel.id;
                activeArchiveTs = -1L;
                refreshHeaderTitle();
                streamReqGen.incrementAndGet();
                player.stop();
                SipForegroundService.startOrRefresh(MainActivity.this);
                if (surfaceReady && sel.isReady()) {
                    startStream(-1L);
                } else {
                    streamBadge.setText("○ Не настроен");
                    streamBadge.setTextColor(Color.parseColor("#f59e0b"));
                }
                loadCallEvents();
                syncQuotaAsync();
            }

            @Override
            public void onAddNewRequested() {
                Intent i = new Intent(MainActivity.this, SettingsActivity.class);
                i.putExtra(SettingsActivity.EXTRA_ADD_ACCOUNT, true);
                startActivity(i);
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (Math.abs(Prefs.getUiScale(this) - appliedUiScale) > 0.01f
                || !Prefs.getThemeId(this).equals(appliedThemeId)) {
            recreate();
            return;
        }
        String curAccId = Prefs.getActiveAccount(this).id;
        if (!curAccId.equals(lastAccountId)) {
            lastAccountId = curAccId;
            activeArchiveTs = -1L;
        }
        lightStream = Prefs.isLightStream(this);
        hdBtn.setText(lightStream ? "SD" : "HD");
        hdBtn.setTextColor(Color.parseColor(lightStream ? theme.textSub : theme.accentText));

        refreshHeaderTitle();
        updateCourierBtn();
        updateSipBadge(SipForegroundService.isSipRegistered());
        updateProxBanner(SipForegroundService.getLastProxStatus(), SipForegroundService.isLastProxInZone());

        if (!InAppUpdater.isBusy()) {
            String recentUpd = InAppUpdater.getRecentStatusText();
            if (!recentUpd.isEmpty() && updateBanner != null && updateBanner.getVisibility() == View.VISIBLE) {
                updateBanner.setText(recentUpd);
                updateBanner.setTextColor(Color.parseColor(InAppUpdater.isRecentStatusOk() ? "#34d399" : "#fcd34d"));
            }
        }

        IntentFilter f = new IntentFilter();
        f.addAction(SipForegroundService.ACTION_SIP_STATUS);
        f.addAction(SipForegroundService.ACTION_PROX_STATUS);
        f.addAction(InAppUpdater.ACTION_UPDATE_PROGRESS);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(sipReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(sipReceiver, f);

        if (!Prefs.isConfigured(this)) {
            startActivity(new Intent(this, SettingsActivity.class));
            return;
        }
        SipForegroundService.ensureRunning(this);
        if (surfaceReady) startStream(activeArchiveTs);
        syncQuotaAsync();
        loadCallEvents();
        checkUpdatesQuietlyOnStart();
        scheduleFeedbackPromptIfNeeded();
    }

    private void scheduleFeedbackPromptIfNeeded() {
        if (feedbackPromptScheduled || !Prefs.isConfigured(this)) return;
        if (FeedbackDialog.SURVEY_VERSION.equals(Prefs.getFeedbackSurveySeenVersion(this))) return;
        feedbackPromptScheduled = true;
        ui.postDelayed(() -> {
            if (!resumed || isFinishing() || isDestroyed() || !Prefs.isConfigured(this)) {
                feedbackPromptScheduled = false;
                return;
            }
            if (FeedbackDialog.SURVEY_VERSION.equals(Prefs.getFeedbackSurveySeenVersion(this))) return;
            FeedbackDialog.show(this, true);
        }, 2800L);
    }

    @Override
    protected void onPause() {
        resumed = false;
        streamReqGen.incrementAndGet();
        player.stop();
        try { unregisterReceiver(sipReceiver); } catch (Exception ignored) {}
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        streamReqGen.incrementAndGet();
        ui.removeCallbacksAndMessages(null);
        player.stop();
        super.onDestroy();
    }

    private void syncQuotaAsync() {
        new Thread(() -> {
            long q = DomruApi.fetchQuotaSeconds(this);
            if (q >= 300L) {
                Prefs.updateActiveQuota(this, q);
                long hrs = Math.max(1L, Math.round(q / 3600.0));
                ui.post(() -> evHdr.setText("Последние звонки (нажмите для архива • лимит " + hrs + "ч)"));
            }
        }, "MainQuotaSync").start();
    }

    private void checkUpdatesQuietlyOnStart() {
        if (checkedUpdatesThisLaunch || !Prefs.isCheckUpdatesOnStart(this)) return;
        checkedUpdatesThisLaunch = true;
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                String localVer = InAppUpdater.getInstalledVersionName(this);
                URL u = new URL("https://api.github.com/repos/" + SettingsActivity.GITHUB_REPO + "/releases/latest");
                c = (HttpURLConnection) u.openConnection();
                c.setConnectTimeout(6000);
                c.setReadTimeout(6000);
                c.setRequestProperty("Accept", "application/vnd.github+json");
                c.setRequestProperty("User-Agent", "DomruIntercomProAndroid/" + localVer);
                if (c.getResponseCode() != 200) return;
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                try (InputStream is = c.getInputStream()) {
                    byte[] b = new byte[4096];
                    int n;
                    while ((n = is.read(b)) > 0) bos.write(b, 0, n);
                }

                JSONObject rel = new JSONObject(new String(bos.toByteArray(), StandardCharsets.UTF_8));
                String tag = rel.optString("tag_name", "").trim();
                if (tag.isEmpty() || InAppUpdater.compareVersions(tag, localVer) <= 0) return;

                String apkUrl = "";
                JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.getJSONObject(i);
                        if (a.optString("name", "").toLowerCase(Locale.ROOT).endsWith(".apk")) {
                            apkUrl = a.optString("browser_download_url", "").trim();
                            break;
                        }
                    }
                }
                if (apkUrl.isEmpty()) return;
                final String dlUrl = apkUrl;
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    pendingUpdateUrl = dlUrl;
                    updateBanner.setText("★ Доступно обновление " + tag + " — нажмите, чтобы установить");
                    updateBanner.setVisibility(View.VISIBLE);
                });
            } catch (Exception ignored) {
            } finally {
                if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
            }
        }, "StartupUpdCheck").start();
    }

    private void startStream(long archiveTs) {
        final int gen = streamReqGen.incrementAndGet();
        activeArchiveTs = archiveTs;
        player.stop();
        streamBadge.setText(archiveTs > 0 ? "◌ Загрузка архива..." : "◌ Подключение LIVE...");
        streamBadge.setTextColor(Color.parseColor("#fcd34d"));
        new Thread(() -> {
            String url = DomruApi.getStreamUrl(this, archiveTs, lightStream);
            if (gen != streamReqGen.get() || !surfaceReady || !resumed || isFinishing() || isDestroyed()) {
                return;
            }
            if (url != null) {
                player.playUrl(url);
            } else {
                ui.post(() -> {
                    if (gen != streamReqGen.get() || isFinishing() || isDestroyed()) return;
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
        muteBtn.setTextColor(Color.parseColor(m ? "#e11d48" : theme.text));
    }

    private void toggleQuality() {
        lightStream = !lightStream;
        Prefs.setLightStream(this, lightStream);
        hdBtn.setText(lightStream ? "SD" : "HD");
        hdBtn.setTextColor(Color.parseColor(lightStream ? theme.textSub : theme.accentText));
        startStream(activeArchiveTs);
    }

    private void updateProxBanner(String status, boolean inZone) {
        ui.post(() -> {
            if (!Prefs.isProxEnabled(this)) {
                proxBanner.setVisibility(View.GONE);
                return;
            }
            proxBanner.setVisibility(View.VISIBLE);
            String txt = (status == null || status.isEmpty()) ? "Ожидание GPS / гироскопа..." : status;
            proxBanner.setText("🧪 " + txt);
            proxBanner.setTextColor(Color.parseColor(inZone ? "#34d399" : "#93c5fd"));
            proxBanner.setBackgroundColor(Color.parseColor(inZone ? "#0b251c" : "#0c1829"));
        });
    }

    private void updateSipBadge(boolean online) {
        ui.post(() -> {
            String dnd = Prefs.isDndNow(this) ? " • 🌙 Тишина" : "";
            if (online) {
                sipBadge.setText("● SIP онлайн • Мгновенный вызов" + dnd);
                sipBadge.setTextColor(Color.parseColor("#10b981"));
            } else {
                sipBadge.setText("○ Подключение SIP..." + dnd);
                sipBadge.setTextColor(Color.parseColor("#f59e0b"));
            }
        });
    }

    private void triggerOpenDoor() {
        long nowMs = System.currentTimeMillis();
        if (Prefs.isConfirmOpen(this) && nowMs > openConfirmDeadline) {
            openConfirmDeadline = nowMs + 3200L;
            openBtn.setText("⚠ НАЖМИТЕ ЕЩЁ РАЗ ДЛЯ ОТКРЫТИЯ");
            openBtn.setBackground(box(Color.parseColor("#d97706"), 0, 14));
            ui.postDelayed(() -> {
                if (System.currentTimeMillis() >= openConfirmDeadline && openBtn.isEnabled()) {
                    openBtn.setText("ОТКРЫТЬ ДВЕРЬ");
                    openBtn.setBackground(box(Color.parseColor("#e11d48"), 0, 14));
                }
            }, 3300L);
            return;
        }
        openConfirmDeadline = 0L;
        SipForegroundService.stopAllRingingNow(this);
        openBtn.setEnabled(false);
        openBtn.setText("Открываю...");
        openBtn.setBackground(box(Color.parseColor("#10b981"), 0, 14));
        new Thread(() -> {
            boolean ok = DomruApi.openDoor(this);
            ui.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                openBtn.setText(ok ? "✓ ДВЕРЬ ОТКРЫТА" : "Ошибка открытия");
                openBtn.setBackground(box(Color.parseColor(ok ? "#10b981" : "#e11d48"), 0, 14));
                ui.postDelayed(() -> {
                    if (isFinishing() || isDestroyed()) return;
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
            int mins = Prefs.getCourierMinutes(this);
            Prefs.setCourierUntil(this, System.currentTimeMillis() + mins * 60_000L);
            Toast.makeText(this, "Режим курьера включён на " + mins + " мин", Toast.LENGTH_SHORT).show();
        }
        updateCourierBtn();
    }

    private void updateCourierBtn() {
        boolean on = Prefs.getCourierUntil(this) > System.currentTimeMillis();
        if (on) {
            courierBtn.setText("Курьер ВКЛ");
            courierBtn.setTextColor(Color.parseColor(theme.isLight ? "#b45309" : "#f59e0b"));
            courierBtn.setBackground(box(Color.parseColor(theme.isLight ? "#fef3c7" : "#2c200b"), Color.parseColor("#f59e0b"), 9));
        } else {
            courierBtn.setText("Курьер");
            courierBtn.setTextColor(Color.parseColor(theme.text));
            courierBtn.setBackground(UiKit.boxHex(this, theme.inputBg, theme.border, 9));
        }
    }

    private void loadCallEvents() {
        new Thread(() -> {
            List<DomruApi.CallEventItem> list = DomruApi.getCallEvents(this);
            SimpleDateFormat fmt = new SimpleDateFormat("dd MMM, HH:mm:ss", new Locale("ru"));
            long nowSec = System.currentTimeMillis() / 1000L;
            long quotaSec = Math.max(300L, Prefs.getQuotaSeconds(this));
            long quotaHrs = Math.max(1L, Math.round(quotaSec / 3600.0));
            ui.post(() -> {
                evHdr.setText("Последние звонки (нажмите для архива • лимит " + quotaHrs + "ч)");
                eventsBox.removeAllViews();
                for (DomruApi.CallEventItem ev : list) {
                    boolean inArchive = (nowSec - ev.timestamp) <= Math.max(300L, quotaSec - 60L);
                    LinearLayout card = new LinearLayout(this);
                    card.setOrientation(LinearLayout.HORIZONTAL);
                    card.setBackground(UiKit.boxHex(this, theme.card, theme.border, 10));
                    card.setPadding(dp(12), dp(10), dp(12), dp(10));
                    card.setGravity(Gravity.CENTER_VERTICAL);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    lp.bottomMargin = dp(6);

                    TextView badge = new TextView(this);
                    badge.setText(ev.missed ? "Пропущен" : "Принят");
                    badge.setTextColor(Color.parseColor(ev.missed ? "#fb7185" : "#34d399"));
                    badge.setBackground(box(Color.parseColor(ev.missed ? "#35131f" : "#0d2b22"), 0, 6));
                    badge.setPadding(dp(8), dp(3), dp(8), dp(3));
                    badge.setTextSize(sp(11));
                    badge.setTypeface(null, Typeface.BOLD);
                    card.addView(badge);

                    TextView tsLbl = new TextView(this);
                    tsLbl.setText(fmt.format(new Date(ev.timestamp * 1000L)));
                    tsLbl.setTextColor(Color.parseColor(theme.text));
                    tsLbl.setTextSize(sp(13));
                    tsLbl.setTypeface(null, Typeface.BOLD);
                    tsLbl.setPadding(dp(10), 0, 0, 0);
                    card.addView(tsLbl, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

                    TextView tag = new TextView(this);
                    tag.setText(inArchive ? "▶ Архив" : (">" + quotaHrs + "ч"));
                    tag.setTextColor(Color.parseColor(inArchive ? "#93c5fd" : "#5d6a82"));
                    tag.setTextSize(sp(11));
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
