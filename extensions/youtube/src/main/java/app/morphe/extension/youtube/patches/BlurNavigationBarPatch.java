/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RecordingCanvas;
import android.graphics.Rect;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.ui.glass.GlassBackdrop;
import app.morphe.extension.youtube.settings.Settings;

/**
 * Draws a full-width bottom navigation bar with a neutral progressive vertical GPU blur
 * matching PerfHub's HazeProgressive style (blur radius ramping 0 -> 24dp top-to-bottom,
 * subtle tint, and vertical gradient overlay — without color saturation or brightness shifts).
 * Uses clipped RenderNode blur strips instead of saveLayer+DST_IN so Android 12-17 HWUI
 * always renders the blur cleanly.
 */
@SuppressWarnings("unused")
public final class BlurNavigationBarPatch {

    // Exact PerfHub theme colors (Theme.kt).
    private static final int DARK_BG_COLOR = Color.parseColor("#0D1117");
    private static final int LIGHT_BG_COLOR = Color.WHITE;
    private static final float DARK_TINT_ALPHA = 0.12f;
    private static final float LIGHT_TINT_ALPHA = 0.18f;
    private static final float DARK_GRADIENT_ALPHA = 0.55f;
    private static final float LIGHT_GRADIENT_ALPHA = 0.60f;
    private static final float FALLBACK_GRADIENT_ALPHA = 0.85f;
    private static final float MAX_DIVIDER_HEIGHT_DP = 2f;

    // Progressive blur bands from top to bottom (matching HazeProgressive.verticalGradient 0 -> 1).
    private static final float[] BAND_BLUR_DP = {6f, 12f, 18f, 24f};
    private static final float[] BAND_ALPHA = {0.45f, 0.72f, 0.90f, 1.0f};

    private static final boolean ENABLED = isPatchIncluded()
            && Settings.BLUR_NAVIGATION_BAR.get()
            && !Settings.HIDE_NAVIGATION_BAR.get()
            && !Settings.NAVIGATION_BAR_GLASS.get();

    private static WeakReference<View> attachedBarRef = new WeakReference<>(null);
    @Nullable
    private static ViewTreeObserver.OnPreDrawListener preDrawListener;
    @Nullable
    private static PerfHubBlurDrawable currentDrawable;
    private static boolean loggedOnce;

    private BlurNavigationBarPatch() {
    }

    /** Modified to return true during patching when the patch is included. */
    public static boolean isPatchIncluded() {
        return false;
    }

    /** Returns true when this patch should draw the progressive blur navigation bar. */
    public static boolean isEnabled() {
        return ENABLED;
    }

    /**
     * Injection point called from the bottom bar container hook.
     */
    public static void onBottomBarContainerCreated(View container) {
        if (!ENABLED || container == null) {
            return;
        }
        try {
            if (attachedBarRef.get() == container) {
                return;
            }
            attachedBarRef = new WeakReference<>(container);

            final PerfHubBlurDrawable drawable = new PerfHubBlurDrawable(container);
            currentDrawable = drawable;
            container.setBackground(drawable);
            clearChildBackgroundsAndDividers(container);

            preDrawListener = () -> {
                View target = attachedBarRef.get();
                if (target == null || !target.isShown()) {
                    return true;
                }
                if (target.getBackground() != currentDrawable && currentDrawable != null) {
                    target.setBackground(currentDrawable);
                }
                clearChildBackgroundsAndDividers(target);
                target.invalidate();
                return true;
            };
            container.getViewTreeObserver().addOnPreDrawListener(preDrawListener);
            container.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                }

                @Override
                public void onViewDetachedFromWindow(View v) {
                    if (preDrawListener != null && v.getViewTreeObserver().isAlive()) {
                        v.getViewTreeObserver().removeOnPreDrawListener(preDrawListener);
                    }
                }
            });
            Logger.printDebug(() -> "Attached PerfHub blur to " + container.getClass().getName());
        } catch (Exception ex) {
            Logger.printException(() -> "BlurNavigationBarPatch failure", ex);
        }
    }

    private static void clearChildBackgroundsAndDividers(View root) {
        if (!(root instanceof ViewGroup group)) {
            return;
        }
        float maxDividerPx = MAX_DIVIDER_HEIGHT_DP * root.getResources().getDisplayMetrics().density;
        for (int i = 0, count = group.getChildCount(); i < count; i++) {
            View child = group.getChildAt(i);
            String className = child.getClass().getName();
            if (className.endsWith("PivotBar")) {
                if (child.getBackground() != null) {
                    child.setBackground(null);
                }
            } else if (child.getHeight() > 0 && child.getHeight() <= maxDividerPx
                    && !(child instanceof ViewGroup)) {
                if (child.getVisibility() == View.VISIBLE) {
                    child.setVisibility(View.INVISIBLE);
                }
            } else if (child.getBackground() instanceof ColorDrawable) {
                child.setBackgroundColor(Color.TRANSPARENT);
            }
            if (child instanceof ViewGroup childGroup && className.endsWith("PivotBar")) {
                clearChildBackgroundsAndDividers(childGroup);
            }
        }
    }

    private static int withAlpha(int color, float alpha) {
        int a = Math.max(0, Math.min(255, Math.round(alpha * 255f)));
        return (color & 0x00FFFFFF) | (a << 24);
    }

    /**
     * Multi-band neutral GPU Gaussian blur renderer. Avoids saveLayer+DST_IN so HWUI
     * on Android 12+ always displays the blurred backdrop reliably.
     */
    @RequiresApi(Build.VERSION_CODES.S)
    private static final class ProgressiveBlurBackdrop {
        private static final boolean RENEW_BLUR = Build.VERSION.SDK_INT == Build.VERSION_CODES.S;
        private static int recordingDepth;

        private final RenderNode[] nodes = new RenderNode[BAND_BLUR_DP.length];
        private final float[] blurPx = new float[BAND_BLUR_DP.length];
        private final int[] targetLocation = new int[2];
        private final int[] sourceLocation = new int[2];

        ProgressiveBlurBackdrop(float density) {
            for (int i = 0; i < BAND_BLUR_DP.length; i++) {
                blurPx[i] = BAND_BLUR_DP[i] * density;
                nodes[i] = new RenderNode("perfhub_blur_" + i);
                nodes[i].setAlpha(BAND_ALPHA[i]);
                nodes[i].setRenderEffect(RenderEffect.createBlurEffect(
                        blurPx[i], blurPx[i], Shader.TileMode.CLAMP));
            }
        }

        void draw(Canvas canvas, View target, List<View> sources, int baseColor) {
            int width = target.getWidth();
            int height = target.getHeight();
            if (width <= 0 || height <= 0) {
                return;
            }
            if (recordingDepth > 0) {
                canvas.drawColor(baseColor);
                return;
            }

            target.getLocationInWindow(targetLocation);
            int bandCount = nodes.length;
            recordingDepth++;
            try {
                for (int i = 0; i < bandCount; i++) {
                    int top = (height * i) / bandCount;
                    int bottom = (height * (i + 1)) / bandCount;
                    int bandHeight = bottom - top;
                    if (bandHeight <= 0) continue;

                    RenderNode node = nodes[i];
                    node.setPosition(0, top, width, bottom);
                    RecordingCanvas recording = node.beginRecording(width, bandHeight);
                    recording.drawColor(baseColor);
                    // Translate so sources align with this band's local top edge.
                    recording.translate(0f, -top);
                    try {
                        for (View source : sources) {
                            source.getLocationInWindow(sourceLocation);
                            int saveCount = recording.save();
                            recording.translate(
                                    sourceLocation[0] - targetLocation[0],
                                    sourceLocation[1] - targetLocation[1]);
                            GlassBackdrop.drawWithoutSurfaceViews(recording, source);
                            recording.restoreToCount(saveCount);
                        }
                    } finally {
                        node.endRecording();
                    }
                    if (RENEW_BLUR) {
                        node.setRenderEffect(RenderEffect.createBlurEffect(
                                blurPx[i], blurPx[i], Shader.TileMode.CLAMP));
                    }
                    canvas.drawRenderNode(node);
                }
            } finally {
                recordingDepth--;
            }
        }
    }

    private static final class PerfHubBlurDrawable extends Drawable {

        private final WeakReference<View> targetRef;
        private final Paint tintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint gradientPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final List<View> sources = new ArrayList<>();
        @Nullable
        private final Object backdropObj;
        private int lastHeight = -1;
        private boolean lastDarkMode;

        PerfHubBlurDrawable(View target) {
            this.targetRef = new WeakReference<>(target);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                float density = target.getResources().getDisplayMetrics().density;
                backdropObj = new ProgressiveBlurBackdrop(density);
            } else {
                backdropObj = null;
            }
        }

        private void updateShaders(int height, boolean isDark) {
            if (height <= 0 || (height == lastHeight && isDark == lastDarkMode)) {
                return;
            }
            lastHeight = height;
            lastDarkMode = isDark;

            int bg = isDark ? DARK_BG_COLOR : LIGHT_BG_COLOR;
            float tintAlpha = isDark ? DARK_TINT_ALPHA : LIGHT_TINT_ALPHA;
            float gradAlpha = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    ? (isDark ? DARK_GRADIENT_ALPHA : LIGHT_GRADIENT_ALPHA)
                    : FALLBACK_GRADIENT_ALPHA;

            tintPaint.setShader(new LinearGradient(
                    0f, 0f, 0f, height,
                    Color.TRANSPARENT, withAlpha(bg, tintAlpha),
                    Shader.TileMode.CLAMP));

            gradientPaint.setShader(new LinearGradient(
                    0f, 0f, 0f, height,
                    Color.TRANSPARENT, withAlpha(bg, gradAlpha),
                    Shader.TileMode.CLAMP));
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            View target = targetRef.get();
            Rect bounds = getBounds();
            int width = bounds.width();
            int height = bounds.height();
            if (target == null || width <= 0 || height <= 0) {
                return;
            }

            boolean isDark = Utils.isDarkModeEnabled();
            int bg = isDark ? DARK_BG_COLOR : LIGHT_BG_COLOR;
            updateShaders(height, isDark);

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && backdropObj != null && canvas.isHardwareAccelerated()) {
                sources.clear();
                GlassBackdrop.collectViewsBehind(target, null, sources);
                if (!loggedOnce) {
                    loggedOnce = true;
                    final int srcCount = sources.size();
                    final int tw = width;
                    final int th = height;
                    Logger.printDebug(() -> "PerfHubBlur draw " + tw + "x" + th
                            + " sources=" + srcCount + " hw=" + canvas.isHardwareAccelerated());
                }
                if (!sources.isEmpty()) {
                    ((ProgressiveBlurBackdrop) backdropObj).draw(canvas, target, sources, bg);
                }
            }

            canvas.drawRect(0f, 0f, width, height, tintPaint);
            canvas.drawRect(0f, 0f, width, height, gradientPaint);
        }

        @Override
        public void setAlpha(int alpha) {
            tintPaint.setAlpha(alpha);
            gradientPaint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(@Nullable ColorFilter colorFilter) {
            tintPaint.setColorFilter(colorFilter);
            gradientPaint.setColorFilter(colorFilter);
        }

        @Override
        @SuppressWarnings("deprecation")
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
