/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches;

import static app.morphe.extension.shared.StringRef.str;

import android.content.Context;

import java.util.List;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.translation.DeepLClient;
import app.morphe.extension.shared.translation.TextTranslator;
import app.morphe.extension.shared.ui.CustomDialog;
import app.morphe.extension.youtube.settings.Settings;

/**
 * Translates any YouTube comment on long press using the shared translation settings
 * (language and provider: Google Translate or DeepL).
 */
@SuppressWarnings("unused")
public final class TranslateCommentsPatch {

    private static final boolean ENABLED = isPatchIncluded() && Settings.TRANSLATE_COMMENTS.get();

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
     * Translates the comment off the main thread and opens a selectable dialog with the
     * translation and the original text.
     */
    public static void translateAndShow(Context context, String original, boolean showCopyOriginal) {
        if (original == null || original.trim().isEmpty()) {
            return;
        }
        final String trimmed = original.trim();
        final String targetLanguage = TextTranslator.resolveLanguage(Settings.TRANSLATE_LANGUAGE.get());

        Utils.showSnackbarShort(str("morphe_translate_comments_loading"));
        Utils.runOnBackgroundThread(() -> {
            String translatedText = null;
            try {
                String deeplKey = Settings.TRANSLATE_DEEPL_API_KEY.get().trim();
                boolean useDeepL = Settings.TRANSLATE_PROVIDER.get().name().equals("DEEPL") && !deeplKey.isEmpty();
                if (useDeepL) {
                    List<String> result = DeepLClient.translate(List.of(trimmed), targetLanguage, deeplKey);
                    if (!result.isEmpty()) {
                        translatedText = result.get(0);
                    }
                } else {
                    List<TextTranslator.Translation> result;
                    try {
                        result = TextTranslator.translateTexts(List.of(trimmed), targetLanguage);
                    } catch (Exception webEx) {
                        Logger.printDebug(() -> "Website comment translation failed, falling back to gtx", webEx);
                        result = TextTranslator.translateTextsWithGtx(List.of(trimmed), targetLanguage);
                    }
                    if (!result.isEmpty()) {
                        translatedText = result.get(0).text();
                    }
                }
            } catch (Exception ex) {
                Logger.printException(() -> "translateAndShow failure", ex);
            }

            final String finalTranslation = translatedText;
            Utils.runOnMainThread(() -> {
                if (finalTranslation == null || finalTranslation.trim().isEmpty()) {
                    Utils.showSnackbarShort(str("morphe_translate_comments_error"));
                    return;
                }
                showResultDialog(context, finalTranslation.trim(), trimmed, showCopyOriginal);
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
