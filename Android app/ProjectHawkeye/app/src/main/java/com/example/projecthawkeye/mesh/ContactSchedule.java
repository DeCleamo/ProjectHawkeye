package com.example.projecthawkeye.mesh;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/** Bounded scheduling state keyed by the transport token, independent of BLE addresses. */
final class ContactSchedule<T> {
    static final int CAPACITY = 24;
    static final long FRESH_MS = 25_000;
    static final long MIN_TENURE_MS = 8_000;
    static final long MAX_TENURE_MS = 25_000;
    static final long HANDOFF_MS = 18_000;
    static final long INBOUND_TURN_MS = 8_000;

    static final class Peer<T> {
        final long token;
        T target;
        long seenAt;
        long lastTurn = -1;
        long heldUntil;
        Integer rssi;

        Peer(long token) {
            this.token = token;
        }
    }

    private final Map<Long, Peer<T>> peers = new LinkedHashMap<>(CAPACITY, 0.75f, true);

    void observe(long token, T target, long now) {
        Peer<T> peer = entry(token);
        peer.target = target;
        peer.seenAt = now;
    }

    void observe(long token, T target, long now, int rssi) {
        observe(token, target, now);
        peers.get(token).rssi = rssi >= -127 && rssi <= 126 ? rssi : null;
    }

    void addDiagnostics(MeshDiagnostics.Overview readings, Long activeToken, long now) {
        int count = 0;
        Peer<T> latest = null;
        for (Peer<T> peer : peers.values()) {
            if (peer.target == null || now - peer.seenAt >= FRESH_MS) continue;
            count++;
            if (peer.rssi != null && (latest == null || peer.seenAt >= latest.seenAt)) latest = peer;
            if (activeToken != null && peer.token == activeToken) {
                readings.set(MeshDiagnostics.Reading.ACTIVE_RSSI, peer.rssi);
            }
        }
        readings.set(MeshDiagnostics.Reading.NEARBY, count);
        readings.set(MeshDiagnostics.Reading.RSSI, latest == null ? null : latest.rssi);
    }

    void turn(long token, long now) {
        entry(token).lastTurn = now;
    }

    void hold(long token, long now) {
        Peer<T> peer = entry(token);
        peer.lastTurn = now;
        peer.heldUntil = now + HANDOFF_MS;
    }

    boolean isHeld(long token, long now) {
        Peer<T> peer = peers.get(token);
        return peer != null && now < peer.heldUntil;
    }

    Peer<T> preferablyContact(long now, Predicate<Peer<T>> eligible) {
        Peer<T> preferred = null;
        for (Peer<T> peer : peers.values()) {
            if (peer.target == null || now - peer.seenAt >= FRESH_MS
                    || now < peer.heldUntil || !eligible.test(peer)) {
                continue;
            }
            if (preferred == null || peer.lastTurn < preferred.lastTurn
                    || (peer.lastTurn == preferred.lastTurn && peer.token < preferred.token)) {
                preferred = peer;
            }
        }
        return preferred;
    }

    long nextOpening(long now, ToLongFunction<Peer<T>> deferredUntil) {
        long next = Long.MAX_VALUE;
        for (Peer<T> peer : peers.values()) {
            long opensAt = Math.max(peer.heldUntil, deferredUntil.applyAsLong(peer));
            if (peer.target != null && opensAt > now && opensAt - peer.seenAt < FRESH_MS) {
                next = Math.min(next, opensAt);
            }
        }
        return next;
    }

    void clear() {
        peers.clear();
    }

    private Peer<T> entry(long token) {
        Peer<T> peer = peers.get(token);
        if (peer == null) {
            if (peers.size() == CAPACITY) {
                peers.remove(peers.keySet().iterator().next());
            }
            peer = new Peer<>(token);
            peers.put(token, peer);
        }
        return peer;
    }
}
