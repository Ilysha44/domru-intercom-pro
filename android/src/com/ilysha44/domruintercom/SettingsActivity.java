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
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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
    public static final String APP_VERSION = "1.6.1";
    public static final String GITHUB_REPO = "Ilysha44/domru-intercom-pro";
    private static final int REQ_LOC_PERM = 77;
    private static final int REQ_BG_LOC_PERM = 78;
    private static final int REQ_ACT_PERM = 79;

    private static final String[] TAB_NAMES = {
        "Аккаунты", "Вход по SMS", "Подключение", "Поведение", "Звонки", "🧪 Эксперименты", "Обновления"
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
    private int activeTab = 1; // Default to SMS if not configured, else Accounts/Connection

    private List<Prefs.Account> accounts;
    private int currentAccIdx = 0;
    private boolean suppressAccSpinner = false;

    private TextView statusLbl, smsStatusLbl, connStatusLbl, updStatusLbl, accSummaryLbl, emptySearchLbl, proxLiveStatusLbl, proxCoordsLbl;
    private ImuRadarView imuRadarView;
    private EditText searchEt;
    private Spinner accSpinner, addrSpinner, courierSpinner, dndStartSpinner, dndEndSpinner;
    private Spinner proxModeSpinner, proxRadiusSpinner, proxAwaySpinner, proxStepSpinner, proxSensSpinner;
    private EditText eLabel, ePhone, eSms, eToken, ePlace, eDoor, eCam, eOp, eHomeLat, eHomeLon;
    private Switch swConfirmOpen, swLightStream, swSoundCall, swVibrateCall, swDnd, swUpdOnStart, swProxEnabled;
    private Button checkUpdBtn, dlApkBtn, grabLocBtn;
    private ProgressBar updProgressBar;
    private boolean pendingGrabAfterPerm = false;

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
            updateImuUi(st, x, y, z, heading, steps, inZone, armed, anchored, hasBaro);
        }
    };

    private String latestApkUrl = "";
    private final List<JSONObject> contracts = new ArrayList<>();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private GradientDrawable box(int bg, int stroke, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bg);
        gd.setCornerRadius(dp(radiusDp));
        if (stroke != 0) gd.setStroke(dp(1), stroke);
        return gd;
    }

    private LinearLayout makeCard(LinearLayout parent, int tabIdx, String title, String keywords) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(box(Color.parseColor("#11151f"), Color.parseColor("#232a3b"), 12));
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);

        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextColor(Color.parseColor("#93c5fd"));
        tv.setTextSize(13);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(0, 0, 0, dp(8));
        card.addView(tv);

        parent.addView(card, lp);
        cards.add(new SettingCard(tabIdx, title + " " + keywords, card));
        return card;
    }

    private EditText input(LinearLayout parent, String hint, String val) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setText(val);
        et.setHintTextColor(Color.parseColor("#5d6a82"));
        et.setTextColor(Color.parseColor("#f1f5f9"));
        et.setTextSize(14);
        et.setSingleLine(true);
        et.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 9));
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        parent.addView(et, lp);
        return et;
    }

    private TextView hintLabel(LinearLayout parent, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#94a3b8"));
        tv.setTextSize(11);
        tv.setPadding(dp(2), dp(2), dp(2), dp(4));
        parent.addView(tv);
        return tv;
    }

    private Button btn(LinearLayout parent, String text, int bg, int fg) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(fg);
        b.setTextSize(13);
        b.setTypeface(null, Typeface.BOLD);
        b.setAllCaps(false);
        b.setBackground(box(bg, 0, 10));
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
        t.setTextColor(Color.parseColor("#f1f5f9"));
        t.setTextSize(14);
        t.setTypeface(null, Typeface.BOLD);
        col.addView(t);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView s = new TextView(this);
            s.setText(subtitle);
            s.setTextColor(Color.parseColor("#94a3b8"));
            s.setTextSize(11);
            col.addView(s);
        }
        row.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(this);
        sw.setChecked(checked);
        row.addView(sw);
        parent.addView(row);
        return sw;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        accounts = Prefs.getAccounts(this);
        String activeId = Prefs.getActiveAccount(this).id;
        for (int i = 0; i < accounts.size(); i++) {
            if (accounts.get(i).id.equals(activeId)) {
                currentAccIdx = i;
                break;
            }
        }
        activeTab = Prefs.isConfigured(this) ? 0 : 1;

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(Color.parseColor("#090b10"));

        // --- TOP HEADER ---
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        hdr.setBackgroundColor(Color.parseColor("#0f121a"));
        hdr.setPadding(dp(14), dp(12), dp(14), dp(10));

        LinearLayout hdrCol = new LinearLayout(this);
        hdrCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("Настройки Дом.ру Pro");
        title.setTextColor(Color.parseColor("#f1f5f9"));
        title.setTextSize(17);
        title.setTypeface(null, Typeface.BOLD);
        hdrCol.addView(title);

        statusLbl = new TextView(this);
        statusLbl.setText("v" + APP_VERSION + " • Выберите раздел или воспользуйтесь поиском");
        statusLbl.setTextColor(Color.parseColor("#94a3b8"));
        statusLbl.setTextSize(11);
        hdrCol.addView(statusLbl);

        hdr.addView(hdrCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button closeBtn = new Button(this);
        closeBtn.setText("Назад");
        closeBtn.setTextColor(Color.parseColor("#f1f5f9"));
        closeBtn.setTextSize(12);
        closeBtn.setAllCaps(false);
        closeBtn.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 8));
        closeBtn.setPadding(dp(12), 0, dp(12), 0);
        closeBtn.setOnClickListener(v -> finish());
        hdr.addView(closeBtn, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)));
        outer.addView(hdr);

        // --- SEARCH BAR ---
        LinearLayout searchWrap = new LinearLayout(this);
        searchWrap.setOrientation(LinearLayout.VERTICAL);
        searchWrap.setBackgroundColor(Color.parseColor("#0f121a"));
        searchWrap.setPadding(dp(14), 0, dp(14), dp(8));

        searchEt = new EditText(this);
        searchEt.setHint("🔍 Поиск настроек (SMS, звук, курьер, ночь, HD...)");
        searchEt.setHintTextColor(Color.parseColor("#64748b"));
        searchEt.setTextColor(Color.parseColor("#f1f5f9"));
        searchEt.setTextSize(13);
        searchEt.setSingleLine(true);
        searchEt.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 10));
        searchEt.setPadding(dp(12), dp(9), dp(12), dp(9));
        searchEt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { applyFilter(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        searchWrap.addView(searchEt, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // --- HORIZONTAL CATEGORY TABS ---
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setPadding(0, dp(8), 0, dp(2));

        for (int i = 0; i < TAB_NAMES.length; i++) {
            final int idx = i;
            Button tb = new Button(this);
            tb.setText(TAB_NAMES[i]);
            tb.setTextSize(12);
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
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(34));
            if (i < TAB_NAMES.length - 1) tLp.rightMargin = dp(6);
            tabRow.addView(tb, tLp);
            tabButtons.add(tb);
        }
        hsv.addView(tabRow);
        searchWrap.addView(hsv);
        outer.addView(searchWrap);

        // --- SCROLLABLE CARDS CONTAINER ---
        ScrollView sv = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(14), dp(10), dp(14), dp(16));

        emptySearchLbl = new TextView(this);
        emptySearchLbl.setText("По вашему запросу ничего не найдено");
        emptySearchLbl.setTextColor(Color.parseColor("#64748b"));
        emptySearchLbl.setTextSize(13);
        emptySearchLbl.setGravity(Gravity.CENTER);
        emptySearchLbl.setPadding(0, dp(24), 0, dp(24));
        emptySearchLbl.setVisibility(View.GONE);
        body.addView(emptySearchLbl);

        buildAccountsTab(body);
        buildSmsTab(body);
        buildConnectionTab(body);
        buildBehaviorTab(body);
        buildCallsTab(body);
        buildExperimentsTab(body);
        buildUpdatesTab(body);

        sv.addView(body);
        outer.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // --- STICKY BOTTOM SAVE BAR ---
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.VERTICAL);
        footer.setBackgroundColor(Color.parseColor("#0f121a"));
        footer.setPadding(dp(14), dp(10), dp(14), dp(12));

        Button saveBtn = new Button(this);
        saveBtn.setText("СОХРАНИТЬ И ПРИМЕНИТЬ");
        saveBtn.setTextColor(Color.WHITE);
        saveBtn.setTextSize(14);
        saveBtn.setTypeface(null, Typeface.BOLD);
        saveBtn.setAllCaps(false);
        saveBtn.setBackground(box(Color.parseColor("#3b82f6"), 0, 11));
        saveBtn.setOnClickListener(v -> saveAllAndClose());
        footer.addView(saveBtn, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)));
        outer.addView(footer);

        setContentView(outer);

        refreshAccountSpinner();
        loadAccountToUi(accounts.get(currentAccIdx));
        applyFilter();
    }

    private void buildAccountsTab(LinearLayout body) {
        LinearLayout card = makeCard(body, 0, "Управление аккаунтами и подъездами",
            "аккаунт мультиаккаунт добавить удалить подъезд название переключить камера");

        hintLabel(card, "Активный аккаунт для редактирования:");
        accSpinner = new Spinner(this);
        accSpinner.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 9));
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        spLp.bottomMargin = dp(8);
        card.addView(accSpinner, spLp);
        accSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (suppressAccSpinner || pos == currentAccIdx || pos < 0 || pos >= accounts.size()) return;
                syncUiToCurrentAccount();
                currentAccIdx = pos;
                loadAccountToUi(accounts.get(currentAccIdx));
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        Button addBtn = new Button(this);
        addBtn.setText("+ Добавить аккаунт");
        addBtn.setTextColor(Color.parseColor("#93c5fd"));
        addBtn.setTextSize(12);
        addBtn.setTypeface(null, Typeface.BOLD);
        addBtn.setAllCaps(false);
        addBtn.setBackground(box(Color.parseColor("#112240"), Color.parseColor("#3b82f6"), 9));
        addBtn.setOnClickListener(v -> {
            syncUiToCurrentAccount();
            Prefs.Account na = new Prefs.Account();
            na.label = "Домофон #" + (accounts.size() + 1);
            accounts.add(na);
            currentAccIdx = accounts.size() - 1;
            refreshAccountSpinner();
            loadAccountToUi(na);
            setStatus("Создан новый профиль — войдите по SMS или вставьте токен", Color.parseColor("#93c5fd"));
        });
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, dp(40), 1f);
        lp1.rightMargin = dp(6);
        btnRow.addView(addBtn, lp1);

        Button delBtn = new Button(this);
        delBtn.setText("Удалить");
        delBtn.setTextColor(Color.parseColor("#fca5a5"));
        delBtn.setTextSize(12);
        delBtn.setTypeface(null, Typeface.BOLD);
        delBtn.setAllCaps(false);
        delBtn.setBackground(box(Color.parseColor("#2b1218"), Color.parseColor("#ef4444"), 9));
        delBtn.setOnClickListener(v -> {
            if (accounts.size() <= 1) {
                Toast.makeText(this, "Нельзя удалить последний аккаунт", Toast.LENGTH_SHORT).show();
                return;
            }
            accounts.remove(currentAccIdx);
            if (currentAccIdx >= accounts.size()) currentAccIdx = accounts.size() - 1;
            refreshAccountSpinner();
            loadAccountToUi(accounts.get(currentAccIdx));
            setStatus("Аккаунт удалён", Color.parseColor("#f59e0b"));
        });
        btnRow.addView(delBtn, new LinearLayout.LayoutParams(0, dp(40), 0.7f));
        LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        brLp.bottomMargin = dp(10);
        card.addView(btnRow, brLp);

        hintLabel(card, "Название подъезда (отображается в шапке и уведомлениях):");
        eLabel = input(card, "Например: Подъезд 1", "");

        accSummaryLbl = new TextView(this);
        accSummaryLbl.setTextColor(Color.parseColor("#94a3b8"));
        accSummaryLbl.setTextSize(11);
        card.addView(accSummaryLbl);
    }

    private void buildSmsTab(LinearLayout body) {
        LinearLayout card = makeCard(body, 1, "Быстрый вход по номеру телефона и SMS",
            "вход смс sms телефон логин авторизация договор адрес код");

        smsStatusLbl = new TextView(this);
        smsStatusLbl.setText("Введите номер телефона, привязанный к «Умный Дом.ру»");
        smsStatusLbl.setTextColor(Color.parseColor("#94a3b8"));
        smsStatusLbl.setTextSize(12);
        smsStatusLbl.setPadding(0, 0, 0, dp(8));
        card.addView(smsStatusLbl);

        ePhone = input(card, "Телефон (+7 900 ...)", "");
        Button findBtn = btn(card, "1. Найти аккаунт и адреса", Color.parseColor("#112240"), Color.parseColor("#93c5fd"));

        hintLabel(card, "Выберите адрес / договор:");
        addrSpinner = new Spinner(this);
        addrSpinner.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 9));
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        spLp.bottomMargin = dp(8);
        card.addView(addrSpinner, spLp);

        Button smsBtn = btn(card, "2. Отправить код по SMS", Color.parseColor("#1e2536"), Color.WHITE);
        eSms = input(card, "Код из SMS", "");
        Button loginBtn = btn(card, "3. Войти и автоопределить ID", Color.parseColor("#10b981"), Color.WHITE);

        findBtn.setOnClickListener(v -> doLookup());
        smsBtn.setOnClickListener(v -> doSendSms());
        loginBtn.setOnClickListener(v -> doConfirmSms());
    }

    private void buildConnectionTab(LinearLayout body) {
        LinearLayout card = makeCard(body, 2, "Параметры подключения и ID",
            "токен token bearer place door camera operator автоопределение проверить подключение");

        connStatusLbl = new TextView(this);
        connStatusLbl.setText("Заполняется автоматически после входа по SMS");
        connStatusLbl.setTextColor(Color.parseColor("#94a3b8"));
        connStatusLbl.setTextSize(12);
        connStatusLbl.setPadding(0, 0, 0, dp(8));
        card.addView(connStatusLbl);

        hintLabel(card, "Bearer Token:");
        eToken = input(card, "Bearer Token", "");

        Button autoBtn = btn(card, "Автоопределить ID по токену", Color.parseColor("#112240"), Color.parseColor("#93c5fd"));
        autoBtn.setOnClickListener(v -> {
            String tok = eToken.getText().toString().trim();
            String op = eOp.getText().toString().trim();
            String pid = ePlace.getText().toString().trim();
            doAutoDiscoverWithValues(tok, op, pid);
        });

        hintLabel(card, "Place ID:");
        ePlace = input(card, "Place ID", "");
        hintLabel(card, "Door ID (AccessControl ID):");
        eDoor = input(card, "Door ID", "");
        hintLabel(card, "Camera ID (Forpost):");
        eCam = input(card, "Camera ID", "");
        hintLabel(card, "Operator ID (обычно 2):");
        eOp = input(card, "Operator ID", "2");

        Button testBtn = btn(card, "Проверить подключение и квоту архива", Color.parseColor("#1e2536"), Color.parseColor("#34d399"));
        testBtn.setOnClickListener(v -> doTestConnection());
    }

    private void buildBehaviorTab(LinearLayout body) {
        LinearLayout card = makeCard(body, 3, "Поведение и видеопоток",
            "дверь подтверждение защита 2 клика курьер длительность минуты видео поток sd hd качество экономия");

        swConfirmOpen = switchRow(card,
            "Подтверждать открытие двери (2 клика)",
            "Защита от случайного нажатия: нужно нажать кнопку дважды за 3 сек",
            Prefs.isConfirmOpen(this));

        swLightStream = switchRow(card,
            "Режим потока SD по умолчанию",
            "Меньше трафика и быстрее старт на мобильном интернете (можно менять в плеере)",
            Prefs.isLightStream(this));

        hintLabel(card, "Длительность режима курьера (автооткрытие следующего звонка):");
        courierSpinner = new Spinner(this);
        courierSpinner.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 9));
        List<String> cLabels = new ArrayList<>();
        int curMin = Prefs.getCourierMinutes(this);
        int selIdx = 1;
        for (int i = 0; i < COURIER_OPTS.length; i++) {
            cLabels.add(COURIER_OPTS[i] + " минут");
            if (COURIER_OPTS[i] == curMin) selIdx = i;
        }
        courierSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, cLabels));
        courierSpinner.setSelection(selIdx);
        card.addView(courierSpinner, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)));
    }

    private void buildCallsTab(LinearLayout body) {
        LinearLayout card = makeCard(body, 4, "Звонки, уведомления и ночной режим",
            "звонок звук рингтон мелодия вибрация тишина ночь не беспокоить dnd часы sip");

        swSoundCall = switchRow(card,
            "Звук звонка (рингтон)",
            "Воспроизводить рингтон при входящем SIP-вызове с домофона",
            Prefs.isSoundOnCall(this));

        swVibrateCall = switchRow(card,
            "Вибрация при звонке",
            "Вибрировать до момента открытия двери или сброса (0ms остановка)",
            Prefs.isVibrateOnCall(this));

        swDnd = switchRow(card,
            "Ночной режим «Не беспокоить»",
            "Отключает звук, вибрацию и пробуждение экрана в указанные часы",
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
        dndStartSpinner.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 9));
        dndStartSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, hours));
        dndStartSpinner.setSelection(Math.max(0, Math.min(23, Prefs.getDndStartHour(this))));
        colStart.addView(dndStartSpinner, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
        LinearLayout.LayoutParams csLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        csLp.rightMargin = dp(8);
        hRow.addView(colStart, csLp);

        LinearLayout colEnd = new LinearLayout(this);
        colEnd.setOrientation(LinearLayout.VERTICAL);
        hintLabel(colEnd, "Тишина до:");
        dndEndSpinner = new Spinner(this);
        dndEndSpinner.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 9));
        dndEndSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, hours));
        dndEndSpinner.setSelection(Math.max(0, Math.min(23, Prefs.getDndEndHour(this))));
        colEnd.addView(dndEndSpinner, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
        hRow.addView(colEnd, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        card.addView(hRow);
    }

    private void buildExperimentsTab(LinearLayout body) {
        LinearLayout card = makeCard(body, 5, "🧪 Внутренние датчики телефона: позиция (X, Y, Z)",
            "эксперимент датчики imu pdr позиция якорь координаты шаги компас барометр этаж gps приближение автооткрытие радар");

        proxLiveStatusLbl = new TextView(this);
        proxLiveStatusLbl.setText("Статус: " + (Prefs.isProxEnabled(this) ? "Ожидание..." : "Выключено"));
        proxLiveStatusLbl.setTextColor(Color.parseColor("#93c5fd"));
        proxLiveStatusLbl.setTextSize(12);
        proxLiveStatusLbl.setTypeface(null, Typeface.BOLD);
        proxLiveStatusLbl.setBackground(box(Color.parseColor("#0d1a30"), Color.parseColor("#233a63"), 8));
        proxLiveStatusLbl.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stLp.bottomMargin = dp(8);
        card.addView(proxLiveStatusLbl, stLp);

        // Live 2D IMU Radar showing Door (0,0) and Phone (X,Y) + heading arrow
        imuRadarView = new ImuRadarView(this);
        LinearLayout.LayoutParams radLp = new LinearLayout.LayoutParams(dp(200), dp(200));
        radLp.gravity = Gravity.CENTER_HORIZONTAL;
        radLp.bottomMargin = dp(6);
        card.addView(imuRadarView, radLp);

        proxCoordsLbl = new TextView(this);
        proxCoordsLbl.setText("X: 0.0 м • Y: 0.0 м • Z: — • Курс: 0° • Шаги: 0");
        proxCoordsLbl.setTextColor(Color.parseColor("#cbd5e1"));
        proxCoordsLbl.setTextSize(11);
        proxCoordsLbl.setGravity(Gravity.CENTER);
        proxCoordsLbl.setPadding(0, 0, 0, dp(8));
        card.addView(proxCoordsLbl);

        Button anchorBtn = btn(card, "📍 Запомнить позицию телефона здесь (Точка 0,0,0)", Color.parseColor("#10b981"), Color.WHITE);
        anchorBtn.setOnClickListener(v -> anchorPhonePositionHere());

        swProxEnabled = switchRow(card,
            "Включить навигацию по датчикам телефона",
            "Отслеживает смещение (X, Y, Z) от запомненной позиции с помощью шагомера, компаса-гироскопа и барометра",
            Prefs.isProxEnabled(this));

        hintLabel(card, "Режим работы:");
        proxModeSpinner = new Spinner(this);
        proxModeSpinner.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 9));
        String[] modes = {
            "Внутренние датчики: возврат к точке (0,0,0)",
            "Гибрид: GPS дома + внутренние датчики и этаж",
            "GPS + жест гироскопом (двойной поворот кистью)"
        };
        proxModeSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, modes));
        int curMode = Prefs.getProxMode(this);
        proxModeSpinner.setSelection(Math.max(0, Math.min(modes.length - 1, curMode)));
        LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        mLp.bottomMargin = dp(8);
        card.addView(proxModeSpinner, mLp);

        // Row 1: Trigger radius & Away distance
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);

        LinearLayout colRad = new LinearLayout(this);
        colRad.setOrientation(LinearLayout.VERTICAL);
        hintLabel(colRad, "Радиус у двери:");
        proxRadiusSpinner = new Spinner(this);
        proxRadiusSpinner.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 9));
        List<String> rLbls = new ArrayList<>();
        int curRad = Prefs.getProxRadiusMeters(this);
        int rSel = 1;
        for (int i = 0; i < RADIUS_OPTS.length; i++) {
            rLbls.add(RADIUS_OPTS[i] + " м");
            if (RADIUS_OPTS[i] == curRad) rSel = i;
        }
        proxRadiusSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, rLbls));
        proxRadiusSpinner.setSelection(rSel);
        colRad.addView(proxRadiusSpinner, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
        LinearLayout.LayoutParams crLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        crLp.rightMargin = dp(8);
        row1.addView(colRad, crLp);

        LinearLayout colAway = new LinearLayout(this);
        colAway.setOrientation(LinearLayout.VERTICAL);
        hintLabel(colAway, "Отход для взвода:");
        proxAwaySpinner = new Spinner(this);
        proxAwaySpinner.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 9));
        List<String> aLbls = new ArrayList<>();
        int curAway = Prefs.getProxAwayMeters(this);
        int aSel = 1;
        for (int i = 0; i < AWAY_OPTS.length; i++) {
            aLbls.add(AWAY_OPTS[i] + " м");
            if (AWAY_OPTS[i] == curAway) aSel = i;
        }
        proxAwaySpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, aLbls));
        proxAwaySpinner.setSelection(aSel);
        colAway.addView(proxAwaySpinner, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
        row1.addView(colAway, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout.LayoutParams r1Lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        r1Lp.bottomMargin = dp(8);
        card.addView(row1, r1Lp);

        // Row 2: Step length & Gyro gesture sensitivity
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);

        LinearLayout colStep = new LinearLayout(this);
        colStep.setOrientation(LinearLayout.VERTICAL);
        hintLabel(colStep, "Длина шага:");
        proxStepSpinner = new Spinner(this);
        proxStepSpinner.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 9));
        String[] stepLbls = {"0.65 м (короткий)", "0.72 м (средний)", "0.80 м (широкий)"};
        float curStep = Prefs.getProxStepMeters(this);
        int sSel = 1;
        for (int i = 0; i < STEP_OPTS.length; i++) {
            if (Math.abs(STEP_OPTS[i] - curStep) < 0.03f) sSel = i;
        }
        proxStepSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, stepLbls));
        proxStepSpinner.setSelection(sSel);
        colStep.addView(proxStepSpinner, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
        LinearLayout.LayoutParams csLp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        csLp2.rightMargin = dp(8);
        row2.addView(colStep, csLp2);

        LinearLayout colSens = new LinearLayout(this);
        colSens.setOrientation(LinearLayout.VERTICAL);
        hintLabel(colSens, "Жест (для GPS-режима):");
        proxSensSpinner = new Spinner(this);
        proxSensSpinner.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 9));
        String[] sensOpts = {"Низкая", "Средняя", "Высокая"};
        proxSensSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, sensOpts));
        proxSensSpinner.setSelection(Math.max(0, Math.min(2, Prefs.getProxGyroSensitivity(this))));
        colSens.addView(proxSensSpinner, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
        row2.addView(colSens, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout.LayoutParams r2Lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        r2Lp.bottomMargin = dp(10);
        card.addView(row2, r2Lp);

        hintLabel(card, "Опционально — GPS-точка дома (только для Гибрида и GPS-режима):");
        LinearLayout coordRow = new LinearLayout(this);
        coordRow.setOrientation(LinearLayout.HORIZONTAL);
        eHomeLat = new EditText(this);
        eHomeLat.setHint("Широта (lat)");
        eHomeLat.setHintTextColor(Color.parseColor("#5d6a82"));
        eHomeLat.setTextColor(Color.parseColor("#f1f5f9"));
        eHomeLat.setTextSize(13);
        eHomeLat.setSingleLine(true);
        eHomeLat.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 9));
        eHomeLat.setPadding(dp(10), dp(9), dp(10), dp(9));
        LinearLayout.LayoutParams latLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        latLp.rightMargin = dp(6);
        coordRow.addView(eHomeLat, latLp);

        eHomeLon = new EditText(this);
        eHomeLon.setHint("Долгота (lon)");
        eHomeLon.setHintTextColor(Color.parseColor("#5d6a82"));
        eHomeLon.setTextColor(Color.parseColor("#f1f5f9"));
        eHomeLon.setTextSize(13);
        eHomeLon.setSingleLine(true);
        eHomeLon.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 9));
        eHomeLon.setPadding(dp(10), dp(9), dp(10), dp(9));
        coordRow.addView(eHomeLon, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout.LayoutParams cRowLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cRowLp.bottomMargin = dp(8);
        card.addView(coordRow, cRowLp);

        grabLocBtn = btn(card, "📡 Записать GPS-точку дома (опционально)", Color.parseColor("#112240"), Color.parseColor("#93c5fd"));
        grabLocBtn.setOnClickListener(v -> grabCurrentLocation());

        Button actPermBtn = btn(card, "👟 Разрешить аппаратный шагомер", Color.parseColor("#1e2536"), Color.parseColor("#cbd5e1"));
        actPermBtn.setOnClickListener(v -> requestActivityPerm());

        TextView tip = new TextView(this);
        tip.setText("💡 Как проверить: встаньте в нужную точку → нажмите зелёную кнопку «Запомнить позицию (0,0,0)» → отойдите за жёлтый круг (отход для взвода) → вернитесь в зелёный круг. Внутренние датчики (компас+гироскоп+шаги+барометр) отслеживают ваш путь без GPS!");
        tip.setTextColor(Color.parseColor("#94a3b8"));
        tip.setTextSize(11);
        tip.setPadding(dp(2), dp(2), dp(2), 0);
        card.addView(tip);
    }

    private void buildUpdatesTab(LinearLayout body) {
        LinearLayout card = makeCard(body, 6, "Обновления с GitHub (v" + APP_VERSION + ")",
            "обновление апдейт версия github apk скачать релиз проверить");

        swUpdOnStart = switchRow(card,
            "Проверять обновления при запуске",
            "Тихо проверять наличие нового APK на GitHub при старте приложения",
            Prefs.isCheckUpdatesOnStart(this));

        updStatusLbl = new TextView(this);
        updStatusLbl.setText("Обновления скачиваются и устанавливаются прямо внутри приложения — без папки «Загрузки» и с автоудалением временного пакета");
        updStatusLbl.setTextColor(Color.parseColor("#94a3b8"));
        updStatusLbl.setTextSize(12);
        updStatusLbl.setPadding(0, dp(4), 0, dp(8));
        card.addView(updStatusLbl);

        updProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        updProgressBar.setMax(100);
        updProgressBar.setProgress(0);
        updProgressBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(10));
        pbLp.bottomMargin = dp(8);
        card.addView(updProgressBar, pbLp);

        checkUpdBtn = btn(card, "Проверить обновления", Color.parseColor("#112240"), Color.parseColor("#93c5fd"));
        dlApkBtn = btn(card, "⬇ Установить обновление", Color.parseColor("#10b981"), Color.WHITE);
        dlApkBtn.setVisibility(View.GONE);
        Button ghBtn = btn(card, "Открыть GitHub Releases (браузер)", Color.parseColor("#161b26"), Color.parseColor("#f1f5f9"));

        checkUpdBtn.setOnClickListener(v -> doCheckUpdates());
        dlApkBtn.setOnClickListener(v -> startInAppUpdate());
        ghBtn.setOnClickListener(v ->
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/" + GITHUB_REPO + "/releases")))
        );
    }

    private void applyFilter() {
        String q = searchEt.getText().toString().trim().toLowerCase(Locale.ROOT);
        boolean searching = !q.isEmpty();
        int visibleCount = 0;

        for (int i = 0; i < tabButtons.size(); i++) {
            Button tb = tabButtons.get(i);
            boolean sel = !searching && (i == activeTab);
            if (sel) {
                tb.setTextColor(Color.parseColor("#93c5fd"));
                tb.setBackground(box(Color.parseColor("#112240"), Color.parseColor("#3b82f6"), 9));
            } else {
                tb.setTextColor(Color.parseColor("#94a3b8"));
                tb.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 9));
            }
        }

        for (SettingCard sc : cards) {
            boolean show = searching ? sc.keywords.contains(q) : (sc.tabIndex == activeTab);
            sc.view.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) visibleCount++;
        }
        emptySearchLbl.setVisibility(visibleCount == 0 ? View.VISIBLE : View.GONE);
    }

    private void refreshAccountSpinner() {
        suppressAccSpinner = true;
        List<String> labels = new ArrayList<>();
        for (int i = 0; i < accounts.size(); i++) {
            Prefs.Account a = accounts.get(i);
            String mark = a.isReady() ? "✓ " : "○ ";
            labels.add(mark + (i + 1) + ". " + (a.label.isEmpty() ? "Домофон" : a.label));
        }
        accSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, labels));
        accSpinner.setSelection(Math.max(0, Math.min(currentAccIdx, accounts.size() - 1)));
        suppressAccSpinner = false;
    }

    private void syncUiToCurrentAccount() {
        if (currentAccIdx < 0 || currentAccIdx >= accounts.size()) return;
        Prefs.Account a = accounts.get(currentAccIdx);
        a.label = eLabel.getText().toString().trim();
        if (a.label.isEmpty()) a.label = "Домофон Дом.ру";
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
        long qh = Math.max(1L, Math.round(a.quotaSeconds / 3600.0));
        accSummaryLbl.setText(a.isReady()
            ? ("✓ Настроен • Place " + a.placeId + " • Door " + a.doorId + " • Архив " + qh + "ч")
            : "○ Аккаунт ещё не настроен — перейдите в «Вход по SMS» или «Подключение»");
    }

    private void saveAllAndClose() {
        syncUiToCurrentAccount();
        Prefs.Account activeAcc = accounts.get(currentAccIdx);
        Prefs.saveAccounts(this, accounts, activeAcc.id);
        int cIdx = Math.max(0, Math.min(COURIER_OPTS.length - 1, courierSpinner.getSelectedItemPosition()));
        Prefs.saveGlobalSettings(
            this,
            swConfirmOpen.isChecked(),
            swLightStream.isChecked(),
            swSoundCall.isChecked(),
            swVibrateCall.isChecked(),
            COURIER_OPTS[cIdx],
            swDnd.isChecked(),
            dndStartSpinner.getSelectedItemPosition(),
            dndEndSpinner.getSelectedItemPosition(),
            swUpdOnStart.isChecked()
        );
        int rIdx = Math.max(0, Math.min(RADIUS_OPTS.length - 1, proxRadiusSpinner.getSelectedItemPosition()));
        int aIdx = Math.max(0, Math.min(AWAY_OPTS.length - 1, proxAwaySpinner.getSelectedItemPosition()));
        int sIdx = Math.max(0, Math.min(STEP_OPTS.length - 1, proxStepSpinner.getSelectedItemPosition()));
        boolean proxOn = swProxEnabled.isChecked();
        int proxMode = proxModeSpinner.getSelectedItemPosition();
        Prefs.saveProxSettings(
            this,
            proxOn,
            RADIUS_OPTS[rIdx],
            AWAY_OPTS[aIdx],
            STEP_OPTS[sIdx],
            proxMode,
            proxSensSpinner.getSelectedItemPosition()
        );
        if (proxOn && proxMode == Prefs.PROX_MODE_GPS_GYRO && !ProximityGyroController.hasLocationPermission(this)) {
            requestPermissions(new String[]{
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            }, REQ_LOC_PERM);
            Toast.makeText(this, "Выдайте разрешение на геолокацию для GPS-режима", Toast.LENGTH_LONG).show();
            return;
        }
        SipForegroundService.startOrRefresh(this);
        Toast.makeText(this, "Настройки сохранены!", Toast.LENGTH_SHORT).show();
        finish();
    }

    private void anchorPhonePositionHere() {
        syncUiToCurrentAccount();
        Prefs.Account activeAcc = accounts.get(currentAccIdx);
        Prefs.saveAccounts(this, accounts, activeAcc.id);
        swProxEnabled.setChecked(true);
        int rIdx = Math.max(0, Math.min(RADIUS_OPTS.length - 1, proxRadiusSpinner.getSelectedItemPosition()));
        int aIdx = Math.max(0, Math.min(AWAY_OPTS.length - 1, proxAwaySpinner.getSelectedItemPosition()));
        int sIdx = Math.max(0, Math.min(STEP_OPTS.length - 1, proxStepSpinner.getSelectedItemPosition()));
        Prefs.saveProxSettings(
            this,
            true,
            RADIUS_OPTS[rIdx],
            AWAY_OPTS[aIdx],
            STEP_OPTS[sIdx],
            proxModeSpinner.getSelectedItemPosition(),
            proxSensSpinner.getSelectedItemPosition()
        );
        SipForegroundService.anchorCurrentPositionNow(this);
        Toast.makeText(this, "Позиция телефона (0, 0, 0) запомнена!", Toast.LENGTH_SHORT).show();
    }

    private void requestActivityPerm() {
        if (Build.VERSION.SDK_INT >= 29) {
            if (checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.ACTIVITY_RECOGNITION}, REQ_ACT_PERM);
            } else {
                Toast.makeText(this, "Аппаратный шагомер уже разрешён ✓", Toast.LENGTH_SHORT).show();
            }
        } else {
            Toast.makeText(this, "Шагомер уже активен ✓", Toast.LENGTH_SHORT).show();
        }
    }

    private void updateImuUi(
        String st, float x, float y, float z, float heading, int steps,
        boolean inZone, boolean armed, boolean anchored, boolean hasBaro
    ) {
        if (proxLiveStatusLbl != null && st != null && !st.isEmpty()) {
            proxLiveStatusLbl.setText("Статус: " + st);
            proxLiveStatusLbl.setTextColor(Color.parseColor(armed ? "#f59e0b" : (inZone ? "#34d399" : "#93c5fd")));
        }
        if (proxCoordsLbl != null) {
            String zStr = hasBaro ? String.format(Locale.US, "%+.1f м", z) : "нет баро";
            proxCoordsLbl.setText(String.format(
                Locale.US, "X: %+.1f м • Y: %+.1f м • Z: %s • Курс: %.0f° • Шаги: %d",
                x, y, zStr, heading, steps
            ));
        }
        if (imuRadarView != null) {
            int rIdx = Math.max(0, Math.min(RADIUS_OPTS.length - 1, proxRadiusSpinner.getSelectedItemPosition()));
            int aIdx = Math.max(0, Math.min(AWAY_OPTS.length - 1, proxAwaySpinner.getSelectedItemPosition()));
            imuRadarView.updateState(x, y, heading, RADIUS_OPTS[rIdx], AWAY_OPTS[aIdx], inZone, armed, anchored);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter();
        f.addAction(SipForegroundService.ACTION_PROX_STATUS);
        f.addAction(InAppUpdater.ACTION_UPDATE_PROGRESS);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(proxReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(proxReceiver, f);
        ProximityGyroController.Telemetry t = SipForegroundService.getLastTelemetry();
        if (t != null) {
            updateImuUi(t.statusText, t.posX, t.posY, t.posZ, t.headingDeg, t.steps, t.inZone, t.armedForReturn, t.anchored, t.hasBarometer);
        }
    }

    @Override
    protected void onPause() {
        try { unregisterReceiver(proxReceiver); } catch (Exception ignored) {}
        super.onPause();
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
        if (lm == null) {
            Toast.makeText(this, "GPS недоступен на устройстве", Toast.LENGTH_SHORT).show();
            return;
        }
        proxLiveStatusLbl.setText("Статус: Определяю точные координаты GPS...");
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
                    grabLocBtn.setEnabled(true);
                }
            }
            @Override public void onStatusChanged(String p, int s, Bundle e) {}
            @Override public void onProviderEnabled(String p) {}
            @Override public void onProviderDisabled(String p) {}
        };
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
            grabLocBtn.setEnabled(true);
            if (eHomeLat.getText().toString().trim().isEmpty()) {
                Location fallback = ProximityGyroController.getBestLastKnown(lm);
                if (fallback != null) applyGrabbedLocation(fallback);
                else {
                    proxLiveStatusLbl.setText("Статус: Не удалось получить GPS — включите геолокацию на телефоне");
                    proxLiveStatusLbl.setTextColor(Color.parseColor("#fb7185"));
                }
            }
        }, 8000L);
    }

    private void applyGrabbedLocation(Location loc) {
        eHomeLat.setText(String.format(Locale.US, "%.6f", loc.getLatitude()));
        eHomeLon.setText(String.format(Locale.US, "%.6f", loc.getLongitude()));
        syncUiToCurrentAccount();
        int acc = Math.round(loc.hasAccuracy() ? loc.getAccuracy() : 0f);
        proxLiveStatusLbl.setText("✓ Координаты записаны (точность ±" + acc + " м) — нажмите «СОХРАНИТЬ»");
        proxLiveStatusLbl.setTextColor(Color.parseColor("#34d399"));
    }

    private void requestBackgroundLocationPerm() {
        if (!ProximityGyroController.hasLocationPermission(this)) {
            requestPermissions(new String[]{
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            }, REQ_LOC_PERM);
            return;
        }
        if (Build.VERSION.SDK_INT >= 29) {
            if (checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, REQ_BG_LOC_PERM);
            } else {
                Toast.makeText(this, "Фоновый доступ к GPS уже разрешён ✓", Toast.LENGTH_SHORT).show();
            }
        } else {
            Toast.makeText(this, "Доступ к GPS уже разрешён ✓", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_LOC_PERM && ProximityGyroController.hasLocationPermission(this)) {
            if (pendingGrabAfterPerm) {
                pendingGrabAfterPerm = false;
                grabCurrentLocation();
            } else {
                Toast.makeText(this, "GPS разрешён! Нажмите «СОХРАНИТЬ» ещё раз.", Toast.LENGTH_SHORT).show();
            }
        } else if (requestCode == REQ_BG_LOC_PERM) {
            Toast.makeText(this, "Настройки фонового GPS обновлены", Toast.LENGTH_SHORT).show();
        } else if (requestCode == REQ_ACT_PERM) {
            SipForegroundService.startOrRefresh(this);
            Toast.makeText(this, "Аппаратный шагомер обновлён ✓", Toast.LENGTH_SHORT).show();
        }
    }

    private void setStatus(String msg, int color) {
        ui.post(() -> {
            statusLbl.setText(msg);
            statusLbl.setTextColor(color);
        });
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
        if (phone.isEmpty()) {
            setSmsStatus("Введите номер телефона", Color.parseColor("#fb7185"));
            return;
        }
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
        if (c == null) {
            setSmsStatus("Сначала найдите аккаунт по телефону", Color.parseColor("#fb7185"));
            return;
        }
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
        if (c == null) {
            setSmsStatus("Сначала найдите аккаунт", Color.parseColor("#fb7185"));
            return;
        }
        String phone = ePhone.getText().toString().trim();
        String code = eSms.getText().toString().trim();
        if (code.isEmpty()) {
            setSmsStatus("Введите код из SMS", Color.parseColor("#fb7185"));
            return;
        }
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
                    eToken.setText(token);
                    eOp.setText(op);
                    if (!finalPid.isEmpty()) ePlace.setText(finalPid);
                    syncUiToCurrentAccount();
                });

                // FIX: Pass fresh (token, op, pid) directly — never read EditText before ui.post runs!
                doAutoDiscoverWithValues(token, op, finalPid);
            } catch (Exception e) {
                setSmsStatus("Ошибка входа: " + e.getMessage(), Color.parseColor("#fb7185"));
            }
        }).start();
    }

    private void doAutoDiscoverWithValues(String token, String op, String prefPlace) {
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
                    setSmsStatus("Домофон не найден на этом договоре (возможно, услуга не подключена)", Color.parseColor("#fb7185"));
                    setConnStatus("Домофон не найден на этом договоре", Color.parseColor("#fb7185"));
                    return;
                }
                ui.post(() -> {
                    eToken.setText(token.trim());
                    ePlace.setText(res.placeId);
                    eDoor.setText(res.doorId);
                    eCam.setText(res.cameraId);
                    eOp.setText(res.operator);
                    eLabel.setText(res.label);

                    Prefs.Account cur = accounts.get(currentAccIdx);
                    cur.quotaSeconds = res.quotaSeconds;
                    syncUiToCurrentAccount();
                    refreshAccountSpinner();
                    loadAccountToUi(cur);

                    long hrs = Math.max(1L, Math.round(res.quotaSeconds / 3600.0));
                    String okMsg = "✓ Найдено: " + res.label + " (архив " + hrs + "ч) — нажмите «СОХРАНИТЬ»";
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
        setConnStatus("Проверяю связь с сервером Дом.ру...", Color.parseColor("#f59e0b"));
        new Thread(() -> {
            try {
                DomruApi.HttpResult r = DomruApi.request("GET", "/rest/v1/places/" + pid + "/accesscontrols", tok, op, pid, null);
                if (r.code == 200) {
                    JSONArray arr = new JSONObject(r.text()).optJSONArray("data");
                    int cnt = (arr == null) ? 0 : arr.length();
                    long quota = 259200L;
                    if (arr != null && cnt > 0) {
                        quota = arr.getJSONObject(0).optLong("quota", 259200L);
                    }
                    final long fq = Math.max(300L, quota);
                    ui.post(() -> {
                        accounts.get(currentAccIdx).quotaSeconds = fq;
                        long hrs = Math.max(1L, Math.round(fq / 3600.0));
                        setConnStatus("✓ Связь OK! Домофонов: " + cnt + " • Архив: " + hrs + "ч", Color.parseColor("#34d399"));
                    });
                } else {
                    setConnStatus("✕ Ошибка доступа (HTTP " + r.code + ") — обновите токен", Color.parseColor("#fb7185"));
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
            try {
                URL u = new URL("https://api.github.com/repos/" + GITHUB_REPO + "/releases/latest");
                HttpURLConnection c = (HttpURLConnection) u.openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                c.setRequestProperty("Accept", "application/vnd.github+json");
                c.setRequestProperty("User-Agent", "DomruIntercomProAndroid/" + APP_VERSION);
                int code = c.getResponseCode();
                InputStream is = (code >= 200 && code < 300) ? c.getInputStream() : c.getErrorStream();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                if (is != null) {
                    byte[] b = new byte[4096];
                    int n;
                    while ((n = is.read(b)) > 0) bos.write(b, 0, n);
                    is.close();
                }
                c.disconnect();

                if (code != 200) {
                    ui.post(() -> {
                        checkUpdBtn.setEnabled(true);
                        checkUpdBtn.setText("Проверить обновления");
                        updStatusLbl.setText("Релизы пока не найдены (HTTP " + code + ")");
                        updStatusLbl.setTextColor(Color.parseColor("#fb7185"));
                    });
                    return;
                }

                JSONObject rel = new JSONObject(new String(bos.toByteArray(), StandardCharsets.UTF_8));
                String tag = rel.optString("tag_name", "").trim();
                String htmlUrl = rel.optString("html_url", "https://github.com/" + GITHUB_REPO + "/releases");
                String apkUrl = htmlUrl;
                JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.getJSONObject(i);
                        if (a.optString("name", "").toLowerCase(Locale.ROOT).endsWith(".apk")) {
                            apkUrl = a.optString("browser_download_url", htmlUrl);
                            break;
                        }
                    }
                }
                String cleanRemote = tag.startsWith("v") ? tag.substring(1) : tag;
                boolean newer = !cleanRemote.isEmpty() && !cleanRemote.equals(APP_VERSION);
                final String finalApkUrl = apkUrl;

                ui.post(() -> {
                    checkUpdBtn.setEnabled(true);
                    checkUpdBtn.setText("Проверить обновления");
                    latestApkUrl = finalApkUrl;
                    if (newer) {
                        updStatusLbl.setText("★ Доступно обновление: " + tag + " (у вас v" + APP_VERSION + ")");
                        updStatusLbl.setTextColor(Color.parseColor("#93c5fd"));
                        dlApkBtn.setText("⬇ Установить " + tag + " прямо здесь");
                        dlApkBtn.setVisibility(View.VISIBLE);
                    } else {
                        updStatusLbl.setText("✓ Установлена актуальная версия (" + tag + ")");
                        updStatusLbl.setTextColor(Color.parseColor("#34d399"));
                        dlApkBtn.setText("⬇ Переустановить " + tag + " (in-app)");
                        dlApkBtn.setVisibility(View.VISIBLE);
                    }
                });
            } catch (Exception e) {
                ui.post(() -> {
                    checkUpdBtn.setEnabled(true);
                    checkUpdBtn.setText("Проверить обновления");
                    updStatusLbl.setText("Ошибка связи с GitHub: " + e.getMessage());
                    updStatusLbl.setTextColor(Color.parseColor("#fb7185"));
                });
            }
        }, "AndroidUpdCheck").start();
    }

    private void startInAppUpdate() {
        if (latestApkUrl == null || latestApkUrl.isEmpty()) return;
        dlApkBtn.setEnabled(false);
        updProgressBar.setVisibility(View.VISIBLE);
        updProgressBar.setIndeterminate(true);
        updStatusLbl.setText("Подготовка к скачиванию...");
        updStatusLbl.setTextColor(Color.parseColor("#fcd34d"));

        InAppUpdater.downloadAndInstall(this, latestApkUrl, new InAppUpdater.Listener() {
            @Override
            public void onProgress(String text, int percent) {
                ui.post(() -> {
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
                    updProgressBar.setIndeterminate(false);
                    updProgressBar.setProgress(100);
                    updStatusLbl.setText(text);
                    updStatusLbl.setTextColor(Color.parseColor("#34d399"));
                });
            }

            @Override
            public void onError(String errText) {
                ui.post(() -> {
                    updProgressBar.setVisibility(View.GONE);
                    dlApkBtn.setEnabled(true);
                    updStatusLbl.setText(errText);
                    updStatusLbl.setTextColor(Color.parseColor("#fb7185"));
                });
            }
        });
    }
}
