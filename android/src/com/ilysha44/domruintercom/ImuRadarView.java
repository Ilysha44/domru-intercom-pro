package com.ilysha44.domruintercom;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

/**
 * Live 2D radar showing the phone's relative IMU position (X, Y) and heading
 * around the saved Door Anchor (0, 0).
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

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint zoneFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint zoneStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint awayStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint doorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint phonePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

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
    }

    public void updateState(
        float x, float y, float headingDeg, float triggerR, float awayR,
        boolean inZone, boolean armed, boolean anchored
    ) {
        this.posX = x;
        this.posY = y;
        this.headingDeg = headingDeg;
        this.triggerRadius = Math.max(1f, triggerR);
        this.awayRadius = Math.max(this.triggerRadius + 1f, awayR);
        this.inZone = inZone;
        this.armed = armed;
        this.anchored = anchored;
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

        // Background circle & crosshairs
        canvas.drawCircle(cx, cy, rMax, bgPaint);
        canvas.drawCircle(cx, cy, rMax, gridPaint);
        canvas.drawCircle(cx, cy, rMax * 0.5f, gridPaint);
        canvas.drawLine(cx - rMax, cy, cx + rMax, cy, gridPaint);
        canvas.drawLine(cx, cy - rMax, cx, cy + rMax, gridPaint);

        // Dynamic scale in meters so both awayRadius and current phone position fit nicely
        float dist = (float) Math.hypot(posX, posY);
        float maxMeters = Math.max(Math.max(awayRadius * 1.35f, dist * 1.25f), 10f);
        float pxPerMeter = rMax / maxMeters;

        // Away activation circle (dashed amber)
        float awayPx = Math.min(rMax, awayRadius * pxPerMeter);
        canvas.drawCircle(cx, cy, awayPx, awayStroke);

        // Trigger zone circle (green)
        float trigPx = Math.min(rMax, triggerRadius * pxPerMeter);
        canvas.drawCircle(cx, cy, trigPx, zoneFill);
        canvas.drawCircle(cx, cy, trigPx, zoneStroke);

        // Door Anchor dot at center (0, 0)
        canvas.drawCircle(cx, cy, 5f * getResources().getDisplayMetrics().density, doorPaint);

        // Compass N label & scale label
        canvas.drawText("N (Север)", cx, cy - rMax + 14f * getResources().getDisplayMetrics().density, textPaint);
        canvas.drawText(String.format(java.util.Locale.US, "Шкала: %.0f м", maxMeters),
            cx, cy + rMax - 6f * getResources().getDisplayMetrics().density, textPaint);

        if (!anchored) return;

        // Phone marker (X = East -> +right, Y = North -> -up)
        float px = cx + posX * pxPerMeter;
        float py = cy - posY * pxPerMeter;
        // Clamp visually inside radar rim
        float dx = px - cx, dy = py - cy;
        float len = (float) Math.hypot(dx, dy);
        if (len > rMax - 6f) {
            px = cx + dx * ((rMax - 6f) / len);
            py = cy + dy * ((rMax - 6f) / len);
        }

        // Draw directional arrow for phone heading
        phonePaint.setColor(Color.parseColor(armed ? "#f59e0b" : (inZone ? "#34d399" : "#3b82f6")));
        float sz = 8f * getResources().getDisplayMetrics().density;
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
