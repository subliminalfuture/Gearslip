package app.gearslip.carplay;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

public final class CarPlaySessionTest {
    private static int checks;
    public static void main(String[] args) throws Exception {
        byte[] ping = new byte[32]; ping[0] = (byte) 0x80; ping[1] = (byte) 0xd2; ping[3] = 7;
        ByteBuffer.wrap(ping).order(ByteOrder.BIG_ENDIAN).putLong(24, 0x1122334455667788L);
        byte[] reply = CarPlaySession.timingReply(ping, 0x1234567812345678L);
        yes((reply[1] & 255) == 0xd3, "Timing response type");
        ByteBuffer fields = ByteBuffer.wrap(reply).order(ByteOrder.BIG_ENDIAN);
        yes(fields.getLong(8) == 0x1122334455667788L, "Request transmit copied to origin");
        yes(fields.getLong(16) == 0x1234567812345678L && fields.getLong(24) == 0x1234567812345678L, "Response clock fields");
        yes(CarPlaySession.timingReply(Arrays.copyOf(ping, 31), 0) == null, "Reject short timing request");
        ping[1] = (byte) 0xd3; yes(CarPlaySession.timingReply(ping, 0) == null, "Ignore timing replies");
        yes(CarPlaySession.ntpMillis(0) == 2208988800L << 32, "NTP epoch");
        yes((CarPlaySession.ntpMillis(500) & 0xffffffffL) == 0x80000000L, "NTP fractional seconds");
        byte[] descriptor = unhex("050d0904a101094215002501750195018102750795018103050109300931150026ff7f751095028102c0");
        CarPlaySession.TouchLayout layout = CarPlaySession.TouchLayout.parse(descriptor);
        yes(layout != null, "Descriptor-driven touch layout");
        float[] point = layout.decode(new byte[] {1, (byte) 255, 0x7f, 0, 0});
        yes(point[0] == 1 && point[1] == 1 && point[2] == 0, "Touch full-scale normalized from descriptor");
        yes(layout.decode(new byte[4]) == null, "Reject truncated touch report");
        yes(CarPlaySession.TouchLayout.parse(new byte[] {5}) == null, "Reject truncated descriptor");
        byte[] relative = descriptor.clone(); relative[relative.length - 2] = 6;
        yes(CarPlaySession.TouchLayout.parse(relative) == null, "Do not treat relative axes as absolute touch");
        System.out.println("Session timing/HID checks passed: " + checks);
    }
    private static byte[] unhex(String value) {
        byte[] result = new byte[value.length() / 2];
        for (int i = 0; i < result.length; i++) result[i] = (byte) Integer.parseInt(value.substring(i * 2, i * 2 + 2), 16);
        return result;
    }
    private static void yes(boolean condition, String message) { if (!condition) throw new AssertionError(message); checks++; }
}
