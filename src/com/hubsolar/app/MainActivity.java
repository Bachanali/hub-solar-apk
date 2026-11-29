package com.hubsolar.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.ConnectivityManager;
import android.net.http.SslError;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Base64;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JsResult;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import org.json.JSONObject;

public class MainActivity extends Activity {

    private static final String TARGET_URL = "https://feroze1888-hub-scada.tail5b9279.ts.net/hubsolardata";
    private static final long LOAD_TIMEOUT_MS = 25000L;
    private static final long AUTO_RETRY_GAP_MS = 1500L;
    private static final int MAX_AUTO_RETRIES = 1;
    private static final String UPDATE_URL =
            "https://api.github.com/repos/Bachanali/hub-solar-apk/contents/version.json";

    private WebView webView;
    private View loadingView;
    private View errorView;
    private TextView errorTitle;
    private TextView errorDetail;
    private Button retryButton;
    private ProgressBar loadingProgress;
    private TextView loadingStatus;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean errorShown;
    private boolean pageLoaded;
    private boolean retryPending;
    private int autoRetryCount;
    private long lastBackPress;
    private long lastAttemptAt = -AUTO_RETRY_GAP_MS;
    private String currentPageUrl;
    private ConnectivityManager.NetworkCallback networkCallback;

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
            handleLoadFailure(getString(R.string.error_timeout_detail));
        }
    };

    private final Runnable retryTask = () -> {
        retryPending = false;
        if (!pageLoaded && !errorShown) {
            webView.reload();
            handler.removeCallbacks(timeoutTask);
            handler.postDelayed(timeoutTask, LOAD_TIMEOUT_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        // Older builds stored session cookies in plain text here. Wipe that legacy
        // file so no readable copy of the credentials survives the update.
        getSharedPreferences("hubsolar_session", MODE_PRIVATE).edit().clear().apply();

        webView = findViewById(R.id.webview);
        loadingView = findViewById(R.id.loading_view);
        errorView = findViewById(R.id.error_view);
        errorTitle = findViewById(R.id.error_title);
        errorDetail = findViewById(R.id.error_detail);
        retryButton = findViewById(R.id.retry_button);
        loadingProgress = findViewById(R.id.loading_progress);
        loadingStatus = findViewById(R.id.loading_status);
        retryButton.setOnClickListener(v -> attemptLoad());

        configureWebView();
        attemptLoad();
        handler.postDelayed(this::checkForUpdate, 1200L);
    }

    private void configureWebView() {
        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        // Only this app's own first-party cookies are needed. Disabling third-party
        // cookies keeps session credentials from being shared with other sites.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            cookies.setAcceptThirdPartyCookies(webView, false);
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
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        // Never let WebView remember or autofill the login credentials.
        settings.setSavePassword(false);
        settings.setSaveFormData(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            webView.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        }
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
                pageLoaded = false;
                handler.removeCallbacks(timeoutTask);
                handler.removeCallbacks(retryTask);
                if (!errorShown) {
                    currentPageUrl = url;
                    errorView.setVisibility(View.GONE);
                    webView.setVisibility(View.VISIBLE);
                    loadingView.setVisibility(View.VISIBLE);
                    loadingProgress.setVisibility(View.VISIBLE);
                    loadingStatus.setText(R.string.loading_status);
                }
                handler.postDelayed(timeoutTask, LOAD_TIMEOUT_MS);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // Retry ke dauran WebView ka apna error page kabhi dikhai nahi dena chahiye.
                if (errorShown || retryPending) return;
                // Chrome ka khud ka error page (chrome-error://) kabhi user ko na dikhe.
                if (url == null || url.startsWith("chrome-error:")) {
                    handleLoadFailure(getString(R.string.error_server_detail));
                    return;
                }
                if (!url.equals(currentPageUrl)) return;
                pageLoaded = true;
                retryPending = false;
                handler.removeCallbacks(timeoutTask);
                handler.removeCallbacks(retryTask);
                loadingView.setVisibility(View.GONE);
                loadingProgress.setVisibility(View.GONE);
                errorView.setVisibility(View.GONE);
                webView.setVisibility(View.VISIBLE);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                // Page load ke dauran koi bhi resource fail ho to native error dikhao.
                if (!request.isForMainFrame() && pageLoaded) return;
                CharSequence description = error.getDescription();
                handleLoadFailure(description != null && description.length() > 0
                        ? describeError(error.getErrorCode(), description.toString())
                        : describeError(error.getErrorCode(), getString(R.string.error_generic_detail)));
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request,
                                            WebResourceResponse response) {
                if (!request.isForMainFrame() && pageLoaded) return;
                int status = response.getStatusCode();
                if (status >= 400) {
                    handleLoadFailure(getString(R.string.error_http_detail, status));
                }
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                handler.cancel();
                showError(getString(R.string.error_title), getString(R.string.error_secure_detail));
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // Renderer crash ho to bhi browser error page nahi — native error screen.
                showError(getString(R.string.error_title), getString(R.string.error_server_detail));
                return true;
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

    private String describeError(int code, String fallback) {
        switch (code) {
            case WebViewClient.ERROR_HOST_LOOKUP:
            case WebViewClient.ERROR_CONNECT:
            case WebViewClient.ERROR_IO:
            case WebViewClient.ERROR_TIMEOUT:
            case WebViewClient.ERROR_TOO_MANY_REQUESTS:
            case WebViewClient.ERROR_PROXY_AUTHENTICATION:
            case WebViewClient.ERROR_REDIRECT_LOOP:
                return getString(R.string.error_server_detail);
            case WebViewClient.ERROR_FAILED_SSL_HANDSHAKE:
            case WebViewClient.ERROR_AUTHENTICATION:
            case WebViewClient.ERROR_UNSUPPORTED_AUTH_SCHEME:
                return getString(R.string.error_secure_detail);
            default:
                return fallback;
        }
    }

    // ---------------------------------------------------------------- loading

    private void attemptLoad() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastAttemptAt < AUTO_RETRY_GAP_MS) return;
        lastAttemptAt = now;

        autoRetryCount = 0;
        retryPending = false;
        currentPageUrl = null;
        handler.removeCallbacks(timeoutTask);
        handler.removeCallbacks(retryTask);
        errorShown = false;
        pageLoaded = false;
        errorView.setVisibility(View.GONE);
        webView.setVisibility(View.VISIBLE);
        loadingView.setVisibility(View.VISIBLE);
        loadingProgress.setVisibility(View.VISIBLE);
        loadingStatus.setText(R.string.loading_status);

        if (!isOnline()) {
            showError(getString(R.string.error_no_internet), getString(R.string.error_internet_detail));
            return;
        }

        webView.stopLoading();
        webView.loadUrl(TARGET_URL);
        handler.postDelayed(timeoutTask, LOAD_TIMEOUT_MS);
    }

    private void handleLoadFailure(String reason) {
        if (errorShown || pageLoaded || retryPending) return;
        if (autoRetryCount < MAX_AUTO_RETRIES) {
            autoRetryCount++;
            retryPending = true;
            loadingStatus.setText(R.string.loading_retry);
            handler.removeCallbacks(timeoutTask);
            handler.postDelayed(retryTask, AUTO_RETRY_GAP_MS);
            return;
        }
        showError(getString(R.string.error_title),
                reason == null ? getString(R.string.error_generic_detail) : reason);
    }

    private void showError(String title, String detail) {
        errorShown = true;
        pageLoaded = false;
        retryPending = false;
        handler.removeCallbacks(timeoutTask);
        handler.removeCallbacks(retryTask);
        errorTitle.setText(title);
        errorDetail.setText(detail);
        loadingView.setVisibility(View.GONE);
        loadingProgress.setVisibility(View.GONE);
        webView.setVisibility(View.GONE);
        errorView.setVisibility(View.VISIBLE);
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
                // The GitHub contents API is used instead of raw.githubusercontent.com,
                // whose CDN can serve a stale version.json for several minutes.
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "HubSolar-App");
                if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) return;
                String body;
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) sb.append(line);
                    body = sb.toString();
                }
                JSONObject wrapper = new JSONObject(body);
                String encoded = wrapper.optString("content", "");
                if (encoded.isEmpty()) return;
                String content = new String(
                        Base64.decode(encoded.replace("\n", "").replace("\r", ""), Base64.DEFAULT),
                        StandardCharsets.UTF_8);
                JSONObject json = new JSONObject(content);
                int remote = json.optInt("versionCode", 0);
                if (remote <= Version.CODE) return;
                final String name = json.optString("versionName", "");
                final String notes = json.optString("notes", "");
                final String apk = json.optString("apkUrl", "");
                if (apk.isEmpty()) return;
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
            updateDownloadBtn.setEnabled(false);
            updateStatusText.setText(getString(R.string.update_status_downloading, 0));
            startUpdateDownload(apkUrl, versionName);
        });
        updateInstallBtn.setOnClickListener(v -> {
            if (updateDownloadedUri != null) promptInstall(updateDownloadedUri);
        });
        updateDialog = new AlertDialog.Builder(this).setView(view).create();
        // Update is mandatory: the popup cannot be dismissed with Back or a tap outside.
        updateDialog.setCancelable(false);
        updateDialog.setCanceledOnTouchOutside(false);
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
            // App-specific location: DownloadManager returns a grantable content:// Uri,
            // which is required by Android 7+ for installing from another app.
            req.setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS,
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
        // Android 8+ blocks app-initiated installs until the user allows
        // "Install unknown apps" for this app in system settings.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(this, R.string.update_allow_install, Toast.LENGTH_LONG).show();
            try {
                Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()));
                settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(settings);
            } catch (Exception e) {
                Toast.makeText(this, R.string.update_failed, Toast.LENGTH_SHORT).show();
            }
            return;
        }
        try {
            Uri installUri = uri;
            // Android 7+ never allows a file:// Uri to be handed to another app.
            if ("file".equalsIgnoreCase(uri.getScheme())) {
                File cached = new File(getCacheDir(), "update.apk");
                copyFile(new File(uri.getPath()), cached);
                installUri = Uri.parse("content://com.hubsolar.app.updateprovider/update.apk");
            }
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(installUri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, R.string.update_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private static void copyFile(File from, File to) throws IOException {
        try (FileInputStream in = new FileInputStream(from);
             FileOutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        }
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onStart() {
        super.onStart();
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null || networkCallback != null) return;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                runOnUiThread(() -> {
                    if (errorShown) {
                        lastAttemptAt = -AUTO_RETRY_GAP_MS;
                        attemptLoad();
                    }
                });
            }

            @Override
            public void onLost(Network network) {
                // Internet toot gaya to foran native error — WebView ka error page nahi.
                runOnUiThread(() -> {
                    if (!errorShown && !isOnline()) {
                        showError(getString(R.string.error_no_internet),
                                getString(R.string.error_internet_detail));
                    }
                });
            }
        };
        try {
            cm.registerNetworkCallback(
                    new NetworkRequest.Builder()
                            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            .build(),
                    networkCallback);
        } catch (RuntimeException ignored) {
            networkCallback = null;
        }
    }

    @Override
    protected void onStop() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm != null && networkCallback != null) {
            try {
                cm.unregisterNetworkCallback(networkCallback);
            } catch (RuntimeException ignored) {
                // not registered
            }
        }
        networkCallback = null;
        super.onStop();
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
        CookieManager.getInstance().flush();
    }

    @Override
    protected void onDestroy() {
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