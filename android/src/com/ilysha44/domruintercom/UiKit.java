package com.ilysha44.domruintercom;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * Shared Obsidian-dark UI helpers with global UI scale support (80% - 130%)
 * and a modern dark account switcher modal.
 */
public final class UiKit {
    public static final class Theme {
        public final String id, name;
        public final String bg, surface, card, inputBg, border;
        public final String text, textSub, accent, accentBg, accentText, door;
        public final boolean isLight;

        public Theme(
            String id, String name, boolean isLight,
            String bg, String surface, String card, String inputBg, String border,
            String text, String textSub, String accent, String accentBg, String accentText, String door
        ) {
            this.id = id; this.name = name; this.isLight = isLight;
            this.bg = bg; this.surface = surface; this.card = card; this.inputBg = inputBg; this.border = border;
            this.text = text; this.textSub = textSub; this.accent = accent; this.accentBg = accentBg;
            this.accentText = accentText; this.door = door;
        }
    }

    public static final Theme[] ALL_THEMES = {
        new Theme("obsidian", "Obsidian Dark", false,
            "#080b11", "#0e121c", "#111622", "#161c2a", "#232d42",
            "#f1f5f9", "#94a3b8", "#3b82f6", "#112240", "#93c5fd", "#e11d48"),
        new Theme("midnight", "Midnight Emerald", false,
            "#070c0b", "#0d1513", "#101c19", "#142320", "#203631",
            "#ecfdf5", "#86b5a9", "#10b981", "#0b2b21", "#6ee7b7", "#e11d48"),
        new Theme("cyber", "Cyber Violet", false,
            "#0b0814", "#120e21", "#17122a", "#1d1636", "#302652",
            "#f5f3ff", "#a79ec7", "#8b5cf6", "#24164a", "#c4b5fd", "#ec4899"),
        new Theme("amber", "Carbon Amber", false,
            "#0d0b09", "#161310", "#1c1813", "#231d17", "#362d24",
            "#fef3c7", "#b8a68e", "#f59e0b", "#332208", "#fcd34d", "#dc2626"),
        new Theme("light", "Arctic Light", true,
            "#eef2f7", "#ffffff", "#ffffff", "#f1f5f9", "#cbd5e1",
            "#0f172a", "#475569", "#2563eb", "#dbeafe", "#1d4ed8", "#e11d48")
    };

    public static Theme themeById(String id) {
        if (id != null) {
            for (Theme t : ALL_THEMES) if (t.id.equalsIgnoreCase(id)) return t;
        }
        return ALL_THEMES[0];
    }

    public static Theme theme(Context ctx) {
        return themeById(Prefs.getThemeId(ctx));
    }

    public static float scale(Context ctx) {
        return Prefs.getUiScale(ctx);
    }

    /** Raw density pixels (unscaled). */
    public static int rawDp(Context ctx, float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    /** Gently scaled layout dp so buttons & paddings grow cleanly without clipping. */
    public static int dp(Context ctx, float v) {
        float factor = 0.65f + 0.35f * scale(ctx);
        return Math.round(v * factor * ctx.getResources().getDisplayMetrics().density);
    }

    /** Scaled text size (in sp). */
    public static float sp(Context ctx, float baseSp) {
        return baseSp * scale(ctx);
    }

    public static GradientDrawable box(Context ctx, int bg, int stroke, float radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bg);
        gd.setCornerRadius(rawDp(ctx, radiusDp));
        if (stroke != 0) gd.setStroke(rawDp(ctx, 1), stroke);
        return gd;
    }

    public static GradientDrawable boxHex(Context ctx, String bgHex, String strokeHex, float radiusDp) {
        int bg = Color.parseColor(bgHex);
        int st = (strokeHex == null || strokeHex.isEmpty()) ? 0 : Color.parseColor(strokeHex);
        return box(ctx, bg, st, radiusDp);
    }

    public static void styleChip(Context ctx, Button b, boolean active) {
        Theme t = theme(ctx);
        if (active) {
            b.setTextColor(Color.parseColor(t.accentText));
            b.setBackground(boxHex(ctx, t.accentBg, t.accent, 10));
        } else {
            b.setTextColor(Color.parseColor(t.textSub));
            b.setBackground(boxHex(ctx, t.inputBg, t.border, 10));
        }
    }

    public interface AccountPickListener {
        void onAccountSelected(Prefs.Account acc);
        void onAddNewRequested();
    }

    /** Themed modal for choosing or adding an intercom account. */
    public static void showAccountPickerDialog(Activity act, AccountPickListener listener) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        Theme t = theme(act);
        List<Prefs.Account> accs = Prefs.getAccounts(act);
        String activeId = Prefs.getActiveAccount(act).id;

        Dialog dlg = new Dialog(act);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout sheet = new LinearLayout(act);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(boxHex(act, t.surface, t.border, 18));
        sheet.setPadding(dp(act, 16), dp(act, 16), dp(act, 16), dp(act, 16));

        // Header
        LinearLayout hdr = new LinearLayout(act);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(act);
        title.setText("Выбор домофона");
        title.setTextColor(Color.parseColor(t.text));
        title.setTextSize(sp(act, 17));
        title.setTypeface(null, Typeface.BOLD);
        hdr.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button xBtn = new Button(act);
        xBtn.setText("✕");
        xBtn.setTextColor(Color.parseColor(t.textSub));
        xBtn.setTextSize(sp(act, 13));
        xBtn.setAllCaps(false);
        xBtn.setMinWidth(0);
        xBtn.setMinimumWidth(0);
        xBtn.setPadding(dp(act, 10), 0, dp(act, 10), 0);
        xBtn.setBackground(boxHex(act, t.inputBg, t.border, 9));
        xBtn.setOnClickListener(v -> dlg.dismiss());
        hdr.addView(xBtn, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(act, 34)));
        LinearLayout.LayoutParams hdrLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hdrLp.bottomMargin = dp(act, 12);
        sheet.addView(hdr, hdrLp);

        ScrollView sv = new ScrollView(act);
        LinearLayout list = new LinearLayout(act);
        list.setOrientation(LinearLayout.VERTICAL);

        for (Prefs.Account a : accs) {
            boolean isAct = a.id.equals(activeId);
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(boxHex(act, isAct ? t.accentBg : t.inputBg, isAct ? t.accent : t.border, 12));
            row.setPadding(dp(act, 12), dp(act, 11), dp(act, 12), dp(act, 11));

            TextView dot = new TextView(act);
            dot.setText(a.isReady() ? "●" : "○");
            dot.setTextColor(Color.parseColor(isAct ? "#10b981" : (a.isReady() ? t.accent : t.textSub)));
            dot.setTextSize(sp(act, 14));
            dot.setPadding(0, 0, dp(act, 10), 0);
            row.addView(dot);

            LinearLayout col = new LinearLayout(act);
            col.setOrientation(LinearLayout.VERTICAL);
            TextView name = new TextView(act);
            name.setText(a.label.isEmpty() ? "Домофон Дом.ру" : a.label);
            name.setTextColor(Color.parseColor(t.text));
            name.setTextSize(sp(act, 14));
            name.setTypeface(null, Typeface.BOLD);
            name.setSingleLine(true);
            col.addView(name);

            long hrs = Math.max(1L, Math.round(a.quotaSeconds / 3600.0));
            TextView sub = new TextView(act);
            sub.setText(a.isReady() ? ("Подключён • Архив " + hrs + "ч") : "Не настроен (войдите по SMS)");
            sub.setTextColor(Color.parseColor(a.isReady() ? t.textSub : "#d97706"));
            sub.setTextSize(sp(act, 11));
            col.addView(sub);

            row.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            if (isAct) {
                TextView pill = new TextView(act);
                pill.setText("Активен");
                pill.setTextColor(Color.parseColor(t.isLight ? "#047857" : "#34d399"));
                pill.setTextSize(sp(act, 10.5f));
                pill.setTypeface(null, Typeface.BOLD);
                pill.setBackground(boxHex(act, t.isLight ? "#d1fae5" : "#0d2b22", "#10b981", 8));
                pill.setPadding(dp(act, 8), dp(act, 4), dp(act, 8), dp(act, 4));
                row.addView(pill);
            }

            row.setOnClickListener(v -> {
                dlg.dismiss();
                if (listener != null) listener.onAccountSelected(a);
            });

            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rLp.bottomMargin = dp(act, 8);
            list.addView(row, rLp);
        }
        sv.addView(list);
        int screenH = act.getResources().getDisplayMetrics().heightPixels;
        int svH = accs.size() > 5 ? Math.round(screenH * 0.48f) : LinearLayout.LayoutParams.WRAP_CONTENT;
        LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, svH);
        svLp.bottomMargin = dp(act, 8);
        sheet.addView(sv, svLp);

        Button addBtn = new Button(act);
        addBtn.setText("+ Добавить домофон");
        addBtn.setTextColor(Color.parseColor(t.accentText));
        addBtn.setTextSize(sp(act, 13));
        addBtn.setTypeface(null, Typeface.BOLD);
        addBtn.setAllCaps(false);
        addBtn.setBackground(boxHex(act, t.accentBg, t.accent, 11));
        addBtn.setOnClickListener(v -> {
            dlg.dismiss();
            if (listener != null) listener.onAddNewRequested();
        });
        sheet.addView(addBtn, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(act, 42)));

        dlg.setContentView(sheet);
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int screenW = act.getResources().getDisplayMetrics().widthPixels;
            w.setLayout(Math.round(screenW * 0.90f), WindowManager.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.CENTER);
        }
        dlg.show();
    }

    /** Warning disclaimer modal shown before enabling experimental auto-unlock features. */
    public static void showExperimentalDisclaimerDialog(Activity act, Runnable onAccept, Runnable onCancel) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        Theme t = theme(act);
        Dialog dlg = new Dialog(act);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dlg.setCancelable(true);

        LinearLayout sheet = new LinearLayout(act);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(boxHex(act, t.surface, "#f59e0b", 18));
        sheet.setPadding(dp(act, 18), dp(act, 16), dp(act, 18), dp(act, 16));

        TextView title = new TextView(act);
        title.setText("⚠ Экспериментальная функция");
        title.setTextColor(Color.parseColor(t.isLight ? "#b45309" : "#fcd34d"));
        title.setTextSize(sp(act, 16));
        title.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tLp.bottomMargin = dp(act, 10);
        sheet.addView(title, tLp);

        TextView msg = new TextView(act);
        msg.setText(
            "Автооткрытие по внутренним датчикам и координатам находится в активном тестировании.\n\n"
            + "Из-за погрешностей сенсоров, барометра или GPS возможно самопроизвольное (ложное) открытие двери подъезда.\n\n"
            + "Сначала проверьте работу на радаре и не включайте функцию, если критично исключить случайные срабатывания."
        );
        msg.setTextColor(Color.parseColor(t.text));
        msg.setTextSize(sp(act, 12.5f));
        LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mLp.bottomMargin = dp(act, 16);
        sheet.addView(msg, mLp);

        LinearLayout btnRow = new LinearLayout(act);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        final boolean[] decided = {false};

        Button cancelBtn = new Button(act);
        cancelBtn.setText("Отмена");
        cancelBtn.setTextColor(Color.parseColor(t.text));
        cancelBtn.setTextSize(sp(act, 12.5f));
        cancelBtn.setTypeface(null, Typeface.BOLD);
        cancelBtn.setAllCaps(false);
        cancelBtn.setBackground(boxHex(act, t.inputBg, t.border, 10));
        cancelBtn.setOnClickListener(v -> {
            decided[0] = true;
            dlg.dismiss();
            if (onCancel != null) onCancel.run();
        });
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, dp(act, 42), 1f);
        cLp.rightMargin = dp(act, 8);
        btnRow.addView(cancelBtn, cLp);

        Button okBtn = new Button(act);
        okBtn.setText("Понимаю, включить");
        okBtn.setTextColor(Color.parseColor("#0b0f17"));
        okBtn.setTextSize(sp(act, 12.5f));
        okBtn.setTypeface(null, Typeface.BOLD);
        okBtn.setAllCaps(false);
        okBtn.setBackground(boxHex(act, "#f59e0b", "#fbbf24", 10));
        okBtn.setOnClickListener(v -> {
            decided[0] = true;
            dlg.dismiss();
            if (onAccept != null) onAccept.run();
        });
        btnRow.addView(okBtn, new LinearLayout.LayoutParams(0, dp(act, 42), 1.3f));

        sheet.addView(btnRow);
        dlg.setOnDismissListener(d -> {
            if (!decided[0] && onCancel != null) onCancel.run();
        });

        dlg.setContentView(sheet);
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int screenW = act.getResources().getDisplayMetrics().widthPixels;
            w.setLayout(Math.round(screenW * 0.90f), WindowManager.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.CENTER);
        }
        dlg.show();
    }
}
