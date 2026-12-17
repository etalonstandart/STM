package ru.etalonstandart.stm;

import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.google.zxing.client.android.Intents;
import com.journeyapps.barcodescanner.CaptureManager;
import com.journeyapps.barcodescanner.DecoratedBarcodeView;
import com.journeyapps.barcodescanner.ViewfinderView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** STM native ZXing screen: custom SIM/serial framing, torch toggle and camera zoom. */
public class StmCaptureActivity extends Activity implements DecoratedBarcodeView.TorchListener {
    private CaptureManager captureManager;
    private DecoratedBarcodeView scannerView;
    private Button torchButton;
    private boolean torchOn = false;
    private boolean simMode = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        super.onCreate(savedInstanceState);
        simMode = getIntent() != null && "sim".equals(getIntent().getStringExtra("stm_sim_mode"));
        setContentView(R.layout.stm_capture);
        scannerView = findViewById(R.id.stm_barcode_scanner);
        scannerView.setTorchListener(this);
        scannerView.setStatusText(simMode ? "Наведите на широкий штрихкод SIM" : "Наведите на номер счётчика");
        scannerView.getBarcodeView().setFramingRectSize(new com.journeyapps.barcodescanner.Size(
            dp(simMode ? 300 : 250), dp(simMode ? 145 : 250)));
        ViewfinderView viewfinder = findViewById(R.id.zxing_viewfinder_view);
        if (viewfinder != null) {
            viewfinder.setMaskColor(Color.argb(175, 0, 0, 0));
            viewfinder.setLaserVisibility(true);
        }
        torchButton = findViewById(R.id.stm_torch_button);
        torchButton.setOnClickListener(v -> {
            if (torchOn) scannerView.setTorchOff();
            else scannerView.setTorchOn();
        });
        captureManager = new CaptureManager(this, scannerView);
        captureManager.initializeFromIntent(getIntent(), savedInstanceState);
        captureManager.decode();
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private boolean applyAdditionalZoom() {
        try {
            // Access the exact CameraInstance used by ZXing. Camera changes are queued
            // on its own camera thread through the library's public callback API.
            java.lang.reflect.Field field = scannerView.getBarcodeView().getClass()
                .getSuperclass().getDeclaredField("cameraInstance");
            field.setAccessible(true);
            Object instance = field.get(scannerView.getBarcodeView());
            if (!(instance instanceof com.journeyapps.barcodescanner.camera.CameraInstance)) return false;
            com.journeyapps.barcodescanner.camera.CameraInstance cameraInstance =
                (com.journeyapps.barcodescanner.camera.CameraInstance) instance;
            cameraInstance.changeCameraParameters(parameters -> {
                if (!parameters.isZoomSupported()) return parameters;
                java.util.List<Integer> ratios = parameters.getZoomRatios();
                int currentIndex = parameters.getZoom();
                if (ratios == null || ratios.isEmpty() || currentIndex < 0 || currentIndex >= ratios.size()) return parameters;
                int targetRatio = ratios.get(currentIndex) + 50; // +0.5x ratio
                int targetIndex = currentIndex;
                for (int i = currentIndex + 1; i < ratios.size(); i++) {
                    if (ratios.get(i) >= targetRatio) { targetIndex = i; break; }
                    targetIndex = i;
                }
                if (targetIndex > currentIndex) parameters.setZoom(targetIndex);
                return parameters;
            });
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    @Override public void onTorchOn() {
        torchOn = true;
        if (torchButton != null) { torchButton.setText("⚡"); torchButton.setContentDescription("Выключить фонарик"); torchButton.setBackgroundResource(R.drawable.stm_torch_on); torchButton.setElevation(dp(12)); }
    }
    @Override public void onTorchOff() {
        torchOn = false;
        if (torchButton != null) { torchButton.setText("⚡"); torchButton.setContentDescription("Включить фонарик"); torchButton.setBackgroundResource(R.drawable.stm_torch_off); torchButton.setElevation(dp(4)); }
    }

    @Override protected void onResume() {
        super.onResume();
        if (captureManager != null) captureManager.onResume();
        // Automatically add +0.5x to the camera's current zoom; no separate zoom control.
        if (!simMode) {
            // Extra +0.5x zoom is only for the small Data Matrix meter serial label.
            new Handler(Looper.getMainLooper()).postDelayed(() -> applyAdditionalZoom(), 650L);
        }
    }
    @Override protected void onPause() {
        if (captureManager != null) captureManager.onPause();
        super.onPause();
    }
    @Override protected void onDestroy() {
        if (captureManager != null) captureManager.onDestroy();
        super.onDestroy();
    }
    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (captureManager != null) captureManager.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }
    @Override public void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (captureManager != null) captureManager.onSaveInstanceState(outState);
    }
}
