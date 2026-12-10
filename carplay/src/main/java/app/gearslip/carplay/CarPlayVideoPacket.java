/* SPDX-License-Identifier: GPL-3.0-only
 * Adapted from OrangeCar by its contributors, revision
 * 31a4625c6e6e8d7de2cc5a53d4ec28b437dfcbdd:
 * https://github.com/sbuysse/orangecar
 * carplay/src/airplay/carplay_session.rs (headers, avcC, keepalive)
 * carplay/src/stream/crypto.rs (SHA-512 labels and continuous AES-128-CTR).
 * These files and the source's GPL-3 license are retained in the offline build
 * reference tree. This adaptation contains no firmware code or vendor runtime.
 */
package app.gearslip.carplay;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * Screen packetizer for the explicit LEGACY_NO_PAIRING profile described by
 * the pinned OrangeCar source. This class does not negotiate authentication,
 * select a profile, create a session key, or support HAP/ChaCha sessions.
 *
 * A caller must provide the 16-byte master key and the advertised stream ID.
 * Supplying sixteen zero bytes is only appropriate when the caller explicitly
 * selected the legacy no-pairing session; it is not a general CarPlay key.
 *
 * The encryptedConfigFlag argument makes configuration byte 6 an explicit
 * caller choice. Frame timestamps are also supplied by the caller. Header
 * compatibility does not establish compatibility with every receiver's
 * authentication or session-key derivation.
 */
public final class CarPlayVideoPacket {
    public static final String PROFILE = "LEGACY_NO_PAIRING";
    public static final int HEADER_LENGTH = 128;
    public static final int MAX_PAYLOAD = 4 * 1024 * 1024;
    private static final int MAX_NALS_PER_PACKET = 1024;
    private static final byte[] STATS_BODY = hex(
            "62706c6973743030d0080000000000000101000000000000000100000000000000000000000000000009");

    private final boolean encryptedConfigFlag;
    private final Cipher aes;
    private final byte[] counter;
    private byte[] keystream = new byte[16];
    private int keystreamAt = 16;
    private boolean exhausted;

    /** One instance belongs to one stream; recreate it when stream ID/key/session changes. */
    public CarPlayVideoPacket(long streamConnectionId, byte[] masterKey, boolean encryptedConfigFlag) {
        this.encryptedConfigFlag = encryptedConfigFlag;
        byte[] key = deriveStreamKey(masterKey, streamConnectionId);
        counter = deriveStreamIv(masterKey, streamConnectionId);
        try {
            // ECB is only the AES block primitive here. The explicit counter and
            // cached keystream below implement CTR and retain every partial byte.
            aes = Cipher.getInstance("AES/ECB/NoPadding");
            aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("AES-128 unavailable", error);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /** Plaintext avcC configuration. It never consumes the frame cipher's keystream. */
    public synchronized byte[] configuration(byte[] annexBConfig, int width, int height) {
        if (width <= 0 || height <= 0 || width > 32767 || height > 32767) {
            throw new IllegalArgumentException("Invalid screen dimensions");
        }
        byte[] body = avcC(annexBConfig);
        ByteBuffer packet = packet(body.length, 1);
        packet.put(6, (byte) (encryptedConfigFlag ? 4 : 0));
        packet.putFloat(16, (float) width);
        packet.putFloat(20, (float) height);
        packet.position(HEADER_LENGTH);
        packet.put(body);
        return packet.array();
    }

    /** One complete access unit. Each NAL gets its own BE32 length before continuous CTR. */
    public synchronized byte[] frame(byte[] annexBAccessUnit, long ntpTimestamp) {
        byte[] plain = accessUnitToAvcc(annexBAccessUnit);
        ByteBuffer packet = packet(plain.length, 0);
        packet.putLong(8, ntpTimestamp);
        packet.position(HEADER_LENGTH);
        packet.put(encrypt(plain));
        return packet.array();
    }

    /** Opcode 2, or opcode 5 with the source's canonical empty-dictionary statistics body. */
    public synchronized byte[] keepAlive(boolean statsAsBody) {
        if (!statsAsBody) return packet(0, 2).array();
        ByteBuffer packet = packet(STATS_BODY.length, 5);
        packet.putFloat(124, (float) STATS_BODY.length);
        packet.position(HEADER_LENGTH);
        packet.put(STATS_BODY);
        return packet.array();
    }

    /** Minimal ISO/IEC 14496-15 record containing exactly one SPS followed by one PPS. */
    public static byte[] avcC(byte[] annexBConfig) {
        byte[] sps = null, pps = null;
        for (byte[] unit : splitAnnexB(annexBConfig)) {
            int type = unit[0] & 31;
            if (type == 7 && sps == null) sps = unit;
            else if (type == 8 && pps == null) pps = unit;
            else throw new IllegalArgumentException("Configuration must contain one SPS and one PPS only");
        }
        if (sps == null || sps.length < 4 || pps == null
                || sps.length > 65535 || pps.length > 65535) {
            throw new IllegalArgumentException("Missing or invalid SPS/PPS");
        }
        ByteBuffer record = ByteBuffer.allocate(11 + sps.length + pps.length).order(ByteOrder.BIG_ENDIAN);
        record.put((byte) 1).put(sps[1]).put(sps[2]).put(sps[3]);
        record.put((byte) 0xff).put((byte) 0xe1);
        record.putShort((short) sps.length).put(sps);
        record.put((byte) 1).putShort((short) pps.length).put(pps);
        return record.array();
    }

    public static byte[] accessUnitToAvcc(byte[] annexBAccessUnit) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (byte[] unit : splitAnnexB(annexBAccessUnit)) {
            if (body.size() > MAX_PAYLOAD - 4 - unit.length) {
                throw new IllegalArgumentException("AVCC access unit exceeds payload bound");
            }
            body.write(unit.length >>> 24);
            body.write(unit.length >>> 16);
            body.write(unit.length >>> 8);
            body.write(unit.length);
            body.write(unit, 0, unit.length);
        }
        return body.toByteArray();
    }

    public static byte[] deriveStreamKey(byte[] masterKey, long streamConnectionId) {
        return derive("AirPlayStreamKey", masterKey, streamConnectionId);
    }

    public static byte[] deriveStreamIv(byte[] masterKey, long streamConnectionId) {
        return derive("AirPlayStreamIV", masterKey, streamConnectionId);
    }

    private static byte[] derive(String label, byte[] masterKey, long streamConnectionId) {
        if (masterKey == null || masterKey.length != 16) {
            throw new IllegalArgumentException("Explicit 16-byte session master key required");
        }
        try {
            MessageDigest sha512 = MessageDigest.getInstance("SHA-512");
            sha512.update((label + Long.toUnsignedString(streamConnectionId)).getBytes(StandardCharsets.UTF_8));
            sha512.update(masterKey);
            return Arrays.copyOf(sha512.digest(), 16);
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("SHA-512 unavailable", error);
        }
    }

    private byte[] encrypt(byte[] plain) {
        byte[] ciphertext = new byte[plain.length];
        for (int at = 0; at < plain.length; at++) {
            if (keystreamAt == 16) {
                if (exhausted) throw new IllegalStateException("AES counter exhausted; start a new session");
                try {
                    keystream = aes.doFinal(counter);
                } catch (GeneralSecurityException error) {
                    throw new IllegalStateException("AES block encryption failed", error);
                }
                for (int n = 15; n >= 0; n--) {
                    counter[n]++;
                    if (counter[n] != 0) break;
                    if (n == 0) exhausted = true;
                }
                keystreamAt = 0;
            }
            ciphertext[at] = (byte) (plain[at] ^ keystream[keystreamAt++]);
        }
        return ciphertext;
    }

    private static ByteBuffer packet(int size, int opcode) {
        if (size < 0 || size > MAX_PAYLOAD) throw new IllegalArgumentException("Invalid screen payload length");
        // The pinned sender initializes unused header bytes to zero.
        ByteBuffer packet = ByteBuffer.allocate(HEADER_LENGTH + size).order(ByteOrder.LITTLE_ENDIAN);
        packet.putInt(0, size);
        packet.put(4, (byte) opcode);
        return packet;
    }

    private static List<byte[]> splitAnnexB(byte[] input) {
        if (input == null || input.length == 0 || input.length > MAX_PAYLOAD || startCode(input, 0) == 0) {
            throw new IllegalArgumentException("A complete bounded Annex-B access unit is required");
        }
        List<byte[]> units = new ArrayList<>();
        int at = 0;
        while (at < input.length) {
            int prefix = startCode(input, at);
            if (prefix == 0) throw new IllegalArgumentException("Invalid Annex-B boundary");
            int begin = at + prefix, end = begin;
            while (end < input.length && startCode(input, end) == 0) end++;
            // The source's packetizer preserves NAL payload bytes as supplied.
            // The caller's encoder/Annex-B normalizer owns trailing_zero_8bits.
            if (begin == end || (input[begin] & 128) != 0 || (input[begin] & 31) == 0
                    || (input[begin] & 31) > 23) {
                throw new IllegalArgumentException("Empty or invalid H.264 NAL");
            }
            units.add(Arrays.copyOfRange(input, begin, end));
            if (units.size() > MAX_NALS_PER_PACKET) {
                throw new IllegalArgumentException("Access unit exceeds PoC NAL-count bound");
            }
            at = end;
        }
        return units;
    }

    private static int startCode(byte[] data, int at) {
        if (at + 2 >= data.length || data[at] != 0 || data[at + 1] != 0) return 0;
        if (data[at + 2] == 1) return 3;
        return at + 3 < data.length && data[at + 2] == 0 && data[at + 3] == 1 ? 4 : 0;
    }

    private static byte[] hex(String value) {
        byte[] bytes = new byte[value.length() / 2];
        for (int at = 0; at < bytes.length; at++) {
            bytes[at] = (byte) Integer.parseInt(value.substring(at * 2, at * 2 + 2), 16);
        }
        return bytes;
    }
}
