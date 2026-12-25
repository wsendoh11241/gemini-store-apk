package com.store543.tv;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends AppCompatActivity {

    private static final String PREF_NAME = "store543_prefs";
    private static final String KEY_STORE_URL = "store_url";
    private static final String FALLBACK_STORE_URL = "";
    private static final int REQ_WRITE_STORAGE = 1001;

    private WebView webView;
    private String currentStoreUrl = "";

    private final Object tasksLock = new Object();
    private final LinkedHashMap<String, DownloadTask> tasks = new LinkedHashMap<>();
    private DownloadTask pendingPermissionTask = null;

    private static class DownloadTask {
        String id;
        String url;
        String name;
        String icon;
        boolean isApk;
        String state = "paused"; // downloading, paused, completed, error
        int progress = 0;
        long downloadedBytes = 0;
        long totalBytes = 0;
        String errorMsg = "";
        String localPath = "";
        String savedHint = "";
        volatile boolean pauseRequested = false;
        volatile boolean cancelRequested = false;
        Thread worker = null;

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("url", url);
                o.put("name", name);
                o.put("icon", icon != null ? icon : "");
                o.put("is_apk", isApk);
                o.put("state", state);
                o.put("progress", progress);
                o.put("downloaded_bytes", downloadedBytes);
                o.put("total_bytes", totalBytes);
                o.put("error", errorMsg != null ? errorMsg : "");
                o.put("saved_hint", savedHint != null ? savedHint : "");
            } catch (Exception ignored) {
            }
            return o;
        }
    }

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
            String taskId = "dl_" + Math.abs((url != null ? url : String.valueOf(System.currentTimeMillis())).hashCode());
            startOrResumeTask(taskId, url, guessName != null ? guessName : "檔案下載", "", isApk);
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
        input.setHint("例如：http://99320.168ro.top:2095/");
        if (!currentStoreUrl.isEmpty()) input.setText(currentStoreUrl);

        new AlertDialog.Builder(this)
                .setTitle("設定商店網址")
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
                            .edit()
                            .putString(KEY_STORE_URL, normalized)
                            .apply();
                    currentStoreUrl = normalized;
                    loadStoreAndCheckUpdate(currentStoreUrl);
                })
                .show();
    }

    private void loadStoreAndCheckUpdate(String url) {
        webView.loadUrl(url);
        checkRemoteUpdate(false);
    }

    private void checkRemoteUpdate(boolean manualTrigger) {
        if (currentStoreUrl.isEmpty()) return;
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(currentStoreUrl + "api.php?action=version&t=" + System.currentTimeMillis());
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) return;

                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }

                JSONObject json = new JSONObject(sb.toString());
                int remoteCode = json.optInt("version_code", 0);
                String remoteName = json.optString("version_name", "");
                String changelog = json.optString("changelog", "");
                String downloadUrl = json.optString("download_url", "");
                boolean forceUpdate = json.optBoolean("force_update", false);

                if (remoteCode > BuildConfig.VERSION_CODE && !downloadUrl.isEmpty()) {
                    runOnUiThread(() -> showUpdateDialog(remoteName, changelog, downloadUrl, forceUpdate));
                } else if (manualTrigger) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "目前已是最新版本 (v" + BuildConfig.VERSION_NAME + ")", Toast.LENGTH_SHORT).show());
                }
            } catch (Exception e) {
                if (manualTrigger) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "檢查更新失敗，請確認網路狀態", Toast.LENGTH_SHORT).show());
                }
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }

    private void showUpdateDialog(String remoteName, String changelog, String downloadUrl, boolean forceUpdate) {
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle("發現新版本 v" + remoteName)
                .setMessage(changelog.isEmpty() ? "有新的商店版本可供更新，是否立即下載安裝？" : changelog)
                .setCancelable(!forceUpdate)
                .setPositiveButton("立即更新", (d, w) ->
                        startOrResumeTask("self_update", downloadUrl, "商店更新 v" + remoteName, "", true));
        if (!forceUpdate) {
            builder.setNegativeButton("稍後再說", null);
        }
        builder.show();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUI();
    }

    private void hideSystemUI() {
        View decorView = getWindow().getDecorView();
        decorView.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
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
            String taskId = "apk_" + Math.abs((apkUrl != null ? apkUrl : appName).hashCode());
            runOnUiThread(() -> startOrResumeTask(taskId, apkUrl, appName, "", true));
        }

        @JavascriptInterface
        public void startTask(String id, String url, String name, String icon, boolean isApk) {
            runOnUiThread(() -> startOrResumeTask(id, url, name, icon, isApk));
        }

        @JavascriptInterface
        public void pauseTask(String id) {
            runOnUiThread(() -> pauseDownloadTask(id));
        }

        @JavascriptInterface
        public void cancelTask(String id) {
            runOnUiThread(() -> cancelDownloadTask(id));
        }

        @JavascriptInterface
        public void startAllTasks() {
            runOnUiThread(MainActivity.this::resumeAllTasks);
        }

        @JavascriptInterface
        public void cancelAllTasks() {
            runOnUiThread(MainActivity.this::cancelAllDownloadTasks);
        }

        @JavascriptInterface
        public void installTask(String id) {
            runOnUiThread(() -> installCompletedTask(id));
        }

        @JavascriptInterface
        public String getTasksJson() {
            return buildTasksJsonString();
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

    private String sanitizeId(String id) {
        if (id == null) return "task";
        String clean = id.replaceAll("[^a-zA-Z0-9_\\-]", "_");
        return clean.isEmpty() ? "task" : clean;
    }

    private String sanitizeFilename(String name, String url, boolean isApk) {
        String base = (name != null && !name.trim().isEmpty()) ? name.trim() : "download";
        base = base.replaceAll("[\\\\/:*?\"<>|]", "_");
        if (isApk) {
            return base.toLowerCase().endsWith(".apk") ? base : (base + ".apk");
        }
        String ext = "";
        if (url != null) {
            int q = url.indexOf('?');
            String cleanUrl = q >= 0 ? url.substring(0, q) : url;
            int dot = cleanUrl.lastIndexOf('.');
            int slash = cleanUrl.lastIndexOf('/');
            if (dot > slash && dot < cleanUrl.length() - 1) {
                ext = cleanUrl.substring(dot);
            }
        }
        if (!ext.isEmpty() && !base.toLowerCase().endsWith(ext.toLowerCase())) {
            return base + ext;
        }
        return base;
    }

    private File getPartFile(DownloadTask task) {
        File cacheDir = getExternalCacheDir() != null ? getExternalCacheDir() : getCacheDir();
        File dir = new File(cacheDir, "dl_parts");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, sanitizeId(task.id) + ".part");
    }

    private File getFinalFile(DownloadTask task, boolean usePublicDownloadDir) {
        if (task.isApk) {
            File cacheDir = getExternalCacheDir() != null ? getExternalCacheDir() : getCacheDir();
            return new File(cacheDir, "install_" + sanitizeId(task.id) + ".apk");
        }
        String fname = sanitizeFilename(task.name, task.url, false);
        if (usePublicDownloadDir) {
            File pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (!pub.exists()) pub.mkdirs();
            return new File(pub, fname);
        }
        File priv = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (priv == null) priv = getFilesDir();
        if (!priv.exists()) priv.mkdirs();
        return new File(priv, fname);
    }

    private void startOrResumeTask(String id, String url, String name, String icon, boolean isApk) {
        if (url == null || url.trim().isEmpty()) return;

        if (isApk && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(MainActivity.this, "請先開啟「允許安裝未知應用程式」權限，完成後再點一次下載", Toast.LENGTH_LONG).show();
            Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
            return;
        }

        DownloadTask task;
        synchronized (tasksLock) {
            task = tasks.get(id);
            if (task == null) {
                task = new DownloadTask();
                task.id = id;
                task.url = url;
                task.name = (name != null && !name.isEmpty()) ? name : "未命名檔案";
                task.icon = icon != null ? icon : "";
                task.isApk = isApk;
                tasks.put(id, task);
            } else {
                task.url = url;
                if (name != null && !name.isEmpty()) task.name = name;
                if (icon != null && !icon.isEmpty()) task.icon = icon;
                task.isApk = isApk;
                if ("downloading".equals(task.state)) {
                    Toast.makeText(this, task.name + " 正在下載中...", Toast.LENGTH_SHORT).show();
                    return;
                }
                if ("completed".equals(task.state) && task.localPath != null && new File(task.localPath).exists()) {
                    if (task.isApk) {
                        installApk(new File(task.localPath));
                        return;
                    }
                }
            }
        }

        // Android 6~9 非 APK 檔案需請求寫入外部儲存權限才能存進公共 Download/
        if (!isApk && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                pendingPermissionTask = task;
                requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_WRITE_STORAGE);
                return;
            }
        }

        launchTaskWorker(task, true);
    }

    private long getConnContentLength(HttpURLConnection conn) {
        try {
            String cl = conn.getHeaderField("Content-Length");
            if (cl != null && !cl.trim().isEmpty()) return Long.parseLong(cl.trim());
        } catch (Exception ignored) {}
        return conn.getContentLength();
    }

    private void launchTaskWorker(DownloadTask task, boolean allowPublicDir) {
        synchronized (tasksLock) {
            if ("downloading".equals(task.state)) return;
            task.pauseRequested = false;
            task.cancelRequested = false;
            task.errorMsg = "";
            task.state = "downloading";
        }
        pushTasksUpdateToJs();

        Thread worker = new Thread(() -> {
            HttpURLConnection conn = null;
            File partFile = getPartFile(task);
            try {
                long existing = partFile.exists() ? partFile.length() : 0;
                URL u = new URL(task.url);
                conn = (HttpURLConnection) u.openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                if (existing > 0) {
                    conn.setRequestProperty("Range", "bytes=" + existing + "-");
                }
                conn.connect();

                int code = conn.getResponseCode();
                boolean append = false;
                long totalSize = -1;

                if (code == HttpURLConnection.HTTP_PARTIAL) {
                    append = true;
                    long cl = getConnContentLength(conn);
                    if (cl > 0) totalSize = existing + cl;
                } else if (code == HttpURLConnection.HTTP_OK) {
                    append = false;
                    existing = 0;
                    totalSize = getConnContentLength(conn);
                } else if (code == 416) {
                    // Range 超出範圍，重新從頭下載
                    conn.disconnect();
                    if (partFile.exists()) partFile.delete();
                    existing = 0;
                    conn = (HttpURLConnection) u.openConnection();
                    conn.setInstanceFollowRedirects(true);
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(30000);
                    conn.connect();
                    if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) {
                        throw new Exception("HTTP " + conn.getResponseCode());
                    }
                    totalSize = getConnContentLength(conn);
                } else {
                    throw new Exception("HTTP " + code);
                }

                synchronized (tasksLock) {
                    task.downloadedBytes = existing;
                    if (totalSize > 0) task.totalBytes = totalSize;
                    if (task.totalBytes > 0) {
                        task.progress = (int) Math.min(99, (task.downloadedBytes * 100L) / task.totalBytes);
                    }
                }
                pushTasksUpdateToJs();

                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(partFile, append)) {
                    byte[] buf = new byte[16384];
                    long downloaded = existing;
                    int len;
                    int lastPct = task.progress;
                    long lastPushTime = System.currentTimeMillis();

                    while ((len = in.read(buf)) != -1) {
                        if (task.cancelRequested) {
                            break;
                        }
                        if (task.pauseRequested) {
                            break;
                        }
                        out.write(buf, 0, len);
                        downloaded += len;

                        int pct = lastPct;
                        if (task.totalBytes > 0) {
                            pct = (int) Math.min(100, (downloaded * 100L) / task.totalBytes);
                        }
                        long now = System.currentTimeMillis();
                        if (pct != lastPct || (now - lastPushTime) >= 400) {
                            lastPct = pct;
                            lastPushTime = now;
                            synchronized (tasksLock) {
                                task.downloadedBytes = downloaded;
                                task.progress = pct;
                            }
                            pushTasksUpdateToJs();
                            notifyJsProgress(pct, task.name);
                        }
                    }
                }

                if (task.cancelRequested) {
                    if (partFile.exists()) partFile.delete();
                    synchronized (tasksLock) {
                        tasks.remove(task.id);
                    }
                    pushTasksUpdateToJs();
                    return;
                }

                if (task.pauseRequested) {
                    synchronized (tasksLock) {
                        task.state = "paused";
                    }
                    pushTasksUpdateToJs();
                    return;
                }

                // 下載完成：搬移至最終位置
                File finalFile = getFinalFile(task, allowPublicDir);
                boolean moved = moveFileSafely(partFile, finalFile);
                if (!moved && !task.isApk && allowPublicDir) {
                    // 若公共 Download 寫入失敗，退回 App 專屬下載目錄
                    finalFile = getFinalFile(task, false);
                    moved = moveFileSafely(partFile, finalFile);
                    task.savedHint = "App 專屬下載資料夾";
                } else if (!task.isApk) {
                    task.savedHint = allowPublicDir ? "Download/" + finalFile.getName() : "App 專屬下載資料夾";
                }
                if (!moved) {
                    throw new Exception("無法儲存檔案至裝置空間");
                }

                final File readyFile = finalFile;
                synchronized (tasksLock) {
                    task.state = "completed";
                    task.progress = 100;
                    task.downloadedBytes = readyFile.length();
                    if (task.totalBytes <= 0) task.totalBytes = readyFile.length();
                    task.localPath = readyFile.getAbsolutePath();
                }
                pushTasksUpdateToJs();

                runOnUiThread(() -> {
                    webView.evaluateJavascript("window.onAndroidDownloadComplete && window.onAndroidDownloadComplete(" + quoteJs(task.name) + ")", null);
                    if (task.isApk) {
                        installApk(readyFile);
                    } else {
                        Toast.makeText(MainActivity.this, "下載完成，已存至 " + task.savedHint, Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Exception e) {
                if (task.cancelRequested) {
                    if (partFile.exists()) partFile.delete();
                    synchronized (tasksLock) {
                        tasks.remove(task.id);
                    }
                } else if (task.pauseRequested) {
                    synchronized (tasksLock) {
                        task.state = "paused";
                    }
                } else {
                    synchronized (tasksLock) {
                        task.state = "error";
                        task.errorMsg = e.getMessage() != null ? e.getMessage() : "連線中斷";
                    }
                    runOnUiThread(() -> {
                        webView.evaluateJavascript("window.onAndroidDownloadError && window.onAndroidDownloadError(" + quoteJs(task.errorMsg) + ")", null);
                        Toast.makeText(MainActivity.this, task.name + " 下載失敗：" + task.errorMsg, Toast.LENGTH_LONG).show();
                    });
                }
                pushTasksUpdateToJs();
            } finally {
                if (conn != null) conn.disconnect();
                synchronized (tasksLock) {
                    task.worker = null;
                }
            }
        });

        synchronized (tasksLock) {
            task.worker = worker;
        }
        worker.start();
    }

    private boolean moveFileSafely(File src, File dst) {
        try {
            if (dst.exists()) dst.delete();
            if (src.renameTo(dst)) return true;
            try (InputStream in = new java.io.FileInputStream(src);
                 FileOutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[16384];
                int len;
                while ((len = in.read(buf)) != -1) {
                    out.write(buf, 0, len);
                }
            }
            src.delete();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void pauseDownloadTask(String id) {
        synchronized (tasksLock) {
            DownloadTask t = tasks.get(id);
            if (t != null && "downloading".equals(t.state)) {
                t.pauseRequested = true;
                t.state = "paused";
            }
        }
        pushTasksUpdateToJs();
    }

    private void cancelDownloadTask(String id) {
        DownloadTask removed;
        synchronized (tasksLock) {
            removed = tasks.get(id);
            if (removed != null) {
                removed.cancelRequested = true;
                if (!"downloading".equals(removed.state)) {
                    tasks.remove(id);
                }
            }
        }
        if (removed != null && !"downloading".equals(removed.state)) {
            File part = getPartFile(removed);
            if (part.exists()) part.delete();
        }
        pushTasksUpdateToJs();
    }

    private void resumeAllTasks() {
        List<DownloadTask> toStart = new ArrayList<>();
        synchronized (tasksLock) {
            for (DownloadTask t : tasks.values()) {
                if ("paused".equals(t.state) || "error".equals(t.state)) {
                    toStart.add(t);
                }
            }
        }
        for (DownloadTask t : toStart) {
            launchTaskWorker(t, true);
        }
    }

    private void cancelAllDownloadTasks() {
        List<DownloadTask> all;
        synchronized (tasksLock) {
            all = new ArrayList<>(tasks.values());
            for (DownloadTask t : all) {
                t.cancelRequested = true;
            }
            tasks.clear();
        }
        for (DownloadTask t : all) {
            File part = getPartFile(t);
            if (part.exists()) part.delete();
        }
        pushTasksUpdateToJs();
    }

    private void installCompletedTask(String id) {
        DownloadTask t;
        synchronized (tasksLock) {
            t = tasks.get(id);
        }
        if (t == null || t.localPath == null || t.localPath.isEmpty()) {
            Toast.makeText(this, "找不到已下載的檔案，請重新下載", Toast.LENGTH_SHORT).show();
            return;
        }
        File f = new File(t.localPath);
        if (!f.exists()) {
            Toast.makeText(this, "檔案已被清除，請重新下載", Toast.LENGTH_SHORT).show();
            return;
        }
        if (t.isApk) {
            installApk(f);
        } else {
            Toast.makeText(this, "檔案已儲存於：" + t.savedHint, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_WRITE_STORAGE && pendingPermissionTask != null) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            DownloadTask t = pendingPermissionTask;
            pendingPermissionTask = null;
            launchTaskWorker(t, granted);
        }
    }

    private String buildTasksJsonString() {
        JSONArray arr = new JSONArray();
        synchronized (tasksLock) {
            for (DownloadTask t : tasks.values()) {
                arr.put(t.toJson());
            }
        }
        return arr.toString();
    }

    private void pushTasksUpdateToJs() {
        final String json = buildTasksJsonString();
        runOnUiThread(() -> webView.evaluateJavascript(
                "window.onAndroidTasksUpdate && window.onAndroidTasksUpdate(" + JSONObject.quote(json) + ")", null));
    }

    private void notifyJsProgress(int pct, String appName) {
        runOnUiThread(() -> webView.evaluateJavascript(
                "window.onAndroidDownloadProgress && window.onAndroidDownloadProgress(" + pct + "," + quoteJs(appName) + ")", null));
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
