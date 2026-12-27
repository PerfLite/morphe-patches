/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.voiceovertranslation;

import static app.morphe.extension.shared.StringRef.str;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ProgressBar;

import androidx.annotation.Nullable;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.youtube.settings.Settings;

/**
 * In-app WebView dialog for signing in to a Yandex account via OAuth implicit flow,
 * capturing {@code access_token} from the redirect URL fragment and storing it in
 * {@link Settings#VOT_YANDEX_TOKEN}.
 */
public final class YandexAuthDialog {

    private static final String OAUTH_CLIENT_ID = "1666fbe22f3749c581002a4f97b2592d";
    private static final String OAUTH_REDIRECT_URI = "https://oauth.yandex.ru/verification_code";
    private static final String OAUTH_AUTHORIZE_URL =
            "https://oauth.yandex.ru/authorize?response_type=token"
                    + "&client_id=" + OAUTH_CLIENT_ID
                    + "&redirect_uri=" + Uri.encode(OAUTH_REDIRECT_URI);

    private YandexAuthDialog() {}

    /** Returns true when a Yandex OAuth token is currently saved. */
    public static boolean isLoggedIn() {
        String token = Settings.VOT_YANDEX_TOKEN.get();
        return token != null && !token.trim().isEmpty();
    }

    /** Clears the saved Yandex OAuth token and resets the translation session. */
    public static void logout(@Nullable Runnable onDone) {
        Settings.VOT_YANDEX_TOKEN.save("");
        try {
            CookieManager.getInstance().removeAllCookies(null);
            CookieManager.getInstance().flush();
        } catch (Exception ex) {
            Logger.printDebug(() -> "Failed to clear cookies during Yandex logout", ex);
        }
        YandexTranslationService.resetSession();
        Utils.showToastShort(str("morphe_vot_yandex_logout_success"));
        if (onDone != null) {
            onDone.run();
        }
    }

    /**
     * Opens a WebView dialog for signing in to Yandex. Automatically extracts the OAuth
     * token from the redirect URL, saves it, resets the Yandex session, and invokes {@code onSuccess}.
     */
    @SuppressLint("SetJavaScriptEnabled")
    public static void show(Context context, @Nullable Runnable onSuccess) {
        FrameLayout container = new FrameLayout(context);
        int heightPx = (int) (context.getResources().getDisplayMetrics().heightPixels * 0.72f);
        container.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, heightPx));

        WebView webView = new WebView(context);
        webView.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, heightPx));
        webView.setFocusable(true);
        webView.setFocusableInTouchMode(true);
        webView.setOnTouchListener((v, event) -> {
            if (event.getAction() == MotionEvent.ACTION_DOWN || event.getAction() == MotionEvent.ACTION_UP) {
                if (!v.hasFocus()) {
                    v.requestFocus();
                }
            }
            return false;
        });

        ProgressBar progressBar = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
        int progressHeightPx = Math.max(1, (int) (3 * context.getResources().getDisplayMetrics().density));
        progressBar.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, progressHeightPx));
        progressBar.setMax(100);

        WebSettings webSettings = webView.getSettings();
        webSettings.setJavaScriptEnabled(true);
        webSettings.setDomStorageEnabled(true);
        webSettings.setDatabaseEnabled(true);
        webSettings.setLoadWithOverviewMode(true);
        webSettings.setUseWideViewPort(true);
        webSettings.setBuiltInZoomControls(false);

        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            cookieManager.setAcceptThirdPartyCookies(webView, true);
        }

        container.addView(webView);
        container.addView(progressBar);

        final boolean[] completed = {false};
        AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle(str("morphe_vot_yandex_account_title"))
                .setView(container)
                .setNegativeButton(android.R.string.cancel, null)
                .create();

        final Runnable handleDismiss = () -> {
            try {
                webView.stopLoading();
                webView.destroy();
            } catch (Exception ignored) {}
        };
        dialog.setOnDismissListener(d -> handleDismiss.run());

        WebViewClient client = new WebViewClient() {
            private boolean checkAndCaptureToken(@Nullable String url) {
                if (completed[0] || url == null) return false;
                String token = extractAccessToken(url);
                if (token == null || token.isEmpty()) return false;

                completed[0] = true;
                Settings.VOT_YANDEX_TOKEN.save(token);
                YandexTranslationService.resetSession();
                VoiceOverTranslationPatch.reloadTranscript();
                Utils.runOnMainThread(() -> {
                    Utils.showToastShort(str("morphe_vot_yandex_login_success"));
                    if (dialog.isShowing()) {
                        dialog.dismiss();
                    }
                    if (onSuccess != null) {
                        onSuccess.run();
                    }
                });
                return true;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String url = request != null && request.getUrl() != null ? request.getUrl().toString() : null;
                return checkAndCaptureToken(url);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return checkAndCaptureToken(url);
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                if (!checkAndCaptureToken(url)) {
                    super.onPageStarted(view, url, favicon);
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                checkAndCaptureToken(url);
                super.onPageFinished(view, url);
            }
        };

        webView.setWebViewClient(client);
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                progressBar.setProgress(newProgress);
                progressBar.setVisibility(newProgress < 100 ? View.VISIBLE : View.GONE);
            }
        });

        dialog.show();

        // Ensure soft keyboard can appear for WebView input fields inside AlertDialog.
        Window window = dialog.getWindow();
        if (window != null) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }

        webView.loadUrl(OAUTH_AUTHORIZE_URL);
        webView.requestFocus();
    }

    /** Extracts {@code access_token} from either the URL fragment or query parameters. */
    @Nullable
    static String extractAccessToken(String url) {
        if (!url.startsWith(OAUTH_REDIRECT_URI)) {
            return null;
        }
        try {
            Uri uri = Uri.parse(url);
            String fragment = uri.getFragment();
            if (fragment != null && !fragment.isEmpty()) {
                for (String pair : fragment.split("&")) {
                    if (pair.startsWith("access_token=")) {
                        String val = pair.substring("access_token=".length());
                        return Uri.decode(val);
                    }
                }
            }
            String queryToken = uri.getQueryParameter("access_token");
            if (queryToken != null && !queryToken.isEmpty()) {
                return queryToken;
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "Failed to parse Yandex OAuth redirect URL", ex);
        }
        return null;
    }
}
