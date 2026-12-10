import app.gearslip.carplay.RtspConnection;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public final class RtspConnectionTest {
    private static int checks;
    public static void main(String[] args) throws Exception {
        ByteArrayInputStream stream = bytes("RTSP/1.0 200 OK\r\nCSeq: 1\r\nContent-Length: 3\r\n\r\nabc"
                + "RTSP/1.0 204 No Content\r\ncseq: 2\r\n\r\n");
        RtspConnection.Message first = RtspConnection.readMessage(stream);
        yes(first.status() == 200, "Status");
        yes(first.headers.get("cseq").equals("1"), "Case-insensitive header key");
        yes(new String(first.body, StandardCharsets.US_ASCII).equals("abc"), "Exact body");
        yes(RtspConnection.readMessage(stream).status() == 204, "Pipelined bytes preserved");
        RtspConnection.Message paired = RtspConnection.readMessage(bytes("RTSP/1.0 466 Key Management Error\r\n\r\n"));
        try { paired.requireSuccess("SETUP"); throw new AssertionError("Paired receiver accepted"); }
        catch (IOException expected) { yes(expected.getMessage().contains("legacy unpaired"), "Pairing rejection explained"); }
        rejects("RTSP/1.0 200 OK\r\nContent-Length: 1\r\nContent-Length: 2\r\n\r\na");
        rejects("RTSP/1.0 200 OK\r\nContent-Length: -1\r\n\r\n");
        rejects("RTSP/1.0 200 OK\r\nContent-Length: 4194305\r\n\r\n");
        rejects("RTSP/1.0 200 OK\r\nContent-Length: 3\r\n\r\na");
        rejects("RTSP/1.0 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n");
        rejects("RTSP/1.0 200 OK\r\n folded: invalid\r\n\r\n");
        System.out.println("RTSP framing checks passed: " + checks);
    }
    private static ByteArrayInputStream bytes(String value) { return new ByteArrayInputStream(value.getBytes(StandardCharsets.US_ASCII)); }
    private static void rejects(String input) throws Exception {
        try { RtspConnection.readMessage(bytes(input)); throw new AssertionError("Malformed RTSP accepted"); }
        catch (IOException expected) { checks++; }
    }
    private static void yes(boolean condition, String message) { if (!condition) throw new AssertionError(message); checks++; }
}
