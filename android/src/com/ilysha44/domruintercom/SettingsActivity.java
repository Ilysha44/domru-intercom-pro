package com.ilysha44.domruintercom;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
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

public final class SettingsActivity extends Activity {
    public static final String APP_VERSION = "1.2.0";
    public static final String GITHUB_REPO = "Ilysha44/domru-intercom-pro";

    private EditText ePhone, eSms, eToken, ePlace, eDoor, eCam, eOp, eLabel;
    private Spinner addrSpinner;
    private TextView statusLbl, updStatusLbl;
    private Button checkUpdBtn, dlApkBtn;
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
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        parent.addView(et, lp);
        return et;
    }

    private Button btn(LinearLayout parent, String text, int bg, int fg) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(fg);
        b.setTextSize(13);
        b.setTypeface(null, Typeface.BOLD);
        b.setAllCaps(false);
        b.setBackground(box(bg, 0, 10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        lp.bottomMargin = dp(10);
        parent.addView(b, lp);
        return b;
    }

    private void section(LinearLayout parent, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#93c5fd"));
        tv.setTextSize(13);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(0, dp(10), 0, dp(6));
        parent.addView(tv);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Color.parseColor("#090b10"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(16), dp(16), dp(24));

        TextView title = new TextView(this);
        title.setText("Настройки Дом.ру");
        title.setTextColor(Color.parseColor("#f1f5f9"));
        title.setTextSize(20);
        title.setTypeface(null, Typeface.BOLD);
        root.addView(title);

        statusLbl = new TextView(this);
        statusLbl.setText("Войдите по SMS или вставьте Bearer Token");
        statusLbl.setTextColor(Color.parseColor("#94a3b8"));
        statusLbl.setTextSize(12);
        statusLbl.setPadding(0, dp(4), 0, dp(8));
        root.addView(statusLbl);

        section(root, "1. Быстрый вход по SMS");
        ePhone = input(root, "Телефон (+7 900 ...)", "");
        Button findBtn = btn(root, "Найти аккаунт", Color.parseColor("#112240"), Color.parseColor("#93c5fd"));
        addrSpinner = new Spinner(this);
        addrSpinner.setBackground(box(Color.parseColor("#161b26"), Color.parseColor("#232a3b"), 9));
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        spLp.bottomMargin = dp(8);
        root.addView(addrSpinner, spLp);

        Button smsBtn = btn(root, "Получить SMS", Color.parseColor("#1e2536"), Color.WHITE);
        eSms = input(root, "Код из SMS", "");
        Button loginBtn = btn(root, "Войти и определить ID", Color.parseColor("#10b981"), Color.WHITE);

        section(root, "2. Подключение (заполнится автоматически)");
        eToken = input(root, "Bearer Token", Prefs.getToken(this));
        Button autoBtn = btn(root, "Автоопределить ID по токену", Color.parseColor("#112240"), Color.parseColor("#93c5fd"));
        eLabel = input(root, "Название подъезда", Prefs.getLabel(this));
        ePlace = input(root, "Place ID", Prefs.getPlaceId(this));
        eDoor = input(root, "Door ID", Prefs.getDoorId(this));
        eCam = input(root, "Camera ID", Prefs.getCameraId(this));
        eOp = input(root, "Operator ID (например 2)", Prefs.getOperator(this));

        Button saveBtn = btn(root, "СОХРАНИТЬ И ЗАПУСТИТЬ SIP", Color.parseColor("#3b82f6"), Color.WHITE);

        section(root, "3. Обновления с GitHub (v" + APP_VERSION + ")");
        updStatusLbl = new TextView(this);
        updStatusLbl.setText("Нажмите «Проверить обновления», чтобы сверить версию с GitHub Releases");
        updStatusLbl.setTextColor(Color.parseColor("#94a3b8"));
        updStatusLbl.setTextSize(12);
        updStatusLbl.setPadding(0, 0, 0, dp(8));
        root.addView(updStatusLbl);

        checkUpdBtn = btn(root, "Проверить обновления", Color.parseColor("#112240"), Color.parseColor("#93c5fd"));
        dlApkBtn = btn(root, "⬇ Скачать новый APK", Color.parseColor("#10b981"), Color.WHITE);
        dlApkBtn.setVisibility(View.GONE);
        Button ghBtn = btn(root, "Открыть GitHub Releases", Color.parseColor("#161b26"), Color.parseColor("#f1f5f9"));

        checkUpdBtn.setOnClickListener(v -> doCheckUpdates());
        dlApkBtn.setOnClickListener(v -> {
            if (!latestApkUrl.isEmpty()) {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(latestApkUrl)));
            }
        });
        ghBtn.setOnClickListener(v ->
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/" + GITHUB_REPO + "/releases")))
        );

        findBtn.setOnClickListener(v -> doLookup());
        smsBtn.setOnClickListener(v -> doSendSms());
        loginBtn.setOnClickListener(v -> doConfirmSms());
        autoBtn.setOnClickListener(v -> doAutoDiscover(null));
        saveBtn.setOnClickListener(v -> {
            Prefs.saveConfig(this,
                eToken.getText().toString(),
                ePlace.getText().toString(),
                eDoor.getText().toString(),
                eCam.getText().toString(),
                eOp.getText().toString(),
                eLabel.getText().toString());
            SipForegroundService.startOrRefresh(this);
            Toast.makeText(this, "Сохранено! Подключаю SIP...", Toast.LENGTH_SHORT).show();
            finish();
        });

        sv.addView(root);
        setContentView(sv);
    }

    private void setStatus(String msg, int color) {
        ui.post(() -> { statusLbl.setText(msg); statusLbl.setTextColor(color); });
    }

    private void doLookup() {
        String phone = ePhone.getText().toString().trim();
        setStatus("Ищу аккаунт...", Color.parseColor("#f59e0b"));
        new Thread(() -> {
            try {
                List<JSONObject> found = DomruApi.lookupPhone(phone);
                ui.post(() -> {
                    contracts.clear();
                    contracts.addAll(found);
                    List<String> labels = new ArrayList<>();
                    for (int i = 0; i < found.size(); i++) {
                        JSONObject c = found.get(i);
                        labels.add((i + 1) + ". " + c.optString("address", c.optString("accountId")));
                    }
                    ArrayAdapter<String> ad = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, labels);
                    addrSpinner.setAdapter(ad);
                    if (found.isEmpty()) setStatus("Аккаунт не найден", Color.parseColor("#fb7185"));
                    else setStatus("Найдено адресов: " + found.size() + " — нажмите «Получить SMS»", Color.parseColor("#34d399"));
                });
            } catch (Exception e) {
                setStatus("Ошибка: " + e.getMessage(), Color.parseColor("#fb7185"));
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
        if (c == null) { setStatus("Сначала найдите аккаунт", Color.parseColor("#fb7185")); return; }
        String phone = ePhone.getText().toString().trim();
        setStatus("Отправляю SMS...", Color.parseColor("#f59e0b"));
        new Thread(() -> {
            try {
                boolean ok = DomruApi.sendSms(phone, c);
                setStatus(ok ? "SMS отправлен! Введите код ниже." : "Не удалось отправить SMS",
                    Color.parseColor(ok ? "#34d399" : "#fb7185"));
            } catch (Exception e) {
                setStatus("Ошибка SMS: " + e.getMessage(), Color.parseColor("#fb7185"));
            }
        }).start();
    }

    private void doConfirmSms() {
        JSONObject c = selectedContract();
        if (c == null) return;
        String phone = ePhone.getText().toString().trim();
        String code = eSms.getText().toString().trim();
        setStatus("Получаю токен...", Color.parseColor("#f59e0b"));
        new Thread(() -> {
            try {
                String token = DomruApi.confirmSms(phone, c, code);
                if (token == null || token.isEmpty()) {
                    setStatus("Неверный код SMS", Color.parseColor("#fb7185"));
                    return;
                }
                String op = String.valueOf(c.optLong("operatorId", 2));
                String pid = c.optString("placeId", "");
                ui.post(() -> {
                    eToken.setText(token);
                    eOp.setText(op);
                    if (!pid.isEmpty()) ePlace.setText(pid);
                });
                doAutoDiscover(pid);
            } catch (Exception e) {
                setStatus("Ошибка входа: " + e.getMessage(), Color.parseColor("#fb7185"));
            }
        }).start();
    }

    private void doAutoDiscover(String prefPlace) {
        String token = eToken.getText().toString().trim();
        String op = eOp.getText().toString().trim();
        setStatus("Определяю ID домофона...", Color.parseColor("#f59e0b"));
        new Thread(() -> {
            try {
                String[] res = DomruApi.autoDiscover(token, op, prefPlace);
                if (res == null) {
                    setStatus("Домофон не найден на этом договоре", Color.parseColor("#fb7185"));
                    return;
                }
                ui.post(() -> {
                    ePlace.setText(res[0]);
                    eDoor.setText(res[1]);
                    eCam.setText(res[2]);
                    eOp.setText(res[3]);
                    eLabel.setText(res[4]);
                    setStatus("✓ Найдено: " + res[4] + " — нажмите «СОХРАНИТЬ»", Color.parseColor("#34d399"));
                });
            } catch (Exception e) {
                setStatus("Ошибка: " + e.getMessage(), Color.parseColor("#fb7185"));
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
                        if (a.optString("name", "").toLowerCase().endsWith(".apk")) {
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
                        dlApkBtn.setText("⬇ Скачать APK (" + tag + ")");
                        dlApkBtn.setVisibility(View.VISIBLE);
                    } else {
                        updStatusLbl.setText("✓ Установлена актуальная версия (" + tag + ")");
                        updStatusLbl.setTextColor(Color.parseColor("#34d399"));
                        dlApkBtn.setText("⬇ Перескачать APK (" + tag + ")");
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
}
