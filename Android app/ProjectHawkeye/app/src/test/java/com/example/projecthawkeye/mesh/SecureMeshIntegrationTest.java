package com.example.projecthawkeye.mesh;

import android.content.Context;
import android.content.ContextWrapper;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import javax.crypto.KeyGenerator;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, manifest = Config.NONE)
public class SecureMeshIntegrationTest {
    private static final long NOW = 1_700_000_000_000L;
    private static final long EXPIRES = NOW + 300_000;
    private final UUID a = UUID.randomUUID();
    private final UUID b = UUID.randomUUID();
    private final UUID relayId = UUID.randomUUID();
    private final DeliveryPolicy policy = new DeliveryPolicy(4, 100, 1_000);
    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private Context context;
    private MeshSecurity origin;
    private MeshSecurity destination;
    private MeshSecurity courier;

    @Before
    public void prepare() throws Exception {
        context = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getDatabasePath(String name) { return new File(folder.getRoot(), name); }
        };
        origin = newSecurity();
        destination = newSecurity();
        courier = newSecurity();
        assertTrue(origin.observe(b, destination.identityOffer(b)));
        assertTrue(destination.observe(a, origin.identityOffer(a)));
        assertTrue(origin.verify(b, destination.fingerprint(b)));
        assertTrue(destination.verify(a, origin.fingerprint(a)));
    }

    @Test
    public void maxChatFragmentsAndAuthenticatesAfterAnOpaqueHop() {
        String text = String.join("", Collections.nCopies(50, "🌄"));
        Packet chat = Protocol.chat(UUID.randomUUID(), a, b, EXPIRES, text);
        Packet wire = seal(origin, chat);
        byte[] bytes = Protocol.encode(wire);
        assertEquals(355, bytes.length);
        assertEquals(2, bytes[0]);
        List<byte[]> parts = Fragments.split(bytes, 20, 9);
        assertEquals(23, parts.size());
        Fragments.Assembler assembler = new Fragments.Assembler();
        byte[] collected = null;
        for (int i = parts.size() - 1; i >= 0; i--) collected = assembler.accept(parts.get(i), NOW);
        Packet relay = Protocol.nextHop(Protocol.decode(collected));
        assertEquals(1, relay.hopCount);
        assertArrayEquals(wire.payload(), relay.payload());
        assertEquals(text, Protocol.text(open(destination, relay)));
        assertThrows(SecurityException.class, () -> open(courier, relay));
    }

    @Test
    public void expiringEncryptedSosSurvivesRelayRestartAndDuplicateDoesNotNotifyAgain() {
        Packet sos = Protocol.sos(UUID.randomUUID(), a, b, EXPIRES, new SosLocation(18.55, 73.88, NOW, 14));
        Packet wire = seal(origin, sos);
        try (RelayStore first = new RelayStore(context, "relay.db", policy, courier)) {
            assertEquals(RelayStore.ReceiveResult.REJECTED, first.receive(sos, a, NOW));
            assertEquals(RelayStore.ReceiveResult.STORED, first.receive(wire, a, NOW));
        }
        try (RelayStore resumed = new RelayStore(context, "relay.db", policy, courier);
             MeshStore inbox = new MeshStore(context, "inbox.db", policy, destination)) {
            resumed.recover(NOW + 2_000);
            assertEquals(RelayStore.ReceiveResult.DUPLICATE, resumed.receive(wire, a, NOW + 2_000));
            RelayStore.Candidate due = resumed.candidates(b, NOW + 2_000).get(0);
            assertTrue(resumed.beginAttempt(due, b, NOW + 2_000));
            Packet forwarded = Routing.outbound(due.packet, relayId);
            Packet clear = open(destination, forwarded);
            assertEquals(14, SosLocation.from(clear).accuracyMeters);
            assertEquals(MeshStore.ReceiveResult.STORED, inbox.receive(clear, NOW + 2_000));
            assertEquals(MeshStore.ReceiveResult.DUPLICATE, inbox.receive(clear, NOW + 2_001));
            assertEquals(1, inbox.emergencies().size());
            assertEquals(MeshStore.ReceiveResult.REJECTED, inbox.receive(clear, EXPIRES));
            assertTrue(resumed.candidates(b, EXPIRES).isEmpty());
        }
    }

    @Test
    public void durableOriginReusesEnvelopeAndRequiresTheVerifiedRecipientAck() {
        Packet chat = Protocol.chat(UUID.randomUUID(), a, b, EXPIRES, "Queued while offline");
        String binding = origin.contact(b).fingerprint;
        byte[] saved;
        try (MeshStore store = new MeshStore(context, "outbox.db", policy, origin)) {
            assertTrue(store.enqueue(chat, NOW));
            saved = Protocol.encode(store.durableEnvelope(chat, binding, () -> seal(origin, chat)));
            assertTrue(store.beginAttempt(chat, relayId, NOW + 1));
            store.finishAttempt(chat, true, NOW + 2);
        }
        try (MeshStore reopened = new MeshStore(context, "outbox.db", policy, origin)) {
            reopened.recover(NOW + 50);
            Packet wire = reopened.durableEnvelope(chat, binding, () -> {
                throw new AssertionError("The retry must reuse the ciphertext");
            });
            assertArrayEquals(saved, Protocol.encode(wire));
            assertNull(reopened.durableEnvelope(chat, "replaced fingerprint", () -> {
                throw new AssertionError("Already sealed traffic must never be re-encrypted");
            }));
            assertFalse(Protocol.protectedTraffic(Protocol.ack(chat)));
            assertTrue(courier.observe(a, origin.identityOffer(a)));
            assertTrue(courier.verify(a, origin.fingerprint(a)));
            Packet forged = seal(courier, Protocol.ack(chat));
            assertThrows(SecurityException.class, () -> open(origin, forged));
            assertEquals(MeshStore.State.SENT, reopened.history(b).get(0).state);
            Packet authentic = Protocol.nextHop(seal(destination, Protocol.ack(open(destination, wire))));
            assertTrue(reopened.acknowledge(open(origin, authentic), NOW + 51));
            assertFalse(reopened.acknowledge(open(origin, authentic), NOW + 52));
            assertEquals(MeshStore.State.DELIVERED, reopened.history(b).get(0).state);
        }
    }

    @Test
    public void legacyRowMigrationPreservesOutboxHistoryAndStoresNoClearPayloadInLiveColumns() {
        String marker = "Legacy clear text survives";
        Packet chat = Protocol.chat(UUID.randomUUID(), a, b, EXPIRES, marker);
        try (MeshStore old = new MeshStore(context, "migration.db", policy)) {
            assertTrue(old.enqueue(chat, NOW));
            assertNotNull(old.beginAttempt(b, NOW));
            old.finishAttempt(chat, true, NOW + 1);
            SQLiteDatabase db = old.getWritableDatabase();
            for (String column : new String[]{"content", "envelope", "key_binding", "protected_message"}) {
                db.execSQL("ALTER TABLE messages DROP COLUMN " + column);
            }
            db.execSQL("ALTER TABLE receipts DROP COLUMN content");
            db.setVersion(2);
        }
        try (MeshStore migrated = new MeshStore(context, "migration.db", policy, origin)) {
            assertEquals(marker, migrated.history(b).get(0).text);
            assertEquals(MeshStore.State.PENDING, migrated.history(b).get(0).state);
            assertFalse(migrated.history(b).get(0).protectedMessage);
            try (Cursor row = migrated.getReadableDatabase().rawQuery("SELECT body,content FROM messages", null)) {
                assertTrue(row.moveToFirst());
                assertEquals("", row.getString(0));
                assertTrue(row.getBlob(1).length > marker.length());
            }
            assertFalse(migrated.acknowledge(Protocol.ack(chat), NOW + 2));
        }
    }

    @Test
    public void protectedWireRejectsVersionDowngradeAndMetadataSubstitution() {
        Packet chat = Protocol.chat(UUID.randomUUID(), a, b, EXPIRES, "auth");
        Packet original = seal(origin, chat);
        byte[] downgrade = Protocol.encode(original);
        downgrade[0] = 1;
        assertThrows(IllegalArgumentException.class, () -> Protocol.decode(downgrade));
        byte[] changedExpiry = Protocol.encode(original);
        changedExpiry[57] ^= 1;
        Packet tampered = Protocol.decode(changedExpiry);
        assertThrows(SecurityException.class, () -> open(destination, tampered));
        assertFalse(Protocol.protectedTraffic(Protocol.decode(Protocol.encode(chat))));
    }

    private static MeshSecurity newSecurity() throws Exception {
        KeyGenerator aes = KeyGenerator.getInstance("AES");
        aes.init(256);
        return new MeshSecurity(new MeshCrypto.Keys(MeshCrypto.newSoftwarePair(), MeshCrypto.newSoftwarePair(), false),
                aes.generateKey(), new MeshSecurity.TrustFile() {
                    private byte[] data;
                    @Override public byte[] read() { return data; }
                    @Override public void write(byte[] next) { data = next.clone(); }
                }, new SecureRandom());
    }

    private static Packet seal(MeshSecurity security, Packet plain) {
        return Protocol.packProtected(plain,
                security.seal(plain.recipient, Protocol.authenticationData(plain), plain.payload()));
    }

    private static Packet open(MeshSecurity security, Packet wire) {
        return Protocol.unpackProtected(wire, security.open(wire.sender,
                Protocol.authenticationData(wire), wire.payload()));
    }
}
