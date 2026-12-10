/* SPDX-License-Identifier: GPL-3.0-only
 * Independent server-side test translation from DroidCar AirPlayPairingTest.kt,
 * pinned revision1325ea70bff4a7027f425f157414e92d09fa63e6 (GPL-3.0).
 */
package app.gearslip.carplay;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.X25519PublicKeyParameters;

public final class CarPlayPairingTest {
    private static int checks;
    private static final SecureRandom RANDOM = new SecureRandom();
    public static void main(String[] args) throws Exception {
        rfcEd25519();
        tlv();
        fullPairing();
        rejectsBadProofs();
        records();
        prefetchedUpgrade();
        video();
        System.out.println("HAP pairing/crypto checks passed: " + checks);
    }

    private static void rfcEd25519() {
        byte[] seed = hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60");
        byte[] key = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");
        byte[] expected = hex("e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b");
        yes(Arrays.equals(CarPlayPairing.sign(seed, new byte[0]), expected), "RFC8032 Ed25519 signing vector");
        yes(CarPlayPairing.verify(key, new byte[0], expected), "RFC8032 verification vector");
        expected[0] ^= 1;
        yes(!CarPlayPairing.verify(key, new byte[0], expected), "Reject modified Ed25519 signature");
    }

    private static void tlv() throws Exception {
        byte[] large = random(700);
        Map<Integer, byte[]> decoded = CarPlayPairing.untlv(CarPlayPairing.tlv(6, new byte[] {1}, 3, large));
        yes(Arrays.equals(decoded.get(3), large), "TLV fragments combine");
        rejects(() -> CarPlayPairing.untlv(new byte[] {6, 2, 1}));
        rejects(() -> CarPlayPairing.untlv(new byte[] {6}));
        rejects(() -> CarPlayPairing.untlv(new byte[] {6, 1, 1, 6, 1, 2}));
        rejects(() -> CarPlayPairing.untlv(new byte[] {(byte) 255, 1, 0}));
    }

    private static void fullPairing() throws Exception {
        Server server = new Server();
        CarPlayPairing.Identity identity = CarPlayPairing.Identity.generate();
        CarPlayPairing.setup(server, identity, server.publicKey);
        yes(identity.receiverIdentifier().equals(server.identifier), "Persist receiver identifier");
        yes(Arrays.equals(identity.receiverKey(), server.publicKey), "Pin receiver key after verified setup");
        yes(server.controllers.containsKey(identity.identifier()), "Receiver stored controller key");
        CarPlayPairing.Keys keys = CarPlayPairing.verify(server, identity, server.publicKey);
        yes(Arrays.equals(keys.controlWrite, server.controlRead), "Controller write is receiver read");
        yes(Arrays.equals(keys.controlRead, server.controlWrite), "Controller read is receiver write");
        yes(Arrays.equals(keys.sharedSecret, server.pvShared), "X25519 shared secret agrees");
        yes(Arrays.equals(keys.eventsRead, CarPlayPairing.hkdf(server.pvShared, "Events-Salt", "Events-Write-Encryption-Key")), "Event server/read direction");
        CarPlayPairing.Identity restored = new CarPlayPairing.Identity(identity.identifier(), identity.seed(), identity.receiverIdentifier(), identity.receiverKey());
        CarPlayPairing.Keys reconnected = CarPlayPairing.verify(server, restored, null);
        yes(Arrays.equals(reconnected.controlWrite, server.controlRead), "Persisted identity verifies without new setup");
        byte[] changed = server.publicKey.clone(); changed[0] ^= 1;
        rejects(() -> CarPlayPairing.verify(server, restored, changed));
        yes(!Arrays.equals(keys.sharedSecret, reconnected.sharedSecret), "Fresh ephemeral key on reconnect");
    }

    private static void rejectsBadProofs() throws Exception {
        Server badSrp = new Server(); badSrp.badSrp = true;
        rejects(() -> CarPlayPairing.setup(badSrp, CarPlayPairing.Identity.generate(), null));
        Server badSetupSignature = new Server(); badSetupSignature.badSetupSignature = true;
        rejects(() -> CarPlayPairing.setup(badSetupSignature, CarPlayPairing.Identity.generate(), null));
        Server badVerify = new Server();
        CarPlayPairing.Identity identity = CarPlayPairing.Identity.generate();
        CarPlayPairing.setup(badVerify, identity, null);
        badVerify.badVerifySignature = true;
        rejects(() -> CarPlayPairing.verify(badVerify, identity, null));
        rejects(() -> CarPlayPairing.verify(new Server(), CarPlayPairing.Identity.generate(), null));
        Server wrongKey = new Server();
        rejects(() -> CarPlayPairing.setup(wrongKey, CarPlayPairing.Identity.generate(), random(32)));
        rejects(() -> CarPlayPairing.setup((path, body) -> CarPlayPairing.tlv(6, new byte[] {2}, 2, random(16), 3, new byte[384]), CarPlayPairing.Identity.generate(), null));
        rejects(() -> CarPlayPairing.setup((path, body) -> CarPlayPairing.tlv(6, new byte[] {4}), CarPlayPairing.Identity.generate(), null));
    }

    private static void records() throws Exception {
        byte[] read = random(32), write = random(32), plain = random(5000);
        CarPlayControlCipher phone = new CarPlayControlCipher(read, write), car = new CarPlayControlCipher(write, read);
        byte[] wire = phone.encrypt(plain);
        yes(wire.length == plain.length + 4 * 18, "Record fragments stay within1422-byte limit");
        yes(((wire[0] & 255) | ((wire[1] & 255) << 8)) == 1422, "LE16 fragment header");
        ByteArrayOutputStream decoded = new ByteArrayOutputStream();
        java.io.InputStream input = car.input(new ByteArrayInputStream(wire), null);
        byte[] scratch = new byte[211]; int count;
        while ((count = input.read(scratch)) >= 0) decoded.write(scratch, 0, count);
        yes(Arrays.equals(decoded.toByteArray(), plain), "Fragmented stream decrypts exactly");
        CarPlayControlCipher replayReader = new CarPlayControlCipher(write, read);
        byte[] first = Arrays.copyOfRange(wire, 2, 2 + 1422 + 16), header = Arrays.copyOf(wire, 2);
        replayReader.decryptRecord(header, first);
        rejects(() -> replayReader.decryptRecord(header, first));
        first[first.length - 1] ^= 1;
        rejects(() -> new CarPlayControlCipher(write, read).decryptRecord(header, first));
        header[0] ^= 1;
        rejects(() -> new CarPlayControlCipher(write, read).decryptRecord(header, first));
        byte[] response = random(1500);
        byte[] responseWire = car.encrypt(response);
        ByteArrayOutputStream responsePlain = new ByteArrayOutputStream();
        input = phone.input(new ByteArrayInputStream(responseWire), null);
        while ((count = input.read(scratch)) >= 0) responsePlain.write(scratch, 0, count);
        yes(Arrays.equals(responsePlain.toByteArray(), response), "Directions maintain independent counters");
    }

    private static void video() throws Exception {
        byte[] shared = random(32), key = CarPlayPairing.hkdf(shared, "DataStream-Salt123", "DataStream-Output-Encryption-Key");
        CarPlayPairedVideoPacket video = new CarPlayPairedVideoPacket(123, shared);
        byte[] au = hex("0000000165888400000001419a"), packet = video.frame(au, 0x1234567890abcdefL);
        byte[] header = Arrays.copyOf(packet, 128), sealed = Arrays.copyOfRange(packet, 128, packet.length);
        yes(ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt() == sealed.length, "Paired body size includes AEAD tag");
        byte[] plain = CarPlayPairing.open(key, CarPlayPairing.nonce(0), sealed, header);
        yes(Arrays.equals(plain, CarPlayVideoPacket.accessUnitToAvcc(au)), "Paired AVCC payload decrypts");
        header[8] ^= 1;
        rejects(() -> CarPlayPairing.open(key, CarPlayPairing.nonce(0), sealed, header));
        byte[] second = video.frame(au, 0x23456789L);
        yes(Arrays.equals(CarPlayPairing.open(key, CarPlayPairing.nonce(1), Arrays.copyOfRange(second, 128, second.length), Arrays.copyOf(second, 128)), plain), "Video counters advance between frames");
    }

    private static void prefetchedUpgrade() throws Exception {
        byte[] read = random(32), write = random(32);
        byte[] finalPlainReply = utf8("RTSP/1.0 200 OK\r\nCSeq: 4\r\nContent-Length: 0\r\n\r\n");
        byte[] encryptedReply = new CarPlayControlCipher(write, read).encrypt(utf8(
                "RTSP/1.0 200 OK\r\nCSeq: 5\r\nContent-Length: 3\r\n\r\nabc"));
        BufferedInputStream prefetched = new BufferedInputStream(new ByteArrayInputStream(concat(finalPlainReply, encryptedReply)));
        yes(RtspConnection.readMessage(prefetched).headers.get("cseq").equals("4"), "Final plaintext pairing reply parsed");
        java.io.InputStream upgraded = new BufferedInputStream(new CarPlayControlCipher(read, write).input(prefetched, null));
        RtspConnection.Message reply = RtspConnection.readMessage(upgraded);
        yes(reply.headers.get("cseq").equals("5") && Arrays.equals(reply.body, utf8("abc")), "Buffered encrypted bytes survive transport upgrade");
    }

    /** Server uses the receiver side of the equations and independently checks the controller. */
    private static final class Server implements CarPlayPairing.Transport {
        final byte[] seed = random(32);
        final byte[] publicKey = new Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().getEncoded();
        final String identifier = "receiver-fixture";
        final Map<String, byte[]> controllers = new HashMap<>();
        byte[] salt, key, publicB, pvShared, pvKey, pvPublic, controllerEphemeral, controlRead, controlWrite;
        BigInteger verifier, privateB;
        boolean badSrp, badSetupSignature, badVerifySignature;
        @Override public byte[] exchange(String path, byte[] body) throws IOException {
            Map<Integer, byte[]> fields = CarPlayPairing.untlv(body);
            int state = fields.get(6)[0] & 255;
            if (path.equals("/pair-setup")) {
                if (state == 1) return setup2();
                if (state == 3) return setup4(fields);
                if (state == 5) return setup6(fields);
            }
            if (path.equals("/pair-verify")) {
                if (state == 1) return verify2(fields);
                if (state == 3) return verify4(fields);
            }
            throw new IOException("Unexpected pairing test message");
        }
        private byte[] setup2() throws IOException {
            salt = random(16);
            BigInteger x = positive(hash(salt, hash(utf8("Pair-Setup:3939"))));
            verifier = CarPlayPairing.Srp.G.modPow(x, CarPlayPairing.Srp.N);
            privateB = positive(random(32));
            BigInteger b = CarPlayPairing.Srp.K.multiply(verifier).add(CarPlayPairing.Srp.G.modPow(privateB, CarPlayPairing.Srp.N)).mod(CarPlayPairing.Srp.N);
            publicB = pad(b);
            return CarPlayPairing.tlv(6, new byte[] {2}, 2, salt, 3, publicB);
        }
        private byte[] setup4(Map<Integer, byte[]> fields) throws IOException {
            byte[] a = fields.get(3), proof = fields.get(4);
            BigInteger publicA = positive(a);
            if (publicA.mod(CarPlayPairing.Srp.N).signum() == 0) throw new IOException("Invalid client A");
            BigInteger u = positive(hash(pad(publicA), publicB));
            BigInteger shared = publicA.multiply(verifier.modPow(u, CarPlayPairing.Srp.N)).mod(CarPlayPairing.Srp.N).modPow(privateB, CarPlayPairing.Srp.N);
            key = hash(raw(shared));
            byte[] xor = hash(raw(CarPlayPairing.Srp.N)), hg = hash(raw(CarPlayPairing.Srp.G));
            for (int n = 0; n < xor.length; n++) xor[n] ^= hg[n];
            byte[] expected = hash(xor, hash(utf8("Pair-Setup")), salt, pad(publicA), publicB, key);
            if (!MessageDigest.isEqual(expected, proof)) throw new IOException("Client SRP proof rejected by fixture");
            byte[] serverProof = hash(pad(publicA), proof, key);
            if (badSrp) serverProof[0] ^= 1;
            return CarPlayPairing.tlv(6, new byte[] {4}, 4, serverProof);
        }
        private byte[] setup6(Map<Integer, byte[]> fields) throws IOException {
            byte[] encryption = CarPlayPairing.hkdf(key, "Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info");
            Map<Integer, byte[]> inner = CarPlayPairing.untlv(CarPlayPairing.open(encryption, CarPlayPairing.nonceLabel("PS-Msg05"), fields.get(5), new byte[0]));
            byte[] signKey = CarPlayPairing.hkdf(key, "Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info");
            if (!CarPlayPairing.verify(inner.get(3), concat(signKey, inner.get(1), inner.get(3)), inner.get(10))) throw new IOException("Client setup signature rejected");
            controllers.put(new String(inner.get(1), StandardCharsets.UTF_8), inner.get(3));
            byte[] accessory = CarPlayPairing.hkdf(key, "Pair-Setup-Accessory-Sign-Salt", "Pair-Setup-Accessory-Sign-Info");
            byte[] id = utf8(identifier), signature = CarPlayPairing.sign(seed, concat(accessory, id, publicKey));
            if (badSetupSignature) signature[0] ^= 1;
            byte[] envelope = CarPlayPairing.tlv(1, id, 3, publicKey, 10, signature);
            return CarPlayPairing.tlv(6, new byte[] {6}, 5, CarPlayPairing.seal(encryption, CarPlayPairing.nonceLabel("PS-Msg06"), envelope, new byte[0]));
        }
        private byte[] verify2(Map<Integer, byte[]> fields) throws IOException {
            controllerEphemeral = fields.get(3);
            X25519PrivateKeyParameters ephemeral = new X25519PrivateKeyParameters(RANDOM);
            pvPublic = ephemeral.generatePublicKey().getEncoded(); pvShared = new byte[32];
            ephemeral.generateSecret(new X25519PublicKeyParameters(controllerEphemeral, 0), pvShared, 0);
            pvKey = CarPlayPairing.hkdf(pvShared, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info");
            byte[] id = utf8(identifier), signature = CarPlayPairing.sign(seed, concat(pvPublic, id, controllerEphemeral));
            if (badVerifySignature) signature[0] ^= 1;
            byte[] envelope = CarPlayPairing.tlv(1, id, 10, signature);
            return CarPlayPairing.tlv(6, new byte[] {2}, 3, pvPublic, 5, CarPlayPairing.seal(pvKey, CarPlayPairing.nonceLabel("PV-Msg02"), envelope, new byte[0]));
        }
        private byte[] verify4(Map<Integer, byte[]> fields) throws IOException {
            Map<Integer, byte[]> inner = CarPlayPairing.untlv(CarPlayPairing.open(pvKey, CarPlayPairing.nonceLabel("PV-Msg03"), fields.get(5), new byte[0]));
            byte[] key = controllers.get(new String(inner.get(1), StandardCharsets.UTF_8));
            if (!CarPlayPairing.verify(key, concat(controllerEphemeral, inner.get(1), pvPublic), inner.get(10))) throw new IOException("Client verify signature rejected");
            controlRead = CarPlayPairing.hkdf(pvShared, "Control-Salt", "Control-Write-Encryption-Key");
            controlWrite = CarPlayPairing.hkdf(pvShared, "Control-Salt", "Control-Read-Encryption-Key");
            return CarPlayPairing.tlv(6, new byte[] {4});
        }
    }

    private interface Throws { void run() throws Exception; }
    private static void rejects(Throws call) throws Exception {
        try { call.run(); throw new AssertionError("Invalid pairing/crypto message accepted"); }
        catch (IOException expected) { checks++; }
    }
    private static void yes(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); checks++; }
    private static byte[] random(int size) { byte[] result = new byte[size]; RANDOM.nextBytes(result); return result; }
    private static byte[] utf8(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static byte[] hash(byte[]... parts) { return CarPlayPairing.hash(parts); }
    private static byte[] concat(byte[]... parts) { return CarPlayPairing.concat(parts); }
    private static BigInteger positive(byte[] bytes) { return new BigInteger(1, bytes); }
    private static byte[] raw(BigInteger number) { byte[] value = number.toByteArray(); return value.length > 1 && value[0] == 0 ? Arrays.copyOfRange(value, 1, value.length) : value; }
    private static byte[] pad(BigInteger number) { byte[] raw = raw(number), result = new byte[384]; System.arraycopy(raw, 0, result, result.length - raw.length, raw.length); return result; }
    private static byte[] hex(String value) { byte[] result = new byte[value.length() / 2]; for (int n = 0; n < result.length; n++) result[n] = (byte) Integer.parseInt(value.substring(n * 2, n * 2 + 2), 16); return result; }
}
