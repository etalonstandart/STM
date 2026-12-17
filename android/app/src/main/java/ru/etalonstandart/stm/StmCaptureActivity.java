package ru.etalonstandart.stm;

import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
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
    private Button zoomButton;
    private boolean torchOn = false;
    private boolean zoomApplied = false;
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
        zoomButton = findViewById(R.id.stm_zoom_button);
        torchButton.setOnClickListener(v -> {
            if (torchOn) scannerView.setTorchOff();
            else scannerView.setTorchOn();
        });
        zoomButton.setOnClickListener(v -> {
            if (applyAdditionalZoom()) {
                zoomApplied = true;
                zoomButton.setText("Зум +0,5× ✓");
            } else {
                Toast.makeText(this, "Дополнительный зум недоступен на этой камере", Toast.LENGTH_SHORT).show();
            }
        });
        captureManager = new CaptureManager(this, scannerView);
        captureManager.initializeFromIntent(getIntent(), savedInstanceState);
        captureManager.decode();
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private boolean applyAdditionalZoom() {
        try {
            // Access the exact Camera1 instance used by JourneyApps ZXing; never open a second camera.
            Field cameraInstanceField = scannerView.getBarcodeView().getClass().getSuperclass().getDeclaredField("cameraInstance");
            cameraInstanceField.setAccessible(true);
            Object cameraInstance = cameraInstanceField.get(scannerView.getBarcodeView());
            if (cameraInstance == null) return false;
            Field managerField = cameraInstance.getClass().getDeclaredField("cameraManager");
            managerField.setAccessible(true);
            Object cameraManager = managerField.get(cameraInstance);
            if (cameraManager == null) return false;
            Method getCamera = cameraManager.getClass().getMethod("getCamera");
            android.hardware.Camera camera = (android.hardware.Camera) getCamera.invoke(cameraManager);
            if (camera == null) return false;
            android.hardware.Camera.Parameters params = camera.getParameters();
            if (!params.isZoomSupported()) return false;
            java.util.List<Integer> ratios = params.getZoomRatios();
            int currentIndex = params.getZoom();
            if (ratios == null || ratios.isEmpty() || currentIndex < 0 || currentIndex >= ratios.size()) return false;
            int currentRatio = ratios.get(currentIndex);
            int targetRatio = currentRatio + 50; // Add a true 0.5x zoom ratio to the camera already in use.
            int targetIndex = currentIndex;
            for (int i = currentIndex + 1; i < ratios.size(); i++) {
                if (ratios.get(i) >= targetRatio) { targetIndex = i; break; }
                targetIndex = i;
            }
            if (targetIndex == currentIndex) return false;
            params.setZoom(targetIndex);
            camera.setParameters(params);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    @Override public void onTorchOn() {
        torchOn = true;
        if (torchButton != null) torchButton.setText("Фонарик: ВКЛ");
    }
    @Override public void onTorchOff() {
        torchOn = false;
        if (torchButton != null) torchButton.setText("Фонарик: ВЫКЛ");
    }

    @Override protected void onResume() {
        super.onResume();
        if (captureManager != null) captureManager.onResume();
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
