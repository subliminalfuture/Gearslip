import app.gearslip.carplay.H264AnnexB;
import app.gearslip.carplay.Yuv420;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** Run with javac/java; no Android SDK or test libraries are needed. */
public final class CodecHelpersTest {
    private static int checks;
    private static final byte[] SPS = {(byte) 0x67, 66, 0, 31, (byte) 0x80};
    private static final byte[] PPS = {(byte) 0x68, (byte) 0x80};
    private static final byte[] IDR = {(byte) 0x65, 12, (byte) 0x80};
    private static final byte[] P_FRAME = {(byte) 0x41, 13, (byte) 0x80};

    public static void main(String[] args) throws Exception {
        annexB();
        avcc();
        malformedH264();
        colors();
        strides();
        invalidPlanes();
        System.out.println("Codec helper checks passed: " + checks);
    }

    private static void annexB() {
        H264AnnexB nal = new H264AnnexB();
        same(nal.accessUnit(concat(start(3), IDR)), concat(start(4), IDR), "Three-byte start code");
        byte[] mixed = concat(start(4), SPS, start(3), PPS, start(4), IDR);
        same(nal.accessUnit(mixed), concat(start(4), SPS, start(4), PPS, start(4), IDR), "Mixed start codes");
        same(nal.configuration(), concat(start(4), SPS, start(4), PPS), "In-band config retained without VCL");
        yes(H264AnnexB.containsType(nal.accessUnit(mixed), 5), "Actual IDR detected");
        yes(!H264AnnexB.containsType(nal.accessUnit(concat(start(4), P_FRAME)), 5), "P-frame is not IDR");
        nal = new H264AnnexB();
        nal.absorbConfig(concat(start(3), PPS));
        yes(nal.configuration() == null, "Partial config waits for SPS");
        nal.absorbConfig(SPS);
        same(nal.configuration(), concat(start(4), SPS, start(4), PPS), "SPS reordered before PPS");
        nal.absorbConfig(concat(start(4), SPS, new byte[] {0, 0}));
        same(nal.configuration(), concat(start(4), SPS, start(4), PPS), "Annex-B trailing padding removed");
    }

    private static void avcc() {
        for (int length : new int[] {1, 2, 4}) {
            H264AnnexB nal = new H264AnnexB();
            nal.absorbConfig(avccConfig(length));
            same(nal.configuration(), concat(start(4), SPS, start(4), PPS), "AVCC config length=" + length);
            same(nal.accessUnit(concat(lengthPrefix(IDR, length), lengthPrefix(P_FRAME, length))),
                    concat(start(4), IDR, start(4), P_FRAME), "AVCC access unit length=" + length);
        }
        H264AnnexB nal = new H264AnnexB();
        nal.absorbConfig(concat(lengthPrefix(SPS, 4), lengthPrefix(PPS, 4)));
        same(nal.configuration(), concat(start(4), SPS, start(4), PPS), "Length-prefixed parameter sets");
        nal = new H264AnnexB();
        nal.absorbConfig(avccConfig(4));
        byte[] ambiguous = new byte[0x167];
        Arrays.fill(ambiguous, (byte) 0x55);
        ambiguous[0] = 0x65;
        same(nal.accessUnit(lengthPrefix(ambiguous, 4)), concat(start(4), ambiguous),
                "AVCC length that resembles an Annex-B prefix");
        same(nal.configuration(), concat(start(4), SPS, start(4), PPS), "Ambiguous length cannot overwrite SPS");
    }

    private static void malformedH264() {
        rejects(() -> new H264AnnexB().accessUnit(new byte[0]), "Empty access unit");
        rejects(() -> new H264AnnexB().accessUnit(new byte[] {0, 0, 0}), "Truncated NAL length");
        rejects(() -> new H264AnnexB().accessUnit(new byte[] {0, 0, 0, 9, 0x65}), "Out-of-range NAL length");
        rejects(() -> new H264AnnexB().accessUnit(new byte[] {(byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff}), "Unsigned length overflow");
        rejects(() -> new H264AnnexB().accessUnit(new byte[] {0, 0, 0, 0}), "Zero-length NAL");
        rejects(() -> new H264AnnexB().accessUnit(start(4)), "Start code without NAL");
        rejects(() -> new H264AnnexB().accessUnit(concat(start(4), new byte[] {(byte) 0xe5, 1})), "Forbidden header bit");
        rejects(() -> new H264AnnexB().accessUnit(concat(start(4), new byte[] {0x60, 1})), "Reserved NAL type");
        rejects(() -> new H264AnnexB().absorbConfig(new byte[] {1, 66, 0, 31, (byte) 0xff, (byte) 0xe1, 0}), "Truncated AVC config");
        rejects(() -> new H264AnnexB().absorbConfig(new byte[] {1, 66, 0, 31, (byte) 0xff, (byte) 0xe1, 0, 9, 0x67}), "Truncated AVC SPS");
        rejects(() -> new H264AnnexB().accessUnit(new byte[H264AnnexB.MAX_PACKET + 1]), "Oversized packet");
        rejects(() -> new H264AnnexB().absorbConfig(null), "Null config");
        byte[] expanded = new byte[H264AnnexB.MAX_PACKET];
        Arrays.fill(expanded, (byte) 0x55);
        expanded[0] = 0; expanded[1] = 0; expanded[2] = 1; expanded[3] = 0x65;
        rejects(() -> new H264AnnexB().accessUnit(expanded), "Start-code expansion cannot exceed packet bound");
    }

    private static void colors() {
        color(0xff000000, 16, 128, 128, "black");
        color(0xffffffff, 235, 128, 128, "white");
        color(0xffff0000, 82, 90, 240, "red");
    }

    private static void color(int argb, int luma, int cb, int cr, String label) {
        int[] image = {argb, argb, argb, argb};
        ByteBuffer y = ByteBuffer.allocate(4), u = ByteBuffer.allocate(1), v = ByteBuffer.allocate(1);
        Yuv420.writeArgb(image, 2, 2, y, 2, 1, u, 1, 1, v, 1, 1);
        for (int at = 0; at < 4; at++) yes((y.get(at) & 255) == luma, label + " luma");
        yes((u.get(0) & 255) == cb && (v.get(0) & 255) == cr, label + " chroma");
    }

    private static void strides() {
        int[] image = new int[16];
        Arrays.fill(image, 0xffff0000);
        ByteBuffer y = ByteBuffer.allocate(30), uv = ByteBuffer.allocate(16);
        Arrays.fill(y.array(), (byte) 0x7f);
        Arrays.fill(uv.array(), (byte) 0x7f);
        y.position(3);
        ByteBuffer u = uv.duplicate(), v = uv.duplicate();
        u.position(2); u.limit(11);
        v.position(3); v.limit(12);
        Yuv420.writeArgb(image, 4, 4, y, 6, 1, u, 6, 2, v, 6, 2);
        for (int row = 0; row < 4; row++) {
            for (int col = 0; col < 4; col++) yes((y.get(3 + row * 6 + col) & 255) == 82, "Padded Y sample");
            yes(y.get(3 + row * 6 + 4) == 0x7f, "Y row padding retained");
        }
        for (int row = 0; row < 2; row++) {
            for (int col = 0; col < 2; col++) {
                yes((uv.get(2 + row * 6 + col * 2) & 255) == 90, "Interleaved U sample");
                yes((uv.get(3 + row * 6 + col * 2) & 255) == 240, "Interleaved V sample");
            }
            yes(uv.get(6 + row * 6) == 0x7f, "UV row padding retained");
        }
        yes(y.position() == 3 && u.position() == 2 && v.position() == 3, "Buffer positions retained");
        yes(y.get(0) == 0x7f && uv.get(0) == 0x7f, "Buffer prefix retained");

        ByteBuffer scattered = ByteBuffer.allocate(8);
        Arrays.fill(scattered.array(), (byte) 0x7f);
        Yuv420.writeArgb(new int[] {-1, -1, -1, -1}, 2, 2,
                scattered, 4, 2, ByteBuffer.allocate(1), 1, 1, ByteBuffer.allocate(1), 1, 1);
        yes((scattered.get(0) & 255) == 235 && (scattered.get(2) & 255) == 235
                && (scattered.get(4) & 255) == 235 && (scattered.get(6) & 255) == 235,
                "Non-unit luma pixel stride");
        yes(scattered.get(1) == 0x7f && scattered.get(5) == 0x7f, "Luma pixel padding retained");
    }

    private static void invalidPlanes() {
        int[] image = new int[16];
        rejects(() -> Yuv420.writeArgb(image, 3, 4, ByteBuffer.allocate(16), 4, 1,
                ByteBuffer.allocate(4), 2, 1, ByteBuffer.allocate(4), 2, 1), "Odd width");
        rejects(() -> Yuv420.writeArgb(new int[1], 4, 4, ByteBuffer.allocate(16), 4, 1,
                ByteBuffer.allocate(4), 2, 1, ByteBuffer.allocate(4), 2, 1), "Short ARGB image");
        rejects(() -> Yuv420.writeArgb(image, 4, 4, ByteBuffer.allocate(15), 4, 1,
                ByteBuffer.allocate(4), 2, 1, ByteBuffer.allocate(4), 2, 1), "Short Y plane");
        rejects(() -> Yuv420.writeArgb(image, 4, 4, ByteBuffer.allocate(16), 4, 1,
                ByteBuffer.allocate(3), 2, 1, ByteBuffer.allocate(4), 2, 1), "Short U plane");
        rejects(() -> Yuv420.writeArgb(image, 4, 4, ByteBuffer.allocate(16), 4, 1,
                ByteBuffer.allocate(4), 2, 1, ByteBuffer.allocate(4), 0, 1), "Zero V row stride");
        rejects(() -> Yuv420.writeArgb(image, 4, 4, ByteBuffer.allocate(16), 4, 0,
                ByteBuffer.allocate(4), 2, 1, ByteBuffer.allocate(4), 2, 1), "Zero Y pixel stride");
        rejects(() -> Yuv420.writeArgb(image, 4, 4, ByteBuffer.allocate(16).asReadOnlyBuffer(), 4, 1,
                ByteBuffer.allocate(4), 2, 1, ByteBuffer.allocate(4), 2, 1), "Read-only plane");
        rejects(() -> Yuv420.writeArgb(image, 4, 4, ByteBuffer.allocate(16), 3, 1,
                ByteBuffer.allocate(4), 2, 1, ByteBuffer.allocate(4), 2, 1), "Overlapping rows");
    }

    private static byte[] avccConfig(int length) {
        return concat(new byte[] {1, 66, 0, 31, (byte) (0xfc | (length - 1)), (byte) 0xe1},
                lengthPrefix(SPS, 2), new byte[] {1}, lengthPrefix(PPS, 2));
    }

    private static byte[] lengthPrefix(byte[] unit, int length) {
        byte[] bytes = new byte[length + unit.length];
        for (int at = 0; at < length; at++) bytes[at] = (byte) (unit.length >>> (8 * (length - at - 1)));
        System.arraycopy(unit, 0, bytes, length, unit.length);
        return bytes;
    }

    private static byte[] start(int length) { return length == 3 ? new byte[] {0, 0, 1} : new byte[] {0, 0, 0, 1}; }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part, 0, part.length);
        return out.toByteArray();
    }

    private static void same(byte[] actual, byte[] expected, String name) { yes(Arrays.equals(actual, expected), name); }
    private static void yes(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
        checks++;
    }
    private static void rejects(Runnable action, String name) {
        try { action.run(); } catch (IllegalArgumentException expected) { checks++; return; }
        throw new AssertionError(name + " was accepted");
    }
}
