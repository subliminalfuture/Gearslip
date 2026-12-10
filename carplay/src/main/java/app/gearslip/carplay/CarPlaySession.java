/* SPDX-License-Identifier: GPL-3.0-only
 * HAP profile flow additionally adapted from DroidCar AirPlayClient.kt,
 * revision1325ea70bff4a7027f425f157414e92d09fa63e6 (GPL-3.0).
 */
package app.gearslip.carplay;

import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.SocketFactory;

/** NETWORK-ONLY CarPlay sender with explicit legacy or HAP paired profiles.
 * The endpoint must already be reachable: USB role switching, NCM, iAP2,
 * wireless Bluetooth/Wi-Fi bootstrap are outside this class.
 *
 * Protocol translation from OrangeCar (GPL-3.0), commit
 * 31a4625c6e6e8d7de2cc5a53d4ec28b437dfcbdd, carplay/src/airplay/
 * carplay_session.rs and hid.rs. No vendor firmware is loaded or executed.
 */
public final class CarPlaySession implements Closeable {
    public interface DatagramBinder { void bind(DatagramSocket socket) throws IOException; }
    public enum Profile { LEGACY_NO_PAIRING, HAP }
    public static final class Options {
        public final Profile profile;
        public final CarPlayPairing.Identity identity;
        public final byte[] receiverPublicKey;
        public final String bluetoothAddress;
        public final SocketFactory socketFactory;
        public final DatagramBinder datagramBinder;
        public Options(Profile profile, CarPlayPairing.Identity identity, byte[] receiverPublicKey, String bluetoothAddress) {
            this(profile, identity, receiverPublicKey, bluetoothAddress, SocketFactory.getDefault(), socket -> {});
        }
        public Options(Profile profile, CarPlayPairing.Identity identity, byte[] receiverPublicKey, String bluetoothAddress,
                       SocketFactory socketFactory, DatagramBinder datagramBinder) {
            if (profile == null || receiverPublicKey != null && receiverPublicKey.length != 32)
                throw new IllegalArgumentException("Invalid session profile/receiver key");
            if (profile == Profile.HAP && (identity == null || bluetoothAddress == null
                    || !bluetoothAddress.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")))
                throw new IllegalArgumentException("HAP requires persistent identity and local Bluetooth address");
            this.profile = profile; this.identity = identity;
            this.receiverPublicKey = receiverPublicKey == null ? null : receiverPublicKey.clone();
            this.bluetoothAddress = bluetoothAddress;
            if (socketFactory == null || datagramBinder == null) throw new IllegalArgumentException("Socket routing required");
            this.socketFactory = socketFactory; this.datagramBinder = datagramBinder;
        }
    }
    public interface Listener {
        void onStatus(String status);
        void onTouch(int action, float normalizedX, float normalizedY);
        void onKeyFrameRequested();
        default void onError(IOException error) {}
    }
    public static final class VideoSpec {
        public final int width, height, fps;
        VideoSpec(int width, int height, int fps) { this.width = width; this.height = height; this.fps = fps; }
    }
    private final String host;
    private final int port;
    private final Listener listener;
    private final Options options;
    private final long clockWallMillis = System.currentTimeMillis();
    private final long clockNanos = System.nanoTime();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object dataLock = new Object();
    private final Map<String, TouchLayout> touchDevices = new HashMap<>();
    private final Set<String> hidDevices = new LinkedHashSet<>();
    private int touchDiagnostics;
    private final ScheduledExecutorService tasks = Executors.newScheduledThreadPool(3, r -> {
        Thread thread = new Thread(r, "carplay-session-task"); thread.setDaemon(true); return thread;
    });
    private volatile RtspConnection control, events;
    private volatile Socket dataSocket;
    private volatile DatagramSocket timing, keepalive;
    private volatile IOException failure;
    private volatile boolean connected, configured, streamSetUp;
    private boolean statsAsBody;
    private String displayUuid;
    private VideoSpec videoSpec;
    private CarPlayVideoPacket packetizer;
    private CarPlayPairedVideoPacket pairedPacketizer;
    private CarPlayPairing.Keys pairingKeys;
    private InetAddress peer;
    private long baseNtp;
    private boolean touchDown;
    private float lastTouchX, lastTouchY;
    private volatile String phase = "TCP connection";

    public CarPlaySession(String host, int port, Listener listener) {
        this(host, port, listener, new Options(Profile.LEGACY_NO_PAIRING, null, null, null));
    }

    public CarPlaySession(String host, int port, Listener listener, Options options) {
        if (host == null || host.trim().isEmpty() || port < 1 || port > 65535 || listener == null)
            throw new IllegalArgumentException("Explicit receiver host/port and listener required");
        if (options == null) throw new IllegalArgumentException("Explicit session options required");
        this.host = host; this.port = port; this.listener = listener; this.options = options;
    }

    public VideoSpec connect() throws IOException {
        checkOpen();
        if (control != null) throw new IOException("Session already used");
        listener.onStatus("Connecting to explicit " + options.profile + " CarPlay endpoint");
        try {
            control = new RtspConnection(host, port, options.socketFactory);
            checkOpen();
            peer = control.socket.getInetAddress();
            if (options.profile == Profile.HAP) pair();
            phase = "initial SETUP";
            timing = datagramSocket();
            timing.setSoTimeout(1000);
            daemon("carplay-timing", this::timingLoop);
            String deviceId = options.bluetoothAddress == null ? "02:47:53:43:50:01" : options.bluetoothAddress;
            Map<String, Object> setup = BinaryPlist.map(
                    "deviceID", deviceId, "macAddress", deviceId,
                    "model", "iPhone8.1", "name", "CarPlay PoC", "osName", "iPhone OS",
                    "osBuildVersion", "19A404", "osVersion", "15.0.2",
                    "sessionUUID", UUID.randomUUID().toString(), "sessionCorrelationUUID", UUID.randomUUID().toString(),
                    "sourceVersion", "566.25.21", "timingPort", timing.getLocalPort(),
                    "statsCollectionEnabled", false, "updateSessionRequest", false, "keepAliveLowPower", true,
                    "isScreenMirroringSession", false, "features", Collections.emptyList());
            if (options.profile == Profile.LEGACY_NO_PAIRING) setup.put("et", 1L);
            Map<String, Object> initial = plistRequest("SETUP", "/setup", setup);
            int eventPort = port(initial.get("eventPort"), "eventPort");
            if (initial.containsKey("keepAlivePort")) startUdpKeepalive(port(initial.get("keepAlivePort"), "keepAlivePort"));

            Map<String, Object> info = plistRequest("GET", "/info", BinaryPlist.map());
            phase = "receiver info and HID setup";
            parseInfo(info);
            events = new RtspConnection(peer.getHostAddress(), eventPort, options.socketFactory);
            if (pairingKeys != null) events.enableEncryption(new CarPlayControlCipher(pairingKeys.eventsRead, pairingKeys.eventsWrite));
            checkOpen();
            daemon("carplay-events", this::eventLoop);
            for (String uuid : hidDevices) {
                events.sendEventCommand(BinaryPlist.encode(BinaryPlist.map("type", "hidSetInputMode", "params",
                        BinaryPlist.map("uuid", uuid, "hidInputMode", 0L))));
            }
            listener.onStatus("HID input enabled for " + hidDevices.size() + " devices; " + touchDevices.size() + " touch layouts recognized");

            request("RECORD", "/", new byte[0]);
            if (initialScreenSync(info)) sendModes(true);
            sendModes(false);
            long streamId = new SecureRandom().nextLong() & Long.MAX_VALUE;
            phase = "screen SETUP";
            if (streamId == 0) streamId = 1;
            Map<String, Object> screen = BinaryPlist.map("streams", Collections.singletonList(BinaryPlist.map(
                    "streamConnectionID", streamId, "type", 110L, "latencyMs", 25L, "uuid", displayUuid)));
            Map<String, Object> accepted = plistRequest("SETUP", "/", screen);
            int dataPort = screenPort(accepted);
            streamSetUp = true;
            if (pairingKeys == null) {
                // et=1 was accepted above. Only explicit legacy mode uses this
                // documented zero master key; there is no paired downgrade.
                packetizer = new CarPlayVideoPacket(streamId, new byte[16], true);
            } else pairedPacketizer = new CarPlayPairedVideoPacket(streamId, pairingKeys.sharedSecret);
            Socket data = options.socketFactory.createSocket();
            dataSocket = data;
            data.connect(new InetSocketAddress(peer, dataPort), 3000);
            data.setTcpNoDelay(true);
            baseNtp = clockNtp();
            checkOpen(); connected = true;
            tasks.scheduleAtFixedRate(() -> {
                if (closed.get()) return;
                try {
                    request("POST", "/feedback", new byte[0]);
                    synchronized (dataLock) { writePacket(keepalivePacket()); }
                } catch (IOException error) { fail(error); }
            }, 0, 1, TimeUnit.SECONDS);
            listener.onStatus(options.profile + " network session ready; head-unit compatibility unverified");
            phase = "streaming";
            return videoSpec;
        } catch (IOException | RuntimeException error) {
            IOException wrapped = error instanceof IOException ? (IOException) error : new IOException("CarPlay session setup failed", error);
            fail(wrapped); throw wrapped;
        }
    }

    public void sendConfig(byte[] annexB) throws IOException {
        checkConnected();
        try {
            synchronized (dataLock) {
                writePacket(pairedPacketizer == null ? packetizer.configuration(annexB, videoSpec.width, videoSpec.height)
                        : pairedPacketizer.configuration(annexB, videoSpec.width, videoSpec.height));
                configured = true;
            }
        } catch (IOException | RuntimeException error) {
            IOException wrapped = new IOException("Video configuration failed", error);
            fail(wrapped); throw wrapped;
        }
    }

    public void sendFrame(byte[] annexB, long ptsUs) throws IOException {
        checkConnected();
        if (!configured) throw new IOException("Video configuration must precede frames");
        if (ptsUs < 0) throw new IOException("Negative video timestamp");
        long ntp = baseNtp + ((ptsUs / 1_000_000L) << 32)
                + ((ptsUs % 1_000_000L) << 32) / 1_000_000L;
        try {
            synchronized (dataLock) { writePacket(pairedPacketizer == null ? packetizer.frame(annexB, ntp) : pairedPacketizer.frame(annexB, ntp)); }
        } catch (IOException | RuntimeException error) {
            IOException wrapped = new IOException("Video frame delivery failed", error);
            fail(wrapped); throw wrapped;
        }
    }

    private void writePacket(byte[] data) throws IOException {
        checkOpen();
        Socket socket = dataSocket;
        if (socket == null) throw new IOException("Screen data channel unavailable");
        ScheduledFuture<?> deadline = tasks.schedule(() -> {
            try { socket.close(); } catch (IOException ignored) {}
        }, 5, TimeUnit.SECONDS);
        try { socket.getOutputStream().write(data); socket.getOutputStream().flush(); }
        finally { deadline.cancel(false); }
    }

    private byte[] keepalivePacket() { return pairedPacketizer == null ? packetizer.keepAlive(statsAsBody) : pairedPacketizer.keepAlive(statsAsBody); }

    private void pair() throws IOException {
        listener.onStatus("HAP pairing: verifying receiver and controller identities");
        if (options.identity.receiverKey() == null) {
            phase = "HAP pair-setup";
            try { CarPlayPairing.setup(this::pairingExchange, options.identity, options.receiverPublicKey); }
            catch (PairingStatusException error) {
                if (error.status != 403 || options.receiverPublicKey == null) throw error;
                // Some head units register the controller through iAP2, reject
                // anonymous SRP setup, and accept direct pair-verify instead.
                // A bootstrap receiver key is mandatory for that fast path.
                control.close();
                control = new RtspConnection(peer.getHostAddress(), port, options.socketFactory);
                checkOpen();
            }
        }
        phase = "fresh HAP pair-verify";
        listener.onStatus("Starting fresh HAP session keys; remembered receiver=" + (options.identity.receiverKey() != null));
        pairingKeys = CarPlayPairing.verify(this::pairingExchange, options.identity, options.receiverPublicKey);
        control.enableEncryption(new CarPlayControlCipher(pairingKeys.controlRead, pairingKeys.controlWrite));
    }

    private byte[] pairingExchange(String path, byte[] body) throws IOException {
        checkOpen();
        RtspConnection.Message reply = control.requestPairing(path, body);
        int status = reply.status();
        if (status < 200 || status >= 300) throw new PairingStatusException(path, status);
        return reply.body;
    }

    private static final class PairingStatusException extends IOException {
        private static final long serialVersionUID = 1L;
        final int status;
        PairingStatusException(String path, int status) { super(path + " rejected: " + status); this.status = status; }
    }

    private RtspConnection.Message request(String method, String path, byte[] body) throws IOException {
        checkOpen();
        RtspConnection current = control;
        if (current == null) throw new IOException("Control connection unavailable");
        RtspConnection.Message reply = current.request(method, path, body);
        if (options.profile == Profile.HAP && (reply.status() == 466 || reply.status() == 470))
            throw new IOException(method + " " + path + ": receiver requires additional authentication/key management beyond this HAP profile");
        reply.requireSuccess(method + " " + path);
        return reply;
    }

    private Map<String, Object> plistRequest(String method, String path, Object body) throws IOException {
        return BinaryPlist.dictionary(BinaryPlist.decode(request(method, path, BinaryPlist.encode(body)).body));
    }

    private void parseInfo(Map<String, Object> info) throws IOException {
        Object displays = info.get("displays");
        if (!(displays instanceof List) || ((List<?>) displays).isEmpty()) throw new IOException("Receiver provided no display");
        Map<String, Object> display = BinaryPlist.dictionary(((List<?>) displays).get(0));
        long width = BinaryPlist.number(display.get("widthPixels"), BinaryPlist.number(display.get("width"), 0));
        long height = BinaryPlist.number(display.get("heightPixels"), BinaryPlist.number(display.get("height"), 0));
        long fps = BinaryPlist.number(display.get("maxFPS"), 30);
        if (width < 64 || width > 1920 || height < 64 || height > 1080 || (width & 1) != 0 || (height & 1) != 0 || fps < 1 || fps > 60)
            throw new IOException("Unsupported receiver display dimensions/frame rate");
        Object displayId = display.get("uuid");
        if (!(displayId instanceof String) || ((String) displayId).isEmpty()) throw new IOException("Receiver display UUID missing");
        displayUuid = (String) displayId;
        videoSpec = new VideoSpec((int) width, (int) height, (int) fps);
        statsAsBody = Boolean.TRUE.equals(info.get("keepAliveSendStatsAsBody"));
        for (String key : new String[] {"hidDevices", "hids", "hid"}) {
            Object devices = info.get(key);
            if (!(devices instanceof List)) continue;
            for (Object device : (List<?>) devices) {
                Map<String, Object> fields = BinaryPlist.dictionary(device);
                String uuid = deviceId(fields.get("uuid"));
                if (uuid == null || hidDevices.size() >= 32) continue;
                hidDevices.add(uuid);
                if (fields.get("hidDescriptor") instanceof byte[]) {
                    byte[] descriptor = (byte[]) fields.get("hidDescriptor");
                    TouchLayout layout = TouchLayout.parse(descriptor);
                    if (layout != null) touchDevices.put(uuid, layout);
                    listener.onStatus("HID device " + uuid + ": descriptor=" + descriptor.length + " bytes, touch=" + (layout != null)
                            + ", descriptorPrefix=" + hexPrefix(descriptor, 256));
                } else listener.onStatus("HID device " + uuid + ": receiver omitted descriptor");
            }
        }
    }

    private static int port(Object value, String name) throws IOException {
        long number = BinaryPlist.number(value, 0);
        if (number < 1 || number > 65535) throw new IOException("Invalid/missing " + name);
        return (int) number;
    }

    private static int screenPort(Map<String, Object> reply) throws IOException {
        Object streams = reply.get("streams");
        if (streams instanceof List) for (Object value : (List<?>) streams) {
            Map<String, Object> stream = BinaryPlist.dictionary(value);
            if (BinaryPlist.number(stream.get("type"), -1) == 110) return port(stream.get("dataPort"), "screen dataPort");
        }
        throw new IOException("Screen SETUP response has no type-110 stream");
    }

    private static boolean initialScreenSync(Map<String, Object> info) throws IOException {
        Object modes = info.get("modes");
        if (!(modes instanceof Map)) return false;
        Object resources = BinaryPlist.dictionary(modes).get("resources");
        if (resources instanceof List) for (Object resource : (List<?>) resources) {
            Map<String, Object> r = BinaryPlist.dictionary(resource);
            if (BinaryPlist.number(r.get("resourceID"), -1) == 1 && BinaryPlist.number(r.get("takeConstraint"), -1) == 100) return true;
        }
        return false;
    }

    private Map<String, Object> modes(boolean screenWithCar) {
        return BinaryPlist.map("resources", Arrays.asList(
                BinaryPlist.map("resourceID", 1L, "entity", screenWithCar ? 2L : 1L, "permanentEntity", screenWithCar ? 2L : 1L),
                BinaryPlist.map("resourceID", 2L, "entity", 2L, "permanentEntity", 2L)),
                "appStates", Arrays.asList(
                BinaryPlist.map("appStateID", 2L, "entity", 0L),
                BinaryPlist.map("appStateID", 3L, "entity", 0L),
                BinaryPlist.map("appStateID", 1L, "entity", 0L, "speechMode", -1L)));
    }

    private void sendModes(boolean screenWithCar) throws IOException {
        request("POST", "/command", BinaryPlist.encode(BinaryPlist.map("type", "modesChanged", "params", modes(screenWithCar))));
    }

    private void eventLoop() {
        try {
            while (!closed.get()) {
                RtspConnection.Message event = events.readEvent();
                if (closed.get()) return;
                if (event.firstLine.startsWith("RTSP/1.0 ") || event.firstLine.startsWith("HTTP/1.1 ")) {
                    listener.onStatus("HID event command response: " + event.status());
                    continue; // A response is never answered: doing so creates a reply loop.
                }
                if (event.firstLine.startsWith("OPTIONS ")) {
                    events.replyEvent(event, new byte[0]);
                    continue;
                }
                if (!event.firstLine.equals("POST /command RTSP/1.0") && !event.firstLine.equals("POST /command HTTP/1.1"))
                    throw new IOException("Unsupported event request target");
                Map<String, Object> command = BinaryPlist.dictionary(BinaryPlist.decode(event.body));
                Object type = command.get("type");
                Map<String, Object> response = BinaryPlist.map("status", 0L);
                boolean modesChanged = false;
                if ("forceKeyFrame".equals(type)) listener.onKeyFrameRequested();
                else if ("hidSendReport".equals(type)) touch(command);
                else if ("changeModes".equals(type)) {
                    boolean supported = audioOnlyChange(command.get("params"));
                    response = supported ? BinaryPlist.map("status", 0L, "params", modes(false)) : BinaryPlist.map("status", 1L);
                    modesChanged = supported && connected;
                } else if ("requestUI".equals(type)) {
                    modesChanged = connected;
                    listener.onKeyFrameRequested();
                } else response = BinaryPlist.map("status", 1L);
                events.replyEvent(event, BinaryPlist.encode(response));
                if (modesChanged) sendModes(false);
            }
        } catch (IOException | RuntimeException error) {
            if (!closed.get()) fail(new IOException("CarPlay event channel failed", error));
        }
    }

    private static boolean audioOnlyChange(Object params) throws IOException {
        if (!(params instanceof Map)) return false;
        Object resources = BinaryPlist.dictionary(params).get("resources");
        if (!(resources instanceof List)) return false;
        for (Object resource : (List<?>) resources) {
            Map<String, Object> r = BinaryPlist.dictionary(resource);
            if (BinaryPlist.number(r.get("resourceID"), -1) != 2) return false;
            long transfer = BinaryPlist.number(r.get("transferType"), -1);
            if (transfer != 3 && transfer != 4) return false;
        }
        return true;
    }

    private void touch(Map<String, Object> command) {
        Map<String, Object> fields = command;
        if (command.get("params") instanceof Map) {
            @SuppressWarnings("unchecked") Map<String, Object> params = (Map<String, Object>) command.get("params");
            fields = params;
        }
        String uuid = deviceId(fields.get("uuid"));
        TouchLayout layout = touchDevices.get(uuid);
        Object report = fields.get("hidReport");
        if (touchDiagnostics++ < 8) listener.onStatus("HID input: device=" + uuid + ", bytes="
                + (report instanceof byte[] ? ((byte[]) report).length : -1) + ", knownTouch=" + (layout != null)
                + (report instanceof byte[] ? ", reportPrefix=" + hexPrefix((byte[]) report, 32) : ""));
        if (layout == null || !(report instanceof byte[])) return;
        float[] point = layout.decode((byte[]) report);
        if (point == null) return;
        boolean down = point[0] != 0;
        if (!down && touchDown && point[1] == 0 && point[2] == 0) { point[1] = lastTouchX; point[2] = lastTouchY; }
        int action = down ? touchDown ? 2 : 0 : 1;
        if (down || touchDown) listener.onTouch(action, point[1], point[2]);
        if (down) { lastTouchX = point[1]; lastTouchY = point[2]; }
        touchDown = down;
    }

    private static String deviceId(Object value) {
        if (value instanceof String) return ((String) value).isEmpty() || ((String) value).length() > 128 ? null : (String) value;
        if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte)
            return Long.toString(((Number) value).longValue());
        return null;
    }
    private static String hexPrefix(byte[] data, int limit) {
        StringBuilder out = new StringBuilder();
        for (int n = 0; n < Math.min(data.length, limit); n++) out.append(String.format(java.util.Locale.ROOT, "%02x", data[n] & 255));
        return out.toString();
    }

    private DatagramSocket datagramSocket() throws IOException {
        DatagramSocket socket = new DatagramSocket(null);
        try {
            options.datagramBinder.bind(socket);
            socket.bind(new InetSocketAddress(control.socket.getLocalAddress(), 0));
            return socket;
        } catch (IOException | RuntimeException error) { socket.close(); throw error; }
    }

    private void startUdpKeepalive(int destinationPort) throws IOException {
        keepalive = datagramSocket();
        tasks.scheduleAtFixedRate(() -> {
            if (closed.get()) return;
            byte[] bytes = new byte[4];
            try { keepalive.send(new DatagramPacket(bytes, bytes.length, peer, destinationPort)); }
            catch (IOException error) { if (!closed.get()) fail(error); }
        }, 0, 1, TimeUnit.SECONDS);
    }

    private void timingLoop() {
        byte[] buffer = new byte[2048];
        while (!closed.get()) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                timing.receive(packet);
                if (!packet.getAddress().equals(peer)) continue;
                byte[] reply = timingReply(Arrays.copyOf(buffer, packet.getLength()), clockNtp());
                if (reply != null) timing.send(new DatagramPacket(reply, reply.length, packet.getSocketAddress()));
            } catch (SocketTimeoutException ignored) {
                // Idle timing sockets are normal; close() terminates this loop.
            } catch (IOException error) { if (!closed.get()) fail(error); return; }
        }
    }

    public static byte[] timingReply(byte[] request, long ntp) {
        if (request == null || request.length < 32 || (request[0] & 0xc0) != 0x80
                || (request[1] & 255) != 0xd2 || request[2] != 0 || request[3] != 7) return null;
        byte[] reply = new byte[32]; reply[0] = (byte) 0x80; reply[1] = (byte) 0xd3; reply[3] = 7;
        System.arraycopy(request, 24, reply, 8, 8);
        ByteBuffer.wrap(reply).order(ByteOrder.BIG_ENDIAN).putLong(16, ntp).putLong(24, ntp);
        return reply;
    }

    static long ntpMillis(long unixMillis) {
        long seconds = Math.floorDiv(unixMillis, 1000) + 2208988800L;
        long fraction = Math.floorMod(unixMillis, 1000) * 0x100000000L / 1000;
        return (seconds << 32) | fraction;
    }

    private long clockNtp() { return ntpMillis(clockWallMillis + (System.nanoTime() - clockNanos) / 1_000_000L); }

    private void checkConnected() throws IOException { checkOpen(); if (!connected) throw new IOException("CarPlay network session is not ready"); }
    private void checkOpen() throws IOException {
        if (failure != null) throw failure;
        if (closed.get() || Thread.currentThread().isInterrupted()) throw new IOException("CarPlay session stopped");
    }
    private void fail(IOException error) {
        // Graceful close owns the control socket until TEARDOWN completes.
        // Feedback/encoder writes interrupted by that close must not abort it.
        // The same CAS arbitrates real failures against user cancellation.
        if (!closed.compareAndSet(false, true)) return;
        IOException staged = new IOException("CarPlay " + phase + ": " + error.getMessage(), error);
        failure = staged;
        abort();
        try { listener.onStatus(staged.getMessage()); } catch (RuntimeException ignored) {}
        try { listener.onError(staged); } catch (RuntimeException ignored) {}
    }
    private void abort() {
        closed.set(true); connected = false; tasks.shutdownNow();
        closeQuietly(dataSocket); closeQuietly(events); closeQuietly(control);
        DatagramSocket t = timing, k = keepalive;
        if (t != null) t.close(); if (k != null) k.close();
    }
    private static void closeQuietly(Closeable item) { if (item != null) try { item.close(); } catch (IOException ignored) {} }
    private static void daemon(String name, Runnable action) { Thread thread = new Thread(action, name); thread.setDaemon(true); thread.start(); }

    @Override public void close() throws IOException {
        if (closed.getAndSet(true)) return;
        connected = false;
        tasks.shutdownNow();
        closeQuietly(dataSocket);
        IOException error = null;
        try {
            if (control != null && streamSetUp) {
                RtspConnection.Message reply = control.request("TEARDOWN", "/", BinaryPlist.encode(BinaryPlist.map(
                        "streams", Collections.singletonList(BinaryPlist.map("type", 110L, "uuid", displayUuid)))));
                reply.requireSuccess("TEARDOWN");
            }
        } catch (IOException failure) { error = failure; }
        finally { abort(); }
        if (error != null) throw error;
    }

    /** Compatibility wrapper for the bounded descriptor parser. */
    static final class TouchLayout {
        final HidTouchDecoder decoder;
        private TouchLayout(HidTouchDecoder decoder) { this.decoder=decoder; }
        static TouchLayout parse(byte[] descriptor) {
            HidTouchDecoder decoder=HidTouchDecoder.parse(descriptor);
            return decoder==null?null:new TouchLayout(decoder);
        }
        float[] decode(byte[] report) { return decoder.decode(report); }
    }
}
