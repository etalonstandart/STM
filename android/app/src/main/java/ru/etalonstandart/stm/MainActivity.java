package ru.etalonstandart.stm;

import android.Manifest;
import android.app.Dialog;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Color;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.TextView;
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
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.camera.camera2.interop.Camera2Interop;
import android.hardware.camera2.CaptureRequest;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.core.FocusMeteringAction;
import androidx.camera.core.MeteringPointFactory;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.LifecycleOwner;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.mlkit.vision.barcode.BarcodeScanner;
import com.google.mlkit.vision.barcode.BarcodeScannerOptions;
import com.google.mlkit.vision.barcode.BarcodeScanning;
import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.common.InputImage;
import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends ComponentActivity {
    private static final int REQUEST_CAMERA = 4101;
    private static final int REQUEST_LOCATION = 4102;
    private static final int REQUEST_FILE_CHOOSER = 4103;
    private static final int REQUEST_INITIAL_PERMISSIONS = 4104;
    private static final int MAX_MAIN_FRAME_RETRIES = 4;
    private static final long[] RETRY_DELAYS_MS = {1200L, 2500L, 5000L, 9000L};

    private WebView webView;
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
    private Dialog nativeScannerDialog;
    private ProcessCameraProvider cameraProvider;
    private Camera nativeCamera;
    private BarcodeScanner nativeBarcodeScanner;
    private ImageAnalysis nativeImageAnalysis;
    private boolean nativeScanActive = false;
    private boolean nativeScanBusy = false;
    private ExecutorService cameraExecutor;
    private Button nativeTorchButton;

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
        webView.setWebViewClient(new WebViewClient() {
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
                installNativeScannerBridge();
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
                    scheduleMainPageRetry();
                }
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                // Never bypass certificate validation. Cancel and retry the HTTPS page instead.
                handler.cancel();
                if (error != null && error.getUrl() != null
                        && error.getUrl().startsWith("https://etalonstandart.github.io/")) {
                    pageCommitted = false;
                    scheduleMainPageRetry();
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

        if (Build.VERSION.SDK_INT >= 33) {
            backInvokedCallback = this::handleBackAction;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                backInvokedCallback
            );
        }
    }

    // Route barcode scanning to CameraX + ML Kit on Android.
    // The PWA's browser camera scanner remains untouched on iPhone.
    private void installNativeScannerBridge() {
        if (webView == null || isFinishing() || isDestroyed()) return;
        String script =
            "(function(){" +
            "if(window.__stmNativeScannerBridgeInstalled)return;" +
            "window.__stmNativeScannerBridgeInstalled=true;" +
            "document.addEventListener('click',function(event){" +
            "var button=event.target&&event.target.closest?event.target.closest('.scan-btn'):null;" +
            "if(!button||button.disabled)return;" +
            "var row=button.parentElement;" +
            "var input=row?row.querySelector('input[type=text],input:not([type])'):null;" +
            "if(!input)return;" +
            "event.preventDefault();event.stopPropagation();event.stopImmediatePropagation();" +
            "window.__stmNativeScannerTarget=input;" +
            "var hint=(input.getAttribute('placeholder')||'').toLowerCase();" +
            "var mode=hint.indexOf('sim')>=0?'sim':'serial';" +
            "if(window.AndroidBridge&&window.AndroidBridge.openNativeScanner){" +
            "window.AndroidBridge.openNativeScanner(mode);" +
            "}else{console.warn('STM native scanner bridge is unavailable');}" +
            "},true);" +
            "window.__stmNativeScannerResult=function(value){" +
            "var input=window.__stmNativeScannerTarget;" +
            "if(input){input.value=String(value==null?'':value).trim();" +
            "input.dispatchEvent(new Event('input',{bubbles:true}));" +
            "input.dispatchEvent(new Event('change',{bubbles:true}));}" +
            "window.__stmNativeScannerTarget=null;" +
            "};" +
            "window.__stmNativeScannerCancelled=function(){window.__stmNativeScannerTarget=null;};" +
            "})();";
        webView.evaluateJavascript(script, null);
    }

    // Initial permissions are intentionally requested only after the first page commit.
    private void loadMainPage(boolean bypassCache) {
        if (webView == null || isFinishing() || isDestroyed()) return;
        if (bypassCache) {
            webView.getSettings().setCacheMode(WebSettings.LOAD_NO_CACHE);
        } else {
            webView.getSettings().setCacheMode(WebSettings.LOAD_DEFAULT);
        }
        webView.loadUrl(BuildConfig.STM_WEB_URL);
    }

    private void scheduleMainPageRetry() {
        if (mainFrameRetryCount >= MAX_MAIN_FRAME_RETRIES || webView == null) {
            runOnUiThread(() -> Toast.makeText(
                MainActivity.this,
                "Не удалось подключиться к STM. Проверьте интернет и нажмите «Повторить».",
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
        if ("https".equals(scheme) && ("etalonstandart.github.io".equals(host))) return false;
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
        } else if (requestCode == REQUEST_CAMERA && pendingWebPermission != null) {
            if (granted) pendingWebPermission.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
            else pendingWebPermission.deny();
            pendingWebPermission = null;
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
        public void openNativeScanner(String mode) {
            runOnUiThread(() -> openNativeScannerOnUi(mode));
        }
    }

    private void openNativeScannerOnUi(String mode) {
        if (nativeScanActive) return;
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Разрешите доступ к камере для сканирования", Toast.LENGTH_LONG).show();
            if (webView != null) webView.evaluateJavascript("window.__stmNativeScannerCancelled&&window.__stmNativeScannerCancelled()", null);
            return;
        }
        startNativeScanner(mode);
    }

    private void startNativeScanner(String mode) {
        nativeScanActive = true;
        nativeScanBusy = false;
        nativeBarcodeScanner = BarcodeScanning.getClient(new BarcodeScannerOptions.Builder()
            .setBarcodeFormats(
                Barcode.FORMAT_QR_CODE, Barcode.FORMAT_DATA_MATRIX,
                Barcode.FORMAT_UPC_A, Barcode.FORMAT_UPC_E,
                Barcode.FORMAT_EAN_8, Barcode.FORMAT_EAN_13,
                Barcode.FORMAT_CODE_39, Barcode.FORMAT_CODE_93,
                Barcode.FORMAT_CODE_128, Barcode.FORMAT_ITF,
                Barcode.FORMAT_PDF417
            ).build());

        FrameLayout root = new FrameLayout(this);
        PreviewView previewView = new PreviewView(this);
        previewView.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        previewView.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        root.addView(previewView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        ScannerOverlayView overlay = new ScannerOverlayView(this, "sim".equals(mode));
        root.addView(overlay, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        TextView close = new TextView(this);
        close.setText("×");
        close.setTextColor(Color.WHITE);
        close.setTextSize(34);
        close.setGravity(Gravity.CENTER);
        close.setBackground(makeCircleBackground(0x66000000));
        FrameLayout.LayoutParams closeParams = new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP | Gravity.END);
        closeParams.setMargins(0, dp(22), dp(20), 0);
        root.addView(close, closeParams);
        close.setOnClickListener(v -> closeNativeScanner(true));

        TextView instruction = new TextView(this);
        instruction.setText("sim".equals(mode)
            ? "Расположите штрихкод SIM-карты внутри прямоугольной рамки"
            : "Расположите штрихкод номера счётчика внутри квадратной рамки");
        instruction.setTextColor(Color.WHITE);
        instruction.setTextSize(15);
        instruction.setGravity(Gravity.CENTER);
        instruction.setPadding(dp(20), dp(12), dp(20), dp(12));
        instruction.setBackgroundColor(0x55000000);
        FrameLayout.LayoutParams instructionParams = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        instructionParams.setMargins(dp(20), 0, dp(20), dp(92));
        root.addView(instruction, instructionParams);

        nativeTorchButton = new Button(this);
        nativeTorchButton.setText("Фонарик");
        nativeTorchButton.setTextSize(14);
        nativeTorchButton.setAllCaps(false);
        nativeTorchButton.setTextColor(Color.WHITE);
        nativeTorchButton.setBackground(makeCircleBackground(0x88444444));
        FrameLayout.LayoutParams torchParams = new FrameLayout.LayoutParams(dp(64), dp(64), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        torchParams.bottomMargin = dp(18);
        root.addView(nativeTorchButton, torchParams);
        nativeTorchButton.setOnClickListener(v -> toggleNativeTorch());

        nativeScannerDialog = new Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        nativeScannerDialog.setContentView(root);
        nativeScannerDialog.setCancelable(false);
        nativeScannerDialog.setOnKeyListener((dialog, keyCode, event) -> {
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.getAction() == android.view.KeyEvent.ACTION_UP) {
                closeNativeScanner(true);
                return true;
            }
            return false;
        });
        nativeScannerDialog.setOnDismissListener(dialog -> releaseNativeScanner());
        nativeScannerDialog.show();
        Window window = nativeScannerDialog.getWindow();
        if (window != null) {
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            window.setStatusBarColor(Color.BLACK);
            window.setNavigationBarColor(Color.BLACK);
        }

        ListenableFuture<ProcessCameraProvider> cameraFuture = ProcessCameraProvider.getInstance(this);
        cameraFuture.addListener(() -> {
            if (!nativeScanActive || nativeScannerDialog == null || !nativeScannerDialog.isShowing()) return;
            try {
                cameraProvider = cameraFuture.get();
                Preview.Builder previewBuilder = new Preview.Builder();
                new Camera2Interop.Extender<>(previewBuilder).setCaptureRequestOption(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                );
                Preview preview = previewBuilder.build();
                preview.setSurfaceProvider(previewView.getSurfaceProvider());

                nativeImageAnalysis = new ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build();
                cameraExecutor = Executors.newSingleThreadExecutor();
                nativeImageAnalysis.setAnalyzer(cameraExecutor, imageProxy -> analyzeNativeBarcode(imageProxy));

                cameraProvider.unbindAll();
                nativeCamera = cameraProvider.bindToLifecycle(
                    (LifecycleOwner) this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    nativeImageAnalysis
                );

                float maxZoom = nativeCamera.getCameraInfo().getZoomState().getValue() == null
                    ? 1f : nativeCamera.getCameraInfo().getZoomState().getValue().getMaxZoomRatio();
                if (maxZoom >= 2f) {
                    nativeCamera.getCameraControl().setZoomRatio(2f);
                } else {
                    nativeCamera.getCameraControl().setZoomRatio(maxZoom);
                    Toast.makeText(this, "Камера поддерживает увеличение только до " + maxZoom + "×", Toast.LENGTH_LONG).show();
                }

                previewView.setOnTouchListener((view, event) -> {
                    if (event.getAction() == MotionEvent.ACTION_UP && nativeCamera != null) {
                        MeteringPointFactory factory = previewView.getMeteringPointFactory();
                        FocusMeteringAction action = new FocusMeteringAction.Builder(factory.createPoint(event.getX(), event.getY()))
                            .setAutoCancelDuration(3, java.util.concurrent.TimeUnit.SECONDS)
                            .build();
                        nativeCamera.getCameraControl().startFocusAndMetering(action);
                    }
                    return true;
                });
            } catch (Exception error) {
                Toast.makeText(this, "Не удалось запустить камеру сканера", Toast.LENGTH_LONG).show();
                closeNativeScanner(true);
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void analyzeNativeBarcode(ImageProxy imageProxy) {
        if (!nativeScanActive || nativeScanBusy || nativeBarcodeScanner == null) {
            imageProxy.close();
            return;
        }
        android.media.Image mediaImage = imageProxy.getImage();
        if (mediaImage == null) {
            imageProxy.close();
            return;
        }
        nativeScanBusy = true;
        InputImage inputImage = InputImage.fromMediaImage(mediaImage, imageProxy.getImageInfo().getRotationDegrees());
        nativeBarcodeScanner.process(inputImage)
            .addOnSuccessListener(barcodes -> {
                if (!nativeScanActive || barcodes == null || barcodes.isEmpty()) return;
                String value = barcodes.get(0).getRawValue();
                if (value != null && !value.trim().isEmpty()) {
                    runOnUiThread(() -> {
                        if (webView != null) webView.evaluateJavascript(
                            "window.__stmNativeScannerResult(" + JSONObject.quote(value.trim()) + ")", null);
                        closeNativeScanner(false);
                    });
                }
            })
            .addOnFailureListener(error -> { })
            .addOnCompleteListener(task -> {
                nativeScanBusy = false;
                imageProxy.close();
            });
    }

    private void toggleNativeTorch() {
        if (nativeCamera == null || nativeTorchButton == null) return;
        boolean enable = nativeTorchButton.getTag() == null || !Boolean.TRUE.equals(nativeTorchButton.getTag());
        nativeCamera.getCameraControl().enableTorch(enable);
        nativeTorchButton.setTag(enable);
        nativeTorchButton.setText(enable ? "Фонарик включён" : "Фонарик");
        nativeTorchButton.setBackground(makeCircleBackground(enable ? 0xCCB7791F : 0x88444444));
    }

    private void closeNativeScanner(boolean cancelled) {
        if (cancelled && webView != null) {
            webView.evaluateJavascript("window.__stmNativeScannerCancelled&&window.__stmNativeScannerCancelled()", null);
        }
        if (nativeScannerDialog != null && nativeScannerDialog.isShowing()) nativeScannerDialog.dismiss();
        else releaseNativeScanner();
    }

    private void releaseNativeScanner() {
        nativeScanActive = false;
        nativeScanBusy = false;
        if (cameraExecutor != null) { cameraExecutor.shutdown(); cameraExecutor = null; }
        if (cameraProvider != null) {
            try { cameraProvider.unbindAll(); } catch (Exception ignored) { }
        }
        cameraProvider = null;
        nativeCamera = null;
        nativeImageAnalysis = null;
        if (nativeBarcodeScanner != null) {
            try { nativeBarcodeScanner.close(); } catch (Exception ignored) { }
        }
        nativeBarcodeScanner = null;
        nativeTorchButton = null;
        nativeScannerDialog = null;
    }

    private android.graphics.drawable.GradientDrawable makeCircleBackground(int color) {
        android.graphics.drawable.GradientDrawable drawable = new android.graphics.drawable.GradientDrawable();
        drawable.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        drawable.setColor(color);
        drawable.setStroke(dp(1), 0x66FFFFFF);
        return drawable;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static class ScannerOverlayView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean simMode;
        private final float cornerSize;
        ScannerOverlayView(MainActivity activity, boolean simMode) {
            super(activity);
            this.simMode = simMode;
            this.cornerSize = activity.dp(34);
            paint.setColor(Color.WHITE);
            paint.setStrokeWidth(activity.dp(4));
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.SQUARE);
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float width = getWidth(), height = getHeight();
            float boxWidth = simMode ? width * 0.78f : Math.min(width * 0.72f, height * 0.42f);
            float boxHeight = simMode ? boxWidth * 0.48f : boxWidth;
            float left = (width - boxWidth) / 2f;
            float top = (height - boxHeight) / 2f;
            float corner = cornerSize;
            canvas.drawLine(left, top, left + corner, top, paint);
            canvas.drawLine(left, top, left, top + corner, paint);
            canvas.drawLine(left + boxWidth - corner, top, left + boxWidth, top, paint);
            canvas.drawLine(left + boxWidth, top, left + boxWidth, top + corner, paint);
            canvas.drawLine(left, top + boxHeight - corner, left, top + boxHeight, paint);
            canvas.drawLine(left, top + boxHeight, left + corner, top + boxHeight, paint);
            canvas.drawLine(left + boxWidth - corner, top + boxHeight, left + boxWidth, top + boxHeight, paint);
            canvas.drawLine(left + boxWidth, top + boxHeight - corner, left + boxWidth, top + boxHeight, paint);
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

    private void handleBackAction() {
        if (nativeScanActive) {
            closeNativeScanner(true);
            return;
        }
        if (webView == null) {
            finish();
            return;
        }
        webView.evaluateJavascript(
            "(function(){return typeof window.stmHandleAndroidBack === 'function' ? window.stmHandleAndroidBack() === true : false;})()",
            value -> {
                if ("true".equals(value)) return;
                if (webView != null && webView.canGoBack()) {
                    webView.goBack();
                } else {
                    finish();
                }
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
        if (nativeScanActive) closeNativeScanner(false);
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
