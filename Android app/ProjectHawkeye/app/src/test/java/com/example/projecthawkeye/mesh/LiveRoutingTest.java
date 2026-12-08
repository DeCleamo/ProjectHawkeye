package com.example.projecthawkeye.mesh;

import org.junit.Test;

import java.util.Collections;
import java.util.Set;
import java.util.UUID;

import static org.junit.Assert.*;

public class LiveRoutingTest {
    private static final long NOW = 1_000_000;
    private final UUID a = UUID.randomUUID();
    private final UUID b = UUID.randomUUID();
    private final UUID c = UUID.randomUUID();
    private final UUID d = UUID.randomUUID();

    @Test
    public void threeNodeChatAndRecipientAcknowledgementUseSeparateHopBudgets() {
        Packet chat = Protocol.chat(UUID.randomUUID(), a, c, NOW + 10_000, "Offline");
        Packet received = traverse(chat, a, b, c);
        assertEquals(1, received.hopCount);
        assertEquals(3, received.hopsRemaining);
        assertEquals("Offline", Protocol.text(received));
        Packet returned = traverse(Protocol.ack(received), c, b, a);
        assertEquals(1, returned.hopCount);
        assertEquals(chat.id, returned.id);
        assertEquals(chat.expiresAt, returned.expiresAt);
        assertEquals(c, returned.sender);
        assertEquals(a, returned.recipient);
    }

    @Test
    public void fourNodeSosSurvivesSequentialContactsWithAnUnchangedIdentity() {
        Packet sos = Protocol.sos(UUID.randomUUID(), a, d, NOW + 10_000, null);
        Packet forwarded = traverse(sos, a, b, c, d);
        assertEquals(2, forwarded.hopCount);
        assertEquals(sos.id, forwarded.id);
        assertEquals(a, forwarded.sender);
        assertEquals(d, forwarded.recipient);
        assertNull(SosLocation.from(forwarded));
        assertEquals(sos.id, traverse(Protocol.ack(forwarded), d, c, b, a).id);
    }

    @Test
    public void directLegacyChatAndAckWorkWhileForwardedAndSosRequireCapableContacts() {
        Packet chat = Protocol.chat(UUID.randomUUID(), a, b, NOW + 50, "Direct");
        assertEquals(3, Routing.rank(chat, a, null, b, false, null, Collections.emptySet()));
        assertEquals(Routing.Ingress.LOCAL, Routing.admit(chat, b, a, false, NOW));
        Packet ack = Protocol.ack(chat);
        assertEquals(3, Routing.rank(ack, b, null, a, false, null, Collections.emptySet()));
        assertEquals(Routing.Ingress.LOCAL, Routing.admit(ack, a, b, false, NOW));
        Packet sos = Protocol.sos(UUID.randomUUID(), a, b, NOW + 50, null);
        assertEquals(0, Routing.rank(sos, a, null, b, false, null, Collections.emptySet()));
        assertEquals(Routing.Ingress.REJECT, Routing.admit(Protocol.nextHop(chat), b, c, false, NOW));
    }

    @Test
    public void ingressOriginAndExhaustedBudgetCannotBecomeRelayEdges() {
        Packet chat = Protocol.chat(UUID.randomUUID(), a, d, NOW + 50, "Loop check");
        assertEquals(0, Routing.rank(chat, c, b, b, true, null, Collections.emptySet()));
        assertEquals(0, Routing.rank(chat, c, b, a, true, null, Collections.emptySet()));
        assertEquals(Routing.Ingress.REJECT, Routing.admit(chat, d, b, true, NOW));
        assertEquals(Routing.Ingress.REJECT, Routing.admit(Protocol.nextHop(chat), a, c, true, NOW));
        Packet almost = Protocol.nextHop(Protocol.nextHop(Protocol.nextHop(chat)));
        assertEquals(0, Routing.rank(almost, b, a, c, true, null, Collections.emptySet()));
        assertEquals(3, Routing.rank(almost, b, a, d, true, null, Collections.emptySet()));
        Packet finalHop = Routing.outbound(almost, b);
        assertEquals(0, finalHop.hopsRemaining);
        assertEquals(Routing.Ingress.LOCAL, Routing.admit(finalHop, d, b, true, NOW));
        assertEquals(Routing.Ingress.REJECT, Routing.admit(finalHop, c, b, true, NOW));
        assertEquals(Routing.Ingress.REJECT, Routing.admit(finalHop, d, b, true, chat.expiresAt));
    }

    @Test
    public void directAndReverseOrAdvertisedRoutesBeatUnknownContacts() {
        Packet chat = Protocol.chat(UUID.randomUUID(), a, d, NOW + 50, "Route preference");
        assertEquals(3, Routing.rank(chat, a, null, d, true, null, Collections.emptySet()));
        assertEquals(2, Routing.rank(chat, a, null, b, true, null, Collections.singleton(d)));
        assertEquals(1, Routing.rank(chat, a, null, c, true, null, Collections.emptySet()));
        Packet ack = Protocol.ack(chat);
        assertEquals(2, Routing.rank(ack, c, d, b, true, b, Collections.emptySet()));
        assertTrue(Routing.priority(Packet.Type.SOS) > Routing.priority(Packet.Type.ACK));
        assertTrue(Routing.priority(Packet.Type.ACK) > Routing.priority(Packet.Type.CHAT));
    }

    private Packet traverse(Packet packet, UUID... path) {
        Set<UUID> noHints = Collections.emptySet();
        for (int i = 0; i < path.length - 1; i++) {
            UUID current = path[i];
            UUID next = path[i + 1];
            UUID ingress = i == 0 ? null : path[i - 1];
            assertTrue(Routing.rank(packet, current, ingress, next, true, null, noHints) > 0);
            packet = Protocol.decode(Protocol.encode(Routing.outbound(packet, current)));
            assertEquals(i == path.length - 2 ? Routing.Ingress.LOCAL : Routing.Ingress.RELAY,
                    Routing.admit(packet, next, current, true, NOW));
        }
        return packet;
    }
}
