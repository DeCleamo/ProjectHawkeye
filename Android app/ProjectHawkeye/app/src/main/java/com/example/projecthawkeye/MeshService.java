package com.example.projecthawkeye;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import com.example.projecthawkeye.mesh.BleTransport;
import com.example.projecthawkeye.mesh.MeshDiagnostics;
import com.example.projecthawkeye.mesh.MeshIdentity;
import com.example.projecthawkeye.mesh.MeshSession;
import com.example.projecthawkeye.mesh.Packet;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/** Owns the single local mesh session. Binding alone has no Bluetooth side effects. */
public final class MeshService extends Service {
    private static MeshService current;

    static void addDiagnostics(Context context, MeshDiagnostics.Overview readings) {
        MeshService service = current;
        boolean running = service != null && service.isRunning();
        readings.set(MeshDiagnostics.Reading.SERVICE, running
                ? MeshDiagnostics.State.ACTIVE : MeshDiagnostics.State.INACTIVE);
        readings.set(MeshDiagnostics.Reading.BACKGROUND, running && service.foreground
                ? MeshDiagnostics.State.ACTIVE : MeshDiagnostics.State.INACTIVE);
        if (service != null && service.session() != null) service.session().addDiagnostics(readings);
        else {
            readings.set(MeshDiagnostics.Reading.LINK, MeshDiagnostics.State.DISCONNECTED);
            MeshSession.addStoredDiagnostics(context, readings);
        }
    }
    private static final String TAG = "HawkeyeMesh";
    private static final String START = "com.example.projecthawkeye.mesh.START";
    private static final String STOP = "com.example.projecthawkeye.mesh.STOP";
    private static final String NAME = "meshSuggestedName";
    private static final String SETTINGS = "hawkeye_mesh_service";
    private static final String SAVE_POWER = "power_saving";
    private static final String SERVICE_CHANNEL = "mesh_service";
    private static final String CHAT_CHANNEL = "mesh_chat";
    private static final String SOS_CHANNEL = "mesh_sos";
    private static final int SERVICE_NOTICE = 701;
    private static final int CHAT_NOTICE = 702;
    private static final int SOS_NOTICE = 703;

    public final class LocalBinder extends Binder {
        public MeshService getService() {
            return MeshService.this;
        }
    }

    /** Main-thread owner for a session whose binding and running lifetimes differ. */
    static final class SessionLifecycle<T> {
        interface Factory<T> {
            T create() throws IOException;
        }

        private T session;
        private boolean running;

        T open(Factory<T> factory) throws IOException {
            if (session == null) {
                session = Objects.requireNonNull(factory.create());
            }
            return session;
        }

        T session() {
            return session;
        }

        boolean isRunning() {
            return running;
        }

        void start(Consumer<T> start) {
            if (!running) {
                T current = Objects.requireNonNull(session);
                running = true;
                start.accept(current);
            }
        }

        void stop(Consumer<T> stop) {
            if (running) {
                running = false;
                stop.accept(session);
            }
        }

        void close(Consumer<T> close) {
            T closing = session;
            session = null;
            running = false;
            if (closing != null) {
                close.accept(closing);
            }
        }
    }

    private final LocalBinder binder = new LocalBinder();
    private final Set<Runnable> listeners = new LinkedHashSet<>();
    private final SessionLifecycle<MeshSession> lifecycle = new SessionLifecycle<>();
    private final BroadcastReceiver powerChanges = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (PowerManager.ACTION_POWER_SAVE_MODE_CHANGED.equals(intent.getAction())) {
                applyPowerPolicy();
            }
        }
    };
    private NotificationManager notifications;
    private PowerManager powerManager;
    private SharedPreferences settings;
    private MeshIdentity identity;
    private String error;
    private boolean foreground;
    private boolean powerReceiverRegistered;
    private boolean powerSaving;

    public static Intent bindIntent(Context context, String suggestedName) {
        return new Intent(context, MeshService.class).putExtra(NAME, suggestedName);
    }

    /** Invoke from a visible activity following an explicit user action. */
    public static void start(Context context, String suggestedName) {
        if (!hasRadioPermissions(context)) {
            throw new SecurityException("Nearby Bluetooth permissions must be granted");
        }
        Intent intent = bindIntent(context, suggestedName).setAction(START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        current = this;
        settings = getSharedPreferences(SETTINGS, MODE_PRIVATE);
        powerSaving = settings.getBoolean(SAVE_POWER, false);
        powerManager = getSystemService(PowerManager.class);
        notifications = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notifications.createNotificationChannel(new NotificationChannel(SERVICE_CHANNEL,
                    "HAWKEYE mesh activity", NotificationManager.IMPORTANCE_LOW));
            notifications.createNotificationChannel(new NotificationChannel(CHAT_CHANNEL,
                    "Nearby messages", NotificationManager.IMPORTANCE_DEFAULT));
            notifications.createNotificationChannel(new NotificationChannel(SOS_CHANNEL,
                    "Nearby SOS", NotificationManager.IMPORTANCE_HIGH));
        }
    }

    @Override public IBinder onBind(Intent intent) {
        ensureSession(intent.getStringExtra(NAME));
        return binder;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (STOP.equals(action)) {
            stopMesh();
        } else if (START.equals(action)) {
            startMesh(intent.getStringExtra(NAME));
        } else if (!isRunning()) {
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    private void startMesh(String suggestedName) {
        if (isRunning()) {
            return;
        }
        if (!hasRadioPermissions(this)) {
            fail("Allow Bluetooth discovery permissions before starting the mesh", MeshDiagnostics.Event.PERMISSION_ERROR);
            return;
        }
        try {
            Notification notification = serviceNotification();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(SERVICE_NOTICE, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(SERVICE_NOTICE, notification);
            }
            foreground = true;
        } catch (RuntimeException platformFailure) {
            Log.w(TAG, "Foreground mesh start rejected");
            fail("Android could not start the mesh service", MeshDiagnostics.Event.PLATFORM_ERROR);
            return;
        }
        if (!getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            fail("Bluetooth Low Energy is unavailable on this phone", MeshDiagnostics.Event.RADIO_ERROR);
            return;
        }
        if (!ensureSession(suggestedName)) {
            stopMesh();
            return;
        }
        error = null;
        try {
            registerPowerReceiver();
            applyPowerPolicy();
            lifecycle.start(MeshSession::start);
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "Could not activate mesh session");
            fail("Could not start Nearby Messages", MeshDiagnostics.Event.PLATFORM_ERROR);
            return;
        }
        changed();
    }

    private boolean ensureSession(String suggestedName) {
        try {
            lifecycle.open(() -> {
                MeshIdentity loaded = MeshIdentity.load(this, suggestedName);
                MeshSession initialized = new MeshSession(this, loaded, this::changed);
                initialized.setIncomingListener(this::incoming);
                initialized.setFatalListener(() -> fail("Local mesh security or storage became unavailable",
                        MeshDiagnostics.Event.STORAGE_ERROR));
                identity = loaded;
                error = null;
                return initialized;
            });
            return true;
        } catch (IOException | RuntimeException unavailable) {
            error = "Could not open the local mesh identity or message store";
            MeshDiagnostics.process().error(MeshDiagnostics.Event.STORAGE_ERROR, System.currentTimeMillis());
            Log.w(TAG, "Local mesh could not be initialized");
            return false;
        }
    }

    public MeshIdentity identity() {
        return identity;
    }

    public MeshSession session() {
        return lifecycle.session();
    }

    public String error() {
        return error;
    }

    public boolean isRunning() {
        return lifecycle.isRunning();
    }

    public boolean isPowerSaving() {
        return powerSaving;
    }

    public void setPowerSaving(boolean enabled) {
        if (powerSaving != enabled) {
            powerSaving = enabled;
            settings.edit().putBoolean(SAVE_POWER, enabled).apply();
            applyPowerPolicy();
            changed();
        }
    }

    public void addChangeListener(Runnable listener) {
        listeners.add(listener);
    }

    public void removeChangeListener(Runnable listener) {
        listeners.remove(listener);
    }

    public void stopMesh() {
        try {
            pause();
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "Mesh session stop encountered a local error");
        } finally {
            stopSelf();
            changed();
        }
    }

    public void refreshPermissions() {
        if (isRunning() && !hasRadioPermissions(this)) {
            fail("Nearby Bluetooth permissions were revoked", MeshDiagnostics.Event.PERMISSION_ERROR);
        }
    }

    private static boolean hasRadioPermissions(Context context) {
        for (String permission : BleTransport.permissions()) {
            if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    private void fail(String message, MeshDiagnostics.Event category) {
        error = message;
        MeshDiagnostics.process().error(category, System.currentTimeMillis());
        stopMesh();
    }

    private void pause() {
        try {
            try {
                lifecycle.stop(MeshSession::stop);
            } finally {
                if (powerReceiverRegistered) {
                    powerReceiverRegistered = false;
                    unregisterReceiver(powerChanges);
                }
            }
        } finally {
            if (foreground) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                foreground = false;
            }
        }
    }

    @Override public void onDestroy() {
        if (current == this) current = null;
        listeners.clear();
        try {
            pause();
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "Mesh session shutdown encountered a local error");
        } finally {
            try {
                lifecycle.close(MeshSession::close);
            } catch (RuntimeException unavailable) {
                Log.w(TAG, "Local mesh store shutdown encountered an error");
            } finally {
                super.onDestroy();
            }
        }
    }

    private void changed() {
        if (isRunning() && !hasRadioPermissions(this)) {
            fail("Nearby Bluetooth permissions were revoked", MeshDiagnostics.Event.PERMISSION_ERROR);
            return;
        }
        for (Runnable listener : new ArrayList<>(listeners)) {
            listener.run();
        }
    }

    private void registerPowerReceiver() {
        IntentFilter filter = new IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(powerChanges, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(powerChanges, filter);
        }
        powerReceiverRegistered = true;
    }

    private void applyPowerPolicy() {
        MeshSession session = lifecycle.session();
        if (session != null) {
            session.setPowerSaving(powerSaving || (powerManager != null && powerManager.isPowerSaveMode()));
        }
    }

    private Notification serviceNotification() {
        Intent stopIntent = new Intent(this, MeshService.class).setAction(STOP);
        PendingIntent stop = PendingIntent.getService(this, SERVICE_NOTICE, stopIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder builder = notice(SERVICE_CHANNEL)
                .setContentTitle("HAWKEYE mesh enabled")
                .setContentText("Tap to open Nearby Messages.")
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setPriority(Notification.PRIORITY_LOW)
                .addAction(new Notification.Action.Builder(null, "Stop mesh", stop).build());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return builder.build();
    }

    private void incoming(Packet.Type type) {
        if (!isRunning() || (type != Packet.Type.CHAT && type != Packet.Type.SOS)
                || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED)) {
            return;
        }
        boolean sos = type == Packet.Type.SOS;
        Notification redacted = notice(sos ? SOS_CHANNEL : CHAT_CHANNEL)
                .setContentTitle("HAWKEYE")
                .setContentText("Open HAWKEYE to view nearby activity.").build();
        Notification event = notice(sos ? SOS_CHANNEL : CHAT_CHANNEL)
                .setContentTitle(sos ? "Nearby SOS received" : "Nearby message received")
                .setContentText("Open HAWKEYE to view it.")
                .setCategory(sos ? Notification.CATEGORY_EVENT : Notification.CATEGORY_MESSAGE)
                .setPriority(sos ? Notification.PRIORITY_HIGH : Notification.PRIORITY_DEFAULT)
                .setPublicVersion(redacted)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .build();
        try {
            notifications.notify(sos ? SOS_NOTICE : CHAT_NOTICE, event);
        } catch (SecurityException revoked) {
            Log.d(TAG, "Nearby notification permission unavailable");
        }
    }

    @SuppressWarnings("deprecation")
    private Notification.Builder notice(String channel) {
        Intent open = new Intent(this, NearbyActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent tap = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, channel) : new Notification.Builder(this);
        return builder.setContentIntent(tap).setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setVisibility(Notification.VISIBILITY_PRIVATE);
    }
}
