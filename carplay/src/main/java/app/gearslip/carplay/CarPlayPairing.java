/* SPDX-License-Identifier: GPL-3.0-only
 * Java adaptation of DroidCar PairingClients.kt/Srp6aClient.kt/AirPlayCrypto.kt,
 * revision 1325ea70bff4a7027f425f157414e92d09fa63e6 (GPL-3.0), by its authors.
 * Unlike that reference, every returned SRP/Ed25519 proof is enforced here.
 */
package app.gearslip.carplay;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.crypto.digests.SHA512Digest;
import org.bouncycastle.crypto.generators.HKDFBytesGenerator;
import org.bouncycastle.crypto.modes.ChaCha20Poly1305;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.params.HKDFParameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.X25519PublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;

/** HAP pair-setup (fixed CarPlay code 3939) and pair-verify, with mutual proofs.
 * The caller persists Identity locally; no keys or device data are uploaded.
 * MFiSAP/FairPlay and Apple certificate validation are separate protocols and
 * are not claimed by this implementation.
 */
public final class CarPlayPairing {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int IDENTIFIER = 1, SALT = 2, PUBLIC_KEY = 3, PROOF = 4,
            ENCRYPTED = 5, STATE = 6, ERROR = 7, SIGNATURE = 10;
    private CarPlayPairing() {}

    public interface Transport { byte[] exchange(String path, byte[] body) throws IOException; }

    public static final class Identity {
        private final String identifier;
        private final byte[] seed, publicKey;
        private String receiverIdentifier;
        private byte[] receiverKey;
        public Identity(String identifier, byte[] seed, String receiverIdentifier, byte[] receiverKey) {
            if (identifier == null || identifier.isEmpty() || utf8(identifier).length > 256 || seed == null || seed.length != 32
                    || receiverKey != null && receiverKey.length != 32) throw new IllegalArgumentException("Invalid pairing identity");
            this.identifier = identifier; this.seed = seed.clone();
            publicKey = new Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().getEncoded();
            this.receiverIdentifier = receiverIdentifier;
            this.receiverKey = receiverKey == null ? null : receiverKey.clone();
        }
        public static Identity generate() {
            byte[] seed = new byte[32]; RANDOM.nextBytes(seed);
            return new Identity(UUID.randomUUID().toString(), seed, null, null);
        }
        public String identifier() { return identifier; }
        public byte[] seed() { return seed.clone(); }
        public byte[] publicKey() { return publicKey.clone(); }
        public synchronized String receiverIdentifier() { return receiverIdentifier; }
        public synchronized byte[] receiverKey() { return receiverKey == null ? null : receiverKey.clone(); }
        synchronized void pin(String id, byte[] key) throws IOException {
            if (receiverKey != null && !MessageDigest.isEqual(receiverKey, key)) throw new IOException("Paired receiver public key changed");
            if (receiverIdentifier != null && !receiverIdentifier.equals(id)) throw new IOException("Paired receiver identifier changed");
            receiverIdentifier = id; receiverKey = key.clone();
        }
    }

    public static final class Keys {
        public final byte[] sharedSecret, controlRead, controlWrite, eventsRead, eventsWrite;
        Keys(byte[] shared) {
            sharedSecret = shared.clone();
            controlRead = hkdf(shared, "Control-Salt", "Control-Read-Encryption-Key");
            controlWrite = hkdf(shared, "Control-Salt", "Control-Write-Encryption-Key");
            // Phone is the server on the event channel, reversing label roles.
            eventsRead = hkdf(shared, "Events-Salt", "Events-Write-Encryption-Key");
            eventsWrite = hkdf(shared, "Events-Salt", "Events-Read-Encryption-Key");
        }
    }

    public static void setup(Transport transport, Identity identity, byte[] expectedReceiverKey) throws IOException {
        checkExpected(identity, expectedReceiverKey);
        Map<Integer, byte[]> m2 = exchange(transport, "/pair-setup", 2, 0, new byte[] {0}, STATE, new byte[] {1});
        byte[] salt = required(m2, SALT), b = required(m2, PUBLIC_KEY);
        if (salt.length < 16 || salt.length > 64 || b.length < 1 || b.length > 384) throw new IOException("Invalid SRP parameters");
        Srp session = new Srp(salt, b);
        Map<Integer, byte[]> m4 = exchange(transport, "/pair-setup", 4, STATE, new byte[] {3},
                PUBLIC_KEY, session.publicA, PROOF, session.proof);
        byte[] serverProof = required(m4, PROOF);
        if (!MessageDigest.isEqual(hash(session.publicA, session.proof, session.key), serverProof))
            throw new IOException("pair-setup server SRP proof failed");
        byte[] envelopeKey = hkdf(session.key, "Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info");
        byte[] signKey = hkdf(session.key, "Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info");
        byte[] id = utf8(identity.identifier);
        byte[] signed = sign(identity.seed, concat(signKey, id, identity.publicKey));
        byte[] inner = tlv(IDENTIFIER, id, PUBLIC_KEY, identity.publicKey, SIGNATURE, signed);
        Map<Integer, byte[]> m6 = exchange(transport, "/pair-setup", 6, STATE, new byte[] {5},
                ENCRYPTED, seal(envelopeKey, nonceLabel("PS-Msg05"), inner, new byte[0]));
        Map<Integer, byte[]> reply = untlv(open(envelopeKey, nonceLabel("PS-Msg06"), required(m6, ENCRYPTED), new byte[0]));
        byte[] receiverId = required(reply, IDENTIFIER), receiverKey = required(reply, PUBLIC_KEY), signature = required(reply, SIGNATURE);
        if (receiverId.length < 1 || receiverId.length > 256 || receiverKey.length != 32 || signature.length != 64)
            throw new IOException("Invalid pair-setup receiver identity");
        byte[] accessorySignKey = hkdf(session.key, "Pair-Setup-Accessory-Sign-Salt", "Pair-Setup-Accessory-Sign-Info");
        if (!verify(receiverKey, concat(accessorySignKey, receiverId, receiverKey), signature))
            throw new IOException("pair-setup receiver signature failed");
        if (expectedReceiverKey != null && !MessageDigest.isEqual(receiverKey, expectedReceiverKey))
            throw new IOException("Pairing receiver differs from bootstrap public key");
        identity.pin(new String(receiverId, StandardCharsets.UTF_8), receiverKey);
    }

    public static Keys verify(Transport transport, Identity identity, byte[] expectedReceiverKey) throws IOException {
        checkExpected(identity, expectedReceiverKey);
        byte[] receiverStatic = identity.receiverKey();
        if (receiverStatic == null) receiverStatic = expectedReceiverKey;
        if (receiverStatic == null || receiverStatic.length != 32)
            throw new IOException("pair-verify requires a pinned or bootstrap receiver public key");
        X25519PrivateKeyParameters ephemeral = new X25519PrivateKeyParameters(RANDOM);
        byte[] ourPublic = ephemeral.generatePublicKey().getEncoded();
        Map<Integer, byte[]> m2 = exchange(transport, "/pair-verify", 2, STATE, new byte[] {1}, PUBLIC_KEY, ourPublic);
        byte[] receiverEphemeral = required(m2, PUBLIC_KEY);
        if (receiverEphemeral.length != 32) throw new IOException("Invalid receiver X25519 key");
        byte[] shared = new byte[32];
        try { ephemeral.generateSecret(new X25519PublicKeyParameters(receiverEphemeral, 0), shared, 0); }
        catch (RuntimeException error) { throw new IOException("Invalid X25519 shared secret", error); }
        byte[] envelopeKey = hkdf(shared, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info");
        Map<Integer, byte[]> reply = untlv(open(envelopeKey, nonceLabel("PV-Msg02"), required(m2, ENCRYPTED), new byte[0]));
        byte[] receiverId = required(reply, IDENTIFIER), receiverSignature = required(reply, SIGNATURE);
        if (receiverId.length < 1 || receiverId.length > 256 || receiverSignature.length != 64)
            throw new IOException("Invalid pair-verify receiver identity");
        String receiverName = new String(receiverId, StandardCharsets.UTF_8);
        if (identity.receiverIdentifier() != null && !identity.receiverIdentifier().equals(receiverName))
            throw new IOException("pair-verify receiver identifier changed");
        if (!verify(receiverStatic, concat(receiverEphemeral, receiverId, ourPublic), receiverSignature))
            throw new IOException("pair-verify receiver signature failed");
        byte[] id = utf8(identity.identifier);
        byte[] sub = tlv(IDENTIFIER, id, SIGNATURE, sign(identity.seed, concat(ourPublic, id, receiverEphemeral)));
        exchange(transport, "/pair-verify", 4, STATE, new byte[] {3},
                ENCRYPTED, seal(envelopeKey, nonceLabel("PV-Msg03"), sub, new byte[0]));
        identity.pin(receiverName, receiverStatic);
        return new Keys(shared);
    }

    private static void checkExpected(Identity identity, byte[] expected) throws IOException {
        if (identity == null || expected != null && expected.length != 32) throw new IOException("Invalid pairing identity/key");
        if (identity.receiverKey() != null && expected != null && !MessageDigest.isEqual(identity.receiverKey(), expected))
            throw new IOException("Receiver discovery public key differs from stored pairing");
    }

    private static Map<Integer, byte[]> exchange(Transport transport, String path, int state, Object... fields) throws IOException {
        Map<Integer, byte[]> reply = untlv(transport.exchange(path, tlv(fields)));
        byte[] error = reply.get(ERROR), actual = reply.get(STATE);
        if (error != null) throw new IOException(path + " protocol error " + (error.length == 0 ? "empty" : error[0] & 255));
        if (actual == null || actual.length != 1 || (actual[0] & 255) != state) throw new IOException(path + " unexpected state");
        return reply;
    }

    public static byte[] tlv(Object... fields) throws IOException {
        if ((fields.length & 1) != 0) throw new IOException("Invalid TLV fields");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int n = 0; n < fields.length; n += 2) {
            int type = (Integer) fields[n]; byte[] value = (byte[]) fields[n + 1];
            if (type < 0 || type >= 255 || value == null || value.length > 4096) throw new IOException("Invalid TLV item");
            int at = 0;
            do {
                int length = Math.min(255, value.length - at);
                out.write(type); out.write(length); out.write(value, at, length); at += length;
            } while (at < value.length);
            if (out.size() > 16384) throw new IOException("TLV size limit");
        }
        return out.toByteArray();
    }

    public static Map<Integer, byte[]> untlv(byte[] data) throws IOException {
        if (data == null || data.length > 16384) throw new IOException("Invalid TLV size");
        Map<Integer, byte[]> result = new LinkedHashMap<>(); int last = -1, lastSize = 0;
        for (int at = 0; at < data.length;) {
            if (at > data.length - 2) throw new IOException("Truncated TLV header");
            int type = data[at++] & 255, size = data[at++] & 255;
            if (at > data.length - size) throw new IOException("Truncated TLV body");
            if (type == 255) { if (size != 0) throw new IOException("Invalid TLV separator"); last = -1; lastSize = 0; continue; }
            byte[] value = Arrays.copyOfRange(data, at, at + size); at += size;
            if (result.containsKey(type)) {
                if (type != last || lastSize != 255) throw new IOException("Duplicate TLV field");
                value = concat(result.get(type), value);
            }
            if (value.length > 4096) throw new IOException("TLV field size limit");
            result.put(type, value); last = type; lastSize = size;
        }
        return result;
    }

    private static byte[] required(Map<Integer, byte[]> fields, int key) throws IOException {
        byte[] value = fields.get(key); if (value == null) throw new IOException("Missing pairing TLV " + key); return value;
    }
    static byte[] utf8(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    static byte[] concat(byte[]... values) {
        int size = 0; for (byte[] value : values) size += value.length;
        byte[] result = new byte[size]; int at = 0;
        for (byte[] value : values) { System.arraycopy(value, 0, result, at, value.length); at += value.length; }
        return result;
    }
    public static byte[] hash(byte[]... values) {
        SHA512Digest digest = new SHA512Digest();
        for (byte[] value : values) digest.update(value, 0, value.length);
        byte[] result = new byte[64]; digest.doFinal(result, 0); return result;
    }
    public static byte[] hkdf(byte[] ikm, String salt, String info) {
        HKDFBytesGenerator generator = new HKDFBytesGenerator(new SHA512Digest());
        generator.init(new HKDFParameters(ikm, utf8(salt), utf8(info)));
        byte[] result = new byte[32]; generator.generateBytes(result, 0, result.length); return result;
    }
    public static byte[] sign(byte[] seed, byte[] data) {
        Ed25519Signer signer = new Ed25519Signer(); signer.init(true, new Ed25519PrivateKeyParameters(seed, 0));
        signer.update(data, 0, data.length); return signer.generateSignature();
    }
    public static boolean verify(byte[] key, byte[] data, byte[] signature) {
        if (key == null || key.length != 32 || signature == null || signature.length != 64) return false;
        Ed25519Signer signer = new Ed25519Signer(); signer.init(false, new Ed25519PublicKeyParameters(key, 0));
        signer.update(data, 0, data.length); return signer.verifySignature(signature);
    }
    public static byte[] nonce(long counter) {
        byte[] result = new byte[12];
        for (int n = 0; n < 8; n++) result[4 + n] = (byte) (counter >>> (n * 8));
        return result;
    }
    public static byte[] nonceLabel(String label) {
        byte[] text = label.getBytes(StandardCharsets.US_ASCII);
        if (text.length != 8) throw new IllegalArgumentException("Eight-byte pairing nonce required");
        byte[] result = new byte[12]; System.arraycopy(text, 0, result, 4, 8); return result;
    }
    public static byte[] seal(byte[] key, byte[] nonce, byte[] plain, byte[] aad) throws IOException {
        return chacha(true, key, nonce, plain, aad);
    }
    public static byte[] open(byte[] key, byte[] nonce, byte[] sealed, byte[] aad) throws IOException {
        return chacha(false, key, nonce, sealed, aad);
    }
    private static byte[] chacha(boolean encrypt, byte[] key, byte[] nonce, byte[] input, byte[] aad) throws IOException {
        if (key.length != 32 || nonce.length != 12 || !encrypt && input.length < 16) throw new IOException("Invalid ChaCha parameters");
        try {
            ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
            cipher.init(encrypt, new AEADParameters(new KeyParameter(key), 128, nonce, aad));
            byte[] result = new byte[cipher.getOutputSize(input.length)];
            int size = cipher.processBytes(input, 0, input.length, result, 0);
            size += cipher.doFinal(result, size);
            return size == result.length ? result : Arrays.copyOf(result, size);
        } catch (InvalidCipherTextException | RuntimeException error) { throw new IOException("ChaCha authentication failed", error); }
    }

    /** RFC5054 3072-bit group, HomeKit SHA512 proof convention, fixed code3939. */
    static final class Srp {
        static final BigInteger N = new BigInteger(
                "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74" +
                "020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437" +
                "4FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
                "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF05" +
                "98DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB" +
                "9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
                "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183" +
                "995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33A" +
                "85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7AB" +
                "F5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D8" +
                "7602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E208" +
                "E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF", 16);
        static final BigInteger G = BigInteger.valueOf(5);
        static final BigInteger K = positive(hash(pad(N), pad(G)));
        final byte[] publicA, key, proof;
        Srp(byte[] salt, byte[] serverB) throws IOException {
            BigInteger b = positive(serverB);
            if (b.signum() == 0 || b.compareTo(N) >= 0) throw new IOException("Invalid SRP server public key");
            byte[] privateBytes = new byte[32]; RANDOM.nextBytes(privateBytes);
            BigInteger a = positive(privateBytes); if (a.signum() == 0) throw new IOException("Invalid SRP private value");
            publicA = pad(G.modPow(a, N));
            BigInteger u = positive(hash(publicA, pad(b)));
            if (u.signum() == 0) throw new IOException("Invalid SRP scrambling parameter");
            BigInteger x = positive(hash(salt, hash(utf8("Pair-Setup:3939"))));
            BigInteger base = b.subtract(K.multiply(G.modPow(x, N))).mod(N);
            if (base.signum() == 0) throw new IOException("Invalid SRP base");
            key = hash(bytes(base.modPow(a.add(u.multiply(x)), N)));
            byte[] hN = hash(bytes(N)), hG = hash(bytes(G));
            for (int n = 0; n < hN.length; n++) hN[n] ^= hG[n];
            proof = hash(hN, hash(utf8("Pair-Setup")), salt, publicA, pad(b), key);
        }
        static BigInteger positive(byte[] bytes) { return new BigInteger(1, bytes); }
        static byte[] bytes(BigInteger value) {
            byte[] result = value.toByteArray();
            return result.length > 1 && result[0] == 0 ? Arrays.copyOfRange(result, 1, result.length) : result;
        }
        static byte[] pad(BigInteger value) {
            byte[] bytes = bytes(value); if (bytes.length > 384) throw new IllegalArgumentException("SRP width");
            byte[] padded = new byte[384]; System.arraycopy(bytes, 0, padded, 384 - bytes.length, bytes.length); return padded;
        }
    }
}
