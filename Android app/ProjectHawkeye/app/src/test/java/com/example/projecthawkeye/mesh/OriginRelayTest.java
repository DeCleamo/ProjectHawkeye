package com.example.projecthawkeye.mesh;

import android.content.Context;
import android.content.ContextWrapper;
import android.database.sqlite.SQLiteDatabase;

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
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, manifest = Config.NONE)
public class OriginRelayTest {
    private static final long NOW = 1_000_000;
    private static final String DB = "origin.db";
    private final UUID origin = UUID.randomUUID();
    private final UUID relay = UUID.randomUUID();
    private final UUID destination = UUID.randomUUID();
    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private Context context;
    private MeshStore store;

    @Before
    public void open() {
        context = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getDatabasePath(String name) { return new File(folder.getRoot(), name); }
        };
        store = new MeshStore(context, DB, new DeliveryPolicy(2, 100, 200));
    }

    @After
    public void close() {
        store.close();
    }

    @Test
    public void sosCustodySurvivesRestartAndOnlyResponderAckDelivers() {
        Packet sos = Protocol.sos(UUID.randomUUID(), origin, destination, NOW + 120_000, null);
        assertTrue(store.enqueue(sos, NOW));
        assertEquals(MeshStore.State.PENDING, event().state);
        assertNull(event().location);
        assertNull(store.nextAttempt(relay, false, Collections.emptySet(), Packet.Type.SOS, NOW));
        assertEquals(sos.id, store.nextAttempt(relay, true, Collections.emptySet(), Packet.Type.SOS, NOW).id);
        assertEquals(sos.id, store.nextAttempt(relay, true, Collections.singleton(destination),
                Packet.Type.SOS, NOW).id);
        assertTrue(store.beginAttempt(sos, relay, NOW));
        store.finishAttempt(sos, true, NOW + 1);
        assertEquals(MeshStore.State.SENT, event().state);
        assertFalse(store.markForwarded(Protocol.custody(Protocol.custody(relay, origin, sos)),
                UUID.randomUUID(), NOW + 2));
        assertTrue(store.markForwarded(Protocol.custody(Protocol.custody(relay, origin, sos)), relay, NOW + 2));
        store.close();
        store = new MeshStore(context, DB, new DeliveryPolicy(2, 100, 200));
        store.recover(NOW + 5);
        assertEquals(MeshStore.State.FORWARDED, event().state);
        assertFalse(store.acknowledge(Protocol.ack(Protocol.sos(sos.id, origin, relay, sos.expiresAt, null)), NOW + 6));
        assertTrue(store.acknowledge(Protocol.nextHop(Protocol.ack(sos)), NOW + 6));
        assertEquals(MeshStore.State.DELIVERED, event().state);
        assertTrue(store.hasDeliveryReceipt(Protocol.ack(sos)));
        assertTrue(store.history(destination).isEmpty());
    }

    @Test
    public void chatCapacityLeavesRoomForSosAndDuplicatesDoNotPopulateChatHistory() {
        int chats = 0;
        for (int i = 0; i < 129; i++) {
            Packet chat = Protocol.chat(UUID.randomUUID(), origin, destination, NOW + 20_000, "queued");
            if (store.enqueue(chat, NOW)) chats++;
        }
        assertEquals(112, chats);
        Packet sos = Protocol.sos(UUID.randomUUID(), destination, origin, NOW + 20_000, null);
        assertEquals(MeshStore.ReceiveResult.STORED, store.receive(sos, NOW));
        assertEquals(MeshStore.ReceiveResult.DUPLICATE, store.receive(Protocol.nextHop(sos), NOW + 1));
        assertEquals(112, store.history(destination).size());
        assertEquals(1, store.emergencies().size());
        assertTrue(store.enqueue(Protocol.sos(UUID.randomUUID(), origin, destination, NOW + 20_000, null), NOW));
    }

    @Test
    public void missingGpsProviderCompletesWithNoFix() {
        Context withoutGps = new ContextWrapper(context) {
            @Override
            public Object getSystemService(String name) {
                return Context.LOCATION_SERVICE.equals(name) ? null : super.getSystemService(name);
            }
        };
        AtomicInteger callbacks = new AtomicInteger();
        GpsFixRequest request = new GpsFixRequest(withoutGps);
        request.start(fix -> {
            assertNull(fix);
            callbacks.incrementAndGet();
        });
        request.cancel();
        assertEquals(1, callbacks.get());
    }

    @Test
    public void v1DatabaseUpgradesWithExistingOutboxAndDuplicateReceipt() {
        UUID message = UUID.randomUUID();
        UUID receipt = UUID.randomUUID();
        try (SQLiteDatabase old = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(DB), null)) {
            old.execSQL("CREATE TABLE messages (id TEXT NOT NULL, peer TEXT NOT NULL, local_id TEXT NOT NULL,"
                    + " body TEXT NOT NULL, outgoing INTEGER NOT NULL, state TEXT NOT NULL, expires_at INTEGER NOT NULL,"
                    + " created_at INTEGER NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,"
                    + " next_attempt INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(peer,id,outgoing))");
            old.execSQL("CREATE TABLE receipts (peer TEXT NOT NULL, id TEXT NOT NULL, local_id TEXT NOT NULL,"
                    + " expires_at INTEGER NOT NULL, body TEXT NOT NULL, PRIMARY KEY(peer,id))");
            old.execSQL("INSERT INTO messages VALUES (?, ?, ?, 'before', 1, 'PENDING', ?, ?, 0, ?)",
                    new Object[]{message.toString(), destination.toString(), origin.toString(), NOW + 2_000, NOW, NOW});
            old.execSQL("INSERT INTO receipts VALUES (?, ?, ?, ?, 'received')",
                    new Object[]{destination.toString(), receipt.toString(), origin.toString(), NOW + 2_000});
            old.setVersion(1);
        }
        assertEquals("before", store.history(destination).get(0).text);
        assertEquals(message, store.beginAttempt(destination, NOW).id);
        assertEquals(MeshStore.ReceiveResult.DUPLICATE, store.receive(Protocol.chat(receipt,
                destination, origin, NOW + 2_000, "received"), NOW));
    }

    private MeshStore.Message event() {
        assertEquals(1, store.emergencies().size());
        return store.emergencies().get(0);
    }
}
