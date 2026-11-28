package dev.rigdisk.control;

import android.app.Activity;
import android.app.Dialog;
import android.net.Uri;
import android.util.Base64;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.view.ViewGroup;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

final class YandexLogin {
    static final String REDIRECT = "https://oauth.yandex.ru/verification_code";
    private static final String OAUTH = "https://oauth.yandex.ru";
    private final String clientId;
    private final String state = randomValue();
    private final String verifier = randomValue();
    private final Uri start;

    YandexLogin(String clientId) throws Exception {
        this.clientId = clientId;
        byte[] challenge = MessageDigest.getInstance("SHA-256")
                .digest(verifier.getBytes(StandardCharsets.US_ASCII));
        start = Uri.parse(OAUTH + "/authorize").buildUpon()
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("client_id", clientId)
                .appendQueryParameter("redirect_uri", REDIRECT)
                .appendQueryParameter("scope", "cloud_api:disk.app_folder")
                .appendQueryParameter("state", state)
                .appendQueryParameter("code_challenge", encode(challenge))
                .appendQueryParameter("code_challenge_method", "S256")
                .build();
    }

    interface Result {
        void done(String code, String error);
    }

    Dialog show(Activity activity, Result result) {
        Dialog dialog = new Dialog(activity);
        dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        WebView web = new WebView(activity);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        web.getSettings().setAllowContentAccess(false);
        dialog.setContentView(web);
        dialog.setOnDismissListener(ignored -> {
            web.stopLoading();
            if (web.getParent() instanceof ViewGroup parent) parent.removeView(web);
            web.destroy();
        });
        web.setWebViewClient(new WebViewClient() {
            private boolean finished;

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (!request.isForMainFrame()) return false;
                return handle(request.getUrl());
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap icon) {
                if (handle(Uri.parse(url))) view.stopLoading();
            }

            private boolean handle(Uri uri) {
                if (finished) return true;
                String host = uri.getHost();
                if (!"https".equals(uri.getScheme()) || host == null) return true;
                if ("oauth.yandex.ru".equals(host) && (uri.getPort() == -1 || uri.getPort() == 443) && "/verification_code".equals(uri.getPath())) {
                    finished = true;
                    String code = uri.getQueryParameter("code");
                    boolean valid = state.equals(uri.getQueryParameter("state"));
                    web.post(() -> {
                        if (!dialog.isShowing() || activity.isDestroyed()) return;
                        dialog.dismiss();
                        if (!valid || code == null || code.isEmpty()) {
                            result.done(null, "Яндекс не подтвердил вход. Проверьте Client ID и Redirect URI.");
                        } else {
                            result.done(code, null);
                        }
                    });
                    return true;
                }
                return !(host.equals("ya.ru") || host.endsWith(".ya.ru")
                        || host.equals("yandex.ru") || host.endsWith(".yandex.ru")
                        || host.equals("yandex.com") || host.endsWith(".yandex.com"));
            }
        });
        dialog.show();
        dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        web.loadUrl(start.toString());
        return dialog;
    }

    String exchange(String code) throws Exception {
        String form = "grant_type=authorization_code&client_id=" + Uri.encode(clientId)
                + "&code=" + Uri.encode(code) + "&code_verifier=" + Uri.encode(verifier);
        byte[] body = form.getBytes(StandardCharsets.UTF_8);
        HttpURLConnection connection = (HttpURLConnection) URI.create(OAUTH + "/token").toURL().openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(15000);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            connection.setFixedLengthStreamingMode(body.length);
            try (var output = connection.getOutputStream()) {
                output.write(body);
            }
            if (connection.getResponseCode() != 200) throw new IOException("Token exchange failed");
            try (var input = connection.getInputStream(); var output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[2048];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (output.size() + count > 65_536) throw new IOException("OAuth response is too large");
                    output.write(buffer, 0, count);
                }
                String token = new JSONObject(new String(output.toByteArray(), StandardCharsets.UTF_8))
                        .getString("access_token");
                if (!token.matches("[A-Za-z0-9._~-]{1,4096}")) throw new IOException("Invalid token");
                return token;
            }
        } finally {
            connection.disconnect();
        }
    }

    private static String randomValue() {
        byte[] data = new byte[32];
        new SecureRandom().nextBytes(data);
        return encode(data);
    }

    private static String encode(byte[] data) {
        return Base64.encodeToString(data, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }
}
