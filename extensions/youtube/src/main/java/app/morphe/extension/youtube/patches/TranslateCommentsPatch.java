/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches;

import static app.morphe.extension.shared.StringRef.str;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Layout;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextDirectionHeuristics;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.style.CharacterStyle;
import android.text.style.ClickableSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.MetricAffectingSpan;
import android.text.style.ReplacementSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.GuardedBy;
import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.patches.LithoHostsPatch;
import app.morphe.extension.shared.patches.components.ContextInterface;
import app.morphe.extension.shared.translation.DeepLClient;
import app.morphe.extension.shared.translation.TextTranslator;
import app.morphe.extension.shared.ui.CustomDialog;
import app.morphe.extension.youtube.patches.PostTranslatePatch.ComponentHostInterface;
import app.morphe.extension.youtube.patches.PostTranslatePatch.TextDrawableInterface;
import app.morphe.extension.youtube.settings.Settings;

/**
 * Adds a native-style inline "Translate" button on Litho YouTube comments that translates
 * the comment text in place (preserving original Litho text spans) and toggles back to
 * the original.
 * Buttons are hosted in a FrameLayout overlay sized to the comments RecyclerView inside
 * its nearest safe non-Litho parent (never inside LithoView/ComponentHost, which forbids
 * manual addView). Positions are synced every frame in OnPreDrawListener using GPU
 * RenderNode translations (setTranslationX/Y) for zero-jitter scrolling.
 * Also supports long-press fallback via {@link CopyTextPatch}.
 */
@SuppressWarnings("unused")
public final class TranslateCommentsPatch {

    private static final boolean ENABLED = isPatchIncluded() && Settings.TRANSLATE_COMMENTS.get();
    private static final String OVERLAY_TAG = "morphe_inline_translate_overlay";
    private static final String BUTTON_TAG = "morphe_inline_translate_comment_btn";
    private static final int MAX_TRACKED_COMMENTS = 300;
    private static final int MIN_COMMENT_TEXT_LENGTH = 4;
    private static final long DISCOVERY_THROTTLE_MS = 120L;

    private static final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static final AtomicInteger nextRequestId = new AtomicInteger(1);

    @GuardedBy("itself")
    private static final Map<String, String> foreignCommentTexts =
            Utils.createSizeRestrictedMap(MAX_TRACKED_COMMENTS, true);

    @GuardedBy("itself")
    private static final Map<String, String> translatedCache =
            Utils.createSizeRestrictedMap(MAX_TRACKED_COMMENTS, true);

    /** Per-comment cached translation state keyed by normalized original text. */
    private static final Map<String, CommentTranslationState> commentStates =
            new LinkedHashMap<>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Entry<String, CommentTranslationState> eldest) {
                    return size() > MAX_TRACKED_COMMENTS;
                }
            };

    /** Active per-RecyclerView overlay controllers keyed by the RecyclerView instance. */
    private static final Map<ViewGroup, OverlayController> controllers = new WeakHashMap<>();
    private static volatile boolean discoveryScheduled;

    private static final class CommentTranslationState {
        int requestId;
        String originalText = "";
        @Nullable
        CharSequence originalSpanned;
        @Nullable
        String translatedText;
        @Nullable
        CharSequence translatedSpanned;
        boolean loading;
        boolean showingTranslation;
        boolean truncated;
        @Nullable
        Layout originalLayout;
        @Nullable
        Layout translatedLayout;
    }

    private static final class ButtonBinding {
        final WeakReference<ViewGroup> anchorRef;
        final TextView button;
        final WeakReference<TextDrawableInterface> drawableRef;
        final String originalText;
        String currentLabel = "";
        int measuredW;
        int measuredH;
        int extraRightOffsetPx;

        ButtonBinding(ViewGroup anchor, TextView button, TextDrawableInterface drawable, String originalText) {
            this.anchorRef = new WeakReference<>(anchor);
            this.button = button;
            this.drawableRef = new WeakReference<>(drawable);
            this.originalText = originalText;
        }
    }

    private static final class VisibleComment {
        final ViewGroup anchor;
        final String text;
        final TextDrawableInterface drawable;

        VisibleComment(ViewGroup anchor, String text, TextDrawableInterface drawable) {
            this.anchor = anchor;
            this.text = text;
            this.drawable = drawable;
        }
    }

    /**
     * Synchronizes a RecyclerView-sized overlay FrameLayout and its pooled buttons
     * synchronously inside ViewTreeObserver.OnPreDrawListener on every frame.
     */
    private static final class OverlayController implements ViewTreeObserver.OnPreDrawListener {
        final WeakReference<ViewGroup> recyclerRef;
        final WeakReference<ViewGroup> overlayHostRef;
        final FrameLayout overlay;
        final List<ButtonBinding> activeBindings = new ArrayList<>();
        final List<View> scanStack = new ArrayList<>(64);
        final List<VisibleComment> visibleScratch = new ArrayList<>(16);
        final Rect tmpRect = new Rect();
        final Rect lastRecyclerRect = new Rect();

        boolean needsRescan = true;
        boolean listenerAttached;
        int lastChildCount = -1;
        WeakReference<View> lastFirstChildRef = new WeakReference<>(null);
        WeakReference<View> lastLastChildRef = new WeakReference<>(null);

        OverlayController(ViewGroup recycler, ViewGroup overlayHost, FrameLayout overlay) {
            this.recyclerRef = new WeakReference<>(recycler);
            this.overlayHostRef = new WeakReference<>(overlayHost);
            this.overlay = overlay;
            attachPreDrawListener(overlayHost);
        }

        void attachPreDrawListener(ViewGroup host) {
            if (listenerAttached) return;
            ViewTreeObserver vto = host.getViewTreeObserver();
            if (vto.isAlive()) {
                vto.addOnPreDrawListener(this);
                listenerAttached = true;
            }
        }

        void detach() {
            activeBindings.clear();
            overlay.setVisibility(View.GONE);
            ViewGroup host = overlayHostRef.get();
            if (host != null && listenerAttached) {
                ViewTreeObserver vto = host.getViewTreeObserver();
                if (vto.isAlive()) {
                    vto.removeOnPreDrawListener(this);
                }
                listenerAttached = false;
            }
        }

        void requestRescan() {
            needsRescan = true;
            ViewGroup recycler = recyclerRef.get();
            if (recycler != null && recycler.isAttachedToWindow()) {
                recycler.invalidate();
            }
            overlay.invalidate();
        }

        @Override
        public boolean onPreDraw() {
            try {
                ViewGroup recycler = recyclerRef.get();
                ViewGroup overlayHost = overlayHostRef.get();
                if (recycler == null || overlayHost == null
                        || !recycler.isAttachedToWindow() || !overlayHost.isAttachedToWindow()) {
                    detach();
                    if (recycler != null) {
                        controllers.remove(recycler);
                    }
                    return true;
                }

                if (!recycler.isShown() || recycler.getWidth() <= 0 || recycler.getHeight() <= 0) {
                    if (overlay.getVisibility() != View.GONE) {
                        overlay.setVisibility(View.GONE);
                    }
                    return true;
                }

                // Keep the overlay FrameLayout aligned and clipped to the RecyclerView bounds.
                syncOverlayBounds(overlayHost, recycler);

                int overlayW = recycler.getWidth();
                int overlayH = recycler.getHeight();

                // Detect scroll movement or recycled/added children inside the RecyclerView only.
                if (didRecyclerChildrenChange(recycler)) {
                    needsRescan = true;
                }

                if (needsRescan) {
                    needsRescan = false;
                    rescanRecycler(recycler, overlayW, overlayH);
                }

                // Update every bound button position synchronously before this frame draws.
                updateButtonPositions(recycler, overlayW, overlayH);
            } catch (Exception ex) {
                Logger.printDebug(() -> "TranslateComments onPreDraw failure", ex);
            }
            return true;
        }

        private void syncOverlayBounds(ViewGroup overlayHost, ViewGroup recycler) {
            tmpRect.set(0, 0, recycler.getWidth(), recycler.getHeight());
            try {
                overlayHost.offsetDescendantRectToMyCoords(recycler, tmpRect);
            } catch (IllegalArgumentException ex) {
                return;
            }
            int left = tmpRect.left - overlayHost.getPaddingLeft();
            int top = tmpRect.top - overlayHost.getPaddingTop();
            int width = Math.max(0, tmpRect.width());
            int height = Math.max(0, tmpRect.height());

            if (left != lastRecyclerRect.left || top != lastRecyclerRect.top
                    || width != lastRecyclerRect.right || height != lastRecyclerRect.bottom) {
                lastRecyclerRect.set(left, top, width, height);
                ViewGroup.LayoutParams rawLp = overlay.getLayoutParams();
                if (rawLp instanceof FrameLayout.LayoutParams lp) {
                    if (lp.leftMargin != left || lp.topMargin != top
                            || lp.width != width || lp.height != height) {
                        lp.leftMargin = left;
                        lp.topMargin = top;
                        lp.width = width;
                        lp.height = height;
                        overlay.setLayoutParams(lp);
                    }
                }
            }
            if (overlay.getVisibility() != View.VISIBLE) {
                overlay.setVisibility(View.VISIBLE);
            }
        }

        private boolean didRecyclerChildrenChange(ViewGroup recycler) {
            int count = recycler.getChildCount();
            View first = count > 0 ? recycler.getChildAt(0) : null;
            View last = count > 0 ? recycler.getChildAt(count - 1) : null;
            if (count != lastChildCount
                    || first != lastFirstChildRef.get()
                    || last != lastLastChildRef.get()) {
                lastChildCount = count;
                lastFirstChildRef = new WeakReference<>(first);
                lastLastChildRef = new WeakReference<>(last);
                return true;
            }
            return false;
        }

        private void rescanRecycler(ViewGroup recycler, int overlayW, int overlayH) {
            visibleScratch.clear();
            scanStack.clear();
            synchronized (foreignCommentTexts) {
                if (foreignCommentTexts.isEmpty()) {
                    hideUnusedButtons(0);
                    activeBindings.clear();
                    return;
                }
            }

            for (int i = 0, count = recycler.getChildCount(); i < count; i++) {
                scanStack.add(recycler.getChildAt(i));
            }
            while (!scanStack.isEmpty()) {
                View v = scanStack.remove(scanStack.size() - 1);
                if (!v.isShown() || v.getWidth() <= 0 || v.getHeight() <= 0) {
                    continue;
                }
                if (v instanceof ViewGroup group && LithoHostsPatch.isLithoHost(group)
                        && group instanceof ComponentHostInterface host) {
                    VisibleComment vc = matchCommentHost(group, host);
                    if (vc != null) {
                        visibleScratch.add(vc);
                    }
                }
                if (v instanceof ViewGroup group) {
                    for (int i = 0, count = group.getChildCount(); i < count; i++) {
                        scanStack.add(group.getChildAt(i));
                    }
                }
            }

            boolean dark = Utils.isDarkModeEnabled();
            int textColor = dark ? Color.parseColor("#AAAAAA") : Color.parseColor("#606060");
            float density = recycler.getResources().getDisplayMetrics().density;
            int actionGapPx = Math.round(4 * density);

            activeBindings.clear();
            int used = 0;
            for (VisibleComment vc : visibleScratch) {
                CommentTranslationState state = getOrCreateState(vc.text, vc.drawable);
                ensureTranslationApplied(vc.drawable, state);

                TextView button = getOrCreatePooledButton(overlay, used++);
                String label = state.loading
                        ? str("morphe_translate_comments_loading")
                        : (state.showingTranslation
                                ? str("morphe_translate_comments_show_original")
                                : str("morphe_translate_comments_button"));

                ButtonBinding binding = new ButtonBinding(vc.anchor, button, vc.drawable, vc.text);
                if (!label.contentEquals(button.getText())) {
                    button.setText(label);
                }
                binding.currentLabel = label;
                button.setTextColor(textColor);
                final TextDrawableInterface targetDrawable = vc.drawable;
                final String targetOriginal = vc.text;
                button.setOnClickListener(v -> onButtonClicked(this, button, targetDrawable, targetOriginal));

                if (button.getVisibility() != View.VISIBLE) {
                    button.setVisibility(View.VISIBLE);
                }

                // Measure once on bind/text-change so right-alignment is exact on the very first frame.
                button.measure(
                        View.MeasureSpec.makeMeasureSpec(overlayW, View.MeasureSpec.AT_MOST),
                        View.MeasureSpec.makeMeasureSpec(overlayH, View.MeasureSpec.AT_MOST));
                binding.measuredW = button.getMeasuredWidth();
                binding.measuredH = button.getMeasuredHeight();
                activeBindings.add(binding);

                // Only show a secondary "Full text" action if auto-fit could not fit the whole translation.
                if (state.showingTranslation && state.truncated && state.translatedText != null) {
                    TextView fullBtn = getOrCreatePooledButton(overlay, used++);
                    String fullLabel = str("morphe_translate_comments_full_text");
                    ButtonBinding fullBinding = new ButtonBinding(vc.anchor, fullBtn, vc.drawable, vc.text);
                    if (!fullLabel.contentEquals(fullBtn.getText())) {
                        fullBtn.setText(fullLabel);
                    }
                    fullBinding.currentLabel = fullLabel;
                    fullBtn.setTextColor(textColor);
                    final String fullTranslated = state.translatedText;
                    fullBtn.setOnClickListener(v -> showResultDialog(
                            fullBtn.getContext(), fullTranslated, targetOriginal, Settings.COPY_COMMENTS.get()));
                    if (fullBtn.getVisibility() != View.VISIBLE) {
                        fullBtn.setVisibility(View.VISIBLE);
                    }
                    fullBtn.measure(
                            View.MeasureSpec.makeMeasureSpec(overlayW, View.MeasureSpec.AT_MOST),
                            View.MeasureSpec.makeMeasureSpec(overlayH, View.MeasureSpec.AT_MOST));
                    fullBinding.measuredW = fullBtn.getMeasuredWidth();
                    fullBinding.measuredH = fullBtn.getMeasuredHeight();
                    fullBinding.extraRightOffsetPx = binding.measuredW + actionGapPx;
                    activeBindings.add(fullBinding);
                }
            }

            hideUnusedButtons(used);

            // Ensure overlay sits above the RecyclerView only when needed.
            ViewGroup overlayHost = overlayHostRef.get();
            if (used > 0 && overlayHost != null
                    && overlayHost.getChildAt(overlayHost.getChildCount() - 1) != overlay) {
                overlay.bringToFront();
            }
        }

        private void hideUnusedButtons(int usedCount) {
            for (int i = usedCount, count = overlay.getChildCount(); i < count; i++) {
                View child = overlay.getChildAt(i);
                if (child.getVisibility() != View.GONE) {
                    child.setVisibility(View.GONE);
                }
            }
        }

        private void updateButtonPositions(ViewGroup recycler, int overlayW, int overlayH) {
            if (activeBindings.isEmpty()) {
                return;
            }
            float density = recycler.getResources().getDisplayMetrics().density;
            int marginRight = Math.round(14 * density);
            int marginBottom = Math.round(10 * density);

            Iterator<ButtonBinding> it = activeBindings.iterator();
            while (it.hasNext()) {
                ButtonBinding binding = it.next();
                ViewGroup anchor = binding.anchorRef.get();
                if (anchor == null || !anchor.isAttachedToWindow() || !anchor.isShown()
                        || anchor.getWidth() <= 0 || anchor.getHeight() <= 0) {
                    binding.button.setVisibility(View.GONE);
                    it.remove();
                    needsRescan = true;
                    continue;
                }

                tmpRect.set(0, 0, anchor.getWidth(), anchor.getHeight());
                try {
                    recycler.offsetDescendantRectToMyCoords(anchor, tmpRect);
                } catch (IllegalArgumentException ex) {
                    binding.button.setVisibility(View.GONE);
                    it.remove();
                    needsRescan = true;
                    continue;
                }

                int bw = binding.measuredW > 0 ? binding.measuredW : binding.button.getWidth();
                int bh = binding.measuredH > 0 ? binding.measuredH : binding.button.getHeight();
                float left = Math.max(0, Math.min(overlayW - bw,
                        tmpRect.right - bw - marginRight - binding.extraRightOffsetPx));
                float top = tmpRect.bottom - bh - marginBottom;

                if (top + bh <= 0 || top >= overlayH) {
                    if (binding.button.getVisibility() != View.INVISIBLE) {
                        binding.button.setVisibility(View.INVISIBLE);
                    }
                    continue;
                }

                if (binding.button.getVisibility() != View.VISIBLE) {
                    binding.button.setVisibility(View.VISIBLE);
                }
                // GPU RenderNode translation: zero requestLayout(), exact same vsync frame as comment.
                binding.button.setTranslationX(left);
                binding.button.setTranslationY(top);
                float alpha = anchor.getAlpha();
                if (binding.button.getAlpha() != alpha) {
                    binding.button.setAlpha(alpha);
                }
            }
        }
    }

    private TranslateCommentsPatch() {
    }

    /** Modified to return true during patching when the patch is included. */
    public static boolean isPatchIncluded() {
        return false;
    }

    /** Returns true when the patch is included and enabled in settings. */
    public static boolean isEnabled() {
        return ENABLED;
    }

    /**
     * Injection point called whenever Litho constructs a text component.
     */
    public static CharSequence onLithoTextLoaded(ContextInterface contextInterface, CharSequence text) {
        try {
            if (!ENABLED || text == null || contextInterface == null) {
                return text;
            }
            StringBuilder pathBuilder = contextInterface.patch_getPathBuilder();
            if (pathBuilder == null || !isCommentBodyPath(pathBuilder.toString())) {
                return text;
            }

            String trimmed = text.toString().replace("\uFEFF", "").trim();
            if (trimmed.length() < MIN_COMMENT_TEXT_LENGTH) {
                return text;
            }
            if (isMetadataText(trimmed)) {
                return text;
            }
            String targetLang = TextTranslator.resolveLanguage(Settings.TRANSLATE_LANGUAGE.get());
            if (isLikelyInTargetScript(targetLang, trimmed)) {
                return text;
            }

            synchronized (foreignCommentTexts) {
                foreignCommentTexts.put(trimmed, trimmed);
            }
            scheduleDiscovery();
        } catch (Exception ex) {
            Logger.printDebug(() -> "TranslateComments onLithoTextLoaded failure", ex);
        }
        return text;
    }

    private static boolean isCommentBodyPath(@Nullable String path) {
        if (path == null) return false;
        int commentStart = path.lastIndexOf("|comment.e");
        if (commentStart < 0) return false;
        if (path.contains("engagement_toolbar") || path.contains("composer") || path.contains("badge")) {
            return false;
        }
        int nameEnd = path.indexOf('|', commentStart + 1);
        int hashEnd = nameEnd >= 0 ? path.indexOf('|', nameEnd + 1) : -1;
        if (hashEnd < 0) return false;
        String rest = path.substring(hashEnd + 1);
        if (!rest.endsWith("TextType|")) return false;
        int containers = 0;
        int idx = 0;
        while ((idx = rest.indexOf("ContainerType|", idx)) >= 0) {
            containers++;
            idx += 14;
        }
        return containers >= 4;
    }

    private static void scheduleDiscovery() {
        mainHandler.post(() -> {
            for (OverlayController controller : controllers.values()) {
                controller.requestRescan();
            }
        });
        if (discoveryScheduled) return;
        discoveryScheduled = true;
        mainHandler.postDelayed(() -> {
            discoveryScheduled = false;
            try {
                discoverCommentRecyclers();
            } catch (Exception ex) {
                Logger.printDebug(() -> "TranslateComments discovery failure", ex);
            }
        }, DISCOVERY_THROTTLE_MS);
    }

    /**
     * Finds visible comments RecyclerViews containing tracked Litho comment texts and attaches
     * a per-RecyclerView OverlayController. Once attached, all scrolling and repositioning runs
     * synchronously inside OnPreDrawListener without calling this method again.
     */
    private static void discoverCommentRecyclers() {
        synchronized (foreignCommentTexts) {
            if (foreignCommentTexts.isEmpty()) return;
        }
        Activity activity = Utils.getActivity();
        if (activity == null || activity.getWindow() == null) return;
        View decor = activity.getWindow().getDecorView();
        if (!(decor instanceof ViewGroup root)) return;

        List<View> stack = new ArrayList<>(128);
        stack.add(root);
        while (!stack.isEmpty()) {
            View v = stack.remove(stack.size() - 1);
            if (!v.isShown() || v.getWidth() <= 0 || v.getHeight() <= 0
                    || OVERLAY_TAG.equals(v.getTag()) || BUTTON_TAG.equals(v.getTag())) {
                continue;
            }
            if (v instanceof ViewGroup group && group.getClass().getName().contains("RecyclerView")) {
                if (!controllers.containsKey(group) && recyclerHasForeignComment(group)) {
                    ViewGroup overlayHost = findSafeOverlayHost(group);
                    if (overlayHost != null) {
                        FrameLayout overlay = getOrCreateOverlay(overlayHost);
                        OverlayController controller = new OverlayController(group, overlayHost, overlay);
                        controllers.put(group, controller);
                        controller.requestRescan();
                        Logger.printDebug(() -> "TranslateComments attached overlay on "
                                + overlayHost.getClass().getSimpleName()
                                + " for " + group.getClass().getSimpleName());
                    }
                }
                continue;
            }
            if (v instanceof ViewGroup group) {
                for (int i = 0, count = group.getChildCount(); i < count; i++) {
                    stack.add(group.getChildAt(i));
                }
            }
        }
    }

    private static boolean recyclerHasForeignComment(ViewGroup recycler) {
        List<View> stack = new ArrayList<>(64);
        for (int i = 0, count = recycler.getChildCount(); i < count; i++) {
            stack.add(recycler.getChildAt(i));
        }
        while (!stack.isEmpty()) {
            View v = stack.remove(stack.size() - 1);
            if (!v.isShown()) continue;
            if (v instanceof ViewGroup group && LithoHostsPatch.isLithoHost(group)
                    && group instanceof ComponentHostInterface host) {
                if (matchCommentHost(group, host) != null) {
                    return true;
                }
            }
            if (v instanceof ViewGroup group) {
                for (int i = 0, count = group.getChildCount(); i < count; i++) {
                    stack.add(group.getChildAt(i));
                }
            }
        }
        return false;
    }

    @Nullable
    private static VisibleComment matchCommentHost(ViewGroup hostGroup, ComponentHostInterface host) {
        List<Object> contents = host.patch_getMountedContents();
        if (contents == null || contents.isEmpty()) return null;

        TextDrawableInterface matchedDrawable = null;
        String matchedText = null;

        for (Object item : contents) {
            if (!(item instanceof TextDrawableInterface td)) continue;
            CharSequence cs = td.patch_getText();
            if (cs == null) continue;
            String t = cs.toString().replace("\uFEFF", "").trim();
            if (t.isEmpty()) continue;

            boolean tracked;
            synchronized (foreignCommentTexts) {
                tracked = foreignCommentTexts.containsKey(t);
            }
            if (!tracked) {
                CommentTranslationState existing = findStateByTranslatedText(t);
                if (existing != null) {
                    matchedText = existing.originalText;
                    matchedDrawable = td;
                    continue;
                }
            }
            if (tracked && (matchedText == null || t.length() > matchedText.length())) {
                matchedText = t;
                matchedDrawable = td;
            }
        }

        if (matchedDrawable == null || matchedText == null) {
            return null;
        }

        ViewGroup anchor = hostGroup.getParent() instanceof ViewGroup p && p.getHeight() >= hostGroup.getHeight()
                ? p
                : hostGroup;
        return new VisibleComment(anchor, matchedText, matchedDrawable);
    }

    @Nullable
    private static CommentTranslationState findStateByTranslatedText(String text) {
        for (CommentTranslationState state : commentStates.values()) {
            if (state.showingTranslation && text.equals(state.translatedText)) {
                return state;
            }
        }
        return null;
    }

    /**
     * Walks up from the comments RecyclerView to find the nearest safe non-Litho FrameLayout.
     */
    @Nullable
    private static ViewGroup findSafeOverlayHost(View recycler) {
        ViewParent current = recycler.getParent();
        while (current instanceof ViewGroup group) {
            if (isSafeContainer(group)) {
                return group;
            }
            current = group.getParent();
        }
        return null;
    }

    private static boolean isSafeContainer(ViewGroup group) {
        String name = group.getClass().getName();
        return group instanceof FrameLayout
                && !name.contains("LithoView")
                && !name.contains("ComponentHost")
                && !LithoHostsPatch.isLithoHost(group);
    }

    private static FrameLayout getOrCreateOverlay(ViewGroup host) {
        View existing = host.findViewWithTag(OVERLAY_TAG);
        if (existing instanceof FrameLayout fl) {
            return fl;
        }
        FrameLayout overlay = new FrameLayout(host.getContext());
        overlay.setTag(OVERLAY_TAG);
        overlay.setClipChildren(true);
        overlay.setClipToPadding(true);
        overlay.setClickable(false);
        overlay.setFocusable(false);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(0, 0);
        lp.gravity = Gravity.TOP | Gravity.START;
        host.addView(overlay, lp);
        return overlay;
    }

    private static TextView getOrCreatePooledButton(FrameLayout overlay, int index) {
        if (index < overlay.getChildCount() && overlay.getChildAt(index) instanceof TextView tv) {
            return tv;
        }
        Context context = overlay.getContext();
        float density = context.getResources().getDisplayMetrics().density;
        TextView tv = new TextView(context);
        tv.setTag(BUTTON_TAG);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        int padH = Math.round(10 * density);
        int padV = Math.round(6 * density);
        tv.setPadding(padH, padV, padH, padV);
        tv.setSingleLine(true);
        tv.setClickable(true);
        tv.setFocusable(true);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.leftMargin = 0;
        lp.topMargin = 0;
        overlay.addView(tv, lp);
        return tv;
    }

    private static CommentTranslationState getOrCreateState(String originalText, TextDrawableInterface drawable) {
        CommentTranslationState state = commentStates.get(originalText);
        if (state == null) {
            state = new CommentTranslationState();
            state.requestId = nextRequestId.incrementAndGet();
            state.originalText = originalText;
            Layout layout = drawable.patch_getLayout();
            state.originalLayout = layout;
            state.originalSpanned = captureSpannedSource(drawable, layout);
            commentStates.put(originalText, state);
        } else if (!state.showingTranslation) {
            Layout layout = drawable.patch_getLayout();
            if (state.originalLayout == null && layout != null) {
                state.originalLayout = layout;
            }
            if (!(state.originalSpanned instanceof Spanned)) {
                CharSequence captured = captureSpannedSource(drawable, layout);
                if (captured instanceof Spanned || state.originalSpanned == null) {
                    state.originalSpanned = captured;
                }
            }
        }
        return state;
    }

    @Nullable
    private static CharSequence captureSpannedSource(TextDrawableInterface drawable, @Nullable Layout layout) {
        CharSequence fromDrawable = drawable.patch_getText();
        if (fromDrawable instanceof Spanned) {
            return fromDrawable;
        }
        if (layout != null && layout.getText() instanceof Spanned) {
            return layout.getText();
        }
        return fromDrawable != null ? fromDrawable : (layout != null ? layout.getText() : null);
    }

    private static void ensureTranslationApplied(TextDrawableInterface drawable, CommentTranslationState state) {
        if (!state.showingTranslation || state.translatedText == null) {
            return;
        }
        Layout currentLayout = drawable.patch_getLayout();
        if (currentLayout == state.translatedLayout && state.translatedLayout != null) {
            return;
        }
        if (state.translatedLayout != null && state.translatedSpanned != null
                && (currentLayout == null || currentLayout.getWidth() == state.translatedLayout.getWidth())) {
            drawable.patch_setLayout(state.translatedLayout);
            drawable.patch_setText(state.translatedSpanned);
            if (drawable instanceof Drawable d) d.invalidateSelf();
            return;
        }
        Layout baseLayout = currentLayout != null ? currentLayout : state.originalLayout;
        if (baseLayout == null) {
            return;
        }
        CharSequence source = state.originalSpanned instanceof Spanned
                ? state.originalSpanned
                : captureSpannedSource(drawable, baseLayout);
        buildAndApplyTranslatedLayout(drawable, state, baseLayout, source, state.translatedText);
    }

    private static boolean isMetadataText(String text) {
        if (text.startsWith("@")) return true;
        boolean hasLetter = false;
        for (int i = 0; i < text.length(); i++) {
            if (Character.isLetter(text.charAt(i))) {
                hasLetter = true;
                break;
            }
        }
        return !hasLetter;
    }

    /**
     * Returns true when text is predominantly written in the target language's non-Latin Unicode
     * script, so comments already in the user's language don't get a Translate button.
     * Latin-script target languages return false because script alone cannot distinguish them.
     */
    private static boolean isLikelyInTargetScript(String targetLang, String text) {
        Character.UnicodeScript primaryScript = targetScriptForLanguage(targetLang);
        if (primaryScript == null) {
            return false;
        }
        String base = targetLang.split("-")[0].toLowerCase(Locale.ROOT);
        boolean isJapanese = "ja".equals(base);
        boolean hasKana = false;

        int matching = 0;
        int otherLetters = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (!Character.isLetter(cp)) {
                continue;
            }
            Character.UnicodeScript script = Character.UnicodeScript.of(cp);
            if (isJapanese && (script == Character.UnicodeScript.HIRAGANA
                    || script == Character.UnicodeScript.KATAKANA)) {
                hasKana = true;
                matching++;
            } else if (script == primaryScript) {
                matching++;
            } else if (script != Character.UnicodeScript.COMMON && script != Character.UnicodeScript.INHERITED) {
                otherLetters++;
            }
        }
        if (isJapanese && !hasKana) {
            return false;
        }
        return matching > 0 && matching >= otherLetters;
    }

    @Nullable
    private static Character.UnicodeScript targetScriptForLanguage(String targetLang) {
        String base = targetLang.split("-")[0].toLowerCase(Locale.ROOT);
        return switch (base) {
            case "ru", "uk", "be", "kk", "ky", "mk", "bg", "sr", "tg", "mn" -> Character.UnicodeScript.CYRILLIC;
            case "ar", "fa", "ur", "ps", "ckb", "sd" -> Character.UnicodeScript.ARABIC;
            case "he", "iw", "yi" -> Character.UnicodeScript.HEBREW;
            case "el" -> Character.UnicodeScript.GREEK;
            case "ka" -> Character.UnicodeScript.GEORGIAN;
            case "hy" -> Character.UnicodeScript.ARMENIAN;
            case "th" -> Character.UnicodeScript.THAI;
            case "lo" -> Character.UnicodeScript.LAO;
            case "km" -> Character.UnicodeScript.KHMER;
            case "my" -> Character.UnicodeScript.MYANMAR;
            case "hi", "mr", "ne", "sa" -> Character.UnicodeScript.DEVANAGARI;
            case "bn", "as" -> Character.UnicodeScript.BENGALI;
            case "pa" -> Character.UnicodeScript.GURMUKHI;
            case "gu" -> Character.UnicodeScript.GUJARATI;
            case "or" -> Character.UnicodeScript.ORIYA;
            case "ta" -> Character.UnicodeScript.TAMIL;
            case "te" -> Character.UnicodeScript.TELUGU;
            case "kn" -> Character.UnicodeScript.KANNADA;
            case "ml" -> Character.UnicodeScript.MALAYALAM;
            case "si" -> Character.UnicodeScript.SINHALA;
            case "am", "ti" -> Character.UnicodeScript.ETHIOPIC;
            case "ko" -> Character.UnicodeScript.HANGUL;
            case "zh", "ja" -> Character.UnicodeScript.HAN;
            default -> null;
        };
    }

    private static void onButtonClicked(OverlayController controller, TextView button,
                                        TextDrawableInterface drawable, String original) {
        CommentTranslationState state = getOrCreateState(original, drawable);

        if (state.showingTranslation && state.originalLayout != null) {
            drawable.patch_setLayout(state.originalLayout);
            drawable.patch_setText(state.originalSpanned != null ? state.originalSpanned : state.originalText);
            if (drawable instanceof Drawable d) d.invalidateSelf();
            state.showingTranslation = false;
            button.setText(str("morphe_translate_comments_button"));
            controller.requestRescan();
            return;
        }

        if (state.translatedLayout != null && state.translatedSpanned != null && state.translatedText != null) {
            drawable.patch_setLayout(state.translatedLayout);
            drawable.patch_setText(state.translatedSpanned);
            if (drawable instanceof Drawable d) d.invalidateSelf();
            state.showingTranslation = true;
            button.setText(str("morphe_translate_comments_show_original"));
            controller.requestRescan();
            return;
        }

        String cached;
        synchronized (translatedCache) {
            cached = translatedCache.get(original);
        }
        if (cached != null) {
            applyTranslation(controller, button, drawable, state, cached);
            return;
        }

        if (state.loading) return;
        state.loading = true;
        final int requestId = state.requestId;
        final String targetLanguage = TextTranslator.resolveLanguage(Settings.TRANSLATE_LANGUAGE.get());
        button.setText(str("morphe_translate_comments_loading"));
        controller.requestRescan();

        Utils.runOnBackgroundThread(() -> {
            String translated = fetchTranslation(original, targetLanguage);
            if (translated != null && !translated.trim().isEmpty()) {
                synchronized (translatedCache) {
                    translatedCache.put(original, translated.trim());
                }
            }
            Utils.runOnMainThread(() -> {
                state.loading = false;
                if (state.requestId != requestId) {
                    return;
                }
                if (translated == null || translated.trim().isEmpty()) {
                    button.setText(str("morphe_translate_comments_button"));
                    Utils.showSnackbarShort(str("morphe_translate_comments_error"));
                    controller.requestRescan();
                    return;
                }
                applyTranslation(controller, button, drawable, state, translated.trim());
            });
        });
    }

    private static void applyTranslation(OverlayController controller, TextView button,
                                         TextDrawableInterface drawable, CommentTranslationState state,
                                         String translated) {
        Layout baseLayout = state.originalLayout != null
                ? state.originalLayout
                : drawable.patch_getLayout();
        if (baseLayout == null) {
            button.setText(str("morphe_translate_comments_button"));
            showResultDialog(button.getContext(), translated, state.originalText, Settings.COPY_COMMENTS.get());
            controller.requestRescan();
            return;
        }
        state.originalLayout = baseLayout;
        CharSequence source = state.originalSpanned instanceof Spanned
                ? state.originalSpanned
                : captureSpannedSource(drawable, baseLayout);
        state.originalSpanned = source;

        buildAndApplyTranslatedLayout(drawable, state, baseLayout, source, translated);
        state.showingTranslation = true;
        button.setText(str("morphe_translate_comments_show_original"));
        controller.requestRescan();
    }

    private static void buildAndApplyTranslatedLayout(TextDrawableInterface drawable,
                                                      CommentTranslationState state,
                                                      Layout baseLayout,
                                                      @Nullable CharSequence originalSource,
                                                      String translated) {
        TextPaint basePaint = new TextPaint(baseLayout.getPaint());
        SpannableString styledText = createTranslationText(originalSource, translated, basePaint);
        ensureVisibleTextPaint(styledText, basePaint);

        int width = Math.max(1, baseLayout.getWidth());
        int origLines = Math.max(1, baseLayout.getLineCount());
        int origHeight = Math.max(1, baseLayout.getHeight());
        float density = Utils.getContext().getResources().getDisplayMetrics().density;
        int maxHeight = origHeight + Math.round(4 * density);
        float baseTextSize = basePaint.getTextSize() > 1f ? basePaint.getTextSize() : 14f * density;
        float spacingAdd = baseLayout.getSpacingAdd();
        float spacingMult = baseLayout.getSpacingMultiplier();
        boolean includePad = baseLayout.getTopPadding() != 0 || baseLayout.getBottomPadding() != 0;
        Layout.Alignment alignment = baseLayout.getAlignment();

        // Try full size first with no truncation, then gently auto-fit font size so the full
        // translation fits inside the comment bounds without ellipsis or overlapping the toolbar.
        float[] scales = { 1.0f, 0.94f, 0.88f, 0.82f, 0.76f, 0.72f, 0.68f };
        Layout chosenLayout = null;
        float chosenScale = 1.0f;
        boolean truncated = false;

        for (float scale : scales) {
            TextPaint candidatePaint = scale == 1.0f ? basePaint : new TextPaint(basePaint);
            if (scale != 1.0f) {
                candidatePaint.setTextSize(baseTextSize * scale);
            }
            Layout candidate = StaticLayout.Builder.obtain(styledText, 0, styledText.length(), candidatePaint, width)
                    .setAlignment(alignment)
                    .setLineSpacing(spacingAdd * scale, spacingMult)
                    .setIncludePad(includePad)
                    .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
                    .build();
            chosenLayout = candidate;
            chosenScale = scale;
            if ((scale == 1.0f && candidate.getLineCount() <= origLines)
                    || candidate.getHeight() <= maxHeight) {
                break;
            }
        }

        if (chosenLayout != null && chosenLayout.getHeight() > maxHeight) {
            int fitLines = Math.max(1, chosenLayout.getLineCount());
            while (fitLines > 1 && chosenLayout.getLineBottom(fitLines - 1) > maxHeight) {
                fitLines--;
            }
            TextPaint minPaint = new TextPaint(basePaint);
            minPaint.setTextSize(baseTextSize * chosenScale);
            chosenLayout = StaticLayout.Builder.obtain(styledText, 0, styledText.length(), minPaint, width)
                    .setAlignment(alignment)
                    .setLineSpacing(spacingAdd * chosenScale, spacingMult)
                    .setIncludePad(includePad)
                    .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
                    .setMaxLines(fitLines)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .build();
            truncated = true;
        }

        state.translatedText = translated;
        state.translatedSpanned = styledText;
        state.translatedLayout = chosenLayout;
        state.truncated = truncated;

        drawable.patch_setLayout(chosenLayout);
        drawable.patch_setText(styledText);
        if (drawable instanceof Drawable d) d.invalidateSelf();

        final boolean hasSpans = styledText.getSpans(0, styledText.length(), CharacterStyle.class).length > 0;
        final int paintColor = basePaint.getColor();
        final float finalScale = chosenScale;
        final boolean finalTruncated = truncated;
        Logger.printDebug(() -> "TranslateComments applied: len=" + translated.length()
                + " origSpanned=" + (originalSource instanceof Spanned)
                + " copiedSpans=" + hasSpans
                + " paintColor=#" + Integer.toHexString(paintColor)
                + " w=" + width + " origLines=" + origLines
                + " scale=" + finalScale + " truncated=" + finalTruncated);
    }

    /**
     * Copies non-metric style spans (such as color) onto the translation and applies metric
     * spans (size, typeface, weight) directly to targetPaint so auto-fit scaling can adjust
     * font size cleanly without AbsoluteSizeSpan overriding it.
     */
    private static SpannableString createTranslationText(@Nullable CharSequence original,
                                                         String translation,
                                                         TextPaint targetPaint) {
        SpannableString text = new SpannableString(translation);
        if (!(original instanceof Spanned spanned) || translation.isEmpty()) {
            return text;
        }
        final int length = spanned.length();
        final int end = translation.length();
        boolean hasColor = false;
        boolean hasSize = false;
        for (CharacterStyle span : spanned.getSpans(0, length, CharacterStyle.class)) {
            if (isLinkOrImage(span) || spanned.getSpanStart(span) > 0 || spanned.getSpanEnd(span) < length) {
                continue;
            }
            if (span instanceof MetricAffectingSpan metricSpan) {
                metricSpan.updateMeasureState(targetPaint);
                hasSize = true;
            } else {
                text.setSpan(span, 0, end, Spanned.SPAN_INCLUSIVE_INCLUSIVE);
                hasColor |= span instanceof ForegroundColorSpan;
            }
        }
        if (!hasColor || !hasSize) {
            for (int i = 0; i < length; i++) {
                if (!Character.isLetter(spanned.charAt(i))) {
                    continue;
                }
                for (CharacterStyle span : spanned.getSpans(i, i + 1, CharacterStyle.class)) {
                    if (isLinkOrImage(span)) {
                        continue;
                    }
                    if (!hasColor && span instanceof ForegroundColorSpan) {
                        text.setSpan(span, 0, end, Spanned.SPAN_INCLUSIVE_INCLUSIVE);
                        hasColor = true;
                    } else if (!hasSize && span instanceof MetricAffectingSpan metricSpan) {
                        metricSpan.updateMeasureState(targetPaint);
                        hasSize = true;
                    }
                }
                if (hasColor && hasSize) {
                    break;
                }
            }
        }
        return text;
    }

    private static void ensureVisibleTextPaint(SpannableString text, TextPaint paint) {
        boolean hasColorSpan = text.getSpans(0, text.length(), ForegroundColorSpan.class).length > 0;
        if (!hasColorSpan) {
            int color = paint.getColor();
            int alpha = Color.alpha(color);
            double luminance = (0.299 * Color.red(color)
                    + 0.587 * Color.green(color)
                    + 0.114 * Color.blue(color)) / 255.0;
            boolean dark = Utils.isDarkModeEnabled();
            if (alpha < 128 || (dark && luminance < 0.25) || (!dark && luminance > 0.75)) {
                paint.setColor(dark ? Color.parseColor("#F1F1F1") : Color.parseColor("#0F0F0F"));
            }
        }
    }

    private static boolean isLinkOrImage(Object span) {
        return span instanceof ClickableSpan || span instanceof ReplacementSpan;
    }

    @Nullable
    private static String fetchTranslation(String original, String targetLanguage) {
        try {
            String deeplKey = Settings.TRANSLATE_DEEPL_API_KEY.get().trim();
            boolean useDeepL = Settings.TRANSLATE_PROVIDER.get().name().equals("DEEPL") && !deeplKey.isEmpty();
            if (useDeepL) {
                List<String> result = DeepLClient.translate(List.of(original), targetLanguage, deeplKey);
                return result.isEmpty() ? null : result.get(0);
            }
            List<TextTranslator.Translation> result;
            try {
                result = TextTranslator.translateTexts(List.of(original), targetLanguage);
            } catch (Exception webEx) {
                Logger.printDebug(() -> "Website comment translation failed, falling back to gtx", webEx);
                result = TextTranslator.translateTextsWithGtx(List.of(original), targetLanguage);
            }
            return result.isEmpty() ? null : result.get(0).text();
        } catch (Exception ex) {
            Logger.printException(() -> "Comment translation failure", ex);
            return null;
        }
    }

    /**
     * Long-press fallback invoked by {@link CopyTextPatch}.
     */
    public static void translateAndShow(Context context, String original, boolean showCopyOriginal) {
        if (original == null || original.trim().isEmpty()) {
            return;
        }
        final String trimmed = original.trim();
        final String targetLanguage = TextTranslator.resolveLanguage(Settings.TRANSLATE_LANGUAGE.get());

        Utils.showSnackbarShort(str("morphe_translate_comments_loading"));
        Utils.runOnBackgroundThread(() -> {
            String translatedText = fetchTranslation(trimmed, targetLanguage);
            Utils.runOnMainThread(() -> {
                if (translatedText == null || translatedText.trim().isEmpty()) {
                    Utils.showSnackbarShort(str("morphe_translate_comments_error"));
                    return;
                }
                showResultDialog(context, translatedText.trim(), trimmed, showCopyOriginal);
            });
        });
    }

    private static void showResultDialog(Context context, String translated, String original,
                                         boolean showCopyOriginal) {
        try {
            String message = translated + "\n\n—\n" + original;
            CustomDialog.Builder builder = new CustomDialog.Builder(context)
                    .setTitle(str("morphe_translate_comments_dialog_title"))
                    .setMessage(message)
                    .setMessageSelectable()
                    .setOkButton(str("morphe_translate_comments_copy_translation"), () -> {
                        Utils.setClipboard(translated);
                        Utils.showSnackbarShort(str("morphe_translate_comments_copied"));
                    })
                    .setCancelButton();

            if (showCopyOriginal) {
                builder.setNeutralButton(str("morphe_translate_comments_copy_original"), () -> {
                    Utils.setClipboard(original);
                    Utils.showSnackbarShort(str("morphe_copy_comments_success"));
                });
            }

            builder.show();
        } catch (Exception ex) {
            Logger.printException(() -> "showResultDialog failure", ex);
        }
    }
}
