package com.example.projecthawkeye;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.example.projecthawkeye.mesh.BleTransport;
import com.example.projecthawkeye.mesh.MeshDiagnostics;
import com.example.projecthawkeye.mesh.MeshDiagnostics.Overview;
import com.example.projecthawkeye.mesh.MeshDiagnostics.Reading;
import com.example.projecthawkeye.mesh.MeshDiagnostics.State;
import com.example.projecthawkeye.mesh.MeshIdentity;
import com.example.projecthawkeye.mesh.Protocol;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

public final class DiagnosticsActivity extends AppCompatActivity {
    private static final int EXPORT_REPORT = 610;
    private static final String PENDING_REPORT = "pendingDiagnosticReport";
    private final MeshDiagnostics diagnostics = MeshDiagnostics.process();
    private TextView reportText;
    private String pendingReport;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.activity_diagnostics);
        View root = findViewById(R.id.diagnosticsRoot);
        int padding = root.getPaddingLeft();
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, window) -> {
            Insets inset = window.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            view.setPadding(padding + inset.left, padding + inset.top,
                    padding + inset.right, padding + inset.bottom);
            return window;
        });
        reportText = findViewById(R.id.diagnosticsReport);
        if (saved != null) pendingReport = saved.getString(PENDING_REPORT);
        findViewById(R.id.diagnosticsRefresh).setOnClickListener(view -> refresh());
        findViewById(R.id.diagnosticsCopy).setOnClickListener(view -> copy());
        findViewById(R.id.diagnosticsExport).setOnClickListener(view -> export());
        findViewById(R.id.diagnosticsReset).setOnClickListener(view -> confirmReset());
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString(PENDING_REPORT, pendingReport);
    }

    private String refresh() {
        UUID device = MeshIdentity.existingId(this);
        TextView id = findViewById(R.id.diagnosticsId);
        id.setText(device == null ? getString(R.string.diagnostics_id_missing)
                : getString(R.string.diagnostics_id, device));
        Overview readings = new Overview();
        readings.protocolVersion(Protocol.SECURE_VERSION);
        readings.encryptionPolicy();
        bluetooth(readings);
        MeshService.addDiagnostics(this, readings);
        battery(readings);
        String report = diagnostics.report(readings, System.currentTimeMillis());
        reportText.setText(report);
        return report;
    }

    private void bluetooth(Overview readings) {
        boolean granted = true;
        for (String permission : BleTransport.permissions()) {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) granted = false;
        }
        readings.set(Reading.PERMISSION, granted ? State.GRANTED : State.MISSING);
        readings.set(Reading.BLE, getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
                ? State.SUPPORTED : State.UNSUPPORTED);
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null) return;
        try {
            boolean enabled = adapter.isEnabled();
            readings.set(Reading.BLUETOOTH, enabled ? State.ON : State.OFF);
            if (enabled) {
                readings.set(Reading.ADVERTISING, adapter.isMultipleAdvertisementSupported()
                        ? State.SUPPORTED : State.UNSUPPORTED);
            }
        } catch (SecurityException unavailable) {
            // Adapter state may be unavailable when the platform denies a Bluetooth grant.
        }
    }

    private void battery(Overview readings) {
        Intent snapshot = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (snapshot == null) return;
        int level = snapshot.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = snapshot.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        if (scale > 0 && level >= 0 && level <= scale) readings.set(Reading.BATTERY, Math.round(100f * level / scale));
        switch (snapshot.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)) {
            case BatteryManager.BATTERY_STATUS_CHARGING:
                readings.set(Reading.CHARGING, State.CHARGING);
                break;
            case BatteryManager.BATTERY_STATUS_FULL:
                readings.set(Reading.CHARGING, State.FULL);
                break;
            case BatteryManager.BATTERY_STATUS_DISCHARGING:
            case BatteryManager.BATTERY_STATUS_NOT_CHARGING:
                readings.set(Reading.CHARGING, State.NOT_CHARGING);
                break;
            default:
                break;
        }
    }

    private void copy() {
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.mesh_diagnostics), refresh()));
            Toast.makeText(this, R.string.diagnostics_copied, Toast.LENGTH_SHORT).show();
        }
    }

    private void export() {
        pendingReport = refresh();
        Intent picker = new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("text/plain")
                .addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                .putExtra(Intent.EXTRA_TITLE, "hawkeye-diagnostics.txt");
        try {
            startActivityForResult(picker, EXPORT_REPORT);
        } catch (android.content.ActivityNotFoundException unavailable) {
            pendingReport = null;
            Toast.makeText(this, R.string.diagnostics_export_failed, Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != EXPORT_REPORT) return;
        String report = pendingReport;
        pendingReport = null;
        Uri uri = result == RESULT_OK && data != null ? data.getData() : null;
        if (uri == null || report == null) return;
        Context app = getApplicationContext();
        new Thread(() -> {
            boolean success = false;
            try (OutputStream output = app.getContentResolver().openOutputStream(uri, "wt")) {
                if (output != null) {
                    output.write(report.getBytes(StandardCharsets.UTF_8));
                    output.flush();
                    success = true;
                }
            } catch (IOException | SecurityException failure) {
                success = false;
            }
            boolean saved = success;
            runOnUiThread(() -> {
                if (!isDestroyed()) Toast.makeText(this, saved
                        ? R.string.diagnostics_exported : R.string.diagnostics_export_failed, Toast.LENGTH_SHORT).show();
            });
        }, "hawkeye-diagnostics-export").start();
    }

    private void confirmReset() {
        new AlertDialog.Builder(this).setTitle(R.string.diagnostics_reset)
                .setMessage(R.string.diagnostics_reset_info)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.diagnostics_reset, (dialog, which) -> {
                    diagnostics.reset(System.currentTimeMillis());
                    refresh();
                }).show();
    }
}
