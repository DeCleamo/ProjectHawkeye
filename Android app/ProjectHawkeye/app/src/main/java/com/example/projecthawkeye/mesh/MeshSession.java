package com.example.projecthawkeye.mesh;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteException;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** Foreground coordinator. The transport and store are used on the main thread. */
public final class MeshSession implements BleTransport.Listener {
    private static final int MAX_LINK_RECEIPTS = 16;
    private static final long HELLO_TIMEOUT_MS = 20_000;
    private static final long ROUTE_REFRESH_MS = 25_000;
    private static final long ROTATE_IDLE_MS = 4_000;
    private static final long MAINTENANCE_MS = 30_000;
    private static final long MESSAGE_LIFETIME_MS = Protocol.MAX_LIFETIME_MS;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Link> links = new LinkedHashMap<>();
    private final PeerDirectory directory = new PeerDirectory();
    private final MeshIdentity identity;
    private final MeshDiagnostics diagnostics = MeshDiagnostics.process();
    private final MeshSecurity security;
    private final byte[] offer;
    private final MeshStore store;
    private final RelayStore relay;
    private final BleTransport transport;
    private final SharedPreferences preferences;
    private final Runnable changed;
    private boolean running;
    private boolean faulted;
    private long nextMaintenance;
    private Consumer<Packet.Type> incoming = type -> {};
    private Runnable fatal = () -> {};
    private String status = "Nearby Bluetooth is paused";

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running || faulted) return;
            try {
                long now = System.currentTimeMillis();
                if (now >= nextMaintenance) {
                    if (store.maintain(now)) changed.run();
                    relay.maintain(now);
                    nextMaintenance = now + MAINTENANCE_MS;
                }
                for (Link link : new ArrayList<>(links.values())) {
                    if (link.peer == null && SystemClock.elapsedRealtime() - link.started >= HELLO_TIMEOUT_MS) {
                        transport.disconnect(link.key);
                    } else {
                        pump(link);
                    }
                }
            } catch (SQLiteException | SecurityException error) {
                storageFault();
            }
            main.postDelayed(this, links.isEmpty() ? 10_000 : 1_000);
        }
    };

    public MeshSession(Context context, MeshIdentity identity, Runnable changed) {
        this.identity = identity;
        this.changed = changed;
        security = new MeshSecurity(context.getApplicationContext());
        offer = security.identityOffer(identity.id);
        store = new MeshStore(context.getApplicationContext(), security);
        relay = new RelayStore(context.getApplicationContext(), security);
        store.setDiagnostics(diagnostics);
        relay.setDiagnostics(diagnostics);
        transport = new BleTransport(context, this);
        preferences = context.getSharedPreferences(MeshIdentity.PREFERENCES, Context.MODE_PRIVATE);
        try {
            store.getWritableDatabase();
            relay.getWritableDatabase();
            restorePeers();
        } catch (RuntimeException failure) {
            store.close();
            relay.close();
            throw failure;
        }
    }

    public void start() {
        if (running) return;
        if (faulted) throw new SecurityException("Local mesh storage is unavailable");
        store.recover(System.currentTimeMillis());
        relay.recover(System.currentTimeMillis());
        nextMaintenance = System.currentTimeMillis() + MAINTENANCE_MS;
        running = true;
        transport.start();
        diagnostics.event(MeshDiagnostics.Event.STARTED, System.currentTimeMillis());
        main.post(tick);
    }

    public void stop() {
        if (!running) return;
        running = false;
        main.removeCallbacksAndMessages(null);
        transport.stop();
        for (String key : new ArrayList<>(links.keySet())) onLink(key, false);
        status = "Nearby Bluetooth is paused";
        diagnostics.event(MeshDiagnostics.Event.STOPPED, System.currentTimeMillis());
    }

    public void close() {
        stop();
        store.close();
        relay.close();
    }

    public String status() {
        return status;
    }

    public List<PeerDirectory.Peer> peers() {
        return directory.snapshot();
    }

    public List<MeshStore.Message> history(UUID peer) {
        return read(() -> store.history(peer));
    }

    public List<MeshStore.Message> emergencies() {
        return read(store::emergencies);
    }

    public void setIncomingListener(Consumer<Packet.Type> incoming) {
        this.incoming = incoming;
    }

    public void setFatalListener(Runnable fatal) {
        this.fatal = fatal;
    }

    private List<MeshStore.Message> read(java.util.function.Supplier<List<MeshStore.Message>> history) {
        if (!faulted) {
            try {
                return history.get();
            } catch (SQLiteException | SecurityException error) {
                storageFault();
            }
        }
        return Collections.emptyList();
    }

    private void storageFault() {
        if (faulted) return;
        faulted = true;
        diagnostics.error(MeshDiagnostics.Event.STORAGE_ERROR, System.currentTimeMillis());
        main.post(fatal);
    }

    public void setPowerSaving(boolean enabled) {
        transport.setPowerSaving(enabled);
    }

    public void addDiagnostics(MeshDiagnostics.Overview readings) {
        transport.addDiagnostics(readings);
        if (faulted) return;
        long now = System.currentTimeMillis();
        try {
            readings.set(MeshDiagnostics.Reading.OUTBOX, store.pendingCount(now));
            readings.set(MeshDiagnostics.Reading.RELAY, relay.pendingCount(now));
            int verified = 0;
            int unverified = 0;
            int changedKeys = 0;
            for (PeerDirectory.Peer peer : directory.snapshot()) {
                MeshSecurity.Contact trust = security.contact(peer.id);
                if (trust == null || trust.status == MeshSecurity.Status.UNVERIFIED) unverified++;
                else if (trust.status == MeshSecurity.Status.KEY_CHANGED) changedKeys++;
                else verified++;
            }
            readings.set(MeshDiagnostics.Reading.VERIFIED, verified);
            readings.set(MeshDiagnostics.Reading.UNVERIFIED, unverified);
            readings.set(MeshDiagnostics.Reading.KEY_CHANGED, changedKeys);
        } catch (SQLiteException | SecurityException unavailable) {
            // A snapshot cannot trigger service recovery or disclose storage exception details.
        }
    }

    public static void addStoredDiagnostics(Context context, MeshDiagnostics.Overview readings) {
        long now = System.currentTimeMillis();
        readings.set(MeshDiagnostics.Reading.OUTBOX, MeshStore.pendingCount(context, now));
        readings.set(MeshDiagnostics.Reading.RELAY, RelayStore.pendingCount(context, now));
    }

    public MeshSecurity.Contact contact(UUID peer) {
        if (peer == null || faulted) return null;
        try {
            return security.contact(peer);
        } catch (SecurityException unavailable) {
            storageFault();
            return null;
        }
    }

    public String fingerprint() {
        return security.fingerprint(identity.id);
    }

    public boolean verify(UUID peer, String fingerprint) {
        try {
            if (!security.verify(peer, fingerprint)) return false;
        } catch (SecurityException unavailable) {
            storageFault();
            return false;
        }
        for (Link link : links.values()) schedulePump(link);
        changed.run();
        return true;
    }

    public boolean resetTrust(UUID peer) {
        try {
            if (!security.reset(peer)) return false;
        } catch (SecurityException unavailable) {
            storageFault();
            return false;
        }
        for (Link link : new ArrayList<>(links.values())) {
            if (peer.equals(link.peer)) transport.disconnect(link.key);
        }
        changed.run();
        return true;
    }

    public boolean canSendTo(UUID peer) {
        return peer != null && trustedFingerprint(peer) != null;
    }

    private String trustedFingerprint(UUID peer) {
        MeshSecurity.Contact entry = contact(peer);
        return entry != null && entry.verified() ? entry.fingerprint : null;
    }

    public boolean send(UUID peer, String text) {
        long now = System.currentTimeMillis();
        return enqueue(Protocol.chat(UUID.randomUUID(), identity.id, peer, now + MESSAGE_LIFETIME_MS, text), now);
    }

    public boolean sendSos(UUID responder, SosLocation location) {
        long now = System.currentTimeMillis();
        SosLocation fresh = location != null && location.isFresh(now) ? location : null;
        return enqueue(Protocol.sos(UUID.randomUUID(), identity.id, responder, now + MESSAGE_LIFETIME_MS, fresh), now);
    }

    private boolean enqueue(Packet packet, long now) {
        UUID peer = packet.recipient;
        if (directory.get(peer) == null || !canSendTo(peer)) return false;
        try {
            if (!store.enqueue(packet, now)) return false;
        } catch (SQLiteException | SecurityException unavailable) {
            storageFault();
            return false;
        }
        for (Link link : links.values()) schedulePump(link);
        changed.run();
        return true;
    }

    public void nameChanged() {
        for (Link link : links.values()) {
            link.helloNeeded = true;
            schedulePump(link);
        }
    }

    @Override
    public void onStatus(String value) {
        status = value;
        if (running) changed.run();
    }

    @Override
    public void onLink(String key, boolean connected) {
        if (connected) {
            if (!running) return;
            Link link = new Link(key);
            links.put(key, link);
            diagnostics.event(MeshDiagnostics.Event.CONNECTED, System.currentTimeMillis());
            main.removeCallbacks(tick);
            main.postDelayed(tick, 1_000);
            schedulePump(link);
            return;
        }
        Link link = links.remove(key);
        if (link == null) return;
        diagnostics.event(MeshDiagnostics.Event.DISCONNECTED, System.currentTimeMillis());
        safeCompleteAttempt(link, false);
        PeerDirectory.Peer peer = directory.get(link.peer);
        if (peer != null) {
            directory.observe(new PeerDirectory.Peer(peer.id, peer.name, false, false, System.currentTimeMillis()));
        }
        if (running) changed.run();
    }

    @Override
    public void onPacket(String key, byte[] bytes) {
        try {
            receivePacket(key, bytes);
        } catch (SQLiteException | SecurityException unavailable) {
            storageFault();
        }
    }

    private void receivePacket(String key, byte[] bytes) {
        Link link = links.get(key);
        if (!running || faulted || link == null) return;
        diagnostics.increment(MeshDiagnostics.Counter.PACKETS_RECEIVED);
        Packet packet;
        try {
            packet = Protocol.decode(bytes);
        } catch (IllegalArgumentException invalid) {
            diagnostics.event(MeshDiagnostics.Event.PACKET_REJECTED, System.currentTimeMillis());
            return;
        }
        long now = System.currentTimeMillis();
        if (packet.type == Packet.Type.HELLO) {
            if (identity.id.equals(packet.sender)
                    || (link.peer != null && !link.peer.equals(packet.sender))) {
                transport.disconnect(key);
                return;
            }
            link.peer = packet.sender;
            directory.observe(new PeerDirectory.Peer(link.peer, Protocol.text(packet), true, link.secure, now));
            savePeers();
        } else if (link.peer == null || !Protocol.isCurrent(packet, now)) {
            return;
        } else if (packet.type.isRoutable()) {
            if (!Protocol.protectedTraffic(packet) || !link.secure) return;
            receiveRoutable(link, packet, now);
        } else if (identity.id.equals(packet.recipient) && link.peer.equals(packet.sender)) {
            receiveControl(link, packet, now);
        } else {
            return;
        }
        link.lastTrafficAt = SystemClock.elapsedRealtime();
        schedulePump(link);
        changed.run();
    }

    private void receiveControl(Link link, Packet packet, long now) {
        if (packet.type == Packet.Type.KEY) {
            link.secure = security.observe(link.peer, packet.payload());
            PeerDirectory.Peer entry = directory.get(link.peer);
            directory.observe(new PeerDirectory.Peer(entry.id, entry.name, true, link.secure, now));
        } else if (packet.type == Packet.Type.ROUTE) {
            link.hints = Protocol.routeHints(packet);
            link.hintsAt = now;
        } else if (packet.type == Packet.Type.CUSTODY && link.secure) {
            Protocol.Custody receipt = Protocol.custody(packet);
            if (!receipt.type.isSealed()) return;
            store.markForwarded(receipt, link.peer, now);
            relay.acceptCustody(receipt, link.peer, now);
        }
    }

    private void receiveRoutable(Link link, Packet packet, long now) {
        Routing.Ingress decision = Routing.admit(packet, identity.id, link.peer, link.secure, now);
        if (decision == Routing.Ingress.REJECT) return;
        diagnostics.observedHop(packet.hopCount);
        if (decision == Routing.Ingress.RELAY) {
            RelayStore.ReceiveResult result = relay.receive(packet, link.peer, now);
            if (result == RelayStore.ReceiveResult.DUPLICATE) diagnostics.increment(MeshDiagnostics.Counter.DUPLICATES);
            if (result != RelayStore.ReceiveResult.REJECTED) {
                queueReceipt(link, Protocol.custody(identity.id, link.peer, packet));
            }
            return;
        }
        Packet plain;
        try {
            plain = Protocol.unpackProtected(packet, security.open(packet.sender,
                    Protocol.authenticationData(packet), packet.payload()));
        } catch (IllegalArgumentException | SecurityException invalid) {
            diagnostics.event(MeshDiagnostics.Event.SECURITY_REJECTED, now);
            return;
        }
        if (plain.type == Packet.Type.ACK) {
            boolean delivered = store.acknowledge(plain, now);
            if (delivered) diagnostics.delivered(plain.id, SystemClock.elapsedRealtime(), now);
            boolean duplicate = !delivered && store.hasDeliveryReceipt(plain);
            if (duplicate) diagnostics.increment(MeshDiagnostics.Counter.DUPLICATES);
            if (delivered || duplicate) {
                queueReceipt(link, Protocol.custody(identity.id, link.peer, packet));
            }
            return;
        }
        MeshStore.ReceiveResult result = store.receive(plain, now);
        if (result == MeshStore.ReceiveResult.DUPLICATE) diagnostics.increment(MeshDiagnostics.Counter.DUPLICATES);
        if (result != MeshStore.ReceiveResult.REJECTED) {
            if (directory.get(plain.sender) == null) {
                String label = "HWK-" + plain.sender.toString().substring(0, 8).toUpperCase(Locale.ROOT);
                directory.observe(new PeerDirectory.Peer(plain.sender, label, false, false, 0));
                savePeers();
            }
            if (result == MeshStore.ReceiveResult.STORED) incoming.accept(plain.type);
            Packet ack = Protocol.ack(plain);
            Packet protectedAck = relay.storedProtectedAck(ack);
            try {
                if (protectedAck == null) protectedAck = protect(ack);
            } catch (SecurityException unavailable) {
                return;
            }
            boolean durableAck = relay.enqueueAck(protectedAck, link.peer, now) != RelayStore.ReceiveResult.REJECTED;
            if (durableAck && packet.hopCount > 0) {
                queueReceipt(link, Protocol.custody(identity.id, link.peer, packet));
            }
        }
    }

    private Packet protect(Packet packet) {
        return Protocol.packProtected(packet, security.seal(packet.recipient,
                Protocol.authenticationData(packet), packet.payload()));
    }

    private void queueReceipt(Link link, Packet packet) {
        String key = packet.type.name() + "/" + packet.id;
        if (packet.type == Packet.Type.CUSTODY) {
            Protocol.Custody receipt = Protocol.custody(packet);
            key += "/" + receipt.type.name() + "/" + receipt.sender;
        }
        if (link.receipts.size() < MAX_LINK_RECEIPTS || link.receipts.containsKey(key)) {
            link.receipts.put(key, packet);
        }
    }

    private void schedulePump(Link link) {
        if (link.pumpScheduled) return;
        link.pumpScheduled = true;
        main.post(() -> {
            link.pumpScheduled = false;
            try {
                pump(link);
            } catch (SQLiteException | SecurityException unavailable) {
                storageFault();
            }
        });
    }

    private void pump(Link link) {
        if (!running || faulted || links.get(link.key) != link || link.busy || !transport.canSend(link.key)) return;
        long now = System.currentTimeMillis();
        Packet packet;
        if (link.helloNeeded) {
            packet = Protocol.hello(identity.id, identity.name());
            link.helloNeeded = false;
        } else {
            if (link.peer == null) return;
            link.receipts.values().removeIf(receipt -> !Protocol.isCurrent(receipt, now));
            if (!link.receipts.isEmpty()) {
                packet = link.receipts.remove(link.receipts.keySet().iterator().next());
            } else if (!link.offeredKey) {
                packet = Protocol.key(identity.id, link.peer, offer);
                link.offeredKey = true;
            } else if (link.secure && now >= link.nextRouteAt) {
                packet = Protocol.routes(identity.id, link.peer, routeHints(link.peer, now));
                link.nextRouteAt = now + ROUTE_REFRESH_MS;
            } else {
                packet = nextPacket(link, now);
                if (packet == null) {
                    if (SystemClock.elapsedRealtime() - link.lastTrafficAt >= ROTATE_IDLE_MS
                            && transport.hasAlternative(link.key)) transport.rotate(link.key);
                    return;
                }
            }
        }
        link.busy = true;
        link.lastTrafficAt = SystemClock.elapsedRealtime();
        if (link.sendingLocal != null) changed.run();
        if (!transport.send(link.key, Protocol.encode(packet), sent -> finish(link, packet, sent))) {
            finish(link, packet, false);
        }
    }

    private List<UUID> routeHints(UUID neighbor, long now) {
        List<PeerDirectory.Peer> peers = directory.snapshot();
        peers.sort(Comparator.comparingLong((PeerDirectory.Peer peer) -> peer.lastSeen).reversed());
        List<UUID> result = new ArrayList<>();
        for (PeerDirectory.Peer peer : peers) {
            if (!peer.id.equals(neighbor) && peer.lastSeen > 0 && now >= peer.lastSeen
                    && now - peer.lastSeen <= Routing.MAX_PEER_AGE_MS) {
                result.add(peer.id);
                if (result.size() == Protocol.MAX_ROUTE_HINTS) break;
            }
        }
        return result;
    }

    private Packet nextPacket(Link link, long now) {
        if (!link.secure) return null;
        Set<UUID> hints = now - link.hintsAt <= Routing.MAX_PEER_AGE_MS ? link.hints : Collections.emptySet();
        Packet local = store.nextAttempt(link.peer, true, hints, Packet.Type.SOS, now, this::trustedFingerprint);
        if (local == null) {
            local = store.nextAttempt(link.peer, true, hints, Packet.Type.CHAT, now, this::trustedFingerprint);
        }
        int score = local == null ? 0 : Routing.priority(local.type) * 4
                + Routing.rank(local, identity.id, null, link.peer, true, null, hints);
        RelayStore.Candidate best = null;
        for (RelayStore.Candidate candidate : relay.candidates(link.peer, now)) {
            if (!Protocol.protectedTraffic(candidate.packet)
                    || (candidate.packet.sender.equals(identity.id)
                        && !canSendTo(candidate.packet.recipient))) continue;
            int rank = Routing.rank(candidate.packet, identity.id, candidate.ingress, link.peer,
                    true, candidate.reverseHint, hints);
            if (rank == 0) continue;
            int candidateScore = Routing.priority(candidate.packet.type) * 4 + rank;
            if (candidateScore > score) {
                score = candidateScore;
                best = candidate;
            }
        }
        if (best != null && relay.beginAttempt(best, link.peer, now)) {
            link.sendingRelay = best;
            return Routing.outbound(best.packet, identity.id);
        }
        if (local != null) {
            Packet item = local;
            Packet wire;
            try {
                wire = store.durableEnvelope(item, trustedFingerprint(item.recipient), () -> protect(item));
            } catch (SecurityException unavailable) {
                return null;
            }
            if (wire != null && store.beginAttempt(item, link.peer, now)) {
                link.sendingLocal = item;
                diagnostics.beginAttempt(item.id, SystemClock.elapsedRealtime());
                return wire;
            }
        }
        return null;
    }

    private void finish(Link link, Packet packet, boolean sent) {
        if (links.get(link.key) != link) return;
        if (sent) {
            diagnostics.increment(MeshDiagnostics.Counter.PACKETS_SENT);
            if (link.sendingLocal != null) diagnostics.increment(MeshDiagnostics.Counter.MESSAGES_SENT);
            if (link.sendingRelay != null && link.sendingRelay.ingress != null
                    && packet.type.logical().isMessage()) {
                diagnostics.increment(MeshDiagnostics.Counter.FORWARDED);
            }
        }
        link.busy = false;
        safeCompleteAttempt(link, sent);
        if ((packet.type == Packet.Type.HELLO || packet.type == Packet.Type.KEY) && !sent) {
            transport.disconnect(link.key);
            return;
        }
        if (running) {
            changed.run();
            schedulePump(link);
        }
    }

    private void safeCompleteAttempt(Link link, boolean sent) {
        if (faulted) return;
        try {
            completeAttempt(link, sent);
        } catch (SQLiteException | SecurityException unavailable) {
            storageFault();
        }
    }

    private void completeAttempt(Link link, boolean sent) {
        long now = System.currentTimeMillis();
        if (link.sendingLocal != null) {
            store.finishAttempt(link.sendingLocal, sent, now);
            link.sendingLocal = null;
        }
        if (link.sendingRelay != null) {
            relay.finishAttempt(link.sendingRelay, link.peer, sent, now);
            link.sendingRelay = null;
        }
    }

    private void restorePeers() {
        try {
            JSONArray saved = new JSONArray(preferences.getString("peers", "[]"));
            for (int index = 0; index < saved.length() && index < PeerDirectory.MAX_PEERS; index++) {
                JSONObject entry = saved.getJSONObject(index);
                UUID id = UUID.fromString(entry.getString("id"));
                String name = entry.getString("name");
                Protocol.hello(id, name);
                directory.observe(new PeerDirectory.Peer(id, name, false, false, entry.getLong("seen")));
            }
        } catch (JSONException | IllegalArgumentException ignored) {
            // Rediscovery can restore peer names when the local directory is unreadable.
        }
    }

    private void savePeers() {
        JSONArray saved = new JSONArray();
        for (PeerDirectory.Peer peer : directory.snapshot()) {
            JSONObject entry = new JSONObject();
            try {
                entry.put("id", peer.id.toString()).put("name", peer.name).put("seen", peer.lastSeen);
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
            saved.put(entry);
        }
        preferences.edit().putString("peers", saved.toString()).commit();
    }

    private static final class Link {
        final String key;
        final long started = SystemClock.elapsedRealtime();
        final Map<String, Packet> receipts = new LinkedHashMap<>();
        UUID peer;
        Packet sendingLocal;
        RelayStore.Candidate sendingRelay;
        Set<UUID> hints = Collections.emptySet();
        long hintsAt;
        long nextRouteAt;
        long lastTrafficAt = started;
        boolean secure;
        boolean offeredKey;
        boolean pumpScheduled;
        boolean helloNeeded = true;
        boolean busy;

        Link(String key) {
            this.key = key;
        }
    }
}
