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
import android.graphics.RuntimeShader;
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
 * Draws a full-width bottom navigation bar with a neutral, seamless progressive vertical GPU
 * blur matching PerfHub's HazeProgressive style (blur radius ramping smoothly 0 -> 24dp
 * top-to-bottom, transparent backdrop, subtle tint, and vertical gradient overlay — without
 * color saturation or brightness shifts).
 * <p>
 * On Android 13+ (API 33+), uses a single padded source RenderNode blurred into 3 overlapping
 * RenderNodes masked continuously per pixel via AGSL RuntimeShader (zero seams, zero
 * saveLayer+DST_IN issues). Android 12 falls back to padded RenderNode blur strips.
 */
@SuppressWarnings("unused")
public final class BlurNavigationBarPatch {

    // Exact PerfHub theme colors and opacities (Theme.kt + PerfHubNavHost.kt).
    private static final int DARK_BG_COLOR = Color.parseColor("#0D1117");
    private static final int LIGHT_BG_COLOR = Color.WHITE;
    private static final float DARK_TINT_ALPHA = 0.12f;
    private static final float LIGHT_TINT_ALPHA = 0.18f;
    private static final float DARK_GRADIENT_ALPHA = 0.55f;
    private static final float LIGHT_GRADIENT_ALPHA = 0.60f;
    private static final float FALLBACK_GRADIENT_ALPHA = 0.85f;
    private static final float MAX_DIVIDER_HEIGHT_DP = 2f;
    private static final float MAX_BLUR_DP = 24f;

    // Smooth overlapping blur layers for Android 13+ AGSL progressive ramp (0 -> 24dp).
    private static final float[] AGSL_BLUR_DP = {6f, 14f, 24f};
    private static final float[] AGSL_EDGE_START = {0.00f, 0.15f, 0.35f};
    private static final float[] AGSL_EDGE_END = {0.45f, 0.75f, 1.00f};

    // AGSL vertical smoothstep alpha mask applied after each Gaussian blur pass.
    private static final String PROGRESSIVE_MASK_SHADER = """
            uniform shader content;
            uniform float uPadTop;
            uniform float uHeight;
            uniform float uEdge0;
            uniform float uEdge1;
            half4 main(float2 coord) {
                float t = clamp((coord.y - uPadTop) / max(uHeight, 1.0), 0.0, 1.0);
                float a = smoothstep(uEdge0, uEdge1, t);
                return content.eval(coord) * a;
            }
            """;

    // Android 12 (API 31-32) fallback bands (starting near-transparent for soft top edge).
    private static final float[] BAND_BLUR_DP = {4f, 8f, 12f, 16f, 20f, 24f};
    private static final float[] BAND_ALPHA = {0.18f, 0.38f, 0.58f, 0.76f, 0.90f, 1.00f};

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

    private interface BackdropRenderer {
        String modeName();

        void draw(Canvas canvas, View target, List<View> sources);
    }

    /**
     * Android 13+ (API 33+) seamless progressive Gaussian blur renderer.
     * Records views behind the bar once into a top-padded source RenderNode with a transparent
     * background, then composites 3 overlapping blurred layers masked continuously per pixel
     * using an AGSL smoothstep vertical ramp.
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private static final class AgslProgressiveBackdrop implements BackdropRenderer {
        private static int recordingDepth;

        private final int padTopPx;
        private final RenderNode sourceNode = new RenderNode("perfhub_blur_src");
        private final RenderNode[] blurNodes = new RenderNode[AGSL_BLUR_DP.length];
        private final float[] blurPx = new float[AGSL_BLUR_DP.length];
        private final RuntimeShader[] maskShaders = new RuntimeShader[AGSL_BLUR_DP.length];
        private final int[] targetLocation = new int[2];
        private final int[] sourceLocation = new int[2];
        private int lastHeight = -1;

        AgslProgressiveBackdrop(float density) {
            this.padTopPx = Math.max(1, (int) Math.ceil(MAX_BLUR_DP * density));
            for (int i = 0; i < AGSL_BLUR_DP.length; i++) {
                blurPx[i] = AGSL_BLUR_DP[i] * density;
                blurNodes[i] = new RenderNode("perfhub_blur_layer_" + i);
                maskShaders[i] = new RuntimeShader(PROGRESSIVE_MASK_SHADER);
            }
        }

        @Override
        public String modeName() {
            return "agsl";
        }

        private void ensureEffects(int height) {
            if (height == lastHeight) {
                return;
            }
            lastHeight = height;
            for (int i = 0; i < blurNodes.length; i++) {
                RuntimeShader shader = maskShaders[i];
                shader.setFloatUniform("uPadTop", (float) padTopPx);
                shader.setFloatUniform("uHeight", (float) height);
                shader.setFloatUniform("uEdge0", AGSL_EDGE_START[i]);
                shader.setFloatUniform("uEdge1", AGSL_EDGE_END[i]);
                RenderEffect blur = RenderEffect.createBlurEffect(
                        blurPx[i], blurPx[i], Shader.TileMode.CLAMP);
                RenderEffect mask = RenderEffect.createRuntimeShaderEffect(shader, "content");
                blurNodes[i].setRenderEffect(RenderEffect.createChainEffect(mask, blur));
            }
        }

        @Override
        public void draw(Canvas canvas, View target, List<View> sources) {
            int width = target.getWidth();
            int height = target.getHeight();
            if (width <= 0 || height <= 0 || recordingDepth > 0) {
                return;
            }

            ensureEffects(height);
            int totalHeight = height + padTopPx;
            target.getLocationInWindow(targetLocation);

            recordingDepth++;
            try {
                // Record live backdrop once with top padding so the blur kernel samples real
                // pixels above the bar edge and never smears an artificial cut line.
                sourceNode.setPosition(0, 0, width, totalHeight);
                RecordingCanvas srcCanvas = sourceNode.beginRecording(width, totalHeight);
                try {
                    for (View source : sources) {
                        source.getLocationInWindow(sourceLocation);
                        int saveCount = srcCanvas.save();
                        srcCanvas.translate(
                                sourceLocation[0] - targetLocation[0],
                                sourceLocation[1] - targetLocation[1] + padTopPx);
                        GlassBackdrop.drawWithoutSurfaceViews(srcCanvas, source);
                        srcCanvas.restoreToCount(saveCount);
                    }
                } finally {
                    sourceNode.endRecording();
                }

                int clipSave = canvas.save();
                canvas.clipRect(0, 0, width, height);
                for (RenderNode blurNode : blurNodes) {
                    blurNode.setPosition(0, -padTopPx, width, height);
                    RecordingCanvas layerCanvas = blurNode.beginRecording(width, totalHeight);
                    layerCanvas.drawRenderNode(sourceNode);
                    blurNode.endRecording();
                    canvas.drawRenderNode(blurNode);
                }
                canvas.restoreToCount(clipSave);
            } finally {
                recordingDepth--;
            }
        }
    }

    /**
     * Android 12 (API 31-32) fallback using a shared top-padded source RenderNode clipped into
     * 6 transparent blur bands so strip boundaries never smear via CLAMP.
     */
    @RequiresApi(Build.VERSION_CODES.S)
    private static final class BandedProgressiveBackdrop implements BackdropRenderer {
        private static final boolean RENEW_BLUR = Build.VERSION.SDK_INT == Build.VERSION_CODES.S;
        private static int recordingDepth;

        private final int padTopPx;
        private final RenderNode sourceNode = new RenderNode("perfhub_blur_src_v12");
        private final RenderNode[] nodes = new RenderNode[BAND_BLUR_DP.length];
        private final float[] blurPx = new float[BAND_BLUR_DP.length];
        private final int[] targetLocation = new int[2];
        private final int[] sourceLocation = new int[2];

        BandedProgressiveBackdrop(float density) {
            this.padTopPx = Math.max(1, (int) Math.ceil(MAX_BLUR_DP * density));
            for (int i = 0; i < BAND_BLUR_DP.length; i++) {
                blurPx[i] = BAND_BLUR_DP[i] * density;
                nodes[i] = new RenderNode("perfhub_blur_band_" + i);
                nodes[i].setAlpha(BAND_ALPHA[i]);
                nodes[i].setRenderEffect(RenderEffect.createBlurEffect(
                        blurPx[i], blurPx[i], Shader.TileMode.CLAMP));
            }
        }

        @Override
        public String modeName() {
            return "bands";
        }

        @Override
        public void draw(Canvas canvas, View target, List<View> sources) {
            int width = target.getWidth();
            int height = target.getHeight();
            if (width <= 0 || height <= 0 || recordingDepth > 0) {
                return;
            }

            int totalHeight = height + padTopPx;
            target.getLocationInWindow(targetLocation);
            int bandCount = nodes.length;

            recordingDepth++;
            try {
                sourceNode.setPosition(0, 0, width, totalHeight);
                RecordingCanvas srcCanvas = sourceNode.beginRecording(width, totalHeight);
                try {
                    for (View source : sources) {
                        source.getLocationInWindow(sourceLocation);
                        int saveCount = srcCanvas.save();
                        srcCanvas.translate(
                                sourceLocation[0] - targetLocation[0],
                                sourceLocation[1] - targetLocation[1] + padTopPx);
                        GlassBackdrop.drawWithoutSurfaceViews(srcCanvas, source);
                        srcCanvas.restoreToCount(saveCount);
                    }
                } finally {
                    sourceNode.endRecording();
                }

                for (int i = 0; i < bandCount; i++) {
                    int top = (height * i) / bandCount;
                    int bottom = (height * (i + 1)) / bandCount;
                    if (bottom <= top) continue;

                    RenderNode node = nodes[i];
                    node.setPosition(0, -padTopPx, width, height);
                    RecordingCanvas recording = node.beginRecording(width, totalHeight);
                    recording.drawRenderNode(sourceNode);
                    node.endRecording();
                    if (RENEW_BLUR) {
                        node.setRenderEffect(RenderEffect.createBlurEffect(
                                blurPx[i], blurPx[i], Shader.TileMode.CLAMP));
                    }
                    int clipSave = canvas.save();
                    canvas.clipRect(0, top, width, bottom);
                    canvas.drawRenderNode(node);
                    canvas.restoreToCount(clipSave);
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
        private final BackdropRenderer backdrop;
        private int lastHeight = -1;
        private boolean lastDarkMode;

        PerfHubBlurDrawable(View target) {
            this.targetRef = new WeakReference<>(target);
            float density = target.getResources().getDisplayMetrics().density;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                backdrop = new AgslProgressiveBackdrop(density);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                backdrop = new BandedProgressiveBackdrop(density);
            } else {
                backdrop = null;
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
            updateShaders(height, isDark);

            if (backdrop != null && canvas.isHardwareAccelerated()) {
                sources.clear();
                GlassBackdrop.collectViewsBehind(target, null, sources);
                if (!loggedOnce) {
                    loggedOnce = true;
                    final int srcCount = sources.size();
                    final int tw = width;
                    final int th = height;
                    final String mode = backdrop.modeName();
                    Logger.printDebug(() -> "PerfHubBlur draw " + tw + "x" + th
                            + " mode=" + mode + " sources=" + srcCount
                            + " hw=" + canvas.isHardwareAccelerated());
                }
                if (!sources.isEmpty()) {
                    backdrop.draw(canvas, target, sources);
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
