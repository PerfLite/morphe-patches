/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.voiceovertranslation;

import static app.morphe.extension.shared.StringRef.str;
import static app.morphe.extension.youtube.patches.voiceovertranslation.TranscriptTranslator.TRANSLATION_SERVICE_MY_MEMORY;
import static app.morphe.extension.youtube.patches.voiceovertranslation.TranscriptTranslator.TRANSLATION_SERVICE_OPENROUTER;

import android.app.Activity;
import android.media.AudioAttributes;
import android.os.Bundle;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.ResourceUtils;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.settings.Setting;
import app.morphe.extension.shared.ui.CustomDialog;
import app.morphe.extension.shared.utils.ActivityUtils;
import app.morphe.extension.youtube.patches.PlayerVolumePatch;
import app.morphe.extension.youtube.patches.VideoInformation;
import app.morphe.extension.youtube.patches.captions.CaptionTrackRequest;
import app.morphe.extension.youtube.patches.voiceovertranslation.yandex.Vtrans.VideoTranslationResponse;
import app.morphe.extension.youtube.settings.Settings;
import app.morphe.extension.youtube.shared.PlayerType;
import app.morphe.extension.youtube.shared.ShortsPlayerState;
import app.morphe.extension.youtube.shared.VideoState;

/**
 * Orchestrator for the voice-over translation feature: reacts to video time/state changes,
 * fetches and translates captions, prefetches TTS audio, and dispatches each segment to
 * either the Edge or System TTS engine.
 *
 * <p>Collaborators:
 * <ul>
 *   <li>{@link TranscriptFetcher} / {@link TranscriptTranslator} - caption pipeline</li>
 *   <li>{@link TTSPrefetcher} - background synthesis into {@link TTSCache}</li>
 *   <li>{@link TTSEngine} - Edge TTS WebSocket + MediaPlayer playback</li>
 *   <li>{@link PlayerVolumePatch} - ducks the original audio while TTS speaks</li>
 * </ul>
 *
 * <p>State is touched only on the main thread; the few cross-thread reads use volatile fields.
 */
@SuppressWarnings("unused")
public class VoiceOverTranslationPatch {

    public static class MyMemoryServiceAvailability implements Setting.Availability {
        @Override
        public boolean isAvailable() {
            return Settings.VOT_TRANSLATION_SERVICE.get().equals(TRANSLATION_SERVICE_MY_MEMORY);
        }

        @Override
        public List<Setting<?>> getParentSettings() {
            return List.of(Settings.VOT_TRANSLATION_SERVICE);
        }
    }

    public static class OpenRouterServiceAvailability implements Setting.Availability {
        @Override
        public boolean isAvailable() {
            return Settings.VOT_TRANSLATION_SERVICE.get().equals(TRANSLATION_SERVICE_OPENROUTER);
        }

        @Override
        public List<Setting<?>> getParentSettings() {
            return List.of(Settings.VOT_TRANSLATION_SERVICE);
        }
    }

    public static class YandexServiceAvailability implements Setting.Availability {
        @Override
        public boolean isAvailable() {
            return Settings.VOT_TRANSLATION_SERVICE.get().equals(YANDEX_SERVICE);
        }

        @Override
        public List<Setting<?>> getParentSettings() {
            return List.of(Settings.VOT_TRANSLATION_SERVICE);
        }
    }

    // Tick-over-tick time jump above this triggers seek handling.
    private static final long SEEK_JUMP_THRESHOLD_MS = 2_900;

    // Minimum time into a segment to justify seeking within the audio instead of
    // playing from the start. Prevents tiny pops on small adjustments.
    private static final long SEEK_INTO_THRESHOLD_MS = 1_000;

    // Floor on the calculated speech rate; never slow speech below natural speed.
    private static final float MIN_SPEECH_RATE = 1.0f;

    // Video position gap above which the watchdog pauses translation audio. Kept above the
    // slowest normal tick gap, otherwise a late tick would pause speech mid-segment.
    private static final long POSITION_STALL_THRESHOLD_MS = 1_500;

    // Uptime of the last position advance, and the position it reported.
    private static long lastPositionTickMs;
    private static long lastWatchdogPositionMs = -1;
    // True while a stall check is pending on the main looper, and while the watchdog paused audio.
    private static boolean positionWatchdogArmed;
    private static boolean positionWatchdogPaused;

    public static final String TTS_ENGINE_SYSTEM = "system";
    private static final String YANDEX_SERVICE = "yandex";
    // Yandex gives an estimate for how long voice-over generation takes; after that poll at a
    // fixed interval, bounded to roughly 7 minutes of requests.
    private static final int YANDEX_MAX_POLL_ATTEMPTS = 8;
    private static final long YANDEX_POLL_INTERVAL_MS = 25_000;
    private static final String VOT_ID_PREFIX = "vot_";
    private static final String VOT_TEST_ID_PREFIX = "vot_test_";

    static volatile long lastVideoTimeMs;
    // Tracks the latest known position even when paused, unlike lastVideoTimeMs which only
    // updates during PLAYING. Used by translate() to pick the right initial batch when a video
    // starts mid-position (PAUSED setVideoTime calls arrive before newVideoLoaded and before
    // lastVideoTimeMs is ever set for the new video).
    static volatile long videoPositionHint;
    // Estimated video timestamp when the currently-playing TTS audio finishes.
    // Duck is held until this time so TTS that extends into the gap before the
    // next segment does not prematurely restore the original audio volume.
    private static long ttsEndVideoTimeMs;
    // Deduplicates lookahead wake-ups so a tight tick loop does not flood the main looper.
    private static long scheduledCheckForSegmentStartMs = -1;
    // Tracks slot-fit rate and the playback speed in effect when the active utterance
    // started, so a mid-utterance video speed change can be re-applied to MediaPlayer.
    // lastAppliedPlaybackSpeed = -1 means nothing is playing.
    private static float currentTtsBaseRate = 1.0f;
    private static float lastAppliedPlaybackSpeed = -1f;

    private static List<TranscriptSegment> segments = new ArrayList<>();
    // Volatile so background threads can read the active segment without
    // taking a lock. Writes still happen only on the main thread.
    private static volatile int lastSpokenIndex = -1;

    /** @return Index of the segment whose audio is mid-playback, or -1. Safe off-main-thread. */
    static int getLastSpokenIndex() {
        return lastSpokenIndex;
    }
    private static String currentVideoId = "";
    private static boolean isLoading;
    private static boolean sessionEnabled = Settings.VOT_SESSION_ENABLED.get();
    private static boolean wasExplicitSeek;
    private static volatile boolean httpErrorDialogShownThisVideo;

    private static final Set<Runnable> stateChangeCallbacks = new CopyOnWriteArraySet<>();

    private static TextToSpeech tts;
    private static boolean ttsReady;

    private static boolean isTestSpeaking;
    private static long currentTestId;
    private static String lastTestVoiceId = "";

    private static final TTSEngine ttsEngine = TTSEngine.INSTANCE;

    static {
        PlayerType.getOnChange().addObserver(playerType -> {
            if (!playerType.isMaximizedOrFullscreen()
                    && playerType != PlayerType.WATCH_WHILE_MINIMIZED
                    && playerType != PlayerType.WATCH_WHILE_PICTURE_IN_PICTURE
                    && playerType != PlayerType.WATCH_WHILE_SLIDING_MINIMIZED_MAXIMIZED) {
                Logger.printDebug(() -> "Stopping TTS for player type: " + playerType);
                stopTts();
                YandexAudioEngine.INSTANCE.stop();
                if (playerType.isNoneOrHidden() || playerType == PlayerType.NONE || playerType == PlayerType.HIDDEN) {
                    currentVideoId = "";
                    segments = new ArrayList<>();
                    TTSPrefetcher.clear();
                }
            }
        });

        ShortsPlayerState.getOnChange().addObserver(isOpen -> {
            if (isOpen) {
                Logger.printDebug(() -> "Shorts opened, stopping translation audio");
                stopTts();
                YandexAudioEngine.INSTANCE.stop();
                currentVideoId = "";
                segments = new ArrayList<>();
                TTSPrefetcher.clear();
            }
        });

        VideoState.getOnChange().addObserver(state -> {
            if (YANDEX_SERVICE.equals(Settings.VOT_TRANSLATION_SERVICE.get())
                    && YandexAudioEngine.INSTANCE.hasAudioSession()) {
                if (state == VideoState.PAUSED) {
                    YandexAudioEngine.INSTANCE.pause();
                } else if (state == VideoState.PLAYING) {
                    PlayerType currentType = PlayerType.getCurrent();
                    if (Settings.VOT_ENABLED.get() && sessionEnabled && !ShortsPlayerState.isOpen()
                            && (currentType.isMaximizedOrFullscreen() || currentType == PlayerType.WATCH_WHILE_MINIMIZED || currentType == PlayerType.WATCH_WHILE_PICTURE_IN_PICTURE)) {
                        YandexAudioEngine.INSTANCE.play(VideoInformation.getVideoTime());
                    } else {
                        YandexAudioEngine.INSTANCE.pause();
                    }
                } else if (state == VideoState.ENDED) {
                    YandexAudioEngine.INSTANCE.stop();
                }
                return;
            }

            if (state == VideoState.PAUSED) {
                // System TTS has no pause API, so fall back to stop+restart for it.
                // Edge TTS pauses in place to avoid restarting the segment and re-arming
                // audio focus (which would clip the first frames after resume).
                // A queued MediaPlayer setup has nothing to pause yet. Cancel it so
                // it cannot start on the main thread after this observer returns.
                if (!isTestSpeaking && ttsEngine.isSpeaking() && !ttsEngine.hasPlayer()) {
                    stopTts();
                } else {
                    Logger.printDebug(() -> "Pausing translation audio for video state: " + state);
                    pauseTranslationAudio();
                }
            } else if (state == VideoState.PLAYING) {
                ttsEngine.resume();
            } else if (state == VideoState.ENDED) {
                Logger.printDebug(() -> "Stopping TTS prefetch and abandoning ducking: " + state);
                // Do not stop TTS to allow any currently playing TTS to finish.
                PlayerVolumePatch.clearDuckMultiplier();
                TTSPrefetcher.clear();
            }
        });
    }

    /**
     * Records that the video position advanced. A pause requested outside the player UI, such as
     * the media notification while the app is in the background, never reaches {@link VideoState},
     * so translation audio also watches for the position stopping and pauses itself.
     */
    private static void recordPositionTick(long timeMs) {
        Utils.verifyOnMainThread();
        if (timeMs == lastWatchdogPositionMs) return;

        lastWatchdogPositionMs = timeMs;
        lastPositionTickMs = SystemClock.elapsedRealtime();

        if (positionWatchdogPaused) {
            positionWatchdogPaused = false;
            Logger.printDebug(() -> "Resuming translation audio after a position stall");
            resumeTranslationAudio();
        }
        if (!positionWatchdogArmed) {
            armPositionWatchdog();
        }
    }

    private static void armPositionWatchdog() {
        positionWatchdogArmed = true;
        Utils.runOnMainThreadDelayed(
                VoiceOverTranslationPatch::checkPositionStall, POSITION_STALL_THRESHOLD_MS);
    }

    private static void checkPositionStall() {
        Utils.verifyOnMainThread();
        positionWatchdogArmed = false;
        if (!Settings.VOT_ENABLED.get() || !sessionEnabled) return;

        final long stalledMs = SystemClock.elapsedRealtime() - lastPositionTickMs;
        if (stalledMs < POSITION_STALL_THRESHOLD_MS) {
            armPositionWatchdog(); // Position is advancing again; check again when this gap ages out.
            return;
        }

        // The player UI path already handles states it can observe, and with nothing speaking
        // there is nothing to pause.
        if (VideoState.getCurrent() != VideoState.PLAYING || !isTranslationAudioActive()) return;

        Logger.printDebug(() -> "Video position stalled for " + stalledMs + "ms, pausing translation audio");
        positionWatchdogPaused = true;
        pauseTranslationAudio();
    }

    private static boolean isTranslationAudioActive() {
        return ttsEngine.isSpeaking() || YandexAudioEngine.INSTANCE.isPlaying()
                || (tts != null && tts.isSpeaking());
    }

    /**
     * Pauses whatever is currently speaking. System TTS has no pause API, so fall back to
     * stop+restart for it; Edge TTS pauses in place to avoid restarting the segment and re-arming
     * audio focus, which would clip the first frames after resume.
     */
    private static void pauseTranslationAudio() {
        if (YANDEX_SERVICE.equals(Settings.VOT_TRANSLATION_SERVICE.get())
                && YandexAudioEngine.INSTANCE.hasAudioSession()) {
            YandexAudioEngine.INSTANCE.pause();
            return;
        }
        if (tts != null && tts.isSpeaking()) {
            stopTts();
        } else {
            ttsEngine.pause();
        }
    }

    /** Resumes what {@link #pauseTranslationAudio()} paused. The Yandex stream resumes on its own tick. */
    private static void resumeTranslationAudio() {
        ttsEngine.resume();
    }

    /**
     * Injection point.
     */
    public static void newVideoLoaded(String videoId) {
        // Always reset so seek detection fires correctly on the first videoTimeChanged
        // and so the first segment at the new position is spoken even when the same
        // video is reopened at a different timestamp (e.g. chapter links, continue watching).
        lastVideoTimeMs = 0;
        lastSpokenIndex = -1;
        wasExplicitSeek = false;
        if (videoId.equals(currentVideoId)) return;

        Logger.printDebug(() -> "preloadTranslations newVideoLoaded");
        TranscriptTranslator.requestAbort();
        stopTts();
        YandexAudioEngine.INSTANCE.stop();
        currentVideoId = videoId;
        segments = new ArrayList<>();
        httpErrorDialogShownThisVideo = false;

        if (!Settings.VOT_ENABLED.get() || !sessionEnabled) return;
        if (ShortsPlayerState.isOpen() || PlayerType.getCurrent().isNoneOrHidden() || PlayerType.getCurrent() == PlayerType.INLINE_MINIMAL) {
            Logger.printDebug(() -> "Skipping translation in newVideoLoaded for Shorts/hidden player: " + videoId);
            return;
        }
        if (!Settings.VOT_USE_NATIVE_TTS.get()) {
            final boolean missingVoices = VoiceCatalog.resolve(resolveTargetLang(), null) == null;
            EdgeTtsVoiceRepository.load(Utils.getContext(), () -> {
                if (missingVoices && videoId.equals(currentVideoId)
                        && VoiceCatalog.resolve(resolveTargetLang(), null) != null) {
                    TTSPrefetcher.triggerRescan();
                }
            });
            if (missingVoices) ensureTts(); // System TTS can speak until Edge voices arrive.
        }
        TTSPrefetcher.updateVideo(videoId, segments);
        loadTranscript(videoId);

        // Open the Edge socket in parallel so the first synthesis doesn't pay handshake cost.
        if (!Settings.VOT_USE_NATIVE_TTS.get()
                && VoiceCatalog.resolve(resolveTargetLang(), null) != null) {
            Utils.runOnBackgroundThread(() -> {
                try {
                    ttsEngine.warmConnection();
                } catch (Exception ex) {
                    Logger.printDebug(() -> "Edge warm-up failed: " + ex);
                }
            });
        }
    }

    /**
     * Injection point.
     */
    public static void videoTimeChanged(long timeMs) {
        if (!Settings.VOT_ENABLED.get() || !sessionEnabled) {
            PlayerVolumePatch.clearDuckMultiplier();
            YandexAudioEngine.INSTANCE.pause();
            return; // Feature or session disabled.
        }
        Utils.verifyOnMainThread();

        // Recorded before the player type / video state gates below, which return early and
        // would otherwise starve the watchdog of ticks.
        recordPositionTick(timeMs);

        propagatePlaybackSpeedIfChanged();
        PlayerType currentPlayerType = PlayerType.getCurrent();
        if (!currentPlayerType.isMaximizedOrFullscreen()
                && currentPlayerType != PlayerType.WATCH_WHILE_MINIMIZED
                && currentPlayerType != PlayerType.WATCH_WHILE_PICTURE_IN_PICTURE) {
            Logger.printDebug(() -> "Ignoring TTS for player type: " + currentPlayerType);
            YandexAudioEngine.INSTANCE.pause();
            return;
        }
        VideoState state = VideoState.getCurrent();
        // Capture position before the PAUSED early return so translate() can pick the right
        // initial batch even when the first setVideoTime ticks arrive before play begins.
        videoPositionHint = timeMs;
        // Video state can be null until the overlay is activated the first time.
        if (state != null && state != VideoState.PLAYING) {
            Logger.printDebug(() -> "Ignoring TTS for video state: " + state);
            YandexAudioEngine.INSTANCE.pause();
            return; // paused, ended, or loading
        }

        // Only while the Yandex stream actually owns the player. Otherwise fall through to the
        // subtitle TTS path, which is what plays while Yandex generates the voice-over.
        if (YANDEX_SERVICE.equals(Settings.VOT_TRANSLATION_SERVICE.get())
                && YandexAudioEngine.INSTANCE.hasAudioSession()) {
            YandexAudioEngine.INSTANCE.play(timeMs);
            return;
        }

        TTSPrefetcher.updateTime(currentVideoId, segments, timeMs);

        final long prevVideoTimeMs = lastVideoTimeMs;
        lastVideoTimeMs = timeMs;

        if (segments.isEmpty()) return;

        if (prevVideoTimeMs > 0) {
            final long timeSinceLastUpdate = Math.abs(timeMs - prevVideoTimeMs);
            // Scale by playback speed so at high speeds a normal tick (which spans a
            // larger in-video gap) isn't mistaken for a user seek.
            final long jumpThreshold = (long) (SEEK_JUMP_THRESHOLD_MS
                    * Math.max(1.0f, VideoInformation.getPlaybackSpeed()));
            if (timeSinceLastUpdate > jumpThreshold) {
                // Small jumps within the same segment are handled by speak()'s startTime logic.
                Logger.printDebug(() -> "videoTimeChanged jump detected: " + timeSinceLastUpdate + "ms");
                wasExplicitSeek = true;
                stopTtsPreservingMultiplier();
                lastSpokenIndex = -1;
                // Re-target translation at the new position so a seek into an untranslated region
                // is translated next instead of waiting for the sequential dispatch to reach it.
                TranscriptTranslator.onSeek(timeMs);
            }
        }

        // Amount of time to look ahead for the next segment to schedule it.
        final long lookaheadMs = 900;
        // Small delay added to scheduled segments to ensure the video time has definitely
        // reached the segment start time before the check runs.
        final long schedulingDelayMs = 10;

        for (int i = 0, size = segments.size(); i < size; i++) {
            TranscriptSegment seg = segments.get(i);
            final long segPlaybackStartMs = seg.playbackStartMs;
            if (timeMs >= segPlaybackStartMs) {
                if (timeMs < seg.playbackEndMs) {
                    if (i != lastSpokenIndex) {
                        if (TranscriptTranslator.isAwaitingTranslationAt(i, seg.startMs, seg.text)) {
                            final int segIdx = i;
                            Logger.printDebug(() -> "Waiting for translation at segment: " + segIdx);
                            break;
                        }
                        // isAwaitingTranslationAt returns false once a batch is marked done, even if
                        // translation failed and the segment kept its source-language text. Check lang
                        // so a permanently untranslated segment is never spoken.
                        if (TranscriptFetcher.isSpokenLanguageDifferent(resolveTargetLang(), seg.lang)) {
                            final int segIdx = i;
                            Logger.printDebug(() -> "Skipping untranslated segment: " + segIdx);
                            break;
                        }
                        if (!ttsEngine.isSpeaking() || wasExplicitSeek) {
                            lastSpokenIndex = i;
                            Logger.printDebug(() -> "Found segment: " + lastSpokenIndex
                                    + " videoTime: " + timeMs);
                            speak(seg, i);
                        }
                    }
                    break;
                }
            } else if (i > lastSpokenIndex && segPlaybackStartMs <= timeMs + lookaheadMs) {
                // Next segment starts between now and the next update to this method.
                // Schedule a call to recheck TTS playback when the segment will start.
                if (segPlaybackStartMs != scheduledCheckForSegmentStartMs) {
                    final float speed = Math.max(0.1f, VideoInformation.getPlaybackSpeed());
                    final long delayMs = (long) ((segPlaybackStartMs - timeMs + schedulingDelayMs) / speed);
                    Logger.printDebug(() -> "Scheduling next segment check in " + delayMs + "ms");
                    scheduledCheckForSegmentStartMs = segPlaybackStartMs;
                    Utils.runOnMainThreadDelayed(() -> {
                        scheduledCheckForSegmentStartMs = -1;
                        videoTimeChanged(VideoInformation.getVideoTime());
                    }, delayMs);
                }
                break;
            }
        }
        // ttsEndVideoTimeMs keeps the duck alive while TTS speaks into the gap before the next
        // segment, preventing a brief volume flicker mid-utterance.
        if (ttsEngine.isSpeaking() || isTestSpeaking || timeMs < ttsEndVideoTimeMs) {
            PlayerVolumePatch.setDuckMultiplier(Settings.VOT_ORIGINAL_AUDIO_VOLUME.get() / 100.0f);
        } else {
            PlayerVolumePatch.clearDuckMultiplier();
        }
    }

    /** @return true when VoT is enabled, the session is on, and a transcript is loaded. */
    public static boolean isTranslationActive() {
        Utils.verifyOnMainThread();
        return Settings.VOT_ENABLED.get() && sessionEnabled
                && (!segments.isEmpty() || YandexAudioEngine.INSTANCE.hasAudioSession());
    }

    /** @return Per-session enabled flag (toggleable via the player button) - not the global setting. */
    public static boolean isSessionEnabled() {
        return sessionEnabled;
    }

    public static boolean isLoading() {
        return isLoading;
    }

    /** Flips the session enabled flag and either stops TTS or kicks off transcript loading. */
    public static void toggleTranslation() {
        Utils.verifyOnMainThread();
        if (sessionEnabled) {
            deactivateTranslation();
            return;
        }
        sessionEnabled = true;
        Settings.VOT_SESSION_ENABLED.save(true);
        if (!currentVideoId.isEmpty() && !isLoading) {
            YandexTranslationService.resetSession();
            segments = new ArrayList<>();
            loadTranscript(currentVideoId);
        }
        notifyStateChanged();
    }

    /**
     * Explicitly disables the session and stops any in-progress TTS. No-op if already off.
     * Unlike {@link #toggleTranslation()}, this never turns the session on, so it is safe for
     * another voice-over engine to call to enforce that only one engine speaks at a time.
     */
    public static void deactivateTranslation() {
        Utils.verifyOnMainThread();
        if (!sessionEnabled) return;
        sessionEnabled = false;
        Settings.VOT_SESSION_ENABLED.save(false);
        stopTts();
        YandexAudioEngine.INSTANCE.stop();
        lastSpokenIndex = -1;
        notifyStateChanged();
    }

    /** Stops any in-progress TTS without changing session state. */
    public static void interruptSpeech() {
        Utils.verifyOnMainThread();
        stopTts();
        YandexAudioEngine.INSTANCE.stop();
    }

    /**
     * Resets every segment's playback window to its original caption timing and asks the
     * prefetcher to re-evaluate. Used by the bottom-sheet "reset" action.
     */
    public static void resetPlaybackState() {
        Utils.verifyOnMainThread();
        for (TranscriptSegment seg : segments) {
            seg.playbackStartMs = seg.startMs;
            seg.playbackEndMs = seg.endMs;
            seg.durationMs = -1;
        }
        VoiceCatalog.retrySilentVoices();
        TTSPrefetcher.triggerRescan();
    }

    /** Applies the current voice volume setting to the active playback. */
    public static void updatePlaybackVolume() {
        Utils.verifyOnMainThread();
        float vol = Settings.VOT_TRANSLATION_VOLUME.get() / 100.0f;
        ttsEngine.setVolume(vol);
        YandexAudioEngine.INSTANCE.setVolume(vol);
    }

    /** Re-applies the ducking multiplier so a Settings change takes effect immediately. */
    public static void updateOriginalAudioMultiplier() {
        Utils.verifyOnMainThread();
        if (ttsEngine.isSpeaking() || isTestSpeaking || YandexAudioEngine.INSTANCE.isPlaying()) {
            PlayerVolumePatch.setDuckMultiplier(Settings.VOT_ORIGINAL_AUDIO_VOLUME.get() / 100.0f);
        }
    }

    /** Discards the current transcript and TTS state and re-fetches for the current video. */
    public static void reloadTranscript() {
        Utils.verifyOnMainThread();
        if (currentVideoId.isEmpty()) return;
        stopTts();
        YandexAudioEngine.INSTANCE.stop();
        segments = new ArrayList<>();
        lastSpokenIndex = -1;
        YandexTranslationService.resetSession();
        // Without this, in-flight onUpdate callbacks for the old language would restore
        // stale segments after we cleared them.
        TranscriptTranslator.requestAbort();
        if (!isLoading) {
            loadTranscript(currentVideoId);
        }
    }

    /**
     * Registers a callback fired whenever toggle/load state changes. Used by the player button
     * UI, and by other voice-over engines that need to react when this one is toggled.
     */
    public static void addOnTranslationStateChangeCallback(Runnable callback) {
        Utils.verifyOnMainThread();
        if (callback != null) stateChangeCallbacks.add(callback);
    }

    private static void notifyStateChanged() {
        Logger.printDebug(() -> "notifyStateChanged");
        Utils.verifyOnMainThread();
        for (Runnable callback : stateChangeCallbacks) {
            callback.run();
        }
    }

    private static void loadTranscript(String videoId) {
        Logger.printDebug(() -> "loadTranscript: " + videoId);
        Utils.verifyOnMainThread();
        if (isLoading) return;
        isLoading = true;
        notifyStateChanged();
        final String loadLang = resolveTargetLang();
        final String loadService = Settings.VOT_TRANSLATION_SERVICE.get();

        Utils.runOnBackgroundThread(() -> {
            try {
                if (YANDEX_SERVICE.equals(loadService)) {
                    if (loadYandexAudio(videoId, loadLang)) {
                        return;
                    }
                }

                // Later translation batches arrive asynchronously; swap the list in only
                // while the same video is still playing. Timings and size are identical
                // across updates, so lastSpokenIndex stays valid.
                // Once the Yandex stream takes over it owns the player, so subtitle work stops.
                final BooleanSupplier fetchCancelled = () ->
                        !videoId.equals(currentVideoId) || !sessionEnabled
                                || ShortsPlayerState.isOpen() || PlayerType.getCurrent().isNoneOrHidden()
                                || VideoState.getCurrent() == VideoState.ENDED
                                || YandexAudioEngine.INSTANCE.hasAudioSession();

                List<TranscriptSegment> fetched = TranscriptFetcher.fetch(
                        videoId,
                        updated -> {
                            Utils.verifyOnMainThread();
                            if (videoId.equals(currentVideoId) && loadLang.equals(resolveTargetLang())
                                    && !YandexAudioEngine.INSTANCE.hasAudioSession()) {
                                // If the segment we last started speaking had its text replaced
                                // by a freshly-arrived translation, stop and let videoTimeChanged
                                // re-speak it with the translated text on the next tick.
                                if (lastSpokenIndex >= 0
                                        && lastSpokenIndex < segments.size()
                                        && lastSpokenIndex < updated.size() && !segments.get(lastSpokenIndex).text
                                        .equals(updated.get(lastSpokenIndex).text)) {
                                    stopTts();
                                }
                                segments = updated;
                            }
                        },
                        fetchCancelled);

                // Caption tracks are flaky (bot checks, missing ASR, expired poToken).
                // A single empty result must not kill the whole video - wait a bit and
                // try once more before giving up.
                if (fetched.isEmpty() && !fetchCancelled.getAsBoolean()) {
                    Logger.printDebug(() -> "No transcript segments for " + videoId + ", retrying once");
                    try {
                        Thread.sleep(5_000);
                    } catch (InterruptedException ignored) {}
                    if (!fetchCancelled.getAsBoolean()) {
                        try {
                            fetched = TranscriptFetcher.fetch(
                                    videoId,
                                    updated -> {
                                        Utils.verifyOnMainThread();
                                        if (videoId.equals(currentVideoId) && loadLang.equals(resolveTargetLang())
                                                && !YandexAudioEngine.INSTANCE.hasAudioSession()) {
                                            if (lastSpokenIndex >= 0
                                                    && lastSpokenIndex < segments.size()
                                                    && lastSpokenIndex < updated.size() && !segments.get(lastSpokenIndex).text
                                                    .equals(updated.get(lastSpokenIndex).text)) {
                                                stopTts();
                                            }
                                            segments = updated;
                                        }
                                    },
                                    fetchCancelled);
                        } catch (Exception ex) {
                            logError(() -> "Transcript fetch retry failed", ex);
                        }
                    }
                }

                // If the video is already in the target language (e.g. Russian video and
                // target is Russian), do NOT speak TTS! Only trust lastSourceLang when
                // segments were actually fetched; otherwise a stale language left by the
                // previous video would silently skip translation for this one too.
                if (!fetched.isEmpty()
                        && !TranscriptFetcher.isSpokenLanguageDifferent(loadLang, TranscriptFetcher.lastSourceLang)) {
                    Logger.printDebug(() -> "Video is already in target language (" + TranscriptFetcher.lastSourceLang + "), skipping TTS");
                    Utils.runOnMainThread(() -> {
                        segments = new ArrayList<>();
                        notifyStateChanged();
                    });
                    return;
                }

                final List<TranscriptSegment> finalFetched = fetched;
                Utils.runOnMainThread(() -> {
                    if (videoId.equals(currentVideoId) && loadLang.equals(resolveTargetLang())
                            && !YandexAudioEngine.INSTANCE.hasAudioSession()) {
                        // With sequential batch execution, cancelCheck.get() ensures every
                        // onUpdate fires before translate() returns, so segments is already
                        // fully translated by the time we arrive here. Only fall back to the
                        // batch-0 snapshot (fetched) if onUpdate never ran (single batch or
                        // no translation needed).
                        if (segments.isEmpty()) segments = finalFetched;
                        TTSPrefetcher.updateVideo(videoId, segments);
                        Logger.printDebug(() -> "Loaded: " + finalFetched.size() + " segments for :" + videoId);
                        if (finalFetched.isEmpty() && sessionEnabled) {
                            if (!isTitleLikelyInTargetScript(loadLang, VideoInformation.getVideoTitle())) {
                                Utils.showSnackbarLong(str("morphe_vot_no_captions"));
                            } else {
                                Logger.printDebug(() -> "Suppressing no-captions notice: video title appears to be in target script (" + loadLang + ")");
                            }
                        }
                        notifyStateChanged();
                    }
                });
            } catch (Exception ex) {
                logError(() -> "Transcript fetch failed", ex);
            } finally {
                Utils.runOnMainThread(() -> {
                    isLoading = false;
                    notifyStateChanged();
                    // Restart if the video, language, or translation provider changed while this fetch was in flight.
                    if (!currentVideoId.isEmpty() && Settings.VOT_ENABLED.get()
                            && (!currentVideoId.equals(videoId)
                            || !loadLang.equals(resolveTargetLang())
                            || !loadService.equals(Settings.VOT_TRANSLATION_SERVICE.get()))) {
                        loadTranscript(currentVideoId);
                    }
                });
            }
        });
    }

    /**
     * Requests the ready-made Yandex voice-over for the current video and hands the resulting
     * stream URL to {@link YandexAudioEngine}. Runs on the background thread started by
     * {@link #loadTranscript(String)}.
     *
     * <p>Matches the {@code @vot.js/core} YandexProvider semantics:
     * FINISHED/PART_CONTENT with a URL means success, WAITING/LONG_WAITING means keep
     * polling, AUDIO_REQUESTED means the backend expects the player-side audio and the
     * fail-audio-js fallback must be sent, FAILED means give up.
     *
     * <p>While the backend is still generating the stream, polling moves to its own thread and
     * the subtitle TTS fallback plays in the meantime, so generation time is not dead air.
     *
     * @return true when the Yandex engine took over playback and the TTS fallback must not run.
     */
    private static boolean loadYandexAudio(String videoId, String loadLang) {
        if (YandexTranslationService.isRateLimited()) {
            Logger.printDebug(() -> "Yandex is currently rate limited, falling back to subtitles TTS");
            return false;
        }

        final String videoUrl = "https://youtu.be/" + videoId;
        final double duration = VideoInformation.getVideoLength() / 1000.0;
        final String videoTitle = VideoInformation.getVideoTitle();
        String detectedLang = CaptionTrackRequest.fetchDefaultAudioLanguage(videoId);
        if (detectedLang != null && !TranscriptFetcher.isSpokenLanguageDifferent(loadLang, detectedLang)) {
            Logger.printDebug(() -> "Detected default audio language (" + detectedLang + ") matches target (" + loadLang + "), skipping Yandex");
            return skipSameLanguageVideo();
        }
        final String originalLang = detectedLang != null ? detectedLang : "auto";
        boolean livelyDisabled = false;

        VideoTranslationResponse response = YandexTranslationService.translate(
                videoUrl, originalLang, loadLang, duration, Settings.VOT_YANDEX_LIVELY_VOICE.get(), videoTitle, true);

        // Check if Yandex indicates the video is already in the target language
        if (isSameLanguageResponse(response)) {
            return skipSameLanguageVideo();
        }

        // Lively voice unavailable (or rejected with HTTP 400 / null / FAILED / SESSION_REQUIRED
        // because "auto" is mapped to "en" or lively requires auth): retry once with standard voice ("auto").
        if (Settings.VOT_YANDEX_LIVELY_VOICE.get() && !YandexTranslationService.isRateLimited()) {
            boolean retryStandard = false;
            boolean messageMentionsRegularVoice = false;
            if (response == null) {
                retryStandard = true;
            } else if (!isWaiting(response) && !isFinishedLike(response)) {
                String firstMsg = response.getResponseMessage();
                messageMentionsRegularVoice = firstMsg != null
                        && firstMsg.toLowerCase().contains("обычная озвучка");
                int statusVal = response.getResponseStatusValue();
                boolean refused = statusVal == 0 /* FAILED */ || statusVal == 7 /* SESSION_REQUIRED */;
                retryStandard = messageMentionsRegularVoice || refused;
            }
            if (retryStandard) {
                Logger.printDebug(() -> "Lively voice not available for this video, falling back to standard voice");
                response = YandexTranslationService.translate(videoUrl, originalLang, loadLang, duration, false, videoTitle, true);
                if (isSameLanguageResponse(response)) {
                    return skipSameLanguageVideo();
                }
                if (messageMentionsRegularVoice) {
                    Utils.showToastShort("Живой голос недоступен для этого видео, включена стандартная озвучка");
                }
                livelyDisabled = true;
            }
        }

        response = handleAudioRequested(response, videoUrl, videoId, originalLang, loadLang, duration, videoTitle);
        if (isSameLanguageResponse(response)) {
            return skipSameLanguageVideo();
        }

        if (isFinishedLike(response)) {
            return attachYandexAudio(videoId, loadLang, response.getTranslationUrl());
        }

        // Poll safely while Yandex backend is generating the audio
        int retries = 0;
        int transientFailures = 0;
        boolean wasWaiting = false;
        while ((isWaiting(response) || (wasWaiting && isTransientFailure(response, transientFailures)))
                && retries < YANDEX_MAX_POLL_ATTEMPTS) {
            if (!yandexStillRelevant(videoId)) {
                Logger.printDebug(() -> "Aborting Yandex polling: video changed or session inactive");
                return false;
            }
            if (isWaiting(response)) {
                wasWaiting = true;
                transientFailures = 0;
                if (retries == 0) {
                    showYandexWaitingToast(response);
                }
            } else {
                transientFailures++;
                final int failureNo = transientFailures;
                Logger.printDebug(() -> "Transient Yandex failure while polling (" + failureNo + "/2), retrying for " + videoId);
            }
            long waitMs = (retries == 0 && isWaiting(response) && response.getRemainingTime() > 0)
                    ? Math.max(10_000L, Math.min(response.getRemainingTime() * 1000L, 45_000L))
                    : YANDEX_POLL_INTERVAL_MS;
            try {
                Thread.sleep(waitMs);
            } catch (InterruptedException e) {
                return false;
            }
            if (!yandexStillRelevant(videoId)) {
                return false;
            }
            retries++;
            final int attemptNo = retries;
            Logger.printDebug(() -> "Polling Yandex voice-over (" + attemptNo + "/" + YANDEX_MAX_POLL_ATTEMPTS + ") for " + videoId);
            response = YandexTranslationService.translate(videoUrl, originalLang, loadLang, duration,
                    livelyDisabled ? false : Settings.VOT_YANDEX_LIVELY_VOICE.get(), videoTitle, false);
            response = handleAudioRequested(response, videoUrl, videoId, originalLang, loadLang, duration, videoTitle);
            if (isSameLanguageResponse(response)) {
                return skipSameLanguageVideo();
            }
            if (isFinishedLike(response)) {
                return attachYandexAudio(videoId, loadLang, response.getTranslationUrl());
            }
        }

        // Includes "video is already in the target language": the subtitle path detects that
        // itself and leaves the original audio alone, so fall through instead of going quiet.
        final String yandexRejection = response == null
                ? "no response, session or network failure"
                : response.getResponseStatusValue() + " " + response.getResponseStatus()
                        + " / " + response.getResponseMessage();
        Logger.printDebug(() -> "Yandex has no voice-over for " + videoId + " (" + yandexRejection
                + "), falling back to subtitles TTS");
        return false;
    }

    /** Returns true when Yandex reports a retryable transient failure during polling. */
    private static boolean isTransientFailure(@Nullable VideoTranslationResponse response, int transientFailures) {
        if (response == null || transientFailures >= 2 || YandexTranslationService.isRateLimited()) {
            return false;
        }
        if (response.getResponseStatusValue() != 0 /* FAILED */) {
            return false;
        }
        if (response.getShouldRetry() > 0) {
            return true;
        }
        String msg = response.getResponseMessage();
        return msg != null && msg.toLowerCase(Locale.ROOT).contains("попробуйте позже");
    }

    /** Returns true when Yandex reports that the video is already in the target language. */
    private static boolean isSameLanguageResponse(VideoTranslationResponse response) {
        if (response == null || response.getAllowToTranslateVideo()) return false;
        String msg = response.getResponseMessage();
        if (msg == null) return false;
        String lower = msg.toLowerCase();
        return lower.contains("совпадает") || lower.contains("на том же языке");
    }

    /** Clears pending segments and leaves original audio playing for same-language videos. */
    private static boolean skipSameLanguageVideo() {
        Logger.printDebug(() -> "Video is already in target language according to Yandex, skipping translation");
        Utils.runOnMainThread(() -> {
            segments = new ArrayList<>();
            notifyStateChanged();
        });
        return true;
    }

    /**
     * Heuristic used only when both Yandex and caption fetching failed (no audio/captions metadata)
     * to avoid showing a misleading "No captions" notice on videos that are already in the target script.
     */
    private static boolean isTitleLikelyInTargetScript(String targetLang, @Nullable String title) {
        if (title == null || title.isEmpty() || targetLang == null) return false;
        String base = targetLang.split("-")[0].toLowerCase(Locale.ROOT);
        boolean isCyrillicTarget = "ru".equals(base) || "uk".equals(base) || "be".equals(base)
                || "kk".equals(base) || "bg".equals(base) || "sr".equals(base) || "mk".equals(base);
        if (!isCyrillicTarget) return false;

        int cyrillic = 0;
        int latin = 0;
        for (int i = 0; i < title.length(); i++) {
            char c = title.charAt(i);
            if (Character.UnicodeBlock.of(c) == Character.UnicodeBlock.CYRILLIC) {
                cyrillic++;
            } else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                latin++;
            }
        }
        return cyrillic >= 3 && cyrillic >= latin;
    }

    /**
     * Sends the fail-audio-js fallback for AUDIO_REQUESTED and re-requests the translation,
     * mirroring {@code @vot.js/core}.
     *
     * @return the follow-up response, or null if the fallback could not be delivered.
     */
    private static VideoTranslationResponse handleAudioRequested(VideoTranslationResponse response, String videoUrl,
                                                                 String videoId, String originalLang, String loadLang,
                                                                 double duration, @Nullable String videoTitle) {
        if (response == null || response.getResponseStatusValue() != 6 /* AUDIO_REQUESTED */) {
            return response;
        }
        Logger.printDebug(() -> "Yandex requested the audio (AUDIO_REQUESTED), sending fail-audio-js");
        if (!YandexTranslationService.reportAudioUnavailable(videoUrl, videoId, response.getTranslationId())) {
            return null;
        }
        return YandexTranslationService.translate(videoUrl, originalLang, loadLang, duration, false, videoTitle, false);
    }

    /**
     * Attaches the voice-over stream and takes the player away from the subtitle TTS fallback.
     *
     * @return true if this video and language pair is still the one the engine should be playing.
     */
    private static boolean attachYandexAudio(String videoId, String loadLang, String audioUrl) {
        if (!yandexStillRelevant(videoId) || !loadLang.equals(resolveTargetLang())) {
            return false;
        }
        Utils.runOnMainThread(() -> {
            if (!sessionEnabled || !Settings.VOT_ENABLED.get()
                    || !videoId.equals(currentVideoId) || !loadLang.equals(resolveTargetLang())) {
                return;
            }
            // Stop and clear the subtitle work before the stream starts: a late translation
            // callback would otherwise repopulate segments and speak over the voice-over.
            TranscriptTranslator.requestAbort();
            TTSPrefetcher.clear();
            stopTts();
            segments = new ArrayList<>();
            lastSpokenIndex = -1;
            YandexAudioEngine.INSTANCE.prepare(audioUrl);
            notifyStateChanged();
        });
        return true;
    }

    /** Reports how long Yandex expects the voice-over generation to take. */
    private static void showYandexWaitingToast(VideoTranslationResponse response) {
        String msg = response.getResponseMessage();
        if (msg != null && !msg.trim().isEmpty()) {
            Utils.showToastShort("⏳ " + msg);
            return;
        }
        int remaining = response.getRemainingTime();
        if (remaining >= 60) {
            Utils.showToastShort("⏳ Яндекс генерирует озвучку (~" + (remaining / 60) + " мин)");
        } else if (remaining > 0) {
            Utils.showToastShort("⏳ Яндекс генерирует озвучку (~" + remaining + " сек)");
        } else {
            Utils.showToastShort("⏳ Яндекс генерирует озвучку...");
        }
    }

    private static boolean isFinishedLike(VideoTranslationResponse response) {
        return response != null && response.getTranslationUrl() != null
                && !response.getTranslationUrl().isEmpty();
    }

    private static boolean isWaiting(VideoTranslationResponse response) {
        if (response == null) return false;
        int status = response.getResponseStatusValue();
        return status == 2 || status == 3;
    }

    private static boolean yandexStillRelevant(String videoId) {
        return videoId.equals(currentVideoId) && sessionEnabled && Settings.VOT_ENABLED.get()
                && !PlayerType.getCurrent().isNoneOrHidden() && !ShortsPlayerState.isOpen();
    }

    /** Lazily creates the System TTS instance and wires its completion listener. Idempotent. */
    public static void ensureTts() {
        Utils.verifyOnMainThread();
        if (tts != null) return;
        Logger.printDebug(() -> "ensureTts creating tts");

        tts = new TextToSpeech(Utils.getContext(), status -> Utils.runOnMainThreadNowOrLater(() -> {
            if (status != TextToSpeech.SUCCESS) {
                Logger.printDebug(() -> "TTS initialization failed: " + status);
                return;
            }
            updateTtsLanguage();

            // USAGE_ASSISTANCE_NAVIGATION_GUIDANCE plays TTS on a dedicated audio usage
            // so its volume is controlled independently of YouTube's media stream.
            tts.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());

            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String utteranceId) {
                }

                @Override
                public void onDone(String utteranceId) {
                    Utils.runOnMainThreadNowOrLater(() -> {
                        try {
                            if (utteranceId == null) return;
                            if (utteranceId.startsWith(VOT_TEST_ID_PREFIX)) {
                                String suffix = utteranceId.substring(VOT_TEST_ID_PREFIX.length());
                                String[] parts = suffix.split("_");
                                final long tId = Long.parseLong(parts[0]);
                                final long pId = Long.parseLong(parts[1]);
                                ttsEngine.clearBusy(pId);
                                if (tId == currentTestId) isTestSpeaking = false;
                            } else if (utteranceId.startsWith(VOT_ID_PREFIX)) {
                                long id = Long.parseLong(utteranceId.substring(VOT_ID_PREFIX.length()));
                                if (id == ttsEngine.getPlaybackId()) {
                                    ttsEngine.clearBusy(id);
                                    triggerNextSegmentCheck();
                                }
                            }
                        } catch (Exception ex) {
                            logError(() -> "Utterance listener onDone failure", ex);
                        }
                    });
                }

                @Deprecated
                @Override
                public void onError(String utteranceId) {
                    onDone(utteranceId);
                }
            });

            ttsReady = true;
        }));
    }

    private static void updateTtsLanguage() {
        Utils.verifyOnMainThread();
        if (tts == null) return;
        Locale locale = Locale.forLanguageTag(resolveTargetLang());
        final int result = tts.setLanguage(locale);
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            tts.setLanguage(Locale.ENGLISH);
        }
    }

    private static void speak(TranscriptSegment seg, int index) {
        Utils.verifyOnMainThread();
        Logger.printDebug(() -> "Speak: " + seg);
        String lang = resolveTargetLang();
        final float volume = Settings.VOT_TRANSLATION_VOLUME.get() / 100.0f;

        String voice = resolveVoice(lang);
        if (voice == null) return;

        final long speakFromMs = Math.max(lastVideoTimeMs, seg.playbackStartMs);
        final long availableMs = seg.playbackEndMs - speakFromMs;

        // Only the video clock may start speech. The prefetcher owns synthesis,
        // including the current slot. A late result just populates the cache.
        final boolean systemVoice = TTS_ENGINE_SYSTEM.equals(voice);
        byte[] cached = systemVoice ? null : TTSCache.get(currentVideoId, index, voice, lang, seg.text);
        if (!systemVoice && cached == null) {
            lastSpokenIndex = -1;
            return;
        }
        // Text without words, such as "...", has no audio.
        if (!systemVoice && cached.length == 0) {
            wasExplicitSeek = false;
            return;
        }

        // Exact if cached, otherwise estimated from char count.
        final long speechDurationMs = getSpeechDurationMs(seg, index, voice, lang);

        // A cold cache or a seek may put us well inside a slot. Match the
        // position the clip would have reached at its original fitted rate.
        long startTimeMs = 0;
        final long elapsedMs = speakFromMs - seg.playbackStartMs;
        if (!systemVoice && elapsedMs > SEEK_INTO_THRESHOLD_MS) {
            final float slotRate = calculateSpeechRate(speechDurationMs, seg.playbackEndMs - seg.playbackStartMs);
            startTimeMs = (long) (elapsedMs * slotRate);
            if (startTimeMs >= speechDurationMs) {
                wasExplicitSeek = false;
                return;
            }
        } else if (systemVoice && wasExplicitSeek && elapsedMs > SEEK_INTO_THRESHOLD_MS) {
            startTimeMs = Math.min(elapsedMs, speechDurationMs);
        }
        wasExplicitSeek = false;

        // Rate must be based on the audio that will actually play, not the full clip.
        final long remainingSpeechMs = Math.max(0, speechDurationMs - startTimeMs);
        final float rate = calculateSpeechRate(remainingSpeechMs, availableMs);
        ttsEndVideoTimeMs = speakFromMs + (long) (remainingSpeechMs / rate);
        currentTtsBaseRate = rate;
        lastAppliedPlaybackSpeed = VideoInformation.getPlaybackSpeed();

        if (systemVoice) {
            ensureTts();
            if (!ttsReady) {
                // Retry this segment after Android initializes System TTS.
                lastSpokenIndex = -1;
                ttsEndVideoTimeMs = 0;
                Logger.printDebug(() -> "Native TTS initializing, retry on next video tick");
                return;
            }
            updateTtsLanguage();
            PlayerVolumePatch.setDuckMultiplier(Settings.VOT_ORIGINAL_AUDIO_VOLUME.get() / 100.0f);
            tts.setSpeechRate(rate * VideoInformation.getPlaybackSpeed());
            Bundle params = new Bundle();
            params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume);
            final long id = ttsEngine.markBusy();
            // System TTS doesn't support seekTo, so it will always play from the start.
            tts.speak(seg.text, TextToSpeech.QUEUE_FLUSH, params, VOT_ID_PREFIX + id);
            return;
        }

        PlayerVolumePatch.setDuckMultiplier(Settings.VOT_ORIGINAL_AUDIO_VOLUME.get() / 100.0f);
        // Multiply by playback speed so TTS keeps pace with non-1.0x video.
        final float playbackRate = rate * VideoInformation.getPlaybackSpeed();
        final long playbackId = ttsEngine.markBusy();
        ttsEngine.play(cached, volume, playbackRate, startTimeMs, playbackId,
                VoiceOverTranslationPatch::triggerNextSegmentCheck);
    }

    private static void triggerNextSegmentCheck() {
        Utils.runOnMainThreadNowOrLater(() -> {
            if (VideoState.getCurrent() == VideoState.PLAYING) {
                videoTimeChanged(VideoInformation.getVideoTime());
            }
        });
    }

    /**
     * Pushes a new MediaPlayer rate when video speed changes mid-utterance so the listener
     * doesn't wait for the current one to finish. No-op for System TTS (Android TextToSpeech
     * cannot change rate in-flight; the next utterance picks up the new value).
     */
    private static void propagatePlaybackSpeedIfChanged() {
        // The subtitle TTS fallback can be speaking while Yandex generates the voice-over, so
        // route by who actually owns the player rather than by the configured provider.
        final boolean yandexOwnsPlayer = YANDEX_SERVICE.equals(Settings.VOT_TRANSLATION_SERVICE.get())
                && YandexAudioEngine.INSTANCE.hasAudioSession();
        if (lastAppliedPlaybackSpeed < 0 && !yandexOwnsPlayer) return;
        final float current = VideoInformation.getPlaybackSpeed();
        if (current == lastAppliedPlaybackSpeed) return;
        lastAppliedPlaybackSpeed = current;
        if (yandexOwnsPlayer) {
            YandexAudioEngine.INSTANCE.setSpeed(current);
            return;
        }
        ttsEngine.setPlaybackRate(currentTtsBaseRate * current);
    }

    /**
     * Returns a speech rate multiplier that fits {@code speechDurationMs} into {@code availableMs}.
     * Never slows below normal speed and is capped by the user-configured max rate.
     */
    private static float calculateSpeechRate(long speechDurationMs, long availableMs) {
        final float maxRate = Settings.VOT_MAX_SPEECH_RATE.get() / 10.0f;
        if (availableMs <= 0) return maxRate;
        return Math.max(MIN_SPEECH_RATE, Math.min(maxRate, speechDurationMs / (float) availableMs));
    }

    private static long getSpeechDurationMs(TranscriptSegment seg, int index, String voice, String lang) {
        long duration = seg.durationMs;
        if (duration <= 0) {
            duration = TTSCache.getDuration(currentVideoId, index, voice, lang, seg.text);
            if (duration > 0) seg.durationMs = duration;
        }
        return duration > 0 ? duration : (long) seg.text.length() * TTSEngine.ESTIMATED_MS_PER_CHAR;
    }

    /**
     * Called when the video position is programmatically seeked (e.g. SponsorBlock).
     * Stops any in-progress TTS immediately, regardless of how short the jump was,
     * so stale audio never plays over the new video position.
     */
    public static void onVideoSeeked() {
        Logger.printDebug(() -> "onVideoSeeked");
        Utils.verifyOnMainThread();
        wasExplicitSeek = true;

        // If no segment is mid-playback there is nothing to stop or preserve. This also
        // skips the redundant work when videoTimeChanged's jump detection just handled
        // this same seek (it resets lastSpokenIndex to -1).
        if (lastSpokenIndex < 0) return;

        // Check if the seek was within the current segment. If so, let videoTimeChanged
        // handle the restart/seek-into logic to avoid a jarring stop and restart.
        boolean insideSameSegment = false;
        if (lastSpokenIndex < segments.size()) {
            TranscriptSegment seg = segments.get(lastSpokenIndex);
            if (lastVideoTimeMs >= seg.playbackStartMs && lastVideoTimeMs < seg.playbackEndMs) {
                insideSameSegment = true;
            }
        }

        if (!insideSameSegment) {
            stopTtsPreservingMultiplier();
            lastSpokenIndex = -1;
        }
    }

    /** @return Short sample sentence in the current target language; used by voice preview. */
    public static String getTestString() {
        Locale locale = Locale.forLanguageTag(resolveTargetLang());
        return ResourceUtils.getStringByLocale("morphe_vot_tts_sample", locale);
    }

    /**
     * Synthesizes and plays a short test phrase with the given voice.
     * If the engine is already speaking the same voice, stops it.
     */
    static void testSpeak(String voiceId) {
        Logger.printDebug(() -> "testSpeak: " + voiceId);
        Utils.verifyOnMainThread();

        final boolean wasSameVoice = isTestSpeaking && voiceId.equals(lastTestVoiceId);
        stopTts();
        if (wasSameVoice) return;

        final long testId = ++currentTestId;
        isTestSpeaking = true;
        lastTestVoiceId = voiceId;

        final float volume = Settings.VOT_TRANSLATION_VOLUME.get() / 100.0f;

        if (TTS_ENGINE_SYSTEM.equals(voiceId)) {
            ensureTts();
            if (!ttsReady) {
                isTestSpeaking = false;
                return;
            }
            updateTtsLanguage();
            PlayerVolumePatch.setDuckMultiplier(Settings.VOT_ORIGINAL_AUDIO_VOLUME.get() / 100.0f);
            Bundle params = new Bundle();
            params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume);
            tts.setSpeechRate(1.0f);
            final long pId = ttsEngine.markBusy();
            tts.speak(getTestString(), TextToSpeech.QUEUE_FLUSH, params,
                    VOT_TEST_ID_PREFIX + testId + "_" + pId);
            return;
        }

        String lang = resolveTargetLang();
        String sample = getTestString();
        byte[] cached = TTSCache.getPreview(voiceId, lang, sample);
        if (cached != null) {
            PlayerVolumePatch.setDuckMultiplier(Settings.VOT_ORIGINAL_AUDIO_VOLUME.get() / 100.0f);
            final long id = ttsEngine.markBusy();
            ttsEngine.play(cached, volume, id, () -> updateIsTestSpeaking(testId));
            return;
        }

        PlayerVolumePatch.setDuckMultiplier(Settings.VOT_ORIGINAL_AUDIO_VOLUME.get() / 100.0f);
        ttsEngine.speak(sample, voiceId, lang, volume, () -> updateIsTestSpeaking(testId));
    }

    private static void updateIsTestSpeaking(long testId) {
        Utils.verifyOnMainThread();
        if (testId == currentTestId) isTestSpeaking = false;
    }

    private static void stopTts() {
        stopTtsInternal();
        PlayerVolumePatch.clearDuckMultiplier();
    }

    /**
     * Stops TTS while keeping the current ducking multiplier. Seek handlers use this so the
     * old AudioTrack (still draining buffered samples) is not briefly pushed to 100% between
     * the multiplier clear and the next speak() reapplying it - audible as a click.
     */
    private static void stopTtsPreservingMultiplier() {
        stopTtsInternal();
    }

    private static void stopTtsInternal() {
        Utils.verifyOnMainThread();
        Logger.printDebug(() -> "stopTts");
        isTestSpeaking = false;
        ttsEngine.stop();
        if (tts != null) {
            try {
                tts.stop();
            } catch (Exception ignored) {}
        }
        YandexAudioEngine.INSTANCE.stop();
        lastSpokenIndex = -1;
        ttsEndVideoTimeMs = 0;
        scheduledCheckForSegmentStartMs = -1;
        currentTtsBaseRate = 1.0f;
        lastAppliedPlaybackSpeed = -1f;
    }

    /**
     * @return BCP-47 language code(pt-BR, pt-PT, en-US, etc).
     */
    static String resolveTargetLang() {
        return Settings.VOT_CAPTION_LANGUAGE.isSetToDefault()
                ? Locale.getDefault().toLanguageTag()
                : Settings.VOT_CAPTION_LANGUAGE.get();
    }

    /**
     * @param lang ISO 639 (pt) or BCP 47 (pt-BR).
     */
    static String resolveVoice(String lang) {
        if (Settings.VOT_USE_NATIVE_TTS.get()) return TTS_ENGINE_SYSTEM;
        String edgeVoice = VoiceCatalog.resolveResponding(lang, Settings.VOT_TTS_VOICE_TYPE.get());
        // Do not persist the temporary fallback: retain the user's Edge voice choice.
        return edgeVoice != null ? edgeVoice : TTS_ENGINE_SYSTEM;
    }

    static void notifyVoiceUnavailable(String voiceId) {
        VoiceCatalog.setNotResponding(voiceId);
        Utils.showSnackbarLong(str("morphe_vot_voice_unavailable", VoiceCatalog.getDisplayName(voiceId),
                VoiceCatalog.getDisplayName(resolveVoice(resolveTargetLang()))));
    }

    static void notifyHttpError(int statusCode) {
        if (statusCode < 400 || statusCode >= 500) return;
        if (!Settings.VOT_SHOW_HTTP_ERROR_DIALOG.get()) return;
        if (httpErrorDialogShownThisVideo) return;
        httpErrorDialogShownThisVideo = true;
        Utils.runOnMainThread(() -> {
            Activity activity = Utils.getActivity();
            if (!ActivityUtils.isActive(activity)) return;
            showHttpErrorDialog(activity, statusCode);
        });
    }

    static void notifyOpenRouterError(int httpCode, String errorBody) {
        if (httpErrorDialogShownThisVideo) return;
        httpErrorDialogShownThisVideo = true;
        if (TranscriptTranslator.isOpenRouterCreditsError(httpCode, errorBody)) {
            Utils.runOnMainThread(() -> {
                Activity activity = Utils.getActivity();
                if (!ActivityUtils.isActive(activity)) return;
                showOpenRouterCreditsDialog(activity);
            });
        } else {
            Utils.showSnackbarLong(str("morphe_vot_openrouter_error", httpCode));
        }
    }

    private static void showOpenRouterCreditsDialog(Activity activity) {
        Utils.verifyOnMainThread();
        try {
            new CustomDialog.Builder(activity)
                    .setTitle(str("morphe_vot_openrouter_credits_title"))
                    .setMessage(str("morphe_vot_openrouter_credits_message"))
                    .setOkButton()
                    .setNeutralButton(str("morphe_vot_openrouter_open_website"),
                            () -> Utils.openLink("https://openrouter.ai/credits"))
                    .show();
        } catch (Exception ex) {
            logError(() -> "showOpenRouterCreditsDialog failure", ex);
        }
    }

    static void notifyMyMemoryError(int responseStatus, @Nullable String details) {
        if (httpErrorDialogShownThisVideo) return;
        httpErrorDialogShownThisVideo = true;
        if (TranscriptTranslator.isMyMemoryQuotaError(responseStatus, details)) {
            String nextAvailableAt = formatNextAvailableClockTime(
                    TranscriptTranslator.parseMyMemoryNextAvailableMinutes(details));
            Utils.runOnMainThread(() -> {
                Activity activity = Utils.getActivity();
                if (!ActivityUtils.isActive(activity)) return;
                showMyMemoryQuotaDialog(activity, nextAvailableAt);
            });
        } else {
            Utils.showSnackbarLong(str("morphe_vot_mymemory_error", responseStatus));
        }
    }

    /**
     * Converts a wait duration to the wall-clock time the quota will reset, formatted as
     * {@code HH:mm} in the device locale. Returns null when the duration is unknown so the
     * dialog can omit the "next available at" line.
     */
    @Nullable
    private static String formatNextAvailableClockTime(@Nullable Long waitMinutes) {
        if (waitMinutes == null) return null;
        Calendar c = Calendar.getInstance();
        c.add(Calendar.MINUTE, waitMinutes.intValue());
        return String.format(Locale.getDefault(), "%02d:%02d",
                c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE));
    }

    private static void showMyMemoryQuotaDialog(Activity activity, @Nullable String nextAvailableAt) {
        Utils.verifyOnMainThread();
        try {
            // Show a different body depending on whether the user already gets the 10x
            // limit via an email - otherwise we'd suggest adding what's already there.
            final boolean emailSet = !Settings.VOT_MYMEMORY_EMAIL.get().trim().isEmpty();
            String message = emailSet
                    ? str("morphe_vot_mymemory_quota_message_with_email")
                    : str("morphe_vot_mymemory_quota_message_no_email");
            if (nextAvailableAt != null) {
                message = str("morphe_vot_mymemory_quota_next_available", nextAvailableAt)
                        + "\n\n" + message;
            }
            new CustomDialog.Builder(activity)
                    .setTitle(str("morphe_vot_mymemory_quota_title"))
                    .setMessage(message)
                    .setOkButton()
                    .show();
        } catch (Exception ex) {
            logError(() -> "showMyMemoryQuotaDialog failure", ex);
        }
    }

    private static void showHttpErrorDialog(Activity activity, int statusCode) {
        Utils.verifyOnMainThread();
        try {
            new CustomDialog.Builder(activity)
                    .setTitle(str("morphe_vot_http_error_title"))
                    .setMessage(str("morphe_vot_http_error_message", statusCode))
                    .setOkButton()
                    .setNeutralButton(str("morphe_do_not_show_again"),
                            () -> Settings.VOT_SHOW_HTTP_ERROR_DIALOG.save(false))
                    .show();
        } catch (Exception ex) {
            logError(() -> "showHttpErrorDialog failure", ex);
        }
    }

    public static void fetchOpenRouterModelCost(String model, Consumer<Float> onResult) {
        TranscriptTranslator.fetchOpenRouterModelCost(model, onResult);
    }

    public static String formatOpenRouterCostPerHundredHours(float cost) {
        if (cost == 0) {
            return str("morphe_vot_cost_free");
        }

        String costString;
        if (cost < 0.001f) {
            costString = "< $0.001";
        } else {
            String format;
            if (cost < 0.01f) {
                format = "$%.3f";
            } else {
                format = "$%.2f";
            }
            costString = String.format(Locale.US, format, cost);
        }

        return str("morphe_vot_cost_per_hour", costString);
    }

    static void logError(Logger.LogMessage message, @Nullable Exception ex) {
        if (Logger.isDebugEnabled()) Logger.printException(message, ex);
        else Logger.printInfo(message, ex);
    }
}
