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
        if (active) {
            b.setTextColor(Color.parseColor("#93c5fd"));
            b.setBackground(boxHex(ctx, "#112240", "#3b82f6", 10));
        } else {
            b.setTextColor(Color.parseColor("#94a3b8"));
            b.setBackground(boxHex(ctx, "#141926", "#232a3b", 10));
        }
    }

    public interface AccountPickListener {
        void onAccountSelected(Prefs.Account acc);
        void onAddNewRequested();
    }

    /** Modern Obsidian dark bottom/center modal for choosing or adding an intercom account. */
    public static void showAccountPickerDialog(Activity act, AccountPickListener listener) {
        List<Prefs.Account> accs = Prefs.getAccounts(act);
        String activeId = Prefs.getActiveAccount(act).id;

        Dialog dlg = new Dialog(act);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout sheet = new LinearLayout(act);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(boxHex(act, "#0f131d", "#263147", 18));
        sheet.setPadding(dp(act, 16), dp(act, 16), dp(act, 16), dp(act, 16));

        // Header
        LinearLayout hdr = new LinearLayout(act);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(act);
        title.setText("Выбор домофона");
        title.setTextColor(Color.parseColor("#f1f5f9"));
        title.setTextSize(sp(act, 17));
        title.setTypeface(null, Typeface.BOLD);
        hdr.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button xBtn = new Button(act);
        xBtn.setText("✕");
        xBtn.setTextColor(Color.parseColor("#94a3b8"));
        xBtn.setTextSize(sp(act, 13));
        xBtn.setAllCaps(false);
        xBtn.setMinWidth(0);
        xBtn.setMinimumWidth(0);
        xBtn.setPadding(dp(act, 10), 0, dp(act, 10), 0);
        xBtn.setBackground(boxHex(act, "#161b26", "#232a3b", 9));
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
            row.setBackground(boxHex(act, isAct ? "#10203a" : "#151a26", isAct ? "#3b82f6" : "#232a3b", 12));
            row.setPadding(dp(act, 12), dp(act, 11), dp(act, 12), dp(act, 11));

            TextView dot = new TextView(act);
            dot.setText(a.isReady() ? "●" : "○");
            dot.setTextColor(Color.parseColor(isAct ? "#34d399" : (a.isReady() ? "#60a5fa" : "#64748b")));
            dot.setTextSize(sp(act, 14));
            dot.setPadding(0, 0, dp(act, 10), 0);
            row.addView(dot);

            LinearLayout col = new LinearLayout(act);
            col.setOrientation(LinearLayout.VERTICAL);
            TextView name = new TextView(act);
            name.setText(a.label.isEmpty() ? "Домофон Дом.ру" : a.label);
            name.setTextColor(Color.parseColor("#f1f5f9"));
            name.setTextSize(sp(act, 14));
            name.setTypeface(null, Typeface.BOLD);
            name.setSingleLine(true);
            col.addView(name);

            long hrs = Math.max(1L, Math.round(a.quotaSeconds / 3600.0));
            TextView sub = new TextView(act);
            sub.setText(a.isReady() ? ("Подключён • Архив " + hrs + "ч") : "Не настроен (войдите по SMS)");
            sub.setTextColor(Color.parseColor(a.isReady() ? "#94a3b8" : "#f59e0b"));
            sub.setTextSize(sp(act, 11));
            col.addView(sub);

            row.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            if (isAct) {
                TextView pill = new TextView(act);
                pill.setText("Активен");
                pill.setTextColor(Color.parseColor("#34d399"));
                pill.setTextSize(sp(act, 10.5f));
                pill.setTypeface(null, Typeface.BOLD);
                pill.setBackground(boxHex(act, "#0d2b22", "#10b981", 8));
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
        LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        svLp.bottomMargin = dp(act, 8);
        sheet.addView(sv, svLp);

        Button addBtn = new Button(act);
        addBtn.setText("+ Добавить домофон");
        addBtn.setTextColor(Color.parseColor("#93c5fd"));
        addBtn.setTextSize(sp(act, 13));
        addBtn.setTypeface(null, Typeface.BOLD);
        addBtn.setAllCaps(false);
        addBtn.setBackground(boxHex(act, "#112240", "#3b82f6", 11));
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
}
