package com.felipenf.ferro;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.core.content.ContextCompat;
import androidx.webkit.WebViewAssetLoader;

/**
 * Tela única do app: mostra o Ferro (o mesmo index.html do site) num WebView
 * e expõe a ponte "FerroNative" para o JavaScript controlar o serviço do treino.
 */
public class MainActivity extends Activity {

    private static final String HOST = "appassets.androidplatform.net";
    // Endereço https fixo: mantém o armazenamento (exercícios e histórico) estável.
    private static final String START_URL = "https://" + HOST + "/assets/www/index.html";

    private WebView web;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        web = new WebView(this);
        web.setBackgroundColor(0xFF0F1115);
        setContentView(web);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .setDomain(HOST)
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (HOST.equals(uri.getHost())) return false;
                // Links externos abrem no navegador/app correspondente.
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (Exception ignored) {
                }
                return true;
            }
        });
        // Com um WebChromeClient, as janelas confirm() do app ("Encerrar treino?") aparecem.
        web.setWebChromeClient(new WebChromeClient());

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);

        web.addJavascriptInterface(new Bridge(), "FerroNative");
        web.loadUrl(START_URL);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        // Voltar não fecha o app: assim um treino em andamento continua.
        moveTaskToBack(true);
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    private void sendToService(String action, String json) {
        Intent i = new Intent(this, WorkoutService.class);
        i.setAction(action);
        if (json != null) i.putExtra(WorkoutService.EXTRA_JSON, json);
        try {
            ContextCompat.startForegroundService(this, i);
        } catch (Exception ignored) {
            // Ex.: Android recusou iniciar o serviço; o app segue funcionando com a tela ligada.
        }
    }

    /** Métodos chamados pelo JavaScript (window.FerroNative). */
    private class Bridge {

        @JavascriptInterface
        public void schedule(String json) {
            sendToService(WorkoutService.ACTION_SCHEDULE, json);
        }

        @JavascriptInterface
        public void speakNow(String json) {
            sendToService(WorkoutService.ACTION_SPEAK, json);
        }

        @JavascriptInterface
        public void pause(String json) {
            sendToService(WorkoutService.ACTION_PAUSE, json);
        }

        @JavascriptInterface
        public void stop() {
            stopService(new Intent(MainActivity.this, WorkoutService.class));
        }

        @JavascriptInterface
        public void keepScreenOn(final boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        @JavascriptInterface
        public void requestNotifications() {
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread(() -> requestPermissions(
                        new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1));
            }
        }

        @JavascriptInterface
        public String version() {
            return BuildConfig.VERSION_NAME;
        }
    }
}
