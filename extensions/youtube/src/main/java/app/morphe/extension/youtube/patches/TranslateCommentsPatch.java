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
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextDirectionHeuristics;
import android.util.TypedValue;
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
 * the comment text in place and toggles back to the original.
 * Buttons are hosted in a transparent overlay attached to the parent of the comments
 * RecyclerView (never inside LithoView/ComponentHost, which forbids manual addView).
 * Also supports long-press fallback via {@link CopyTextPatch}.
 */
@SuppressWarnings("unused")
public final class TranslateCommentsPatch {

    private static final boolean ENABLED = isPatchIncluded() && Settings.TRANSLATE_COMMENTS.get();
    private static final String OVERLAY_TAG = "morphe_inline_translate_overlay";
    private static final String BUTTON_TAG = "morphe_inline_translate_comment_btn";
    private static final int MAX_TRACKED_COMMENTS = 300;
    private static final int MIN_COMMENT_TEXT_LENGTH = 4;
    private static final long SCAN_THROTTLE_MS = 32L;

    private static final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static final AtomicInteger nextRequestId = new AtomicInteger(1);
    private static final AtomicInteger debugLogCount = new AtomicInteger(0);

    @GuardedBy("itself")
    private static final Map<String, String> foreignCommentTexts =
            Utils.createSizeRestrictedMap(MAX_TRACKED_COMMENTS, true);

    @GuardedBy("itself")
    private static final Map<String, String> translatedCache =
            Utils.createSizeRestrictedMap(MAX_TRACKED_COMMENTS, true);

    /** Per-comment cached translation state keyed by original text. */
    private static final Map<String, CommentTranslationState> commentStates =
            new java.util.LinkedHashMap<>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Entry<String, CommentTranslationState> eldest) {
                    return size() > MAX_TRACKED_COMMENTS;
                }
            };

    private static final Map<ViewGroup, Boolean> attachedOverlays = new WeakHashMap<>();
    private static WeakReference<View> watchedDecorRef = new WeakReference<>(null);
    private static volatile boolean scanScheduled;

    private static final int[] tmpAnchorLoc = new int[2];
    private static final int[] tmpOverlayLoc = new int[2];

    private static final class CommentTranslationState {
        int requestId;
        String originalText = "";
        @Nullable
        String translatedText;
        boolean loading;
        boolean showingTranslation;
        @Nullable
        Layout originalLayout;
        @Nullable
        Layout translatedLayout;
    }

    private static final class VisibleComment {
        final ViewGroup anchor;
        final ViewGroup overlayHost;
        final String text;
        final TextDrawableInterface drawable;

        VisibleComment(ViewGroup anchor, ViewGroup overlayHost, String text, TextDrawableInterface drawable) {
            this.anchor = anchor;
            this.overlayHost = overlayHost;
            this.text = text;
            this.drawable = drawable;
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
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (isMetadataText(lower, trimmed)) {
                return text;
            }
            String targetLang = TextTranslator.resolveLanguage(Settings.TRANSLATE_LANGUAGE.get());
            if (isLikelyInTargetScript(targetLang, trimmed)) {
                return text;
            }

            synchronized (foreignCommentTexts) {
                foreignCommentTexts.put(trimmed, trimmed);
            }
            scheduleScan();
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

    private static void scheduleScan() {
        if (scanScheduled) return;
        scanScheduled = true;
        mainHandler.postDelayed(() -> {
            scanScheduled = false;
            try {
                attachDecorListenerIfNeeded();
                scanVisibleComments();
            } catch (Exception ex) {
                Logger.printDebug(() -> "TranslateComments scan failure", ex);
            }
        }, SCAN_THROTTLE_MS);
    }

    private static void attachDecorListenerIfNeeded() {
        Activity activity = Utils.getActivity();
        if (activity == null || activity.getWindow() == null) return;
        View decor = activity.getWindow().getDecorView();
        if (decor == null || watchedDecorRef.get() == decor) return;
        watchedDecorRef = new WeakReference<>(decor);
        decor.getViewTreeObserver().addOnScrollChangedListener(() -> {
            synchronized (foreignCommentTexts) {
                if (foreignCommentTexts.isEmpty()) return;
            }
            scheduleScan();
        });
        decor.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            synchronized (foreignCommentTexts) {
                if (foreignCommentTexts.isEmpty()) return;
            }
            scheduleScan();
        });
    }

    private static void scanVisibleComments() {
        synchronized (foreignCommentTexts) {
            if (foreignCommentTexts.isEmpty()) return;
        }
        Activity activity = Utils.getActivity();
        if (activity == null || activity.getWindow() == null) return;
        View decor = activity.getWindow().getDecorView();
        if (!(decor instanceof ViewGroup root)) return;

        // Collect all currently visible foreign comments grouped by overlay host.
        Map<ViewGroup, List<VisibleComment>> byHost = new WeakHashMap<>();
        List<View> stack = new ArrayList<>();
        stack.add(root);
        while (!stack.isEmpty()) {
            View v = stack.remove(stack.size() - 1);
            if (!v.isShown() || v.getWidth() <= 0 || v.getHeight() <= 0
                    || OVERLAY_TAG.equals(v.getTag()) || BUTTON_TAG.equals(v.getTag())) {
                continue;
            }
            if (v instanceof ViewGroup group && LithoHostsPatch.isLithoHost(group)
                    && group instanceof ComponentHostInterface host) {
                VisibleComment vc = matchCommentHost(group, host);
                if (vc != null) {
                    byHost.computeIfAbsent(vc.overlayHost, k -> new ArrayList<>()).add(vc);
                }
            }
            if (v instanceof ViewGroup group) {
                for (int i = 0, count = group.getChildCount(); i < count; i++) {
                    stack.add(group.getChildAt(i));
                }
            }
        }

        // Hide all buttons on previously attached overlays that have no visible foreign comments.
        for (ViewGroup host : new ArrayList<>(attachedOverlays.keySet())) {
            FrameLayout overlay = findOverlay(host);
            if (overlay == null) continue;
            List<VisibleComment> comments = byHost.get(host);
            if (comments == null || comments.isEmpty()) {
                for (int i = 0, count = overlay.getChildCount(); i < count; i++) {
                    overlay.getChildAt(i).setVisibility(View.GONE);
                }
            }
        }

        // Sync pooled buttons per overlay host.
        for (Map.Entry<ViewGroup, List<VisibleComment>> entry : byHost.entrySet()) {
            ViewGroup host = entry.getKey();
            List<VisibleComment> comments = entry.getValue();
            FrameLayout overlay = getOrCreateOverlay(host);
            overlay.getLocationInWindow(tmpOverlayLoc);
            int overlayW = overlay.getWidth();
            int overlayH = overlay.getHeight();
            if (overlayW <= 0 || overlayH <= 0) {
                continue;
            }
            float density = host.getResources().getDisplayMetrics().density;
            int marginRight = Math.round(14 * density);
            int marginBottom = Math.round(10 * density);
            boolean dark = Utils.isDarkModeEnabled();
            int textColor = dark ? Color.parseColor("#AAAAAA") : Color.parseColor("#606060");

            int used = 0;
            for (VisibleComment vc : comments) {
                vc.anchor.getLocationInWindow(tmpAnchorLoc);
                int anchorLeft = tmpAnchorLoc[0] - tmpOverlayLoc[0];
                int anchorTop = tmpAnchorLoc[1] - tmpOverlayLoc[1];
                int anchorRight = anchorLeft + vc.anchor.getWidth();
                int anchorBottom = anchorTop + vc.anchor.getHeight();
                if (anchorBottom <= 0 || anchorTop >= overlayH) {
                    continue;
                }

                CommentTranslationState state = getOrCreateState(vc.text, vc.drawable);
                if (state.showingTranslation && state.translatedLayout != null && state.translatedText != null) {
                    if (vc.drawable.patch_getLayout() != state.translatedLayout) {
                        vc.drawable.patch_setLayout(state.translatedLayout);
                        vc.drawable.patch_setText(state.translatedText);
                        if (vc.drawable instanceof Drawable d) d.invalidateSelf();
                    }
                }

                TextView button = getOrCreatePooledButton(overlay, used++);
                button.setText(state.loading
                        ? str("morphe_translate_comments_loading")
                        : (state.showingTranslation
                                ? str("morphe_translate_comments_show_original")
                                : str("morphe_translate_comments_button")));
                button.setTextColor(textColor);
                button.setOnClickListener(v -> onButtonClicked(button, vc.drawable, vc.text));
                button.setVisibility(View.VISIBLE);

                button.measure(
                        View.MeasureSpec.makeMeasureSpec(overlayW, View.MeasureSpec.AT_MOST),
                        View.MeasureSpec.makeMeasureSpec(overlayH, View.MeasureSpec.AT_MOST));
                int bw = button.getMeasuredWidth();
                int bh = button.getMeasuredHeight();
                int left = Math.max(0, Math.min(overlayW - bw, anchorRight - bw - marginRight));
                int top = anchorBottom - bh - marginBottom;
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) button.getLayoutParams();
                if (lp.leftMargin != left || lp.topMargin != top) {
                    lp.leftMargin = left;
                    lp.topMargin = top;
                    button.setLayoutParams(lp);
                }
            }
            for (int i = used, count = overlay.getChildCount(); i < count; i++) {
                overlay.getChildAt(i).setVisibility(View.GONE);
            }
            overlay.bringToFront();

            if (debugLogCount.incrementAndGet() <= 5) {
                final int shown = used;
                Logger.printDebug(() -> "TranslateComments overlay updated: " + shown + " buttons on " + host.getClass().getSimpleName());
            }
        }
    }

    @Nullable
    private static VisibleComment matchCommentHost(ViewGroup hostGroup, ComponentHostInterface host) {
        List<Object> contents = host.patch_getMountedContents();
        if (contents == null || contents.isEmpty()) return null;

        TextDrawableInterface matchedDrawable = null;
        String matchedText = null;
        boolean hasNativeTranslate = false;

        for (Object item : contents) {
            if (!(item instanceof TextDrawableInterface td)) continue;
            CharSequence cs = td.patch_getText();
            if (cs == null) continue;
            String t = cs.toString().replace("\uFEFF", "").trim();
            if (t.isEmpty()) continue;

            String lower = t.toLowerCase(Locale.ROOT);
            if (lower.startsWith("перевести на ") || lower.startsWith("translate to ")
                    || lower.equals("показать оригинал") || lower.equals("see original")) {
                hasNativeTranslate = true;
                break;
            }
            boolean tracked;
            synchronized (foreignCommentTexts) {
                tracked = foreignCommentTexts.containsKey(t);
            }
            if (!tracked) {
                // Also recognize already-translated comments so the button stays as "Show original".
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

        if (matchedDrawable == null || matchedText == null || hasNativeTranslate) {
            return null;
        }

        ViewGroup anchor = hostGroup.getParent() instanceof ViewGroup p && p.getHeight() >= hostGroup.getHeight()
                ? p
                : hostGroup;
        if (containsNativeTranslateLink(anchor)) {
            return null;
        }

        ViewGroup overlayHost = findSafeOverlayHost(anchor);
        if (overlayHost == null) {
            return null;
        }
        return new VisibleComment(anchor, overlayHost, matchedText, matchedDrawable);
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
     * Walks up from a LithoView/ComponentHost to find the nearest safe non-Litho ViewGroup
     * above the comments RecyclerView (e.g. a FrameLayout wrapper).
     */
    @Nullable
    private static ViewGroup findSafeOverlayHost(View view) {
        ViewParent current = view.getParent();
        boolean passedRecycler = false;
        while (current instanceof ViewGroup group) {
            String className = group.getClass().getName();
            if (className.contains("RecyclerView")) {
                passedRecycler = true;
            } else if (passedRecycler && isSafeContainer(group)) {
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

    @Nullable
    private static FrameLayout findOverlay(ViewGroup host) {
        View v = host.findViewWithTag(OVERLAY_TAG);
        return v instanceof FrameLayout fl ? fl : null;
    }

    private static FrameLayout getOrCreateOverlay(ViewGroup host) {
        FrameLayout existing = findOverlay(host);
        if (existing != null) {
            return existing;
        }
        FrameLayout overlay = new FrameLayout(host.getContext());
        overlay.setTag(OVERLAY_TAG);
        overlay.setClipChildren(true);
        overlay.setClipToPadding(true);
        overlay.setClickable(false);
        overlay.setFocusable(false);
        host.addView(overlay, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        attachedOverlays.put(host, Boolean.TRUE);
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
        overlay.addView(tv, lp);
        return tv;
    }

    private static CommentTranslationState getOrCreateState(String originalText, TextDrawableInterface drawable) {
        CommentTranslationState state = commentStates.get(originalText);
        if (state == null) {
            state = new CommentTranslationState();
            state.requestId = nextRequestId.incrementAndGet();
            state.originalText = originalText;
            state.originalLayout = drawable.patch_getLayout();
            commentStates.put(originalText, state);
        } else if (state.originalLayout == null && !state.showingTranslation) {
            state.originalLayout = drawable.patch_getLayout();
        }
        return state;
    }

    private static boolean containsNativeTranslateLink(ViewGroup card) {
        List<View> stack = new ArrayList<>();
        stack.add(card);
        while (!stack.isEmpty()) {
            View v = stack.remove(stack.size() - 1);
            if (v instanceof ComponentHostInterface host) {
                List<Object> contents = host.patch_getMountedContents();
                if (contents != null) {
                    for (Object item : contents) {
                        if (item instanceof TextDrawableInterface td) {
                            CharSequence cs = td.patch_getText();
                            if (cs == null) continue;
                            String lower = cs.toString().trim().toLowerCase(Locale.ROOT);
                            if (lower.startsWith("перевести на ") || lower.startsWith("translate to ")
                                    || lower.equals("показать оригинал") || lower.equals("see original")) {
                                return true;
                            }
                        }
                    }
                }
            }
            if (v instanceof ViewGroup g) {
                for (int i = 0, count = g.getChildCount(); i < count; i++) {
                    stack.add(g.getChildAt(i));
                }
            }
        }
        return false;
    }

    private static boolean isMetadataText(String lower, String text) {
        if (text.startsWith("@")) return true;
        if (lower.equals("ответить") || lower.equals("reply")
                || lower.equals("читать дальше") || lower.equals("read more")
                || lower.equals("свернуть") || lower.equals("show less")
                || lower.startsWith("перевести на ") || lower.startsWith("translate to ")
                || lower.equals("показать оригинал") || lower.equals("see original")
                || lower.endsWith(" ответ") || lower.endsWith(" ответа") || lower.endsWith(" ответов")
                || lower.endsWith(" reply") || lower.endsWith(" replies")) {
            return true;
        }
        boolean hasLetter = false;
        for (int i = 0; i < text.length(); i++) {
            if (Character.isLetter(text.charAt(i))) {
                hasLetter = true;
                break;
            }
        }
        return !hasLetter;
    }

    private static boolean isLikelyInTargetScript(String targetLang, String text) {
        String base = targetLang.split("-")[0].toLowerCase(Locale.ROOT);
        boolean isCyrillicTarget = "ru".equals(base) || "uk".equals(base) || "be".equals(base)
                || "kk".equals(base) || "bg".equals(base) || "sr".equals(base) || "mk".equals(base);
        if (!isCyrillicTarget) return false;

        int cyrillic = 0;
        int latin = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.UnicodeBlock.of(c) == Character.UnicodeBlock.CYRILLIC) {
                cyrillic++;
            } else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                latin++;
            }
        }
        return cyrillic > 0 && cyrillic >= latin;
    }

    private static void onButtonClicked(TextView button, TextDrawableInterface drawable, String original) {
        CommentTranslationState state = getOrCreateState(original, drawable);

        if (state.showingTranslation && state.originalLayout != null) {
            drawable.patch_setLayout(state.originalLayout);
            drawable.patch_setText(state.originalText);
            if (drawable instanceof Drawable d) d.invalidateSelf();
            state.showingTranslation = false;
            button.setText(str("morphe_translate_comments_button"));
            scheduleScan();
            return;
        }

        if (state.translatedLayout != null && state.translatedText != null) {
            drawable.patch_setLayout(state.translatedLayout);
            drawable.patch_setText(state.translatedText);
            if (drawable instanceof Drawable d) d.invalidateSelf();
            state.showingTranslation = true;
            button.setText(str("morphe_translate_comments_show_original"));
            scheduleScan();
            return;
        }

        String cached;
        synchronized (translatedCache) {
            cached = translatedCache.get(original);
        }
        if (cached != null) {
            applyTranslation(button, drawable, state, cached);
            return;
        }

        if (state.loading) return;
        state.loading = true;
        final int requestId = state.requestId;
        final String targetLanguage = TextTranslator.resolveLanguage(Settings.TRANSLATE_LANGUAGE.get());
        button.setText(str("morphe_translate_comments_loading"));
        scheduleScan();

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
                    scheduleScan();
                    return;
                }
                applyTranslation(button, drawable, state, translated.trim());
            });
        });
    }

    private static void applyTranslation(TextView button, TextDrawableInterface drawable,
                                         CommentTranslationState state, String translated) {
        Layout baseLayout = state.originalLayout != null
                ? state.originalLayout
                : drawable.patch_getLayout();
        if (baseLayout == null) {
            button.setText(str("morphe_translate_comments_button"));
            showResultDialog(button.getContext(), translated, state.originalText, Settings.COPY_COMMENTS.get());
            return;
        }
        state.originalLayout = baseLayout;
        state.translatedText = translated;
        state.translatedLayout = StaticLayout.Builder.obtain(
                        translated, 0, translated.length(),
                        baseLayout.getPaint(), Math.max(1, baseLayout.getWidth()))
                .setAlignment(baseLayout.getAlignment())
                .setLineSpacing(baseLayout.getSpacingAdd(), baseLayout.getSpacingMultiplier())
                .setIncludePad(baseLayout.getTopPadding() != 0 || baseLayout.getBottomPadding() != 0)
                .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
                .build();

        drawable.patch_setLayout(state.translatedLayout);
        drawable.patch_setText(translated);
        if (drawable instanceof Drawable d) d.invalidateSelf();
        state.showingTranslation = true;
        button.setText(str("morphe_translate_comments_show_original"));
        scheduleScan();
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
