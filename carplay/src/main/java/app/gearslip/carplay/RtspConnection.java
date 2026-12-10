/* SPDX-License-Identifier: GPL-3.0-only
 * Pairing request headers/HAP upgrade follow DroidCar AirPlayClient.kt,
 * revision1325ea70bff4a7027f425f157414e92d09fa63e6 (GPL-3.0).
 */
package app.gearslip.carplay;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javax.net.SocketFactory;

/** RTSP transport with an explicit HAP AEAD upgrade after verified pairing.
 * Protocol reference: OrangeCar 31a4625c6e6e8d7de2cc5a53d4ec28b437dfcbdd,
 * carplay/src/airplay/rtsp.rs (GPL-3.0). Translation has bounded framing and I/O.
 */
public final class RtspConnection implements Closeable {
    private static final int MAX_HEADER = 32768;
    private static final int MAX_BODY = BinaryPlist.MAX_BYTES;
    private static final ScheduledExecutorService DEADLINES = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "carplay-io-deadlines"); thread.setDaemon(true); return thread;
    });
    public static final String PLIST = "application/x-apple-binary-plist";
    final Socket socket;
    private InputStream input;
    private OutputStream output;
    private boolean encrypted;
    private int cseq;
    private String session;
    private volatile boolean closed;

    public RtspConnection(String host, int port) throws IOException {
        this(host, port, SocketFactory.getDefault());
    }

    public RtspConnection(String host, int port, SocketFactory factory) throws IOException {
        socket = factory.createSocket();
        try {
            socket.connect(new InetSocketAddress(host, checkedPort(port)), 3000);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(5000);
            input = new BufferedInputStream(socket.getInputStream());
            output = socket.getOutputStream();
        } catch (IOException | RuntimeException error) {
            socket.close(); throw error;
        }
    }

    private static int checkedPort(int port) {
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid RTSP port");
        return port;
    }

    public synchronized Message request(String method, String path, byte[] body) throws IOException {
        return exchange(method, path, body, PLIST, "");
    }

    public synchronized Message requestPairing(String path, byte[] body) throws IOException {
        if (!path.equals("/pair-setup") && !path.equals("/pair-verify")) throw new IOException("Invalid pairing target");
        return exchange("POST", path, body, "application/pairing+tlv8", "X-Apple-HKP: 2\r\n"
                + (path.equals("/pair-verify") ? "X-Apple-PD: 1\r\n" : ""));
    }

    public synchronized void enableEncryption(CarPlayControlCipher cipher) throws IOException {
        if (closed || encrypted || cipher == null) throw new IOException("Invalid HAP transport upgrade");
        // Wrap the existing buffered stream, preserving any records prefetched
        // with the final plaintext pair-verify response.
        input = new BufferedInputStream(cipher.input(input, socket));
        output = cipher.output(output);
        encrypted = true;
    }

    private Message exchange(String method, String path, byte[] body, String contentType, String extraHeaders) throws IOException {
        if (!method.matches("[A-Z]+") || !path.startsWith("/") || path.indexOf('\r') >= 0 || path.indexOf('\n') >= 0 || path.indexOf(' ') >= 0)
            throw new IOException("Invalid RTSP request target");
        if (body == null) body = new byte[0];
        if (body.length > MAX_BODY) throw new IOException("RTSP body limit");
        int expected = ++cseq;
        String head = method + " " + path + " RTSP/1.0\r\nCSeq: " + expected
                + "\r\nUser-Agent: AirPlay/566.25.21\r\n"
                + (session == null ? "" : "Session: " + session + "\r\n")
                + (body.length == 0 ? "" : "Content-Type: " + contentType + "\r\n")
                + extraHeaders
                + "Content-Length: " + body.length + "\r\n\r\n";
        ScheduledFuture<?> deadline = deadline();
        try {
            output.write(head.getBytes(StandardCharsets.US_ASCII)); output.write(body); output.flush();
            Message reply = readMessage(input);
            if (!reply.firstLine.startsWith("RTSP/1.0 ") && !reply.firstLine.startsWith("HTTP/1.1 ")) throw new IOException("Invalid RTSP response");
            String sequence = reply.headers.get("cseq");
            if (!Integer.toString(expected).equals(sequence)) throw new IOException("RTSP CSeq mismatch");
            String id = reply.headers.get("session");
            if (id != null) {
                id = id.split(";", 2)[0].trim();
                if (id.isEmpty() || id.indexOf('\r') >= 0 || id.indexOf('\n') >= 0) throw new IOException("Invalid RTSP session");
                session = id;
            }
            return reply;
        } finally { deadline.cancel(false); }
    }

    /** Event-channel idle reads may wait indefinitely; close() interrupts them.
     * Once a first byte arrives, the remaining header/body has a five-second bound.
     */
    public Message readEvent() throws IOException {
        socket.setSoTimeout(0);
        int first = input.read();
        if (first < 0) throw new EOFException("Event channel closed");
        socket.setSoTimeout(5000);
        ScheduledFuture<?> deadline = deadline();
        try { return readMessage(input, first); } finally { deadline.cancel(false); }
    }

    public synchronized void replyEvent(Message request, byte[] body) throws IOException {
        if (body == null) body = new byte[0];
        if (body.length > MAX_BODY) throw new IOException("RTSP body limit");
        String sequence = request.headers.get("cseq");
        if (sequence != null && !sequence.matches("[0-9]+")) throw new IOException("Invalid event CSeq");
        String head = "RTSP/1.0 200 OK\r\n" + (sequence == null ? "" : "CSeq: " + sequence + "\r\n")
                + (request.firstLine.startsWith("OPTIONS ") ? "Public: POST, OPTIONS\r\n" : "")
                + "Content-Type: " + PLIST + "\r\nContent-Length: " + body.length + "\r\n\r\n";
        ScheduledFuture<?> deadline = deadline();
        try { output.write(head.getBytes(StandardCharsets.US_ASCII)); output.write(body); output.flush(); }
        finally { deadline.cancel(false); }
    }

    /** Full-duplex event channel: its reader consumes the eventual response. */
    public synchronized int sendEventCommand(byte[] body) throws IOException {
        if (body == null || body.length > MAX_BODY) throw new IOException("Event command size limit");
        int sequence = ++cseq;
        String head = "POST /command RTSP/1.0\r\nCSeq: " + sequence + "\r\nContent-Type: " + PLIST
                + "\r\nContent-Length: " + body.length + "\r\n\r\n";
        ScheduledFuture<?> deadline = deadline();
        try { output.write(head.getBytes(StandardCharsets.US_ASCII)); output.write(body); output.flush(); }
        finally { deadline.cancel(false); }
        return sequence;
    }

    private ScheduledFuture<?> deadline() throws IOException {
        if (closed) throw new IOException("RTSP connection closed");
        return DEADLINES.schedule(() -> { try { close(); } catch (IOException ignored) {} }, 5, TimeUnit.SECONDS);
    }

    public static final class Message {
        public final String firstLine;
        public final Map<String, String> headers;
        public final byte[] body;
        Message(String firstLine, Map<String, String> headers, byte[] body) {
            this.firstLine = firstLine; this.headers = headers; this.body = body;
        }
        public int status() throws IOException {
            String[] parts = firstLine.split(" ", 3);
            if (parts.length < 2 || !parts[1].matches("[0-9]{3}")) throw new IOException("Invalid RTSP status");
            return Integer.parseInt(parts[1]);
        }
        public void requireSuccess(String operation) throws IOException {
            int status = status();
            if (status == 466 || status == 470) throw new IOException(operation + ": receiver requires pairing/key management; this PoC supports explicit legacy unpaired mode only");
            if (status < 200 || status >= 300) throw new IOException(operation + " rejected: " + status);
        }
    }

    public static Message readMessage(InputStream input) throws IOException {
        int first = input.read();
        if (first < 0) throw new EOFException("RTSP connection closed");
        return readMessage(input, first);
    }

    private static Message readMessage(InputStream input, int first) throws IOException {
        StringBuilder header = new StringBuilder();
        int value = first;
        while (true) {
            if (value < 0) throw new EOFException("Truncated RTSP header");
            header.append((char) (value & 255));
            if (header.length() > MAX_HEADER) throw new IOException("RTSP header limit");
            int n = header.length();
            if (n >= 4 && header.charAt(n - 4) == '\r' && header.charAt(n - 3) == '\n'
                    && header.charAt(n - 2) == '\r' && header.charAt(n - 1) == '\n') break;
            value = input.read();
        }
        String[] lines = header.substring(0, header.length() - 4).split("\r\n", -1);
        if (lines.length == 0 || lines[0].isEmpty()) throw new IOException("Empty RTSP start line");
        Map<String, String> fields = new LinkedHashMap<>();
        for (int n = 1; n < lines.length; n++) {
            int colon = lines[n].indexOf(':');
            if (colon <= 0 || Character.isWhitespace(lines[n].charAt(0))) throw new IOException("Invalid RTSP header");
            String key = lines[n].substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String field = lines[n].substring(colon + 1).trim();
            if (fields.containsKey(key)) throw new IOException("Duplicate RTSP header " + key);
            fields.put(key, field);
        }
        if (fields.containsKey("transfer-encoding")) throw new IOException("Chunked RTSP framing unsupported");
        String size = fields.get("content-length");
        if (size != null && !size.matches("[0-9]+")) throw new IOException("Invalid RTSP Content-Length");
        long length;
        try { length = size == null ? 0 : Long.parseLong(size); }
        catch (NumberFormatException error) { throw new IOException("Invalid RTSP Content-Length", error); }
        if (length > MAX_BODY) throw new IOException("RTSP body limit");
        byte[] body = new byte[(int) length];
        int at = 0;
        while (at < body.length) {
            int count = input.read(body, at, body.length - at);
            if (count < 0) throw new EOFException("Truncated RTSP body");
            if (count == 0) continue;
            at += count;
        }
        return new Message(lines[0], fields, body);
    }

    @Override public void close() throws IOException { closed = true; socket.close(); }
}
