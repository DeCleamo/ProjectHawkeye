package com.example.projecthawkeye.mesh;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;

import static org.junit.Assert.*;

public class RoutingTest {
    private final UUID sender = UUID.randomUUID();
    private final UUID recipient = UUID.randomUUID();
    private final UUID midpoint = UUID.randomUUID();
    private final UUID relay = UUID.randomUUID();
    private final long now = Routing.MAX_PEER_AGE_MS + 100;
    private final Packet chat = Protocol.chat(UUID.randomUUID(), sender, recipient, now + 1_000, "ping");

    @Test
    public void choosesDirectPeerBeforeRelay() {
        Routing.Route route = Routing.DIRECT_OR_RELAY.choose(chat, sender, null, now,
                Arrays.asList(peer(relay, true, now), peer(recipient, false, now - 1)));
        assertEquals(recipient, route.nextPeer);
        assertSame(chat, route.outbound);
    }

    @Test
    public void simulatedForwardingSkipsIngressAndStalePeersAndConsumesOneHop() {
        Routing.Route route = Routing.DIRECT_OR_RELAY.choose(chat, midpoint, sender, now,
                Arrays.asList(peer(sender, true, now), peer(recipient, false, 0),
                        peer(relay, true, now - 1)));
        assertEquals(relay, route.nextPeer);
        assertEquals(1, route.outbound.hopCount);
        assertEquals(Protocol.DEFAULT_HOPS - 1, route.outbound.hopsRemaining);
        assertEquals(chat.id, route.outbound.id);
    }

    @Test
    public void stopsOnHopExhaustionExpiryAndLocalDelivery() {
        Packet exhausted = chat;
        for (int i = 0; i < Protocol.DEFAULT_HOPS; i++) exhausted = Protocol.nextHop(exhausted);
        assertNull(Routing.DIRECT_OR_RELAY.choose(exhausted, midpoint, sender, now,
                Collections.singletonList(peer(recipient, false, now))));
        assertNull(Routing.DIRECT_OR_RELAY.choose(chat, midpoint, sender, chat.expiresAt,
                Collections.singletonList(peer(recipient, false, now))));
        assertNull(Routing.DIRECT_OR_RELAY.choose(chat, recipient, sender, now,
                Collections.singletonList(peer(relay, true, now))));
    }

    @Test
    public void directoryRetainsOnlyMostRecentlyObservedPeers() {
        PeerDirectory directory = new PeerDirectory();
        directory.observe(peer(sender, false, now));
        directory.observe(peer(recipient, false, now));
        for (int i = 0; i < PeerDirectory.MAX_PEERS - 2; i++) {
            directory.observe(peer(UUID.randomUUID(), false, now));
        }
        directory.observe(peer(sender, true, now + 1));
        directory.observe(peer(relay, true, now + 2));
        assertNotNull(directory.get(sender));
        assertNull(directory.get(recipient));
        assertEquals(PeerDirectory.MAX_PEERS, directory.snapshot().size());
    }

    private static PeerDirectory.Peer peer(UUID id, boolean relay, long seen) {
        return new PeerDirectory.Peer(id, "peer", true, relay, seen);
    }
}
