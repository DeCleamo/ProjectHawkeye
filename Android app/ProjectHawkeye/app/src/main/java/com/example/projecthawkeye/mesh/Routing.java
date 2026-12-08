package com.example.projecthawkeye.mesh;

import java.util.Collections;
import java.util.Set;
import java.util.UUID;

public final class Routing {
    public static final long MAX_PEER_AGE_MS = 60_000;

    private Routing() {}

    public interface Planner {
        Route choose(Packet packet, UUID local, UUID ingress, long now,
                     Iterable<PeerDirectory.Peer> candidates);
    }

    public static final Planner DIRECT_OR_RELAY = Routing::choose;

    public static final class Route {
        public final UUID nextPeer;
        public final Packet outbound;

        Route(UUID nextPeer, Packet outbound) {
            this.nextPeer = nextPeer;
            this.outbound = outbound;
        }
    }

    public enum Ingress { REJECT, LOCAL, RELAY }

    public static Ingress admit(Packet packet, UUID local, UUID peer, boolean relayCapable, long now) {
        if (!packet.type.isRoutable() || !Protocol.isCurrent(packet, now)
                || packet.sender.equals(local) || packet.recipient.equals(peer)) return Ingress.REJECT;
        if (packet.hopCount == 0 ? !packet.sender.equals(peer)
                : !relayCapable || packet.sender.equals(peer)) return Ingress.REJECT;
        if (packet.recipient.equals(local)) return Ingress.LOCAL;
        return relayCapable && packet.hopsRemaining > 0 ? Ingress.RELAY : Ingress.REJECT;
    }

    /** Rank a single contact without committing an attempt or modifying the packet. */
    public static int rank(Packet packet, UUID local, UUID ingress, UUID neighbor,
                           boolean relayCapable, UUID reverseHint, Set<UUID> hints) {
        if (!packet.type.isRoutable() || neighbor.equals(local)
                || neighbor.equals(ingress) || neighbor.equals(packet.sender)
                || packet.recipient.equals(local)) return 0;
        boolean originating = packet.sender.equals(local) && ingress == null;
        if (neighbor.equals(packet.recipient)) {
            if (originating) return relayCapable || (!packet.type.isSealed() && packet.type != Packet.Type.SOS) ? 3 : 0;
            return relayCapable && packet.hopsRemaining > 0 ? 3 : 0;
        }
        if (!relayCapable || packet.hopsRemaining < (originating ? 1 : 2)) return 0;
        return neighbor.equals(reverseHint) || hints.contains(packet.recipient) ? 2 : 1;
    }

    public static Packet outbound(Packet packet, UUID local) {
        return packet.sender.equals(local) ? packet : Protocol.nextHop(packet);
    }

    public static int priority(Packet.Type type) {
        type = type.logical();
        if (type == Packet.Type.SOS) return 3;
        if (type == Packet.Type.ACK) return 2;
        return type == Packet.Type.CHAT ? 1 : 0;
    }

    private static Route choose(Packet packet, UUID local, UUID ingress, long now,
                                Iterable<PeerDirectory.Peer> candidates) {
        if (!packet.type.isRoutable() || packet.recipient.equals(local)
                || !Protocol.isCurrent(packet, now)) return null;
        PeerDirectory.Peer relay = null;
        for (PeerDirectory.Peer peer : candidates) {
            if (!peer.connected || peer.lastSeen > now || now - peer.lastSeen > MAX_PEER_AGE_MS) continue;
            // A simulated destination can accept an upgraded route even when it does not volunteer as a relay.
            boolean capable = peer.canRelay || peer.id.equals(packet.recipient);
            int rank = rank(packet, local, ingress, peer.id, capable, null, Collections.emptySet());
            if (rank == 3) return new Route(peer.id, outbound(packet, local));
            if (rank > 0 && (relay == null || peer.lastSeen > relay.lastSeen
                    || (peer.lastSeen == relay.lastSeen && peer.id.compareTo(relay.id) < 0))) {
                relay = peer;
            }
        }
        return relay == null ? null : new Route(relay.id, outbound(packet, local));
    }
}
