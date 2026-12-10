/* SPDX-License-Identifier: GPL-3.0-only
 * Java adaptation of DroidCar (ezn24/DroidCar), revision
 * 1325ea70bff4a7027f425f157414e92d09fa63e6, iap2/Iap2LinkPacket.kt
 * and iap2/Iap2Csm.kt. See poc/carplay/third_party/NOTICE.md for provenance.
 */
package app.gearslip.carplay;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Bounded codecs for the symmetric iAP2 link and its control-session messages. */
public final class Iap2Packet {
    public static final byte[] MARKER = {(byte) 0xff, 0x55, 2, 0, (byte) 0xee, 0x10};
    public static final int SYN = 0x80, ACK = 0x40, EAK = 0x20, RST = 0x10;
    public static final int MAX_LENGTH = 65535;
    public final int control, sequence, acknowledgement, session;
    /** null is a header-only ACK; an empty array has an explicit payload checksum. */
    public final byte[] payload;

    public Iap2Packet(int control, int sequence, int acknowledgement, int session, byte[] payload) {
        for (int value : new int[] {control, sequence, acknowledgement, session}) {
            if (value < 0 || value > 255) throw new IllegalArgumentException("Link field outside u8");
        }
        if (payload != null && payload.length > MAX_LENGTH - 10) throw new IllegalArgumentException("Link payload too long");
        this.control = control; this.sequence = sequence;
        this.acknowledgement = acknowledgement; this.session = session;
        this.payload = payload == null ? null : payload.clone();
    }

    public byte[] encode() {
        byte[] packet = new byte[9 + (payload == null ? 0 : payload.length + 1)];
        packet[0] = (byte) 0xff; packet[1] = 0x5a;
        put16(packet, 2, packet.length);
        packet[4] = (byte) control; packet[5] = (byte) sequence;
        packet[6] = (byte) acknowledgement; packet[7] = (byte) session;
        packet[8] = (byte) checksum(packet, 0, 8);
        if (payload != null) {
            System.arraycopy(payload, 0, packet, 9, payload.length);
            packet[packet.length - 1] = (byte) checksum(payload, 0, payload.length);
        }
        return packet;
    }

    public static Iap2Packet decode(byte[] bytes) {
        if (bytes == null || bytes.length < 9 || bytes.length > MAX_LENGTH || bytes[0] != (byte) 0xff
                || bytes[1] != 0x5a || get16(bytes, 2) != bytes.length || checksum(bytes, 0, 9) != 0
                || (bytes.length > 9 && checksum(bytes, 9, bytes.length) != 0)) {
            throw new IllegalArgumentException("Invalid iAP2 frame/checksum");
        }
        return new Iap2Packet(bytes[4] & 255, bytes[5] & 255, bytes[6] & 255, bytes[7] & 255,
                bytes.length == 9 ? null : Arrays.copyOfRange(bytes, 9, bytes.length - 1));
    }

    public static int checksum(byte[] bytes, int begin, int end) {
        int sum = 0;
        for (int at = begin; at < end; at++) sum += bytes[at] & 255;
        return (-sum) & 255;
    }

    public static final class Event {
        public final Iap2Packet packet;
        public final boolean marker;
        Event(Iap2Packet packet, boolean marker) { this.packet = packet; this.marker = marker; }
    }

    /** Incremental link parser. It resynchronizes on checksummed headers and preserves split markers. */
    public static final class Decoder {
        private byte[] pending = new byte[0];
        public List<Event> feed(byte[] chunk) {
            pending = append(pending, chunk);
            List<Event> events = new ArrayList<>();
            int at = 0;
            while (at < pending.length) {
                int available = pending.length - at;
                if (pending[at] != (byte) 0xff) { at++; continue; }
                if (available < 2) break;
                if (pending[at + 1] == 0x55) {
                    int count = Math.min(available, MARKER.length);
                    boolean prefix = true;
                    for (int n = 0; n < count; n++) if (pending[at + n] != MARKER[n]) prefix = false;
                    if (prefix && available < MARKER.length) break;
                    if (prefix) { events.add(new Event(null, true)); at += MARKER.length; continue; }
                }
                if (pending[at + 1] != 0x5a) { at++; continue; }
                if (available < 9) break;
                int length = get16(pending, at + 2);
                if (length < 9 || checksum(pending, at, at + 9) != 0) { at++; continue; }
                if (available < length) break;
                try {
                    events.add(new Event(decode(Arrays.copyOfRange(pending, at, at + length)), false));
                    at += length;
                } catch (IllegalArgumentException badChecksum) { at++; }
                if (events.size() > 1024) throw new IllegalArgumentException("Too many link events in one read");
            }
            pending = Arrays.copyOfRange(pending, at, pending.length);
            return events;
        }
    }

    public static final class Message {
        public final int id;
        public final byte[] body;
        public Message(int id, byte[] body) { this.id = id; this.body = body.clone(); }
    }

    public static byte[] message(int id, byte[] body) {
        if (id < 0 || id > 65535 || body == null || body.length > MAX_LENGTH - 6) {
            throw new IllegalArgumentException("Invalid control message size/id");
        }
        byte[] frame = new byte[6 + body.length];
        put16(frame, 0, 0x4040); put16(frame, 2, frame.length); put16(frame, 4, id);
        System.arraycopy(body, 0, frame, 6, body.length);
        return frame;
    }

    public static final class CsmDecoder {
        private byte[] pending = new byte[0];
        public List<Message> feed(byte[] chunk) {
            pending = append(pending, chunk);
            List<Message> messages = new ArrayList<>();
            int at = 0;
            while (at + 1 < pending.length) {
                if (pending[at] != 0x40 || pending[at + 1] != 0x40) { at++; continue; }
                if (pending.length - at < 6) break;
                int length = get16(pending, at + 2);
                if (length < 6) { at++; continue; }
                if (pending.length - at < length) break;
                messages.add(new Message(get16(pending, at + 4), Arrays.copyOfRange(pending, at + 6, at + length)));
                at += length;
                if (messages.size() > 1024) throw new IllegalArgumentException("Too many control messages");
            }
            pending = Arrays.copyOfRange(pending, at, pending.length);
            return messages;
        }
    }

    public static final class Param {
        public final int id;
        public final byte[] value;
        Param(int id, byte[] value) { this.id = id; this.value = value; }
        public String text() { return stringValue(value); }
    }

    public static List<Param> parameters(byte[] body) {
        if (body == null || body.length > MAX_LENGTH) throw new IllegalArgumentException("Invalid parameter body");
        List<Param> params = new ArrayList<>();
        for (int at = 0; at < body.length;) {
            if (body.length - at < 4) throw new IllegalArgumentException("Truncated parameter header");
            int size = get16(body, at);
            if (size < 4 || size > body.length - at) throw new IllegalArgumentException("Invalid parameter length");
            params.add(new Param(get16(body, at + 2), Arrays.copyOfRange(body, at + 4, at + size)));
            at += size;
            if (params.size() > 1024) throw new IllegalArgumentException("Too many parameters");
        }
        return params;
    }

    public static Param find(List<Param> parameters, int id) {
        for (Param parameter : parameters) if (parameter.id == id) return parameter;
        return null;
    }

    public static byte[] param(int id, byte[] value) {
        if (id < 0 || id > 65535 || value == null || value.length > MAX_LENGTH - 4) {
            throw new IllegalArgumentException("Invalid parameter size/id");
        }
        byte[] out = new byte[value.length + 4]; put16(out, 0, out.length); put16(out, 2, id);
        System.arraycopy(value, 0, out, 4, value.length); return out;
    }
    public static byte[] u8(int id, int value) {
        if (value < 0 || value > 255) throw new IllegalArgumentException("u8 out of range");
        return param(id, new byte[] {(byte) value});
    }
    public static byte[] u16(int id, int value) {
        if (value < 0 || value > 65535) throw new IllegalArgumentException("u16 out of range");
        byte[] out = new byte[2]; put16(out, 0, value); return param(id, out);
    }
    public static byte[] text(int id, String text) {
        if (text == null || text.indexOf(0) >= 0) throw new IllegalArgumentException("Invalid NUL-terminated string");
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8); return param(id, Arrays.copyOf(bytes, bytes.length + 1));
    }
    public static byte[] group(int id, byte[]... children) { return param(id, concat(children)); }
    public static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            if (part.length > MAX_LENGTH - out.size()) throw new IllegalArgumentException("Combined body too long");
            out.write(part, 0, part.length);
        }
        return out.toByteArray();
    }
    public static String stringValue(byte[] value) {
        if (value == null || value.length == 0 || value[value.length - 1] != 0) {
            throw new IllegalArgumentException("Missing CSM string terminator");
        }
        int end = value.length;
        while (end > 0 && value[end - 1] == 0) end--;
        for (int at = 0; at < end; at++) if (value[at] == 0) throw new IllegalArgumentException("Embedded CSM NUL");
        return new String(value, 0, end, StandardCharsets.UTF_8);
    }
    public static int get16(byte[] bytes, int at) { return ((bytes[at] & 255) << 8) | (bytes[at + 1] & 255); }
    static void put16(byte[] bytes, int at, int value) { bytes[at] = (byte) (value >>> 8); bytes[at + 1] = (byte) value; }
    private static byte[] append(byte[] pending, byte[] chunk) {
        if (chunk == null || chunk.length > MAX_LENGTH || pending.length + chunk.length > MAX_LENGTH * 2) {
            throw new IllegalArgumentException("Receive buffer exceeds bound");
        }
        byte[] out = Arrays.copyOf(pending, pending.length + chunk.length);
        System.arraycopy(chunk, 0, out, pending.length, chunk.length); return out;
    }
}
