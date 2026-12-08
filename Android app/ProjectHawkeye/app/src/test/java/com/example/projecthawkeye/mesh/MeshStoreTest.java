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
import java.util.UUID;

import static com.example.projecthawkeye.mesh.MeshStore.ReceiveResult.DUPLICATE;
import static com.example.projecthawkeye.mesh.MeshStore.ReceiveResult.REJECTED;
import static com.example.projecthawkeye.mesh.MeshStore.ReceiveResult.STORED;
import static com.example.projecthawkeye.mesh.MeshStore.State.DELIVERED;
import static com.example.projecthawkeye.mesh.MeshStore.State.EXPIRED;
import static com.example.projecthawkeye.mesh.MeshStore.State.FAILED;
import static com.example.projecthawkeye.mesh.MeshStore.State.PENDING;
import static com.example.projecthawkeye.mesh.MeshStore.State.SENDING;
import static com.example.projecthawkeye.mesh.MeshStore.State.SENT;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, manifest = Config.NONE)
public class MeshStoreTest {
    private static final long NOW = 1_000_000;
    private final UUID local = UUID.randomUUID();
    private final UUID peer = UUID.randomUUID();
    private static final String DATABASE = "mesh.db";
    private final DeliveryPolicy policy = new DeliveryPolicy(2, 100, 200);
    @Rule public final TemporaryFolder directory = new TemporaryFolder();
    private Context context;
    private MeshStore store;

    @Before
    public void setUp() {
        // Keep native SQLite paths short on Windows while retaining an on-disk test database.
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
        store = new MeshStore(context, DATABASE, policy);
    }

    @After
    public void tearDown() {
        store.close();
    }

    @Test
    public void pendingAndInterruptedMessagesSurviveDatabaseReopen() {
        Packet queued = outgoing(NOW + 10_000);
        assertTrue(store.enqueue(queued, NOW));
        reopen(NOW);
        assertEquals(PENDING, onlyMessage().state);
        assertEquals(queued.id, store.beginAttempt(peer, NOW).id);
        assertEquals(SENDING, onlyMessage().state);
        reopen(NOW + 10);
        assertEquals(PENDING, onlyMessage().state);
        assertNull(store.beginAttempt(peer, NOW + 10));
        Packet retry = store.beginAttempt(peer, NOW + 100);
        assertNotNull(retry);
        assertEquals(queued.id, retry.id);
        assertEquals("Ready 🚲", Protocol.text(retry));
        assertTrue(store.acknowledge(Protocol.ack(queued), NOW + 101));
        store.finishAttempt(retry, true, NOW + 102);
        assertEquals(DELIVERED, onlyMessage().state);
    }

    @Test
    public void acknowledgementMustMatchAnAttemptAndItsFullAddress() {
        Packet chat = outgoing(NOW + 10_000);
        assertTrue(store.enqueue(chat, NOW));
        assertFalse(store.acknowledge(Protocol.ack(chat), NOW));
        Packet attempt = store.beginAttempt(peer, NOW);
        store.finishAttempt(attempt, true, NOW + 1);
        assertEquals(SENT, onlyMessage().state);
        assertFalse(store.acknowledge(Protocol.ack(Protocol.chat(chat.id, local, UUID.randomUUID(),
                chat.expiresAt, "wrong peer")), NOW + 2));
        assertFalse(store.acknowledge(Protocol.ack(Protocol.chat(chat.id, UUID.randomUUID(), peer,
                chat.expiresAt, "wrong local identity")), NOW + 2));
        assertFalse(store.acknowledge(Protocol.ack(Protocol.chat(chat.id, local, peer,
                chat.expiresAt + 1, "wrong expiry")), NOW + 2));
        assertTrue(store.acknowledge(Protocol.ack(chat), NOW + 2));
        assertFalse(store.acknowledge(Protocol.ack(chat), NOW + 2));
        assertEquals(DELIVERED, onlyMessage().state);
    }

    @Test
    public void retriesAreBoundedAndALateAcknowledgementCanResolveFailure() {
        Packet chat = outgoing(NOW + 10_000);
        assertTrue(store.enqueue(chat, NOW));
        store.finishAttempt(store.beginAttempt(peer, NOW), false, NOW + 1);
        assertNull(store.beginAttempt(peer, NOW + 50));
        store.finishAttempt(store.beginAttempt(peer, NOW + 100), true, NOW + 101);
        assertNull(store.beginAttempt(peer, NOW + 301));
        store.maintain(NOW + 301);
        assertEquals(FAILED, onlyMessage().state);
        assertTrue(store.acknowledge(Protocol.ack(chat), NOW + 302));
        assertEquals(DELIVERED, onlyMessage().state);
    }

    @Test
    public void expiryPreventsQueueingReceivingAndAcknowledgement() {
        Packet chat = outgoing(NOW + 10);
        assertTrue(store.enqueue(chat, NOW));
        assertNotNull(store.beginAttempt(peer, NOW));
        reopen(NOW + 10);
        assertEquals(EXPIRED, onlyMessage().state);
        assertFalse(store.acknowledge(Protocol.ack(chat), NOW + 10));
        assertNull(store.beginAttempt(peer, NOW + 10));
        assertEquals(REJECTED, store.receive(Protocol.chat(UUID.randomUUID(), peer, local,
                NOW + 10, "expired"), NOW + 10));
        assertFalse(store.enqueue(outgoing(NOW), NOW));
        assertEquals(REJECTED, store.receive(Protocol.chat(UUID.randomUUID(), peer, local,
                NOW + Protocol.MAX_LIFETIME_MS + Protocol.CLOCK_TOLERANCE_MS + 1,
                "excessive lifetime"), NOW));
    }

    @Test
    public void durableReceiptSuppressesRetransmissionAndRejectsIdentifierCollision() {
        UUID id = UUID.randomUUID();
        Packet chat = Protocol.chat(id, peer, local, NOW + 10_000, "Message");
        assertEquals(STORED, store.receive(chat, NOW));
        reopen(NOW + 1);
        assertEquals(DUPLICATE, store.receive(chat, NOW + 1));
        assertEquals(REJECTED, store.receive(Protocol.chat(id, peer, local,
                chat.expiresAt, "Changed"), NOW + 1));
        assertFalse(onlyMessage().outgoing);
        assertEquals("Message", onlyMessage().text);
    }

    private void reopen(long now) {
        store.close();
        store = new MeshStore(context, DATABASE, policy);
        store.recover(now);
    }

    private MeshStore.Message onlyMessage() {
        assertEquals(1, store.history(peer).size());
        return store.history(peer).get(0);
    }

    private Packet outgoing(long expiry) {
        return Protocol.chat(UUID.randomUUID(), local, peer, expiry, "Ready 🚲");
    }
}
