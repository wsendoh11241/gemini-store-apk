package com.store543.tv;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.pm.PackageManager;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.os.Environment;
import android.webkit.URLUtil;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

public class MainActivity extends AppCompatActivity {

    private static final String PREF_NAME = "store543_prefs";
    private static final String KEY_STORE_URL = "store_url";
    private static final String FALLBACK_STORE_URL = "";

    private WebView webView;
    private String currentStoreUrl = "";
    private static final int REQ_WRITE_STORAGE = 1001;
    private volatile boolean isDownloading = false;
    private String pendingDlUrl, pendingDlUa, pendingDlCd, pendingDlMime, pendingDlName;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        hideSystemUI();

        webView = new WebView(this);
        webView.setBackgroundColor(0xFF141F46);
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return false;
            }
        });
        webView.setWebChromeClient(new WebChromeClient());
        webView.setDownloadListener((url, userAgent, contentDisposition, mimetype, contentLength) -> {
            String guessName = URLUtil.guessFileName(url, contentDisposition, mimetype);
            boolean isApk = (mimetype != null && mimetype.contains("package-archive"))
                    || (url != null && url.toLowerCase().contains(".apk"))
                    || (guessName != null && guessName.toLowerCase().endsWith(".apk"));
            if (isApk) {
                requestInstallOrDownload(url, guessName != null ? guessName : "應用程式");
            } else {
                downloadGeneralFile(url, userAgent, contentDisposition, mimetype, guessName);
            }
        });
        webView.setFocusable(true);
        webView.setFocusableInTouchMode(true);
        webView.requestFocus();

        currentStoreUrl = resolveStoreUrl();
        if (currentStoreUrl.isEmpty()) {
            promptForStoreUrl();
        } else {
            loadStoreAndCheckUpdate(currentStoreUrl);
        }
    }

    private String resolveStoreUrl() {
        SharedPreferences prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
        String saved = prefs.getString(KEY_STORE_URL, "").trim();
        if (!saved.isEmpty()) return ensureTrailingSlash(saved);

        String built = BuildConfig.DEFAULT_STORE_URL != null ? BuildConfig.DEFAULT_STORE_URL.trim() : "";
        if (!built.isEmpty()) return ensureTrailingSlash(built);

        if (!FALLBACK_STORE_URL.trim().isEmpty()) return ensureTrailingSlash(FALLBACK_STORE_URL.trim());
        return "";
    }

    private String ensureTrailingSlash(String url) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = "https://" + url;
        }
        return url.endsWith("/") ? url : (url + "/");
    }

    private void promptForStoreUrl() {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        input.setHint("例如：https://99320.168ro.top/");
        if (!currentStoreUrl.isEmpty()) input.setText(currentStoreUrl);

        new AlertDialog.Builder(this)
                .setTitle("設定寶塔商店網址")
                .setMessage("請輸入你的商店網址（設定後會自動記憶）：")
                .setView(input)
                .setCancelable(false)
                .setPositiveButton("儲存並進入", (dialog, which) -> {
                    String entered = input.getText().toString().trim();
                    if (entered.isEmpty()) {
                        Toast.makeText(this, "網址不能為空", Toast.LENGTH_SHORT).show();
                        promptForStoreUrl();
                        return;
                    }
                    String normalized = ensureTrailingSlash(entered);
                    getSharedPreferences(PREF_NAME, MODE_PRIVATE)
                            .edit().putString(KEY_STORE_URL, normalized).apply();
                    currentStoreUrl = normalized;
                    loadStoreAndCheckUpdate(currentStoreUrl);
                })
                .show();
    }

    private void loadStoreAndCheckUpdate(String url) {
        webView.loadUrl(url);
        checkRemoteUpdate(false);
    }

    private void checkRemoteUpdate(boolean userInitiated) {
        if (currentStoreUrl.isEmpty()) return;
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(currentStoreUrl + "api.php?action=version&t=" + System.currentTimeMillis());
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(10000);
                if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) return;

                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }

                JSONObject json = new JSONObject(sb.toString());
                int remoteCode = json.optInt("version_code", 1);
                String remoteName = json.optString("version_name", "1.0.0");
                boolean forceUpdate = json.optBoolean("force_update", false);
                String changelog = json.optString("changelog", "");
                String downloadUrl = json.optString("download_url", "");

                if (remoteCode > BuildConfig.VERSION_CODE && !downloadUrl.isEmpty()) {
                    runOnUiThread(() -> showUpdateDialog(remoteName, changelog, downloadUrl, forceUpdate));
                } else if (userInitiated) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this,
                            "目前已是最新版本 (v" + BuildConfig.VERSION_NAME + ")", Toast.LENGTH_SHORT).show());
                }
            } catch (Exception e) {
                if (userInitiated) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "檢查更新失敗：" + e.getMessage(), Toast.LENGTH_SHORT).show());
                }
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }

    private void showUpdateDialog(String remoteName, String changelog, String downloadUrl, boolean forceUpdate) {
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle("發現商店新版本 v" + remoteName)
                .setMessage(changelog.isEmpty() ? "有新版本可供升級，是否立即下載安裝？" : changelog)
                .setCancelable(!forceUpdate)
                .setPositiveButton("立即更新", (d, w) -> requestInstallOrDownload(downloadUrl, "商店更新 v" + remoteName));

        if (!forceUpdate) {
            builder.setNegativeButton("稍後再說", null);
        }
        builder.show();
    }

    private void hideSystemUI() {
        View decorView = getWindow().getDecorView();
        decorView.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        );
    }

    @Override
    public void onBackPressed() {
        webView.evaluateJavascript("window.handleAndroidBack && window.handleAndroidBack()", value -> {
            if (!"true".equals(value)) {
                if (webView.canGoBack()) {
                    webView.goBack();
                } else {
                    super.onBackPressed();
                }
            }
        });
    }

    public class AndroidBridge {
        @JavascriptInterface
        public void downloadAndInstall(String apkUrl, String appName) {
            runOnUiThread(() -> requestInstallOrDownload(apkUrl, appName));
        }

        @JavascriptInterface
        public void checkSelfUpdate(boolean manual) {
            runOnUiThread(() -> checkRemoteUpdate(manual));
        }

        @JavascriptInterface
        public void openUrlSettings() {
            runOnUiThread(MainActivity.this::promptForStoreUrl);
        }
    }

    private void requestInstallOrDownload(String apkUrl, String appName) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(MainActivity.this, "請先開啟「允許安裝未知應用程式」權限，完成後再點一次下載", Toast.LENGTH_LONG).show();
            Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
            return;
        }
        if (isDownloading) {
            Toast.makeText(MainActivity.this, "已有檔案正在下載中，請稍候...", Toast.LENGTH_SHORT).show();
            return;
        }
        startApkDownload(apkUrl, appName);
    }

    private void startApkDownload(String apkUrl, String appName) {
        isDownloading = true;
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(apkUrl);
                conn = (HttpURLConnection) url.openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                conn.connect();

                int code = conn.getResponseCode();
                if (code != HttpURLConnection.HTTP_OK) {
                    throw new Exception("HTTP " + code);
                }

                int total = conn.getContentLength();
                File cacheDir = getExternalCacheDir() != null ? getExternalCacheDir() : getCacheDir();
                File[] oldFiles = cacheDir.listFiles();
                if (oldFiles != null) {
                    for (File f : oldFiles) {
                        if (f.getName().startsWith("install_") && f.getName().endsWith(".apk")) {
                            f.delete();
                        }
                    }
                }
                File outFile = new File(cacheDir, "install_" + System.currentTimeMillis() + ".apk");

                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(outFile)) {
                    byte[] buf = new byte[16384];
                    long downloaded = 0;
                    int len;
                    int lastPct = -1;
                    while ((len = in.read(buf)) != -1) {
                        out.write(buf, 0, len);
                        downloaded += len;
                        if (total > 0) {
                            int pct = (int) (downloaded * 100L / total);
                            if (pct != lastPct) {
                                lastPct = pct;
                                notifyJsProgress(pct, appName);
                            }
                        }
                    }
                }

                runOnUiThread(() -> {
                    webView.evaluateJavascript("window.onAndroidDownloadComplete && window.onAndroidDownloadComplete(" + quoteJs(appName) + ")", null);
                    installApk(outFile);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    webView.evaluateJavascript("window.onAndroidDownloadError && window.onAndroidDownloadError(" + quoteJs(e.getMessage()) + ")", null);
                    Toast.makeText(MainActivity.this, "下載失敗：" + e.getMessage(), Toast.LENGTH_LONG).show();
                });
            } finally {
                if (conn != null) conn.disconnect();
                isDownloading = false;
            }
        }).start();
    }

    private void notifyJsProgress(int pct, String appName) {
        runOnUiThread(() -> webView.evaluateJavascript(
                "window.onAndroidDownloadProgress && window.onAndroidDownloadProgress(" + pct + "," + quoteJs(appName) + ")", null));
    }

    private void downloadGeneralFile(String url, String userAgent, String contentDisposition, String mimetype, String filename) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                pendingDlUrl = url;
                pendingDlUa = userAgent;
                pendingDlCd = contentDisposition;
                pendingDlMime = mimetype;
                pendingDlName = filename;
                requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_WRITE_STORAGE);
                return;
            }
        }
        enqueueGeneralDownload(url, userAgent, contentDisposition, mimetype, filename, true);
    }

    private void enqueueGeneralDownload(String url, String userAgent, String contentDisposition, String mimetype, String filename, boolean usePublicDir) {
        try {
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            if (mimetype != null && !mimetype.isEmpty()) req.setMimeType(mimetype);
            if (userAgent != null) req.addRequestHeader("User-Agent", userAgent);
            req.setTitle(filename);
            req.setDescription("正在下載檔案...");
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            if (usePublicDir) {
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename);
            } else {
                req.setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, filename);
            }
            DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
            if (dm != null) {
                dm.enqueue(req);
                String dirHint = usePublicDir ? "Download 資料夾" : "App 專屬下載資料夾";
                Toast.makeText(MainActivity.this, "開始下載檔案（將存至 " + dirHint + "）：" + filename, Toast.LENGTH_LONG).show();
            }
        } catch (SecurityException se) {
            if (usePublicDir) {
                enqueueGeneralDownload(url, userAgent, contentDisposition, mimetype, filename, false);
            } else {
                Toast.makeText(MainActivity.this, "檔案下載失敗：" + se.getMessage(), Toast.LENGTH_LONG).show();
            }
        } catch (Exception e) {
            Toast.makeText(MainActivity.this, "檔案下載失敗：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_WRITE_STORAGE && pendingDlUrl != null) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            String u = pendingDlUrl, ua = pendingDlUa, cd = pendingDlCd, m = pendingDlMime, n = pendingDlName;
            pendingDlUrl = null;
            enqueueGeneralDownload(u, ua, cd, m, n, granted);
        }
    }

    private void installApk(File apkFile) {
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Uri apkUri;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            apkUri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", apkFile);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } else {
            apkUri = Uri.fromFile(apkFile);
        }
        intent.setDataAndType(apkUri, "application/vnd.android.package-archive");
        startActivity(intent);
    }

    private String quoteJs(String s) {
        if (s == null) return "''";
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ").replace("\r", " ") + "'";
    }
}
