/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.youtube.layout.blurnavbar

import app.morphe.patcher.patch.patch
import app.morphe.patches.all.misc.resources.addResourcesPatch
import app.morphe.patches.shared.misc.settings.preference.SwitchPreference
import app.morphe.patches.youtube.layout.buttons.navigation.navigationBarPatch
import app.morphe.patches.youtube.misc.extension.sharedExtensionPatch
import app.morphe.patches.youtube.misc.navigation.addBottomBarContainerHook
import app.morphe.patches.youtube.misc.settings.PreferenceScreen
import app.morphe.patches.youtube.misc.settings.settingsPatch
import app.morphe.patches.youtube.shared.Constants.COMPATIBILITY_YOUTUBE
import app.morphe.util.setExtensionIsPatchIncluded

private const val EXTENSION_CLASS =
    "Lapp/morphe/extension/youtube/patches/BlurNavigationBarPatch;"

@Suppress("unused")
val blurNavigationBarPatch = patch(
    name = "Blur navigation bar",
    description = "Draws the bottom navigation bar with a full-width progressive vertical blur and gradient fade (Android 12+)."
) {
    dependsOn(
        sharedExtensionPatch,
        settingsPatch,
        addResourcesPatch,
        navigationBarPatch
    )

    compatibleWith(COMPATIBILITY_YOUTUBE)

    execute {
        setExtensionIsPatchIncluded(EXTENSION_CLASS)

        PreferenceScreen.NAVIGATION.addPreferences(
            SwitchPreference("morphe_blur_navigation_bar", summary = true)
        )

        addBottomBarContainerHook("$EXTENSION_CLASS->onBottomBarContainerCreated(Landroid/view/View;)V")
    }
}
