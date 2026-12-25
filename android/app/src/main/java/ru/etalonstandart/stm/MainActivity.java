package ru.etalonstandart.stm;

import android.Manifest;
import android.widget.Toast;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Bundle;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.os.Environment;
import android.provider.OpenableColumns;
import android.provider.MediaStore;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceError;
import android.webkit.SslErrorHandler;
import android.net.http.SslError;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.webkit.WebViewAssetLoader;
import android.widget.Toast;

import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends android.app.Activity {
    private static final int REQUEST_CAMERA = 4101;
    private static final int REQUEST_LOCATION = 4102;
    private static final int REQUEST_FILE_CHOOSER = 4103;
    private static final int REQUEST_INITIAL_PERMISSIONS = 4104;
    private static final int REQUEST_NATIVE_ZXING = 4105;
    private String nativeScanMode = "serial";
    private boolean pendingNativeScanAfterPermission = false;
    private String pendingNativeScanResult = null;
    private static final int MAX_MAIN_FRAME_RETRIES = 4;
    private static final long[] RETRY_DELAYS_MS = {1200L, 2500L, 5000L, 9000L};

    private WebView webView;
    private WebViewAssetLoader webViewAssetLoader;
    private volatile boolean forceBundledAssets = false;
    private ValueCallback<Uri[]> filePathCallback;
    private Uri pendingCameraUri;
    private File pendingCameraFile;
    private PermissionRequest pendingWebPermission;
    private GeolocationPermissions.Callback pendingGeoCallback;
    private String pendingGeoOrigin;
    private OnBackInvokedCallback backInvokedCallback;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private int mainFrameRetryCount = 0;
    private boolean initialPermissionsRequested = false;
    private boolean pageCommitted = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(android.graphics.Color.rgb(241, 245, 251));
        getWindow().setNavigationBarColor(android.graphics.Color.WHITE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            getWindow().getDecorView().setSystemUiVisibility(
                android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR |
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ? android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0)
            );
        }

        webView = new WebView(this);
        webView.setBackgroundColor(android.graphics.Color.rgb(241, 245, 251));
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setGeolocationEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(false);
        settings.setMediaPlaybackRequiresUserGesture(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setUserAgentString(settings.getUserAgentString() + " STMAndroid/1.0");

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(webView, true);

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");
        final File webOverrideRoot = new File(getFilesDir(), "stm-web");
        final WebViewAssetLoader.AssetsPathHandler bundledAssets =
            new WebViewAssetLoader.AssetsPathHandler(this);
        webViewAssetLoader = new WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", path -> {
                try {
                    File candidate = new File(webOverrideRoot, path).getCanonicalFile();
                    String root = webOverrideRoot.getCanonicalPath() + File.separator;
                    if (candidate.getPath().startsWith(root) && candidate.isFile()) {
                        String mime = getMimeType(candidate.getName());
                        return new android.webkit.WebResourceResponse(
                            mime, "UTF-8", new java.io.FileInputStream(candidate));
                    }
                } catch (Exception ignored) { }
                return bundledAssets.handle(path);
            })
            .build();
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                android.webkit.WebResourceResponse response = webViewAssetLoader.shouldInterceptRequest(request.getUrl());
                return response != null ? response : super.shouldInterceptRequest(view, request);
            }

            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(WebView view, String url) {
                android.webkit.WebResourceResponse response = webViewAssetLoader.shouldInterceptRequest(Uri.parse(url));
                return response != null ? response : super.shouldInterceptRequest(view, url);
            }
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleNavigation(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleNavigation(Uri.parse(url));
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                CookieManager.getInstance().flush();
            }

            @Override
            public void onPageCommitVisible(WebView view, String url) {
                super.onPageCommitVisible(view, url);
                pageCommitted = true;
                mainFrameRetryCount = 0;
                if (!initialPermissionsRequested) {
                    initialPermissionsRequested = true;
                    // Request runtime permissions only after the web app has rendered.
                    // This prevents Android permission dialogs from interrupting the first TLS/WebView load.
                    mainHandler.postDelayed(() -> {
                        if (!isFinishing() && !isDestroyed()) requestInitialPermissions();
                    }, 350L);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request != null && request.isForMainFrame()) {
                    pageCommitted = false;
                    if (!usingLocalFallback) {
                        loadBundledFallback();
                    } else {
                        scheduleMainPageRetry();
                    }
                }
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                // Never bypass certificate validation. Cancel and retry the HTTPS page instead.
                handler.cancel();
                if (error != null && error.getUrl() != null
                        && error.getUrl().startsWith("https://raw.githubusercontent.com/etalonstandart/STM/")) {
                    pageCommitted = false;
                    if (!usingLocalFallback) {
                        loadBundledFallback();
                    } else {
                        scheduleMainPageRetry();
                    }
                }
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> handleWebPermissionRequest(request));
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                runOnUiThread(() -> handleGeolocationPrompt(origin, callback));
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = callback;
                try {
                    // Show Android's native source chooser with both Camera and media/files.
                    File cameraDir = new File(getCacheDir(), "stm-camera");
                    if (!cameraDir.exists() && !cameraDir.mkdirs()) {
                        throw new IllegalStateException("Не удалось создать временную папку камеры");
                    }
                    pendingCameraFile = new File(cameraDir, "photo-" + System.currentTimeMillis() + ".jpg");
                    pendingCameraUri = FileProvider.getUriForFile(
                        MainActivity.this,
                        getPackageName() + ".fileprovider",
                        pendingCameraFile
                    );

                    boolean allowMultiple = params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE;
                    Intent mediaIntent;
                    if (Build.VERSION.SDK_INT >= 33) {
                        // Android Photo Picker opens the native media library instead of the generic Files app.
                        mediaIntent = new Intent(MediaStore.ACTION_PICK_IMAGES);
                        if (allowMultiple) {
                            mediaIntent.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 20);
                        }
                    } else {
                        mediaIntent = new Intent(Intent.ACTION_GET_CONTENT);
                        mediaIntent.addCategory(Intent.CATEGORY_OPENABLE);
                        mediaIntent.setType("image/*");
                        mediaIntent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple);
                    }
                    mediaIntent.putExtra(Intent.EXTRA_LOCAL_ONLY, true);

                    Intent cameraIntent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                    cameraIntent.putExtra(MediaStore.EXTRA_OUTPUT, pendingCameraUri);
                    cameraIntent.setClipData(ClipData.newUri(getContentResolver(), "Camera photo", pendingCameraUri));
                    cameraIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);

                    // Explicitly grant the camera app permission to write the captured image.
                    List<ResolveInfo> cameraHandlers = getPackageManager().queryIntentActivities(
                        cameraIntent, PackageManager.MATCH_DEFAULT_ONLY);
                    for (ResolveInfo handler : cameraHandlers) {
                        grantUriPermission(handler.activityInfo.packageName, pendingCameraUri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    }

                    Intent chooser = Intent.createChooser(mediaIntent, "Выберите источник фотографии");
                    chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, new Intent[]{cameraIntent});
                    chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    startActivityForResult(chooser, REQUEST_FILE_CHOOSER);
                    return true;
                } catch (Exception error) {
                    filePathCallback = null;
                    pendingCameraUri = null;
                    pendingCameraFile = null;
                    Toast.makeText(MainActivity.this, "Не удалось открыть системный выбор камеры и медиа", Toast.LENGTH_LONG).show();
                    return false;
                }
            }
        });

        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            if (url == null || url.startsWith("blob:")) {
                Toast.makeText(this, "Этот файл нужно передать через меню отправки STM", Toast.LENGTH_LONG).show();
                return;
            }
            try {
                DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
                request.setMimeType(mimeType);
                String cookie = CookieManager.getInstance().getCookie(url);
                if (cookie != null) request.addRequestHeader("Cookie", cookie);
                request.addRequestHeader("User-Agent", userAgent);
                request.setTitle(URLUtil.guessFileName(url, contentDisposition, mimeType));
                request.setDescription("Загрузка из STM");
                request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,
                    URLUtil.guessFileName(url, contentDisposition, mimeType));
                ((DownloadManager) getSystemService(DOWNLOAD_SERVICE)).enqueue(request);
                Toast.makeText(this, "Загрузка началась", Toast.LENGTH_SHORT).show();
            } catch (Exception error) {
                Toast.makeText(this, "Не удалось скачать файл", Toast.LENGTH_LONG).show();
            }
        });

        loadMainPage(false);
        // Проверяем содержимое Android-ветки в фоне. Обновлённые файлы сохраняются
        // локально и продолжают обслуживаться под тем же appassets-origin, поэтому
        // IndexedDB и localStorage приложения не меняют origin.
        startOnlineWebUpdateCheck();

        if (Build.VERSION.SDK_INT >= 33) {
            backInvokedCallback = this::handleBackAction;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                backInvokedCallback
            );
        }
    }

    // Android получает обновления веб-интерфейса только из своей ветки репозитория.
    // Локальные файлы APK остаются резервом при отсутствии сети/ошибке загрузки.
    private static final String ANDROID_BRANCH_WEB_URL =
        "https://raw.githubusercontent.com/etalonstandart/STM/android-app-independent/index.html";
    private boolean remotePageAttempted = false;
    private boolean usingLocalFallback = false;

    private static String getMimeType(String fileName) {
        String lower = fileName == null ? "" : fileName.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith(".html")) return "text/html";
        if (lower.endsWith(".js")) return "application/javascript";
        if (lower.endsWith(".json") || lower.endsWith(".webmanifest")) return "application/json";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".css")) return "text/css";
        if (lower.endsWith(".woff2")) return "font/woff2";
        return "application/octet-stream";
    }

    private void startOnlineWebUpdateCheck() {
        Thread updater = new Thread(() -> {
            try {
                String api = "https://api.github.com/repos/etalonstandart/STM/commits/android-app-independent";
                JSONObject commitInfo = new JSONObject(downloadText(api, 1024 * 1024));
                String latestSha = commitInfo.optString("sha", "");
                if (latestSha.length() < 7) return;

                android.content.SharedPreferences prefs =
                    getSharedPreferences("stm_web_updates", MODE_PRIVATE);
                if (latestSha.equals(prefs.getString("installed_sha", ""))) return;

                String base = "https://cdn.jsdelivr.net/gh/etalonstandart/STM@" + latestSha + "/";
                String[] paths = {
                    "index.html",
                    "population/index.html",
                    "commerce/index.html",
                    "html5-qrcode.min.js",
                    "manifest.json",
                    "icon.png",
                    "icon-180.png"
                };

                File root = new File(getFilesDir(), "stm-web");
                File staging = new File(getFilesDir(), "stm-web-staging");
                File previous = new File(getFilesDir(), "stm-web-previous");
                deleteRecursively(staging);
                if (!staging.mkdirs()) throw new IllegalStateException("Cannot create update staging directory");

                for (String path : paths) {
                    byte[] data = downloadBytes(base + path, 12 * 1024 * 1024);
                    if (path.endsWith(".html")) {
                        String prefix = new String(data, 0, Math.min(data.length, 256), java.nio.charset.StandardCharsets.UTF_8)
                            .toLowerCase(java.util.Locale.ROOT);
                        if (!prefix.contains("<!doctype html") && !prefix.contains("<html")) {
                            throw new IllegalStateException("Invalid HTML update: " + path);
                        }
                    }
                    File target = new File(staging, path);
                    File parent = target.getParentFile();
                    if (parent != null && !parent.exists() && !parent.mkdirs()) {
                        throw new IllegalStateException("Cannot create update directory");
                    }
                    try (FileOutputStream output = new FileOutputStream(target)) {
                        output.write(data);
                        output.getFD().sync();
                    }
                }

                // Switch complete bundle only after all files have downloaded and passed validation.
                deleteRecursively(previous);
                boolean hadCurrent = root.exists();
                if (hadCurrent && !root.renameTo(previous)) {
                    throw new IllegalStateException("Cannot preserve previous web bundle");
                }
                if (!staging.renameTo(root)) {
                    if (hadCurrent) previous.renameTo(root);
                    throw new IllegalStateException("Cannot activate downloaded web bundle");
                }
                prefs.edit().putString("installed_sha", latestSha).apply();
                deleteRecursively(previous);

                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(MainActivity.this,
                            "Обновление STM загружено. Новая версия откроется при следующем запуске.",
                            Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Exception error) {
                android.util.Log.w("STM", "Online web update skipped; bundled/current version remains active", error);
            }
        }, "STM-Web-Updater");
        updater.setDaemon(true);
        updater.start();
    }

    private static String downloadText(String address, int maxBytes) throws Exception {
        return new String(downloadBytes(address, maxBytes), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static byte[] downloadBytes(String address, int maxBytes) throws Exception {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(address).openConnection();
            connection.setConnectTimeout(12000);
            connection.setReadTimeout(20000);
            connection.setRequestProperty("User-Agent", "STM-Android-Updater/1.0");
            connection.setRequestProperty("Accept", "*/*");
            connection.setInstanceFollowRedirects(true);
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new IllegalStateException("HTTP " + status + " for " + address);
            try (InputStream input = new BufferedInputStream(connection.getInputStream());
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[16384];
                int total = 0;
                int count;
                while ((count = input.read(buffer)) != -1) {
                    total += count;
                    if (total > maxBytes) throw new IllegalStateException("Update file exceeds size limit");
                    output.write(buffer, 0, count);
                }
                return output.toByteArray();
            }
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    // Загружаем интерфейс из APK или из проверенного локального веб-пакета.
    // raw.githubusercontent.com никогда не открывается в WebView напрямую.
    private void loadMainPage(boolean bypassCache) {
        if (webView == null || isFinishing() || isDestroyed()) return;
        webView.getSettings().setCacheMode(
            bypassCache ? WebSettings.LOAD_NO_CACHE : WebSettings.LOAD_DEFAULT
        );
        usingLocalFallback = true;
        webView.loadUrl("https://appassets.androidplatform.net/assets/www/index.html");
    }

    private void loadBundledFallback() {
        if (webView == null || isFinishing() || isDestroyed()) return;
        usingLocalFallback = true;
        // Bypass downloaded web files; reloading the same appassets URL otherwise
        // still serves a corrupt override instead of the safe APK copy.
        forceBundledAssets = true;
        pageCommitted = false;
        mainFrameRetryCount = 0;
        webView.getSettings().setCacheMode(WebSettings.LOAD_DEFAULT);
        webView.loadUrl("https://appassets.androidplatform.net/assets/www/index.html");
    }

    private void scheduleMainPageRetry() {
        if (mainFrameRetryCount >= MAX_MAIN_FRAME_RETRIES || webView == null) {
            runOnUiThread(() -> Toast.makeText(
                MainActivity.this,
                "Не удалось загрузить STM из Android-ветки. Проверьте интернет или перезапустите приложение.",
                Toast.LENGTH_LONG
            ).show());
            return;
        }
        final int retryIndex = mainFrameRetryCount++;
        long delay = RETRY_DELAYS_MS[Math.min(retryIndex, RETRY_DELAYS_MS.length - 1)];
        mainHandler.removeCallbacksAndMessages(null);
        mainHandler.postDelayed(() -> {
            if (webView == null || isFinishing() || isDestroyed() || pageCommitted) return;
            loadMainPage(true);
        }, delay);
    }

    private boolean handleNavigation(Uri uri) {
        if (uri == null) return true;
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
        if ("https".equals(scheme) && ("appassets.androidplatform.net".equals(host) || "raw.githubusercontent.com".equals(host))) return false;
        if ("http".equals(scheme) || "https".equals(scheme) || "geo".equals(scheme)
                || "tel".equals(scheme) || "mailto".equals(scheme)) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, uri));
            } catch (ActivityNotFoundException ignored) {
                Toast.makeText(this, "Нет приложения для открытия этой ссылки", Toast.LENGTH_SHORT).show();
            }
            return true;
        }
        return true;
    }

    private void requestInitialPermissions() {
        android.content.SharedPreferences prefs = getSharedPreferences("stm_permissions", MODE_PRIVATE);
        if (prefs.getBoolean("first_request_done", false)) return;

        boolean cameraGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED;
        boolean fineGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            == PackageManager.PERMISSION_GRANTED;
        boolean coarseGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
            == PackageManager.PERMISSION_GRANTED;

        if (cameraGranted && (fineGranted || coarseGranted)) {
            prefs.edit().putBoolean("first_request_done", true).apply();
            return;
        }

        requestPermissions(new String[]{
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        }, REQUEST_INITIAL_PERMISSIONS);
    }

    private void handleWebPermissionRequest(PermissionRequest request) {
        boolean needsCamera = false;
        for (String resource : request.getResources()) {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)) needsCamera = true;
        }
        if (!needsCamera) {
            request.deny();
            return;
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            request.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
        } else {
            pendingWebPermission = request;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST_CAMERA);
        }
    }

    private void handleGeolocationPrompt(String origin, GeolocationPermissions.Callback callback) {
        boolean granted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            || ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        if (granted) {
            callback.invoke(origin, true, false);
        } else {
            pendingGeoOrigin = origin;
            pendingGeoCallback = callback;
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, REQUEST_LOCATION);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (requestCode == REQUEST_INITIAL_PERMISSIONS) {
            getSharedPreferences("stm_permissions", MODE_PRIVATE)
                .edit().putBoolean("first_request_done", true).apply();
        } else if (requestCode == REQUEST_CAMERA) {
            if (pendingWebPermission != null) {
                if (granted) pendingWebPermission.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
                else pendingWebPermission.deny();
                pendingWebPermission = null;
            }
            if (pendingNativeScanAfterPermission) {
                pendingNativeScanAfterPermission = false;
                if (granted) mainHandler.post(this::launchNativeZXingScan);
                else returnNativeScanToWeb(null, true);
            }
        } else if (requestCode == REQUEST_LOCATION && pendingGeoCallback != null) {
            boolean locationGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            pendingGeoCallback.invoke(pendingGeoOrigin, locationGranted, false);
            pendingGeoCallback = null;
            pendingGeoOrigin = null;
        }
    }

    private class AndroidBridge {
        @JavascriptInterface
        public void showToast(String message) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this, message == null ? "" : message, Toast.LENGTH_SHORT).show());
        }

        @JavascriptInterface
        public void shareFiles(String json) {
            runOnUiThread(() -> shareFilesOnAndroid(json));
        }

        @JavascriptInterface
        public void scanBarcode(String mode) {
            runOnUiThread(() -> startNativeZXingScan(mode));
        }

    }

    private void shareFilesOnAndroid(String json) {
        try {
            JSONObject payload = new JSONObject(json);
            JSONArray files = payload.optJSONArray("files");
            if (files == null || files.length() == 0) {
                Toast.makeText(this, "Нет файлов для отправки", Toast.LENGTH_SHORT).show();
                return;
            }

            File shareDir = new File(getCacheDir(), "stm-share");
            if (!shareDir.exists() && !shareDir.mkdirs()) throw new IllegalStateException("Не удалось создать временную папку");
            // Keep the original ZIP filename; use a unique folder for each share operation.
            File sessionDir = new File(shareDir, Long.toString(System.nanoTime()));
            if (!sessionDir.mkdirs()) throw new IllegalStateException("Не удалось подготовить файлы к отправке");

            ArrayList<Uri> uris = new ArrayList<>();
            String commonMime = null;
            for (int i = 0; i < files.length(); i++) {
                JSONObject item = files.getJSONObject(i);
                String name = item.optString("name", "stm-file-" + (i + 1));
                String mime = item.optString("type", "application/octet-stream");
                String base64 = item.optString("base64", "");
                byte[] bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT);
                String safeName = name.replaceAll("[^A-Za-z0-9А-Яа-я._-]", "_");
                if (safeName.trim().isEmpty()) safeName = "stm-file-" + (i + 1);
                File target = new File(sessionDir, safeName);
                try (FileOutputStream output = new FileOutputStream(target)) {
                    output.write(bytes);
                    output.flush();
                }
                uris.add(FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", target));
                if (commonMime == null) commonMime = mime;
                else if (!commonMime.equals(mime)) commonMime = "*/*";
            }

            Intent intent;
            if (uris.size() == 1) {
                // ACTION_SEND reliably passes the report text as a caption with one ZIP.
                intent = new Intent(Intent.ACTION_SEND);
                intent.putExtra(Intent.EXTRA_STREAM, uris.get(0));
            } else {
                intent = new Intent(Intent.ACTION_SEND_MULTIPLE);
                intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
            }
            intent.setType(commonMime == null ? "*/*" : commonMime);
            intent.putExtra(Intent.EXTRA_TEXT, payload.optString("text", ""));
            intent.putExtra(Intent.EXTRA_SUBJECT, payload.optString("title", "Фотоотчёт"));
            intent.putExtra(Intent.EXTRA_TITLE, payload.optString("title", "Фотоотчёт"));
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            ClipData clip = ClipData.newUri(getContentResolver(), "STM files", uris.get(0));
            for (int i = 1; i < uris.size(); i++) clip.addItem(new ClipData.Item(uris.get(i)));
            intent.setClipData(clip);
            startActivity(Intent.createChooser(intent, "Отправить из STM"));
        } catch (Exception error) {
            Toast.makeText(this, "Не удалось подготовить файлы к отправке", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_NATIVE_ZXING) {
            String scannedText = null;
            if (resultCode == RESULT_OK && data != null) {
                com.google.zxing.integration.android.IntentResult scanResult =
                    com.google.zxing.integration.android.IntentIntegrator.parseActivityResult(resultCode, data);
                if (scanResult != null) scannedText = scanResult.getContents();
                if (scannedText == null) {
                    scannedText = data.getStringExtra(com.google.zxing.client.android.Intents.Scan.RESULT);
                }
            }
            // Keep the result until the WebView has resumed; evaluating JS while the
            // capture Activity is still transitioning can silently lose the callback.
            pendingNativeScanResult = createNativeScanPayload(scannedText, scannedText == null);
            // onActivityResult can arrive after onResume on some Android builds; retry once the WebView settles.
            mainHandler.postDelayed(this::deliverPendingNativeScanResult, 300L);
            return;
        }
        if (requestCode == REQUEST_FILE_CHOOSER && filePathCallback != null) {
            Uri[] results = null;
            if (resultCode == RESULT_OK) {
                // Camera apps normally return RESULT_OK with a null Intent when EXTRA_OUTPUT is used.
                if (pendingCameraFile != null && pendingCameraFile.exists() && pendingCameraFile.length() > 0) {
                    results = new Uri[]{pendingCameraUri};
                } else if (data != null && data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) results[i] = data.getClipData().getItemAt(i).getUri();
                } else if (data != null && data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
            pendingCameraUri = null;
            pendingCameraFile = null;
        }
    }

    private void launchNativeZXingScan() {
        try {
            com.google.zxing.integration.android.IntentIntegrator integrator =
                new com.google.zxing.integration.android.IntentIntegrator(this);
            integrator.setCaptureActivity(StmCaptureActivity.class);
            integrator.addExtra("stm_sim_mode", "sim".equals(nativeScanMode) ? "sim" : "serial");
            integrator.setRequestCode(REQUEST_NATIVE_ZXING);
            if ("sim".equals(nativeScanMode)) {
                integrator.setDesiredBarcodeFormats(
                    com.google.zxing.integration.android.IntentIntegrator.ONE_D_CODE_TYPES);
            } else {
                integrator.setDesiredBarcodeFormats(
                    com.google.zxing.integration.android.IntentIntegrator.DATA_MATRIX,
                    com.google.zxing.integration.android.IntentIntegrator.QR_CODE,
                    com.google.zxing.integration.android.IntentIntegrator.PDF_417);
            }
            integrator.setPrompt("STM • " + ("sim".equals(nativeScanMode)
                ? "Сканирование SIM-карты" : "Сканирование номера счётчика"));
            integrator.setCameraId(0);
            integrator.setBeepEnabled(false);
            integrator.setBarcodeImageEnabled(false);
            integrator.setOrientationLocked(true);
            integrator.setTorchEnabled(false);
            integrator.setTimeout(120000L);
            integrator.initiateScan();
        } catch (Exception e) {
            Toast.makeText(this, "Не удалось запустить нативный ZXing", Toast.LENGTH_LONG).show();
            returnNativeScanToWeb(null, true);
        }
    }

    private void startNativeZXingScan(String mode) {
        nativeScanMode = "sim".equals(mode) ? "sim" : "serial";
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            pendingNativeScanAfterPermission = true;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST_CAMERA);
            return;
        }
        launchNativeZXingScan();
    }

    private String createNativeScanPayload(String contents, boolean cancelled) {
        try {
            JSONObject result = new JSONObject();
            result.put("mode", nativeScanMode);
            result.put("text", contents == null ? "" : contents);
            result.put("cancelled", cancelled);
            return result.toString();
        } catch (Exception ignored) {
            return "{\\\"mode\\\":\\\"serial\\\",\\\"text\\\":\\\"\\\",\\\"cancelled\\\":true}";
        }
    }

    private void returnNativeScanToWeb(String contents, boolean cancelled) {
        pendingNativeScanResult = createNativeScanPayload(contents, cancelled);
        deliverPendingNativeScanResult();
    }

    private void deliverPendingNativeScanResult() {
        if (webView == null || pendingNativeScanResult == null || isFinishing() || isDestroyed()) return;
        final String payload = pendingNativeScanResult;
        pendingNativeScanResult = null;
        webView.post(() -> {
            if (webView == null || isFinishing() || isDestroyed()) {
                pendingNativeScanResult = payload;
                return;
            }
            webView.evaluateJavascript(
                "(function(){ if (typeof window.onNativeBarcodeScanResult === 'function') { window.onNativeBarcodeScanResult(" + payload + "); return true; } return false; })()",
                value -> {
                    if (value == null || "null".equals(value) || "false".equals(value)) {
                        // Callback may not be ready yet if the bundled page is still initializing.
                        pendingNativeScanResult = payload;
                        mainHandler.postDelayed(this::deliverPendingNativeScanResult, 350L);
                    }
                }
            );
        });
    }

    private void handleBackAction() {
        if (webView == null) {
            finish();
            return;
        }
        webView.evaluateJavascript(
            "(function(){"
                + "if(typeof window.stmHandleShellBack==='function' && window.stmHandleShellBack()===true)return true;"
                + "if(typeof window.stmHandleAndroidBack==='function' && window.stmHandleAndroidBack()===true)return true;"
                + "return false;"
                + "})()",
            value -> {
                // Android edge-swipe / system Back must never destroy the STM
                // Activity just because a page-level handler did not respond.
                // Let the web app close its modal or navigate internally; only
                // traverse WebView history when there is a real previous page.
                if ("true".equals(value)) return;
                if (webView != null && webView.canGoBack()) {
                    webView.goBack();
                    return;
                }
                // Stay on the current page. Calling finish() here was causing
                // Android to return to the launcher and lose active UI state
                // (including the signature modal's ability to reopen).
            }
        );
    }

    @Override
    public void onBackPressed() {
        handleBackAction();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.onResume();
            deliverPendingNativeScanResult();
            if (!pageCommitted && mainFrameRetryCount < MAX_MAIN_FRAME_RETRIES) scheduleMainPageRetry();
        }
    }

    @Override
    protected void onPause() {
        if (webView != null) webView.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (Build.VERSION.SDK_INT >= 33 && backInvokedCallback != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backInvokedCallback);
            backInvokedCallback = null;
        }
        mainHandler.removeCallbacksAndMessages(null);
        if (webView != null) {
            webView.removeJavascriptInterface("AndroidBridge");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
