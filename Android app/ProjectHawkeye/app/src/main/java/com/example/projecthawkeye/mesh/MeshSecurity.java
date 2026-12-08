package com.example.projecthawkeye.mesh;

import android.content.Context;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.ProviderException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import javax.crypto.SecretKey;

/** Offline contact verification, end-to-end protection and authenticated local storage. */
public final class MeshSecurity implements StorageCipher {
    public static final int IDENTITY_OFFER_BYTES = 1 + MeshCrypto.BUNDLE_BYTES + MeshCrypto.SIGNATURE_BYTES;
    public static final int AT_REST_OVERHEAD = 1 + MeshCrypto.NONCE_BYTES + MeshCrypto.TAG_BYTES;
    public static final int ENVELOPE_OVERHEAD = AT_REST_OVERHEAD + MeshCrypto.SIGNATURE_BYTES;
    public static final int MIN_ENVELOPE_BYTES = ENVELOPE_OVERHEAD;
    public static final int MAX_CLEAR_BYTES = 200;
    public static final int MAX_ENVELOPE_BYTES = MAX_CLEAR_BYTES + ENVELOPE_OVERHEAD;
    static final int MAX_CONTACTS = 128;
    static final int MAX_TRUST_BYTES = 3 + MAX_CONTACTS * (17 + 2 * MeshCrypto.BUNDLE_BYTES)
            + AT_REST_OVERHEAD;
    private static final int MAX_STORAGE_CLEAR_BYTES = 64 * 1024;
    private static final int MAX_AAD_BYTES = 1024;
    private static final UUID ZERO = new UUID(0, 0);
    private static final byte[] TRUST_AAD = MeshCrypto.domain("contacts-at-rest");
    private static final byte[] FIELD_AAD = MeshCrypto.domain("record-at-rest");

    public enum Status { UNVERIFIED, VERIFIED, KEY_CHANGED }

    public static final class Contact {
        public final Status status;
        public final String fingerprint;
        public final String pendingFingerprint;

        private Contact(Status status, String fingerprint, String pendingFingerprint) {
            this.status = status;
            this.fingerprint = fingerprint;
            this.pendingFingerprint = pendingFingerprint;
        }

        public boolean verified() {
            return status == Status.VERIFIED;
        }
    }

    interface TrustFile {
        byte[] read() throws IOException;
        void write(byte[] bytes) throws IOException;
    }

    private static final class Trust {
        final MeshCrypto.Bundle current;
        final Status status;
        final MeshCrypto.Bundle pending;

        Trust(MeshCrypto.Bundle current, Status status, MeshCrypto.Bundle pending) {
            this.current = current;
            this.status = status;
            this.pending = pending;
        }
    }

    private final MeshCrypto.Keys own;
    private final SecretKey storageKey;
    private final TrustFile file;
    private final SecureRandom random;
    private Map<UUID, Trust> contacts;
    private boolean storageFailed;
    private UUID cachedIdentity;
    private byte[] cachedOffer;

    public MeshSecurity(Context context) {
        this(MeshKeyStorage.load(context));
    }

    private MeshSecurity(MeshKeyStorage.Loaded loaded) {
        this(loaded.keys, loaded.storageKey, loaded.trustFile, new SecureRandom());
    }

    MeshSecurity(MeshCrypto.Keys own, SecretKey storageKey, TrustFile file, SecureRandom random) {
        this.own = own;
        this.storageKey = storageKey;
        this.file = file;
        this.random = random;
        try {
            contacts = readContacts();
        } catch (GeneralSecurityException | IOException | ProviderException error) {
            throw new SecurityException("Unable to read offline trust records", error);
        }
    }

    public synchronized byte[] identityOffer(UUID local) {
        requireHealthy();
        requireIdentity(local);
        try {
            if (!local.equals(cachedIdentity)) {
                cachedOffer = MeshCrypto.offer(local, own, random);
                cachedIdentity = local;
            }
            return cachedOffer.clone();
        } catch (GeneralSecurityException | ProviderException error) {
            throw new SecurityException("Unable to sign offline identity", error);
        }
    }

    public String fingerprint(UUID local) {
        requireIdentity(local);
        return fingerprint(local, own.bundle);
    }

    /** Records a proof-bearing offer without trusting it. A replacement stays quarantined. */
    public synchronized boolean observe(UUID peer, byte[] offer) {
        requireHealthy();
        if (peer == null || ZERO.equals(peer)) return false;
        MeshCrypto.Bundle presented;
        try {
            presented = MeshCrypto.readOffer(peer, offer);
        } catch (GeneralSecurityException | ProviderException malformed) {
            return false;
        }
        if (Arrays.equals(own.bundle.wire, presented.wire)) return false;
        Trust existing = contacts.get(peer);
        if (existing != null) {
            if (existing.status == Status.KEY_CHANGED) return false;
            if (Arrays.equals(existing.current.wire, presented.wire)) return true;
            update(peer, new Trust(existing.current, Status.KEY_CHANGED, presented));
            return false;
        }
        Map<UUID, Trust> updated = new LinkedHashMap<>(contacts);
        if (updated.size() >= MAX_CONTACTS) {
            UUID disposable = null;
            for (Map.Entry<UUID, Trust> entry : updated.entrySet()) {
                if (entry.getValue().status == Status.UNVERIFIED) {
                    disposable = entry.getKey();
                    break;
                }
            }
            if (disposable == null) return false;
            updated.remove(disposable);
        }
        updated.put(peer, new Trust(presented, Status.UNVERIFIED, null));
        persist(updated);
        return true;
    }

    public synchronized Contact contact(UUID peer) {
        requireHealthy();
        Trust trust = contacts.get(peer);
        if (trust == null) return null;
        return new Contact(trust.status, fingerprint(peer, trust.current),
                trust.pending == null ? null : fingerprint(peer, trust.pending));
    }

    public synchronized boolean verify(UUID peer, String expectedFingerprint) {
        requireHealthy();
        Trust trust = contacts.get(peer);
        String expected = normalizeFingerprint(expectedFingerprint);
        if (trust == null || trust.status == Status.KEY_CHANGED || expected == null
                || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                fingerprint(peer, trust.current).getBytes(StandardCharsets.US_ASCII))) {
            return false;
        }
        if (trust.status == Status.UNVERIFIED) {
            update(peer, new Trust(trust.current, Status.VERIFIED, null));
        }
        return true;
    }

    /** Drops verification. A pending replacement must then be compared explicitly. */
    public synchronized boolean reset(UUID peer) {
        requireHealthy();
        Trust trust = contacts.get(peer);
        if (trust == null) return false;
        if (trust.status != Status.UNVERIFIED) {
            update(peer, new Trust(trust.pending == null ? trust.current : trust.pending, Status.UNVERIFIED, null));
        }
        return true;
    }

    public synchronized byte[] seal(UUID peer, byte[] aad, byte[] clear) {
        checkBuffer(aad, 1, MAX_AAD_BYTES);
        checkBuffer(clear, 0, MAX_CLEAR_BYTES);
        MeshCrypto.Bundle trusted = verifiedBundle(peer);
        try {
            return MeshCrypto.seal(own, trusted, aad, clear, random);
        } catch (GeneralSecurityException | ProviderException error) {
            throw new SecurityException("Unable to seal offline packet", error);
        }
    }

    public synchronized byte[] open(UUID peer, byte[] aad, byte[] envelope) {
        checkBuffer(aad, 1, MAX_AAD_BYTES);
        checkBuffer(envelope, MIN_ENVELOPE_BYTES, MAX_ENVELOPE_BYTES);
        MeshCrypto.Bundle trusted = verifiedBundle(peer);
        try {
            return MeshCrypto.open(own, trusted, aad, envelope);
        } catch (GeneralSecurityException | ProviderException error) {
            throw new SecurityException("Unable to authenticate offline packet", error);
        }
    }

    @Override
    public byte[] encryptAtRest(byte[] aad, byte[] clear) {
        checkBuffer(aad, 1, MAX_AAD_BYTES);
        checkBuffer(clear, 0, MAX_STORAGE_CLEAR_BYTES);
        try {
            return MeshCrypto.encryptStorage(storageKey, MeshCrypto.join(FIELD_AAD, aad), clear);
        } catch (GeneralSecurityException | ProviderException error) {
            throw new SecurityException("Unable to protect offline record", error);
        }
    }

    @Override
    public byte[] decryptAtRest(byte[] aad, byte[] blob) {
        checkBuffer(aad, 1, MAX_AAD_BYTES);
        checkBuffer(blob, AT_REST_OVERHEAD, MAX_STORAGE_CLEAR_BYTES + AT_REST_OVERHEAD);
        try {
            return MeshCrypto.decryptStorage(storageKey, MeshCrypto.join(FIELD_AAD, aad), blob);
        } catch (GeneralSecurityException | ProviderException error) {
            throw new SecurityException("Unable to authenticate offline record", error);
        }
    }

    private void requireHealthy() {
        if (storageFailed) throw new SecurityException("Offline trust storage is unavailable");
    }

    private MeshCrypto.Bundle verifiedBundle(UUID peer) {
        requireHealthy();
        Trust trust = contacts.get(peer);
        if (trust == null || trust.status != Status.VERIFIED) {
            throw new SecurityException("Offline contact is not verified");
        }
        return trust.current;
    }

    private void update(UUID peer, Trust state) {
        Map<UUID, Trust> updated = new LinkedHashMap<>(contacts);
        updated.put(peer, state);
        persist(updated);
    }

    private void persist(Map<UUID, Trust> updated) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                out.writeByte(MeshCrypto.VERSION);
                out.writeShort(updated.size());
                for (Map.Entry<UUID, Trust> entry : updated.entrySet()) {
                    out.write(MeshCrypto.uuid(entry.getKey()));
                    Trust trust = entry.getValue();
                    out.writeByte(trust.status.ordinal());
                    out.write(trust.current.wire);
                    if (trust.pending != null) out.write(trust.pending.wire);
                }
            }
            file.write(MeshCrypto.encryptStorage(storageKey, TRUST_AAD, bytes.toByteArray()));
            contacts = updated;
        } catch (GeneralSecurityException | IOException | ProviderException error) {
            storageFailed = true;
            throw new SecurityException("Unable to update offline trust records", error);
        }
    }

    private Map<UUID, Trust> readContacts() throws IOException, GeneralSecurityException {
        Map<UUID, Trust> loaded = new LinkedHashMap<>();
        byte[] blob = file.read();
        if (blob == null) return loaded;
        if (blob.length > MAX_TRUST_BYTES) throw new IOException("Oversized offline trust records");
        byte[] bytes = MeshCrypto.decryptStorage(storageKey, TRUST_AAD, blob);
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (input.readUnsignedByte() != MeshCrypto.VERSION) throw new IOException("Invalid trust version");
            int count = input.readUnsignedShort();
            if (count > MAX_CONTACTS) throw new IOException("Too many offline trust records");
            for (int i = 0; i < count; i++) {
                UUID peer = new UUID(input.readLong(), input.readLong());
                int state = input.readUnsignedByte();
                if (ZERO.equals(peer) || loaded.containsKey(peer) || state >= Status.values().length) {
                    throw new IOException("Invalid offline trust record");
                }
                Status status = Status.values()[state];
                MeshCrypto.Bundle current = readBundle(input);
                MeshCrypto.Bundle pending = status == Status.KEY_CHANGED ? readBundle(input) : null;
                if (Arrays.equals(current.wire, own.bundle.wire)
                        || (pending != null && (Arrays.equals(pending.wire, own.bundle.wire)
                        || Arrays.equals(pending.wire, current.wire)))) {
                    throw new IOException("Conflicting offline key bundle");
                }
                loaded.put(peer, new Trust(current, status, pending));
            }
            if (input.read() != -1) throw new IOException("Trailing offline trust data");
        }
        return loaded;
    }

    private static MeshCrypto.Bundle readBundle(DataInputStream input)
            throws IOException, GeneralSecurityException {
        byte[] wire = new byte[MeshCrypto.BUNDLE_BYTES];
        input.readFully(wire);
        return MeshCrypto.decodeBundle(wire);
    }

    private static String fingerprint(UUID peer, MeshCrypto.Bundle bundle) {
        try {
            return MeshCrypto.fingerprint(peer, bundle);
        } catch (GeneralSecurityException | ProviderException error) {
            throw new SecurityException("Unable to compute offline fingerprint", error);
        }
    }

    private static String normalizeFingerprint(String input) {
        if (input == null || input.length() > 160) return null;
        StringBuilder normalized = new StringBuilder(64);
        for (int i = 0; i < input.length(); i++) {
            char value = input.charAt(i);
            if (value == ':' || value == '-' || Character.isWhitespace(value)) continue;
            if (value >= 'a' && value <= 'f') value = Character.toUpperCase(value);
            if (!(value >= '0' && value <= '9') && !(value >= 'A' && value <= 'F')) return null;
            normalized.append(value);
        }
        return normalized.length() == 64 ? normalized.toString() : null;
    }

    private static void requireIdentity(UUID id) {
        if (id == null || ZERO.equals(id)) throw new SecurityException("Invalid offline identity");
    }

    private static void checkBuffer(byte[] contents, int min, int max) {
        if (contents == null || contents.length < min || contents.length > max) {
            throw new SecurityException("Invalid offline security input length");
        }
    }
}
