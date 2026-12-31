/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches;

import static app.morphe.extension.shared.StringRef.str;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextDirectionHeuristics;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.patches.ElementHostsPatch;
import app.morphe.extension.shared.patches.RenderNextElementsPatch;
import app.morphe.extension.shared.translation.DeepLClient;
import app.morphe.extension.shared.translation.TextTranslator;
import app.morphe.extension.shared.ui.CustomDialog;
import app.morphe.extension.youtube.settings.Settings;

/**
 * Adds a native-style inline "Translate" button on YouTube comments (RenderNext) that
 * translates the comment text in place and toggles back to the original.
 * Also supports long-press comment translation via {@link CopyTextPatch}.
 */
@SuppressWarnings("unused")
public final class TranslateCommentsPatch {

    private static final boolean ENABLED = isPatchIncluded() && Settings.TRANSLATE_COMMENTS.get();
    private static final String BUTTON_TAG = "morphe_inline_translate_comment_btn";
    private static final String STATE_TAG = "morphe_inline_translate_comment_state";
    private static final String LAYOUT_TAG = "morphe_inline_translate_comment_layout";
    private static final int MIN_COMMENT_TEXT_LENGTH = 4;
    private static final AtomicInteger nextRequestId = new AtomicInteger(1);
    private static final AtomicInteger debugSeenCount = new AtomicInteger(0);

    private static final class CommentState {
        int requestId;
        String originalText = "";
        @Nullable
        String translatedText;
        boolean showingTranslation;
        @Nullable
        Layout originalLayout;
        @Nullable
        Layout translatedLayout;
        @Nullable
        Object unit;
        @Nullable
        View textViewHost;
    }

    static {
        if (ENABLED) {
            RenderNextElementsPatch.addOnRootViewAttachedListener(TranslateCommentsPatch::onRenderNextRootAttached);
            Logger.printDebug(() -> "TranslateCommentsPatch initialized (RenderNext listener registered)");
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

    private static void onRenderNextRootAttached(View rootView) {
        if (!ENABLED || !(rootView instanceof ViewGroup rootGroup)) {
            return;
        }
        // Register a layout listener once so recycled comment cards update once Yoga finishes measuring.
        if (rootGroup.getTag(R_ID_LAYOUT()) == null) {
            rootGroup.setTag(R_ID_LAYOUT(), Boolean.TRUE);
            rootGroup.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                if (v instanceof ViewGroup vg && vg.getWidth() > 0 && vg.getHeight() > 0) {
                    try {
                        attachOrUpdateButton(vg);
                    } catch (Exception ex) {
                        Logger.printDebug(() -> "Inline comment translate layout failure", ex);
                    }
                }
            });
        }
        rootGroup.post(() -> {
            try {
                attachOrUpdateButton(rootGroup);
            } catch (Exception ex) {
                Logger.printDebug(() -> "Inline comment translate post failure", ex);
            }
        });
    }

    private static boolean isCommentIdentifier(@Nullable String identifier) {
        if (identifier == null) return false;
        String lower = identifier.toLowerCase(Locale.ROOT);
        if (!lower.contains("comment")) return false;
        return !lower.contains("composer")
                && !lower.contains("header")
                && !lower.contains("sort")
                && !lower.contains("teaser")
                && !lower.contains("count")
                && !lower.contains("banner")
                && !lower.contains("dialog");
    }

    private static void attachOrUpdateButton(ViewGroup rootGroup) {
        if (!rootGroup.isAttachedToWindow() || rootGroup.getWidth() <= 0 || rootGroup.getHeight() <= 0) {
            return;
        }
        byte[] element = RenderNextElementsPatch.getRootViewElement(rootGroup);
        if (element == null) {
            hideButton(rootGroup);
            return;
        }
        String identifier = RenderNextElementsPatch.findElementIdentifier(element);
        if (identifier != null && identifier.toLowerCase(Locale.ROOT).contains("comment")
                && debugSeenCount.incrementAndGet() <= 15) {
            Logger.printDebug(() -> "TranslateComments seen element: " + identifier
                    + " size=" + rootGroup.getWidth() + "x" + rootGroup.getHeight());
        }
        if (!isCommentIdentifier(identifier)) {
            hideButton(rootGroup);
            return;
        }

        TargetComment target = findCommentTarget(rootGroup);
        if (target == null || target.hasNativeTranslateButton) {
            if (debugSeenCount.get() <= 20) {
                final String reason = target == null ? "no-target" : "has-native";
                final String id = identifier;
                Logger.printDebug(() -> "TranslateComments skip " + id + ": " + reason);
            }
            hideButton(rootGroup);
            return;
        }

        String targetLang = TextTranslator.resolveLanguage(Settings.TRANSLATE_LANGUAGE.get());
        if (isLikelyInTargetScript(targetLang, target.text)) {
            hideButton(rootGroup);
            return;
        }

        TextView button = getOrCreateButton(rootGroup);
        CommentState state = getOrCreateState(button);

        if (!target.text.equals(state.originalText) || state.unit != target.unit) {
            state.requestId = nextRequestId.incrementAndGet();
            state.originalText = target.text;
            state.translatedText = null;
            state.showingTranslation = false;
            state.originalLayout = RenderNextElementsPatch.getTextLayout(target.unit);
            state.translatedLayout = null;
            state.unit = target.unit;
            state.textViewHost = target.hostView;
        }

        button.setText(state.showingTranslation
                ? str("morphe_translate_comments_show_original")
                : str("morphe_translate_comments_button"));
        button.setTextColor(Utils.isDarkModeEnabled()
                ? Color.parseColor("#AAAAAA")
                : Color.parseColor("#606060"));
        button.setVisibility(View.VISIBLE);
        positionButton(rootGroup, button, target.bounds);
    }

    private static final class TargetComment {
        final String text;
        final Object unit;
        final View hostView;
        final Rect bounds;
        final boolean hasNativeTranslateButton;

        TargetComment(String text, Object unit, View hostView, Rect bounds, boolean hasNativeTranslateButton) {
            this.text = text;
            this.unit = unit;
            this.hostView = hostView;
            this.bounds = bounds;
            this.hasNativeTranslateButton = hasNativeTranslateButton;
        }
    }

    @Nullable
    private static TargetComment findCommentTarget(ViewGroup rootGroup) {
        String bestText = null;
        Object bestUnit = null;
        View bestHost = null;
        Rect bestBounds = null;
        boolean hasNativeTranslate = false;

        List<View> stack = new ArrayList<>();
        stack.add(rootGroup);
        while (!stack.isEmpty()) {
            View v = stack.remove(stack.size() - 1);
            if (BUTTON_TAG.equals(v.getTag()) || v.getVisibility() != View.VISIBLE) {
                continue;
            }
            for (ElementHostsPatch.DrawnText drawn : ElementHostsPatch.getDrawnTexts(v)) {
                CharSequence raw = drawn.text();
                if (raw == null) continue;
                String text = raw.toString().replace("\uFEFF", "").trim();
                if (text.isEmpty()) continue;

                String lower = text.toLowerCase(Locale.ROOT);
                if (lower.startsWith("перевести на ") || lower.startsWith("translate to ")
                        || lower.equals("показать оригинал") || lower.equals("see original")) {
                    hasNativeTranslate = true;
                    continue;
                }
                if (isMetadataText(lower, text)) {
                    continue;
                }
                if (drawn.unit() != null && text.length() >= MIN_COMMENT_TEXT_LENGTH
                        && (bestText == null || text.length() > bestText.length())) {
                    bestText = text;
                    bestUnit = drawn.unit();
                    bestHost = v;
                    Rect r = new Rect(drawn.bounds());
                    rootGroup.offsetDescendantRectToMyCoords(v, r);
                    bestBounds = r;
                }
            }
            if (v instanceof ViewGroup group) {
                for (int i = 0, count = group.getChildCount(); i < count; i++) {
                    stack.add(group.getChildAt(i));
                }
            }
        }
        if (bestText == null || bestUnit == null || bestHost == null || bestBounds == null) {
            return null;
        }
        return new TargetComment(bestText, bestUnit, bestHost, bestBounds, hasNativeTranslate);
    }

    private static boolean isMetadataText(String lower, String text) {
        if (text.startsWith("@")) return true;
        if (lower.equals("ответить") || lower.equals("reply")
                || lower.equals("читать дальше") || lower.equals("read more")
                || lower.equals("свернуть") || lower.equals("show less")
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
        if (!isCyrillicTarget) {
            return false;
        }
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

    private static TextView getOrCreateButton(ViewGroup rootGroup) {
        View existing = rootGroup.findViewWithTag(BUTTON_TAG);
        if (existing instanceof TextView tv) {
            return tv;
        }
        Context context = rootGroup.getContext();
        float density = context.getResources().getDisplayMetrics().density;
        TextView tv = new TextView(context);
        tv.setTag(BUTTON_TAG);
        tv.setTag(R_ID_STATE(), new CommentState());
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        int padH = Math.round(10 * density);
        int padV = Math.round(4 * density);
        tv.setPadding(padH, padV, padH, padV);
        tv.setSingleLine(true);
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setOnClickListener(v -> onButtonClicked(tv));
        rootGroup.addView(tv);
        return tv;
    }

    private static int R_ID_STATE() {
        return STATE_TAG.hashCode() | 0x01000000;
    }

    private static int R_ID_LAYOUT() {
        return LAYOUT_TAG.hashCode() | 0x02000000;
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

    private static void hideButton(ViewGroup rootGroup) {
        View existing = rootGroup.findViewWithTag(BUTTON_TAG);
        if (existing != null) {
            existing.setVisibility(View.GONE);
        }
    }

    private static void positionButton(ViewGroup rootGroup, TextView button, Rect commentBounds) {
        float density = rootGroup.getResources().getDisplayMetrics().density;
        int rootW = rootGroup.getWidth();
        int rootH = rootGroup.getHeight();
        if (rootW <= 0 || rootH <= 0) {
            return;
        }
        button.measure(
                View.MeasureSpec.makeMeasureSpec(rootW, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(rootH, View.MeasureSpec.AT_MOST));
        int bw = button.getMeasuredWidth();
        int bh = button.getMeasuredHeight();
        int marginRight = Math.round(12 * density);
        int marginTop = Math.round(2 * density);
        int left = Math.max(0, rootW - bw - marginRight);
        int top = Math.min(Math.max(0, rootH - bh - Math.round(4 * density)),
                Math.max(0, commentBounds.bottom + marginTop));
        button.layout(left, top, left + bw, top + bh);
        button.bringToFront();
    }

    private static void onButtonClicked(TextView button) {
        CommentState state = getOrCreateState(button);
        if (state.unit == null || state.textViewHost == null || state.originalText.isEmpty()) {
            return;
        }

        if (state.showingTranslation && state.originalLayout != null) {
            RenderNextElementsPatch.setTextLayout(state.unit, state.originalLayout);
            state.textViewHost.invalidate();
            state.showingTranslation = false;
            button.setText(str("morphe_translate_comments_button"));
            relayoutButtonRightAligned(button);
            return;
        }

        if (state.translatedLayout != null) {
            RenderNextElementsPatch.setTextLayout(state.unit, state.translatedLayout);
            state.textViewHost.invalidate();
            state.showingTranslation = true;
            button.setText(str("morphe_translate_comments_show_original"));
            relayoutButtonRightAligned(button);
            return;
        }

        final int requestId = state.requestId;
        final String original = state.originalText;
        final String targetLanguage = TextTranslator.resolveLanguage(Settings.TRANSLATE_LANGUAGE.get());
        button.setText(str("morphe_translate_comments_loading"));
        relayoutButtonRightAligned(button);

        Utils.runOnBackgroundThread(() -> {
            String translated = fetchTranslation(original, targetLanguage);
            Utils.runOnMainThread(() -> {
                if (state.requestId != requestId || state.unit == null || state.textViewHost == null) {
                    return;
                }
                if (translated == null || translated.trim().isEmpty()) {
                    button.setText(str("morphe_translate_comments_button"));
                    relayoutButtonRightAligned(button);
                    Utils.showSnackbarShort(str("morphe_translate_comments_error"));
                    return;
                }
                Layout baseLayout = state.originalLayout != null
                        ? state.originalLayout
                        : RenderNextElementsPatch.getTextLayout(state.unit);
                if (baseLayout == null) {
                    button.setText(str("morphe_translate_comments_button"));
                    relayoutButtonRightAligned(button);
                    showResultDialog(button.getContext(), translated.trim(), original, Settings.COPY_COMMENTS.get());
                    return;
                }
                state.originalLayout = baseLayout;
                state.translatedText = translated.trim();
                state.translatedLayout = StaticLayout.Builder.obtain(
                                state.translatedText, 0, state.translatedText.length(),
                                baseLayout.getPaint(), Math.max(1, baseLayout.getWidth()))
                        .setAlignment(baseLayout.getAlignment())
                        .setLineSpacing(baseLayout.getSpacingAdd(), baseLayout.getSpacingMultiplier())
                        .setIncludePad(baseLayout.getTopPadding() != 0 || baseLayout.getBottomPadding() != 0)
                        .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
                        .build();

                RenderNextElementsPatch.setTextLayout(state.unit, state.translatedLayout);
                state.textViewHost.invalidate();
                state.showingTranslation = true;
                button.setText(str("morphe_translate_comments_show_original"));
                relayoutButtonRightAligned(button);
            });
        });
    }

    private static void relayoutButtonRightAligned(TextView button) {
        if (button.getParent() instanceof ViewGroup parent && parent.getWidth() > 0) {
            button.measure(
                    View.MeasureSpec.makeMeasureSpec(parent.getWidth(), View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(Math.max(1, parent.getHeight()), View.MeasureSpec.AT_MOST));
            int right = button.getRight();
            int top = button.getTop();
            button.layout(Math.max(0, right - button.getMeasuredWidth()), top, right, top + button.getMeasuredHeight());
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
