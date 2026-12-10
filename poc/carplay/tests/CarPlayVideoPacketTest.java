/* SPDX-License-Identifier: GPL-3.0-only
 * Tests/golden values adapted from OrangeCar revision
 * 31a4625c6e6e8d7de2cc5a53d4ec28b437dfcbdd,
 * carplay/src/airplay/carplay_session.rs and carplay/src/stream/crypto.rs.
 */
import app.gearslip.carplay.CarPlayVideoPacket;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public final class CarPlayVideoPacketTest {
    private static int checks;
    private static final byte[] SPS = hex("6742c01f1122");
    private static final byte[] PPS = hex("68ce3c");
    private static final byte[] CONFIG = concat(hex("00000001"), SPS, hex("000001"), PPS);

    public static void main(String[] args) throws Exception {
        keyGolden();
        configuration();
        frames();
        keepalive();
        continuousCipher();
        rejects();
        System.out.println("CarPlay video packet checks passed: " + checks);
    }

    private static void keyGolden() throws Exception {
        // The zero master key is explicit and only models LEGACY_NO_PAIRING.
        same(CarPlayVideoPacket.deriveStreamKey(new byte[16], 0),
                hex("51376cf5cf85231963cec9ba9f4806b6"), "Source legacy key golden");
        same(CarPlayVideoPacket.deriveStreamIv(new byte[16], 0),
                hex("025641101bed4a53c861a33a234074e2"), "Source legacy IV golden");
        byte[] key = new byte[16]; Arrays.fill(key, (byte) 7);
        long id = 0x1122334455667788L;
        byte[] expected = sha512Prefix("AirPlayStreamKey1234605616436508552", key);
        same(CarPlayVideoPacket.deriveStreamKey(key, id), expected, "Advertised stream ID in derivation");
        yes(!Arrays.equals(expected, CarPlayVideoPacket.deriveStreamKey(key, 0)), "ID materially changes key");
        same(CarPlayVideoPacket.deriveStreamIv(key, -1),
                sha512Prefix("AirPlayStreamIV18446744073709551615", key), "Unsigned 64-bit ID text");
        yes(key[0] == 7 && key[15] == 7, "Master key input remains unchanged");
    }

    private static void configuration() {
        byte[] expected = hex("0142c01fffe100066742c01f112201000368ce3c");
        same(CarPlayVideoPacket.avcC(CONFIG), expected, "Source minimal avcC golden");
        same(CarPlayVideoPacket.avcC(concat(hex("000001"), PPS, hex("00000001"), SPS)),
                expected, "Configuration is ordered SPS then PPS");
        byte[] packet = new CarPlayVideoPacket(0, new byte[16], true).configuration(CONFIG, 800, 480);
        ByteBuffer header = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
        yes(packet.length == 128 + expected.length, "Configuration exact packet length");
        yes(header.getInt(0) == expected.length, "Configuration payload length LE32");
        yes(packet[4] == 1 && packet[6] == 4, "Source config opcode and encrypted-session bit");
        yes(header.getFloat(16) == 800f && header.getFloat(20) == 480f, "Dimensions LE float32");
        yes(header.getLong(8) == 0, "Config timestamp is zero");
        for (int at = 0; at < 128; at++) {
            boolean used = at < 4 || at == 4 || at == 6 || (at >= 16 && at < 24);
            if (!used) yes(packet[at] == 0, "Unused config header byte " + at);
        }
        same(Arrays.copyOfRange(packet, 128, packet.length), expected, "Config payload remains plaintext");
        byte[] clear = new CarPlayVideoPacket(0, new byte[16], false).configuration(CONFIG, 800, 480);
        yes(clear[6] == 0, "Configuration flag is an explicit caller choice");
    }

    private static void frames() throws Exception {
        byte[] annexB = hex("000000016501020000014103");
        byte[] expected = hex("00000003650102000000024103");
        same(CarPlayVideoPacket.accessUnitToAvcc(annexB), expected, "Each NAL receives its own BE32 length");
        long timestamp = 0x1122334455667788L;
        byte[] packet = new CarPlayVideoPacket(0, new byte[16], true).frame(annexB, timestamp);
        ByteBuffer header = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
        yes(header.getInt(0) == expected.length && packet[4] == 0, "Frame header length/opcode");
        yes(header.getLong(8) == timestamp, "Caller timestamp LE64");
        yes(packet[6] == 0, "Encrypted bit is absent from individual frame header");
        same(decrypt(Arrays.copyOfRange(packet, 128, packet.length), 0, new byte[16]), expected,
                "Ciphertext decrypts via independent JCE CTR mode");
        yes(!Arrays.equals(Arrays.copyOfRange(packet, 128, packet.length), expected), "Frame is actually encrypted");
    }

    private static void keepalive() {
        CarPlayVideoPacket wire = new CarPlayVideoPacket(19, new byte[16], true);
        byte[] bare = wire.keepAlive(false);
        yes(bare.length == 128 && bare[4] == 2, "Bare keepalive opcode and length");
        for (int at = 0; at < bare.length; at++) if (at != 4) yes(bare[at] == 0, "Bare keepalive zero byte " + at);
        byte[] stats = wire.keepAlive(true);
        ByteBuffer header = ByteBuffer.wrap(stats).order(ByteOrder.LITTLE_ENDIAN);
        yes(stats.length == 170 && stats[4] == 5 && header.getInt(0) == 42, "Stats keepalive length and opcode");
        yes(header.getFloat(120) == 0f && header.getFloat(124) == 42f, "Stats body length in second float");
        same(Arrays.copyOfRange(stats, 128, stats.length),
                hex("62706c6973743030d0080000000000000101000000000000000100000000000000000000000000000009"),
                "Source canonical empty plist golden");
    }

    private static void continuousCipher() throws Exception {
        byte[] master = new byte[16]; Arrays.fill(master, (byte) 0x19);
        long id = 456789;
        CarPlayVideoPacket wire = new CarPlayVideoPacket(id, master, true);
        ByteArrayOutputStream plain = new ByteArrayOutputStream(), encrypted = new ByteArrayOutputStream();
        // The tiny middle frames consume only part of the cached CTR block.
        for (int size : new int[] {17, 1, 2, 3, 1, 64, 5, 100}) {
            byte[] nal = new byte[size]; Arrays.fill(nal, (byte) 0x55); nal[0] = 0x65;
            byte[] au = concat(hex("00000001"), nal);
            byte[] packet = wire.frame(au, size);
            byte[] payload = CarPlayVideoPacket.accessUnitToAvcc(au);
            plain.write(payload, 0, payload.length);
            encrypted.write(packet, 128, packet.length - 128);
            wire.keepAlive(false);
            wire.keepAlive(true);
            wire.configuration(CONFIG, 800, 480);
        }
        same(decrypt(encrypted.toByteArray(), id, master), plain.toByteArray(),
                "Continuous CTR survives partial blocks/configs/keepalives");
        CarPlayVideoPacket restarted = new CarPlayVideoPacket(id, master, true);
        byte[] first = concat(hex("00000001"), new byte[] {0x65, 0x55, 0x55});
        same(restarted.frame(first, 0), new CarPlayVideoPacket(id, master, true).frame(first, 0),
                "A fresh instance resets the stream cipher");
    }

    private static void rejects() {
        rejects(() -> new CarPlayVideoPacket(0, null, true), "No implicit master key");
        rejects(() -> new CarPlayVideoPacket(0, new byte[15], true), "Master key length");
        rejects(() -> CarPlayVideoPacket.avcC(hex("0000016742c0")), "Short/incomplete SPS");
        rejects(() -> CarPlayVideoPacket.avcC(concat(CONFIG, hex("00000165aa"))), "No VCL in config");
        rejects(() -> CarPlayVideoPacket.avcC(concat(CONFIG, hex("00000168ce3c"))), "Multiple PPS rejected");
        rejects(() -> CarPlayVideoPacket.accessUnitToAvcc(hex("650102")), "No missing start code");
        rejects(() -> CarPlayVideoPacket.accessUnitToAvcc(hex("000001")), "No empty NAL");
        rejects(() -> CarPlayVideoPacket.accessUnitToAvcc(hex("000001e511")), "No forbidden NAL bit");
        rejects(() -> CarPlayVideoPacket.accessUnitToAvcc(new byte[CarPlayVideoPacket.MAX_PAYLOAD + 1]), "Payload bound");
        byte[] sps = new byte[65536]; Arrays.fill(sps, (byte) 0x55); sps[0] = 0x67;
        rejects(() -> CarPlayVideoPacket.avcC(concat(hex("000001"), sps, hex("000001"), PPS)), "SPS BE16 overflow");
        rejects(() -> new CarPlayVideoPacket(0, new byte[16], true).configuration(CONFIG, 0, 480), "Dimension lower bound");
        rejects(() -> new CarPlayVideoPacket(0, new byte[16], true).configuration(CONFIG, 40000, 480), "Dimension upper bound");
    }

    private static byte[] decrypt(byte[] ciphertext, long id, byte[] master) throws Exception {
        Cipher ctr = Cipher.getInstance("AES/CTR/NoPadding");
        ctr.init(Cipher.DECRYPT_MODE, new SecretKeySpec(CarPlayVideoPacket.deriveStreamKey(master, id), "AES"),
                new IvParameterSpec(CarPlayVideoPacket.deriveStreamIv(master, id)));
        return ctr.doFinal(ciphertext);
    }

    private static byte[] sha512Prefix(String prefix, byte[] key) throws Exception {
        MessageDigest sha512 = MessageDigest.getInstance("SHA-512");
        sha512.update(prefix.getBytes(StandardCharsets.UTF_8)); sha512.update(key);
        return Arrays.copyOf(sha512.digest(), 16);
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part, 0, part.length);
        return out.toByteArray();
    }
    private static byte[] hex(String value) {
        byte[] data = new byte[value.length() / 2];
        for (int at = 0; at < data.length; at++) data[at] = (byte) Integer.parseInt(value.substring(at * 2, at * 2 + 2), 16);
        return data;
    }
    private static void same(byte[] actual, byte[] expected, String name) { yes(Arrays.equals(actual, expected), name); }
    private static void yes(boolean condition, String name) { if (!condition) throw new AssertionError(name); checks++; }
    private static void rejects(Runnable action, String name) {
        try { action.run(); } catch (IllegalArgumentException expected) { checks++; return; }
        throw new AssertionError(name + " was accepted");
    }
}
