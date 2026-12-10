/* SPDX-License-Identifier: GPL-3.0-only
 * Adapted from ezn24/DroidCar revision 1325ea70bff4a7027f425f157414e92d09fa63e6,
 * iap2/Iap2SenderSession.kt, Iap2MessageIds.kt and CarPlayAvailability.kt.
 * Peer certificate/signature verification is deliberately NOT claimed here.
 */
package app.gearslip.carplay;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phone-side wireless iAP2 bring-up over an already paired RFCOMM stream.
 * Owns the supplied streams until close. The caller owns Bluetooth discovery,
 * pairing, Wi-Fi consent/join, mDNS and the AirPlay session. Bluetooth remains
 * alive after credentials and endpoints are delivered.
 *
 * Accessory authentication here is a bounded certificate/challenge exchange,
 * followed by the reference sender's self-reported AA05 result. It proves peer
 * responsiveness, NOT certificate-chain validity or signature authenticity.
 */
public final class Iap2WirelessSession implements Closeable, Runnable {
    public interface Listener {
        void onWifiCredentials(WifiConfig config);
        void onEndpoint(Endpoint endpoint);
        void onStatus(String status);
        default void onError(Exception error) {}
    }

    public static final class WifiConfig {
        public final String ssid, passphrase;
        public final int securityType, channel;
        public WifiConfig(String ssid, String passphrase, int securityType, int channel) {
            if (ssid == null || ssid.isEmpty() || ssid.getBytes(StandardCharsets.UTF_8).length > 32
                    || passphrase == null || passphrase.getBytes(StandardCharsets.UTF_8).length > 64
                    || ssid.indexOf(0) >= 0 || passphrase.indexOf(0) >= 0
                    || securityType < 0 || securityType > 4 || channel < 0 || channel > 196) {
                throw new IllegalArgumentException("Unsupported Wi-Fi credential fields");
            }
            this.ssid = ssid; this.passphrase = passphrase; this.securityType = securityType; this.channel = channel;
        }
        // Intentionally no toString: credentials must not reach logs by accident.
    }

    public static final class Endpoint {
        /** Empty host/zero port means discovery must complete the endpoint; no address is invented. */
        public final String host;
        public final int port;
        public final String publicKey, sourceVersion, deviceIdentifier;
        public final List<String> ipAddresses;
        public final boolean peerIdentityVerified = false;
        Endpoint(String host, int port, String publicKey, String sourceVersion, String deviceIdentifier, List<String> addresses) {
            this.host = host; this.port = port; this.publicKey = publicKey;
            this.sourceVersion = sourceVersion; this.deviceIdentifier = deviceIdentifier;
            ipAddresses = Collections.unmodifiableList(new ArrayList<>(addresses));
        }
    }

    private enum Stage { LINK, IDENTIFY, CERTIFICATE, SIGNATURE, WIFI, RUNNING }
    private static final int[] CHALLENGE_LENGTHS = {32, 20, 16};
    private final InputStream input;
    private final OutputStream output;
    private final String localMac;
    private final Listener listener;
    private final Iap2Link link = new Iap2Link();
    private Iap2Packet.CsmDecoder csm = new Iap2Packet.CsmDecoder();
    private final BlockingQueue<byte[]> inbound = new ArrayBlockingQueue<>(64);
    private final BlockingQueue<byte[]> outbound = new ArrayBlockingQueue<>(16);
    private final AtomicBoolean started = new AtomicBoolean(), closed = new AtomicBoolean(), wifiConnected = new AtomicBoolean();
    private final AtomicBoolean reannounce = new AtomicBoolean();
    private final SecureRandom random = new SecureRandom();
    private volatile Exception ioFailure;
    private volatile long writeBegan;
    private Thread worker, reader, writer;
    private Stage stage = Stage.LINK;
    private long stageDeadline, nextWifiRequest, nextAvailability;
    private int challengeAttempt, wifiRequests, availabilityRequests, seenRestarts;
    private WifiConfig wifi;
    private boolean wifiAnnounced, endpointDelivered;

    public Iap2WirelessSession(InputStream input, OutputStream output, String localBluetoothMac, Listener listener) {
        if (input == null || output == null || listener == null) throw new IllegalArgumentException("Streams and listener required");
        localMac = validateBluetoothMac(localBluetoothMac);
        this.input = input; this.output = output; this.listener = listener;
    }

    public static String validateBluetoothMac(String value) {
        if (value == null || !value.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")) {
            throw new IllegalArgumentException("The phone's real Bluetooth MAC is required");
        }
        String mac = value.toUpperCase(Locale.US);
        if (mac.equals("02:00:00:00:00:00") || mac.equals("00:00:00:00:00:00") || mac.equals("FF:FF:FF:FF:FF:FF")
                || (Integer.parseInt(mac.substring(0, 2), 16) & 1) != 0) {
            throw new IllegalArgumentException("A real unicast Bluetooth MAC is required; placeholders cannot be used");
        }
        return mac;
    }

    /** Nonblocking. Listener callbacks occur on the owned protocol worker. */
    public synchronized void start() {
        if (!started.compareAndSet(false, true)) throw new IllegalStateException("Session already started");
        if (closed.get()) throw new IllegalStateException("Session is closed");
        worker = new Thread(this::work, "carplay-iap2"); worker.setDaemon(true); worker.start();
    }

    /** Blocking alternative for callers that already own a background thread. */
    @Override public void run() {
        if (!started.compareAndSet(false, true)) throw new IllegalStateException("Session already started");
        worker = Thread.currentThread(); work();
    }

    /** Call only after Android confirmed connection to the accessory's Wi-Fi network. */
    public void markWifiConnected() { if (wifiConnected.getAndSet(true)) reannounce.set(true); }
    public boolean isClosed() { return closed.get(); }
    public boolean isLinkReady() { return link.isReady(); }

    private void work() {
        try {
            if (closed.get()) return;
            reader = new Thread(this::readLoop, "carplay-iap2-reader"); reader.setDaemon(true); reader.start();
            writer = new Thread(this::writeLoop, "carplay-iap2-writer"); writer.setDaemon(true); writer.start();
            long now = now(); link.start(now); stageDeadline = now + 20000;
            long nextLinkDiagnostic = now + 3000;
            listener.onStatus("Waiting for peer iAP2 synchronization");
            while (!closed.get()) {
                if (ioFailure != null) throw ioFailure;
                byte[] chunk = inbound.poll(100, TimeUnit.MILLISECONDS);
                now = now();
                if (chunk != null) link.feed(chunk, now);
                link.tick(now);
                if (link.state() == Iap2Link.State.DEAD) throw new IOException(link.failure());
                if (!link.isReady() && now >= nextLinkDiagnostic) {
                    listener.onStatus("iAP2 negotiation: " + link.diagnostics());
                    nextLinkDiagnostic = now + 3000;
                }
                if (link.peerRestarts() != seenRestarts) {
                    seenRestarts = link.peerRestarts(); stage = Stage.LINK; csm = new Iap2Packet.CsmDecoder();
                    stageDeadline = now + 20000; wifiAnnounced = false; endpointDelivered = false;
                    wifiRequests = 0; availabilityRequests = 0; nextWifiRequest = 0; nextAvailability = 0;
                    listener.onStatus("Peer restarted iAP2; repeating identification");
                }
                if (link.isReady() && stage == Stage.LINK) {
                    send(0x1d00, new byte[0], true, now); stage = Stage.IDENTIFY; stageDeadline = now + 10000;
                    listener.onStatus("iAP2 ready; requesting accessory identification");
                }
                for (byte[] fragment : link.takeControl()) {
                    for (Iap2Packet.Message message : csm.feed(fragment)) handle(message, now);
                }
                advance(now);
                for (byte[] packet : link.takeOutput()) {
                    if (!outbound.offer(packet)) throw new IOException("RFCOMM output queue exceeded bound");
                }
                if (writeBegan != 0 && now - writeBegan > 10000) throw new IOException("RFCOMM write deadline expired");
            }
        } catch (Exception error) {
            if (!closed.get()) {
                listener.onStatus("Wireless iAP2 stopped: " + error.getClass().getSimpleName());
                listener.onError(error);
            }
        } finally { close(); }
    }

    private void readLoop() {
        byte[] buffer = new byte[4096];
        try {
            while (!closed.get()) {
                int size = input.read(buffer);
                if (size < 0) throw new IOException("Peer closed RFCOMM");
                if (size > 0 && !inbound.offer(Arrays.copyOf(buffer, size))) throw new IOException("RFCOMM input queue exceeded bound");
            }
        } catch (Exception error) { if (!closed.get()) ioFailure = error; }
    }

    private void writeLoop() {
        try {
            while (!closed.get()) {
                byte[] bytes = outbound.poll(100, TimeUnit.MILLISECONDS);
                if (bytes == null) continue;
                writeBegan = now(); output.write(bytes); output.flush(); writeBegan = 0;
            }
        } catch (Exception error) { if (!closed.get()) ioFailure = error; }
    }

    private void handle(Iap2Packet.Message message, long now) throws IOException {
        List<Iap2Packet.Param> params = Iap2Packet.parameters(message.body);
        switch (message.id) {
            case 0x1d01:
                if (stage != Stage.IDENTIFY) break;
                send(0x1d02, new byte[0], true, now);
                send(0xaa00, new byte[0], true, now);
                stage = Stage.CERTIFICATE; stageDeadline = now + 10000;
                listener.onStatus("Accessory identified; requesting its certificate");
                break;
            case 0x1d03:
                throw new IOException("Accessory rejected identification");
            case 0xaa01:
                if (stage != Stage.CERTIFICATE) break;
                byte[] certificate = required(params, 0);
                if (certificate.length == 0 || certificate.length > 16384) throw new IOException("Invalid accessory certificate length");
                challengeAttempt = 0; sendChallenge(now);
                listener.onStatus("Accessory certificate received; cryptographic verification is unavailable in this PoC");
                break;
            case 0xaa03:
                if (stage != Stage.SIGNATURE) break;
                byte[] signature = required(params, 0);
                if (signature.length == 0 || signature.length > 4096) throw new IOException("Invalid accessory signature length");
                send(0xaa05, new byte[0], true, now);
                sendGreetings(now);
                requestWifi(now);
                stage = Stage.WIFI; stageDeadline = now + 120000;
                listener.onStatus("Accessory challenge answered; peer identity remains cryptographically unverified");
                break;
            case 0xaa04:
                if (stage != Stage.SIGNATURE || ++challengeAttempt >= CHALLENGE_LENGTHS.length) {
                    throw new IOException("Accessory authentication exchange failed");
                }
                sendChallenge(now);
                break;
            case 0xaa02:
                throw new IOException("Accessory requested unsupported phone-side signature generation");
            case 0x5703:
                if (stage != Stage.WIFI && stage != Stage.RUNNING) break;
                deliverWifi(parseWifi(params));
                break;
            case 0x5702:
                if (wifi != null) send(0x5703, Iap2Packet.concat(Iap2Packet.text(1, wifi.ssid),
                        Iap2Packet.text(2, wifi.passphrase), Iap2Packet.u8(3, wifi.securityType),
                        Iap2Packet.u8(4, wifi.channel)), true, now);
                break;
            case 0x4301:
                if (stage != Stage.WIFI && stage != Stage.RUNNING) break;
                Iap2Packet.Param group = Iap2Packet.find(params, 1);
                List<Iap2Packet.Param> wireless = group == null ? Collections.emptyList() : Iap2Packet.parameters(group.value);
                if (wifi == null) {
                    WifiConfig carried = parseWirelessWifi(wireless);
                    if (carried != null) deliverWifi(carried);
                }
                Endpoint endpoint = parseEndpoint(params, wireless);
                send(0x4e0e, Iap2Packet.text(0, localMac), false, now);
                endpointDelivered = true; stage = Stage.RUNNING;
                listener.onEndpoint(endpoint);
                listener.onStatus("Accessory session endpoint received; Bluetooth remains active");
                break;
            case 0x6800:
                send(0x6801, Iap2Packet.concat(Iap2Packet.u16(0, 0), Iap2Packet.param(1, new byte[] {0})), true, now);
                break;
            default:
                // Subscription and optional EA/media messages do not block bring-up.
                break;
        }
    }

    private void advance(long now) throws IOException {
        if (reannounce.getAndSet(false)) {
            wifiAnnounced = false; endpointDelivered = false; availabilityRequests = 0; nextAvailability = 0;
        }
        if (stage == Stage.SIGNATURE && now >= stageDeadline) {
            if (++challengeAttempt >= CHALLENGE_LENGTHS.length) throw new IOException("Accessory did not answer the bounded challenge exchange");
            sendChallenge(now);
        } else if ((stage == Stage.LINK || stage == Stage.IDENTIFY || stage == Stage.CERTIFICATE) && now >= stageDeadline) {
            throw new IOException("Wireless iAP2 identification deadline expired");
        }
        if (stage != Stage.WIFI && stage != Stage.RUNNING) return;
        if (wifi == null && wifiRequests < 3 && now >= nextWifiRequest) requestWifi(now);
        if (wifiConnected.get() && !wifiAnnounced) {
            wifiAnnounced = true; announceAvailability(now);
            send(0x4e0e, Iap2Packet.text(0, localMac), false, now);
            listener.onStatus("Wi-Fi connection confirmed; announcing CarPlay availability");
        }
        // Newer receivers carry AP details in 4301 instead of replying to 5702.
        if (!endpointDelivered && now >= nextAvailability && availabilityRequests < 3
                && (wifiConnected.get() || wifiRequests >= 3)) announceAvailability(now);
        if (stage == Stage.WIFI && now >= stageDeadline) {
            // Once Wi-Fi is available, leave Bluetooth alive for mDNS/control invitation.
            if (wifi != null || wifiConnected.get()) {
                stage = Stage.RUNNING;
                listener.onStatus("Waiting for Wi-Fi discovery/control invitation; Bluetooth remains active");
            } else throw new IOException("Accessory supplied no Wi-Fi credentials or session endpoint");
        }
    }

    private void sendChallenge(long now) {
        byte[] challenge = new byte[CHALLENGE_LENGTHS[challengeAttempt]]; random.nextBytes(challenge);
        send(0xaa02, Iap2Packet.param(0, challenge), true, now);
        stage = Stage.SIGNATURE; stageDeadline = now + 3000;
    }
    private void requestWifi(long now) {
        send(0x5702, new byte[0], true, now); wifiRequests++; nextWifiRequest = now + (wifiRequests == 1 ? 1500 : 6000);
        if (nextAvailability == 0) nextAvailability = now + 8000;
    }
    private void announceAvailability(long now) {
        send(0x4300, availabilityBody(localMac), false, now); availabilityRequests++; nextAvailability = now + 5000;
    }
    public static byte[] availabilityBody(String mac) {
        return Iap2Packet.group(1, Iap2Packet.u8(0, 1), Iap2Packet.text(1, validateBluetoothMac(mac)));
    }
    private void sendGreetings(long now) {
        send(0x4e0d, Iap2Packet.u8(0, 1), true, now);
        send(0x4e0a, Iap2Packet.text(0, "en-US"), true, now);
        send(0x4e09, Iap2Packet.text(0, "CarPlay PoC"), true, now);
        long millis = System.currentTimeMillis();
        byte[] epoch = ByteBuffer.allocate(8).putLong(millis / 1000).array();
        int zone = TimeZone.getDefault().getOffset(millis) / 60000;
        send(0x4e0b, Iap2Packet.concat(Iap2Packet.param(0, epoch), Iap2Packet.u16(1, zone & 65535), Iap2Packet.u8(2, 0)), true, now);
        send(0x4e0c, Iap2Packet.text(0, UUID.nameUUIDFromBytes(localMac.getBytes(StandardCharsets.UTF_8)).toString().toUpperCase(Locale.US)), true, now);
    }
    private void send(int id, byte[] body, boolean awaitAcknowledgement, long now) {
        link.sendControl(Iap2Packet.message(id, body), awaitAcknowledgement, now);
    }
    private void deliverWifi(WifiConfig config) {
        boolean changed = wifi == null || !wifi.ssid.equals(config.ssid) || !wifi.passphrase.equals(config.passphrase)
                || wifi.securityType != config.securityType || wifi.channel != config.channel;
        wifi = config;
        if (changed) {
            listener.onStatus("Accessory Wi-Fi credentials received; awaiting Android network confirmation");
            listener.onWifiCredentials(config);
        }
    }

    public static WifiConfig parseWifi(List<Iap2Packet.Param> params) {
        return new WifiConfig(text(params, 1, ""), text(params, 2, ""), single(params, 3, 0), single(params, 4, 0));
    }
    public static Endpoint parseEndpoint(List<Iap2Packet.Param> params, List<Iap2Packet.Param> wireless) {
        List<String> addresses = new ArrayList<>();
        for (Iap2Packet.Param param : wireless) {
            if (param.id != 3) continue;
            try { String address = param.text(); if (numericAddress(address)) addresses.add(address); }
            catch (IllegalArgumentException ignored) { /* A single-byte param 3 may be a security enum. */ }
        }
        String host = "";
        for (String address : addresses) if (address.indexOf(':') < 0) { host = address; break; }
        if (host.isEmpty() && !addresses.isEmpty()) host = addresses.get(0);
        int port = 0;
        Iap2Packet.Param portParam = Iap2Packet.find(params, 2);
        if (portParam != null) {
            if (portParam.value.length != 4) throw new IllegalArgumentException("Invalid AirPlay port field");
            long value = ByteBuffer.wrap(portParam.value).getInt() & 0xffffffffL;
            if (value > 65535) throw new IllegalArgumentException("Invalid AirPlay port"); port = (int) value;
        }
        return new Endpoint(host, port, text(params, 4, null), text(params, 5, null), text(params, 3, null), addresses);
    }
    private static WifiConfig parseWirelessWifi(List<Iap2Packet.Param> params) {
        List<Iap2Packet.Param> ordered = new ArrayList<>(params); ordered.sort((a, b) -> Integer.compare(a.id, b.id));
        List<String> strings = new ArrayList<>();
        for (Iap2Packet.Param param : ordered) {
            try { String value = param.text(); if (!value.isEmpty() && !numericAddress(value)) strings.add(value); }
            catch (IllegalArgumentException ignored) {}
        }
        if (strings.isEmpty()) return null;
        int security = single(params, 4, -1);
        if (security < 0 || security > 4) security = single(params, 3, 0);
        if (security < 0 || security > 4) security = 0;
        int channel = single(params, 2, 0);
        if (channel < 1 || channel > 196) {
            int alternate = single(params, 4, 0);
            if (alternate < 1 || alternate > 196 || alternate == security) alternate = single(params, 3, 0);
            channel = alternate >= 1 && alternate <= 196 && alternate != security ? alternate : 0;
        }
        return new WifiConfig(strings.get(0), strings.size() > 1 ? strings.get(1) : "", security, channel);
    }
    private static boolean numericAddress(String value) {
        if (value.indexOf(':') >= 0) {
            if (value.length() > 80) return false;
            String address = value;
            int zone = address.indexOf('%');
            if (zone >= 0) {
                if (!address.substring(zone + 1).matches("[A-Za-z0-9_.-]{1,32}")) return false;
                address = address.substring(0, zone);
            }
            if (address.indexOf('.') >= 0) {
                int lastColon = address.lastIndexOf(':');
                if (lastColon < 0 || !numericAddress(address.substring(lastColon + 1))) return false;
                address = address.substring(0, lastColon + 1) + "0:0";
            }
            int compressed = address.indexOf("::");
            if (compressed >= 0 && address.indexOf("::", compressed + 1) >= 0) return false;
            if (address.startsWith(":") && !address.startsWith("::")) return false;
            if (address.endsWith(":") && !address.endsWith("::")) return false;
            int groups = 0;
            for (String part : address.split(":", -1)) {
                if (part.isEmpty()) continue;
                if (!part.matches("[0-9a-fA-F]{1,4}")) return false;
                groups++;
            }
            return compressed >= 0 ? groups < 8 : groups == 8;
        }
        if (!value.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
        for (String part : value.split("\\.")) if (Integer.parseInt(part) > 255) return false;
        return true;
    }
    private static byte[] required(List<Iap2Packet.Param> params, int id) throws IOException {
        Iap2Packet.Param param = Iap2Packet.find(params, id);
        if (param == null) throw new IOException("Accessory response omitted a required parameter"); return param.value;
    }
    private static String text(List<Iap2Packet.Param> params, int id, String fallback) {
        Iap2Packet.Param param = Iap2Packet.find(params, id); return param == null ? fallback : param.text();
    }
    private static int single(List<Iap2Packet.Param> params, int id, int fallback) {
        Iap2Packet.Param param = Iap2Packet.find(params, id);
        return param == null || param.value.length != 1 ? fallback : param.value[0] & 255;
    }
    private static long now() { return System.nanoTime() / 1000000L; }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        link.close();
        try { input.close(); } catch (IOException ignored) {}
        try { output.close(); } catch (IOException ignored) {}
        if (reader != null) reader.interrupt(); if (writer != null) writer.interrupt();
        if (worker != null && worker != Thread.currentThread()) worker.interrupt();
        inbound.clear(); outbound.clear();
    }
}
