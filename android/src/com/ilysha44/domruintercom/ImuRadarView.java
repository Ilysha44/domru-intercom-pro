package com.ilysha44.domruintercom;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

import java.util.Locale;

/**
 * Dual-mode live radar:
 *  - RF Fusion mode: radial proximity gauge (0..100% BLE + Wi-Fi fingerprint match, threshold tick, armed glow).
 *  - IMU PDR mode: 2D relative position (X, Y) and walking heading around the saved Door Anchor (0, 0).
 */
public final class ImuRadarView extends View {
    private float posX = 0f;
    private float posY = 0f;
    private float headingDeg = 0f;
    private float triggerRadius = 3f;
    private float awayRadius = 6f;
    private boolean inZone = true;
    private boolean armed = false;
    private boolean anchored = false;

    // RF Fusion display state
    private boolean rfMode = false;
    private boolean calibrating = false;
    private int rfMatchPct = 0;
    private int rfThresholdPct = 72;
    private int bleMatched = 0;
    private int bleTotal = 0;
    private int wifiMatched = 0;
    private int wifiTotal = 0;

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint zoneFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint zoneStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint awayStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint doorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint phonePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bigPctPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subLblPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcRect = new RectF();

    public ImuRadarView(Context ctx) {
        super(ctx);
        float d = ctx.getResources().getDisplayMetrics().density;

        bgPaint.setColor(Color.parseColor("#080c14"));
        bgPaint.setStyle(Paint.Style.FILL);

        gridPaint.setColor(Color.parseColor("#1e293b"));
        gridPaint.setStyle(Paint.Style.STROKE);
        gridPaint.setStrokeWidth(1f * d);

        zoneFill.setColor(Color.parseColor("#1f10b981"));
        zoneFill.setStyle(Paint.Style.FILL);

        zoneStroke.setColor(Color.parseColor("#10b981"));
        zoneStroke.setStyle(Paint.Style.STROKE);
        zoneStroke.setStrokeWidth(1.5f * d);

        awayStroke.setColor(Color.parseColor("#f59e0b"));
        awayStroke.setStyle(Paint.Style.STROKE);
        awayStroke.setStrokeWidth(1.2f * d);
        awayStroke.setPathEffect(new DashPathEffect(new float[]{6f * d, 5f * d}, 0f));

        doorPaint.setColor(Color.parseColor("#34d399"));
        doorPaint.setStyle(Paint.Style.FILL);

        phonePaint.setColor(Color.parseColor("#3b82f6"));
        phonePaint.setStyle(Paint.Style.FILL);

        textPaint.setColor(Color.parseColor("#64748b"));
        textPaint.setTextSize(10f * d);
        textPaint.setTextAlign(Paint.Align.CENTER);

        arcTrackPaint.setColor(Color.parseColor("#1b2538"));
        arcTrackPaint.setStyle(Paint.Style.STROKE);
        arcTrackPaint.setStrokeWidth(11f * d);
        arcTrackPaint.setStrokeCap(Paint.Cap.ROUND);

        arcFillPaint.setColor(Color.parseColor("#3b82f6"));
        arcFillPaint.setStyle(Paint.Style.STROKE);
        arcFillPaint.setStrokeWidth(11f * d);
        arcFillPaint.setStrokeCap(Paint.Cap.ROUND);

        bigPctPaint.setColor(Color.parseColor("#f1f5f9"));
        bigPctPaint.setTextSize(32f * d);
        bigPctPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        bigPctPaint.setTextAlign(Paint.Align.CENTER);

        subLblPaint.setColor(Color.parseColor("#94a3b8"));
        subLblPaint.setTextSize(11f * d);
        subLblPaint.setTextAlign(Paint.Align.CENTER);
    }

    public void updateState(
        float x, float y, float headingDeg, float triggerR, float awayR,
        boolean inZone, boolean armed, boolean anchored
    ) {
        updateStateFull(x, y, headingDeg, triggerR, awayR, inZone, armed, anchored,
            false, false, 0, 72, 0, 0, 0, 0);
    }

    public void updateStateFull(
        float x, float y, float headingDeg, float triggerR, float awayR,
        boolean inZone, boolean armed, boolean anchored,
        boolean rfMode, boolean calibrating, int rfMatchPct, int rfThresholdPct,
        int bleMatched, int bleTotal, int wifiMatched, int wifiTotal
    ) {
        this.posX = x;
        this.posY = y;
        this.headingDeg = headingDeg;
        this.triggerRadius = Math.max(1f, triggerR);
        this.awayRadius = Math.max(this.triggerRadius + 1f, awayR);
        this.inZone = inZone;
        this.armed = armed;
        this.anchored = anchored;
        this.rfMode = rfMode;
        this.calibrating = calibrating;
        this.rfMatchPct = Math.max(0, Math.min(100, rfMatchPct));
        this.rfThresholdPct = Math.max(40, Math.min(98, rfThresholdPct));
        this.bleMatched = bleMatched;
        this.bleTotal = bleTotal;
        this.wifiMatched = wifiMatched;
        this.wifiTotal = wifiTotal;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        float cx = w / 2f;
        float cy = h / 2f;
        float rMax = Math.min(cx, cy) - 14f;
        if (rMax <= 10f) return;

        if (rfMode || calibrating) {
            drawRfGauge(canvas, cx, cy, rMax);
            return;
        }
        drawImuRadar(canvas, cx, cy, rMax);
    }

    private void drawRfGauge(Canvas canvas, float cx, float cy, float rMax) {
        float d = getResources().getDisplayMetrics().density;
        canvas.drawCircle(cx, cy, rMax, bgPaint);
        canvas.drawCircle(cx, cy, rMax * 0.65f, gridPaint);
        canvas.drawCircle(cx, cy, rMax * 0.35f, gridPaint);

        float arcR = rMax - 9f * d;
        arcRect.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR);

        // Background 270-degree track (135° to 405°)
        canvas.drawArc(arcRect, 135f, 270f, false, arcTrackPaint);

        // Threshold tick mark on outer arc
        float threshAngleDeg = 135f + (rfThresholdPct / 100f) * 270f;
        double rad = Math.toRadians(threshAngleDeg);
        float tx1 = cx + (float) Math.cos(rad) * (arcR - 8f * d);
        float ty1 = cy + (float) Math.sin(rad) * (arcR - 8f * d);
        float tx2 = cx + (float) Math.cos(rad) * (arcR + 8f * d);
        float ty2 = cy + (float) Math.sin(rad) * (arcR + 8f * d);
        Paint tickP = new Paint(Paint.ANTI_ALIAS_FLAG);
        tickP.setColor(Color.parseColor("#f59e0b"));
        tickP.setStrokeWidth(2.5f * d);
        canvas.drawLine(tx1, ty1, tx2, ty2, tickP);

        // Filled similarity arc
        int activeCol;
        if (calibrating) {
            activeCol = Color.parseColor("#f59e0b");
        } else if (rfMatchPct >= rfThresholdPct) {
            activeCol = Color.parseColor("#10b981");
        } else if (armed) {
            activeCol = Color.parseColor("#3b82f6");
        } else {
            activeCol = Color.parseColor("#64748b");
        }
        arcFillPaint.setColor(activeCol);
        float sweep = calibrating ? 180f : (rfMatchPct / 100f) * 270f;
        if (sweep > 1f) {
            canvas.drawArc(arcRect, 135f, sweep, false, arcFillPaint);
        }

        // Center big percentage / calibrating text
        if (calibrating) {
            bigPctPaint.setColor(Color.parseColor("#fcd34d"));
            bigPctPaint.setTextSize(19f * d);
            canvas.drawText("СКАН 4с...", cx, cy + 4f * d, bigPctPaint);
            subLblPaint.setTextSize(10.5f * d);
            canvas.drawText("Не уходите с места", cx, cy + 24f * d, subLblPaint);
        } else if (!anchored) {
            bigPctPaint.setColor(Color.parseColor("#64748b"));
            bigPctPaint.setTextSize(18f * d);
            canvas.drawText("НЕ ЗАДАН", cx, cy + 4f * d, bigPctPaint);
            subLblPaint.setTextSize(10f * d);
            canvas.drawText("Нажмите кнопку ниже", cx, cy + 23f * d, subLblPaint);
        } else {
            bigPctPaint.setColor(activeCol);
            bigPctPaint.setTextSize(32f * d);
            canvas.drawText(rfMatchPct + "%", cx, cy + 8f * d, bigPctPaint);

            subLblPaint.setColor(Color.parseColor("#cbd5e1"));
            subLblPaint.setTextSize(10.5f * d);
            String radText = (bleTotal > 0)
                ? String.format(Locale.US, "Wi-Fi %d/%d • BLE %d/%d", wifiMatched, wifiTotal, bleMatched, bleTotal)
                : String.format(Locale.US, "Wi-Fi %d/%d", wifiMatched, wifiTotal);
            canvas.drawText(radText, cx, cy + 28f * d, subLblPaint);
            textPaint.setColor(Color.parseColor(armed ? "#f59e0b" : "#34d399"));
            canvas.drawText(
                armed ? ("ВЗВЕДЁН • Порог " + rfThresholdPct + "%") : "У ДВЕРИ • Отойдите",
                cx, cy + rMax - 8f * d, textPaint
            );
        }
    }

    private void drawImuRadar(Canvas canvas, float cx, float cy, float rMax) {
        float d = getResources().getDisplayMetrics().density;
        canvas.drawCircle(cx, cy, rMax, bgPaint);
        canvas.drawCircle(cx, cy, rMax, gridPaint);
        canvas.drawCircle(cx, cy, rMax * 0.5f, gridPaint);
        canvas.drawLine(cx - rMax, cy, cx + rMax, cy, gridPaint);
        canvas.drawLine(cx, cy - rMax, cx, cy + rMax, gridPaint);

        float dist = (float) Math.hypot(posX, posY);
        float maxMeters = Math.max(Math.max(awayRadius * 1.35f, dist * 1.25f), 10f);
        float pxPerMeter = rMax / maxMeters;

        float awayPx = Math.min(rMax, awayRadius * pxPerMeter);
        canvas.drawCircle(cx, cy, awayPx, awayStroke);

        float trigPx = Math.min(rMax, triggerRadius * pxPerMeter);
        canvas.drawCircle(cx, cy, trigPx, zoneFill);
        canvas.drawCircle(cx, cy, trigPx, zoneStroke);

        canvas.drawCircle(cx, cy, 5f * d, doorPaint);

        textPaint.setColor(Color.parseColor("#64748b"));
        canvas.drawText("N (Север)", cx, cy - rMax + 14f * d, textPaint);
        canvas.drawText(String.format(Locale.US, "Шкала: %.0f м", maxMeters),
            cx, cy + rMax - 6f * d, textPaint);

        if (!anchored) return;

        float px = cx + posX * pxPerMeter;
        float py = cy - posY * pxPerMeter;
        float dx = px - cx, dy = py - cy;
        float len = (float) Math.hypot(dx, dy);
        if (len > rMax - 6f) {
            px = cx + dx * ((rMax - 6f) / len);
            py = cy + dy * ((rMax - 6f) / len);
        }

        phonePaint.setColor(Color.parseColor(armed ? "#f59e0b" : (inZone ? "#34d399" : "#3b82f6")));
        float sz = 8f * d;
        canvas.save();
        canvas.translate(px, py);
        canvas.rotate(headingDeg);
        Path arrow = new Path();
        arrow.moveTo(0f, -sz * 1.3f);
        arrow.lineTo(sz * 0.85f, sz);
        arrow.lineTo(0f, sz * 0.45f);
        arrow.lineTo(-sz * 0.85f, sz);
        arrow.close();
        canvas.drawPath(arrow, phonePaint);
        canvas.restore();
    }
}
