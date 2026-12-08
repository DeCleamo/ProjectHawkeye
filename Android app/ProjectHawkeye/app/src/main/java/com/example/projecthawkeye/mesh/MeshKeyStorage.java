package com.example.projecthawkeye.mesh;

import android.annotation.TargetApi;
import android.content.Context;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.ProviderException;
import java.security.cert.Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

/** Android key provisioning and atomic no-backup storage for protected records. */
final class MeshKeyStorage {
    private static final String PROVIDER = "AndroidKeyStore";
    private static final String SIGNING_ALIAS = "hawkeye.mesh.v2.signing";
    private static final String AGREEMENT_ALIAS = "hawkeye.mesh.v2.agreement";
    private static final String STORAGE_ALIAS = "hawkeye.mesh.v2.storage";
    private static final byte[] IDENTITY_AAD = MeshCrypto.domain("identity-at-rest");
    private static final byte NATIVE = 1;
    private static final byte SOFTWARE = 2;
    private static final int IDENTITY_HEADER_BYTES = 2 + MeshCrypto.BUNDLE_BYTES;
    private static final int MAX_PRIVATE_BYTES = 512;
    private static final int MAX_IDENTITY_BYTES = IDENTITY_HEADER_BYTES + MAX_PRIVATE_BYTES
            + MeshSecurity.AT_REST_OVERHEAD;

    private MeshKeyStorage() {}

    static final class Loaded {
        final MeshCrypto.Keys keys;
        final SecretKey storageKey;
        final MeshSecurity.TrustFile trustFile;

        Loaded(MeshCrypto.Keys keys, SecretKey storageKey, MeshSecurity.TrustFile trustFile) {
            this.keys = keys;
            this.storageKey = storageKey;
            this.trustFile = trustFile;
        }
    }

    static synchronized Loaded load(Context context) {
        Context app = context.getApplicationContext();
        File directory = app == null ? null : app.getNoBackupFilesDir();
        if (directory == null || !directory.isDirectory()) {
            throw new SecurityException("Offline security storage is unavailable");
        }
        EncryptedFile identityFile = new EncryptedFile(directory, "hawkeye_mesh_keys.v1", MAX_IDENTITY_BYTES);
        EncryptedFile trustFile = new EncryptedFile(directory, "hawkeye_mesh_contacts.v1",
                MeshSecurity.MAX_TRUST_BYTES);
        try {
            byte[] protectedIdentity = identityFile.read();
            if (protectedIdentity == null && trustFile.read() != null) {
                throw new GeneralSecurityException("Missing identity for stored contacts");
            }
            KeyStore keystore = KeyStore.getInstance(PROVIDER);
            keystore.load(null);
            SecretKey storageKey = getStorageKey(keystore, protectedIdentity == null);
            KeyPair signing = getSigningPair(keystore, protectedIdentity == null);
            MeshCrypto.Keys keys = protectedIdentity == null
                    ? provision(keystore, signing, storageKey, identityFile)
                    : restore(keystore, signing, storageKey, protectedIdentity);
            return new Loaded(keys, storageKey, trustFile);
        } catch (GeneralSecurityException | IOException | ProviderException error) {
            throw new SecurityException("Unable to initialize offline security identity", error);
        }
    }

    private static SecretKey getStorageKey(KeyStore keystore, boolean create)
            throws GeneralSecurityException {
        Key key = keystore.getKey(STORAGE_ALIAS, null);
        if (key instanceof SecretKey && KeyProperties.KEY_ALGORITHM_AES.equals(key.getAlgorithm())) {
            return (SecretKey) key;
        }
        if (!create || key != null || keystore.containsAlias(STORAGE_ALIAS)) {
            throw new GeneralSecurityException("Missing or incompatible offline storage key");
        }
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER);
        generator.init(new KeyGenParameterSpec.Builder(STORAGE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .setKeySize(MeshCrypto.SECRET_KEY_BYTES * Byte.SIZE)
                .build());
        return generator.generateKey();
    }

    private static KeyPair getSigningPair(KeyStore keystore, boolean create)
            throws GeneralSecurityException {
        if (keystore.containsAlias(SIGNING_ALIAS)) return getPair(keystore, SIGNING_ALIAS);
        if (!create) throw new GeneralSecurityException("Missing offline signing key");
        KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER);
        generator.initialize(new KeyGenParameterSpec.Builder(SIGNING_ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(new ECGenParameterSpec(MeshCrypto.CURVE))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build());
        return generator.generateKeyPair();
    }

    private static KeyPair getPair(KeyStore keystore, String alias) throws GeneralSecurityException {
        Key key = keystore.getKey(alias, null);
        Certificate cert = keystore.getCertificate(alias);
        if (!(key instanceof PrivateKey) || cert == null) {
            throw new GeneralSecurityException("Missing offline asymmetric key");
        }
        return new KeyPair(cert.getPublicKey(), (PrivateKey) key);
    }

    private static MeshCrypto.Keys provision(KeyStore store, KeyPair signing, SecretKey storageKey,
                                            EncryptedFile identityFile)
            throws GeneralSecurityException, IOException {
        KeyPair agreement = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                agreement = nativeAgreement(store);
                MeshCrypto.checkAgreementPair(agreement, true);
            } catch (GeneralSecurityException | ProviderException unavailable) {
                // Some devices cannot perform the native operation. No public identity
                // exists yet, so provision the protected software agreement key.
                agreement = null;
            }
        }
        boolean nativeKey = agreement != null;
        if (!nativeKey) agreement = MeshCrypto.newSoftwarePair();
        MeshCrypto.Keys keys = new MeshCrypto.Keys(signing, agreement, nativeKey);
        byte[] privateBytes = nativeKey ? new byte[0] : agreement.getPrivate().getEncoded();
        if (privateBytes == null || (!nativeKey && privateBytes.length == 0)
                || privateBytes.length > MAX_PRIVATE_BYTES) {
            throw new GeneralSecurityException("Unable to protect offline agreement key");
        }
        byte[] identity = MeshCrypto.join(new byte[]{MeshCrypto.VERSION, nativeKey ? NATIVE : SOFTWARE},
                keys.bundle.wire, privateBytes);
        try {
            identityFile.write(MeshCrypto.encryptStorage(storageKey, IDENTITY_AAD, identity));
        } finally {
            Arrays.fill(privateBytes, (byte) 0);
            Arrays.fill(identity, (byte) 0);
        }
        return keys;
    }

    private static MeshCrypto.Keys restore(KeyStore store, KeyPair signing, SecretKey storageKey,
                                           byte[] protectedIdentity) throws GeneralSecurityException {
        byte[] identity = MeshCrypto.decryptStorage(storageKey, IDENTITY_AAD, protectedIdentity);
        try {
            if (identity.length < IDENTITY_HEADER_BYTES || identity[0] != MeshCrypto.VERSION) {
                throw new GeneralSecurityException("Invalid offline identity record");
            }
            byte[] publicBytes = Arrays.copyOfRange(identity, 2, IDENTITY_HEADER_BYTES);
            boolean nativeKey = identity[1] == NATIVE;
            KeyPair agreement;
            if (nativeKey && identity.length == IDENTITY_HEADER_BYTES
                    && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                agreement = getPair(store, AGREEMENT_ALIAS);
                MeshCrypto.checkAgreementPair(agreement, true);
            } else if (identity[1] == SOFTWARE && identity.length > IDENTITY_HEADER_BYTES) {
                MeshCrypto.Bundle bundle = MeshCrypto.decodeBundle(publicBytes);
                byte[] privateBytes = Arrays.copyOfRange(identity, IDENTITY_HEADER_BYTES, identity.length);
                try {
                    agreement = MeshCrypto.decodeSoftwarePair(bundle.agreement, privateBytes);
                } finally {
                    Arrays.fill(privateBytes, (byte) 0);
                }
            } else {
                throw new GeneralSecurityException("Unsupported offline identity record");
            }
            MeshCrypto.Keys keys = new MeshCrypto.Keys(signing, agreement, nativeKey);
            if (!Arrays.equals(keys.bundle.wire, publicBytes)) {
                throw new GeneralSecurityException("Offline identity keys no longer match");
            }
            return keys;
        } finally {
            Arrays.fill(identity, (byte) 0);
        }
    }

    @TargetApi(Build.VERSION_CODES.S)
    private static KeyPair nativeAgreement(KeyStore keystore) throws GeneralSecurityException {
        if (keystore.containsAlias(AGREEMENT_ALIAS)) return getPair(keystore, AGREEMENT_ALIAS);
        KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER);
        generator.initialize(new KeyGenParameterSpec.Builder(AGREEMENT_ALIAS, KeyProperties.PURPOSE_AGREE_KEY)
                .setAlgorithmParameterSpec(new ECGenParameterSpec(MeshCrypto.CURVE))
                .build());
        return generator.generateKeyPair();
    }

    private static final class EncryptedFile implements MeshSecurity.TrustFile {
        private final AtomicFile file;
        private final int limit;

        EncryptedFile(File directory, String name, int limit) {
            this.file = new AtomicFile(new File(directory, name));
            this.limit = limit;
        }

        @Override
        public byte[] read() throws IOException {
            FileInputStream opened;
            try {
                opened = file.openRead();
            } catch (FileNotFoundException missing) {
                File base = file.getBaseFile();
                if (base.exists() || new File(base.getPath() + ".bak").exists()) throw missing;
                return null;
            }
            try (FileInputStream input = opened; ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[1024];
                int length;
                while ((length = input.read(buffer)) != -1) {
                    if (bytes.size() + length > limit) throw new IOException("Oversized offline security file");
                    bytes.write(buffer, 0, length);
                }
                return bytes.toByteArray();
            }
        }

        @Override
        public void write(byte[] bytes) throws IOException {
            if (bytes.length > limit) throw new IOException("Oversized offline security file");
            FileOutputStream output = file.startWrite();
            try {
                output.write(bytes);
                output.getFD().sync();
            } catch (IOException failure) {
                file.failWrite(output);
                throw failure;
            }
            file.finishWrite(output);
            if (!Arrays.equals(bytes, read())) throw new IOException("Offline security file was not written");
        }
    }
}
