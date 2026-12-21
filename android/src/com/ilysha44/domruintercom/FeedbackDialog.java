package com.ilysha44.domruintercom;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Voluntary, transparent in-app feedback survey modal (posts directly to Google Forms).
 * Zero background telemetry, zero tokens/addresses/device IDs.
 */
public final class FeedbackDialog {
    public static final String SURVEY_VERSION = "2.5.0";
    private static final String FORM_ID = "1FAIpQLScpk2gDqFawWUOqAZxBvJwiOWyQ8rOsJQoMboxRF_7Urbn9FA";
    public static final String FORM_ACTION_URL = "https://docs.google.com/forms/d/e/" + FORM_ID + "/formResponse";
    public static final String FORM_VIEW_URL = "https://docs.google.com/forms/d/e/" + FORM_ID + "/viewform";

    private static final String ENTRY_PLATFORM = "entry.1959546880";
    private static final String ENTRY_RATING = "entry.1916511581";
    private static final String ENTRY_FEATURES = "entry.252958273";
    private static final String ENTRY_LOCATION = "entry.1070024940";
    private static final String ENTRY_COMMENT = "entry.712167264";

    private static final String[] RATING_LABELS = {
        "Выберите оценку (1–5)",
        "1 / 5 — Есть серьёзные проблемы",
        "2 / 5 — Многое нужно доработать",
        "3 / 5 — Неплохо, но есть нюансы",
        "4 / 5 — Хорошо, удобно пользоваться",
        "5 / 5 — Отлично!"
    };

    private static final String[] FEATURES = {
        "Живое видео",
        "Архив / Экран",
        "SIP-звонки",
        "RF-автооткрытие",
        "Режим курьера",
        "Плитка шторки",
        "Несколько подъездов",
        "Зум камеры"
    };

    public static String getPlatformSummary(Context ctx) {
        String rel = (Build.VERSION.RELEASE != null && !Build.VERSION.RELEASE.trim().isEmpty())
            ? Build.VERSION.RELEASE.trim() : String.valueOf(Build.VERSION.SDK_INT);
        return "Android " + rel + " • v" + InAppUpdater.getInstalledVersionName(ctx);
    }

    public static void show(Activity act, boolean isAutoPrompt) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        UiKit.Theme t = UiKit.theme(act);
        Handler ui = new Handler(Looper.getMainLooper());

        Dialog dlg = new Dialog(act);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dlg.setCancelable(true);

        LinearLayout sheet = new LinearLayout(act);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(UiKit.boxHex(act, t.surface, t.border, 18));
        sheet.setPadding(UiKit.dp(act, 16), UiKit.dp(act, 15), UiKit.dp(act, 16), UiKit.dp(act, 15));

        // Header
        LinearLayout hdr = new LinearLayout(act);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(act);
        title.setText("💬 Как вам приложение?");
        title.setTextColor(Color.parseColor(t.text));
        title.setTextSize(UiKit.sp(act, 16.5f));
        title.setTypeface(null, Typeface.BOLD);
        hdr.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView privBadge = new TextView(act);
        privBadge.setText("🔒 Анонимно");
        privBadge.setTextColor(Color.parseColor(t.isLight ? "#047857" : "#34d399"));
        privBadge.setTextSize(UiKit.sp(act, 10f));
        privBadge.setTypeface(null, Typeface.BOLD);
        privBadge.setBackground(UiKit.boxHex(act, t.isLight ? "#d1fae5" : "#0d2b22", "#10b981", 7));
        privBadge.setPadding(UiKit.dp(act, 7), UiKit.dp(act, 3), UiKit.dp(act, 7), UiKit.dp(act, 3));
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pbLp.rightMargin = UiKit.dp(act, 6);
        hdr.addView(privBadge, pbLp);

        Button xBtn = new Button(act);
        xBtn.setText("✕");
        xBtn.setTextColor(Color.parseColor(t.textSub));
        xBtn.setTextSize(UiKit.sp(act, 12.5f));
        xBtn.setAllCaps(false);
        xBtn.setMinWidth(0);
        xBtn.setMinimumWidth(0);
        xBtn.setPadding(UiKit.dp(act, 9), 0, UiKit.dp(act, 9), 0);
        xBtn.setBackground(UiKit.boxHex(act, t.inputBg, t.border, 9));
        xBtn.setOnClickListener(v -> dlg.dismiss());
        hdr.addView(xBtn, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, UiKit.dp(act, 32)));
        sheet.addView(hdr);

        TextView sub = new TextView(act);
        sub.setText(isAutoPrompt
            ? "Короткий опрос на 30 сек после обновления. Отправляется только то, что вы выберете ниже — без токенов и адресов."
            : "Расскажите, чем пользуетесь и что улучшить. Отправляются только поля ниже — без токенов и адресов.");
        sub.setTextColor(Color.parseColor(t.textSub));
        sub.setTextSize(UiKit.sp(act, 11f));
        sub.setPadding(0, UiKit.dp(act, 6), 0, UiKit.dp(act, 10));
        sheet.addView(sub);

        // Scrollable form body
        ScrollView sv = new ScrollView(act);
        LinearLayout form = new LinearLayout(act);
        form.setOrientation(LinearLayout.VERTICAL);

        final int[] selectedRating = {0};
        final Set<String> selectedFeatures = new LinkedHashSet<>();
        final boolean[] sending = {false};

        // 1. Rating stars
        TextView q1 = sectionLabel(act, t, "1. Общая оценка");
        form.addView(q1);

        LinearLayout starsRow = new LinearLayout(act);
        starsRow.setOrientation(LinearLayout.HORIZONTAL);
        List<Button> starBtns = new ArrayList<>();
        TextView ratingLbl = new TextView(act);
        ratingLbl.setText(RATING_LABELS[0]);
        ratingLbl.setTextColor(Color.parseColor(t.textSub));
        ratingLbl.setTextSize(UiKit.sp(act, 11f));
        ratingLbl.setPadding(0, UiKit.dp(act, 4), 0, UiKit.dp(act, 10));

        for (int i = 1; i <= 5; i++) {
            final int val = i;
            Button sb = new Button(act);
            sb.setText("★ " + i);
            sb.setTextSize(UiKit.sp(act, 12f));
            sb.setTypeface(null, Typeface.BOLD);
            sb.setAllCaps(false);
            sb.setMinWidth(0);
            sb.setMinimumWidth(0);
            sb.setPadding(0, 0, 0, 0);
            sb.setTextColor(Color.parseColor(t.textSub));
            sb.setBackground(UiKit.boxHex(act, t.inputBg, t.border, 9));
            sb.setOnClickListener(v -> {
                selectedRating[0] = val;
                for (int k = 0; k < starBtns.size(); k++) {
                    boolean active = (k + 1) <= val;
                    Button b = starBtns.get(k);
                    b.setTextColor(Color.parseColor(active ? (t.isLight ? "#b45309" : "#fcd34d") : t.textSub));
                    b.setBackground(UiKit.boxHex(act,
                        active ? (t.isLight ? "#fef3c7" : "#2c200b") : t.inputBg,
                        active ? "#f59e0b" : t.border, 9));
                }
                ratingLbl.setText(RATING_LABELS[val]);
                ratingLbl.setTextColor(Color.parseColor(t.isLight ? "#b45309" : "#fcd34d"));
            });
            LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, UiKit.dp(act, 36), 1f);
            if (i < 5) sLp.rightMargin = UiKit.dp(act, 5);
            starsRow.addView(sb, sLp);
            starBtns.add(sb);
        }
        form.addView(starsRow);
        form.addView(ratingLbl);

        // 2. Features multi-select chips (2 columns)
        form.addView(sectionLabel(act, t, "2. Чем пользуетесь чаще всего?"));
        for (int i = 0; i < FEATURES.length; i += 2) {
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < 2 && (i + c) < FEATURES.length; c++) {
                final String feat = FEATURES[i + c];
                Button cb = new Button(act);
                cb.setText(feat);
                cb.setTextSize(UiKit.sp(act, 11f));
                cb.setTypeface(null, Typeface.BOLD);
                cb.setAllCaps(false);
                cb.setMinWidth(0);
                cb.setMinimumWidth(0);
                cb.setPadding(UiKit.dp(act, 6), 0, UiKit.dp(act, 6), 0);
                UiKit.styleChip(act, cb, false);
                cb.setOnClickListener(v -> {
                    boolean active;
                    if (selectedFeatures.contains(feat)) {
                        selectedFeatures.remove(feat);
                        active = false;
                    } else {
                        selectedFeatures.add(feat);
                        active = true;
                    }
                    UiKit.styleChip(act, cb, active);
                });
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, UiKit.dp(act, 34), 1f);
                if (c == 0) cLp.rightMargin = UiKit.dp(act, 6);
                row.addView(cb, cLp);
            }
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rLp.bottomMargin = UiKit.dp(act, 6);
            form.addView(row, rLp);
        }

        // 3. Location (optional)
        TextView q3 = sectionLabel(act, t, "3. Город / страна (по желанию)");
        q3.setPadding(0, UiKit.dp(act, 4), 0, UiKit.dp(act, 5));
        form.addView(q3);

        EditText locEt = new EditText(act);
        locEt.setHint("Например: Казань, Россия");
        locEt.setHintTextColor(Color.parseColor(t.textSub));
        locEt.setTextColor(Color.parseColor(t.text));
        locEt.setTextSize(UiKit.sp(act, 12.5f));
        locEt.setSingleLine(true);
        locEt.setBackground(UiKit.boxHex(act, t.inputBg, t.border, 10));
        locEt.setPadding(UiKit.dp(act, 11), UiKit.dp(act, 9), UiKit.dp(act, 11), UiKit.dp(act, 9));
        LinearLayout.LayoutParams locLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        locLp.bottomMargin = UiKit.dp(act, 10);
        form.addView(locEt, locLp);

        // 4. Comment / Bugs / Ideas
        form.addView(sectionLabel(act, t, "4. Отзыв, баги или идеи"));

        EditText msgEt = new EditText(act);
        msgEt.setHint("Что лагает или какую функцию добавить?");
        msgEt.setHintTextColor(Color.parseColor(t.textSub));
        msgEt.setTextColor(Color.parseColor(t.text));
        msgEt.setTextSize(UiKit.sp(act, 12.5f));
        msgEt.setMinLines(3);
        msgEt.setMaxLines(5);
        msgEt.setGravity(Gravity.TOP | Gravity.START);
        msgEt.setBackground(UiKit.boxHex(act, t.inputBg, t.border, 10));
        msgEt.setPadding(UiKit.dp(act, 11), UiKit.dp(act, 9), UiKit.dp(act, 11), UiKit.dp(act, 9));
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        msgLp.bottomMargin = UiKit.dp(act, 6);
        form.addView(msgEt, msgLp);

        String platStr = getPlatformSummary(act);
        TextView metaLbl = new TextView(act);
        metaLbl.setText("Автоматически добавится только версия: " + platStr);
        metaLbl.setTextColor(Color.parseColor(t.textSub));
        metaLbl.setTextSize(UiKit.sp(act, 10f));
        metaLbl.setPadding(0, 0, 0, UiKit.dp(act, 4));
        form.addView(metaLbl);

        sv.addView(form);
        int screenH = act.getResources().getDisplayMetrics().heightPixels;
        LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, Math.round(screenH * 0.52f));
        svLp.bottomMargin = UiKit.dp(act, 8);
        sheet.addView(sv, svLp);

        TextView statusLbl = new TextView(act);
        statusLbl.setTextSize(UiKit.sp(act, 11f));
        statusLbl.setTypeface(null, Typeface.BOLD);
        statusLbl.setVisibility(View.GONE);
        statusLbl.setPadding(0, 0, 0, UiKit.dp(act, 6));
        sheet.addView(statusLbl);

        // Action row
        LinearLayout btnRow = new LinearLayout(act);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        Button skipBtn = new Button(act);
        skipBtn.setText(isAutoPrompt ? "Не сейчас" : "Закрыть");
        skipBtn.setTextColor(Color.parseColor(t.text));
        skipBtn.setTextSize(UiKit.sp(act, 12f));
        skipBtn.setTypeface(null, Typeface.BOLD);
        skipBtn.setAllCaps(false);
        skipBtn.setBackground(UiKit.boxHex(act, t.inputBg, t.border, 10));
        skipBtn.setOnClickListener(v -> dlg.dismiss());
        LinearLayout.LayoutParams skLp = new LinearLayout.LayoutParams(0, UiKit.dp(act, 42), 1f);
        skLp.rightMargin = UiKit.dp(act, 8);
        btnRow.addView(skipBtn, skLp);

        Button sendBtn = new Button(act);
        sendBtn.setText("Отправить отзыв");
        sendBtn.setTextColor(Color.WHITE);
        sendBtn.setTextSize(UiKit.sp(act, 12.5f));
        sendBtn.setTypeface(null, Typeface.BOLD);
        sendBtn.setAllCaps(false);
        sendBtn.setBackground(UiKit.boxHex(act, t.accent, t.accent, 10));
        btnRow.addView(sendBtn, new LinearLayout.LayoutParams(0, UiKit.dp(act, 42), 1.45f));
        sheet.addView(btnRow);

        TextView browserLink = new TextView(act);
        browserLink.setText("Открыть Google Форму в браузере ↗");
        browserLink.setTextColor(Color.parseColor(t.accentText));
        browserLink.setTextSize(UiKit.sp(act, 11f));
        browserLink.setGravity(Gravity.CENTER);
        browserLink.setPadding(0, UiKit.dp(act, 9), 0, UiKit.dp(act, 2));
        browserLink.setOnClickListener(v -> {
            Prefs.setFeedbackSurveySeenVersion(act, SURVEY_VERSION);
            try {
                act.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(FORM_VIEW_URL)));
            } catch (Exception ignored) {}
            dlg.dismiss();
        });
        sheet.addView(browserLink);

        sendBtn.setOnClickListener(v -> {
            if (sending[0]) return;
            String loc = locEt.getText().toString().trim();
            String msg = msgEt.getText().toString().trim();
            if (selectedRating[0] == 0 && selectedFeatures.isEmpty() && loc.isEmpty() && msg.isEmpty()) {
                statusLbl.setText("Выберите оценку или напишите пару слов перед отправкой");
                statusLbl.setTextColor(Color.parseColor("#f59e0b"));
                statusLbl.setVisibility(View.VISIBLE);
                return;
            }
            sending[0] = true;
            sendBtn.setEnabled(false);
            sendBtn.setText("Отправляю...");
            statusLbl.setText("Отправка отзыва...");
            statusLbl.setTextColor(Color.parseColor(t.textSub));
            statusLbl.setVisibility(View.VISIBLE);

            final int rVal = selectedRating[0];
            final String fVal = joinFeatures(selectedFeatures);
            final String lVal = loc.length() > 120 ? loc.substring(0, 120) : loc;
            final String mVal = msg.length() > 2000 ? msg.substring(0, 2000) : msg;

            new Thread(() -> {
                String err = submitToGoogleForms(platStr, rVal, fVal, lVal, mVal);
                ui.post(() -> {
                    sending[0] = false;
                    if (act.isFinishing() || act.isDestroyed()) return;
                    if (err == null) {
                        Prefs.setFeedbackSurveySeenVersion(act, SURVEY_VERSION);
                        Toast.makeText(act, "Спасибо! Отзыв отправлен ✓", Toast.LENGTH_SHORT).show();
                        dlg.dismiss();
                    } else {
                        sendBtn.setEnabled(true);
                        sendBtn.setText("Повторить");
                        statusLbl.setText("✕ " + err);
                        statusLbl.setTextColor(Color.parseColor("#fb7185"));
                        statusLbl.setVisibility(View.VISIBLE);
                    }
                });
            }, "FeedbackSubmit").start();
        });

        dlg.setOnDismissListener(d -> Prefs.setFeedbackSurveySeenVersion(act, SURVEY_VERSION));

        dlg.setContentView(sheet);
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int screenW = act.getResources().getDisplayMetrics().widthPixels;
            w.setLayout(Math.round(screenW * 0.92f), WindowManager.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.CENTER);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        dlg.show();
    }

    private static TextView sectionLabel(Activity act, UiKit.Theme t, String text) {
        TextView tv = new TextView(act);
        tv.setText(text);
        tv.setTextColor(Color.parseColor(t.text));
        tv.setTextSize(UiKit.sp(act, 12.5f));
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(0, UiKit.dp(act, 2), 0, UiKit.dp(act, 6));
        return tv;
    }

    private static String joinFeatures(Set<String> set) {
        StringBuilder sb = new StringBuilder();
        for (String s : set) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(s);
        }
        return sb.toString();
    }

    /** Returns null on success, or a human-readable error message. */
    private static String submitToGoogleForms(
        String platformVer, int rating, String features, String location, String comment
    ) {
        HttpURLConnection c = null;
        try {
            String ratingStr = (rating >= 1 && rating <= 5) ? (rating + "/5") : "";
            String body = ENTRY_PLATFORM + "=" + URLEncoder.encode(platformVer, "UTF-8")
                + "&" + ENTRY_RATING + "=" + URLEncoder.encode(ratingStr, "UTF-8")
                + "&" + ENTRY_FEATURES + "=" + URLEncoder.encode(features, "UTF-8")
                + "&" + ENTRY_LOCATION + "=" + URLEncoder.encode(location, "UTF-8")
                + "&" + ENTRY_COMMENT + "=" + URLEncoder.encode(comment, "UTF-8");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);

            URL u = new URL(FORM_ACTION_URL);
            c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(10_000);
            c.setReadTimeout(10_000);
            c.setDoOutput(true);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
            c.setRequestProperty("User-Agent", "DomruIntercomProAndroid/" + SURVEY_VERSION);
            c.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream os = c.getOutputStream()) {
                os.write(bytes);
                os.flush();
            }
            int code = c.getResponseCode();
            if (code >= 200 && code < 400) return null;
            return "Google Forms HTTP " + code;
        } catch (Exception e) {
            String m = e.getMessage();
            return "Ошибка сети" + (m != null && !m.isEmpty() ? (": " + m) : "");
        } finally {
            if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
        }
    }
}
