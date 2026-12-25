package com.ilysha44.domruintercom;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class SettingsActivity extends Activity {
    public static final String APP_VERSION = "2.5.2";
    public static final String GITHUB_REPO = "Ilysha44/domru-intercom-pro";
    public static final String EXTRA_ADD_ACCOUNT = "add_account";
    private static final int RF_THRESH_MIN = 35;
    private static final int RF_THRESH_MAX = 95;

    private static final int REQ_LOC_PERM = 77;
    private static final int REQ_BG_LOC_PERM = 78;
    private static final int REQ_ACT_PERM = 79;
    private static final int REQ_RF_PERMS = 80;
    private static final int[] MODE_VALUES = {
        Prefs.PROX_MODE_RF_FUSION,
        Prefs.PROX_MODE_WIFI_SIMPLE,
        Prefs.PROX_MODE_GPS_GYRO,
        Prefs.PROX_MODE_IMU_ANCHOR
    };

    private static final String[] TAB_NAMES = {
        "🏠 Домофоны", "🎨 Вид", "🔔 Звонки", "🧪 Датчики", "⬇ Обновления"
    };
    private static final int[] COURIER_OPTS = {5, 15, 30, 60};
    private static final int[] RADIUS_OPTS = {2, 3, 5, 8, 12, 25};
    private static final int[] AWAY_OPTS = {4, 6, 10, 15, 25};
    private static final float[] STEP_OPTS = {0.65f, 0.72f, 0.80f};

    private static class SettingCard {
        final int tabIndex;
        final String keywords;
        final View view;
        SettingCard(int tabIndex, String keywords, View view) {
            this.tabIndex = tabIndex;
            this.keywords = keywords.toLowerCase(Locale.ROOT);
            this.view = view;
        }
    }

    private final List<SettingCard> cards = new ArrayList<>();
    private final List<Button> tabButtons = new ArrayList<>();
    private int activeTab = 0;

    private List<Prefs.Account> accounts;
    private int currentAccIdx = 0;
    private boolean isAddingDraftAccount = false;
    private String savedCredsSig = "";
    private boolean askedBgLocOnce = false;
    private LocationListener activeLocListener = null;

    // UI Scale & Theme live preview state
    private float initialUiScale = 1.0f;
    private float pendingUiScale = 1.0f;
    private String initialThemeId = "obsidian";
    private String pendingThemeId = "obsidian";
    private UiKit.Theme theme;
    private final List<Button> themeChipBtns = new ArrayList<>();
    private boolean pendingLightStream = false;
    private int pendingCourierMin = 15;
    private boolean manualConnExpanded = false;

    // 3-second debounced auto-save state
    private boolean suppressAutoSave = true;
    private boolean suppressProxSwitch = false;
    private boolean hasUnsaved = false;
    private LinearLayout restartFooter;
    private Button restartApplyBtn;
    private final Runnable autoSaveRunnable = () -> commitAutoSave();

    private TextView statusLbl, emptySearchLbl;
    private EditText searchEt;

    // Tab 0: Intercoms + SMS + Collapsible Manual
    private LinearLayout accountsListBox, manualConnBody;
    private TextView smsTargetLbl, smsStatusLbl, connStatusLbl, manualToggleLbl;
    private EditText eLabel, ePhone, eSms, eToken, ePlace, eDoor, eCam, eOp;
    private Spinner addrSpinner;

    // Tab 1: Appearance & Behavior
    private TextView scaleBadgeLbl, previewTitleLbl, previewSubLbl, previewEvLbl;
    private Button previewOpenBtn, scaleSmallBtn, scaleNormBtn, scaleLargeBtn;
    private Button qualHdBtn, qualSdBtn;
    private final List<Button> courierChipBtns = new ArrayList<>();
    private SeekBar scaleSeek;
    private Switch swConfirmOpen;

    // Tab 2: Calls
    private Switch swSoundCall, swVibrateCall, swDnd;
    private Spinner dndStartSpinner, dndEndSpinner;

    // Tab 3: Sensors / RF Entrance Tracker
    private TextView proxLiveStatusLbl, proxCoordsLbl, proxHealthLbl, proxDiagLogLbl;
    private TextView rfThreshBadgeLbl, rfThreshHintLbl;
    private SeekBar rfThreshSeek;
    private Button rfPreFarBtn, rfPreOptBtn, rfPreCloseBtn;
    private int pendingRfThreshPct = 70;
    private ImuRadarView imuRadarView;
    private Switch swProxEnabled;
    private Spinner proxModeSpinner, proxRadiusSpinner, proxAwaySpinner, proxStepSpinner, proxSensSpinner, proxWifiSpeedSpinner;
    private EditText eHomeLat, eHomeLon;
    private Button grabLocBtn, bgPermBtn, battOptBtn;
    private boolean pendingGrabAfterPerm = false;

    // Tab 4: Updates
    private Switch swUpdOnStart;
    private TextView updStatusLbl;
    private ProgressBar updProgressBar;
    private Button checkUpdBtn, dlApkBtn;
    private String latestApkUrl = "";
    private String latestReleaseHtmlUrl = "";

    private final List<JSONObject> contracts = new ArrayList<>();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final BroadcastReceiver proxReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (InAppUpdater.ACTION_UPDATE_PROGRESS.equals(intent.getAction())) {
                boolean ok = intent.getBooleanExtra("ok", false);
                String txt = intent.getStringExtra("text");
                if (updProgressBar != null) updProgressBar.setVisibility(View.GONE);
                if (dlApkBtn != null) dlApkBtn.setEnabled(true);
                if (updStatusLbl != null && txt != null) {
                    updStatusLbl.setText(txt);
                    updStatusLbl.setTextColor(Color.parseColor(ok ? "#34d399" : "#f59e0b"));
                }
                return;
            }
            String st = intent.getStringExtra("status");
            float x = intent.getFloatExtra("x", 0f);
            float y = intent.getFloatExtra("y", 0f);
            float z = intent.getFloatExtra("z", 0f);
            float heading = intent.getFloatExtra("heading", 0f);
            int steps = intent.getIntExtra("steps", 0);
            boolean inZone = intent.getBooleanExtra("in_zone", false);
            boolean armed = intent.getBooleanExtra("armed", false);
            boolean anchored = intent.getBooleanExtra("anchored", false);
            boolean hasBaro = intent.getBooleanExtra("has_baro", false);
            float gpsDist = intent.getFloatExtra("gps_dist", -1f);
            boolean rfMode = intent.getBooleanExtra("rf_mode", false);
            boolean calibrating = intent.getBooleanExtra("calibrating", false);
            int rfPct = intent.getIntExtra("rf_pct", 0);
            int rfThresh = intent.getIntExtra("rf_thresh", 66);
            int bleM = intent.getIntExtra("ble_m", 0);
            int bleT = intent.getIntExtra("ble_t", 0);
            int wifiM = intent.getIntExtra("wifi_m", 0);
            int wifiT = intent.getIntExtra("wifi_t", 0);
            int homePct = intent.getIntExtra("home_pct", 0);
            boolean hasHomeRf = intent.getBooleanExtra("has_home_rf", false);
            boolean onHomeWifi = intent.getBooleanExtra("on_home_wifi", false);
            int wifiAgeSec = intent.getIntExtra("wifi_age_s", -1);
            boolean wifiThrottled = intent.getBooleanExtra("wifi_throttled", false);
            updateImuUi(st, x, y, z, heading, steps, inZone, armed, anchored, hasBaro,
                gpsDist, rfMode, calibrating, rfPct, rfThresh, bleM, bleT, wifiM, wifiT,
                homePct, hasHomeRf, onHomeWifi, wifiAgeSec, wifiThrottled);
        }
    };

    private int dp(float v) { return UiKit.dp(this, v); }
    private float sp(float v) { return UiKit.sp(this, v); }

    private LinearLayout makeCard(LinearLayout parent, int tabIdx, String title, String keywords) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.boxHex(this, theme.card, theme.border, 14));
        card.setPadding(dp(14), dp(13), dp(14), dp(13));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);

        if (title != null && !title.isEmpty()) {
            TextView tv = new TextView(this);
            tv.setText(title);
            tv.setTextColor(Color.parseColor(theme.accentText));
            tv.setTextSize(sp(13));
            tv.setTypeface(null, Typeface.BOLD);
            tv.setPadding(0, 0, 0, dp(8));
            card.addView(tv);
        }

        parent.addView(card, lp);
        cards.add(new SettingCard(tabIdx, (title != null ? title : "") + " " + keywords, card));
        return card;
    }

    private EditText input(LinearLayout parent, String hint, String val) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setText(val);
        et.setHintTextColor(Color.parseColor(theme.textSub));
        et.setTextColor(Color.parseColor(theme.text));
        et.setTextSize(sp(13.5f));
        et.setSingleLine(true);
        et.setBackground(UiKit.boxHex(this, theme.inputBg, theme.border, 10));
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        parent.addView(et, lp);
        return et;
    }

    private void bindAutoSaveText(EditText et) {
        et.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { scheduleAutoSave(); }
            @Override public void afterTextChanged(Editable s) {}
        });
    }

    private void bindAutoSaveSpinner(Spinner sp) {
        final int[] lastPos = {sp.getSelectedItemPosition()};
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (pos == lastPos[0]) return;
                lastPos[0] = pos;
                scheduleAutoSave();
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
    }

    private TextView hintLabel(LinearLayout parent, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#94a3b8"));
        tv.setTextSize(sp(11.5f));
        tv.setPadding(dp(2), dp(2), dp(2), dp(4));
        parent.addView(tv);
        return tv;
    }

    private Button btn(LinearLayout parent, String text, String bgHex, String strokeHex, String fgHex) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.parseColor(fgHex));
        b.setTextSize(sp(13));
        b.setTypeface(null, Typeface.BOLD);
        b.setAllCaps(false);
        b.setBackground(UiKit.boxHex(this, bgHex, strokeHex, 11));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(42));
        lp.bottomMargin = dp(8);
        parent.addView(b, lp);
        return b;
    }

    private Switch switchRow(LinearLayout parent, String title, String subtitle, boolean checked) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(4), 0, dp(8));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(Color.parseColor(theme.text));
        t.setTextSize(sp(13.5f));
        t.setTypeface(null, Typeface.BOLD);
        col.addView(t);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView s = new TextView(this);
            s.setText(subtitle);
            s.setTextColor(Color.parseColor(theme.textSub));
            s.setTextSize(sp(11));
            col.addView(s);
        }
        row.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(this);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((b, isChecked) -> scheduleAutoSave());
        row.addView(sw);
        parent.addView(row);
        return sw;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        accounts = Prefs.getAccounts(this);
        Prefs.Account initActive = Prefs.getActiveAccount(this);
        savedCredsSig = credsSignature(initActive);
        String activeId = initActive.id;
        for (int i = 0; i < accounts.size(); i++) {
            if (accounts.get(i).id.equals(activeId)) {
                currentAccIdx = i;
                break;
            }
        }
        initialUiScale = Prefs.getUiScale(this);
        pendingUiScale = initialUiScale;
        initialThemeId = Prefs.getThemeId(this);
        pendingThemeId = initialThemeId;
        theme = UiKit.theme(this);
        pendingLightStream = Prefs.isLightStream(this);
        pendingCourierMin = Prefs.getCourierMinutes(this);
        pendingRfThreshPct = Prefs.getProxRfThresholdPct(this);

        if (savedInstanceState == null && getIntent() != null && getIntent().getBooleanExtra(EXTRA_ADD_ACCOUNT, false)) {
            getIntent().removeExtra(EXTRA_ADD_ACCOUNT);
            Prefs.Account na = new Prefs.Account();
            na.label = "Подъезд " + (accounts.size() + 1);
            accounts.add(na);
            currentAccIdx = accounts.size() - 1;
            isAddingDraftAccount = true;
            activeTab = 0;
        }

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(Color.parseColor(theme.bg));

        // --- CLEAN MODERN HEADER ---
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        hdr.setBackgroundColor(Color.parseColor(theme.surface));
        hdr.setPadding(dp(14), dp(12), dp(14), dp(10));

        LinearLayout hdrCol = new LinearLayout(this);
        hdrCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("Настройки");
        title.setTextColor(Color.parseColor(theme.text));
        title.setTextSize(sp(18));
        title.setTypeface(null, Typeface.BOLD);
        hdrCol.addView(title);

        statusLbl = new TextView(this);
        statusLbl.setText("v" + APP_VERSION + " • Автосохранение (3с)");
        statusLbl.setTextColor(Color.parseColor("#94a3b8"));
        statusLbl.setTextSize(sp(11));
        hdrCol.addView(statusLbl);

        hdr.addView(hdrCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button backBtn = new Button(this);
        backBtn.setText("Закрыть");
        backBtn.setTextColor(Color.parseColor(theme.text));
        backBtn.setTextSize(sp(12));
        backBtn.setTypeface(null, Typeface.BOLD);
        backBtn.setAllCaps(false);
        backBtn.setBackground(UiKit.boxHex(this, theme.inputBg, theme.border, 9));
        backBtn.setPadding(dp(12), 0, dp(12), 0);
        backBtn.setOnClickListener(v -> closeSafely());
        hdr.addView(backBtn, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)));
        outer.addView(hdr);

        // --- SEARCH + 5 CLEAN ICON PILL TABS ---
        LinearLayout navWrap = new LinearLayout(this);
        navWrap.setOrientation(LinearLayout.VERTICAL);
        navWrap.setBackgroundColor(Color.parseColor(theme.surface));
        navWrap.setPadding(dp(14), 0, dp(14), dp(10));

        searchEt = new EditText(this);
        searchEt.setHint("🔍 Поиск (тема, масштаб, SMS, курьер, звук, радар...)");
        searchEt.setHintTextColor(Color.parseColor(theme.textSub));
        searchEt.setTextColor(Color.parseColor(theme.text));
        searchEt.setTextSize(sp(12.5f));
        searchEt.setSingleLine(true);
        searchEt.setBackground(UiKit.boxHex(this, theme.inputBg, theme.border, 11));
        searchEt.setPadding(dp(12), dp(8), dp(12), dp(8));
        searchEt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { applyFilter(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        navWrap.addView(searchEt, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setPadding(0, dp(8), 0, 0);

        for (int i = 0; i < TAB_NAMES.length; i++) {
            final int idx = i;
            Button tb = new Button(this);
            tb.setText(TAB_NAMES[i]);
            tb.setTextSize(sp(12));
            tb.setTypeface(null, Typeface.BOLD);
            tb.setAllCaps(false);
            tb.setPadding(dp(12), 0, dp(12), 0);
            tb.setMinimumWidth(0);
            tb.setMinWidth(0);
            tb.setOnClickListener(v -> {
                if (!searchEt.getText().toString().isEmpty()) searchEt.setText("");
                activeTab = idx;
                applyFilter();
            });
            LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(35));
            if (i < TAB_NAMES.length - 1) tLp.rightMargin = dp(6);
            tabRow.addView(tb, tLp);
            tabButtons.add(tb);
        }
        hsv.addView(tabRow);
        navWrap.addView(hsv);
        outer.addView(navWrap);

        // --- SCROLLABLE BODY ---
        ScrollView sv = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(14), dp(10), dp(14), dp(16));

        emptySearchLbl = new TextView(this);
        emptySearchLbl.setText("Ничего не найдено");
        emptySearchLbl.setTextColor(Color.parseColor("#64748b"));
        emptySearchLbl.setTextSize(sp(13));
        emptySearchLbl.setGravity(Gravity.CENTER);
        emptySearchLbl.setPadding(0, dp(24), 0, dp(24));
        emptySearchLbl.setVisibility(View.GONE);
        body.addView(emptySearchLbl);

        buildIntercomsTab(body);
        buildAppearanceTab(body);
        buildCallsTab(body);
        buildSensorsTab(body);
        buildUpdatesTab(body);

        sv.addView(body);
        outer.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // --- CONDITIONAL RESTART BAR (ONLY visible when UI scale changed!) ---
        restartFooter = new LinearLayout(this);
        restartFooter.setOrientation(LinearLayout.VERTICAL);
        restartFooter.setBackgroundColor(Color.parseColor("#0e1729"));
        restartFooter.setPadding(dp(14), dp(10), dp(14), dp(12));
        restartFooter.setVisibility(View.GONE);

        restartApplyBtn = new Button(this);
        restartApplyBtn.setText("↻ Применить новый масштаб");
        restartApplyBtn.setTextColor(Color.WHITE);
        restartApplyBtn.setTextSize(sp(13.5f));
        restartApplyBtn.setTypeface(null, Typeface.BOLD);
        restartApplyBtn.setAllCaps(false);
        restartApplyBtn.setBackground(UiKit.boxHex(this, "#2563eb", "#3b82f6", 12));
        restartApplyBtn.setOnClickListener(v -> {
            commitAutoSave();
            recreate();
        });
        restartFooter.addView(restartApplyBtn, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)));
        outer.addView(restartFooter);

        setContentView(outer);

        loadAccountToUi(accounts.get(currentAccIdx));
        rebuildAccountCards();
        refreshScalePreview(pendingUiScale);
        refreshQualityChips();
        refreshCourierChips();
        applyFilter();
        suppressAutoSave = false;
    }

    // =========================================================================
    // TAB 0: INTERCOMS (Visual Cards + Step-by-step SMS + Collapsible Manual)
    // =========================================================================
    private void buildIntercomsTab(LinearLayout body) {
        // 1. Visual Account Cards
        LinearLayout accCard = makeCard(body, 0, "Мои домофоны и подъезды",
            "аккаунт подъезд домофон выбрать переключить добавить удалить мультиаккаунт");

        accountsListBox = new LinearLayout(this);
        accountsListBox.setOrientation(LinearLayout.VERTICAL);
        accCard.addView(accountsListBox);

        Button addBtn = btn(accCard, "+ Добавить новый подъезд", "#112240", "#3b82f6", "#93c5fd");
        addBtn.setOnClickListener(v -> {
            syncUiToCurrentAccount();
            Prefs.Account na = new Prefs.Account();
            na.label = "Подъезд " + (accounts.size() + 1);
            accounts.add(na);
            currentAccIdx = accounts.size() - 1;
            loadAccountToUi(na);
            rebuildAccountCards();
            scheduleAutoSave();
            setSmsStatus("Создан «" + na.label + "» — введите номер телефона ниже", Color.parseColor("#93c5fd"));
        });

        // 2. Clean Step-by-Step SMS Login
        LinearLayout smsCard = makeCard(body, 0, "Вход по номеру телефона (SMS)",
            "вход смс sms телефон логин авторизация договор адрес код подключить");

        smsTargetLbl = new TextView(this);
        smsTargetLbl.setTextColor(Color.parseColor("#e2e8f0"));
        smsTargetLbl.setTextSize(sp(12));
        smsTargetLbl.setTypeface(null, Typeface.BOLD);
        smsTargetLbl.setPadding(0, 0, 0, dp(4));
        smsCard.addView(smsTargetLbl);

        smsStatusLbl = new TextView(this);
        smsStatusLbl.setText("Шаг 1: введите телефон, привязанный к «Умный Дом.ру»");
        smsStatusLbl.setTextColor(Color.parseColor("#94a3b8"));
        smsStatusLbl.setTextSize(sp(11.5f));
        smsStatusLbl.setPadding(0, 0, 0, dp(8));
        smsCard.addView(smsStatusLbl);

        ePhone = input(smsCard, "Телефон (+7 900 ...)", "");
        Button findBtn = btn(smsCard, "1. Найти аккаунт и адреса", "#172033", "#2b3b5c", "#93c5fd");

        hintLabel(smsCard, "Выберите адрес / договор:");
        addrSpinner = new Spinner(this);
        addrSpinner.setBackground(UiKit.boxHex(this, "#161c2a", "#253047", 10));
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42));
        spLp.bottomMargin = dp(8);
        smsCard.addView(addrSpinner, spLp);

        Button smsBtn = btn(smsCard, "2. Отправить код по SMS", "#1c2436", "#2c3852", "#f1f5f9");
        eSms = input(smsCard, "Код из SMS", "");
        Button loginBtn = btn(smsCard, "3. Войти и подключить домофон", "#10b981", "#34d399", "#ffffff");

        findBtn.setOnClickListener(v -> doLookup());
        smsBtn.setOnClickListener(v -> doSendSms());
        loginBtn.setOnClickListener(v -> doConfirmSms());

        // 3. Collapsible Advanced / Manual Token & IDs (hidden by default for clean UI!)
        LinearLayout manCard = makeCard(body, 0, null,
            "токен token bearer place door camera operator автоопределение проверить вручную название переименовать");

        manualToggleLbl = new TextView(this);
        manualToggleLbl.setText("▸ Название подъезда, токен и ID вручную");
        manualToggleLbl.setTextColor(Color.parseColor("#94a3b8"));
        manualToggleLbl.setTextSize(sp(13));
        manualToggleLbl.setTypeface(null, Typeface.BOLD);
        manualToggleLbl.setPadding(0, dp(2), 0, dp(2));
        manualToggleLbl.setOnClickListener(v -> {
            manualConnExpanded = !manualConnExpanded;
            manualConnBody.setVisibility(manualConnExpanded ? View.VISIBLE : View.GONE);
            manualToggleLbl.setText((manualConnExpanded ? "▾ " : "▸ ") + "Название подъезда, токен и ID вручную");
            manualToggleLbl.setTextColor(Color.parseColor(manualConnExpanded ? "#93c5fd" : "#94a3b8"));
        });
        manCard.addView(manualToggleLbl);

        manualConnBody = new LinearLayout(this);
        manualConnBody.setOrientation(LinearLayout.VERTICAL);
        manualConnBody.setPadding(0, dp(10), 0, 0);
        manualConnBody.setVisibility(View.GONE);

        connStatusLbl = new TextView(this);
        connStatusLbl.setText("Обычно заполняется автоматически после входа по SMS");
        connStatusLbl.setTextColor(Color.parseColor("#94a3b8"));
        connStatusLbl.setTextSize(sp(11.5f));
        connStatusLbl.setPadding(0, 0, 0, dp(8));
        manualConnBody.addView(connStatusLbl);

        hintLabel(manualConnBody, "Название подъезда:");
        eLabel = input(manualConnBody, "Например: Подъезд 1", "");
        bindAutoSaveText(eLabel);

        hintLabel(manualConnBody, "Bearer Token:");
        eToken = input(manualConnBody, "Bearer Token", "");
        bindAutoSaveText(eToken);

        Button autoBtn = btn(manualConnBody, "Автоопределить ID по токену", "#112240", "#3b82f6", "#93c5fd");
        autoBtn.setOnClickListener(v -> doAutoDiscoverWithValues(
            eToken.getText().toString().trim(),
            eOp.getText().toString().trim(),
            ePlace.getText().toString().trim()
        ));

        hintLabel(manualConnBody, "Place ID:");
        ePlace = input(manualConnBody, "Place ID", "");
        bindAutoSaveText(ePlace);
        hintLabel(manualConnBody, "Door ID:");
        eDoor = input(manualConnBody, "Door ID", "");
        bindAutoSaveText(eDoor);
        hintLabel(manualConnBody, "Camera ID:");
        eCam = input(manualConnBody, "Camera ID", "");
        bindAutoSaveText(eCam);
        hintLabel(manualConnBody, "Operator ID:");
        eOp = input(manualConnBody, "Operator ID (обычно 2)", "2");
        bindAutoSaveText(eOp);

        Button testBtn = btn(manualConnBody, "Проверить подключение и квоту", "#172033", "#2b3b5c", "#34d399");
        testBtn.setOnClickListener(v -> doTestConnection());

        manCard.addView(manualConnBody);
    }

    private void rebuildAccountCards() {
        accountsListBox.removeAllViews();
        for (int i = 0; i < accounts.size(); i++) {
            final int idx = i;
            Prefs.Account a = accounts.get(i);
            boolean selected = (i == currentAccIdx);

            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setBackground(UiKit.boxHex(this,
                selected ? theme.accentBg : theme.inputBg,
                selected ? theme.accent : theme.border, 12));
            item.setPadding(dp(12), dp(10), dp(10), dp(10));

            TextView dot = new TextView(this);
            dot.setText(a.isReady() ? "●" : "○");
            dot.setTextColor(Color.parseColor(selected ? "#10b981" : (a.isReady() ? theme.accent : theme.textSub)));
            dot.setTextSize(sp(14));
            dot.setPadding(0, 0, dp(10), 0);
            item.addView(dot);

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);

            TextView nm = new TextView(this);
            nm.setText(a.label.isEmpty() ? ("Подъезд " + (i + 1)) : a.label);
            nm.setTextColor(Color.parseColor(theme.text));
            nm.setTextSize(sp(13.5f));
            nm.setTypeface(null, Typeface.BOLD);
            nm.setSingleLine(true);
            col.addView(nm);

            long hrs = Math.max(1L, Math.round(a.quotaSeconds / 3600.0));
            TextView sub = new TextView(this);
            sub.setText(a.isReady()
                ? ("Готов • Архив " + hrs + "ч")
                : "Не настроен — войдите по SMS ниже");
            sub.setTextColor(Color.parseColor(a.isReady() ? theme.textSub : "#d97706"));
            sub.setTextSize(sp(11));
            col.addView(sub);

            item.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            if (selected) {
                TextView pill = new TextView(this);
                pill.setText("Выбран");
                pill.setTextColor(Color.parseColor(theme.isLight ? "#047857" : "#34d399"));
                pill.setTextSize(sp(10.5f));
                pill.setTypeface(null, Typeface.BOLD);
                pill.setBackground(UiKit.boxHex(this, theme.isLight ? "#d1fae5" : "#0d2b22", "#10b981", 8));
                pill.setPadding(dp(8), dp(4), dp(8), dp(4));
                item.addView(pill);
            }

            if (accounts.size() > 1) {
                Button del = new Button(this);
                del.setText("🗑");
                del.setTextColor(Color.parseColor("#fca5a5"));
                del.setTextSize(sp(12));
                del.setAllCaps(false);
                del.setMinimumWidth(0);
                del.setMinWidth(0);
                del.setPadding(dp(8), 0, dp(8), 0);
                del.setBackground(UiKit.boxHex(this, "#2a121a", "#7f1d1d", 8));
                LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(32));
                dLp.leftMargin = dp(6);
                del.setOnClickListener(v -> {
                    syncUiToCurrentAccount();
                    accounts.remove(idx);
                    if (idx < currentAccIdx) currentAccIdx--;
                    if (currentAccIdx >= accounts.size()) currentAccIdx = accounts.size() - 1;
                    if (currentAccIdx < 0) currentAccIdx = 0;
                    loadAccountToUi(accounts.get(currentAccIdx));
                    rebuildAccountCards();
                    scheduleAutoSave();
                });
                item.addView(del, dLp);
            }

            item.setOnClickListener(v -> {
                if (idx == currentAccIdx) return;
                syncUiToCurrentAccount();
                currentAccIdx = idx;
                loadAccountToUi(accounts.get(currentAccIdx));
                rebuildAccountCards();
                scheduleAutoSave();
            });

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(8);
            accountsListBox.addView(item, lp);
        }
    }

    // =========================================================================
    // TAB 1: APPEARANCE (Live UI Scale Slider + Segmented Quality & Courier)
    // =========================================================================
    private void buildAppearanceTab(LinearLayout body) {
        LinearLayout scaleCard = makeCard(body, 1, null,
            "масштаб интерфейс размер шрифт кнопки крупнее мельче ползунок экран вид");

        // Header row: title + live % pill
        LinearLayout sHdr = new LinearLayout(this);
        sHdr.setOrientation(LinearLayout.HORIZONTAL);
        sHdr.setGravity(Gravity.CENTER_VERTICAL);
        TextView sTitle = new TextView(this);
        sTitle.setText("Масштаб интерфейса");
        sTitle.setTextColor(Color.parseColor("#93c5fd"));
        sTitle.setTextSize(sp(13));
        sTitle.setTypeface(null, Typeface.BOLD);
        sHdr.addView(sTitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        scaleBadgeLbl = new TextView(this);
        scaleBadgeLbl.setTextColor(Color.parseColor("#93c5fd"));
        scaleBadgeLbl.setTextSize(sp(12.5f));
        scaleBadgeLbl.setTypeface(null, Typeface.BOLD);
        scaleBadgeLbl.setBackground(UiKit.boxHex(this, "#112240", "#3b82f6", 9));
        scaleBadgeLbl.setPadding(dp(10), dp(4), dp(10), dp(4));
        sHdr.addView(scaleBadgeLbl);
        scaleCard.addView(sHdr);

        // Slider (80% .. 130%, step 5% => 0..10)
        scaleSeek = new SeekBar(this);
        scaleSeek.setMax(10);
        int initStep = Math.max(0, Math.min(10, Math.round((pendingUiScale - 0.80f) / 0.05f)));
        scaleSeek.setProgress(initStep);
        if (scaleSeek.getProgressDrawable() != null) {
            scaleSeek.getProgressDrawable().setColorFilter(Color.parseColor("#3b82f6"), PorterDuff.Mode.SRC_IN);
        }
        if (scaleSeek.getThumb() != null) {
            scaleSeek.getThumb().setColorFilter(Color.parseColor("#93c5fd"), PorterDuff.Mode.SRC_IN);
        }
        LinearLayout.LayoutParams skLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        skLp.topMargin = dp(10);
        skLp.bottomMargin = dp(4);
        scaleCard.addView(scaleSeek, skLp);

        // Bounds row
        LinearLayout bRow = new LinearLayout(this);
        bRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView bL = new TextView(this); bL.setText("80%"); bL.setTextColor(Color.parseColor("#64748b")); bL.setTextSize(sp(10.5f));
        TextView bM = new TextView(this); bM.setText("100%"); bM.setTextColor(Color.parseColor("#94a3b8")); bM.setTextSize(sp(10.5f)); bM.setGravity(Gravity.CENTER);
        TextView bR = new TextView(this); bR.setText("130%"); bR.setTextColor(Color.parseColor("#64748b")); bR.setTextSize(sp(10.5f)); bR.setGravity(Gravity.END);
        bRow.addView(bL, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        bRow.addView(bM, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        bRow.addView(bR, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams bRowLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bRowLp.bottomMargin = dp(10);
        scaleCard.addView(bRow, bRowLp);

        // 3 Preset Chips: Мелкий / Обычный / Крупный
        LinearLayout preRow = new LinearLayout(this);
        preRow.setOrientation(LinearLayout.HORIZONTAL);
        scaleSmallBtn = chipBtn("Мелкий 85%");
        scaleNormBtn = chipBtn("Обычный 100%");
        scaleLargeBtn = chipBtn("Крупный 115%");
        scaleSmallBtn.setOnClickListener(v -> setScaleSlider(0.85f));
        scaleNormBtn.setOnClickListener(v -> setScaleSlider(1.00f));
        scaleLargeBtn.setOnClickListener(v -> setScaleSlider(1.15f));
        preRow.addView(scaleSmallBtn, chipLp(true));
        preRow.addView(scaleNormBtn, chipLp(true));
        preRow.addView(scaleLargeBtn, chipLp(false));
        LinearLayout.LayoutParams preLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        preLp.bottomMargin = dp(12);
        scaleCard.addView(preRow, preLp);

        // Live Interactive Preview Box
        LinearLayout prevBox = new LinearLayout(this);
        prevBox.setOrientation(LinearLayout.VERTICAL);
        prevBox.setBackground(UiKit.boxHex(this, "#0a0e16", "#232e45", 12));
        prevBox.setPadding(dp(12), dp(10), dp(12), dp(10));

        previewTitleLbl = new TextView(this);
        previewTitleLbl.setText("Подъезд 1");
        previewTitleLbl.setTextColor(Color.parseColor("#f1f5f9"));
        previewTitleLbl.setTypeface(null, Typeface.BOLD);
        prevBox.addView(previewTitleLbl);

        previewSubLbl = new TextView(this);
        previewSubLbl.setText("● SIP онлайн • Предпросмотр масштаба");
        previewSubLbl.setTextColor(Color.parseColor("#10b981"));
        previewSubLbl.setPadding(0, dp(2), 0, dp(8));
        prevBox.addView(previewSubLbl);

        previewOpenBtn = new Button(this);
        previewOpenBtn.setText("ОТКРЫТЬ ДВЕРЬ");
        previewOpenBtn.setTextColor(Color.WHITE);
        previewOpenBtn.setTypeface(null, Typeface.BOLD);
        previewOpenBtn.setAllCaps(false);
        previewOpenBtn.setClickable(false);
        previewOpenBtn.setBackground(UiKit.boxHex(this, "#e11d48", null, 11));
        LinearLayout.LayoutParams poLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(42));
        poLp.bottomMargin = dp(7);
        prevBox.addView(previewOpenBtn, poLp);

        previewEvLbl = new TextView(this);
        previewEvLbl.setText("Принят • Сегодня, 14:22 • ▶ Архив");
        previewEvLbl.setTextColor(Color.parseColor("#cbd5e1"));
        previewEvLbl.setBackground(UiKit.boxHex(this, "#151b28", "#232d42", 8));
        previewEvLbl.setPadding(dp(10), dp(7), dp(10), dp(7));
        prevBox.addView(previewEvLbl);

        scaleCard.addView(prevBox);

        scaleSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                pendingUiScale = 0.80f + progress * 0.05f;
                refreshScalePreview(pendingUiScale);
                if (fromUser) scheduleAutoSave();
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });

        // Behavior & Video card
        LinearLayout behCard = makeCard(body, 1, "Видео и поведение кнопок",
            "видео hd sd качество поток дверь подтверждение защита 2 клика курьер длительность минуты");

        hintLabel(behCard, "Качество видеопотока по умолчанию:");
        LinearLayout qRow = new LinearLayout(this);
        qRow.setOrientation(LinearLayout.HORIZONTAL);
        qualHdBtn = chipBtn("HD (чётко)");
        qualSdBtn = chipBtn("SD (быстрее / экономия)");
        qualHdBtn.setOnClickListener(v -> { pendingLightStream = false; refreshQualityChips(); scheduleAutoSave(); });
        qualSdBtn.setOnClickListener(v -> { pendingLightStream = true; refreshQualityChips(); scheduleAutoSave(); });
        qRow.addView(qualHdBtn, chipLp(true));
        qRow.addView(qualSdBtn, chipLp(false));
        LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        qLp.bottomMargin = dp(10);
        behCard.addView(qRow, qLp);

        swConfirmOpen = switchRow(behCard,
            "Защита открытия двери (2 клика)",
            "Нужно нажать «Открыть» дважды за 3 секунды, чтобы не открыть случайно",
            Prefs.isConfirmOpen(this));

        hintLabel(behCard, "Длительность режима курьера (автооткрытие 1 звонка):");
        LinearLayout cRow = new LinearLayout(this);
        cRow.setOrientation(LinearLayout.HORIZONTAL);
        courierChipBtns.clear();
        for (int i = 0; i < COURIER_OPTS.length; i++) {
            final int mins = COURIER_OPTS[i];
            Button cb = chipBtn(mins + " мин");
            cb.setOnClickListener(v -> { pendingCourierMin = mins; refreshCourierChips(); scheduleAutoSave(); });
            cRow.addView(cb, chipLp(i < COURIER_OPTS.length - 1));
            courierChipBtns.add(cb);
        }
        behCard.addView(cRow);

        // Theme picker card (5 themes)
        LinearLayout thCard = makeCard(body, 1, "Тема оформления",
            "тема цвет палитра тёмная светлая dark light emerald violet amber obsidian theme");

        themeChipBtns.clear();
        for (UiKit.Theme th : UiKit.ALL_THEMES) {
            final UiKit.Theme tOpt = th;
            Button tb = new Button(this);
            tb.setText("●  " + tOpt.name);
            tb.setTextColor(Color.parseColor(tOpt.text));
            tb.setTextSize(sp(12.5f));
            tb.setTypeface(null, Typeface.BOLD);
            tb.setAllCaps(false);
            tb.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            tb.setPadding(dp(14), 0, dp(14), 0);
            tb.setTag(tOpt.id);
            tb.setOnClickListener(v -> {
                pendingThemeId = tOpt.id;
                refreshThemeButtons();
                refreshRestartFooter();
                scheduleAutoSave();
            });
            LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(40));
            tLp.bottomMargin = dp(6);
            thCard.addView(tb, tLp);
            themeChipBtns.add(tb);
        }
        refreshThemeButtons();
    }

    private void refreshThemeButtons() {
        for (int i = 0; i < UiKit.ALL_THEMES.length && i < themeChipBtns.size(); i++) {
            UiKit.Theme tOpt = UiKit.ALL_THEMES[i];
            Button b = themeChipBtns.get(i);
            boolean sel = tOpt.id.equals(pendingThemeId);
            b.setText((sel ? "✓  " : "●  ") + tOpt.name);
            b.setTextColor(Color.parseColor(tOpt.text));
            b.setBackground(UiKit.boxHex(this, tOpt.surface, sel ? tOpt.accent : tOpt.border, 10));
        }
    }

    private void refreshRestartFooter() {
        if (restartFooter == null) return;
        boolean scaleChanged = Math.abs(pendingUiScale - initialUiScale) >= 0.01f;
        boolean themeChanged = !pendingThemeId.equals(initialThemeId);
        boolean need = scaleChanged || themeChanged;
        restartFooter.setVisibility(need ? View.VISIBLE : View.GONE);
        if (need && restartApplyBtn != null) {
            if (themeChanged && scaleChanged) {
                restartApplyBtn.setText("↻ Применить тему и масштаб (" + Math.round(pendingUiScale * 100f) + "%)");
            } else if (themeChanged) {
                restartApplyBtn.setText("↻ Применить тему «" + UiKit.themeById(pendingThemeId).name + "»");
            } else {
                restartApplyBtn.setText("↻ Применить масштаб (" + Math.round(pendingUiScale * 100f) + "%)");
            }
        }
    }

    private Button chipBtn(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(sp(11.5f));
        b.setTypeface(null, Typeface.BOLD);
        b.setAllCaps(false);
        b.setMinimumWidth(0);
        b.setMinWidth(0);
        b.setPadding(dp(6), 0, dp(6), 0);
        return b;
    }

    private LinearLayout.LayoutParams chipLp(boolean rightGap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(38), 1f);
        if (rightGap) lp.rightMargin = dp(6);
        return lp;
    }

    private void setScaleSlider(float val) {
        pendingUiScale = val;
        int step = Math.max(0, Math.min(10, Math.round((val - 0.80f) / 0.05f)));
        scaleSeek.setProgress(step);
        refreshScalePreview(val);
        scheduleAutoSave();
    }

    private void refreshScalePreview(float sc) {
        int pct = Math.round(sc * 100f);
        scaleBadgeLbl.setText(pct + "%");
        UiKit.styleChip(this, scaleSmallBtn, Math.abs(sc - 0.85f) < 0.02f);
        UiKit.styleChip(this, scaleNormBtn, Math.abs(sc - 1.00f) < 0.02f);
        UiKit.styleChip(this, scaleLargeBtn, Math.abs(sc - 1.15f) < 0.02f);

        previewTitleLbl.setTextSize(15f * sc);
        previewSubLbl.setTextSize(11f * sc);
        previewOpenBtn.setTextSize(14.5f * sc);
        previewEvLbl.setTextSize(12f * sc);
        float factor = 0.65f + 0.35f * sc;
        int btnH = Math.round(44 * factor * getResources().getDisplayMetrics().density);
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) previewOpenBtn.getLayoutParams();
        if (lp != null) {
            lp.height = btnH;
            previewOpenBtn.setLayoutParams(lp);
        }
        refreshRestartFooter();
    }

    private void refreshQualityChips() {
        UiKit.styleChip(this, qualHdBtn, !pendingLightStream);
        UiKit.styleChip(this, qualSdBtn, pendingLightStream);
    }

    private void refreshCourierChips() {
        for (int i = 0; i < COURIER_OPTS.length && i < courierChipBtns.size(); i++) {
            UiKit.styleChip(this, courierChipBtns.get(i), COURIER_OPTS[i] == pendingCourierMin);
        }
    }

    // =========================================================================
    // TAB 2: CALLS & DND
    // =========================================================================
    private void buildCallsTab(LinearLayout body) {
        LinearLayout card = makeCard(body, 2, "Звонки, уведомления и тихие часы",
            "звонок звук рингтон мелодия вибрация тишина ночь не беспокоить dnd часы sip");

        swSoundCall = switchRow(card,
            "Звук звонка (рингтон)",
            "Проигрывать рингтон при входящем SIP-вызове с домофона",
            Prefs.isSoundOnCall(this));

        swVibrateCall = switchRow(card,
            "Вибрация при звонке",
            "Вибрировать до открытия двери или сброса (0 мс остановка)",
            Prefs.isVibrateOnCall(this));

        swDnd = switchRow(card,
            "Ночной режим «Не беспокоить»",
            "Отключает звук, вибрацию и пробуждение экрана в выбранные часы",
            Prefs.isDndEnabled(this));

        List<String> hours = new ArrayList<>();
        for (int h = 0; h < 24; h++) hours.add(String.format(Locale.US, "%02d:00", h));

        LinearLayout hRow = new LinearLayout(this);
        hRow.setOrientation(LinearLayout.HORIZONTAL);
        hRow.setPadding(0, dp(4), 0, 0);

        LinearLayout colStart = new LinearLayout(this);
        colStart.setOrientation(LinearLayout.VERTICAL);
        hintLabel(colStart, "Тишина с:");
        dndStartSpinner = new Spinner(this);
        dndStartSpinner.setBackground(UiKit.boxHex(this, "#161c2a", "#253047", 10));
        dndStartSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, hours));
        dndStartSpinner.setSelection(Math.max(0, Math.min(23, Prefs.getDndStartHour(this))));
        bindAutoSaveSpinner(dndStartSpinner);
        colStart.addView(dndStartSpinner, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
        LinearLayout.LayoutParams csLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        csLp.rightMargin = dp(8);
        hRow.addView(colStart, csLp);

        LinearLayout colEnd = new LinearLayout(this);
        colEnd.setOrientation(LinearLayout.VERTICAL);
        hintLabel(colEnd, "Тишина до:");
        dndEndSpinner = new Spinner(this);
        dndEndSpinner.setBackground(UiKit.boxHex(this, "#161c2a", "#253047", 10));
        dndEndSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, hours));
        dndEndSpinner.setSelection(Math.max(0, Math.min(23, Prefs.getDndEndHour(this))));
        bindAutoSaveSpinner(dndEndSpinner);
        colEnd.addView(dndEndSpinner, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
        hRow.addView(colEnd, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        card.addView(hRow);
    }

    // =========================================================================
    // TAB 3: INTERNAL SENSORS & 2D IMU RADAR
    // =========================================================================
    private void buildSensorsTab(LinearLayout body) {
        LinearLayout card = makeCard(body, 3, "🧪 Умное автооткрытие: RF-отпечаток (BLE + Wi-Fi) и датчики",
            "эксперимент датчики ble bluetooth wifi wi-fi отпечаток rf imu pdr позиция якорь координаты шаги компас барометр этаж gps приближение автооткрытие радар порог процент ползунок чувствительность сработка");

        TextView discBanner = new TextView(this);
        discBanner.setText("⚠ Экспериментальная функция: возможно самопроизвольное открытие двери. RF-режим (BLE + Wi-Fi + GPS + шаги + барометр) работает даже в кармане без привязки к повороту телефона.");
        discBanner.setTextColor(Color.parseColor("#fcd34d"));
        discBanner.setTextSize(sp(11));
        discBanner.setTypeface(null, Typeface.BOLD);
        discBanner.setBackground(UiKit.boxHex(this, "#281e0b", "#b45309", 9));
        discBanner.setPadding(dp(10), dp(7), dp(10), dp(7));
        LinearLayout.LayoutParams dbLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dbLp.bottomMargin = dp(8);
        card.addView(discBanner, dbLp);

        proxLiveStatusLbl = new TextView(this);
        proxLiveStatusLbl.setText("Статус: " + (Prefs.isProxEnabled(this) ? "Ожидание..." : "Выключено"));
        proxLiveStatusLbl.setTextColor(Color.parseColor("#93c5fd"));
        proxLiveStatusLbl.setTextSize(sp(12));
        proxLiveStatusLbl.setTypeface(null, Typeface.BOLD);
        proxLiveStatusLbl.setBackground(UiKit.boxHex(this, "#0d1a30", "#233a63", 9));
        proxLiveStatusLbl.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stLp.bottomMargin = dp(8);
        card.addView(proxLiveStatusLbl, stLp);

        imuRadarView = new ImuRadarView(this);
        LinearLayout.LayoutParams radLp = new LinearLayout.LayoutParams(dp(204), dp(204));
        radLp.gravity = Gravity.CENTER_HORIZONTAL;
        radLp.bottomMargin = dp(6);
        card.addView(imuRadarView, radLp);

        proxCoordsLbl = new TextView(this);
        proxCoordsLbl.setText("Встаньте у подъезда и нажмите «1. Запомнить подъезд»");
        proxCoordsLbl.setTextColor(Color.parseColor("#cbd5e1"));
        proxCoordsLbl.setTextSize(sp(11));
        proxCoordsLbl.setGravity(Gravity.CENTER);
        proxCoordsLbl.setPadding(0, 0, 0, dp(6));
        card.addView(proxCoordsLbl);

        proxHealthLbl = new TextView(this);
        proxHealthLbl.setTextColor(Color.parseColor("#94a3b8"));
        proxHealthLbl.setTextSize(sp(10.5f));
        proxHealthLbl.setGravity(Gravity.CENTER);
        proxHealthLbl.setPadding(0, 0, 0, dp(8));
        card.addView(proxHealthLbl);

        Button anchorBtn = btn(card, "📍 1. Запомнить подъезд (4с скан Wi-Fi + BLE)", "#10b981", "#34d399", "#ffffff");
        anchorBtn.setOnClickListener(v -> anchorPhonePositionHere());

        Button homeAnchorBtn = btn(card, "🏠 2. Запомнить квартиру (защита от ложных дома)", "#172033", "#2b3b5c", "#cbd5e1");
        homeAnchorBtn.setOnClickListener(v -> anchorHomeApartmentHere());

        Button testArmBtn = btn(card, "⚡ Взвести сейчас (быстрый тест у двери)", "#2c200b", "#b45309", "#fcd34d");
        testArmBtn.setOnClickListener(v -> forceArmForTestNow());

        swProxEnabled = switchRow(card,
            "Включить автооткрытие при подходе",
            "Без GPS/ГЛОНАСС — работает по Wi-Fi роутерам и BLE-маякам подъезда",
            Prefs.isProxEnabled(this));
        swProxEnabled.setOnCheckedChangeListener((btnView, isChecked) -> {
            if (suppressProxSwitch || suppressAutoSave) return;
            if (isChecked) {
                suppressProxSwitch = true;
                swProxEnabled.setChecked(false);
                suppressProxSwitch = false;
                UiKit.showExperimentalDisclaimerDialog(
                    this,
                    () -> {
                        suppressProxSwitch = true;
                        swProxEnabled.setChecked(true);
                        suppressProxSwitch = false;
                        requestAllRfPermissions(false);
                        scheduleAutoSave();
                    },
                    () -> {}
                );
            } else {
                scheduleAutoSave();
            }
        });

        hintLabel(card, "Режим работы:");
        proxModeSpinner = new Spinner(this);
        proxModeSpinner.setBackground(UiKit.boxHex(this, "#161c2a", "#253047", 10));
        String[] modes = {
            "RF-отпечаток: Wi-Fi + BLE (без GPS) ★",
            "Появление Wi-Fi / BLE у двери (простой)",
            "Двойной поворот телефона (жест)",
            "Внутренние датчики (PCA радар)"
        };
        proxModeSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, modes));
        int curMode = Prefs.getProxMode(this);
        int modeIdx = 0;
        for (int i = 0; i < MODE_VALUES.length; i++) {
            if (MODE_VALUES[i] == curMode) { modeIdx = i; break; }
        }
        proxModeSpinner.setSelection(modeIdx);
        bindAutoSaveSpinner(proxModeSpinner);
        LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42));
        mLp.bottomMargin = dp(10);
        card.addView(proxModeSpinner, mLp);

        // --- FINE-GRAINED RF THRESHOLD SLIDER (35% .. 95%, step 1%) ---
        LinearLayout rfBox = new LinearLayout(this);
        rfBox.setOrientation(LinearLayout.VERTICAL);
        rfBox.setBackground(UiKit.boxHex(this, theme.inputBg, theme.border, 12));
        rfBox.setPadding(dp(12), dp(10), dp(12), dp(10));

        LinearLayout rfHdr = new LinearLayout(this);
        rfHdr.setOrientation(LinearLayout.HORIZONTAL);
        rfHdr.setGravity(Gravity.CENTER_VERTICAL);
        TextView rfTitle = new TextView(this);
        rfTitle.setText("Порог сработки открытия (RF)");
        rfTitle.setTextColor(Color.parseColor(theme.text));
        rfTitle.setTextSize(sp(12.5f));
        rfTitle.setTypeface(null, Typeface.BOLD);
        rfHdr.addView(rfTitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        rfThreshBadgeLbl = new TextView(this);
        rfThreshBadgeLbl.setTextColor(Color.parseColor(theme.isLight ? "#b45309" : "#fcd34d"));
        rfThreshBadgeLbl.setTextSize(sp(12.5f));
        rfThreshBadgeLbl.setTypeface(null, Typeface.BOLD);
        rfThreshBadgeLbl.setBackground(UiKit.boxHex(this, theme.isLight ? "#fef3c7" : "#2c200b", "#f59e0b", 8));
        rfThreshBadgeLbl.setPadding(dp(10), dp(3), dp(10), dp(3));
        rfHdr.addView(rfThreshBadgeLbl);
        rfBox.addView(rfHdr);

        rfThreshSeek = new SeekBar(this);
        rfThreshSeek.setMax(RF_THRESH_MAX - RF_THRESH_MIN);
        rfThreshSeek.setProgress(Math.max(0, Math.min(RF_THRESH_MAX - RF_THRESH_MIN, pendingRfThreshPct - RF_THRESH_MIN)));
        if (rfThreshSeek.getProgressDrawable() != null) {
            rfThreshSeek.getProgressDrawable().setColorFilter(Color.parseColor("#f59e0b"), PorterDuff.Mode.SRC_IN);
        }
        if (rfThreshSeek.getThumb() != null) {
            rfThreshSeek.getThumb().setColorFilter(Color.parseColor("#fcd34d"), PorterDuff.Mode.SRC_IN);
        }
        LinearLayout.LayoutParams rSkLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rSkLp.topMargin = dp(8);
        rSkLp.bottomMargin = dp(2);
        rfBox.addView(rfThreshSeek, rSkLp);

        LinearLayout rfBounds = new LinearLayout(this);
        rfBounds.setOrientation(LinearLayout.HORIZONTAL);
        TextView rBL = new TextView(this); rBL.setText("35% (дальше)"); rBL.setTextColor(Color.parseColor(theme.textSub)); rBL.setTextSize(sp(10f));
        TextView rBM = new TextView(this); rBM.setText("70% (оптим.)"); rBM.setTextColor(Color.parseColor(theme.textSub)); rBM.setTextSize(sp(10f)); rBM.setGravity(Gravity.CENTER);
        TextView rBR = new TextView(this); rBR.setText("95% (вплотную)"); rBR.setTextColor(Color.parseColor(theme.textSub)); rBR.setTextSize(sp(10f)); rBR.setGravity(Gravity.END);
        rfBounds.addView(rBL, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        rfBounds.addView(rBM, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        rfBounds.addView(rBR, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        rfBox.addView(rfBounds);

        rfThreshHintLbl = new TextView(this);
        rfThreshHintLbl.setTextColor(Color.parseColor(theme.textSub));
        rfThreshHintLbl.setTextSize(sp(10.5f));
        rfThreshHintLbl.setPadding(0, dp(5), 0, dp(8));
        rfBox.addView(rfThreshHintLbl);

        LinearLayout rfPreRow = new LinearLayout(this);
        rfPreRow.setOrientation(LinearLayout.HORIZONTAL);
        rfPreFarBtn = chipBtn("Раньше 55%");
        rfPreOptBtn = chipBtn("Оптим. 70%");
        rfPreCloseBtn = chipBtn("Вплотную 82%");
        rfPreFarBtn.setOnClickListener(v -> setRfThresholdSlider(55));
        rfPreOptBtn.setOnClickListener(v -> setRfThresholdSlider(70));
        rfPreCloseBtn.setOnClickListener(v -> setRfThresholdSlider(82));
        rfPreRow.addView(rfPreFarBtn, chipLp(true));
        rfPreRow.addView(rfPreOptBtn, chipLp(true));
        rfPreRow.addView(rfPreCloseBtn, chipLp(false));
        rfBox.addView(rfPreRow);

        rfThreshSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                pendingRfThreshPct = RF_THRESH_MIN + progress;
                refreshRfThreshUi();
                if (fromUser) scheduleAutoSave();
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        refreshRfThreshUi();

        LinearLayout.LayoutParams rfBoxLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rfBoxLp.bottomMargin = dp(10);
        card.addView(rfBox, rfBoxLp);

        hintLabel(card, "Частота обработки Wi-Fi:");
        proxWifiSpeedSpinner = new Spinner(this);
        proxWifiSpeedSpinner.setBackground(UiKit.boxHex(this, "#161c2a", "#253047", 10));
        String[] wifiSpdOpts = {
            "Турбо: каждые 2–4с (макс. скорость)",
            "Быстро: каждые 5–8с ★ (оптимально)",
            "Эконом: каждые 12–16с"
        };
        proxWifiSpeedSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, wifiSpdOpts));
        proxWifiSpeedSpinner.setSelection(Prefs.getProxWifiSpeed(this));
        bindAutoSaveSpinner(proxWifiSpeedSpinner);
        LinearLayout.LayoutParams wsLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42));
        wsLp.bottomMargin = dp(8);
        card.addView(proxWifiSpeedSpinner, wsLp);

        LinearLayout r1 = new LinearLayout(this);
        r1.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout colRad = new LinearLayout(this);
        colRad.setOrientation(LinearLayout.VERTICAL);
        hintLabel(colRad, "Радиус у двери:");
        proxRadiusSpinner = new Spinner(this);
        proxRadiusSpinner.setBackground(UiKit.boxHex(this, "#161c2a", "#253047", 10));
        List<String> rLbls = new ArrayList<>();
        int curRad = Prefs.getProxRadiusMeters(this);
        int rSel = 1;
        for (int i = 0; i < RADIUS_OPTS.length; i++) {
            rLbls.add(RADIUS_OPTS[i] + " м");
            if (RADIUS_OPTS[i] == curRad) rSel = i;
        }
        proxRadiusSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, rLbls));
        proxRadiusSpinner.setSelection(rSel);
        bindAutoSaveSpinner(proxRadiusSpinner);
        colRad.addView(proxRadiusSpinner, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
        LinearLayout.LayoutParams crLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        crLp.rightMargin = dp(8);
        r1.addView(colRad, crLp);

        LinearLayout colAway = new LinearLayout(this);
        colAway.setOrientation(LinearLayout.VERTICAL);
        hintLabel(colAway, "Отход для взвода:");
        proxAwaySpinner = new Spinner(this);
        proxAwaySpinner.setBackground(UiKit.boxHex(this, "#161c2a", "#253047", 10));
        List<String> aLbls = new ArrayList<>();
        int curAway = Prefs.getProxAwayMeters(this);
        int aSel = 1;
        for (int i = 0; i < AWAY_OPTS.length; i++) {
            aLbls.add(AWAY_OPTS[i] + " м");
            if (AWAY_OPTS[i] == curAway) aSel = i;
        }
        proxAwaySpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, aLbls));
        proxAwaySpinner.setSelection(aSel);
        bindAutoSaveSpinner(proxAwaySpinner);
        colAway.addView(proxAwaySpinner, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
        r1.addView(colAway, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams r1Lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        r1Lp.bottomMargin = dp(8);
        card.addView(r1, r1Lp);

        LinearLayout r2 = new LinearLayout(this);
        r2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout colStep = new LinearLayout(this);
        colStep.setOrientation(LinearLayout.VERTICAL);
        hintLabel(colStep, "Длина шага:");
        proxStepSpinner = new Spinner(this);
        proxStepSpinner.setBackground(UiKit.boxHex(this, "#161c2a", "#253047", 10));
        String[] stepLbls = {"0.65 м", "0.72 м", "0.80 м"};
        float curStep = Prefs.getProxStepMeters(this);
        int sSel = 1;
        for (int i = 0; i < STEP_OPTS.length; i++) {
            if (Math.abs(STEP_OPTS[i] - curStep) < 0.03f) sSel = i;
        }
        proxStepSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, stepLbls));
        proxStepSpinner.setSelection(sSel);
        bindAutoSaveSpinner(proxStepSpinner);
        colStep.addView(proxStepSpinner, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
        LinearLayout.LayoutParams csLp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        csLp2.rightMargin = dp(8);
        r2.addView(colStep, csLp2);

        LinearLayout colSens = new LinearLayout(this);
        colSens.setOrientation(LinearLayout.VERTICAL);
        hintLabel(colSens, "Чувств. жеста (поворот):");
        proxSensSpinner = new Spinner(this);
        proxSensSpinner.setBackground(UiKit.boxHex(this, "#161c2a", "#253047", 10));
        String[] sensOpts = {"Строгий", "Оптим.", "Мягкий"};
        proxSensSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, sensOpts));
        proxSensSpinner.setSelection(Math.max(0, Math.min(2, Prefs.getProxGyroSensitivity(this))));
        bindAutoSaveSpinner(proxSensSpinner);
        colSens.addView(proxSensSpinner, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
        r2.addView(colSens, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams r2Lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        r2Lp.bottomMargin = dp(10);
        card.addView(r2, r2Lp);

        hintLabel(card, "Опционально — GPS-точка (для Гибрида и GPS-режима):");
        LinearLayout coordRow = new LinearLayout(this);
        coordRow.setOrientation(LinearLayout.HORIZONTAL);
        eHomeLat = new EditText(this);
        eHomeLat.setHint("Широта");
        eHomeLat.setHintTextColor(Color.parseColor("#5d6a82"));
        eHomeLat.setTextColor(Color.parseColor("#f1f5f9"));
        eHomeLat.setTextSize(sp(12.5f));
        eHomeLat.setSingleLine(true);
        eHomeLat.setBackground(UiKit.boxHex(this, "#161c2a", "#253047", 9));
        eHomeLat.setPadding(dp(10), dp(9), dp(10), dp(9));
        LinearLayout.LayoutParams latLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        latLp.rightMargin = dp(6);
        coordRow.addView(eHomeLat, latLp);
        bindAutoSaveText(eHomeLat);

        eHomeLon = new EditText(this);
        eHomeLon.setHint("Долгота");
        eHomeLon.setHintTextColor(Color.parseColor("#5d6a82"));
        eHomeLon.setTextColor(Color.parseColor("#f1f5f9"));
        eHomeLon.setTextSize(sp(12.5f));
        eHomeLon.setSingleLine(true);
        eHomeLon.setBackground(UiKit.boxHex(this, "#161c2a", "#253047", 9));
        eHomeLon.setPadding(dp(10), dp(9), dp(10), dp(9));
        coordRow.addView(eHomeLon, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        bindAutoSaveText(eHomeLon);
        LinearLayout.LayoutParams cRowLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cRowLp.bottomMargin = dp(8);
        card.addView(coordRow, cRowLp);

        grabLocBtn = btn(card, "📡 Записать GPS-точку (опционально)", "#112240", "#3b82f6", "#93c5fd");
        grabLocBtn.setOnClickListener(v -> grabCurrentLocation());

        Button actPermBtn = btn(card, "📶 Выдать права (Wi-Fi / Геолокация / Bluetooth)", "#112240", "#3b82f6", "#93c5fd");
        actPermBtn.setOnClickListener(v -> requestAllRfPermissions(true));

        bgPermBtn = btn(card, "🌍 Разрешить работу в фоне («Всегда»)", "#172033", "#2b3b5c", "#cbd5e1");
        bgPermBtn.setOnClickListener(v -> requestBgLocationPerm());

        battOptBtn = btn(card, "🔋 Отключить сон / оптимизацию батареи", "#172033", "#2b3b5c", "#cbd5e1");
        battOptBtn.setOnClickListener(v -> requestIgnoreBatteryOpt());

        Button devWifiBtn = btn(card, "⚡ Убрать лимит Wi-Fi в фоне (Для разработчиков)", "#172033", "#2b3b5c", "#93c5fd");
        devWifiBtn.setOnClickListener(v -> openDevWifiThrottleSettings());

        hintLabel(card, "Лог фона (последние события с выключенным экраном):");
        proxDiagLogLbl = new TextView(this);
        proxDiagLogLbl.setText(SipForegroundService.getBgLogText());
        proxDiagLogLbl.setTextColor(Color.parseColor("#94a3b8"));
        proxDiagLogLbl.setTextSize(sp(10f));
        proxDiagLogLbl.setTypeface(Typeface.MONOSPACE);
        proxDiagLogLbl.setBackground(UiKit.boxHex(this, "#080c14", "#1e293b", 9));
        proxDiagLogLbl.setPadding(dp(9), dp(8), dp(9), dp(8));
        LinearLayout.LayoutParams dlLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dlLp.bottomMargin = dp(8);
        card.addView(proxDiagLogLbl, dlLp);

        Button copyLogBtn = btn(card, "📋 Скопировать лог фона", "#161c2a", "#253047", "#cbd5e1");
        copyLogBtn.setOnClickListener(v -> {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("domru_bg_log", SipForegroundService.getBgLogText()));
                    Toast.makeText(this, "Лог скопирован ✓", Toast.LENGTH_SHORT).show();
                }
            } catch (Exception ignored) {}
        });
    }

    // =========================================================================
    // TAB 4: IN-APP UPDATES
    // =========================================================================
    private void buildUpdatesTab(LinearLayout body) {
        LinearLayout card = makeCard(body, 4, "Обновления с GitHub (v" + APP_VERSION + ")",
            "обновление апдейт версия github apk скачать релиз проверить установить");

        swUpdOnStart = switchRow(card,
            "Проверять обновления при запуске",
            "Тихо проверять наличие новой версии на GitHub при старте",
            Prefs.isCheckUpdatesOnStart(this));

        updStatusLbl = new TextView(this);
        updStatusLbl.setText("Обновления скачиваются и устанавливаются прямо внутри приложения с автоудалением временного APK");
        updStatusLbl.setTextColor(Color.parseColor("#94a3b8"));
        updStatusLbl.setTextSize(sp(11.5f));
        updStatusLbl.setPadding(0, dp(4), 0, dp(8));
        card.addView(updStatusLbl);

        updProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        updProgressBar.setMax(100);
        updProgressBar.setProgress(0);
        updProgressBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(10));
        pbLp.bottomMargin = dp(8);
        card.addView(updProgressBar, pbLp);

        checkUpdBtn = btn(card, "Проверить обновления", "#112240", "#3b82f6", "#93c5fd");
        dlApkBtn = btn(card, "⬇ Установить обновление", "#10b981", "#34d399", "#ffffff");
        dlApkBtn.setVisibility(View.GONE);
        Button ghBtn = btn(card, "Открыть GitHub Releases (браузер)", "#161c2a", "#253047", "#cbd5e1");

        checkUpdBtn.setOnClickListener(v -> doCheckUpdates());
        dlApkBtn.setOnClickListener(v -> startInAppUpdate());
        ghBtn.setOnClickListener(v ->
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/" + GITHUB_REPO + "/releases")))
        );

        LinearLayout fbCard = makeCard(body, 4, "💬 Обратная связь и опрос",
            "отзыв фидбек опрос идея баг предложение оценить feedback survey форма");
        TextView fbDesc = new TextView(this);
        fbDesc.setText("Поделитесь мнением, идеями или найденными багами. Анонимно — отправляются только поля, которые вы заполните (без токенов и адресов).");
        fbDesc.setTextColor(Color.parseColor(theme.textSub));
        fbDesc.setTextSize(sp(11.5f));
        fbDesc.setPadding(0, 0, 0, dp(10));
        fbCard.addView(fbDesc);

        Button fbBtn = btn(fbCard, "💬 Пройти опрос / оставить отзыв", theme.accentBg, theme.accent, theme.accentText);
        fbBtn.setOnClickListener(v -> FeedbackDialog.show(this, false));

        Button fbWebBtn = btn(fbCard, "Открыть Google Форму в браузере", theme.inputBg, theme.border, theme.text);
        fbWebBtn.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(FeedbackDialog.FORM_VIEW_URL)));
            } catch (Exception ignored) {}
        });
    }

    // =========================================================================
    // FILTERING, SYNC & SAVE
    // =========================================================================
    private void applyFilter() {
        String q = searchEt.getText().toString().trim().toLowerCase(Locale.ROOT);
        boolean searching = !q.isEmpty();
        int visibleCount = 0;

        for (int i = 0; i < tabButtons.size(); i++) {
            UiKit.styleChip(this, tabButtons.get(i), !searching && (i == activeTab));
        }

        for (SettingCard sc : cards) {
            boolean show = searching ? sc.keywords.contains(q) : (sc.tabIndex == activeTab);
            sc.view.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) visibleCount++;
        }
        emptySearchLbl.setVisibility(visibleCount == 0 ? View.VISIBLE : View.GONE);
    }

    private void syncUiToCurrentAccount() {
        if (currentAccIdx < 0 || currentAccIdx >= accounts.size()) return;
        Prefs.Account a = accounts.get(currentAccIdx);
        a.label = eLabel.getText().toString().trim();
        if (a.label.isEmpty()) a.label = "Подъезд " + (currentAccIdx + 1);
        a.token = eToken.getText().toString().trim();
        a.placeId = ePlace.getText().toString().trim();
        a.doorId = eDoor.getText().toString().trim();
        a.cameraId = eCam.getText().toString().trim();
        String op = eOp.getText().toString().trim();
        a.operator = op.isEmpty() ? "2" : op;
        try {
            String sLat = eHomeLat.getText().toString().trim().replace(',', '.');
            String sLon = eHomeLon.getText().toString().trim().replace(',', '.');
            if (!sLat.isEmpty() && !sLon.isEmpty()) {
                a.homeLat = Double.parseDouble(sLat);
                a.homeLon = Double.parseDouble(sLon);
            } else {
                a.homeLat = Double.NaN;
                a.homeLon = Double.NaN;
            }
        } catch (Exception ignored) {}
    }

    private void loadAccountToUi(Prefs.Account a) {
        boolean prevSup = suppressAutoSave;
        suppressAutoSave = true;
        eLabel.setText(a.label);
        eToken.setText(a.token);
        ePlace.setText(a.placeId);
        eDoor.setText(a.doorId);
        eCam.setText(a.cameraId);
        eOp.setText(a.operator.isEmpty() ? "2" : a.operator);
        if (a.hasHomeLocation()) {
            eHomeLat.setText(String.format(Locale.US, "%.6f", a.homeLat));
            eHomeLon.setText(String.format(Locale.US, "%.6f", a.homeLon));
        } else {
            eHomeLat.setText("");
            eHomeLon.setText("");
        }
        smsTargetLbl.setText("Настраивается: " + (a.label.isEmpty() ? "Домофон" : a.label));
        suppressAutoSave = prevSup;
    }

    private void scheduleAutoSave() {
        if (suppressAutoSave) return;
        hasUnsaved = true;
        ui.removeCallbacks(autoSaveRunnable);
        statusLbl.setText("◌ Сохранение через 3с...");
        statusLbl.setTextColor(Color.parseColor("#f59e0b"));
        ui.postDelayed(autoSaveRunnable, 3000L);
    }

    private static String credsSignature(Prefs.Account a) {
        if (a == null) return "";
        return (a.id != null ? a.id : "") + "|"
            + (a.token != null ? a.token : "") + "|"
            + (a.placeId != null ? a.placeId : "") + "|"
            + (a.doorId != null ? a.doorId : "") + "|"
            + (a.cameraId != null ? a.cameraId : "") + "|"
            + (a.operator != null ? a.operator : "");
    }

    private Prefs.Account findAccountById(String id) {
        if (id == null) return null;
        for (Prefs.Account a : accounts) {
            if (id.equals(a.id)) return a;
        }
        return null;
    }

    private void commitAutoSave() {
        saveSettingsInternal(true);
    }

    private void saveSettingsInternal(boolean restartService) {
        ui.removeCallbacks(autoSaveRunnable);
        syncUiToCurrentAccount();

        // If user entered via "+ Добавить" and never configured the blank draft, don't save an empty draft as active
        if (isAddingDraftAccount && accounts.size() > 1) {
            Prefs.Account cur = accounts.get(currentAccIdx);
            if (!cur.isReady() && cur.token.isEmpty() && cur.placeId.isEmpty() && cur.doorId.isEmpty()) {
                accounts.remove(currentAccIdx);
                currentAccIdx = 0;
                isAddingDraftAccount = false;
            } else {
                isAddingDraftAccount = false;
            }
        }

        // CRITICAL: preserve any RF fingerprint / anchor written asynchronously by SipForegroundService!
        List<Prefs.Account> persisted = Prefs.getAccounts(this);
        for (Prefs.Account mem : accounts) {
            for (Prefs.Account disk : persisted) {
                if (mem.id != null && mem.id.equals(disk.id)) {
                    if (disk.rfFingerprintJson != null && !disk.rfFingerprintJson.isEmpty()) {
                        mem.rfFingerprintJson = disk.rfFingerprintJson;
                    }
                    if (disk.anchorPressure > 100f) mem.anchorPressure = disk.anchorPressure;
                    if (disk.anchorMagNorm > 1f) mem.anchorMagNorm = disk.anchorMagNorm;
                    break;
                }
            }
        }

        Prefs.Account activeAcc = accounts.get(currentAccIdx);
        String newCredsSig = credsSignature(activeAcc);
        boolean credsChanged = !newCredsSig.equals(savedCredsSig);
        savedCredsSig = newCredsSig;

        Prefs.saveAccounts(this, accounts, activeAcc.id);
        Prefs.setUiScale(this, pendingUiScale);
        Prefs.setThemeId(this, pendingThemeId);
        Prefs.saveGlobalSettings(
            this,
            swConfirmOpen.isChecked(),
            pendingLightStream,
            swSoundCall.isChecked(),
            swVibrateCall.isChecked(),
            pendingCourierMin,
            swDnd.isChecked(),
            dndStartSpinner.getSelectedItemPosition(),
            dndEndSpinner.getSelectedItemPosition(),
            swUpdOnStart.isChecked()
        );
        int rIdx = Math.max(0, Math.min(RADIUS_OPTS.length - 1, proxRadiusSpinner.getSelectedItemPosition()));
        int aIdx = Math.max(0, Math.min(AWAY_OPTS.length - 1, proxAwaySpinner.getSelectedItemPosition()));
        int sIdx = Math.max(0, Math.min(STEP_OPTS.length - 1, proxStepSpinner.getSelectedItemPosition()));
        boolean proxOn = swProxEnabled.isChecked();
        int mPos = Math.max(0, Math.min(MODE_VALUES.length - 1, proxModeSpinner.getSelectedItemPosition()));
        int proxMode = MODE_VALUES[mPos];
        Prefs.saveProxSettings(
            this, proxOn, RADIUS_OPTS[rIdx], AWAY_OPTS[aIdx], STEP_OPTS[sIdx],
            proxMode, proxSensSpinner.getSelectedItemPosition()
        );
        Prefs.setProxRfThresholdPct(this, pendingRfThreshPct);
        if (proxWifiSpeedSpinner != null) {
            Prefs.setProxWifiSpeed(this, proxWifiSpeedSpinner.getSelectedItemPosition());
        }
        hasUnsaved = false;
        if (restartService) {
            if (credsChanged) {
                SipForegroundService.startOrRefresh(this);
            } else {
                SipForegroundService.refreshProxOnly(this);
            }
        }
        statusLbl.setText("✓ Сохранено автоматически");
        statusLbl.setTextColor(Color.parseColor("#34d399"));
    }

    private void closeSafely() {
        if (hasUnsaved) commitAutoSave();
        finish();
    }

    @Override
    public void onBackPressed() {
        closeSafely();
    }

    private void setRfThresholdSlider(int pct) {
        pendingRfThreshPct = Math.max(RF_THRESH_MIN, Math.min(RF_THRESH_MAX, pct));
        if (rfThreshSeek != null) {
            rfThreshSeek.setProgress(pendingRfThreshPct - RF_THRESH_MIN);
        }
        refreshRfThreshUi();
        scheduleAutoSave();
    }

    private void refreshRfThreshUi() {
        if (rfThreshBadgeLbl != null) {
            rfThreshBadgeLbl.setText(pendingRfThreshPct + "%");
        }
        if (rfThreshHintLbl != null) {
            if (pendingRfThreshPct <= 55) {
                rfThreshHintLbl.setText("Ранняя сработка — открывает заранее, но во дворе возможны срабатывания издалека");
            } else if (pendingRfThreshPct <= 74) {
                rfThreshHintLbl.setText("Оптимально — баланс между быстрым открытием у двери и защитой от сработок с 30–50 м");
            } else {
                rfThreshHintLbl.setText("Вплотную к двери — сработает только рядом с подъездом (минимум ложных открытий)");
            }
        }
        if (rfPreFarBtn != null) UiKit.styleChip(this, rfPreFarBtn, pendingRfThreshPct == 55);
        if (rfPreOptBtn != null) UiKit.styleChip(this, rfPreOptBtn, pendingRfThreshPct == 70);
        if (rfPreCloseBtn != null) UiKit.styleChip(this, rfPreCloseBtn, pendingRfThreshPct == 82);
        if (imuRadarView != null) {
            imuRadarView.setThresholdPreview(pendingRfThreshPct);
        }
    }

    private void anchorPhonePositionHere() {
        if (!swProxEnabled.isChecked()) {
            UiKit.showExperimentalDisclaimerDialog(
                this,
                () -> {
                    suppressProxSwitch = true;
                    swProxEnabled.setChecked(true);
                    suppressProxSwitch = false;
                    doAnchorNow();
                },
                () -> {}
            );
        } else {
            doAnchorNow();
        }
    }

    private void doAnchorNow() {
        if (!ProximityGyroController.hasFineLocationPermission(this) || !ProximityGyroController.hasBleScanPermission(this)) {
            requestAllRfPermissions(true);
            Toast.makeText(this, "Сначала выдайте права, затем нажмите ещё раз!", Toast.LENGTH_LONG).show();
            return;
        }
        // Save WITHOUT sending conflicting ACTION_RESTART_SIP!
        saveSettingsInternal(false);
        SipForegroundService.anchorCurrentPositionNow(this);
        Toast.makeText(this, "Сканирую Wi-Fi и BLE подъезда (4 сек)...", Toast.LENGTH_SHORT).show();
    }

    private void anchorHomeApartmentHere() {
        if (!ProximityGyroController.hasFineLocationPermission(this)) {
            requestAllRfPermissions(true);
            return;
        }
        saveSettingsInternal(false);
        SipForegroundService.anchorHomeApartmentNow(this);
        Toast.makeText(this, "Запоминаю Wi-Fi квартиры (3.5 сек)...", Toast.LENGTH_SHORT).show();
    }

    private void forceArmForTestNow() {
        if (!swProxEnabled.isChecked()) {
            suppressProxSwitch = true;
            swProxEnabled.setChecked(true);
            suppressProxSwitch = false;
        }
        saveSettingsInternal(false);
        SipForegroundService.forceArmForTestNow(this);
        Toast.makeText(this, "Взведён для теста! Подойдите к двери.", Toast.LENGTH_SHORT).show();
    }

    private void requestBgLocationPerm() {
        if (Build.VERSION.SDK_INT < 29) {
            Toast.makeText(this, "Фоновая геолокация уже доступна ✓", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!ProximityGyroController.hasFineLocationPermission(this)) {
            requestAllRfPermissions(true);
            return;
        }
        if (ProximityGyroController.hasBackgroundLocationPermission(this)) {
            Toast.makeText(this, "Геолокация в фоне («Всегда») уже выдана ✓", Toast.LENGTH_SHORT).show();
            return;
        }
        if (askedBgLocOnce && !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
            try {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
                Toast.makeText(this, "Разрешения → Местоположение → Разрешить в любом режиме", Toast.LENGTH_LONG).show();
                return;
            } catch (Exception ignored) {}
        }
        askedBgLocOnce = true;
        requestPermissions(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, REQ_BG_LOC_PERM);
    }

    private void requestIgnoreBatteryOpt() {
        if (Build.VERSION.SDK_INT < 23) return;
        if (ProximityGyroController.isIgnoringBatteryOptimizations(this)) {
            Toast.makeText(this, "Работа без ограничений батареи уже включена ✓", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {}
        }
    }

    private void openDevWifiThrottleSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
            Toast.makeText(this, "Найдите «Ограничение сканирования Wi-Fi» и ВЫКЛЮЧИТЕ его!", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "Включите «Параметры разработчика» (7 раз по Номеру сборки), затем выключите «Ограничение сканирования Wi-Fi»", Toast.LENGTH_LONG).show();
            try { startActivity(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)); } catch (Exception ignored) {}
        }
    }

    private void refreshProxHealthBadges() {
        if (proxHealthLbl == null) return;
        boolean locOk = ProximityGyroController.hasFineLocationPermission(this);
        boolean bleOk = ProximityGyroController.hasBleScanPermission(this);
        boolean bgOk = ProximityGyroController.hasBackgroundLocationPermission(this);
        boolean battOk = ProximityGyroController.isIgnoringBatteryOptimizations(this);
        proxHealthLbl.setText(
            (locOk ? "✓ Wi-Fi/Гео" : "✕ Wi-Fi/Гео")
            + "  •  " + (bleOk ? "✓ BLE" : "✕ BLE")
            + "  •  " + (bgOk ? "✓ Фон" : "⚠ Фон")
            + "  •  " + (battOk ? "✓ Батарея" : "⚠ Сон")
        );
        proxHealthLbl.setTextColor(Color.parseColor((locOk && bleOk && bgOk && battOk) ? "#34d399" : "#f59e0b"));
    }

    private void requestAllRfPermissions(boolean showAlreadyToast) {
        List<String> needed = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_SCAN);
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT);
            }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            if (checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.ACTIVITY_RECOGNITION);
            }
        }
        if (!needed.isEmpty()) {
            requestPermissions(needed.toArray(new String[0]), REQ_RF_PERMS);
        } else if (showAlreadyToast) {
            Toast.makeText(this, "Все права (Bluetooth + GPS + Шаги) уже выданы ✓", Toast.LENGTH_SHORT).show();
        }
    }

    private void updateImuUi(
        String st, float x, float y, float z, float heading, int steps,
        boolean inZone, boolean armed, boolean anchored, boolean hasBaro,
        float gpsDist, boolean rfMode, boolean calibrating, int rfPct, int rfThresh,
        int bleM, int bleT, int wifiM, int wifiT,
        int homePct, boolean hasHomeRf, boolean onHomeWifi, int wifiAgeSec, boolean wifiThrottled
    ) {
        if (proxLiveStatusLbl != null && st != null && !st.isEmpty()) {
            proxLiveStatusLbl.setText("Статус: " + st);
            proxLiveStatusLbl.setTextColor(Color.parseColor(
                calibrating ? "#fcd34d" : (onHomeWifi ? "#94a3b8" : (inZone ? "#34d399" : (armed ? "#f59e0b" : "#93c5fd")))
            ));
        }
        if (proxCoordsLbl != null) {
            if (rfMode || calibrating) {
                String ageStr = (wifiAgeSec >= 0) ? (wifiAgeSec + "с назад") : "—";
                String homeStr = onHomeWifi ? "На дом. Wi-Fi" : (hasHomeRf ? ("Квартира " + homePct + "%") : "не задана");
                String thrStr = wifiThrottled ? " • ⚠ Лимит Wi-Fi" : "";
                proxCoordsLbl.setText(String.format(
                    Locale.US, "Wi-Fi: %d/%d (%s) • BLE: %d/%d • Дом: %s%s",
                    wifiM, wifiT, ageStr, bleM, bleT, homeStr, thrStr
                ));
            } else {
                String zStr = hasBaro ? String.format(Locale.US, "%+.1f м", z) : "нет баро";
                proxCoordsLbl.setText(String.format(
                    Locale.US, "X: %+.1f м • Y: %+.1f м • Z: %s • Курс: %.0f° • Шаги: %d",
                    x, y, zStr, heading, steps
                ));
            }
        }
        if (imuRadarView != null) {
            int rIdx = Math.max(0, Math.min(RADIUS_OPTS.length - 1, proxRadiusSpinner.getSelectedItemPosition()));
            int aIdx = Math.max(0, Math.min(AWAY_OPTS.length - 1, proxAwaySpinner.getSelectedItemPosition()));
            int shownThresh = hasUnsaved ? pendingRfThreshPct : rfThresh;
            imuRadarView.updateStateFull(
                x, y, heading, RADIUS_OPTS[rIdx], AWAY_OPTS[aIdx], inZone, armed, anchored,
                rfMode, calibrating, rfPct, shownThresh, bleM, bleT, wifiM, wifiT
            );
        }
        if (proxDiagLogLbl != null) {
            proxDiagLogLbl.setText(SipForegroundService.getBgLogText());
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshProxHealthBadges();
        // Recover in-app updater UI state if broadcast arrived while paused in system installer dialog
        if (updProgressBar != null && dlApkBtn != null && updStatusLbl != null) {
            if (InAppUpdater.isBusy()) {
                dlApkBtn.setEnabled(false);
                updProgressBar.setVisibility(View.VISIBLE);
            } else {
                updProgressBar.setVisibility(View.GONE);
                dlApkBtn.setEnabled(true);
                String recent = InAppUpdater.getRecentStatusText();
                if (!recent.isEmpty()) {
                    updStatusLbl.setText(recent);
                    updStatusLbl.setTextColor(Color.parseColor(InAppUpdater.isRecentStatusOk() ? "#34d399" : "#f59e0b"));
                }
            }
        }
        IntentFilter f = new IntentFilter();
        f.addAction(SipForegroundService.ACTION_PROX_STATUS);
        f.addAction(InAppUpdater.ACTION_UPDATE_PROGRESS);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(proxReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(proxReceiver, f);
        ProximityGyroController.Telemetry t = SipForegroundService.getLastTelemetry();
        if (t != null) {
            updateImuUi(
                t.statusText, t.posX, t.posY, t.posZ, t.headingDeg, t.steps,
                t.inZone, t.armedForReturn, t.anchored, t.hasBarometer,
                t.gpsDistMeters, t.rfMode, t.calibrating, t.rfMatchPct, t.rfThresholdPct,
                t.bleMatched, t.bleTotal, t.wifiMatched, t.wifiTotal,
                t.homeMatchPct, t.hasHomeProfile, t.onHomeWifi, t.wifiAgeSec, t.wifiThrottled
            );
        }
    }

    @Override
    protected void onPause() {
        if (hasUnsaved) commitAutoSave();
        try { unregisterReceiver(proxReceiver); } catch (Exception ignored) {}
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        if (activeLocListener != null) {
            try {
                LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
                if (lm != null) lm.removeUpdates(activeLocListener);
            } catch (Exception ignored) {}
            activeLocListener = null;
        }
        super.onDestroy();
    }

    private void grabCurrentLocation() {
        if (!ProximityGyroController.hasLocationPermission(this)) {
            pendingGrabAfterPerm = true;
            requestPermissions(new String[]{
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            }, REQ_LOC_PERM);
            return;
        }
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;
        if (activeLocListener != null) {
            try { lm.removeUpdates(activeLocListener); } catch (Exception ignored) {}
            activeLocListener = null;
        }
        proxLiveStatusLbl.setText("Статус: Определяю GPS...");
        proxLiveStatusLbl.setTextColor(Color.parseColor("#fcd34d"));
        grabLocBtn.setEnabled(false);

        Location cached = ProximityGyroController.getBestLastKnown(lm);
        if (cached != null && (System.currentTimeMillis() - cached.getTime()) < 60_000L) {
            applyGrabbedLocation(cached);
        }
        final LocationListener oneShot = new LocationListener() {
            @Override
            public void onLocationChanged(Location loc) {
                if (loc != null) {
                    applyGrabbedLocation(loc);
                    try { lm.removeUpdates(this); } catch (Exception ignored) {}
                    if (activeLocListener == this) activeLocListener = null;
                    grabLocBtn.setEnabled(true);
                }
            }
            @Override public void onStatusChanged(String p, int s, Bundle e) {}
            @Override public void onProviderEnabled(String p) {}
            @Override public void onProviderDisabled(String p) {}
        };
        activeLocListener = oneShot;
        try {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, oneShot, Looper.getMainLooper());
            }
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 500L, 0f, oneShot, Looper.getMainLooper());
            }
        } catch (SecurityException ignored) {}
        ui.postDelayed(() -> {
            try { lm.removeUpdates(oneShot); } catch (Exception ignored) {}
            if (activeLocListener == oneShot) activeLocListener = null;
            if (isFinishing() || isDestroyed()) return;
            grabLocBtn.setEnabled(true);
            if (eHomeLat.getText().toString().trim().isEmpty()) {
                Location fb = ProximityGyroController.getBestLastKnown(lm);
                if (fb != null) applyGrabbedLocation(fb);
            }
        }, 8000L);
    }

    private void applyGrabbedLocation(Location loc) {
        eHomeLat.setText(String.format(Locale.US, "%.6f", loc.getLatitude()));
        eHomeLon.setText(String.format(Locale.US, "%.6f", loc.getLongitude()));
        syncUiToCurrentAccount();
        int acc = Math.round(loc.hasAccuracy() ? loc.getAccuracy() : 0f);
        proxLiveStatusLbl.setText("✓ GPS записан (±" + acc + " м)");
        proxLiveStatusLbl.setTextColor(Color.parseColor("#34d399"));
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        boolean allGranted = grantResults != null && grantResults.length > 0;
        if (allGranted) {
            for (int r : grantResults) {
                if (r != PackageManager.PERMISSION_GRANTED) { allGranted = false; break; }
            }
        }
        if (requestCode == REQ_LOC_PERM) {
            refreshProxHealthBadges();
            if (ProximityGyroController.hasLocationPermission(this)) {
                if (pendingGrabAfterPerm) {
                    pendingGrabAfterPerm = false;
                    grabCurrentLocation();
                } else {
                    Toast.makeText(this, "GPS разрешён ✓ (сохранится автоматически)", Toast.LENGTH_SHORT).show();
                }
            } else {
                pendingGrabAfterPerm = false;
                Toast.makeText(this, "Доступ к геолокации отклонён", Toast.LENGTH_SHORT).show();
            }
        } else if (requestCode == REQ_BG_LOC_PERM) {
            refreshProxHealthBadges();
            if (ProximityGyroController.hasBackgroundLocationPermission(this)) {
                SipForegroundService.refreshProxOnly(this);
                Toast.makeText(this, "Фоновая геолокация («Всегда») включена ✓", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "Фоновая геолокация не выдана — нажмите ещё раз для перехода в настройки", Toast.LENGTH_LONG).show();
            }
        } else if (requestCode == REQ_ACT_PERM || requestCode == REQ_RF_PERMS) {
            refreshProxHealthBadges();
            SipForegroundService.refreshProxOnly(this);
            Toast.makeText(this, allGranted
                ? "Права Wi-Fi / Геолокации / Bluetooth выданы ✓"
                : "Выдана часть прав — проверьте статус на бейдже", Toast.LENGTH_SHORT).show();
        }
    }

    private void setStatus(String msg, int color) {
        ui.post(() -> { statusLbl.setText(msg); statusLbl.setTextColor(color); });
    }

    private void setSmsStatus(String msg, int color) {
        ui.post(() -> {
            smsStatusLbl.setText(msg);
            smsStatusLbl.setTextColor(color);
            statusLbl.setText(msg);
            statusLbl.setTextColor(color);
        });
    }

    private void setConnStatus(String msg, int color) {
        ui.post(() -> {
            connStatusLbl.setText(msg);
            connStatusLbl.setTextColor(color);
            statusLbl.setText(msg);
            statusLbl.setTextColor(color);
        });
    }

    private void doLookup() {
        String phone = ePhone.getText().toString().trim();
        if (phone.isEmpty()) { setSmsStatus("Введите номер телефона", Color.parseColor("#fb7185")); return; }
        setSmsStatus("Ищу аккаунт...", Color.parseColor("#f59e0b"));
        new Thread(() -> {
            try {
                List<JSONObject> found = DomruApi.lookupPhone(phone);
                ui.post(() -> {
                    contracts.clear();
                    contracts.addAll(found);
                    List<String> labels = new ArrayList<>();
                    for (int i = 0; i < found.size(); i++) {
                        JSONObject c = found.get(i);
                        String addr = c.isNull("address") ? "" : c.optString("address", "");
                        String acc = c.isNull("accountId") ? "" : c.optString("accountId", "");
                        if (addr.isEmpty() || "null".equalsIgnoreCase(addr)) addr = "Договор " + acc;
                        else if (!acc.isEmpty() && !"null".equalsIgnoreCase(acc)) addr = addr + " (" + acc + ")";
                        labels.add((i + 1) + ". " + addr);
                    }
                    addrSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, labels));
                    if (found.isEmpty()) setSmsStatus("Аккаунт не найден", Color.parseColor("#fb7185"));
                    else setSmsStatus("Найдено адресов: " + found.size() + " — нажмите «Отправить код по SMS»", Color.parseColor("#34d399"));
                });
            } catch (Exception e) {
                setSmsStatus("Ошибка: " + e.getMessage(), Color.parseColor("#fb7185"));
            }
        }).start();
    }

    private JSONObject selectedContract() {
        int idx = addrSpinner.getSelectedItemPosition();
        if (idx >= 0 && idx < contracts.size()) return contracts.get(idx);
        return contracts.isEmpty() ? null : contracts.get(0);
    }

    private void doSendSms() {
        JSONObject c = selectedContract();
        if (c == null) { setSmsStatus("Сначала найдите аккаунт по телефону", Color.parseColor("#fb7185")); return; }
        String phone = ePhone.getText().toString().trim();
        setSmsStatus("Отправляю SMS...", Color.parseColor("#f59e0b"));
        new Thread(() -> {
            try {
                boolean ok = DomruApi.sendSms(phone, c);
                setSmsStatus(ok ? "✓ SMS отправлен! Введите код ниже." : "Не удалось отправить SMS",
                    Color.parseColor(ok ? "#34d399" : "#fb7185"));
            } catch (Exception e) {
                setSmsStatus("Ошибка SMS: " + e.getMessage(), Color.parseColor("#fb7185"));
            }
        }).start();
    }

    private void doConfirmSms() {
        JSONObject c = selectedContract();
        if (c == null) { setSmsStatus("Сначала найдите аккаунт", Color.parseColor("#fb7185")); return; }
        String phone = ePhone.getText().toString().trim();
        String code = eSms.getText().toString().trim();
        if (code.isEmpty()) { setSmsStatus("Введите код из SMS", Color.parseColor("#fb7185")); return; }
        final String targetAccId = accounts.get(currentAccIdx).id;
        setSmsStatus("Проверяю код и получаю токен...", Color.parseColor("#f59e0b"));
        new Thread(() -> {
            try {
                String token = DomruApi.confirmSms(phone, c, code);
                if (token == null || token.isEmpty()) {
                    setSmsStatus("Неверный код SMS", Color.parseColor("#fb7185"));
                    return;
                }
                String op = String.valueOf(c.optLong("operatorId", 2));
                String pid = c.isNull("placeId") ? "" : c.optString("placeId", "");
                if ("null".equalsIgnoreCase(pid)) pid = "";

                final String finalPid = pid;
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Prefs.Account target = findAccountById(targetAccId);
                    if (target != null) {
                        target.token = token;
                        target.operator = op;
                        if (!finalPid.isEmpty()) target.placeId = finalPid;
                    }
                    if (currentAccIdx >= 0 && currentAccIdx < accounts.size()
                            && targetAccId.equals(accounts.get(currentAccIdx).id)) {
                        loadAccountToUi(accounts.get(currentAccIdx));
                    }
                });
                doAutoDiscoverWithValues(token, op, finalPid, targetAccId);
            } catch (Exception e) {
                setSmsStatus("Ошибка входа: " + e.getMessage(), Color.parseColor("#fb7185"));
            }
        }).start();
    }

    private void doAutoDiscoverWithValues(String token, String op, String prefPlace) {
        String targetAccId = (currentAccIdx >= 0 && currentAccIdx < accounts.size())
            ? accounts.get(currentAccIdx).id : "";
        doAutoDiscoverWithValues(token, op, prefPlace, targetAccId);
    }

    private void doAutoDiscoverWithValues(String token, String op, String prefPlace, final String targetAccId) {
        if (token == null || token.trim().isEmpty()) {
            setConnStatus("Сначала введите Bearer Token или войдите по SMS", Color.parseColor("#fb7185"));
            return;
        }
        setSmsStatus("Токен получен! Определяю ID домофона...", Color.parseColor("#f59e0b"));
        setConnStatus("Определяю ID домофона...", Color.parseColor("#f59e0b"));
        new Thread(() -> {
            try {
                DomruApi.DiscoverResult res = DomruApi.autoDiscover(token.trim(), op, prefPlace);
                if (res == null) {
                    setSmsStatus("Домофон не найден на этом договоре", Color.parseColor("#fb7185"));
                    setConnStatus("Домофон не найден на этом договоре", Color.parseColor("#fb7185"));
                    return;
                }
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Prefs.Account target = findAccountById(targetAccId);
                    if (target == null && currentAccIdx >= 0 && currentAccIdx < accounts.size()) {
                        target = accounts.get(currentAccIdx);
                    }
                    if (target == null) return;
                    target.token = token.trim();
                    target.placeId = res.placeId;
                    target.doorId = res.doorId;
                    target.cameraId = res.cameraId;
                    target.operator = res.operator;
                    target.label = res.label;
                    target.quotaSeconds = res.quotaSeconds;
                    isAddingDraftAccount = false;

                    if (currentAccIdx >= 0 && currentAccIdx < accounts.size()
                            && target.id.equals(accounts.get(currentAccIdx).id)) {
                        loadAccountToUi(target);
                    }
                    rebuildAccountCards();

                    long hrs = Math.max(1L, Math.round(res.quotaSeconds / 3600.0));
                    commitAutoSave();
                    String okMsg = "✓ Подключено и сохранено: " + res.label + " (архив " + hrs + "ч)";
                    setSmsStatus(okMsg, Color.parseColor("#34d399"));
                    setConnStatus(okMsg, Color.parseColor("#34d399"));
                });
            } catch (Exception e) {
                String err = "Ошибка автоопределения: " + e.getMessage();
                setSmsStatus(err, Color.parseColor("#fb7185"));
                setConnStatus(err, Color.parseColor("#fb7185"));
            }
        }).start();
    }

    private void doTestConnection() {
        String tok = eToken.getText().toString().trim();
        String pid = ePlace.getText().toString().trim();
        String op = eOp.getText().toString().trim();
        if (tok.isEmpty() || pid.isEmpty()) {
            setConnStatus("Заполните Token и Place ID", Color.parseColor("#fb7185"));
            return;
        }
        final String targetAccId = accounts.get(currentAccIdx).id;
        setConnStatus("Проверяю связь с сервером Дом.ру...", Color.parseColor("#f59e0b"));
        new Thread(() -> {
            try {
                DomruApi.HttpResult r = DomruApi.request("GET", "/rest/v1/places/" + pid + "/accesscontrols", tok, op, pid, null);
                if (r.code == 200) {
                    JSONArray arr = new JSONObject(r.text()).optJSONArray("data");
                    int cnt = (arr == null) ? 0 : arr.length();
                    long quota = 259200L;
                    if (arr != null && cnt > 0) quota = arr.getJSONObject(0).optLong("quota", 259200L);
                    final long fq = Math.max(300L, quota);
                    ui.post(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        Prefs.Account target = findAccountById(targetAccId);
                        if (target != null) target.quotaSeconds = fq;
                        rebuildAccountCards();
                        long hrs = Math.max(1L, Math.round(fq / 3600.0));
                        setConnStatus("✓ Связь OK! Домофонов: " + cnt + " • Архив: " + hrs + "ч", Color.parseColor("#34d399"));
                    });
                } else {
                    setConnStatus("✕ Ошибка доступа (HTTP " + r.code + ")", Color.parseColor("#fb7185"));
                }
            } catch (Exception e) {
                setConnStatus("✕ Ошибка сети: " + e.getMessage(), Color.parseColor("#fb7185"));
            }
        }).start();
    }

    private void doCheckUpdates() {
        checkUpdBtn.setEnabled(false);
        checkUpdBtn.setText("Проверяю...");
        dlApkBtn.setVisibility(View.GONE);
        updStatusLbl.setText("Связываюсь с GitHub Releases...");
        updStatusLbl.setTextColor(Color.parseColor("#f59e0b"));

        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                String localVer = InAppUpdater.getInstalledVersionName(this);
                URL u = new URL("https://api.github.com/repos/" + GITHUB_REPO + "/releases/latest");
                c = (HttpURLConnection) u.openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                c.setRequestProperty("Accept", "application/vnd.github+json");
                c.setRequestProperty("User-Agent", "DomruIntercomProAndroid/" + localVer);
                int code = c.getResponseCode();
                InputStream is = (code >= 200 && code < 300) ? c.getInputStream() : c.getErrorStream();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                if (is != null) {
                    try (InputStream in = is) {
                        byte[] b = new byte[4096];
                        int n;
                        while ((n = in.read(b)) > 0) bos.write(b, 0, n);
                    }
                }

                if (code != 200) {
                    ui.post(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        checkUpdBtn.setEnabled(true);
                        checkUpdBtn.setText("Проверить обновления");
                        updStatusLbl.setText("Релизы не найдены (HTTP " + code + ")");
                        updStatusLbl.setTextColor(Color.parseColor("#fb7185"));
                    });
                    return;
                }

                JSONObject rel = new JSONObject(new String(bos.toByteArray(), StandardCharsets.UTF_8));
                String tag = rel.optString("tag_name", "").trim();
                String htmlUrl = rel.optString("html_url", "https://github.com/" + GITHUB_REPO + "/releases");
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
                int cmp = InAppUpdater.compareVersions(tag, localVer);
                final boolean newer = !tag.isEmpty() && cmp > 0;
                final String finalApkUrl = apkUrl;
                final String finalHtmlUrl = htmlUrl;

                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    checkUpdBtn.setEnabled(true);
                    checkUpdBtn.setText("Проверить обновления");
                    latestApkUrl = finalApkUrl;
                    latestReleaseHtmlUrl = finalHtmlUrl;
                    boolean hasApk = !finalApkUrl.isEmpty();
                    if (newer) {
                        updStatusLbl.setText("★ Доступно обновление: " + tag + " (у вас v" + localVer + ")");
                        updStatusLbl.setTextColor(Color.parseColor("#93c5fd"));
                        dlApkBtn.setText(hasApk
                            ? ("⬇ Установить " + tag + " прямо здесь")
                            : ("🌐 Открыть релиз " + tag + " в браузере"));
                        dlApkBtn.setVisibility(View.VISIBLE);
                    } else {
                        updStatusLbl.setText("✓ Установлена актуальная версия (v" + localVer + ", на GitHub: " + tag + ")");
                        updStatusLbl.setTextColor(Color.parseColor("#34d399"));
                        if (hasApk) {
                            dlApkBtn.setText("⬇ Переустановить " + tag + " (in-app)");
                            dlApkBtn.setVisibility(View.VISIBLE);
                        } else {
                            dlApkBtn.setVisibility(View.GONE);
                        }
                    }
                });
            } catch (Exception e) {
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    checkUpdBtn.setEnabled(true);
                    checkUpdBtn.setText("Проверить обновления");
                    updStatusLbl.setText("Ошибка связи с GitHub: " + e.getMessage());
                    updStatusLbl.setTextColor(Color.parseColor("#fb7185"));
                });
            } finally {
                if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
            }
        }, "AndroidUpdCheck").start();
    }

    private void startInAppUpdate() {
        if (latestApkUrl == null || latestApkUrl.isEmpty()) {
            if (latestReleaseHtmlUrl != null && !latestReleaseHtmlUrl.isEmpty()) {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(latestReleaseHtmlUrl)));
            }
            return;
        }
        dlApkBtn.setEnabled(false);
        updProgressBar.setVisibility(View.VISIBLE);
        updProgressBar.setIndeterminate(true);
        updStatusLbl.setText("Подготовка к скачиванию...");
        updStatusLbl.setTextColor(Color.parseColor("#fcd34d"));

        InAppUpdater.downloadAndInstall(this, latestApkUrl, new InAppUpdater.Listener() {
            @Override
            public void onProgress(String text, int percent) {
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    updStatusLbl.setText(text);
                    updStatusLbl.setTextColor(Color.parseColor("#93c5fd"));
                    if (percent >= 0) {
                        updProgressBar.setIndeterminate(false);
                        updProgressBar.setProgress(percent);
                    } else {
                        updProgressBar.setIndeterminate(true);
                    }
                });
            }
            @Override
            public void onWaitingUserConfirm(String text) {
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    updProgressBar.setIndeterminate(false);
                    updProgressBar.setProgress(100);
                    updStatusLbl.setText(text);
                    updStatusLbl.setTextColor(Color.parseColor("#34d399"));
                });
            }
            @Override
            public void onError(String errText) {
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    updProgressBar.setVisibility(View.GONE);
                    dlApkBtn.setEnabled(true);
                    updStatusLbl.setText(errText);
                    updStatusLbl.setTextColor(Color.parseColor("#fb7185"));
                });
            }
        });
    }
}
