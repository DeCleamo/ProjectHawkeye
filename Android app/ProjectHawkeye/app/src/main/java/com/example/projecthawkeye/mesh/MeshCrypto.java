package com.example.projecthawkeye.mesh;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class MeshCrypto {
    static final byte VERSION = 1;
    static final String CURVE = "secp256r1";
    static final int POINT_BYTES = 65;
    static final int BUNDLE_BYTES = 2 * POINT_BYTES;
    static final int SIGNATURE_BYTES = 64;
    static final int NONCE_BYTES = 12;
    static final int TAG_BYTES = 16;
    static final int SECRET_KEY_BYTES = 32;
    private static final int INTEGER_BYTES = 32;
    private static final byte[] OFFER_DOMAIN = domain("identity");
    private static final byte[] FINGERPRINT_DOMAIN = domain("fingerprint");
    private static final byte[] KEY_DOMAIN = domain("ecdh-hkdf");
    private static final byte[] SIGNATURE_DOMAIN = domain("envelope-signature");
    private static final byte[] GCM_DOMAIN = domain("envelope-aead");
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private MeshCrypto() {}

    static final class Bundle {
        final ECPublicKey signing;
        final ECPublicKey agreement;
        final byte[] wire;

        Bundle(PublicKey signing, PublicKey agreement) throws GeneralSecurityException {
            ECParameterSpec curve = parameters();
            this.signing = validatePublic(signing, curve);
            this.agreement = validatePublic(agreement, curve);
            if (this.signing.getW().equals(this.agreement.getW())) {
                throw new GeneralSecurityException("Signing and agreement keys must differ");
            }
            wire = join(encodePoint(this.signing), encodePoint(this.agreement));
        }
    }

    static final class Keys {
        final KeyPair signing;
        final KeyPair agreement;
        final Bundle bundle;
        final boolean nativeAgreement;

        Keys(KeyPair signing, KeyPair agreement, boolean nativeAgreement)
                throws GeneralSecurityException {
            this.signing = signing;
            this.agreement = agreement;
            this.nativeAgreement = nativeAgreement;
            this.bundle = new Bundle(signing.getPublic(), agreement.getPublic());
        }
    }

    static byte[] offer(UUID claimedId, Keys keys, SecureRandom random) throws GeneralSecurityException {
        byte[] unsigned = join(new byte[]{VERSION}, keys.bundle.wire);
        return join(unsigned, sign(keys.signing.getPrivate(), join(OFFER_DOMAIN, uuid(claimedId), unsigned),
                random));
    }

    static Bundle readOffer(UUID claimedId, byte[] offer) throws GeneralSecurityException {
        if (offer == null || offer.length != MeshSecurity.IDENTITY_OFFER_BYTES || offer[0] != VERSION) {
            throw new GeneralSecurityException("Invalid identity offer");
        }
        Bundle bundle = decodeBundle(Arrays.copyOfRange(offer, 1, 1 + BUNDLE_BYTES));
        byte[] unsigned = Arrays.copyOfRange(offer, 0, 1 + BUNDLE_BYTES);
        byte[] signature = Arrays.copyOfRange(offer, 1 + BUNDLE_BYTES, offer.length);
        verify(bundle.signing, join(OFFER_DOMAIN, uuid(claimedId), unsigned), signature);
        return bundle;
    }

    static byte[] seal(Keys own, Bundle peer, byte[] aad, byte[] plaintext, SecureRandom random)
            throws GeneralSecurityException {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        SecretKey key = sessionKey(own, peer, own.bundle, peer, aad);
        Cipher cipher = gcm(Cipher.ENCRYPT_MODE, key, nonce);
        cipher.updateAAD(join(GCM_DOMAIN, framed(aad)));
        byte[] unsigned = join(new byte[]{VERSION}, nonce, cipher.doFinal(plaintext));
        return join(unsigned, sign(own.signing.getPrivate(),
                join(SIGNATURE_DOMAIN, framed(aad), unsigned), random));
    }

    static byte[] open(Keys own, Bundle peer, byte[] aad, byte[] envelope)
            throws GeneralSecurityException {
        if (envelope[0] != VERSION) throw new GeneralSecurityException("Unsupported envelope version");
        int signedLength = envelope.length - SIGNATURE_BYTES;
        byte[] unsigned = Arrays.copyOf(envelope, signedLength);
        byte[] signature = Arrays.copyOfRange(envelope, signedLength, envelope.length);
        verify(peer.signing, join(SIGNATURE_DOMAIN, framed(aad), unsigned), signature);
        byte[] nonce = Arrays.copyOfRange(envelope, 1, 1 + NONCE_BYTES);
        SecretKey key = sessionKey(own, peer, peer, own.bundle, aad);
        Cipher cipher = gcm(Cipher.DECRYPT_MODE, key, nonce);
        cipher.updateAAD(join(GCM_DOMAIN, framed(aad)));
        return cipher.doFinal(envelope, 1 + NONCE_BYTES, signedLength - 1 - NONCE_BYTES);
    }

    static byte[] encryptStorage(SecretKey key, byte[] aad, byte[] plaintext)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        // AndroidKeyStore generates the IV and rejects caller-supplied encryption IVs
        // for randomized-encryption keys.
        cipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] nonce = cipher.getIV();
        if (nonce == null || nonce.length != NONCE_BYTES) {
            throw new GeneralSecurityException("Unexpected storage nonce length");
        }
        cipher.updateAAD(aad);
        return join(new byte[]{VERSION}, nonce, cipher.doFinal(plaintext));
    }

    static byte[] decryptStorage(SecretKey key, byte[] aad, byte[] blob)
            throws GeneralSecurityException {
        if (blob.length < MeshSecurity.AT_REST_OVERHEAD || blob[0] != VERSION) {
            throw new GeneralSecurityException("Invalid encrypted record");
        }
        Cipher cipher = gcm(Cipher.DECRYPT_MODE, key, Arrays.copyOfRange(blob, 1, 1 + NONCE_BYTES));
        cipher.updateAAD(aad);
        return cipher.doFinal(blob, 1 + NONCE_BYTES, blob.length - 1 - NONCE_BYTES);
    }

    static KeyPair newSoftwarePair() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec(CURVE));
        return generator.generateKeyPair();
    }

    static KeyPair decodeSoftwarePair(ECPublicKey publicKey, byte[] privateBytes)
            throws GeneralSecurityException {
        PrivateKey key = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(privateBytes));
        ECParameterSpec curve = parameters();
        if (!(key instanceof ECPrivateKey)
                || !sameParameters(((ECPrivateKey) key).getParams(), curve)) {
            throw new GeneralSecurityException("Invalid stored agreement key");
        }
        BigInteger scalar = ((ECPrivateKey) key).getS();
        if (scalar.signum() <= 0 || scalar.compareTo(curve.getOrder()) >= 0) {
            throw new GeneralSecurityException("Invalid stored agreement scalar");
        }
        KeyPair pair = new KeyPair(publicKey, key);
        checkAgreementPair(pair, false);
        return pair;
    }

    static void checkAgreementPair(KeyPair pair, boolean nativeAgreement) throws GeneralSecurityException {
        KeyPair probe = newSoftwarePair();
        byte[] first = agreement(pair.getPrivate(), probe.getPublic(), nativeAgreement);
        byte[] second = null;
        try {
            second = agreement(probe.getPrivate(), pair.getPublic(), false);
            if (!MessageDigest.isEqual(first, second)) {
                throw new GeneralSecurityException("Agreement key does not match its public point");
            }
        } finally {
            Arrays.fill(first, (byte) 0);
            if (second != null) Arrays.fill(second, (byte) 0);
        }
    }

    static Bundle decodeBundle(byte[] bytes) throws GeneralSecurityException {
        if (bytes.length != BUNDLE_BYTES) throw new GeneralSecurityException("Invalid key bundle length");
        ECParameterSpec curve = parameters();
        KeyFactory factory = KeyFactory.getInstance("EC");
        return new Bundle(decodePoint(bytes, 0, curve, factory), decodePoint(bytes, POINT_BYTES, curve, factory));
    }

    static String fingerprint(UUID id, Bundle bundle) throws GeneralSecurityException {
        byte[] hash = digest(join(FINGERPRINT_DOMAIN, uuid(id), bundle.wire));
        char[] chars = new char[hash.length * 2];
        for (int i = 0; i < hash.length; i++) {
            chars[2 * i] = HEX[(hash[i] & 255) >>> 4];
            chars[2 * i + 1] = HEX[hash[i] & 15];
        }
        return new String(chars);
    }

    static byte[] uuid(UUID id) {
        return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits()).array();
    }

    static byte[] domain(String domain) {
        return ("HAWKEYE-MESH-V2:" + domain + "\0").getBytes(StandardCharsets.US_ASCII);
    }

    static byte[] join(byte[]... parts) {
        int size = 0;
        for (byte[] part : parts) size += part.length;
        ByteBuffer combined = ByteBuffer.allocate(size);
        for (byte[] part : parts) combined.put(part);
        return combined.array();
    }

    private static byte[] framed(byte[] value) {
        return ByteBuffer.allocate(Integer.BYTES + value.length).putInt(value.length).put(value).array();
    }

    private static byte[] digest(byte[] value) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-256").digest(value);
    }

    private static SecretKey sessionKey(Keys own, Bundle peer, Bundle sender, Bundle recipient, byte[] aad)
            throws GeneralSecurityException {
        byte[] secret = agreement(own.agreement.getPrivate(), peer.agreement, own.nativeAgreement);
        byte[] extracted = null;
        byte[] expanded = null;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(digest(KEY_DOMAIN), "HmacSHA256"));
            extracted = mac.doFinal(secret);
            mac.init(new SecretKeySpec(extracted, "HmacSHA256"));
            expanded = mac.doFinal(join(KEY_DOMAIN, sender.wire, recipient.wire, digest(aad), new byte[]{1}));
            return new SecretKeySpec(expanded, "AES");
        } finally {
            Arrays.fill(secret, (byte) 0);
            if (extracted != null) Arrays.fill(extracted, (byte) 0);
            if (expanded != null) Arrays.fill(expanded, (byte) 0);
        }
    }

    private static byte[] agreement(PrivateKey own, PublicKey peer, boolean nativeAgreement)
            throws GeneralSecurityException {
        KeyAgreement agreement = nativeAgreement ? KeyAgreement.getInstance("ECDH", "AndroidKeyStore")
                : KeyAgreement.getInstance("ECDH");
        agreement.init(own);
        agreement.doPhase(peer, true);
        byte[] secret = agreement.generateSecret();
        if (secret.length != SECRET_KEY_BYTES) throw new GeneralSecurityException("Unexpected ECDH result");
        return secret;
    }

    private static Cipher gcm(int mode, SecretKey key, byte[] nonce) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BYTES * Byte.SIZE, nonce));
        return cipher;
    }

    private static ECParameterSpec parameters() throws GeneralSecurityException {
        AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
        params.init(new ECGenParameterSpec(CURVE));
        return params.getParameterSpec(ECParameterSpec.class);
    }

    private static boolean sameParameters(ECParameterSpec key, ECParameterSpec expected) {
        return key != null && key.getCurve().equals(expected.getCurve())
                && key.getGenerator().equals(expected.getGenerator())
                && key.getOrder().equals(expected.getOrder()) && key.getCofactor() == expected.getCofactor();
    }

    private static ECPublicKey validatePublic(PublicKey key, ECParameterSpec curve)
            throws GeneralSecurityException {
        if (!(key instanceof ECPublicKey) || !sameParameters(((ECPublicKey) key).getParams(), curve)) {
            throw new GeneralSecurityException("Expected a P-256 public key");
        }
        ECPublicKey publicKey = (ECPublicKey) key;
        validatePoint(publicKey.getW(), curve);
        return publicKey;
    }

    private static void validatePoint(ECPoint point, ECParameterSpec curve) throws GeneralSecurityException {
        if (point == null || point.equals(ECPoint.POINT_INFINITY)) {
            throw new GeneralSecurityException("Invalid public point");
        }
        BigInteger p = ((ECFieldFp) curve.getCurve().getField()).getP();
        BigInteger x = point.getAffineX();
        BigInteger y = point.getAffineY();
        if (x.signum() < 0 || y.signum() < 0 || x.compareTo(p) >= 0 || y.compareTo(p) >= 0
                || !y.multiply(y).mod(p).equals(x.multiply(x).multiply(x)
                        .add(curve.getCurve().getA().multiply(x)).add(curve.getCurve().getB()).mod(p))) {
            throw new GeneralSecurityException("Public point is not on P-256");
        }
    }

    private static byte[] encodePoint(ECPublicKey publicKey) throws GeneralSecurityException {
        return join(new byte[]{4}, fixed(publicKey.getW().getAffineX()), fixed(publicKey.getW().getAffineY()));
    }

    private static PublicKey decodePoint(byte[] bytes, int offset, ECParameterSpec curve, KeyFactory factory)
            throws GeneralSecurityException {
        if (bytes[offset] != 4) throw new GeneralSecurityException("Expected an uncompressed P-256 point");
        ECPoint point = new ECPoint(unsigned(bytes, offset + 1), unsigned(bytes, offset + 1 + INTEGER_BYTES));
        validatePoint(point, curve);
        return factory.generatePublic(new ECPublicKeySpec(point, curve));
    }

    private static BigInteger unsigned(byte[] wire, int start) {
        return new BigInteger(1, Arrays.copyOfRange(wire, start, start + INTEGER_BYTES));
    }

    private static byte[] fixed(BigInteger number) throws GeneralSecurityException {
        if (number.signum() < 0 || number.bitLength() > INTEGER_BYTES * Byte.SIZE) {
            throw new GeneralSecurityException("Invalid P-256 integer");
        }
        byte[] value = number.toByteArray();
        int size = Math.min(INTEGER_BYTES, value.length);
        byte[] out = new byte[INTEGER_BYTES];
        System.arraycopy(value, value.length - size, out, out.length - size, size);
        return out;
    }

    private static byte[] sign(PrivateKey key, byte[] signed, SecureRandom random) throws GeneralSecurityException {
        Signature signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(key, random);
        signature.update(signed);
        ByteBuffer der = ByteBuffer.wrap(signature.sign());
        if (der.remaining() < 2 || der.get() != 0x30 || (der.get() & 255) != der.remaining()) {
            throw new GeneralSecurityException("Invalid DER ECDSA sequence");
        }
        BigInteger order = parameters().getOrder();
        BigInteger r = readDerInteger(der, order);
        BigInteger s = readDerInteger(der, order);
        if (der.hasRemaining()) throw new GeneralSecurityException("Unexpected ECDSA signature data");
        return join(fixed(r), fixed(s.min(order.subtract(s))));
    }

    private static BigInteger readDerInteger(ByteBuffer der, BigInteger order)
            throws GeneralSecurityException {
        if (der.remaining() < 2 || der.get() != 0x02) throw new GeneralSecurityException("Invalid ECDSA integer");
        int length = der.get() & 255;
        if (length < 1 || length > INTEGER_BYTES + 1 || length > der.remaining()) {
            throw new GeneralSecurityException("Invalid ECDSA integer length");
        }
        byte[] bytes = new byte[length];
        der.get(bytes);
        BigInteger n = new BigInteger(bytes);
        if (n.signum() <= 0 || n.compareTo(order) >= 0 || !Arrays.equals(bytes, n.toByteArray())) {
            throw new GeneralSecurityException("Invalid ECDSA scalar");
        }
        return n;
    }

    private static void verify(ECPublicKey key, byte[] signed, byte[] raw) throws GeneralSecurityException {
        BigInteger order = key.getParams().getOrder();
        BigInteger r = unsigned(raw, 0);
        BigInteger s = unsigned(raw, INTEGER_BYTES);
        if (r.signum() <= 0 || r.compareTo(order) >= 0 || s.signum() <= 0
                || s.compareTo(order.shiftRight(1)) > 0) {
            throw new GeneralSecurityException("Invalid ECDSA signature");
        }
        byte[] rb = r.toByteArray();
        byte[] sb = s.toByteArray();
        byte[] der = join(new byte[]{0x30, (byte) (rb.length + sb.length + 4), 0x02, (byte) rb.length},
                rb, new byte[]{0x02, (byte) sb.length}, sb);
        Signature verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(key);
        verifier.update(signed);
        if (!verifier.verify(der)) throw new GeneralSecurityException("Invalid ECDSA signature");
    }
}
