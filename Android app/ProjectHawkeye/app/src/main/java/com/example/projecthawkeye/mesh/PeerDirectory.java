package com.example.projecthawkeye.mesh;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class PeerDirectory {
    public static final int MAX_PEERS = 32;
    private final Map<UUID, Peer> peers = new LinkedHashMap<>();

    public Peer get(UUID id) {
        return peers.get(id);
    }

    public List<Peer> snapshot() {
        return new ArrayList<>(peers.values());
    }

    public void observe(Peer peer) {
        peers.remove(peer.id);
        if (peers.size() == MAX_PEERS) {
            UUID oldest = peers.values().stream().filter(entry -> !entry.connected)
                    .map(entry -> entry.id).findFirst().orElse(peers.keySet().iterator().next());
            peers.remove(oldest);
        }
        peers.put(peer.id, peer);
    }

    public static final class Peer {
        public final UUID id;
        public final String name;
        public final boolean connected;
        public final boolean canRelay;
        public final long lastSeen;

        public Peer(UUID id, String name, boolean connected, boolean canRelay, long lastSeen) {
            this.id = id;
            this.name = name;
            this.connected = connected;
            this.canRelay = canRelay;
            this.lastSeen = lastSeen;
        }
    }
}
