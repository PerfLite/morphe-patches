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
import android.graphics.Rect;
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
 * Draws a full-width bottom navigation bar with a progressive vertical GPU blur
 * matching the PerfHub HazeProgressive style (blur radius 24dp fading from 0 to 1
 * top-to-bottom, subtle tint, and a vertical transparency gradient overlay).
 * Falls back to a smooth translucent vertical gradient on Android 11 and older.
 */
@SuppressWarnings("unused")
public final class BlurNavigationBarPatch {

    private static final float BLUR_RADIUS_DP = 24f;
    private static final int DARK_BG_COLOR = Color.parseColor("#0F0F0F");
    private static final int LIGHT_BG_COLOR = Color.WHITE;
    private static final float DARK_TINT_ALPHA = 0.12f;
    private static final float LIGHT_TINT_ALPHA = 0.18f;
    private static final float DARK_GRADIENT_ALPHA = 0.55f;
    private static final float LIGHT_GRADIENT_ALPHA = 0.60f;
    private static final float FALLBACK_GRADIENT_ALPHA = 0.85f;

    private static final boolean ENABLED = isPatchIncluded()
            && Settings.BLUR_NAVIGATION_BAR.get()
            && !Settings.HIDE_NAVIGATION_BAR.get()
            && !Settings.NAVIGATION_BAR_GLASS.get();

    private static WeakReference<View> attachedBarRef = new WeakReference<>(null);
    @Nullable
    private static ViewTreeObserver.OnPreDrawListener preDrawListener;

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

            // Clear opaque backgrounds on direct children (e.g. PivotBar) so the blur shows through.
            if (container instanceof ViewGroup group) {
                for (int i = 0, count = group.getChildCount(); i < count; i++) {
                    View child = group.getChildAt(i);
                    if (child.getBackground() instanceof ColorDrawable) {
                        child.setBackgroundColor(Color.TRANSPARENT);
                    }
                }
                group.setOnHierarchyChangeListener(new ViewGroup.OnHierarchyChangeListener() {
                    @Override
                    public void onChildViewAdded(View parent, View child) {
                        if (child.getBackground() instanceof ColorDrawable) {
                            child.setBackgroundColor(Color.TRANSPARENT);
                        }
                    }

                    @Override
                    public void onChildViewRemoved(View parent, View child) {
                    }
                });
            }

            ProgressiveBlurDrawable drawable = new ProgressiveBlurDrawable(container);
            container.setBackground(drawable);

            preDrawListener = () -> {
                View target = attachedBarRef.get();
                if (target != null && target.isShown() && target.getBackground() instanceof ProgressiveBlurDrawable) {
                    target.invalidate();
                }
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

    private static int withAlpha(int color, float alpha) {
        int a = Math.max(0, Math.min(255, Math.round(alpha * 255f)));
        return (color & 0x00FFFFFF) | (a << 24);
    }

    private static final class ProgressiveBlurDrawable extends Drawable {

        private final WeakReference<View> targetRef;
        private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint gradientPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final List<View> sources = new ArrayList<>();
        @Nullable
        private final Object backdropObj;
        private int lastHeight = -1;
        private boolean lastDarkMode;

        ProgressiveBlurDrawable(View target) {
            this.targetRef = new WeakReference<>(target);
            maskPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                float density = target.getResources().getDisplayMetrics().density;
                backdropObj = new GlassBackdrop("perfhub_navbar_blur", BLUR_RADIUS_DP * density);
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

            // Overlay vertical tint and gradient matching PerfHubNavHost.kt.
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
            GlassBackdrop backdrop = (GlassBackdrop) backdropObj;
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
