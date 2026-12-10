package app.gearslip.carplay;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Bounded Apple binary-plist codec for the CarPlay control messages.
 * Protocol reference: OrangeCar 31a4625c6e6e8d7de2cc5a53d4ec28b437dfcbdd,
 * carplay/src/airplay/rtsp.rs (GPL-3.0); this independent Java codec handles
 * dictionaries, arrays, strings, data, numbers, booleans, and null.
 */
public final class BinaryPlist {
    public static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final int MAX_OBJECTS = 16384;
    private BinaryPlist() {}

    public static byte[] encode(Object value) throws IOException {
        Encoder encoder = new Encoder();
        int root = encoder.add(value, 0);
        return encoder.finish(root);
    }

    public static Object decode(byte[] data) throws IOException {
        return new Decoder(data).readRoot();
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> dictionary(Object value) throws IOException {
        if (!(value instanceof Map)) throw new IOException("Expected plist dictionary");
        return (Map<String, Object>) value;
    }

    public static Map<String, Object> map(Object... pairs) {
        if ((pairs.length & 1) != 0) throw new IllegalArgumentException("Key/value pairs required");
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) result.put((String) pairs[i], pairs[i + 1]);
        return result;
    }

    public static long number(Object value, long fallback) {
        if (value instanceof Number) return ((Number) value).longValue();
        if (value instanceof String) {
            try { return Long.decode((String) value); } catch (NumberFormatException ignored) { return fallback; }
        }
        return fallback;
    }

    private static int width(long value) {
        if (value < 0) return 8;
        if (value <= 0xff) return 1;
        if (value <= 0xffff) return 2;
        if (value <= 0xffffffffL) return 4;
        return 8;
    }

    private static void integer(ByteArrayOutputStream out, long value, int bytes) {
        for (int n = bytes - 1; n >= 0; n--) out.write((int) (value >>> (n * 8)) & 255);
    }

    private static void marker(ByteArrayOutputStream out, int type, int length) {
        if (length < 15) out.write(type | length);
        else {
            out.write(type | 15);
            int bytes = width(length);
            out.write(0x10 | Integer.numberOfTrailingZeros(bytes));
            integer(out, length, bytes);
        }
    }

    private static final class Node {
        Object value;
        int[] refs;
        Node(Object value) { this.value = value; }
    }

    private static final class Encoder {
        final List<Node> objects = new ArrayList<>();
        int add(Object value, int depth) throws IOException {
            if (depth > 64 || objects.size() >= MAX_OBJECTS) throw new IOException("Plist complexity limit");
            int index = objects.size();
            Node node = new Node(value);
            objects.add(node);
            if (value instanceof Map) {
                Map<?, ?> dict = (Map<?, ?>) value;
                if (dict.size() > MAX_OBJECTS / 2) throw new IOException("Plist dictionary too large");
                node.refs = new int[dict.size() * 2];
                int i = 0;
                for (Object key : dict.keySet()) {
                    if (!(key instanceof String)) throw new IOException("Plist keys must be strings");
                    node.refs[i++] = add(key, depth + 1);
                }
                for (Object child : dict.values()) node.refs[i++] = add(child, depth + 1);
            } else if (value instanceof List) {
                List<?> list = (List<?>) value;
                if (list.size() > MAX_OBJECTS) throw new IOException("Plist array too large");
                node.refs = new int[list.size()];
                for (int i = 0; i < list.size(); i++) node.refs[i] = add(list.get(i), depth + 1);
            } else if (!(value == null || value instanceof String || value instanceof byte[]
                    || value instanceof Boolean || value instanceof Number)) {
                throw new IOException("Unsupported plist type: " + value.getClass().getName());
            }
            return index;
        }

        byte[] finish(int root) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write("bplist00".getBytes(StandardCharsets.US_ASCII));
            int refWidth = width(objects.size() - 1);
            int[] offsets = new int[objects.size()];
            for (int i = 0; i < objects.size(); i++) {
                offsets[i] = out.size();
                writeNode(out, objects.get(i), refWidth);
                if (out.size() > MAX_BYTES - 32) throw new IOException("Plist size limit");
            }
            int offsetTable = out.size();
            int offsetWidth = width(offsetTable);
            for (int offset : offsets) integer(out, offset, offsetWidth);
            for (int i = 0; i < 6; i++) out.write(0);
            out.write(offsetWidth); out.write(refWidth);
            integer(out, objects.size(), 8);
            integer(out, root, 8);
            integer(out, offsetTable, 8);
            if (out.size() > MAX_BYTES) throw new IOException("Plist size limit");
            return out.toByteArray();
        }

        void writeNode(ByteArrayOutputStream out, Node node, int refs) throws IOException {
            Object v = node.value;
            if (v == null) out.write(0);
            else if (v instanceof Boolean) out.write((Boolean) v ? 9 : 8);
            else if (v instanceof Float || v instanceof Double) {
                out.write(0x23); integer(out, Double.doubleToLongBits(((Number) v).doubleValue()), 8);
            } else if (v instanceof Number) {
                long value = ((Number) v).longValue(); int bytes = width(value);
                out.write(0x10 | Integer.numberOfTrailingZeros(bytes)); integer(out, value, bytes);
            } else if (v instanceof byte[]) {
                byte[] bytes = (byte[]) v;
                if (bytes.length > MAX_BYTES) throw new IOException("Plist data size limit");
                marker(out, 0x40, bytes.length); out.write(bytes);
            } else if (v instanceof String) {
                String text = (String) v;
                boolean ascii = true;
                for (int i = 0; i < text.length(); i++) if (text.charAt(i) > 127) ascii = false;
                if ((long) text.length() * (ascii ? 1 : 2) > MAX_BYTES) throw new IOException("Plist string size limit");
                marker(out, ascii ? 0x50 : 0x60, text.length());
                out.write(text.getBytes(ascii ? StandardCharsets.US_ASCII : StandardCharsets.UTF_16BE));
            } else if (v instanceof List || v instanceof Map) {
                marker(out, v instanceof Map ? 0xd0 : 0xa0, v instanceof Map ? node.refs.length / 2 : node.refs.length);
                for (int child : node.refs) integer(out, child, refs);
            }
        }
    }

    private static final class Decoder {
        final byte[] data;
        final int count, root, offsetTable, refWidth;
        final int[] offsets;
        final Object[] values;
        final byte[] states;

        Decoder(byte[] data) throws IOException {
            if (data == null || data.length < 40 || data.length > MAX_BYTES) throw new IOException("Invalid plist size");
            this.data = data;
            for (int i = 0; i < 8; i++) if (data[i] != "bplist00".charAt(i)) throw new IOException("Not a binary plist");
            int trailer = data.length - 32;
            int offsetWidth = data[trailer + 6] & 255;
            refWidth = data[trailer + 7] & 255;
            if (offsetWidth < 1 || offsetWidth > 8 || refWidth < 1 || refWidth > 8) throw new IOException("Invalid plist widths");
            count = bounded(unsigned(trailer + 8, 8, data.length), MAX_OBJECTS, "object count");
            if (count == 0) throw new IOException("Empty plist object table");
            root = bounded(unsigned(trailer + 16, 8, data.length), count - 1, "root reference");
            offsetTable = bounded(unsigned(trailer + 24, 8, data.length), trailer, "offset table");
            if (offsetTable < 8 || (long) offsetTable + (long) count * offsetWidth > trailer) throw new IOException("Truncated plist offset table");
            offsets = new int[count]; values = new Object[count]; states = new byte[count];
            for (int i = 0; i < count; i++) {
                offsets[i] = bounded(unsigned(offsetTable + i * offsetWidth, offsetWidth, trailer), offsetTable - 1, "object offset");
                if (offsets[i] < 8) throw new IOException("Object points into plist header");
            }
        }

        Object readRoot() throws IOException { return object(root, 0); }

        Object object(int index, int depth) throws IOException {
            if (depth > 64 || states[index] == 1) throw new IOException("Cyclic/deep plist");
            if (states[index] == 2) return values[index];
            states[index] = 1;
            int at = offsets[index], token = data[at++] & 255, kind = token >>> 4, nibble = token & 15;
            Object value;
            if (kind == 0) {
                if (token == 0) value = null;
                else if (token == 8 || token == 9) value = token == 9;
                else throw new IOException("Unsupported simple plist object");
            } else if (kind == 1) {
                if (nibble > 3) throw new IOException("Unsupported integer width");
                value = unsigned(at, 1 << nibble, offsetTable);
            } else if (kind == 2 || kind == 3) {
                int bytes = 1 << nibble;
                if (kind == 3 && token != 0x33 || kind == 2 && bytes != 4 && bytes != 8) throw new IOException("Invalid real/date");
                long bits = unsigned(at, bytes, offsetTable);
                value = bytes == 4 ? (double) Float.intBitsToFloat((int) bits) : Double.longBitsToDouble(bits);
            } else {
                int length = nibble;
                if (nibble == 15) {
                    if (at >= offsetTable) throw new IOException("Missing plist length");
                    int sizeMarker = data[at++] & 255;
                    if ((sizeMarker >>> 4) != 1 || (sizeMarker & 15) > 3) throw new IOException("Invalid plist length integer");
                    int bytes = 1 << (sizeMarker & 15);
                    length = bounded(unsigned(at, bytes, offsetTable), MAX_BYTES, "object length"); at += bytes;
                }
                if (kind == 4 || kind == 5 || kind == 6) {
                    int bytes = checkedBytes(length, kind == 6 ? 2 : 1, at);
                    if (kind == 4) {
                        byte[] copy = new byte[bytes]; System.arraycopy(data, at, copy, 0, bytes); value = copy;
                    } else value = new String(data, at, bytes, kind == 5 ? StandardCharsets.US_ASCII : StandardCharsets.UTF_16BE);
                } else if (kind == 0xa || kind == 0xd) {
                    if (length > MAX_OBJECTS) throw new IOException("Plist collection too large");
                    checkedBytes(length, refWidth * (kind == 0xd ? 2 : 1), at);
                    if (kind == 0xa) {
                        List<Object> list = new ArrayList<>();
                        for (int n = 0; n < length; n++) list.add(object(reference(at + n * refWidth), depth + 1));
                        value = list;
                    } else {
                        Map<String, Object> dict = new LinkedHashMap<>();
                        for (int n = 0; n < length; n++) {
                            Object key = object(reference(at + n * refWidth), depth + 1);
                            if (!(key instanceof String)) throw new IOException("Non-string plist key");
                            if (dict.containsKey(key)) throw new IOException("Duplicate plist key");
                            dict.put((String) key, object(reference(at + (length + n) * refWidth), depth + 1));
                        }
                        value = dict;
                    }
                } else throw new IOException("Unsupported plist object kind " + kind);
            }
            values[index] = value; states[index] = 2; return value;
        }

        int checkedBytes(int length, int unit, int at) throws IOException {
            long size = (long) length * unit;
            if (size > offsetTable - at) throw new IOException("Truncated plist object");
            return (int) size;
        }

        int reference(int at) throws IOException { return bounded(unsigned(at, refWidth, offsetTable), count - 1, "object reference"); }
        long unsigned(int at, int bytes, int end) throws IOException {
            if (at < 0 || bytes < 1 || bytes > 8 || at > end - bytes) throw new IOException("Truncated plist integer");
            long value = 0; for (int n = 0; n < bytes; n++) value = (value << 8) | (data[at + n] & 255L);
            return value;
        }
        int bounded(long n, int max, String label) throws IOException {
            if (n < 0 || n > max) throw new IOException("Invalid plist " + label);
            return (int) n;
        }
    }
}
