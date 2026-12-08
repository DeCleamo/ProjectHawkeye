package com.example.projecthawkeye.mesh;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * GATT transport owned by the foreground mesh service. Call control methods on the main thread. The listener and
 * send completions also run there. A link ID is valid only for that connection.
 */
@SuppressLint("MissingPermission")
@SuppressWarnings("deprecation")
public final class BleTransport {
    public interface Listener {
        void onStatus(String status);
        void onLink(String link, boolean connected);
        void onPacket(String link, byte[] packet);
    }

    private static final String TAG = "HawkeyeMesh";
    private static final UUID SERVICE_UUID = UUID.fromString("b302ac80-fc7c-407e-9dc4-fb712460e2c0");
    private static final UUID WRITE_UUID = UUID.fromString("b302ac81-fc7c-407e-9dc4-fb712460e2c0");
    private static final UUID INDICATE_UUID = UUID.fromString("b302ac82-fc7c-407e-9dc4-fb712460e2c0");
    private static final UUID CONTACT_UUID = UUID.fromString("b302ac83-fc7c-407e-9dc4-fb712460e2c0");
    private static final UUID CCC_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final ParcelUuid ADVERTISED_SERVICE = new ParcelUuid(SERVICE_UUID);
    private static final int DEFAULT_MTU = 23;
    private static final int PREFERRED_MTU = 247;
    private static final int ATT_HEADER_BYTES = 3;
    private static final int MAX_BACKOFF_PEERS = 24;
    private static final int MAX_BURST_ATTEMPTS = 6;
    private static final long CONNECTION_TIMEOUT_MS = 12_000;
    private static final long OPERATION_TIMEOUT_MS = 6_000;
    private static final long RECONNECT_COOLDOWN_MS = 120_000;
    private static final long STABLE_LINK_MS = 20_000;
    private static final long DRAIN_TIMEOUT_MS = 20_000;
    private static final long MAX_DRAIN_MS = 45_000;
    private static final long FIRST_DISCOVERY_WINDOW_MS = 1_250;
    private static final int CONTACT_HELD = 0x80; // GATT application error for a planned handoff
    private static final byte DRAIN = 1;
    private static final byte DRAIN_ACK = 2;

    private enum Stage { CONNECTING, MTU, DISCOVERING, IDENTIFYING, SUBSCRIBING, READY }

    private static final class Transmission {
        final List<byte[]> fragments;
        final Consumer<Boolean> completion;
        int nextFragment;

        Transmission(List<byte[]> fragments, Consumer<Boolean> completion) {
            this.fragments = fragments;
            this.completion = completion;
        }
    }

    private static final class Link {
        final String id;
        final BluetoothDevice device;
        final boolean central;
        final Fragments.Assembler assembler = new Fragments.Assembler();
        Stage stage = Stage.CONNECTING;
        int mtu = DEFAULT_MTU;
        BluetoothGatt gatt;
        BluetoothGattCharacteristic write;
        BluetoothGattCharacteristic indications;
        Transmission sending;
        Runnable timeout;
        Runnable fragmentExpiry;
        Runnable drainTimeout;
        long drainDeadline;
        byte[] earlyPacket;
        long readyAt;
        Long remoteToken;
        boolean useDefaultMtu;
        boolean rotationCapable;
        boolean rotateRequested;
        boolean localDrain;
        boolean remoteDrain;
        boolean drainSent;
        boolean drainAckSent;
        boolean drainAckReceived;

        Link(String id, BluetoothDevice device, boolean central) {
            this.id = id;
            this.device = device;
            this.central = central;
        }

        int capacity() {
            return Math.min(Fragments.MAX_VALUE_BYTES, mtu - ATT_HEADER_BYTES);
        }
    }

    private static final class Backoff {
        int failures;
        long allowedAt;
        boolean useDefaultMtu;
    }

    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Random random = new Random();
    private final Map<Long, Backoff> backoffs = new LinkedHashMap<>();
    private final ContactSchedule<BluetoothDevice> contacts = new ContactSchedule<>();
    private final ScanSchedule scanSchedule = new ScanSchedule();
    private final Runnable evaluateContacts = this::evaluateContacts;
    private final BroadcastReceiver radioReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ignored, Intent intent) {
            if (!running || !BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) {
                return;
            }
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
            if (state == BluetoothAdapter.STATE_ON) {
                startRadio();
            } else if (state == BluetoothAdapter.STATE_OFF
                    || state == BluetoothAdapter.STATE_TURNING_OFF) {
                stopRadio();
                listener.onStatus("Turn on Bluetooth to find nearby phones");
            }
        }
    };

    private BluetoothAdapter adapter;
    private BluetoothGattServer server;
    private BluetoothGattCharacteristic serverIndicate;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothLeScanner scanner;
    private AdvertiseCallback advertiseCallback;
    private ScanCallback scanCallback;
    private Runnable startupTimeout;
    private Runnable scanTimer;
    private Link active;
    private boolean running;
    private boolean receiverRegistered;
    private boolean discoveryReady;
    private boolean powerSaving;
    private boolean scanSawPeer;
    private boolean scanRetrying;
    private int generation;
    private long nextLinkId;
    private int transferId;
    private long roleToken;
    private long nextDialAt;
    private Long inboundTurn;
    private long inboundTurnEnds;

    public BleTransport(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = Objects.requireNonNull(listener);
    }

    public static String[] permissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    public void setPowerSaving(boolean enabled) {
        // Applies to the next scan transition without re-registering the advertiser or cutting a link.
        powerSaving = enabled;
    }

    public void start() {
        if (running) {
            if (server == null) {
                startRadio();
            }
            return;
        }
        if (!context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            listener.onStatus("Bluetooth Low Energy is unavailable on this phone");
            return;
        }
        for (String permission : permissions()) {
            if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                listener.onStatus(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                        ? "Allow Nearby devices to find nearby phones"
                        : "Allow Location to scan for nearby Bluetooth devices");
                return;
            }
        }
        running = true;
        IntentFilter filter = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Bluetooth broadcasts can come from a privileged process outside the system UID.
            context.registerReceiver(radioReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            context.registerReceiver(radioReceiver, filter);
        }
        receiverRegistered = true;
        startRadio();
    }

    public void stop() {
        running = false;
        if (receiverRegistered) {
            context.unregisterReceiver(radioReceiver);
            receiverRegistered = false;
        }
        stopRadio();
    }

    public boolean send(String link, byte[] packet, Consumer<Boolean> completion) {
        Link current = active;
        if (!canSend(link)) {
            return false;
        }
        List<byte[]> fragments;
        try {
            fragments = Fragments.split(packet, current.capacity(), transferId++ & 0xffff);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        current.sending = new Transmission(fragments, Objects.requireNonNull(completion));
        main.post(() -> {
            if (active == current && current.sending != null) {
                sendFragment(current);
            }
        });
        return true;
    }

    /** Lets the session avoid claiming another durable attempt while the link is draining. */
    public boolean canSend(String link) {
        return active != null && active.id.equals(link) && active.stage == Stage.READY
                && active.sending == null && !active.localDrain && !active.remoteDrain;
    }

    public void disconnect(String link) {
        if (active != null && active.id.equals(link)) {
            closeLink(active, "Link closed");
        }
    }

    /** Whether a fresh neighbor in either BLE role could take a turn after this link. */
    public boolean hasAlternative(String link) {
        return active != null && active.id.equals(link)
                && alternative(active, SystemClock.elapsedRealtime()) != null;
    }

    /** Request a scheduled handoff after minimum tenure and in-flight transfers. */
    public void rotate(String link) {
        if (hasAlternative(link) && !active.remoteDrain) {
            active.rotateRequested = true;
            evaluateContacts();
        }
    }

    private void startRadio() {
        if (!running || server != null) {
            return;
        }
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null) {
            listener.onStatus("Bluetooth is unavailable on this phone");
            return;
        }
        try {
            if (!adapter.isEnabled()) {
                listener.onStatus("Turn on Bluetooth to find nearby phones");
                return;
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                    && Settings.Secure.getInt(context.getContentResolver(),
                    Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_OFF)
                    == Settings.Secure.LOCATION_MODE_OFF) {
                listener.onStatus("Turn on Location for Bluetooth discovery on this Android version");
                return;
            }
            advertiser = adapter.getBluetoothLeAdvertiser();
            scanner = adapter.getBluetoothLeScanner();
            if (advertiser == null || scanner == null) {
                radioFailure("Bluetooth LE advertising or scanning is unavailable");
                return;
            }
            int session = ++generation;
            roleToken = random.nextLong();
            server = manager.openGattServer(context, new ServerEvents(session));
            if (server == null || !server.addService(makeService())) {
                radioFailure("Could not start the nearby Bluetooth service");
                return;
            }
            armStartupTimeout("Bluetooth service start timed out");
            listener.onStatus("Starting nearby Bluetooth");
        } catch (SecurityException denied) {
            radioFailure("Bluetooth permissions are unavailable");
        }
    }

    private BluetoothGattService makeService() {
        BluetoothGattService service =
                new BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        BluetoothGattCharacteristic write = new BluetoothGattCharacteristic(WRITE_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE);
        BluetoothGattCharacteristic contact = new BluetoothGattCharacteristic(CONTACT_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE);
        serverIndicate = new BluetoothGattCharacteristic(INDICATE_UUID,
                BluetoothGattCharacteristic.PROPERTY_INDICATE, 0);
        serverIndicate.addDescriptor(new BluetoothGattDescriptor(CCC_UUID,
                BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE));
        service.addCharacteristic(write);
        service.addCharacteristic(serverIndicate);
        service.addCharacteristic(contact);
        return service;
    }

    private void startDiscovery(int session) {
        clearStartupTimeout();
        nextDialAt = SystemClock.elapsedRealtime() + FIRST_DISCOVERY_WINDOW_MS;
        advertiseCallback = new AdvertiseCallback() {
            @Override
            public void onStartSuccess(AdvertiseSettings settings) {
                main.post(() -> {
                    if (generation == session) {
                        clearStartupTimeout();
                        discoveryReady = true;
                        if (active == null) {
                            listener.onStatus("Looking for nearby HAWKEYE phones");
                        }
                        startScanWindow(session);
                    }
                });
            }

            @Override
            public void onStartFailure(int error) {
                main.post(() -> {
                    if (generation == session) {
                        radioFailure("Bluetooth advertising failed (" + error + ")");
                    }
                });
            }
        };
        AdvertiseSettings advertiseSettings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
                .setConnectable(true)
                .build();
        AdvertiseData advertisement = new AdvertiseData.Builder()
                .addServiceUuid(ADVERTISED_SERVICE)
                .build();
        // The UUID and flags occupy the primary advertisement. Put the role token in its scan response.
        AdvertiseData scanResponse = new AdvertiseData.Builder()
                .addServiceData(ADVERTISED_SERVICE, ByteBuffer.allocate(Long.BYTES).putLong(roleToken).array())
                .build();
        try {
            armStartupTimeout("Bluetooth advertising start timed out");
            advertiser.startAdvertising(advertiseSettings, advertisement, scanResponse, advertiseCallback);
        } catch (IllegalStateException | SecurityException unavailable) {
            radioFailure("Bluetooth discovery is unavailable");
        }
    }

    private void startScanWindow(int session) {
        if (!discoveryReady || session != generation || scanCallback != null) {
            return;
        }
        scanSawPeer = false;
        scanCallback = new ScanCallback() {
            @Override
            public void onScanResult(int type, ScanResult result) {
                Runnable process = () -> {
                    if (result != null && scanCallback == this && generation == session) {
                        considerPeer(result);
                    }
                };
                if (Looper.myLooper() == main.getLooper()) {
                    process.run();
                } else {
                    main.post(process);
                }
            }

            @Override
            public void onScanFailed(int error) {
                main.post(() -> {
                    if (scanCallback == this && generation == session) {
                        recoverScan(session, error);
                    }
                });
            }
        };
        ScanFilter filter = new ScanFilter.Builder().setServiceUuid(ADVERTISED_SERVICE).build();
        ScanSettings settings = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build();
        scheduleScan(() -> finishScanWindow(session), scanSchedule.window(powerSaving));
        try {
            scanner.startScan(Collections.singletonList(filter), settings, scanCallback);
            if (scanRetrying && active == null) {
                listener.onStatus("Looking for nearby HAWKEYE phones");
            }
            scanRetrying = false;
        } catch (SecurityException denied) {
            radioFailure("Bluetooth permissions are unavailable");
        } catch (IllegalStateException unavailable) {
            recoverScan(session, ScanCallback.SCAN_FAILED_INTERNAL_ERROR);
        }
    }

    private void finishScanWindow(int session) {
        stopScanWindow();
        long pause = scanSchedule.afterWindow(powerSaving, scanSawPeer || active != null);
        scheduleScan(() -> startScanWindow(session), pause + random.nextInt(1_001));
    }

    private void recoverScan(int session, int error) {
        stopScanWindow();
        if (error == ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED) {
            radioFailure("Bluetooth scan is unsupported");
            return;
        }
        boolean throttled = error == ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY;
        long retry = scanSchedule.afterFailure(throttled);
        scanRetrying = true;
        Log.d(TAG, "Bluetooth scan retry scheduled (" + error + ")");
        if (active == null) {
            listener.onStatus("Bluetooth scan is paused and will retry");
        }
        if (discoveryReady && session == generation) {
            scheduleScan(() -> startScanWindow(session), retry + random.nextInt(2_001));
        }
    }

    private void scheduleScan(Runnable action, long delay) {
        clearScanTimer();
        scanTimer = action;
        main.postDelayed(scanTimer, delay);
    }

    private void clearScanTimer() {
        if (scanTimer != null) {
            main.removeCallbacks(scanTimer);
            scanTimer = null;
        }
    }

    private void stopScanWindow() {
        clearScanTimer();
        ScanCallback closingScan = scanCallback;
        scanCallback = null;
        if (scanner != null && closingScan != null) {
            radioAction(() -> scanner.stopScan(closingScan));
        }
    }

    private void considerPeer(ScanResult result) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !result.isConnectable()) {
            return;
        }
        ScanRecord record = result.getScanRecord();
        byte[] bytes = record == null ? null : record.getServiceData(ADVERTISED_SERVICE);
        if (bytes == null || bytes.length != Long.BYTES) {
            return;
        }
        long token = ByteBuffer.wrap(bytes).getLong();
        if (token != roleToken) {
            scanSawPeer = true;
            contacts.observe(token, result.getDevice(), SystemClock.elapsedRealtime(), result.getRssi());
            evaluateContacts();
        }
    }

    private long backoffUntil(ContactSchedule.Peer<BluetoothDevice> peer) {
        Backoff backoff = backoffs.get(peer.token);
        return peer.token < roleToken || backoff == null ? 0 : backoff.allowedAt;
    }

    void addDiagnostics(MeshDiagnostics.Overview readings) {
        Link link = active;
        readings.set(MeshDiagnostics.Reading.LINK, link == null ? MeshDiagnostics.State.DISCONNECTED
                : link.stage == Stage.READY ? MeshDiagnostics.State.READY : MeshDiagnostics.State.CONNECTING);
        if (server != null && scanner != null) {
            contacts.addDiagnostics(readings, link == null ? null : link.remoteToken, SystemClock.elapsedRealtime());
        }
    }

    private ContactSchedule.Peer<BluetoothDevice> alternative(Link link, long now) {
        if (link.stage != Stage.READY || !link.rotationCapable || link.remoteToken == null) {
            return null;
        }
        return contacts.preferablyContact(now,
                peer -> peer.token != link.remoteToken && backoffUntil(peer) <= now);
    }

    private void evaluateContacts() {
        main.removeCallbacks(evaluateContacts);
        if (!discoveryReady) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        Link link = active;
        if (link != null) {
            if (link.localDrain || link.remoteDrain) {
                progressDrain(link);
            } else if (alternative(link, now) != null) {
                long tenure = link.rotateRequested
                        ? ContactSchedule.MIN_TENURE_MS : ContactSchedule.MAX_TENURE_MS;
                long releaseAt = link.readyAt + tenure;
                if (now >= releaseAt) {
                    link.localDrain = true;
                    armDrainTimeout(link);
                    progressDrain(link);
                } else {
                    reevaluateAt(releaseAt, now);
                }
            }
            return;
        }
        if (now < nextDialAt) {
            reevaluateAt(nextDialAt, now);
            return;
        }
        ContactSchedule.Peer<BluetoothDevice> peer = contacts.preferablyContact(now,
                candidate -> backoffUntil(candidate) <= now);
        // A lower-token neighbor dials us. Give the longest-waiting such neighbor a turn
        // before opening an outbound link, even when it was discovered during a peripheral link.
        if (peer != null && peer.token < roleToken) {
            if (!Objects.equals(inboundTurn, peer.token)) {
                inboundTurn = peer.token;
                inboundTurnEnds = now + ContactSchedule.INBOUND_TURN_MS;
            }
            if (now < inboundTurnEnds) {
                reevaluateAt(inboundTurnEnds, now);
                return;
            }
            contacts.turn(peer.token, now);
            peer = contacts.preferablyContact(now,
                    candidate -> candidate.token > roleToken && backoffUntil(candidate) <= now);
        }
        inboundTurn = null;
        if (peer != null) {
            dial(peer, now);
        } else {
            long opening = contacts.nextOpening(now, this::backoffUntil);
            if (opening != Long.MAX_VALUE) {
                reevaluateAt(opening, now);
            }
        }
    }

    private void reevaluateAt(long at, long now) {
        main.postDelayed(evaluateContacts, at - now);
    }

    private void dial(ContactSchedule.Peer<BluetoothDevice> peer, long now) {
        contacts.turn(peer.token, now);
        Backoff backoff = backoffs.get(peer.token);
        Link link = createLink(peer.target, true);
        link.remoteToken = peer.token;
        link.useDefaultMtu = backoff != null && backoff.useDefaultMtu;
        try {
            link.gatt = peer.target.connectGatt(context, false, new ClientEvents(link), BluetoothDevice.TRANSPORT_LE);
            if (link.gatt == null) {
                closeLink(link, "Could not open GATT connection");
            }
        } catch (IllegalStateException | SecurityException unavailable) {
            closeLink(link, "Could not open GATT connection");
        }
    }

    private Link createLink(BluetoothDevice device, boolean central) {
        Link link = new Link(Long.toString(++nextLinkId), device, central);
        inboundTurn = null;
        active = link;
        armTimeout(link, CONNECTION_TIMEOUT_MS, "Connection setup timed out");
        listener.onStatus("Connecting to a nearby phone");
        Log.d(TAG, central ? "Opening GATT client link" : "Incoming GATT link");
        return link;
    }

    private void ready(Link link) {
        clearTimeout(link);
        link.stage = Stage.READY;
        link.readyAt = SystemClock.elapsedRealtime();
        if (link.remoteToken != null) {
            contacts.turn(link.remoteToken, link.readyAt);
        }
        listener.onStatus("Bluetooth connected");
        Log.d(TAG, "GATT subscribed, value capacity=" + link.capacity());
        listener.onLink(link.id, true);
        if (active == link && link.earlyPacket != null) {
            byte[] packet = link.earlyPacket;
            link.earlyPacket = null;
            listener.onPacket(link.id, packet);
        }
        evaluateContacts();
    }

    private void closeLink(Link link, String reason) {
        closeLink(link, reason, link.stage == Stage.READY && (link.localDrain || link.remoteDrain));
    }

    private void closeLink(Link link, String reason, boolean planned) {
        if (link != active) {
            return;
        }
        active = null;
        clearTimeout(link);
        if (link.fragmentExpiry != null) {
            main.removeCallbacks(link.fragmentExpiry);
        }
        if (link.drainTimeout != null) {
            main.removeCallbacks(link.drainTimeout);
        }
        Log.d(TAG, reason);
        boolean wasReady = link.stage == Stage.READY;
        if (running && server != null && link.remoteToken != null) {
            if (planned) {
                contacts.hold(link.remoteToken, SystemClock.elapsedRealtime());
                backoffs.remove(link.remoteToken);
                nextDialAt = SystemClock.elapsedRealtime() + 1_000 + random.nextInt(750);
            } else if (link.central) {
                scheduleReconnect(link);
            }
        }
        if (link.gatt != null) {
            radioAction(link.gatt::disconnect);
            radioAction(link.gatt::close);
        } else if (!link.central && server != null) {
            cancelServerConnection(link.device);
        }
        if (running && server != null) {
            listener.onStatus("Looking for nearby HAWKEYE phones");
        }
        if (wasReady) {
            listener.onLink(link.id, false);
        }
        completeTransmission(link, false);
        evaluateContacts();
    }

    private void scheduleReconnect(Link link) {
        long now = SystemClock.elapsedRealtime();
        long token = link.remoteToken;
        Backoff backoff = backoffs.get(token);
        if (backoff == null) {
            if (backoffs.size() == MAX_BACKOFF_PEERS) {
                backoffs.remove(backoffs.keySet().iterator().next());
            }
            backoff = new Backoff();
            backoffs.put(token, backoff);
        }
        if (backoff.failures >= MAX_BURST_ATTEMPTS
                || (link.stage == Stage.READY && now - link.readyAt >= STABLE_LINK_MS)) {
            backoff.failures = 0;
        }
        // A stack that never finishes MTU exchange can still reconnect at the default MTU.
        backoff.useDefaultMtu |= link.stage == Stage.MTU;
        int attempt = backoff.failures++;
        long delay = attempt == MAX_BURST_ATTEMPTS - 1
                ? RECONNECT_COOLDOWN_MS : 1_000L << attempt;
        backoff.allowedAt = now + delay + random.nextInt(750);
        nextDialAt = now + 1_000 + random.nextInt(750);
    }

    private void discoverServices(Link link) {
        link.stage = Stage.DISCOVERING;
        if (!radioRequest(link.gatt::discoverServices)) {
            closeLink(link, "Could not discover GATT service");
            return;
        }
        armTimeout(link, OPERATION_TIMEOUT_MS, "GATT service discovery timed out");
    }

    private void identify(Link link) {
        BluetoothGattService service = link.gatt.getService(SERVICE_UUID);
        if (service == null) {
            closeLink(link, "HAWKEYE GATT service unavailable");
            return;
        }
        link.write = service.getCharacteristic(WRITE_UUID);
        link.indications = service.getCharacteristic(INDICATE_UUID);
        if (link.write == null || link.indications == null
                || link.indications.getDescriptor(CCC_UUID) == null
                || (link.write.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) == 0
                || (link.indications.getProperties() & BluetoothGattCharacteristic.PROPERTY_INDICATE) == 0) {
            closeLink(link, "HAWKEYE GATT characteristics unavailable");
            return;
        }
        BluetoothGattCharacteristic contact = service.getCharacteristic(CONTACT_UUID);
        if (contact == null) {
            subscribe(link);
            return;
        }
        link.stage = Stage.IDENTIFYING;
        byte[] token = ByteBuffer.allocate(Long.BYTES).putLong(roleToken).array();
        if (!radioRequest(() -> writeCharacteristic(link.gatt, contact, token))) {
            closeLink(link, "Could not identify GATT contact");
            return;
        }
        armTimeout(link, OPERATION_TIMEOUT_MS, "GATT contact identification timed out");
    }

    private void subscribe(Link link) {
        BluetoothGattDescriptor ccc = link.indications.getDescriptor(CCC_UUID);
        link.stage = Stage.SUBSCRIBING;
        if (!radioRequest(() -> link.gatt.setCharacteristicNotification(link.indications, true))
                || !radioRequest(() -> writeSubscription(link.gatt, ccc))) {
            closeLink(link, "Could not subscribe to GATT indications");
            return;
        }
        armTimeout(link, OPERATION_TIMEOUT_MS, "GATT subscription timed out");
    }

    private static boolean writeSubscription(BluetoothGatt gatt, BluetoothGattDescriptor ccc) {
        byte[] value = BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return gatt.writeDescriptor(ccc, value) == BluetoothStatusCodes.SUCCESS;
        }
        return ccc.setValue(value) && gatt.writeDescriptor(ccc);
    }

    private void sendFragment(Link link) {
        Transmission sending = link.sending;
        byte[] fragment = sending.fragments.get(sending.nextFragment);
        if (!radioRequest(() -> writeFragment(link, fragment))) {
            closeLink(link, "Could not enqueue GATT fragment");
            return;
        }
        armTimeout(link, OPERATION_TIMEOUT_MS, "GATT fragment write timed out");
    }

    private boolean writeFragment(Link link, byte[] fragment) {
        if (link.central) {
            return writeCharacteristic(link.gatt, link.write, fragment);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return server.notifyCharacteristicChanged(link.device, serverIndicate, true, fragment)
                    == BluetoothStatusCodes.SUCCESS;
        }
        return serverIndicate.setValue(fragment)
                && server.notifyCharacteristicChanged(link.device, serverIndicate, true);
    }

    private static boolean writeCharacteristic(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic,
                                               byte[] value) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return gatt.writeCharacteristic(characteristic, value,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS;
        }
        characteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        return characteristic.setValue(value) && gatt.writeCharacteristic(characteristic);
    }

    private void fragmentWritten(Link link, int status) {
        if (link == null || link != active || link.sending == null) {
            return;
        }
        clearTimeout(link);
        if (status != BluetoothGatt.GATT_SUCCESS) {
            closeLink(link, "GATT fragment write failed (" + status + ")");
            return;
        }
        if (link.localDrain || link.remoteDrain) {
            armDrainTimeout(link);
        }
        if (++link.sending.nextFragment == link.sending.fragments.size()) {
            completeTransmission(link, true);
        } else {
            sendFragment(link);
        }
    }

    private void completeTransmission(Link link, boolean success) {
        Transmission sending = link.sending;
        link.sending = null;
        if (sending != null) {
            sending.completion.accept(success);
        }
        if (link == active && (link.localDrain || link.remoteDrain)) {
            progressDrain(link);
        }
    }

    private void progressDrain(Link link) {
        if (link.sending != null) {
            return;
        }
        if (link.localDrain && !link.drainSent) {
            link.drainSent = true;
            sendControl(link, DRAIN);
        } else if (link.remoteDrain && !link.drainAckSent) {
            link.drainAckSent = true;
            sendControl(link, DRAIN_ACK);
        } else if (link.localDrain && link.drainAckReceived) {
            closeLink(link, "GATT contact completed scheduled handoff", true);
        }
    }

    private void sendControl(Link link, byte value) {
        link.sending = new Transmission(Collections.singletonList(new byte[]{value}), success -> {});
        sendFragment(link);
    }

    private static boolean isContactControl(Link link, byte[] value) {
        return link.rotationCapable && link.stage == Stage.READY && value != null && value.length == 1
                && (value[0] == DRAIN || value[0] == DRAIN_ACK);
    }

    private void receiveControl(Link link, byte value) {
        if (value == DRAIN && !link.remoteDrain) {
            link.remoteDrain = true;
            armDrainTimeout(link);
        } else if (value == DRAIN_ACK && link.drainSent) {
            link.drainAckReceived = true;
        }
        progressDrain(link);
    }

    private void armDrainTimeout(Link link) {
        long now = SystemClock.elapsedRealtime();
        if (link.drainTimeout == null) {
            link.drainTimeout = () -> closeLink(link, "GATT contact handoff timed out", true);
            link.drainDeadline = now + MAX_DRAIN_MS;
        }
        main.removeCallbacks(link.drainTimeout);
        main.postDelayed(link.drainTimeout, Math.min(DRAIN_TIMEOUT_MS, link.drainDeadline - now));
    }

    private byte[] assemble(Link link, byte[] value) {
        if (value == null || value.length > link.capacity()) {
            throw new IllegalArgumentException("Invalid GATT fragment length");
        }
        byte[] packet = link.assembler.accept(value, SystemClock.elapsedRealtime());
        if (link.fragmentExpiry == null) {
            link.fragmentExpiry = () -> link.assembler.expire(SystemClock.elapsedRealtime());
        }
        main.removeCallbacks(link.fragmentExpiry);
        main.postDelayed(link.fragmentExpiry, Fragments.TIMEOUT_MS);
        if (link.localDrain || link.remoteDrain) {
            armDrainTimeout(link);
        }
        return packet;
    }

    private void acceptIndication(Link link, byte[] value) {
        if (isContactControl(link, value)) {
            receiveControl(link, value[0]);
            return;
        }
        try {
            byte[] packet = assemble(link, value);
            if (packet != null) {
                if (link.stage == Stage.READY) {
                    listener.onPacket(link.id, packet);
                } else if (link.earlyPacket == null) {
                    // A server can indicate its first packet before our descriptor callback reaches us.
                    link.earlyPacket = packet;
                }
            }
        } catch (IllegalArgumentException malformed) {
            closeLink(link, "Invalid GATT indication");
        }
    }

    private static byte[] copyAttribute(byte[] value) {
        return value == null || value.length > Fragments.MAX_VALUE_BYTES ? null : value.clone();
    }

    private void armTimeout(Link link, long delay, String reason) {
        clearTimeout(link);
        link.timeout = () -> closeLink(link, reason);
        main.postDelayed(link.timeout, delay);
    }

    private void clearTimeout(Link link) {
        if (link.timeout != null) {
            main.removeCallbacks(link.timeout);
            link.timeout = null;
        }
    }

    private void armStartupTimeout(String reason) {
        clearStartupTimeout();
        startupTimeout = () -> radioFailure(reason);
        main.postDelayed(startupTimeout, OPERATION_TIMEOUT_MS);
    }

    private void clearStartupTimeout() {
        if (startupTimeout != null) {
            main.removeCallbacks(startupTimeout);
            startupTimeout = null;
        }
    }

    private void radioFailure(String reason) {
        MeshDiagnostics.process().error(MeshDiagnostics.Event.RADIO_ERROR, System.currentTimeMillis());
        Log.w(TAG, reason);
        stopRadio();
        listener.onStatus(reason);
    }

    private void stopRadio() {
        generation++;
        discoveryReady = false;
        clearStartupTimeout();
        main.removeCallbacks(evaluateContacts);
        stopScanWindow();
        scanner = null;
        scanSawPeer = false;
        scanRetrying = false;
        scanSchedule.reset();
        if (advertiser != null && advertiseCallback != null) {
            radioAction(() -> advertiser.stopAdvertising(advertiseCallback));
        }
        advertiser = null;
        advertiseCallback = null;
        BluetoothGattServer closingServer = server;
        server = null;
        if (active != null) {
            closeLink(active, "Bluetooth transport stopped");
        }
        if (closingServer != null) {
            radioAction(closingServer::close);
        }
        serverIndicate = null;
        nextDialAt = 0;
        inboundTurn = null;
        backoffs.clear();
        contacts.clear();
    }

    private static boolean radioRequest(java.util.function.BooleanSupplier action) {
        try {
            return action.getAsBoolean();
        } catch (IllegalStateException | SecurityException unavailable) {
            return false;
        }
    }

    private static void radioAction(Runnable action) {
        try {
            action.run();
        } catch (IllegalStateException | SecurityException unavailable) {
            Log.d(TAG, "Bluetooth unavailable during cleanup");
        }
    }

    private void cancelServerConnection(BluetoothDevice device) {
        radioAction(() -> server.cancelConnection(device));
    }

    private Link inboundLink(BluetoothDevice device) {
        return active != null && !active.central && active.device.equals(device) ? active : null;
    }

    private boolean respond(BluetoothDevice device, int request, int status, int offset, byte[] value) {
        return radioRequest(() -> server.sendResponse(device, request, status, offset, value));
    }

    private final class ClientEvents extends BluetoothGattCallback {
        private final Link link;

        ClientEvents(Link link) {
            this.link = link;
        }

        private boolean current(BluetoothGatt gatt) {
            return active == link && link.gatt == gatt;
        }

        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int state) {
            main.post(() -> {
                if (!current(gatt)) {
                    return;
                }
                if (status != BluetoothGatt.GATT_SUCCESS || state == BluetoothProfile.STATE_DISCONNECTED) {
                    closeLink(link, "GATT client disconnected (" + status + ")");
                } else if (state == BluetoothProfile.STATE_CONNECTED && link.stage == Stage.CONNECTING) {
                    link.stage = Stage.MTU;
                    if (!link.useDefaultMtu && radioRequest(() -> gatt.requestMtu(PREFERRED_MTU))) {
                        armTimeout(link, OPERATION_TIMEOUT_MS, "GATT MTU negotiation timed out");
                    } else {
                        discoverServices(link);
                    }
                }
            });
        }

        @Override
        public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
            main.post(() -> {
                if (current(gatt)) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        link.mtu = Math.max(DEFAULT_MTU, mtu);
                    }
                    if (link.stage == Stage.MTU) {
                        discoverServices(link);
                    }
                }
            });
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            main.post(() -> {
                if (current(gatt) && link.stage == Stage.DISCOVERING) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        identify(link);
                    } else {
                        closeLink(link, "GATT service discovery failed (" + status + ")");
                    }
                }
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            main.post(() -> {
                if (current(gatt) && link.stage == Stage.SUBSCRIBING && CCC_UUID.equals(descriptor.getUuid())) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        ready(link);
                    } else {
                        closeLink(link, "GATT subscription failed (" + status + ")");
                    }
                }
            });
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
            main.post(() -> {
                if (!current(gatt)) {
                    return;
                }
                if (link.stage == Stage.IDENTIFYING && CONTACT_UUID.equals(characteristic.getUuid())) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        link.rotationCapable = true;
                        subscribe(link);
                    } else {
                        closeLink(link, "GATT contact unavailable (" + status + ")", status == CONTACT_HELD);
                    }
                } else if (link.stage == Stage.READY && WRITE_UUID.equals(characteristic.getUuid())) {
                    fragmentWritten(link, status);
                }
            });
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
            onCharacteristicChanged(gatt, characteristic, characteristic.getValue());
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, byte[] value) {
            if (!INDICATE_UUID.equals(characteristic.getUuid())) {
                return;
            }
            byte[] copied = copyAttribute(value);
            main.post(() -> {
                if (current(gatt) && (link.stage == Stage.READY || link.stage == Stage.SUBSCRIBING)) {
                    acceptIndication(link, copied);
                }
            });
        }
    }

    private final class ServerEvents extends BluetoothGattServerCallback {
        private final int session;

        ServerEvents(int session) {
            this.session = session;
        }

        private void post(Runnable action) {
            main.post(() -> {
                if (generation == session && server != null) {
                    action.run();
                }
            });
        }

        @Override
        public void onServiceAdded(int status, BluetoothGattService service) {
            post(() -> {
                if (status == BluetoothGatt.GATT_SUCCESS && SERVICE_UUID.equals(service.getUuid())) {
                    startDiscovery(session);
                } else {
                    radioFailure("GATT service registration failed (" + status + ")");
                }
            });
        }

        @Override
        public void onConnectionStateChange(BluetoothDevice device, int status, int state) {
            post(() -> {
                Link link = inboundLink(device);
                if (state == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    if (active == null) {
                        createLink(device, false);
                    } else if (link == null && !active.device.equals(device)) {
                        cancelServerConnection(device);
                    }
                } else if (link != null) {
                    closeLink(link, "GATT server disconnected (" + status + ")");
                }
            });
        }

        @Override
        public void onMtuChanged(BluetoothDevice device, int mtu) {
            post(() -> {
                Link link = inboundLink(device);
                if (link != null) {
                    link.mtu = Math.max(DEFAULT_MTU, mtu);
                }
            });
        }

        @Override
        public void onDescriptorReadRequest(BluetoothDevice device, int requestId, int offset,
                                            BluetoothGattDescriptor descriptor) {
            post(() -> {
                Link link = inboundLink(device);
                if (!isIndicateCcc(descriptor) || link == null) {
                    respond(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, null);
                } else if (offset != 0) {
                    respond(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null);
                } else {
                    byte[] value = link.stage == Stage.READY ? BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                            : BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE;
                    respond(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
                }
            });
        }

        @Override
        public void onDescriptorWriteRequest(BluetoothDevice device, int requestId,
                                             BluetoothGattDescriptor descriptor, boolean prepared,
                                             boolean responseNeeded, int offset, byte[] value) {
            byte[] copied = copyAttribute(value);
            post(() -> {
                Link link = inboundLink(device);
                boolean enable = Arrays.equals(copied, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE);
                boolean disable = Arrays.equals(copied, BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE);
                if (link == null || !isIndicateCcc(descriptor) || prepared || !responseNeeded) {
                    if (responseNeeded) {
                        respond(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, null);
                    }
                } else if (offset != 0 || (!enable && !disable)) {
                    int status = offset != 0 ? BluetoothGatt.GATT_INVALID_OFFSET
                            : BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH;
                    respond(device, requestId, status, offset, null);
                } else if (!respond(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, copied)) {
                    closeLink(link, "Could not confirm GATT subscription");
                } else if (enable && link.stage != Stage.READY) {
                    ready(link);
                } else if (disable && link.stage == Stage.READY) {
                    closeLink(link, "GATT subscription disabled");
                }
            });
        }

        @Override
        public void onCharacteristicWriteRequest(BluetoothDevice device, int requestId,
                                                 BluetoothGattCharacteristic characteristic, boolean prepared,
                                                 boolean responseNeeded, int offset, byte[] value) {
            byte[] copied = copyAttribute(value);
            post(() -> {
                Link link = inboundLink(device);
                if (link == null || prepared || !responseNeeded) {
                    if (responseNeeded) {
                        respond(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, null);
                    }
                    return;
                }
                if (offset != 0) {
                    respond(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null);
                    return;
                }
                if (CONTACT_UUID.equals(characteristic.getUuid())) {
                    recordContact(link, requestId, copied);
                    return;
                }
                if (link.stage != Stage.READY || !WRITE_UUID.equals(characteristic.getUuid())) {
                    respond(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, null);
                    return;
                }
                if (isContactControl(link, copied)) {
                    if (respond(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)) {
                        receiveControl(link, copied[0]);
                    } else {
                        closeLink(link, "Could not confirm GATT contact control");
                    }
                    return;
                }
                byte[] packet;
                try {
                    packet = assemble(link, copied);
                } catch (IllegalArgumentException malformed) {
                    respond(device, requestId, BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, offset, null);
                    closeLink(link, "Invalid GATT write fragment");
                    return;
                }
                if (!respond(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)) {
                    closeLink(link, "Could not confirm GATT write fragment");
                } else if (packet != null) {
                    listener.onPacket(link.id, packet);
                }
            });
        }

        private void recordContact(Link link, int requestId, byte[] value) {
            if (link.stage != Stage.CONNECTING || link.remoteToken != null || value == null
                    || value.length != Long.BYTES) {
                respond(link.device, requestId, BluetoothGatt.GATT_WRITE_NOT_PERMITTED, 0, null);
                return;
            }
            long token = ByteBuffer.wrap(value).getLong();
            if (token >= roleToken || contacts.isHeld(token, SystemClock.elapsedRealtime())) {
                respond(link.device, requestId, CONTACT_HELD, 0, null);
                closeLink(link, "Declined GATT contact during handoff");
                return;
            }
            if (respond(link.device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)) {
                link.remoteToken = token;
                link.rotationCapable = true;
                armTimeout(link, OPERATION_TIMEOUT_MS, "GATT subscription timed out");
            } else {
                closeLink(link, "Could not confirm GATT contact");
            }
        }

        @Override
        public void onExecuteWrite(BluetoothDevice device, int requestId, boolean execute) {
            post(() -> respond(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null));
        }

        @Override
        public void onNotificationSent(BluetoothDevice device, int status) {
            post(() -> fragmentWritten(inboundLink(device), status));
        }
    }

    private static boolean isIndicateCcc(BluetoothGattDescriptor descriptor) {
        return CCC_UUID.equals(descriptor.getUuid())
                && INDICATE_UUID.equals(descriptor.getCharacteristic().getUuid());
    }
}
