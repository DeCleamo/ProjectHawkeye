package com.example.projecthawkeye.mesh;

import android.content.Context;
import android.content.ContextWrapper;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.example.projecthawkeye.mesh.RelayStore.ReceiveResult.DUPLICATE;
import static com.example.projecthawkeye.mesh.RelayStore.ReceiveResult.REJECTED;
import static com.example.projecthawkeye.mesh.RelayStore.ReceiveResult.STORED;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, manifest = Config.NONE)
public class RelayStoreTest {
    private static final long NOW = 1_000_000;
    private static final long EXPIRY = NOW + 100_000;
    private static final long SPACING = RelayStore.MIN_EGRESS_SPACING_MS;
    private final UUID origin = UUID.randomUUID();
    private final UUID destination = UUID.randomUUID();
    private final UUID ingress = UUID.randomUUID();
    private final UUID local = UUID.randomUUID();
    private final UUID downstream = UUID.randomUUID();
    private final DeliveryPolicy policy = new DeliveryPolicy(2, 100, 200);
    @Rule public final TemporaryFolder directory = new TemporaryFolder();
    private Context context;
    private RelayStore store;

    @Before
    public void setUp() {
        // Keep the native SQLite file path short on Windows.
        context = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override
            public Context getApplicationContext() {
                return this;
            }

            @Override
            public File getDatabasePath(String name) {
                return new File(directory.getRoot(), name);
            }
        };
        store = new RelayStore(context, "relay.db", policy);
    }

    @After
    public void tearDown() {
        store.close();
    }

    @Test
    public void priorityQueueRetainsFifoAndReservesSpaceForAckAndSos() {
        Packet first = chat();
        Packet second = chat();
        assertEquals(STORED, store.receive(first, ingress, NOW));
        assertEquals(STORED, store.receive(second, ingress, NOW));
        for (int i = 2; i < RelayStore.MAX_CHAT; i++) {
            assertEquals(STORED, store.receive(chat(), ingress, NOW));
        }
        assertEquals(REJECTED, store.receive(chat(), ingress, NOW));
        Packet ack = ackFor(chat());
        Packet sos = Protocol.nextHop(Protocol.sos(UUID.randomUUID(), origin, destination, EXPIRY, null));
        assertEquals(STORED, store.receive(ack, downstream, NOW));
        assertEquals(STORED, store.receive(sos, ingress, NOW));
        List<UUID> order = store.candidates(UUID.randomUUID(), NOW).stream()
                .map(row -> row.packet.id).collect(Collectors.toList());
        assertEquals(List.of(sos.id, ack.id, first.id, second.id), order.subList(0, 4));
    }

    @Test
    public void duplicatesSurviveReopenAndKeepOriginalIngressAndHopBudget() {
        Packet packet = chat();
        assertEquals(STORED, store.receive(packet, ingress, NOW));
        reopen(NOW);

        assertEquals(DUPLICATE, store.receive(Protocol.nextHop(packet), downstream, NOW));
        Packet changed = Protocol.chat(packet.id, origin, destination, EXPIRY, "conflict");
        assertEquals(REJECTED, store.receive(Protocol.nextHop(changed), downstream, NOW));
        RelayStore.Candidate candidate = find(packet, UUID.randomUUID(), NOW);
        assertNotNull(candidate);
        assertEquals(ingress, candidate.ingress);
        assertEquals(packet.hopsRemaining, candidate.packet.hopsRemaining);
        assertNull(find(packet, ingress, NOW));
        assertNull(find(packet, origin, NOW));
        assertNull(find(packet, downstream, NOW));

        store.maintain(EXPIRY);
        assertNull(find(packet, destination, EXPIRY));
        assertEquals(REJECTED, store.receive(packet, ingress, EXPIRY));
    }

    @Test
    public void claimsBackOffAcrossRestartAndOnlyMatchingNeighborCanConveyCustody() {
        Packet packet = chat();
        assertEquals(STORED, store.receive(packet, ingress, NOW));
        assertFalse(store.acceptCustody(receipt(packet, downstream), downstream, NOW));
        RelayStore.Candidate first = find(packet, downstream, NOW);
        assertTrue(store.beginAttempt(first, downstream, NOW));
        assertFalse(store.beginAttempt(first, UUID.randomUUID(), NOW + SPACING));
        assertFalse(store.acceptCustody(receipt(packet, destination), destination, NOW + 1));
        Packet wrong = Protocol.chat(packet.id, origin, destination, EXPIRY + 1, "field note");
        assertFalse(store.acceptCustody(receipt(wrong, downstream), downstream, NOW + 1));

        reopen(NOW + 1);
        assertNull(find(packet, downstream, NOW + 50));
        RelayStore.Candidate retry = find(packet, downstream, NOW + SPACING);
        assertTrue(store.beginAttempt(retry, downstream, NOW + SPACING));
        store.finishAttempt(retry, downstream, false, NOW + SPACING + 1);
        assertNull(find(packet, downstream, NOW + 2 * SPACING));
        assertTrue(store.acceptCustody(receipt(packet, downstream), downstream, NOW + 2 * SPACING));
        assertNotNull(find(packet, destination, NOW + 2 * SPACING));
    }

    @Test
    public void boundedPeerHistoryLeavesSpaceForTheDirectRecipient() {
        Packet packet = chat();
        assertEquals(STORED, store.receive(packet, ingress, NOW));
        for (int i = 0; i < RelayStore.MAX_NEIGHBORS - 1; i++) {
            assertEquals(DUPLICATE, store.receive(packet, UUID.randomUUID(), NOW));
        }
        assertNull(find(packet, UUID.randomUUID(), NOW));
        assertNotNull(find(packet, destination, NOW));
    }

    @Test
    public void endToEndAckCanWinTheWriteCallbackRaceAndPreserveTheReversePath() {
        Packet packet = chat();
        Packet ack = ackFor(packet);
        assertEquals(STORED, store.receive(packet, ingress, NOW));
        assertEquals(STORED, store.receive(ack, downstream, NOW));
        assertNotNull(find(packet, downstream, NOW));
        assertNull(find(ack, ingress, NOW).reverseHint);

        RelayStore.Candidate attempt = find(packet, downstream, NOW);
        assertTrue(store.beginAttempt(attempt, downstream, NOW));
        assertEquals(DUPLICATE, store.receive(ack, downstream, NOW + 1));
        store.finishAttempt(attempt, downstream, true, NOW + 2);
        reopen(NOW + SPACING);
        assertNull(find(packet, destination, NOW + SPACING));
        assertEquals(ingress, find(ack, ingress, NOW + SPACING).reverseHint);
        assertEquals(DUPLICATE, store.receive(packet, ingress, NOW + SPACING));
    }

    @Test
    public void ackWithWrongRecipientCannotRetireAnAttemptedMessage() {
        Packet packet = chat();
        assertEquals(STORED, store.receive(packet, ingress, NOW));
        RelayStore.Candidate attempt = find(packet, downstream, NOW);
        assertTrue(store.beginAttempt(attempt, downstream, NOW));
        store.finishAttempt(attempt, downstream, true, NOW + 1);
        Packet unrelated = Protocol.chat(packet.id, UUID.randomUUID(), destination, EXPIRY, "field note");
        Packet wrongAck = ackFor(unrelated);
        assertEquals(STORED, store.receive(wrongAck, downstream, NOW + 2));
        assertNotNull(find(packet, destination, NOW + SPACING));
        assertNull(find(wrongAck, ingress, NOW + SPACING).reverseHint);
    }

    @Test
    public void finalCustodyStopsAlternateTrafficAndLocalAckCanBeRearmedWithinBudget() {
        Packet packet = chat();
        assertEquals(STORED, store.receive(packet, ingress, NOW));
        RelayStore.Candidate attempt = find(packet, destination, NOW);
        assertTrue(store.beginAttempt(attempt, destination, NOW));
        assertTrue(store.acceptCustody(receipt(packet, destination), destination, NOW + 1));
        assertNull(find(packet, downstream, NOW + SPACING));
        assertEquals(DUPLICATE, store.receive(packet, ingress, NOW + SPACING));

        Packet ack = Protocol.ack(Protocol.chat(UUID.randomUUID(), origin, local, EXPIRY, "field note"));
        assertEquals(STORED, store.enqueueAck(ack, origin, NOW));
        RelayStore.Candidate pendingAck = find(ack, origin, NOW);
        assertNull(pendingAck.ingress);
        assertEquals(origin, pendingAck.reverseHint);
        assertTrue(store.beginAttempt(pendingAck, origin, NOW));
        assertTrue(store.acceptCustody(receipt(ack, origin), origin, NOW + 1));
        assertNull(find(ack, downstream, NOW + SPACING));
        assertEquals(DUPLICATE, store.enqueueAck(ack, origin, NOW + SPACING));
        RelayStore.Candidate retry = find(ack, origin, NOW + SPACING);
        assertTrue(store.beginAttempt(retry, origin, NOW + SPACING));
        assertTrue(store.acceptCustody(receipt(ack, origin), origin, NOW + SPACING + 1));
        assertEquals(DUPLICATE, store.enqueueAck(ack, origin, NOW + 2 * SPACING));
        assertNull(find(ack, origin, NOW + 2 * SPACING));
    }

    private Packet chat() {
        return Protocol.nextHop(Protocol.chat(UUID.randomUUID(), origin, destination, EXPIRY, "field note"));
    }

    private Packet ackFor(Packet packet) {
        return Protocol.nextHop(Protocol.ack(packet));
    }

    private Protocol.Custody receipt(Packet packet, UUID sender) {
        return Protocol.custody(Protocol.custody(sender, local, packet));
    }

    private RelayStore.Candidate find(Packet packet, UUID neighbor, long time) {
        return store.candidates(neighbor, time).stream()
                .filter(row -> row.packet.id.equals(packet.id) && row.packet.type == packet.type)
                .findFirst().orElse(null);
    }

    private void reopen(long now) {
        store.close();
        store = new RelayStore(context, "relay.db", policy);
        store.recover(now);
    }
}
