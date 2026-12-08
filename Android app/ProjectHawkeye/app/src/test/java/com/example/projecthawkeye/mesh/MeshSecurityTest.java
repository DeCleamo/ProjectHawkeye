package com.example.projecthawkeye.mesh;

import org.junit.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class MeshSecurityTest {
    private static final long EXPIRES = 10_000L;
    private final UUID aliceId = UUID.randomUUID();
    private final UUID bobId = UUID.randomUUID();
    private final UUID messageId = UUID.randomUUID();

    @Test
    public void offersProveTheClaimedIdentityAndRequireExactExplicitFingerprint() throws Exception {
        Endpoint alice = new Endpoint();
        Endpoint bob = new Endpoint();
        byte[] offer = bob.security.identityOffer(bobId);
        assertEquals(MeshSecurity.IDENTITY_OFFER_BYTES, offer.length);
        assertFalse(alice.security.observe(UUID.randomUUID(), offer));
        byte[] wrongPoint = offer.clone();
        Arrays.fill(wrongPoint, 2, 1 + MeshCrypto.POINT_BYTES, (byte) 0);
        assertFalse(alice.security.observe(bobId, wrongPoint));
        byte[] wrongSignature = offer.clone();
        wrongSignature[offer.length - 1] ^= 1;
        assertFalse(alice.security.observe(bobId, wrongSignature));
        assertNull(alice.security.contact(bobId));

        assertTrue(alice.security.observe(bobId, offer));
        assertEquals(MeshSecurity.Status.UNVERIFIED, alice.security.contact(bobId).status);
        assertThrows(SecurityException.class,
                () -> alice.security.seal(bobId, header(2, aliceId, bobId), bytes("offline")));
        String expected = bob.security.fingerprint(bobId);
        assertEquals(64, expected.length());
        assertFalse(alice.security.verify(bobId, expected.substring(1)));
        assertFalse(alice.security.verify(bobId, alice.security.fingerprint(aliceId)));
        assertTrue(alice.security.verify(bobId, expected.toLowerCase(Locale.ROOT)));
        alice.reopen();
        assertTrue(alice.security.contact(bobId).verified());

        offer[0] = 0;
        assertEquals(MeshCrypto.VERSION, bob.security.identityOffer(bobId)[0]);
        bob.reopen();
        assertEquals(expected, bob.security.fingerprint(bobId));
    }

    @Test
    public void signedEnvelopeProtectsMaximumPayloadWithFreshNoncesInBothDirections() throws Exception {
        Endpoint alice = new Endpoint();
        Endpoint bob = new Endpoint();
        connect(alice, bob);
        byte[] clear = new byte[MeshSecurity.MAX_CLEAR_BYTES];
        new SecureRandom().nextBytes(clear);
        byte[] aad = header(2, aliceId, bobId);
        byte[] first = alice.security.seal(bobId, aad, clear);
        byte[] second = alice.security.seal(bobId, aad, clear);
        assertEquals(MeshSecurity.MAX_ENVELOPE_BYTES, first.length);
        assertFalse(Arrays.equals(Arrays.copyOfRange(first, 1, 13), Arrays.copyOfRange(second, 1, 13)));
        assertArrayEquals(clear, bob.security.open(aliceId, aad, first));
        assertArrayEquals(clear, bob.security.open(aliceId, aad, second));

        byte[] ackAad = header(3, bobId, aliceId);
        byte[] ack = bob.security.seal(aliceId, ackAad, new byte[0]);
        assertEquals(MeshSecurity.MIN_ENVELOPE_BYTES, ack.length);
        assertArrayEquals(new byte[0], alice.security.open(bobId, ackAad, ack));
        assertThrows(SecurityException.class, () -> alice.security.seal(bobId, aad,
                new byte[MeshSecurity.MAX_CLEAR_BYTES + 1]));
    }

    @Test
    public void protectedPacketRemainsValidAcrossHopChanges() throws Exception {
        Endpoint alice = new Endpoint();
        Endpoint bob = new Endpoint();
        connect(alice, bob);
        Packet original = Protocol.chat(messageId, aliceId, bobId, EXPIRES, "offline");
        Packet sealed = Protocol.packProtected(original, alice.security.seal(bobId,
                Protocol.authenticationData(original), original.payload()));
        Packet forwarded = Protocol.decode(Protocol.encode(Protocol.nextHop(sealed)));
        assertEquals(1, forwarded.hopCount);
        assertArrayEquals(sealed.payload(), forwarded.payload());
        byte[] clear = bob.security.open(aliceId, Protocol.authenticationData(forwarded), forwarded.payload());
        assertEquals("offline", Protocol.text(Protocol.unpackProtected(forwarded, clear)));
    }

    @Test
    public void mutatedCiphertextNonceSignatureAndAckMetadataFailAuthentication() throws Exception {
        Endpoint alice = new Endpoint();
        Endpoint bob = new Endpoint();
        connect(alice, bob);
        byte[] ackHeader = header(3, bobId, aliceId);
        byte[] ack = bob.security.seal(aliceId, ackHeader, new byte[0]);
        assertThrows(SecurityException.class,
                () -> alice.security.open(bobId, header(2, bobId, aliceId), ack));
        assertThrows(SecurityException.class,
                () -> alice.security.open(bobId, header(3, bobId, UUID.randomUUID()), ack));
        byte[] expiryChanged = ackHeader.clone();
        expiryChanged[expiryChanged.length - 1] ^= 1;
        assertThrows(SecurityException.class, () -> alice.security.open(bobId, expiryChanged, ack));
        for (int offset : new int[]{0, 1, 13, ack.length - 1}) {
            byte[] corrupted = ack.clone();
            corrupted[offset] ^= 1;
            assertThrows(SecurityException.class, () -> alice.security.open(bobId, ackHeader, corrupted));
        }
        Endpoint attacker = new Endpoint();
        trust(attacker, alice, aliceId);
        byte[] forged = attacker.security.seal(aliceId, ackHeader, new byte[0]);
        assertThrows(SecurityException.class, () -> alice.security.open(bobId, ackHeader, forged));
    }

    @Test
    public void changedKeyStaysQuarantinedOnDiskUntilResetAndVerification() throws Exception {
        Endpoint alice = new Endpoint();
        Endpoint bob = new Endpoint();
        Endpoint replacement = new Endpoint();
        connect(alice, bob);
        byte[] ackHeader = header(3, bobId, aliceId);
        byte[] originalAck = bob.security.seal(aliceId, ackHeader, new byte[0]);
        assertFalse(alice.security.observe(bobId, replacement.security.identityOffer(bobId)));
        alice.reopen();
        MeshSecurity.Contact quarantined = alice.security.contact(bobId);
        assertEquals(MeshSecurity.Status.KEY_CHANGED, quarantined.status);
        assertEquals(bob.security.fingerprint(bobId), quarantined.fingerprint);
        assertEquals(replacement.security.fingerprint(bobId), quarantined.pendingFingerprint);
        assertFalse(alice.security.observe(bobId, bob.security.identityOffer(bobId)));
        assertFalse(alice.security.verify(bobId, quarantined.pendingFingerprint));
        assertThrows(SecurityException.class, () -> alice.security.open(bobId, ackHeader, originalAck));
        assertTrue(alice.security.reset(bobId));
        assertEquals(MeshSecurity.Status.UNVERIFIED, alice.security.contact(bobId).status);
        assertFalse(alice.security.verify(bobId, quarantined.fingerprint));
        assertTrue(alice.security.verify(bobId, quarantined.pendingFingerprint));
        assertThrows(SecurityException.class, () -> alice.security.open(bobId, ackHeader, originalAck));
        trust(replacement, alice, aliceId);
        byte[] replacementAck = replacement.security.seal(aliceId, ackHeader, new byte[0]);
        assertArrayEquals(new byte[0], alice.security.open(bobId, ackHeader, replacementAck));
    }

    @Test
    public void encryptedRowsBindMetadataAndUnreadableTrustFailsClosed() throws Exception {
        Endpoint alice = new Endpoint();
        Endpoint bob = new Endpoint();
        connect(alice, bob);
        byte[] aad = header(2, aliceId, bobId);
        byte[] clear = bytes("No cleartext in the SQLite record");
        byte[] opaque = alice.security.encryptAtRest(aad, clear);
        assertEquals(clear.length + MeshSecurity.AT_REST_OVERHEAD, opaque.length);
        assertArrayEquals(clear, alice.security.decryptAtRest(aad, opaque));
        assertFalse(Arrays.equals(opaque, alice.security.encryptAtRest(aad, clear)));
        assertThrows(SecurityException.class,
                () -> alice.security.decryptAtRest(header(3, aliceId, bobId), opaque));
        assertThrows(SecurityException.class, () -> bob.security.decryptAtRest(aad, opaque));
        opaque[opaque.length - 1] ^= 1;
        assertThrows(SecurityException.class, () -> alice.security.decryptAtRest(aad, opaque));

        alice.file.blob[alice.file.blob.length - 1] ^= 1;
        assertThrows(SecurityException.class, alice::reopen);
    }

    @Test
    public void writeFailureQuarantinesCurrentSessionAndWrongAgreementPairIsRejected() throws Exception {
        Endpoint alice = new Endpoint();
        Endpoint bob = new Endpoint();
        Endpoint replacement = new Endpoint();
        connect(alice, bob);
        alice.file.writeFails = true;
        assertThrows(SecurityException.class,
                () -> alice.security.observe(bobId, replacement.security.identityOffer(bobId)));
        assertThrows(SecurityException.class,
                () -> alice.security.seal(bobId, header(2, aliceId, bobId), bytes("offline")));

        KeyPair restored = MeshCrypto.decodeSoftwarePair(alice.keys.bundle.agreement,
                alice.keys.agreement.getPrivate().getEncoded());
        assertEquals(alice.keys.bundle.agreement, restored.getPublic());
        assertThrows(GeneralSecurityException.class,
                () -> MeshCrypto.decodeSoftwarePair(alice.keys.bundle.agreement,
                        bob.keys.agreement.getPrivate().getEncoded()));
    }

    private void connect(Endpoint alice, Endpoint bob) {
        trust(alice, bob, bobId);
        trust(bob, alice, aliceId);
    }

    private static void trust(Endpoint observer, Endpoint peer, UUID peerId) {
        assertTrue(observer.security.observe(peerId, peer.security.identityOffer(peerId)));
        assertTrue(observer.security.verify(peerId, peer.security.fingerprint(peerId)));
    }

    private byte[] header(int type, UUID sender, UUID recipient) {
        return ByteBuffer.allocate(58).put((byte) 2).put((byte) type).put(MeshCrypto.uuid(messageId))
                .put(MeshCrypto.uuid(sender)).put(MeshCrypto.uuid(recipient)).putLong(EXPIRES).array();
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static final class Endpoint {
        final SecureRandom random = new SecureRandom();
        final SecretKey storage;
        final MemoryFile file = new MemoryFile();
        final MeshCrypto.Keys keys;
        MeshSecurity security;

        Endpoint() throws GeneralSecurityException {
            byte[] raw = new byte[32];
            random.nextBytes(raw);
            storage = new SecretKeySpec(raw, "AES");
            Arrays.fill(raw, (byte) 0);
            keys = new MeshCrypto.Keys(MeshCrypto.newSoftwarePair(), MeshCrypto.newSoftwarePair(), false);
            reopen();
        }

        void reopen() {
            security = new MeshSecurity(keys, storage, file, random);
        }
    }

    private static final class MemoryFile implements MeshSecurity.TrustFile {
        byte[] blob;
        boolean writeFails;

        @Override
        public byte[] read() {
            return blob == null ? null : blob.clone();
        }

        @Override
        public void write(byte[] protectedBytes) throws IOException {
            if (writeFails) throw new IOException("simulated trust storage failure");
            blob = protectedBytes.clone();
        }
    }
}
