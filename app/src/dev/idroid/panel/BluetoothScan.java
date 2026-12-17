// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import java.util.List;

/** A single LE discovery session. Call start and close on the main thread. */
final class BluetoothScan implements AutoCloseable {
    interface Listener {
        void report(ScanResult result);
        void failed(int status);
    }

    static final int OFF = -1, DENIED = -2;
    private BluetoothLeScanner scanner;
    private ScanCallback active;

    void start(Context context, Listener listener) {
        if (active != null) throw new IllegalStateException("scan already active");
        try {
            BluetoothManager manager = context.getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            scanner = adapter == null ? null : adapter.getBluetoothLeScanner();
            if (scanner == null) {
                listener.failed(OFF);
                return;
            }
            ScanSettings.Builder settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY);
            if (adapter.isLeExtendedAdvertisingSupported()) settings.setLegacy(false);
            active = new ScanCallback() {
                @Override public void onScanResult(int type, ScanResult result) {
                    if (active == this && result.getScanRecord() != null) listener.report(result);
                }

                @Override public void onBatchScanResults(List<ScanResult> results) {
                    for (ScanResult result : results) onScanResult(0, result);
                }

                @Override public void onScanFailed(int status) {
                    if (active != this) return;
                    active = null;
                    scanner = null;
                    listener.failed(status);
                }
            };
            scanner.startScan(null, settings.build(), active);
        } catch (SecurityException | IllegalStateException e) {
            close();
            listener.failed(e instanceof SecurityException ? DENIED : OFF);
        }
    }

    @Override public void close() {
        ScanCallback callback = active;
        active = null;
        try {
            if (callback != null) scanner.stopScan(callback);
        } catch (SecurityException | IllegalStateException ignored) {
            // Permission revoked or radio switched off during discovery.
        } finally {
            scanner = null;
        }
    }
}
