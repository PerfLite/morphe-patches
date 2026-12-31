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
import android.text.StaticLayout;
import android.text.TextDirectionHeuristics;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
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
 * Also supports long-press fallback via {@link CopyTextPatch}.
 */
@SuppressWarnings("unused")
public final class TranslateCommentsPatch {

    private static final boolean ENABLED = isPatchIncluded() && Settings.TRANSLATE_COMMENTS.get();
    private static final String BUTTON_TAG = "morphe_inline_translate_comment_btn";
    private static final String STATE_TAG = "morphe_inline_translate_comment_state";
    private static final String LISTENER_TAG = "morphe_inline_translate_listener";
    private static final int MAX_TRACKED_COMMENTS = 300;
    private static final int MIN_COMMENT_TEXT_LENGTH = 4;
    private static final long SCAN_THROTTLE_MS = 180L;

    private static final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static final AtomicInteger nextRequestId = new AtomicInteger(1);
    private static final AtomicInteger debugLogCount = new AtomicInteger(0);

    @GuardedBy("itself")
    private static final Map<String, String> foreignCommentTexts =
            Utils.createSizeRestrictedMap(MAX_TRACKED_COMMENTS, true);

    @GuardedBy("itself")
    private static final Map<String, String> translatedCache =
            Utils.createSizeRestrictedMap(MAX_TRACKED_COMMENTS, true);

    private static final Map<ViewGroup, Boolean> attachedLithoViews = new WeakHashMap<>();
    private static WeakReference<View> watchedDecorRef = new WeakReference<>(null);
    private static volatile boolean scanScheduled;

    private static final class CommentState {
        int requestId;
        String originalText = "";
        @Nullable
        String translatedText;
        boolean showingTranslation;
        @Nullable
        TextDrawableInterface drawable;
        @Nullable
        Layout originalLayout;
        @Nullable
        Layout translatedLayout;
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
            if (debugLogCount.incrementAndGet() <= 10) {
                final String sample = trimmed.length() > 40 ? trimmed.substring(0, 40) + "..." : trimmed;
                Logger.printDebug(() -> "TranslateComments tracked Litho comment: " + sample);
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
        // Comment text sits inside nested ContainerType nodes ending with TextType|.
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
        decor.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                synchronized (foreignCommentTexts) {
                    if (foreignCommentTexts.isEmpty()) return;
                }
                scheduleScan();
            }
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

        List<View> stack = new ArrayList<>();
        stack.add(root);
        while (!stack.isEmpty()) {
            View v = stack.remove(stack.size() - 1);
            if (!v.isShown() || v.getWidth() <= 0 || v.getHeight() <= 0 || BUTTON_TAG.equals(v.getTag())) {
                continue;
            }
            if (v instanceof ViewGroup group && LithoHostsPatch.isLithoHost(group)
                    && group instanceof ComponentHostInterface host) {
                processLithoHost(group, host);
            }
            if (v instanceof ViewGroup group) {
                for (int i = 0, count = group.getChildCount(); i < count; i++) {
                    stack.add(group.getChildAt(i));
                }
            }
        }
    }

    private static void processLithoHost(ViewGroup hostGroup, ComponentHostInterface host) {
        List<Object> contents = host.patch_getMountedContents();
        if (contents == null || contents.isEmpty()) return;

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
            if (tracked && (matchedText == null || t.length() > matchedText.length())) {
                matchedText = t;
                matchedDrawable = td;
            }
        }

        if (matchedDrawable == null || matchedText == null || hasNativeTranslate) {
            return;
        }

        // Attach our button to the outer comment ComponentHost (clickable card holding toolbar too).
        ViewGroup anchor = findCommentCardAnchor(hostGroup);
        if (anchor == null || anchor.getWidth() <= 0 || anchor.getHeight() <= 0) {
            return;
        }
        // Double-check the whole comment card doesn't already contain YouTube's native translate button.
        if (containsNativeTranslateLink(anchor)) {
            hideButton(anchor);
            return;
        }

        TextView button = getOrCreateButton(anchor);
        CommentState state = getOrCreateState(button);

        if (!matchedText.equals(state.originalText) || state.drawable != matchedDrawable) {
            state.requestId = nextRequestId.incrementAndGet();
            state.originalText = matchedText;
            state.translatedText = null;
            state.showingTranslation = false;
            state.drawable = matchedDrawable;
            state.originalLayout = matchedDrawable.patch_getLayout();
            state.translatedLayout = null;
        }

        button.setText(state.showingTranslation
                ? str("morphe_translate_comments_show_original")
                : str("morphe_translate_comments_button"));
        button.setTextColor(Utils.isDarkModeEnabled()
                ? Color.parseColor("#AAAAAA")
                : Color.parseColor("#606060"));
        button.setVisibility(View.VISIBLE);
        positionButtonBottomRight(anchor, button);

        if (debugLogCount.get() <= 15) {
            final int aw = anchor.getWidth();
            final int ah = anchor.getHeight();
            Logger.printDebug(() -> "TranslateComments attached button on anchor " + aw + "x" + ah);
            debugLogCount.incrementAndGet();
        }
    }

    @Nullable
    private static ViewGroup findCommentCardAnchor(ViewGroup textHost) {
        // Text host is usually inside the comment card ComponentHost (which is directly inside the LithoView).
        ViewParent p1 = textHost.getParent();
        if (p1 instanceof ViewGroup g1 && g1.getHeight() >= textHost.getHeight()) {
            return g1;
        }
        return textHost;
    }

    private static boolean containsNativeTranslateLink(ViewGroup card) {
        List<View> stack = new ArrayList<>();
        stack.add(card);
        while (!stack.isEmpty()) {
            View v = stack.remove(stack.size() - 1);
            if (BUTTON_TAG.equals(v.getTag())) continue;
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

    private static TextView getOrCreateButton(ViewGroup anchor) {
        View existing = anchor.findViewWithTag(BUTTON_TAG);
        if (existing instanceof TextView tv) {
            return tv;
        }
        Context context = anchor.getContext();
        float density = context.getResources().getDisplayMetrics().density;
        TextView tv = new TextView(context);
        tv.setTag(BUTTON_TAG);
        tv.setTag(R_ID_STATE(), new CommentState());
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        int padH = Math.round(10 * density);
        int padV = Math.round(6 * density);
        tv.setPadding(padH, padV, padH, padV);
        tv.setSingleLine(true);
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setOnClickListener(v -> onButtonClicked(tv));
        anchor.addView(tv);
        return tv;
    }

    private static int R_ID_STATE() {
        return STATE_TAG.hashCode() | 0x01000000;
    }

    private static CommentState getOrCreateState(TextView button) {
        Object tag = button.getTag(R_ID_STATE());
        if (tag instanceof CommentState state) {
            return state;
        }
        CommentState state = new CommentState();
        button.setTag(R_ID_STATE(), state);
        return state;
    }

    private static void hideButton(ViewGroup anchor) {
        View existing = anchor.findViewWithTag(BUTTON_TAG);
        if (existing != null) {
            existing.setVisibility(View.GONE);
        }
    }

    private static void positionButtonBottomRight(ViewGroup anchor, TextView button) {
        float density = anchor.getResources().getDisplayMetrics().density;
        int w = anchor.getWidth();
        int h = anchor.getHeight();
        if (w <= 0 || h <= 0) return;
        button.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.AT_MOST));
        int bw = button.getMeasuredWidth();
        int bh = button.getMeasuredHeight();
        int marginRight = Math.round(14 * density);
        int marginBottom = Math.round(10 * density);
        int left = Math.max(0, w - bw - marginRight);
        int top = Math.max(0, h - bh - marginBottom);
        button.layout(left, top, left + bw, top + bh);
        button.bringToFront();
    }

    private static void onButtonClicked(TextView button) {
        CommentState state = getOrCreateState(button);
        if (state.drawable == null || state.originalText.isEmpty()) {
            return;
        }

        if (state.showingTranslation && state.originalLayout != null) {
            state.drawable.patch_setLayout(state.originalLayout);
            state.drawable.patch_setText(state.originalText);
            if (state.drawable instanceof Drawable d) d.invalidateSelf();
            state.showingTranslation = false;
            button.setText(str("morphe_translate_comments_button"));
            if (button.getParent() instanceof ViewGroup parent) {
                positionButtonBottomRight(parent, button);
            }
            return;
        }

        if (state.translatedLayout != null && state.translatedText != null) {
            state.drawable.patch_setLayout(state.translatedLayout);
            state.drawable.patch_setText(state.translatedText);
            if (state.drawable instanceof Drawable d) d.invalidateSelf();
            state.showingTranslation = true;
            button.setText(str("morphe_translate_comments_show_original"));
            if (button.getParent() instanceof ViewGroup parent) {
                positionButtonBottomRight(parent, button);
            }
            return;
        }

        String cached;
        synchronized (translatedCache) {
            cached = translatedCache.get(state.originalText);
        }
        if (cached != null) {
            applyTranslationToDrawable(button, state, cached);
            return;
        }

        final int requestId = state.requestId;
        final String original = state.originalText;
        final String targetLanguage = TextTranslator.resolveLanguage(Settings.TRANSLATE_LANGUAGE.get());
        button.setText(str("morphe_translate_comments_loading"));
        if (button.getParent() instanceof ViewGroup parent) {
            positionButtonBottomRight(parent, button);
        }

        Utils.runOnBackgroundThread(() -> {
            String translated = fetchTranslation(original, targetLanguage);
            if (translated != null && !translated.trim().isEmpty()) {
                synchronized (translatedCache) {
                    translatedCache.put(original, translated.trim());
                }
            }
            Utils.runOnMainThread(() -> {
                if (state.requestId != requestId || state.drawable == null) {
                    return;
                }
                if (translated == null || translated.trim().isEmpty()) {
                    button.setText(str("morphe_translate_comments_button"));
                    if (button.getParent() instanceof ViewGroup parent) {
                        positionButtonBottomRight(parent, button);
                    }
                    Utils.showSnackbarShort(str("morphe_translate_comments_error"));
                    return;
                }
                applyTranslationToDrawable(button, state, translated.trim());
            });
        });
    }

    private static void applyTranslationToDrawable(TextView button, CommentState state, String translated) {
        if (state.drawable == null) return;
        Layout baseLayout = state.originalLayout != null
                ? state.originalLayout
                : state.drawable.patch_getLayout();
        if (baseLayout == null) {
            button.setText(str("morphe_translate_comments_button"));
            if (button.getParent() instanceof ViewGroup parent) {
                positionButtonBottomRight(parent, button);
            }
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

        state.drawable.patch_setLayout(state.translatedLayout);
        state.drawable.patch_setText(translated);
        if (state.drawable instanceof Drawable d) d.invalidateSelf();
        state.showingTranslation = true;
        button.setText(str("morphe_translate_comments_show_original"));
        if (button.getParent() instanceof ViewGroup parent) {
            positionButtonBottomRight(parent, button);
        }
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
