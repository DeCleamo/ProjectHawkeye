package com.example.projecthawkeye.mesh;

import android.annotation.SuppressLint;
import android.content.Context;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.function.Consumer;

/** One bounded foreground request for the phone's GPS provider. */
public final class GpsFixRequest {
    private static final long TIMEOUT_MS = 7_000;
    private final LocationManager manager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Consumer<SosLocation> pending;
    private final Runnable timeout = () -> finish(null);
    private final LocationListener listener = new LocationListener() {
        @Override
        public void onLocationChanged(Location location) {
            SosLocation fix = recent(location);
            if (fix != null) finish(fix);
        }

        @Override
        public void onProviderDisabled(String provider) {
            finish(null);
        }

        @Override public void onProviderEnabled(String provider) {}
        @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
    };

    public GpsFixRequest(Context context) {
        manager = context.getSystemService(LocationManager.class);
    }

    @SuppressLint("MissingPermission") // The UI checks fine location permission before calling.
    public void start(Consumer<SosLocation> completed) {
        cancel();
        pending = completed;
        try {
            if (manager == null || !manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                finish(null);
                return;
            }
            SosLocation cached = recent(manager.getLastKnownLocation(LocationManager.GPS_PROVIDER));
            if (cached != null) {
                finish(cached);
                return;
            }
            manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0, 0, listener, main.getLooper());
            main.postDelayed(timeout, TIMEOUT_MS);
        } catch (SecurityException | IllegalArgumentException | IllegalStateException unavailable) {
            finish(null);
        }
    }

    public void cancel() {
        if (pending == null) return;
        pending = null;
        main.removeCallbacks(timeout);
        if (manager != null) {
            try {
                manager.removeUpdates(listener);
            } catch (SecurityException ignored) {
                // Permission may have been revoked while the request was running.
            }
        }
    }

    private void finish(SosLocation fix) {
        Consumer<SosLocation> callback = pending;
        cancel();
        if (callback != null) callback.accept(fix);
    }

    static SosLocation recent(Location location) {
        if (location == null || !LocationManager.GPS_PROVIDER.equals(location.getProvider())) return null;
        long age = SystemClock.elapsedRealtimeNanos() - location.getElapsedRealtimeNanos();
        if (location.getElapsedRealtimeNanos() <= 0 || age < 0 || age > SosLocation.MAX_FIX_AGE_MS * 1_000_000) {
            return null;
        }
        float accuracy = location.getAccuracy();
        Integer meters = location.hasAccuracy() && accuracy >= 0 && accuracy <= 65534
                ? (int) Math.ceil(accuracy) : null;
        try {
            SosLocation fix = new SosLocation(location.getLatitude(), location.getLongitude(),
                    location.getTime(), meters);
            return fix.isFresh(System.currentTimeMillis()) ? fix : null;
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }
}
