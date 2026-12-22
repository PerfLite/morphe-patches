/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to Morphe contributions.
 */

package app.morphe.extension.youtube.videoplayer;

import android.animation.ValueAnimator;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.ImageView;

import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.ResourceUtils;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.youtube.patches.voiceovertranslation.VOTBottomSheet;
import app.morphe.extension.youtube.patches.voiceovertranslation.VoiceOverTranslationPatch;
import app.morphe.extension.youtube.settings.Settings;

@SuppressWarnings("unused")
public final class VoiceOverTranslationButton {

    private static WeakReference<ImageView> overlayButtonRef = new WeakReference<>(null);

    @Nullable
    private static ValueAnimator pulseAnimator;

    /** Injection point. */
    public static void initializeButton(View controlsView) {
        try {
            if (!Settings.VOT_ENABLED.get()) return;

            VoiceOverTranslationPatch.addOnTranslationStateChangeCallback(
                    VoiceOverTranslationButton::refreshActivatedState);

            ImageView button = PlayerOverlayButton.addButton(
                    controlsView,
                    PlayerButton.VOICE_OVER_TRANSLATION,
                    PlayerIcons.name("morphe_yt_vot"),
                    view -> {
                        VoiceOverTranslationPatch.toggleTranslation();
                        refreshActivatedState();
                    },
                    view -> {
                        VOTBottomSheet.show(view.getContext());
                        return true;
                    });
            overlayButtonRef = new WeakReference<>(button);
            if (button != null) {
                button.setContentDescription(ResourceUtils.getString("morphe_vot_screen_title"));
                PlayerOverlayButton.setToggleAccessibilityDelegate(button, VoiceOverTranslationPatch::isSessionEnabled);
            }
            refreshActivatedState();
        } catch (Exception ex) {
            Logger.printException(() -> "initializeButton failure", ex);
        }
    }

    private static void refreshActivatedState() {
        Utils.verifyOnMainThread();
        try {
            final boolean isEnabled = VoiceOverTranslationPatch.isSessionEnabled();
            final boolean isLoading = VoiceOverTranslationPatch.isLoading();

            if (isEnabled && isLoading) {
                if (pulseAnimator == null) {
                    pulseAnimator = ValueAnimator.ofInt(70, 255);
                    pulseAnimator.setDuration(500);
                    pulseAnimator.setRepeatMode(ValueAnimator.REVERSE);
                    pulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
                    pulseAnimator.setInterpolator(new AccelerateDecelerateInterpolator());
                    pulseAnimator.addUpdateListener(anim -> {
                        int val = (int) anim.getAnimatedValue();
                        ImageView iv = overlayButtonRef.get();
                        if (iv != null) {
                            iv.setImageAlpha(val);
                        }
                    });
                    pulseAnimator.start();
                }
            } else {
                if (pulseAnimator != null) {
                    pulseAnimator.cancel();
                    pulseAnimator = null;
                }
                ImageView overlay = overlayButtonRef.get();
                if (overlay != null) {
                    PlayerOverlayButton.setToggleState(overlay, isEnabled);
                }
            }
        } catch (Exception ex) {
            Logger.printException(() -> "refreshActivatedState failure", ex);
        }
    }
}
