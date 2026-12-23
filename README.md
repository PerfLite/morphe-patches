<div align="center">

<img src="assets/banner.svg" alt="YouTube Patches" width="100%">

<p>
  <a href="#english">🇬🇧 English</a> ·
  <a href="#русский">🇷🇺 Русский</a>
</p>

<p>
  <img src="https://img.shields.io/github/v/release/PerfLite/morphe-patches?style=flat-square" alt="release">
  <img src="https://img.shields.io/github/license/PerfLite/morphe-patches?style=flat-square" alt="license">
  <img src="https://img.shields.io/github/languages/top/PerfLite/morphe-patches?style=flat-square" alt="language">
  <img src="https://img.shields.io/github/stars/PerfLite/morphe-patches?style=flat-square" alt="stars">
  <img src="https://img.shields.io/github/downloads/PerfLite/morphe-patches/total?style=flat-square" alt="downloads">
</p>

<p>
  <a href="https://github.com/PerfLite/morphe-patches/releases/latest"><b>⬇️ Download / Скачать</b></a> ·
  <a href="https://github.com/PerfLite/morphe-patches/releases">📦 All releases / Все релизы</a>
</p>

</div>

## ⬇️ Download / Скачать

| File / Файл | Description / Описание | Link / Ссылка |
|---|---|---|
| `patches-2.4.0.mpp` | Morphe patches bundle for YouTube · Набор патчей Morphe для YouTube | [Download](https://github.com/PerfLite/morphe-patches/releases/latest/download/patches-2.4.0.mpp) |

> Older versions and changelogs: [Releases](https://github.com/PerfLite/morphe-patches/releases) ·
> Старые версии и список изменений: [Релизы](https://github.com/PerfLite/morphe-patches/releases)

---

## English

Morphe patches bundle for YouTube with integrated Voice-Over Translation (Yandex neural dubbing), ad blocking, SponsorBlock, Return YouTube Dislike, and modern UI enhancements.

### Features

- **Voice-over translation (VOT):** Neural video dubbing powered by Yandex TTS with built-in VOT Worker proxy support (`vot-worker.eu.cc`) and HTTP 429 rate limit fixes.
- **Ad blocking:** Removes video ads, banners, and promotional components across feed and player.
- **SponsorBlock & Return YouTube Dislike:** Skips sponsor segments and restores dislike counters.
- **Modern UI & Controls:** Bilingual captions, docked miniplayer, glass navigation bar, and playback speed gestures.
- **In-App Downloads:** Export in-app downloaded videos directly to device storage.

### Install

Add the repository in Morphe Manager as an external source:

```
https://github.com/PerfLite/morphe-patches
```

Or install manually:
1. Download `patches-2.4.0.mpp` from [Releases](https://github.com/PerfLite/morphe-patches/releases/latest).
2. Import the bundle into Morphe Manager.
3. Select supported YouTube APK (e.g., 21.30.216) and patch.

### Build

```bash
./gradlew :patches:buildAndroid :patches:generatePatchesList -x test
```

### License

GPL-3.0 — see [LICENSE](LICENSE).

<p align="right"><a href="#english">↑ Back to top</a> · <a href="#русский">Русский ↓</a></p>

---

## Русский

Набор патчей Morphe для Android-клиента YouTube со встроенным закадровым переводом (нейросетевая озвучка Яндекс), блокировкой рекламы, SponsorBlock, Return YouTube Dislike и расширенными возможностями интерфейса.

### Возможности

- **Закадровый перевод видео (VOT):** Нейросетевая озвучка от Яндекса со встроенной поддержкой прокси VOT Worker (`vot-worker.eu.cc`) для обхода ограничений и ошибок HTTP 429.
- **Блокировка рекламы:** Полное удаление видеорекламы, промо-блоков и рекламных баннеров в ленте и плеере.
- **SponsorBlock и Return YouTube Dislike:** Автоматический пропуск спонсорских вставок и отображение количества дизлайков.
- **Интерфейс и управление:** Двуязычные субтитры, стеклянный навбар, настраиваемый миниплеер и гибкое управление скоростью жестами.
- **Встроенные загрузки:** Экспорт загруженных внутри приложения видео напрямую в память устройства.

### Установка

Добавьте репозиторий в Morphe Manager как источник:

```
https://github.com/PerfLite/morphe-patches
```

Или вручную:
1. Скачайте `patches-2.4.0.mpp` со страницы [Релизы](https://github.com/PerfLite/morphe-patches/releases/latest).
2. Импортируйте файл бандла в Morphe Manager.
3. Выберите поддерживаемый APK YouTube (например, 21.30.216) и запустите патчинг.

### Сборка

```bash
./gradlew :patches:buildAndroid :patches:generatePatchesList -x test
```

### Лицензия

GPL-3.0 — см. [LICENSE](LICENSE).

<p align="right"><a href="#русский">↑ Наверх</a> · <a href="#english">English ↑</a></p>

---

## 🩹 Patches list

<!-- PATCHES_START -->
> **[v2.7.0](https://github.com/PerfLite/morphe-patches/releases/tag/v2.7.0)**&nbsp;&nbsp;•&nbsp;&nbsp;`main`&nbsp;&nbsp;•&nbsp;&nbsp;150 patches total
<details>
<summary>📦 YouTube&nbsp;&nbsp;•&nbsp;&nbsp;145 patches</summary>
<br>

**🎯 Supported versions:**

| 🧪&nbsp;21.50.524 | 🧪&nbsp;21.49.128 | 🧪&nbsp;21.47.485 | 21.35.448 | 21.28.208 | 21.23.492 | 20.26.46 |
| :---: | :---: | :---: | :---: | :---: | :---: | :---: |

| 💊&nbsp;Patch | 📜&nbsp;Description | ⚙️&nbsp;Options |
|----------|----------------|-----------|
| [AI channel filter](#ai-channel-filter) | Adds options to hide videos from channels flagged as AI-generated by the AiSList community list and to report AI channels from the video menu. |  |
| [Add to queue](#add-to-queue) | Adds a video queue to the feed flyout menu, using either the Morphe queue or a native queue that uses YouTube's playlist interface. |  |
| [Ambient mode](#ambient-mode) | Adds Enhanced Ambient mode, Shorts ambient mode, ambient colors for the home page and channel pages, and options to force Ambient mode on, bypass its power saving restrictions, and disable it entirely or in fullscreen. |  |
| [Android Auto parked app mode](#android-auto-parked-app-mode) | Declares YouTube a parked video app, so Android Auto and DriveDeck list it on the car screen by themselves. Android Auto still needs Unknown sources in its developer settings for a patched app. | • Declare as a game |
| [App refresh rate](#app-refresh-rate) | Adds an option to change the app refresh rate. |  |
| [Ask flyout menu](#ask-flyout-menu) | Adds a video menu entry that opens Ask for the video and summarizes the video. This patch works with YouTube 21.16.256 and newer. |  |
| [Autoplay control](#autoplay-control) | Adds a player button and a rule for the next video: playlists and queues go on, a Mix stops after a number of videos, a suggested video never plays. |  |
| [Bypass image region restrictions](#bypass-image-region-restrictions) | Adds an option to use a different host for user avatar and channel images and can fix missing images that are blocked in some countries. |  |
| [Bypass link redirects](#bypass-link-redirects) | Adds an option to bypass redirects and open the original link directly. |  |
| [Captions](#captions) | Adds options to disable captions from being automatically enabled, select a preferred and a secondary caption language, add more auto-translate languages, show captions in stable blocks and in picture-in-picture, and copy or search the transcript. Stable blocks and bilingual captions work with YouTube 21.15 and newer, on Android 10 and newer. |  |
| [Casting](#casting) | Adds options to keep the Cast session connected when selecting a different video or closing the player, and to cast without ads. Casting without ads requires YouTube 21.23 or newer. |  |
| [Change form factor](#change-form-factor) | Adds options to change the UI appearance to a phone, tablet, or automotive device, and to use the automotive layout and auto-hide the navigation bar on a car display. |  |
| [Change header](#change-header) | Adds an option to change the header logo in the top left corner of the app. | • Custom header logo |
| [Change picture-in-picture actions](#change-picture-in-picture-actions) | Adds options to change the buttons shown in picture-in-picture mode. |  |
| [Change start page](#change-start-page) | Adds an option to set which page the app opens in instead of the homepage. |  |
| [Channel search](#channel-search) | Adds an option to search inside the channel that is currently open instead of searching all of YouTube. |  |
| [Channel whitelist](#channel-whitelist) | Adds options to allow whitelisting specific channels to show ads or override playback speeds. |  |
| [Check watch history domain name resolution](#check-watch-history-domain-name-resolution) | Checks if the device DNS server is preventing user watch history from being saved. |  |
| [Comment search](#comment-search) | Adds a button to the comments to show only the loaded comments that contain the searched words. |  |
| [Copy text](#copy-text) | Adds options to copy the video title and comments, and to select text of video descriptions and posts, by tapping and holding them. |  |
| [Copy video link](#copy-video-link) | Adds options to display buttons in the video player to copy video links, and an item to the menu of the Shorts player. |  |
| [Custom branding](#custom-branding) | Adds options to change the app icon and app name. For mounted (root) installations the branding is applied while patching, because it cannot be changed from the app settings. | • App name<br>• Custom icon<br>• App icon |
| [Custom font](#custom-font) | Adds an option to show the app with the device system font or a custom TTF or OTF font file instead of YouTube Sans. |  |
| [Custom player overlay opacity](#custom-player-overlay-opacity) | Adds an option to change the opacity of the video player background when player controls are visible. |  |
| [Daily video limit](#daily-video-limit) | Adds an option to hide the Home and Subscriptions feeds once a number of videos is watched in a day. |  |
| [DeArrow](#dearrow) | Adds options to replace video thumbnails and titles using the DeArrow API, or replace video thumbnails with image captures from the video. |  |
| [Disable DRC audio](#disable-drc-audio) | Adds options to disable DRC (Dynamic Range Compression) audio and loudness normalization. |  |
| [Disable QUIC protocol](#disable-quic-protocol) | Adds an option to disable QUIC (Quick UDP Internet Connections) network protocol. |  |
| [Disable Shorts resuming on startup](#disable-shorts-resuming-on-startup) | Adds an option to disable Shorts from resuming on app startup when Shorts were last being watched. |  |
| [Disable auto feed refresh](#disable-auto-feed-refresh) | Adds options to stop the Home and Subscriptions feeds and the playlists from refreshing automatically after they become outdated, and to stop the Home feed from refreshing when the Home button is tapped. |  |
| [Disable continue watching prompt](#disable-continue-watching-prompt) | Adds an option to keep autoplay going instead of pausing with a "Continue watching" prompt after a period of inactivity, or to always show the autoplay countdown at the end of the video. |  |
| [Disable double tap actions](#disable-double-tap-actions) | Adds an option to disable player double tap gestures. |  |
| [Disable fullscreen gestures](#disable-fullscreen-gestures) | Adds options to selectively disable gestures for entering and exiting fullscreen mode, and to disable pinch-to-zoom. |  |
| [Disable haptic feedback](#disable-haptic-feedback) | Adds an option to disable haptic feedback in the player for various actions. |  |
| [Disable layout updates](#disable-layout-updates) | Adds an option to disable server side layout updates and use an older UI. |  |
| [Disable player popup panels](#disable-player-popup-panels) | Adds an option to disable panels (such as live chat) from opening automatically. |  |
| [Disable playlist autoplay](#disable-playlist-autoplay) | Adds an option to stop a playlist from automatically advancing to the next video. |  |
| [Disable post history](#disable-post-history) | Adds an option to stop community posts you open or scroll past from being added to your YouTube history. |  |
| [Disable rolling number animations](#disable-rolling-number-animations) | Adds an option to disable rolling number animations of video view count, user likes, and upload time. |  |
| [Disable scrolling speed limit](#disable-scrolling-speed-limit) | Adds an option to remove limits of how fast the home and subscription feed can be scrolled. |  |
| [Disable sign in to TV popup](#disable-sign-in-to-tv-popup) | Adds options to disable the popups asking to sign into or connect to a TV on the same local network. |  |
| [Disable video codecs](#disable-video-codecs) | Adds options to disable or force HDR, and to disable VP9 or AV1 codecs. |  |
| [Discord Rich Presence](#discord-rich-presence) | Adds an option to show the playing song or video on your Discord profile. |  |
| [Double tap to seek](#double-tap-to-seek) | Adds additional double-tap to seek values to the YouTube settings menu. |  |
| [Download post images](#download-post-images) | Adds a button and a menu item to download the images and GIFs of posts. |  |
| [Downloads](#downloads) | Adds support to download videos with an external downloader app using the in-app download button or a video player action button, adds an option to download videos in-app, and exports saved videos to the device. |  |
| [Enable Shorts scrolling in incognito](#enable-shorts-scrolling-in-incognito) | Adds an option to scroll through Shorts while in incognito mode. |  |
| [Enable debugging](#enable-debugging) | Adds options for debugging and exporting Morphe logs to the clipboard. |  |
| [Exit fullscreen mode](#exit-fullscreen-mode) | Adds options to automatically exit fullscreen mode when a video reaches the end. |  |
| [Feed card layout](#feed-card-layout) | Adds an option to show or hide the card layout of feed videos, which YouTube sends as an A/B test. |  |
| [Feed video actions](#feed-video-actions) | Adds a Watch later button to video thumbnails in feeds, and opens the video menu by tapping and holding anywhere on a video. |  |
| [Feed view count](#feed-view-count) | Adds the view count to the bottom left of the thumbnails of feed videos. |  |
| [Force animations](#force-animations) | Adds an option to always turn on or off the app animations that YouTube can turn off, such as the player transitions, to animate the floating menus and the cursor of the search bar, and to move the seekbar progress continuously while the video plays. |  |
| [Force fullscreen landscape](#force-fullscreen-landscape) | Adds an option to rotate the player to landscape when entering fullscreen mode on tablets and other large screen devices. |  |
| [Force original audio](#force-original-audio) | Adds an option to always use the original audio track. |  |
| [Fullscreen playlist panel](#fullscreen-playlist-panel) | Adds an option to show the playlist panel over the fullscreen player on tablets, instead of exiting fullscreen. |  |
| [Fullscreen video scale](#fullscreen-video-scale) | Adds options to stretch or zoom videos to fill the screen in fullscreen mode, or to align videos to the top or bottom of the screen. |  |
| [Ghost mode](#ghost-mode) | Adds a ghost mode to watch videos without affecting YouTube watch history or recommendations. |  |
| [Glass menus](#glass-menus) | Adds an option to show the menus as frosted glass, with the content behind the menu blurred. This patch works on Android 12 and newer. |  |
| [Glass player control buttons](#glass-player-control-buttons) | Adds an option to draw the background of the player control buttons, of the video time, of the fullscreen quick actions and of the SponsorBlock skip buttons as frosted glass. |  |
| [Glass thumbnail badges](#glass-thumbnail-badges) | Adds an option to draw the badges on the thumbnails of feed videos as frosted glass. |  |
| [GmsCore support](#gmscore-support) | Allows the app to work without root by using a different package name when patched using a GmsCore instead of Google Play Services. |  |
| [Hide Shorts components](#hide-shorts-components) | Adds options to hide components related to Shorts. | • Hide Shorts app shortcut<br>• Hide Shorts widget |
| [Hide ads](#hide-ads) | Adds options to hide general ads, Premium promotions and video ads. |  |
| [Hide autoplay preview](#hide-autoplay-preview) | Adds an option to hide the autoplay preview at the end of videos. |  |
| [Hide end screen cards](#hide-end-screen-cards) | Adds an option to hide suggested video cards at the end of videos. |  |
| [Hide end screen suggested video](#hide-end-screen-suggested-video) | Adds an option to hide the suggested video at the end of videos. |  |
| [Hide info cards](#hide-info-cards) | Adds an option to hide info cards that creators add in the video player. |  |
| [Hide layout components](#hide-layout-components) | Adds options to hide general layout components. |  |
| [Hide music playlists](#hide-music-playlists) | Adds an option to hide music playlists from the Save to playlist menu. Music playlists are selected in the settings or marked with the menu of a playlist page, or have one of a list of words in their name. |  |
| [Hide player flyout menu components](#hide-player-flyout-menu-components) | Adds options to hide menu components that appear when pressing the gear icon in the video player. |  |
| [Hide player overlay buttons](#hide-player-overlay-buttons) | Adds options to hide the player Cast, Autoplay, Captions, Previous & Next buttons, and to hide or change the opacity of the player control buttons background. |  |
| [Hide related video overlay](#hide-related-video-overlay) | Adds an option to hide the related video overlay shown when swiping up in fullscreen. |  |
| [Hide related videos](#hide-related-videos) | Adds options to hide related videos. |  |
| [Hide status bar](#hide-status-bar) | Adds options to hide the system status bar, always or only in the tabletop mode of foldable devices. Swipe down from the top edge to show it for a moment. |  |
| [Hide timestamp](#hide-timestamp) | Adds an option to hide the timestamp in the bottom left of the video player. |  |
| [Hide video action buttons](#hide-video-action-buttons) | Adds options to hide video action buttons in fullscreen and portrait modes. |  |
| [Hold gesture](#hold-gesture) | Adds options to change the playback speed, to keep it and to run actions by dragging after tapping and holding the video player. |  |
| [Keyboard shortcuts](#keyboard-shortcuts) | Adds options to control the player from a hardware keyboard, using the same keys the website does. |  |
| [Loop count](#loop-count) | Adds a player settings menu item to choose how many times the app loops a video, before it plays the next video. In a playlist, the loop count is remembered for each video. |  |
| [Loop video](#loop-video) | Adds an option to loop videos and display loop video button in the video player. |  |
| [Mark as watched](#mark-as-watched) | Adds an item to the menus of videos in the feeds that adds the video to your watch history without playing it. |  |
| [Media notification controls](#media-notification-controls) | Adds options to disable the seekbar and previous/next buttons in the media notification and headphone controls. |  |
| [Miniplayer](#miniplayer) | Adds options to change the in-app minimized player. Patching 21.28.208 and lower has more miniplayer types to choose from. |  |
| [Mute button](#mute-button) | Adds an option to show a player button that mutes the video audio. |  |
| [Navigation bar](#navigation-bar) | Adds options to hide and change the bottom navigation bar (such as the Shorts button) and the upper navigation toolbar. | • Hide Search app shortcut<br>• Hide Subscriptions app shortcut |
| [Network proxy](#network-proxy) | Adds settings to route supported network requests through an HTTP or HTTPS proxy. Including this patch may cause connectivity problems on certain devices |  |
| [Niconico comments](#niconico-comments) | Adds an option to show live chat and chat replay as comments that scroll across the video. |  |
| [On-the-go player](#on-the-go-player) | Adds an option to open a panel with large playback controls from the On-the-go item of the video player menu. While the panel is open, the lock screen media controls have seek buttons. |  |
| [Open Shorts in regular player](#open-shorts-in-regular-player) | Adds options to open Shorts in the regular video player. |  |
| [Open channel of live avatar](#open-channel-of-live-avatar) | Adds an option to prevent a channel's current live video from opening when tapping its avatar. |  |
| [Open links externally](#open-links-externally) | Adds an option to always open links in your browser instead of with the in-app browser. |  |
| [Open post images in fullscreen](#open-post-images-in-fullscreen) | Adds an option to open the images of posts in fullscreen with one tap, instead of the posts feed. |  |
| [Open shared links](#open-shared-links) | Adds YouTube to the share menu of other apps, to open YouTube links in shared text. |  |
| [Open system share sheet](#open-system-share-sheet) | Adds an option to always open the system share sheet instead of the in-app share sheet. |  |
| [Open videos fullscreen](#open-videos-fullscreen) | Adds options to automatically open videos in fullscreen portrait or landscape mode. |  |
| [Override YouTube Music buttons](#override-youtube-music-buttons) | Overrides YouTube Music buttons to open Morphe Music or any compatible third-party client. |  |
| [Picture-in-picture button](#picture-in-picture-button) | Adds an option to display a picture-in-picture button in the video player. |  |
| [Play all](#play-all) | Adds an option to play all the videos from a channel and to display play all button in the video player. |  |
| [Playback buffer](#playback-buffer) | Adds an option to change the video playback buffer size. |  |
| [Playback in feeds](#playback-in-feeds) | Adds the 'Playback in feeds' setting of YouTube to the Morphe settings, where it is always available even if YouTube hides it, and an option to show the seek buttons of the videos that play in feeds. |  |
| [Playback speed](#playback-speed) | Adds options to customize available playback speeds, set a default playback speed, and show a speed dialog button in the video player. |  |
| [Player icon style](#player-icon-style) | Adds an option to change the style of the player button icons. | • Custom icons |
| [Playlist button](#playlist-button) | Adds an option to display a button in the video player that opens the playlist panel. |  |
| [Playlist cleanup](#playlist-cleanup) | Adds an item to the menus of playlists and to the settings that removes many videos of a playlist at once. |  |
| [Playlist improvements](#playlist-improvements) | Adds options to widen playlist drag handles, reorder videos by long press, hide removal confirmations, and restore the old button that opens the playlist below the player. |  |
| [Playlist search](#playlist-search) | Adds a button to playlist pages to search the videos of that playlist, and a search field to the Save to playlist menu to find a playlist by its name. |  |
| [PoToken provider](#potoken-provider) | Adds option to get PoToken using an external PoToken minter app. |  |
| [Reload video](#reload-video) | Adds an option to display reload video button in the video player. |  |
| [Remember live stream playback position](#remember-live-stream-playback-position) | Adds an option to remember the playback position of an ongoing live stream and resume from there when reopening that live stream. |  |
| [Remove background playback restrictions](#remove-background-playback-restrictions) | Removes restrictions on background playback, including playing kids videos in the background. |  |
| [Remove viewer discretion dialog](#remove-viewer-discretion-dialog) | Adds an option to remove the dialog that appears when opening a video that has been age-restricted by accepting it automatically. This does not bypass the age restriction. |  |
| [Replay slower button](#replay-slower-button) | Adds options to rewind and play part of the video at a slower speed, with a player button or by swiping left on the video. |  |
| [Restore home feed](#restore-home-feed) | Adds an option to show an undo button after the Home feed is refreshed, which brings back the feed the refresh replaced. |  |
| [Restore original titles](#restore-original-titles) | Adds an option to show the original video titles, video descriptions and channel descriptions instead of the auto-translated ones. |  |
| [Return YouTube Dislike](#return-youtube-dislike) | Adds an option to show the dislike count of videos with Return YouTube Dislike, and the like count and like ratio on the thumbnails of feed videos. |  |
| [Return YouTube Username](#return-youtube-username) | Adds an option to show channel names instead of handles in comments, below the video title and in Shorts. |  |
| [Reverse playlist autoplay](#reverse-playlist-autoplay) | Adds an option to autoplay playlists in reverse order, from the last video to the first. |  |
| [Sanitize sharing links](#sanitize-sharing-links) | Removes the tracking query parameters from shared links. |  |
| [Save to Watch later](#save-to-watch-later) | Adds an option to display save to Watch later button in the video player, and adds a setting to redirect Watch later saves to a playlist of your choice. |  |
| [Seekbar](#seekbar) | Adds options to show old seekbar thumbnails, disable precise seeking when swiping up on the seekbar, slide to seek instead of playing at 2x speed when pressing and holding, tapping the player seekbar to seek, hiding the video player seekbar, enabling seeking in live streams, customizing the seekbar thumb with an image or GIF, expanding the live stream DVR duration, and scrubbing through feed video thumbnails to open a video at the selected time. |  |
| [Series tracking](#series-tracking) | Adds a series library to History with local progress and episode continuation. This patch works with YouTube 21.02 and newer. |  |
| [Settings assistant](#settings-assistant) | Adds AI search to the settings search: describe what you want to do, and on-device Gemini Nano or a downloaded AI model finds the settings. |  |
| [Settings menu filter](#settings-menu-filter) | Adds an option to hide items on the standard YouTube settings screen by their visible name. |  |
| [Shorts action buttons](#shorts-action-buttons) | Adds Clear Screen and Download buttons and the view count to the Shorts player. The Clear Screen button works with YouTube 21.20 and newer. |  |
| [Shorts autoplay](#shorts-autoplay) | Adds options to automatically play the next Short, and a Shorts player menu item to turn it on or off. |  |
| [Shorts icon style](#shorts-icon-style) | Adds an option to change the style of the Shorts action button icons. | • Custom icons |
| [Skip silence](#skip-silence) | Adds an option to automatically skip silent pauses in audio playback. |  |
| [Sleep timer button](#sleep-timer-button) | Adds an option to display a button in the video player that opens the sleep timer. |  |
| [Snackbar](#snackbar) | Adds options to hide the snackbar or change its colors and shape. |  |
| [SponsorBlock](#sponsorblock) | Adds options to enable and configure SponsorBlock, which can skip undesired video segments such as sponsored content. |  |
| [Spoof app version](#spoof-app-version) | Adds an option to trick the app into thinking you are running an older version. |  |
| [Spoof device dimensions](#spoof-device-dimensions) | Adds an option to spoof the device dimensions which can unlock higher video qualities. |  |
| [Spoof video streams](#spoof-video-streams) | Adds options to spoof the client video streams to fix playback. |  |
| [Swipe controls](#swipe-controls) | Adds options to enable and configure volume and brightness swipe controls. |  |
| [Theme](#theme) | Adds options for theming, and settings to change the app foreground and background colors. | • Dark theme color<br>• Light theme color |
| [Translate live chat](#translate-live-chat) | Adds an option to translate live chat and live chat replay messages. |  |
| [Translate posts](#translate-posts) | Adds a menu item to translate the text of posts. |  |
| [Ungroup notifications](#ungroup-notifications) | Adds an option to show every video of the notifications that YouTube groups by channel as its own notification. |  |
| [Video bookmarks](#video-bookmarks) | Adds options to display buttons in the video player to bookmark times of videos and to show the saved bookmarks. |  |
| [Video delay](#video-delay) | Adds an option to delay the video, to keep it in sync with laggy Bluetooth audio. |  |
| [Video effects](#video-effects) | Adds an option to change the colors of videos or add visual effects, such as black and white. This patch works with YouTube 20.51 and newer. |  |
| [Video quality](#video-quality) | Adds options to set default video qualities and always use the advanced video quality menu. |  |
| [Voice over translation](#voice-over-translation) | Adds additional voice over languages using text-to-speech synchronized to the video playback. |  |
| [Wide search bar](#wide-search-bar) | Adds a wide search bar to the top of the home, subscription, notifications and You tabs. |  |

</details>

<details>
<summary>🌐 Universal&nbsp;&nbsp;•&nbsp;&nbsp;5 patches</summary>
<br>

| 💊&nbsp;Patch | 📜&nbsp;Description | ⚙️&nbsp;Options |
|----------|----------------|-----------|
| [Change installer source](#change-installer-source) | Spoofs the installer source so the app appears to be installed from an app store. | • Spoofed package installer name |
| [Clone app](#clone-app) | Changes the app package name to allow installing the same app multiple times. By default ".morphe" is appended to the package name. Each cloned install must use a unique package name. Cloning does not work with all apps and using this patch may cause app crashes or other unexpected behavior. | • Package name<br>• Update permissions<br>• Update providers |
| [Disable Play Store updates](#disable-play-store-updates) | Disables Play Store updates by setting the version code to the maximum allowed. This patch may cause unexpected issues with some apps and does not work if the app is installed by root mounting |  |
| [Override certificate pinning](#override-certificate-pinning) | Overrides certificate pinning, allowing to inspect traffic via a proxy. |  |
| [Spoof signature](#spoof-signature) | Spoofs the package signature of the original APK. |  |

</details>

<!-- PATCHES_END -->
