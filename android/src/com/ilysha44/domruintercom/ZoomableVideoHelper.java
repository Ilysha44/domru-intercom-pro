package com.ilysha44.domruintercom;

import android.content.Context;
import android.graphics.Matrix;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.TextureView;
import android.view.View;

/**
 * Smooth pinch-to-zoom (1.0x - 5.0x), one-finger pan when zoomed,
 * and double-tap reset back to 1.0x for TextureView camera surfaces.
 *
 * Uses TextureView.setTransform(Matrix) (leaving the View's own coordinate matrix
 * untransformed!) + getRawX()/getRawY() pan tracking to completely eliminate
 * inverse-matrix touch oscillation & pinch jitter!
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
    private final Matrix matrix = new Matrix();

    private float scale = 1.0f;
    private float transX = 0f;
    private float transY = 0f;
    private float lastRawX = 0f;
    private float lastRawY = 0f;
    private boolean dragging = false;

    public ZoomableVideoHelper(Context ctx, TextureView target, Listener listener) {
        this.target = target;
        this.listener = listener;

        this.scaleDetector = new ScaleGestureDetector(ctx, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                float factor = detector.getScaleFactor();
                if (Float.isNaN(factor) || Float.isInfinite(factor) || factor <= 0f) return false;
                float prevScale = scale;
                float newScale = Math.max(1.0f, Math.min(5.0f, prevScale * factor));
                if (newScale <= 1.02f) {
                    resetZoom();
                    return true;
                }
                float w = target.getWidth();
                float h = target.getHeight();
                if (w > 0 && h > 0) {
                    float fx = detector.getFocusX() - w / 2f;
                    float fy = detector.getFocusY() - h / 2f;
                    float ratio = newScale / prevScale;
                    transX = transX * ratio + fx * (1f - ratio);
                    transY = transY * ratio + fy * (1f - ratio);
                }
                scale = newScale;
                clampTranslation();
                applyTransform();
                if (listener != null) listener.onZoomChanged(scale);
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
        float w = target.getWidth();
        float h = target.getHeight();
        matrix.reset();
        if (w > 0 && h > 0 && scale > 1.001f) {
            matrix.postScale(scale, scale, w / 2f, h / 2f);
            matrix.postTranslate(transX, transY);
        }
        target.setTransform(matrix);
        target.invalidate();
    }

    @Override
    public boolean onTouch(View v, MotionEvent event) {
        scaleDetector.onTouchEvent(event);
        gestureDetector.onTouchEvent(event);

        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            lastRawX = event.getRawX();
            lastRawY = event.getRawY();
            dragging = (scale > 1.02f);
            if (dragging && v.getParent() != null) {
                v.getParent().requestDisallowInterceptTouchEvent(true);
            }
        } else if (action == MotionEvent.ACTION_MOVE) {
            if (!scaleDetector.isInProgress() && dragging && scale > 1.02f && event.getPointerCount() == 1) {
                float dx = event.getRawX() - lastRawX;
                float dy = event.getRawY() - lastRawY;
                transX += dx;
                transY += dy;
                clampTranslation();
                applyTransform();
            }
            lastRawX = event.getRawX();
            lastRawY = event.getRawY();
        } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
            dragging = false;
            if (v.getParent() != null) {
                v.getParent().requestDisallowInterceptTouchEvent(true);
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            dragging = false;
            if (v.getParent() != null) {
                v.getParent().requestDisallowInterceptTouchEvent(false);
            }
        }
        return true;
    }
}
