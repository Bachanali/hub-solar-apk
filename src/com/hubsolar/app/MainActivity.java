package com.hubsolar.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.ConnectivityManager;
import android.net.http.SslError;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JsResult;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.CookieManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import org.json.JSONObject;

public class MainActivity extends Activity {

    private static final String TARGET_URL = "https://feroze1888-hub-scada.tail5b9279.ts.net/hubsolardata";
    private static final long LOAD_TIMEOUT_MS = 20000L;
    private static final String PREFS_NAME = "hubsolar_session";
    private static final String PREF_COOKIES = "cookies";
    private static final String KEY_SEEN_UPDATE = "seen_update";
    private static final String UPDATE_URL =
            "https://raw.githubusercontent.com/Bachanali/hub-solar-apk/main/version.json";

    private WebView webView;
    private View loadingView;
    private View errorView;
    private TextView errorTitle;
    private TextView errorDetail;
    private Button retryButton;

    private SharedPreferences prefs;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean errorShown;
    private boolean pageLoaded;
    private long lastBackPress;

    private long updateDownloadId = -1L;
    private Uri updateDownloadedUri;
    private AlertDialog updateDialog;
    private ProgressBar updateBar;
    private TextView updateStatusText;
    private Button updateDownloadBtn;
    private Button updateInstallBtn;

    /** Polls DownloadManager and renders 0-100% inside the update popup. */
    private final Runnable updateProgressTask = new Runnable() {
        @Override
        public void run() {
            if (updateDialog == null || !updateDialog.isShowing() || updateDownloadId < 0L) return;
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) return;
            DownloadManager.Query query = new DownloadManager.Query();
            query.setFilterById(updateDownloadId);
            Cursor cursor = dm.query(query);
            if (cursor != null) {
                try {
                    if (cursor.moveToFirst()) {
                        int status = cursor.getInt(cursor.getColumnIndex(DownloadManager.COLUMN_STATUS));
                        long soFar = cursor.getLong(cursor.getColumnIndex(
                                DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                        long total = cursor.getLong(cursor.getColumnIndex(
                                DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                        int pct = total > 0 ? (int) Math.min(100L, soFar * 100L / total) : 0;
                        updateBar.setProgress(pct);
                        updateStatusText.setText(getString(R.string.update_status_downloading, pct));
                        if (status == DownloadManager.STATUS_SUCCESSFUL) {
                            updateDownloadedUri = dm.getUriForDownloadedFile(updateDownloadId);
                            updateDownloadId = -1L;
                            updateBar.setProgress(100);
                            updateStatusText.setText(R.string.update_status_done);
                            updateDownloadBtn.setVisibility(View.GONE);
                            updateInstallBtn.setVisibility(View.VISIBLE);
                            return;
                        }
                        if (status == DownloadManager.STATUS_FAILED) {
                            updateDownloadId = -1L;
                            updateStatusText.setText(R.string.update_status_failed);
                            updateDownloadBtn.setEnabled(true);
                            return;
                        }
                    }
                } catch (Exception ignored) {
                    // query failed - try again on the next tick
                } finally {
                    cursor.close();
                }
            }
            handler.postDelayed(this, 400L);
        }
    };

    private final Runnable timeoutTask = () -> {
        if (!pageLoaded && !errorShown) {
            showError(getString(R.string.error_title), getString(R.string.error_generic_detail));
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        webView = findViewById(R.id.webview);
        loadingView = findViewById(R.id.loading_view);
        errorView = findViewById(R.id.error_view);
        errorTitle = findViewById(R.id.error_title);
        errorDetail = findViewById(R.id.error_detail);
        retryButton = findViewById(R.id.retry_button);
        retryButton.setOnClickListener(v -> attemptLoad());

        configureWebView();
        attemptLoad();
        handler.postDelayed(this::checkForUpdate, 1200L);
    }

    private void configureWebView() {
        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            cookies.setAcceptThirdPartyCookies(webView, true);
        }

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setLoadWithOverviewMode(false);
        settings.setUseWideViewPort(false);
        settings.setSupportZoom(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        webView.setHorizontalScrollBarEnabled(false);
        webView.setVerticalScrollBarEnabled(false);
        webView.setLongClickable(false);
        webView.setOnLongClickListener(v -> true);
        WebView.setWebContentsDebuggingEnabled(false);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !isWebUrl(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                Uri uri = Uri.parse(url);
                return !isWebUrl(uri);
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                if (!errorShown) {
                    loadingView.setVisibility(View.VISIBLE);
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (!errorShown) {
                    pageLoaded = true;
                    saveSessionCookie();
                    handler.removeCallbacks(timeoutTask);
                    loadingView.setVisibility(View.GONE);
                    errorView.setVisibility(View.GONE);
                    webView.setVisibility(View.VISIBLE);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) {
                    showError(getString(R.string.error_title), getString(R.string.error_generic_detail));
                }
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request,
                                            WebResourceResponse response) {
                if (request.isForMainFrame() && response.getStatusCode() >= 500) {
                    showError(getString(R.string.error_title), getString(R.string.error_generic_detail));
                }
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                handler.cancel();
                showError(getString(R.string.error_title), getString(R.string.error_secure_detail));
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle(R.string.app_name)
                        .setMessage(message)
                        .setPositiveButton(android.R.string.ok, (dialog, which) -> result.confirm())
                        .setOnCancelListener(dialog -> result.cancel())
                        .show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle(R.string.app_name)
                        .setMessage(message)
                        .setPositiveButton(android.R.string.ok, (dialog, which) -> result.confirm())
                        .setNegativeButton(android.R.string.cancel, (dialog, which) -> result.cancel())
                        .setOnCancelListener(dialog -> result.cancel())
                        .show();
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView view, String url, String message, String defaultValue,
                                      android.webkit.JsPromptResult result) {
                final EditText input = new EditText(MainActivity.this);
                input.setText(defaultValue);
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle(R.string.app_name)
                        .setMessage(message)
                        .setView(input)
                        .setPositiveButton(android.R.string.ok,
                                (dialog, which) -> result.confirm(input.getText().toString()))
                        .setNegativeButton(android.R.string.cancel, (dialog, which) -> result.cancel())
                        .setOnCancelListener(dialog -> result.cancel())
                        .show();
                return true;
            }
        });
    }

    private static boolean isWebUrl(Uri uri) {
        if (uri == null) return false;
        String scheme = uri.getScheme();
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    private void attemptLoad() {
        errorShown = false;
        pageLoaded = false;
        handler.removeCallbacks(timeoutTask);
        errorView.setVisibility(View.GONE);
        webView.setVisibility(View.VISIBLE);
        loadingView.setVisibility(View.VISIBLE);
        restoreSessionCookie();

        if (!isOnline()) {
            showError(getString(R.string.error_no_internet), getString(R.string.error_internet_detail));
            return;
        }

        webView.loadUrl(TARGET_URL);
        handler.postDelayed(timeoutTask, LOAD_TIMEOUT_MS);
    }

    private void showError(String title, String detail) {
        errorShown = true;
        pageLoaded = false;
        handler.removeCallbacks(timeoutTask);
        errorTitle.setText(title);
        errorDetail.setText(detail);
        loadingView.setVisibility(View.GONE);
        webView.setVisibility(View.GONE);
        errorView.setVisibility(View.VISIBLE);
    }

    private void restoreSessionCookie() {
        String saved = prefs.getString(PREF_COOKIES, "");
        if (saved == null || saved.isEmpty()) return;
        CookieManager cm = CookieManager.getInstance();
        for (String part : saved.split(";")) {
            String cookie = part.trim();
            if (cookie.contains("=")) cm.setCookie(TARGET_URL, cookie);
        }
    }

    private void saveSessionCookie() {
        String cookies = CookieManager.getInstance().getCookie(TARGET_URL);
        if (cookies == null || cookies.isEmpty()) return;
        prefs.edit().putString(PREF_COOKIES, cookies).apply();
    }

    private boolean isOnline() {
        ConnectivityManager cm =
                (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        Network network = cm.getActiveNetwork();
        if (network == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        if (caps == null) return false;
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
    }

    // ---------------------------------------------------------------- self update

    /** Silent check against the public GitHub repo; popup appears only for a newer version. */
    private void checkForUpdate() {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(UPDATE_URL + "?t=" + System.currentTimeMillis());
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) return;
                String body;
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) sb.append(line);
                    body = sb.toString();
                }
                JSONObject json = new JSONObject(body);
                int remote = json.optInt("versionCode", 0);
                if (remote <= Version.CODE) return;
                final String name = json.optString("versionName", "");
                final String notes = json.optString("notes", "");
                final String apk = json.optString("apkUrl", "");
                if (apk.isEmpty() || name.equals(prefs.getString(KEY_SEEN_UPDATE, ""))) return;
                runOnUiThread(() -> showUpdateDialog(name, notes, apk));
            } catch (Exception ignored) {
                // offline / GitHub unreachable: fail silently
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "hubsolar-update-check").start();
    }

    private void showUpdateDialog(String versionName, String notes, String apkUrl) {
        if (isFinishing() || isDestroyed()) return;
        View view = getLayoutInflater().inflate(R.layout.dialog_update, null);
        ((TextView) view.findViewById(R.id.update_version)).setText(
                getString(R.string.update_current_new, "v" + Version.NAME, "v" + versionName));
        ((TextView) view.findViewById(R.id.update_notes)).setText(notes);

        updateBar = view.findViewById(R.id.update_progress);
        updateStatusText = view.findViewById(R.id.update_status);
        updateDownloadBtn = view.findViewById(R.id.update_download);
        updateInstallBtn = view.findViewById(R.id.update_install);
        updateDownloadId = -1L;
        updateDownloadedUri = null;
        updateBar.setProgress(0);
        updateStatusText.setText(R.string.update_status_ready);
        updateDownloadBtn.setEnabled(true);
        updateDownloadBtn.setVisibility(View.VISIBLE);
        updateInstallBtn.setVisibility(View.GONE);

        updateDownloadBtn.setOnClickListener(v -> {
            prefs.edit().putString(KEY_SEEN_UPDATE, versionName).apply();
            updateDownloadBtn.setEnabled(false);
            updateStatusText.setText(getString(R.string.update_status_downloading, 0));
            startUpdateDownload(apkUrl, versionName);
        });
        updateInstallBtn.setOnClickListener(v -> {
            if (updateDownloadedUri != null) promptInstall(updateDownloadedUri);
        });
        view.findViewById(R.id.update_later).setOnClickListener(v -> {
            prefs.edit().putString(KEY_SEEN_UPDATE, versionName).apply();
            if (updateDialog != null) updateDialog.dismiss();
        });

        updateDialog = new AlertDialog.Builder(this).setView(view).create();
        updateDialog.setOnDismissListener(d -> {
            handler.removeCallbacks(updateProgressTask);
            updateDialog = null;
        });
        updateDialog.show();
    }

    private void startUpdateDownload(String apkUrl, String versionName) {
        try {
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) return;
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(apkUrl));
            req.setMimeType("application/vnd.android.package-archive");
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,
                    "HubSolar_v" + versionName + ".apk");
            updateDownloadId = dm.enqueue(req);
            handler.removeCallbacks(updateProgressTask);
            handler.post(updateProgressTask);
        } catch (Exception e) {
            updateStatusText.setText(R.string.update_status_failed);
            updateDownloadBtn.setEnabled(true);
        }
    }

    private void promptInstall(Uri uri) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, R.string.update_failed, Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onBackPressed() {
        if (!errorShown && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        if (SystemClock.elapsedRealtime() - lastBackPress < 2000) {
            super.onBackPressed();
            return;
        }
        lastBackPress = SystemClock.elapsedRealtime();
        Toast.makeText(this, R.string.exit_hint, Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyFullscreen();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyFullscreen();
    }

    private void applyFullscreen() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    protected void onPause() {
        super.onPause();
        saveSessionCookie();
        CookieManager.getInstance().flush();
    }

    @Override
    protected void onDestroy() {
        saveSessionCookie();
        CookieManager.getInstance().flush();
        handler.removeCallbacksAndMessages(null);
        if (updateDialog != null && updateDialog.isShowing()) {
            try {
                updateDialog.dismiss();
            } catch (Exception ignored) {
                // activity going away
            }
        }
        updateDialog = null;
        super.onDestroy();
    }
}