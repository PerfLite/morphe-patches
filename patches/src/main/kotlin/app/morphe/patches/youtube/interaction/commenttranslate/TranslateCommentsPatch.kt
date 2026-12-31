/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.youtube.interaction.commenttranslate

import app.morphe.patcher.patch.patch
import app.morphe.patches.all.misc.resources.addResourcesPatch
import app.morphe.patches.shared.misc.settings.preference.SwitchPreference
import app.morphe.patches.shared.misc.textcomponent.hookLithoSpannableString
import app.morphe.patches.shared.misc.textcomponent.lithoSpannableStringPatch
import app.morphe.patches.youtube.interaction.copytext.copyTextPatch
import app.morphe.patches.youtube.interaction.posttranslate.postTranslatePatch
import app.morphe.patches.youtube.misc.extension.sharedExtensionPatch
import app.morphe.patches.youtube.misc.settings.PreferenceScreen
import app.morphe.patches.youtube.misc.settings.settingsPatch
import app.morphe.patches.youtube.misc.translation.translationProviderSettingsPatch
import app.morphe.patches.youtube.shared.Constants.COMPATIBILITY_YOUTUBE
import app.morphe.util.setExtensionIsPatchIncluded

private const val EXTENSION_CLASS =
    "Lapp/morphe/extension/youtube/patches/TranslateCommentsPatch;"

@Suppress("unused")
val translateCommentsPatch = patch(
    name = "Translate comments",
    description = "Adds an inline Translate button under comments to translate them in place."
) {
    dependsOn(
        sharedExtensionPatch,
        settingsPatch,
        addResourcesPatch,
        copyTextPatch,
        postTranslatePatch,
        lithoSpannableStringPatch,
        translationProviderSettingsPatch
    )

    compatibleWith(COMPATIBILITY_YOUTUBE)

    execute {
        setExtensionIsPatchIncluded(EXTENSION_CLASS)
        hookLithoSpannableString(EXTENSION_CLASS)

        PreferenceScreen.COMMENTS.addPreferences(
            SwitchPreference("morphe_translate_comments", summary = true)
        )
    }
}
