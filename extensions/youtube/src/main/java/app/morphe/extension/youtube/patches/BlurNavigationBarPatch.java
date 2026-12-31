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
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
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
 * matching PerfHub's HazeProgressive style (24dp Gaussian blur fading from 0 to 1
 * top-to-bottom, subtle tint, and vertical gradient overlay — without color saturation
 * or brightness shifts). Falls back to a smooth gradient on Android 11 and older.
 */
@SuppressWarnings("unused")
public final class BlurNavigationBarPatch {

    private static final float BLUR_RADIUS_DP = 24f;
    // Exact PerfHub theme colors (Theme.kt).
    private static final int DARK_BG_COLOR = Color.parseColor("#0D1117");
    private static final int LIGHT_BG_COLOR = Color.WHITE;
    private static final float DARK_TINT_ALPHA = 0.12f;
    private static final float LIGHT_TINT_ALPHA = 0.18f;
    private static final float DARK_GRADIENT_ALPHA = 0.55f;
    private static final float LIGHT_GRADIENT_ALPHA = 0.60f;
    private static final float FALLBACK_GRADIENT_ALPHA = 0.85f;
    private static final float MAX_DIVIDER_HEIGHT_DP = 2f;

    private static final boolean ENABLED = isPatchIncluded()
            && Settings.BLUR_NAVIGATION_BAR.get()
            && !Settings.HIDE_NAVIGATION_BAR.get()
            && !Settings.NAVIGATION_BAR_GLASS.get();

    private static WeakReference<View> attachedBarRef = new WeakReference<>(null);
    @Nullable
    private static ViewTreeObserver.OnPreDrawListener preDrawListener;
    @Nullable
    private static PerfHubBlurDrawable currentDrawable;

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
                // Re-apply if YouTube replaced the background (e.g. tab/theme/config change).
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
                // Hide YouTube's thin top separator line above the bottom bar.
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
     * Neutral GPU Gaussian blur node (no saturation/brightness shift) matching PerfHub's HazeEffect.
     */
    @RequiresApi(Build.VERSION_CODES.S)
    private static final class NeutralBlurBackdrop {
        private static final boolean RENEW_BLUR = Build.VERSION.SDK_INT == Build.VERSION_CODES.S;
        private static int recordingDepth;

        private final RenderNode node;
        private final float blurPx;
        private final int[] targetLocation = new int[2];
        private final int[] sourceLocation = new int[2];

        NeutralBlurBackdrop(float blurPx) {
            this.blurPx = blurPx;
            this.node = new RenderNode("perfhub_neutral_blur");
            applyRenderEffect();
        }

        private void applyRenderEffect() {
            node.setRenderEffect(RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP));
        }

        void draw(Canvas canvas, View target, List<View> sources, int baseColor) {
            int width = target.getWidth();
            int height = target.getHeight();
            if (width <= 0 || height <= 0) {
                return;
            }
            if (recordingDepth > 0) {
                if (node.hasDisplayList() && node.getWidth() == width && node.getHeight() == height) {
                    canvas.drawRenderNode(node);
                } else {
                    canvas.drawColor(baseColor);
                }
                return;
            }

            target.getLocationInWindow(targetLocation);
            node.setPosition(0, 0, width, height);
            RecordingCanvas recording = node.beginRecording(width, height);
            recording.drawColor(baseColor);
            recordingDepth++;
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
                recordingDepth--;
                node.endRecording();
                if (RENEW_BLUR) {
                    applyRenderEffect();
                }
            }
            canvas.drawRenderNode(node);
        }
    }

    private static final class PerfHubBlurDrawable extends Drawable {

        private final WeakReference<View> targetRef;
        private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint gradientPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final List<View> sources = new ArrayList<>();
        @Nullable
        private final Object backdropObj;
        private int lastHeight = -1;
        private boolean lastDarkMode;

        PerfHubBlurDrawable(View target) {
            this.targetRef = new WeakReference<>(target);
            maskPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                float density = target.getResources().getDisplayMetrics().density;
                backdropObj = new NeutralBlurBackdrop(BLUR_RADIUS_DP * density);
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

            // HazeProgressive.verticalGradient(startIntensity = 0f, endIntensity = 1f)
            maskPaint.setShader(new LinearGradient(
                    0f, 0f, 0f, height,
                    Color.TRANSPARENT, Color.WHITE,
                    Shader.TileMode.CLAMP));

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
                drawProgressiveBlurApi31(canvas, target, width, height, bg);
            }

            canvas.drawRect(0f, 0f, width, height, tintPaint);
            canvas.drawRect(0f, 0f, width, height, gradientPaint);
        }

        @RequiresApi(Build.VERSION_CODES.S)
        private void drawProgressiveBlurApi31(Canvas canvas, View target, int width, int height, int bg) {
            sources.clear();
            GlassBackdrop.collectViewsBehind(target, null, sources);
            if (sources.isEmpty()) {
                return;
            }
            NeutralBlurBackdrop backdrop = (NeutralBlurBackdrop) backdropObj;
            int saveCount = canvas.saveLayer(0f, 0f, width, height, null);
            try {
                backdrop.draw(canvas, target, sources, bg);
                canvas.drawRect(0f, 0f, width, height, maskPaint);
            } finally {
                canvas.restoreToCount(saveCount);
            }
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
