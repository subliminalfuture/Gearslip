/* SPDX-License-Identifier: GPL-3.0-only
 * Protocol fixtures follow DroidCar revision 1325ea70bff4a7027f425f157414e92d09fa63e6.
 * All transport below is in-memory. No Bluetooth, ADB, network, or device access.
 */
import app.gearslip.carplay.Iap2Packet;
import app.gearslip.carplay.Iap2WirelessSession;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

public final class Iap2WirelessSessionTest {
    private static int checks;
    // Synthetic locally administered unicast address; no physical device identity.
    private static final String MAC = "02:47:53:43:50:03";
    public static void main(String[] args) throws Exception {
        fullExchange(); emptySignatureFails(); parseAndBounds();
        System.out.println("Wireless iAP2 session checks passed: " + checks);
    }

    private static void fullExchange() throws Exception {
        MemoryInput input = new MemoryInput(); MemoryOutput output = new MemoryOutput();
        Watch listener = new Watch();
        Iap2WirelessSession session = new Iap2WirelessSession(input, output, MAC, listener); listener.session = session;
        Peer peer = new Peer(input, output);
        try {
            session.start(); peer.handshake(90);
            peer.expect(0x1d00);
            peer.send(0x1d01, Iap2Packet.text(0, "Aftermarket Linux head unit"));
            peer.expect(0x1d02); peer.expect(0xaa00);
            byte[] opaqueCertificate = new byte[64]; Arrays.fill(opaqueCertificate, (byte) 0x30);
            peer.send(0xaa01, Iap2Packet.param(0, opaqueCertificate));
            Iap2Packet.Message challenge = peer.expect(0xaa02);
            yes(Iap2Packet.parameters(challenge.body).get(0).value.length == 32, "Aftermarket challenge starts at32 bytes");
            yes(!peer.seen.contains(0xaa05), "No success result before peer challenge response");
            peer.send(0xaa03, Iap2Packet.param(0, new byte[64]));
            peer.expect(0xaa05); peer.expect(0x5702);
            peer.send(0x5703, Iap2Packet.concat(Iap2Packet.text(1, "Test Head Unit"), Iap2Packet.text(2, "test-password"),
                    Iap2Packet.u8(3, 2), Iap2Packet.u8(4, 36)));
            yes(listener.wifiReady.await(3, TimeUnit.SECONDS), "Wi-Fi callback arrives");
            yes(listener.wifi.ssid.equals("Test Head Unit") && listener.wifi.passphrase.equals("test-password")
                    && listener.wifi.securityType == 2 && listener.wifi.channel == 36, "Credential TLV IDs parsed exactly");
            Iap2Packet.Message availability = peer.expect(0x4300);
            List<Iap2Packet.Param> group = Iap2Packet.parameters(availability.body);
            yes(group.size() == 1 && group.get(0).id == 1, "Availability uses Bluetooth group1");
            yes(Iap2Packet.find(Iap2Packet.parameters(group.get(0).value), 1).text().equals(MAC), "Configured fixture Bluetooth MAC advertised");
            Iap2Packet.Message transport = peer.expect(0x4e0e);
            yes(Iap2Packet.parameters(transport.body).get(0).text().equals(MAC), "Transport identifier is phone MAC");
            peer.send(0x4301, Iap2Packet.concat(
                    Iap2Packet.group(1, Iap2Packet.text(3, "fe80::1"), Iap2Packet.text(3, "192.168.8.1")),
                    Iap2Packet.param(2, ByteBuffer.allocate(4).putInt(7000).array()),
                    Iap2Packet.text(3, "head-unit-id"), Iap2Packet.text(4, "0123456789abcdef"), Iap2Packet.text(5, "366.0")));
            yes(listener.endpointReady.await(3, TimeUnit.SECONDS), "Endpoint callback arrives");
            yes(listener.endpoint.host.equals("192.168.8.1") && listener.endpoint.port == 7000, "Endpoint address/port parsed");
            yes(listener.endpoint.ipAddresses.size() == 2 && listener.endpoint.sourceVersion.equals("366.0"), "Optional endpoint metadata preserved");
            yes(!listener.endpoint.peerIdentityVerified, "Unverified certificate/signature never imply trust");
            yes(!session.isClosed() && listener.error == null, "Bluetooth remains open after Wi-Fi/endpoint");
            synchronized (listener.statuses) {
                yes(listener.statuses.stream().anyMatch(s -> s.contains("unverified")), "Unverified trust state reported");
                yes(listener.statuses.stream().noneMatch(s -> s.contains("test-password")), "Password excluded from status");
            }
            // A real peer can restart its link while Bluetooth stays connected.
            peer.handshake(130); peer.expect(0x1d00);
            yes(!session.isClosed(), "Peer restart repeats identification without killing RFCOMM");
        } finally { session.close(); }
        yes(input.closed && output.closed && session.isClosed(), "Close releases both stream owners");
    }

    private static void emptySignatureFails() throws Exception {
        MemoryInput input = new MemoryInput(); MemoryOutput output = new MemoryOutput(); Watch listener = new Watch();
        Iap2WirelessSession session = new Iap2WirelessSession(input, output, MAC, listener); listener.session = session;
        Peer peer = new Peer(input, output);
        try {
            session.start(); peer.handshake(90); peer.expect(0x1d00);
            peer.send(0x1d01, new byte[0]); peer.expect(0x1d02); peer.expect(0xaa00);
            peer.send(0xaa01, Iap2Packet.param(0, new byte[] {1})); peer.expect(0xaa02);
            peer.send(0xaa03, Iap2Packet.param(0, new byte[0]));
            yes(listener.failed.await(3, TimeUnit.SECONDS), "Empty challenge response fails explicitly");
            yes(listener.error instanceof IOException && !peer.seen.contains(0xaa05), "No silent authentication result on absent signature");
        } finally { session.close(); }
    }

    private static void parseAndBounds() {
        yes(Iap2WirelessSession.validateBluetoothMac(MAC.toLowerCase()).equals(MAC), "MAC normalized to uppercase");
        rejects(() -> Iap2WirelessSession.validateBluetoothMac("02:00:00:00:00:00"), "Android placeholder MAC");
        rejects(() -> Iap2WirelessSession.validateBluetoothMac("FF:FF:FF:FF:FF:FF"), "Broadcast MAC");
        rejects(() -> Iap2WirelessSession.validateBluetoothMac("01:12:34:56:78:90"), "Multicast MAC");
        rejects(() -> Iap2WirelessSession.validateBluetoothMac("fake"), "Malformed MAC");
        rejects(() -> new Iap2WirelessSession.WifiConfig("", "", 0, 0), "Empty SSID");
        rejects(() -> new Iap2WirelessSession.WifiConfig("012345678901234567890123456789012", "", 0, 0), "SSID byte bound");
        rejects(() -> new Iap2WirelessSession.WifiConfig("ok", "", 9, 0), "Unknown security enum");
        rejects(() -> Iap2WirelessSession.parseEndpoint(Iap2Packet.parameters(Iap2Packet.param(2,
                ByteBuffer.allocate(4).putInt(100000).array())), Collections.emptyList()), "Port bound");
        byte[] padded = {'1', '9', '2', '.', '1', '6', '8', '.', '1', '.', '1', 0, 0, 0};
        Iap2WirelessSession.Endpoint endpoint = Iap2WirelessSession.parseEndpoint(Collections.emptyList(),
                Iap2Packet.parameters(Iap2Packet.param(3, padded)));
        yes(endpoint.host.equals("192.168.1.1") && endpoint.port == 0, "Padded address parsed without inventing missing port");
        endpoint = Iap2WirelessSession.parseEndpoint(Collections.emptyList(),
                Iap2Packet.parameters(Iap2Packet.text(3, "this:is:not:an:ipv6:address")));
        yes(endpoint.host.isEmpty(), "Malformed IPv6 is not promoted to an endpoint hostname");
    }

    private static final class Watch implements Iap2WirelessSession.Listener {
        volatile Iap2WirelessSession session;
        volatile Iap2WirelessSession.WifiConfig wifi;
        volatile Iap2WirelessSession.Endpoint endpoint;
        volatile Exception error;
        final CountDownLatch wifiReady = new CountDownLatch(1), endpointReady = new CountDownLatch(1), failed = new CountDownLatch(1);
        final List<String> statuses = Collections.synchronizedList(new ArrayList<>());
        public void onWifiCredentials(Iap2WirelessSession.WifiConfig value) { wifi = value; session.markWifiConnected(); wifiReady.countDown(); }
        public void onEndpoint(Iap2WirelessSession.Endpoint value) { endpoint = value; endpointReady.countDown(); }
        public void onStatus(String status) { statuses.add(status); }
        public void onError(Exception exception) { error = exception; failed.countDown(); }
    }

    private static final class Peer {
        final MemoryInput input; final MemoryOutput output;
        final Iap2Packet.Decoder wire = new Iap2Packet.Decoder();
        final Iap2Packet.CsmDecoder csm = new Iap2Packet.CsmDecoder();
        final ArrayDeque<Iap2Packet> packets = new ArrayDeque<>();
        final ArrayDeque<Iap2Packet.Message> messages = new ArrayDeque<>();
        final List<Integer> seen = new ArrayList<>();
        int sequence, phoneSequence;
        Peer(MemoryInput input, MemoryOutput output) { this.input = input; this.output = output; }
        void handshake(int firstSequence) throws Exception {
            sequence = firstSequence;
            input.offer(Iap2Packet.MARKER);
            byte[] table = {1, 4, 0, (byte) 128, 3, (byte) 0xe8, 1, (byte) 0xf4, 4, 3, 2, 0, 2};
            input.offer(new Iap2Packet(0x80, sequence, 0, 0, table).encode());
            while (true) {
                Iap2Packet echo = packet();
                if ((echo.control & 0x80) == 0) continue;
                yes(echo.control == 0xc0 && Arrays.equals(echo.payload, table), "Session echoes peer SYN table");
                phoneSequence = echo.sequence;
                input.offer(new Iap2Packet(0x40, sequence, phoneSequence, 0, null).encode()); return;
            }
        }
        void send(int id, byte[] body) throws IOException {
            byte[] csm = Iap2Packet.message(id, body);
            for (int at = 0; at < csm.length; at += 118) {
                sequence = (sequence + 1) & 255;
                input.offer(new Iap2Packet(0x40, sequence, phoneSequence, 2,
                        Arrays.copyOfRange(csm, at, Math.min(csm.length, at + 118))).encode());
            }
        }
        Iap2Packet.Message expect(int id) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (System.nanoTime() < deadline) {
                while (!messages.isEmpty()) {
                    Iap2Packet.Message message = messages.removeFirst(); seen.add(message.id);
                    if (message.id == id) return message;
                }
                Iap2Packet packet = packet();
                if ((packet.control & 0x80) != 0 || packet.payload == null || packet.payload.length == 0) continue;
                phoneSequence = packet.sequence;
                input.offer(new Iap2Packet(0x40, sequence, phoneSequence, 0, null).encode());
                messages.addAll(csm.feed(packet.payload));
            }
            throw new AssertionError("Timed out waiting for CSM0x" + Integer.toHexString(id));
        }
        Iap2Packet packet() throws Exception {
            while (packets.isEmpty()) {
                byte[] bytes = output.bytes.poll(4, TimeUnit.SECONDS);
                if (bytes == null) throw new AssertionError("Timed out waiting for phone link packet");
                for (Iap2Packet.Event event : wire.feed(bytes)) if (!event.marker) packets.addLast(event.packet);
            }
            return packets.removeFirst();
        }
    }

    private static final class MemoryInput extends InputStream {
        final BlockingQueue<byte[]> bytes = new LinkedBlockingQueue<>();
        volatile boolean closed; byte[] current; int at;
        void offer(byte[] bytes) throws IOException { if (closed) throw new IOException("Closed input"); this.bytes.add(bytes.clone()); }
        @Override public int read() throws IOException { byte[] one = new byte[1]; int n = read(one, 0, 1); return n < 0 ? -1 : one[0] & 255; }
        @Override public int read(byte[] out, int offset, int size) throws IOException {
            while (!closed && (current == null || at == current.length)) {
                try { current = bytes.poll(100, TimeUnit.MILLISECONDS); at = 0; }
                catch (InterruptedException error) { throw new IOException(error); }
            }
            if (closed) return -1;
            int count = Math.min(size, current.length - at); System.arraycopy(current, at, out, offset, count); at += count; return count;
        }
        @Override public void close() { closed = true; }
    }
    private static final class MemoryOutput extends OutputStream {
        final BlockingQueue<byte[]> bytes = new LinkedBlockingQueue<>(); volatile boolean closed;
        @Override public void write(int value) throws IOException { write(new byte[] {(byte) value}); }
        @Override public void write(byte[] value, int offset, int size) throws IOException {
            if (closed) throw new IOException("Closed output"); bytes.add(Arrays.copyOfRange(value, offset, offset + size));
        }
        @Override public void close() { closed = true; }
    }
    private static void yes(boolean condition, String name) { if (!condition) throw new AssertionError(name); checks++; }
    private static void rejects(Runnable action, String name) {
        try { action.run(); } catch (IllegalArgumentException expected) { checks++; return; }
        throw new AssertionError(name + " accepted");
    }
}
