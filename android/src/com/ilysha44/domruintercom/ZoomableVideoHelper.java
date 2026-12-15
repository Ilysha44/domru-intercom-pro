package com.ilysha44.domruintercom;

import android.content.Context;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.TextureView;
import android.view.View;

/**
 * Smooth pinch-to-zoom (1.0x - 5.0x), one-finger pan when zoomed,
 * and double-tap reset back to 1.0x for TextureView camera surfaces.
 */
public final class ZoomableVideoHelper implements View.OnTouchListener {
    public interface Listener {
        void onZoomChanged(float scale);
        void onSingleTap();
    }

    private final TextureView target;
    private final Listener listener;
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;

    private float scale = 1.0f;
    private float transX = 0f;
    private float transY = 0f;
    private float lastTouchX = 0f;
    private float lastTouchY = 0f;
    private boolean dragging = false;

    public ZoomableVideoHelper(Context ctx, TextureView target, Listener listener) {
        this.target = target;
        this.listener = listener;

        this.scaleDetector = new ScaleGestureDetector(ctx, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                float factor = detector.getScaleFactor();
                setZoom(scale * factor);
                return true;
            }
        });

        this.gestureDetector = new GestureDetector(ctx, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTap(MotionEvent e) {
                resetZoom();
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (listener != null) listener.onSingleTap();
                return true;
            }
        });
    }

    public float getScale() {
        return scale;
    }

    public void resetZoom() {
        scale = 1.0f;
        transX = 0f;
        transY = 0f;
        applyTransform();
        if (listener != null) listener.onZoomChanged(scale);
    }

    public void setZoom(float newScale) {
        scale = Math.max(1.0f, Math.min(5.0f, newScale));
        if (scale <= 1.02f) {
            scale = 1.0f;
            transX = 0f;
            transY = 0f;
        }
        clampTranslation();
        applyTransform();
        if (listener != null) listener.onZoomChanged(scale);
    }

    private void clampTranslation() {
        float w = target.getWidth();
        float h = target.getHeight();
        if (w <= 0 || h <= 0) return;
        float maxX = Math.max(0f, (w * scale - w) / 2f);
        float maxY = Math.max(0f, (h * scale - h) / 2f);
        transX = Math.max(-maxX, Math.min(maxX, transX));
        transY = Math.max(-maxY, Math.min(maxY, transY));
    }

    private void applyTransform() {
        target.setScaleX(scale);
        target.setScaleY(scale);
        target.setTranslationX(transX);
        target.setTranslationY(transY);
    }

    @Override
    public boolean onTouch(View v, MotionEvent event) {
        scaleDetector.onTouchEvent(event);
        gestureDetector.onTouchEvent(event);

        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            lastTouchX = event.getX();
            lastTouchY = event.getY();
            dragging = (scale > 1.02f);
        } else if (action == MotionEvent.ACTION_MOVE) {
            if (!scaleDetector.isInProgress() && dragging && scale > 1.02f && event.getPointerCount() == 1) {
                float dx = event.getX() - lastTouchX;
                float dy = event.getY() - lastTouchY;
                transX += dx;
                transY += dy;
                clampTranslation();
                applyTransform();
            }
            lastTouchX = event.getX();
            lastTouchY = event.getY();
        } else if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            dragging = false;
        }
        return true;
    }
}
