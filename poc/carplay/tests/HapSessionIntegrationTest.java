/* SPDX-License-Identifier: GPL-3.0-only
 * Local HAP receiver fixture. Pairing server equations are translated from
 * DroidCar AirPlayPairingTest.kt revision1325ea70bff4a7027f425f157414e92d09fa63e6.
 * No USB, Bluetooth, ADB, or external endpoint is accessed by this test.
 */
package app.gearslip.carplay;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.X25519PublicKeyParameters;
import javax.net.SocketFactory;

/** Full localhost CarPlaySession integration, including encrypted transport.
 * Video fixtures are synthetic NALs: this checks exact wire/decryption and
 * negotiation. The separate FFmpeg receiver test checks actual H.264 decoding.
 */
public final class HapSessionIntegrationTest {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final byte[] CONFIG = hex("000000016742001f80800000000168ce80");
    private static final byte[] FRAME = hex("0000000165888400000001419a80");
    private static final byte[] TOUCH = hex("050d0904a101094215002501750195018102750795018103050109300931150026ff7f751095028102c0");
    private static final String MAC = "02:47:53:43:50:02";
    private static int checks;

    public static void main(String[] args) throws Exception {
        pairedSession();
        invalidReceiverNeverReachesSetup();
        System.out.println("Local HAP session integration checks passed: " + checks);
    }

    @SuppressWarnings("try") // Closing during an in-flight exchange is the regression being tested.
    private static void pairedSession() throws Exception {
        try (Receiver receiver = new Receiver(false)) {
            CountDownLatch touches = new CountDownLatch(2), keyframe = new CountDownLatch(1);
            AtomicInteger touchMask = new AtomicInteger();
            CarPlaySession.Listener listener = new CarPlaySession.Listener() {
                @Override public void onStatus(String status) {}
                @Override public void onTouch(int action, float x, float y) {
                    if (Math.abs(x - 0.5f) > 0.001f || Math.abs(y - 1f) > 0.001f) throw new AssertionError("Incorrect normalized HAP touch");
                    touchMask.updateAndGet(previous -> previous | (1 << action)); touches.countDown();
                }
                @Override public void onKeyFrameRequested() { keyframe.countDown(); }
            };
            CarPlayPairing.Identity identity = CarPlayPairing.Identity.generate();
            AtomicInteger tcpSockets = new AtomicInteger(), udpSockets = new AtomicInteger();
            SocketFactory routes = new SocketFactory() {
                @Override public Socket createSocket() { tcpSockets.incrementAndGet(); return new Socket(); }
                @Override public Socket createSocket(String h, int p) { throw new AssertionError("Expected unconnected socket"); }
                @Override public Socket createSocket(String h, int p, InetAddress l, int lp) { throw new AssertionError(); }
                @Override public Socket createSocket(InetAddress h, int p) { throw new AssertionError(); }
                @Override public Socket createSocket(InetAddress h, int p, InetAddress l, int lp) { throw new AssertionError(); }
            };
            CarPlaySession.Options options = new CarPlaySession.Options(CarPlaySession.Profile.HAP, identity, receiver.pairing.publicKey, MAC,
                    routes, socket -> { if (socket.isBound()) throw new IOException("Network binding must precede local bind"); udpSockets.incrementAndGet(); });
            try (CarPlaySession client = new CarPlaySession("127.0.0.1", receiver.control.getLocalPort(), listener, options)) {
                CarPlaySession.VideoSpec spec = client.connect();
                yes(spec.width == 800 && spec.height == 480 && spec.fps == 10, "Negotiated paired display");
                client.sendConfig(CONFIG);
                for (int n = 0; n < 3; n++) client.sendFrame(FRAME, n * 100000L);
                yes(receiver.frames.await(4, TimeUnit.SECONDS), "Three encrypted data-channel frames received");
                yes(receiver.feedback.await(4, TimeUnit.SECONDS), "Encrypted feedback request received");
                yes(touches.await(4, TimeUnit.SECONDS), "Encrypted HID down/up events delivered");
                yes(keyframe.await(4, TimeUnit.SECONDS), "Encrypted keyframe event delivered");
                yes(touchMask.get() == 3, "Touch event action edges remain distinct");
                yes(receiver.timingChecked.get(), "Real UDP timing request/reply succeeded");
                yes(receiver.configChecked.get(), "Plaintext avcC configuration checked on paired stream");
                yes(receiver.pairedControl.get(), "Control messages upgraded after pair-verify");
                yes(tcpSockets.get() == 3, "Control, events and video use selected-network sockets");
                yes(udpSockets.get() == 1, "Timing uses selected-network datagram binding");
                receiver.checkFailure();
                // Hold a feedback request across graceful close. Once close
                // owns cancellation, the feedback thread's cancelled data
                // keepalive must not abort the encrypted TEARDOWN connection.
                receiver.holdFeedback.set(true);
                yes(receiver.feedbackHeld.await(4, TimeUnit.SECONDS), "Feedback deliberately in flight at close");
                AtomicReference<Throwable> closeError = new AtomicReference<>();
                Thread closer = new Thread(() -> {
                    try { client.close(); } catch (Throwable failure) { closeError.set(failure); }
                }, "hap-fixture-graceful-close");
                closer.setDaemon(true); closer.start();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (closer.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(1);
                yes(closer.getState() == Thread.State.BLOCKED, "Close waits for the in-flight RTSP exchange");
                receiver.releaseFeedback.countDown();
                closer.join(4000);
                yes(!closer.isAlive() && closeError.get() == null, "Concurrent feedback cannot abort graceful TEARDOWN");
            }
            yes(receiver.teardown.await(4, TimeUnit.SECONDS), "Encrypted TEARDOWN received");
            yes(receiver.closedDataBeforeTeardown.get(), "Data closed before TEARDOWN");
            yes(identity.receiverIdentifier().equals(receiver.pairing.identifier), "Verified receiver identity retained");
            receiver.checkFailure();
        }
    }

    private static void invalidReceiverNeverReachesSetup() throws Exception {
        try (Receiver receiver = new Receiver(true)) {
            CarPlaySession.Listener listener = new CarPlaySession.Listener() {
                @Override public void onStatus(String status) {}
                @Override public void onTouch(int action, float x, float y) {}
                @Override public void onKeyFrameRequested() {}
            };
            CarPlaySession.Options options = new CarPlaySession.Options(CarPlaySession.Profile.HAP,
                    CarPlayPairing.Identity.generate(), receiver.pairing.publicKey, MAC);
            try (CarPlaySession client = new CarPlaySession("127.0.0.1", receiver.control.getLocalPort(), listener, options)) {
                try { client.connect(); throw new AssertionError("Bad receiver signature accepted"); }
                catch (IOException expected) { yes(expected.getMessage().contains("signature failed"), "Bad receiver proof reported"); }
            }
            yes(receiver.setupCalls.get() == 0, "No plaintext downgrade/SETUP after invalid pairing proof");
        }
    }

    private static final class Receiver implements Closeable {
        final PairingServer pairing = new PairingServer();
        final ServerSocket control = listen(), event = listen(), screen = listen();
        final AtomicBoolean closed = new AtomicBoolean(), pairedControl = new AtomicBoolean(), timingChecked = new AtomicBoolean(),
                configChecked = new AtomicBoolean(), closedDataBeforeTeardown = new AtomicBoolean(), holdFeedback = new AtomicBoolean();
        final AtomicInteger setupCalls = new AtomicInteger();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final CountDownLatch screenSetup = new CountDownLatch(1), frames = new CountDownLatch(3), feedback = new CountDownLatch(1),
                dataClosed = new CountDownLatch(1), teardown = new CountDownLatch(1);
        final CountDownLatch feedbackHeld = new CountDownLatch(1), releaseFeedback = new CountDownLatch(1);
        volatile Socket controlSocket, eventSocket, screenSocket;
        volatile long streamId;
        final boolean invalid;
        Receiver(boolean invalid) throws IOException {
            this.invalid = invalid; pairing.badVerifySignature = invalid;
            daemon("hap-fixture-control", this::controlLoop);
            daemon("hap-fixture-event", this::eventLoop);
            daemon("hap-fixture-screen", this::screenLoop);
        }
        void controlLoop() throws Exception {
            controlSocket = control.accept(); controlSocket.setSoTimeout(5000);
            InputStream in = new BufferedInputStream(controlSocket.getInputStream());
            OutputStream out = controlSocket.getOutputStream();
            while (!closed.get()) {
                RtspConnection.Message request;
                try { request = RtspConnection.readMessage(in); }
                catch (EOFException done) { if (teardown.getCount() != 0 && !invalid) throw done; return; }
                String[] start = request.firstLine.split(" "); String method = start[0], path = start[1];
                if (path.equals("/pair-setup") || path.equals("/pair-verify")) {
                    if (!"application/pairing+tlv8".equals(request.headers.get("content-type")) || !"2".equals(request.headers.get("x-apple-hkp")))
                        throw new IOException("Pairing request MIME/HKP headers missing");
                    if (path.equals("/pair-verify") && !"1".equals(request.headers.get("x-apple-pd"))) throw new IOException("Pair-derive header missing");
                    byte[] reply = pairing.exchange(path, request.body);
                    respond(out, request, reply, "application/pairing+tlv8");
                    if (path.equals("/pair-verify") && (CarPlayPairing.untlv(request.body).get(6)[0] & 255) == 3) {
                        CarPlayControlCipher cipher = new CarPlayControlCipher(pairing.controlRead, pairing.controlWrite);
                        in = new BufferedInputStream(cipher.input(in, controlSocket)); out = cipher.output(out);
                        pairedControl.set(true);
                    }
                    continue;
                }
                if (!pairedControl.get()) throw new IOException("Unpaired control message reached receiver");
                Map<String, Object> body = request.body.length == 0 ? BinaryPlist.map() : BinaryPlist.dictionary(BinaryPlist.decode(request.body));
                if (method.equals("SETUP") && path.equals("/setup")) {
                    setupCalls.incrementAndGet();
                    if (body.containsKey("et") || !MAC.equals(body.get("deviceID"))) throw new IOException("Incorrect paired setup identity/encryption profile");
                    timing((int) BinaryPlist.number(body.get("timingPort"), 0));
                    respond(out, request, BinaryPlist.encode(BinaryPlist.map("eventPort", event.getLocalPort())), RtspConnection.PLIST);
                } else if (method.equals("GET") && path.equals("/info")) {
                    respond(out, request, BinaryPlist.encode(BinaryPlist.map("keepAliveSendStatsAsBody", true,
                            "displays", Collections.singletonList(BinaryPlist.map("widthPixels", 800L, "heightPixels", 480L, "maxFPS", 10L, "uuid", "hap-display")),
                            "hidDevices", Collections.singletonList(BinaryPlist.map("uuid", 7L, "hidDescriptor", TOUCH)))), RtspConnection.PLIST);
                } else if (method.equals("RECORD")) respond(out, request, new byte[0], RtspConnection.PLIST);
                else if (method.equals("POST") && path.equals("/command")) {
                    if (!"modesChanged".equals(body.get("type"))) throw new IOException("Unexpected control command");
                    Map<String, Object> params = BinaryPlist.dictionary(body.get("params"));
                    for (Object resource : (List<?>) params.get("resources")) {
                        Map<String, Object> r = BinaryPlist.dictionary(resource);
                        if (BinaryPlist.number(r.get("resourceID"), -1) == 2 && BinaryPlist.number(r.get("entity"), -1) != 2)
                            throw new IOException("Video-only client claimed audio");
                    }
                    respond(out, request, BinaryPlist.encode(BinaryPlist.map()), RtspConnection.PLIST);
                } else if (method.equals("SETUP") && path.equals("/")) {
                    Map<String, Object> stream = BinaryPlist.dictionary(((List<?>) body.get("streams")).get(0));
                    if (BinaryPlist.number(stream.get("type"), 0) != 110) throw new IOException("Expected screen stream");
                    streamId = BinaryPlist.number(stream.get("streamConnectionID"), 0);
                    if (streamId <= 0 || !"hap-display".equals(stream.get("uuid"))) throw new IOException("Invalid screen stream identifiers");
                    respond(out, request, BinaryPlist.encode(BinaryPlist.map("streams", Collections.singletonList(BinaryPlist.map("type", 110L, "dataPort", screen.getLocalPort())))), RtspConnection.PLIST);
                    screenSetup.countDown();
                } else if (method.equals("POST") && path.equals("/feedback")) {
                    if (holdFeedback.compareAndSet(true, false)) {
                        feedbackHeld.countDown();
                        if (!releaseFeedback.await(4, TimeUnit.SECONDS)) throw new IOException("Test did not release held feedback");
                    }
                    feedback.countDown(); respond(out, request, BinaryPlist.encode(BinaryPlist.map()), RtspConnection.PLIST);
                } else if (method.equals("TEARDOWN")) {
                    closedDataBeforeTeardown.set(dataClosed.await(2, TimeUnit.SECONDS));
                    respond(out, request, new byte[0], RtspConnection.PLIST); teardown.countDown();
                } else throw new IOException("Unexpected receiver request " + request.firstLine);
            }
        }
        void timing(int port) throws IOException {
            try (DatagramSocket socket = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))) {
                socket.setSoTimeout(2000);
                byte[] ping = new byte[32]; ping[0] = (byte) 0x80; ping[1] = (byte) 0xd2; ping[3] = 7;
                ByteBuffer.wrap(ping).putLong(24, 0x123456789abcdefL);
                socket.send(new DatagramPacket(ping, ping.length, InetAddress.getLoopbackAddress(), port));
                DatagramPacket reply = new DatagramPacket(new byte[64], 64); socket.receive(reply);
                if (reply.getLength() != 32 || (reply.getData()[1] & 255) != 0xd3 || ByteBuffer.wrap(reply.getData()).getLong(8) != 0x123456789abcdefL)
                    throw new IOException("Incorrect timing reply over UDP");
                timingChecked.set(true);
            }
        }
        void eventLoop() throws Exception {
            eventSocket = event.accept(); eventSocket.setSoTimeout(5000);
            if (!screenSetup.await(5, TimeUnit.SECONDS)) return;
            CarPlayControlCipher cipher = new CarPlayControlCipher(
                    CarPlayPairing.hkdf(pairing.pvShared, "Events-Salt", "Events-Read-Encryption-Key"),
                    CarPlayPairing.hkdf(pairing.pvShared, "Events-Salt", "Events-Write-Encryption-Key"));
            InputStream in = new BufferedInputStream(cipher.input(eventSocket.getInputStream(), eventSocket));
            OutputStream out = cipher.output(eventSocket.getOutputStream());
            RtspConnection.Message enabled = RtspConnection.readMessage(in);
            Map<String, Object> enable = BinaryPlist.dictionary(BinaryPlist.decode(enabled.body));
            Map<String, Object> enableParams = BinaryPlist.dictionary(enable.get("params"));
            if (!"hidSetInputMode".equals(enable.get("type")) || !"7".equals(enableParams.get("uuid"))
                    || BinaryPlist.number(enableParams.get("hidInputMode"), -1) != 0) throw new IOException("HID was not enabled for numeric receiver identifier");
            Object[] commands = {BinaryPlist.map("type", "forceKeyFrame"),
                    BinaryPlist.map("type", "hidSendReport", "uuid", 7L, "hidReport", new byte[] {1, 0, 0x40, (byte) 255, 0x7f}),
                    BinaryPlist.map("type", "hidSendReport", "params", BinaryPlist.map("uuid", "7", "hidReport", new byte[] {0, 0, 0x40, (byte) 255, 0x7f}))};
            for (int n = 0; n < commands.length; n++) {
                byte[] body = BinaryPlist.encode(commands[n]);
                out.write(utf8("POST /command RTSP/1.0\r\nCSeq: " + (n + 1) + "\r\nContent-Length: " + body.length + "\r\n\r\n"));
                out.write(body); out.flush();
                RtspConnection.Message reply = RtspConnection.readMessage(in);
                if (reply.status() != 200 || !Integer.toString(n + 1).equals(reply.headers.get("cseq"))
                        || BinaryPlist.number(BinaryPlist.dictionary(BinaryPlist.decode(reply.body)).get("status"), -1) != 0)
                    throw new IOException("Encrypted event acknowledgement incorrect");
                // Deliberately interleave a receiver request before replying to
                // the phone's enable command: the event channel is full duplex.
                if (n == 0) respond(out, enabled, new byte[0], RtspConnection.PLIST);
            }
            while (!closed.get()) Thread.sleep(20);
        }
        void screenLoop() throws Exception {
            screenSocket = screen.accept(); screenSocket.setSoTimeout(5000);
            InputStream in = screenSocket.getInputStream(); long counter = 0;
            if (!screenSetup.await(5, TimeUnit.SECONDS)) return;
            byte[] key = CarPlayPairing.hkdf(pairing.pvShared, "DataStream-Salt" + streamId, "DataStream-Output-Encryption-Key");
            try {
                while (!closed.get()) {
                    byte[] header = new byte[128];
                    try { readFully(in, header); } catch (EOFException eof) { dataClosed.countDown(); return; }
                    int length = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt();
                    if (length < 0 || length > 4 * 1024 * 1024) throw new IOException("Invalid screen packet length");
                    byte[] body = new byte[length]; readFully(in, body);
                    int type = header[4] & 255;
                    if (type == 1) {
                        if (!Arrays.equals(body, CarPlayVideoPacket.avcC(CONFIG)) || header[6] != 4) throw new IOException("Incorrect paired config");
                        configChecked.set(true);
                    } else if (type == 0) {
                        if (!configChecked.get()) throw new IOException("Frame before config");
                        byte[] decoded = CarPlayPairing.open(key, CarPlayPairing.nonce(counter++), body, header);
                        if (!Arrays.equals(decoded, CarPlayVideoPacket.accessUnitToAvcc(FRAME))) throw new IOException("Incorrect paired video plaintext");
                        if (ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getLong(8) == 0) throw new IOException("Video NTP timestamp missing");
                        frames.countDown();
                    } else if (type != 2 && type != 5) throw new IOException("Unexpected screen opcode");
                }
            } finally { dataClosed.countDown(); }
        }
        void daemon(String name, Work work) {
            Thread thread = new Thread(() -> {
                try { work.run(); }
                catch (Throwable failure) { if (!closed.get()) error.compareAndSet(null, failure); }
            }, name); thread.setDaemon(true); thread.start();
        }
        void checkFailure() { if (error.get() != null) throw new AssertionError("Local HAP receiver failed", error.get()); }
        @Override public void close() {
            closed.set(true);
            for (Closeable stream : new Closeable[] {controlSocket, eventSocket, screenSocket, control, event, screen})
                if (stream != null) try { stream.close(); } catch (IOException ignored) {}
        }
    }
    private interface Work { void run() throws Exception; }
    private static ServerSocket listen() throws IOException {
        ServerSocket server = new ServerSocket(); server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)); return server;
    }
    private static void respond(OutputStream out, RtspConnection.Message request, byte[] body, String contentType) throws IOException {
        out.write(utf8("RTSP/1.0 200 OK\r\nCSeq: " + request.headers.get("cseq") + "\r\nContent-Type: " + contentType
                + "\r\nContent-Length: " + body.length + "\r\n\r\n")); out.write(body); out.flush();
    }
    private static void readFully(InputStream in, byte[] out) throws IOException {
        int at = 0; while (at < out.length) { int size = in.read(out, at, out.length - at); if (size < 0) throw new EOFException(); if (size > 0) at += size; }
    }

    private static final class PairingServer implements CarPlayPairing.Transport {
        final byte[] seed = random(32);
        final byte[] publicKey = new Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().getEncoded();
        final String identifier = "receiver-fixture";
        final Map<String, byte[]> controllers = new HashMap<>();
        byte[] salt, key, publicB, pvShared, pvKey, pvPublic, controllerEphemeral, controlRead, controlWrite;
        BigInteger verifier, privateB;
        boolean badSrp, badSetupSignature, badVerifySignature;
        @Override public byte[] exchange(String path, byte[] body) throws IOException {
            Map<Integer, byte[]> fields = CarPlayPairing.untlv(body);
            int state = fields.get(6)[0] & 255;
            if (path.equals("/pair-setup")) {
                if (state == 1) return setup2();
                if (state == 3) return setup4(fields);
                if (state == 5) return setup6(fields);
            }
            if (path.equals("/pair-verify")) {
                if (state == 1) return verify2(fields);
                if (state == 3) return verify4(fields);
            }
            throw new IOException("Unexpected pairing test message");
        }
        private byte[] setup2() throws IOException {
            salt = random(16);
            BigInteger x = positive(hash(salt, hash(utf8("Pair-Setup:3939"))));
            verifier = CarPlayPairing.Srp.G.modPow(x, CarPlayPairing.Srp.N);
            privateB = positive(random(32));
            BigInteger b = CarPlayPairing.Srp.K.multiply(verifier).add(CarPlayPairing.Srp.G.modPow(privateB, CarPlayPairing.Srp.N)).mod(CarPlayPairing.Srp.N);
            publicB = pad(b);
            return CarPlayPairing.tlv(6, new byte[] {2}, 2, salt, 3, publicB);
        }
        private byte[] setup4(Map<Integer, byte[]> fields) throws IOException {
            byte[] a = fields.get(3), proof = fields.get(4);
            BigInteger publicA = positive(a);
            if (publicA.mod(CarPlayPairing.Srp.N).signum() == 0) throw new IOException("Invalid client A");
            BigInteger u = positive(hash(pad(publicA), publicB));
            BigInteger shared = publicA.multiply(verifier.modPow(u, CarPlayPairing.Srp.N)).mod(CarPlayPairing.Srp.N).modPow(privateB, CarPlayPairing.Srp.N);
            key = hash(raw(shared));
            byte[] xor = hash(raw(CarPlayPairing.Srp.N)), hg = hash(raw(CarPlayPairing.Srp.G));
            for (int n = 0; n < xor.length; n++) xor[n] ^= hg[n];
            byte[] expected = hash(xor, hash(utf8("Pair-Setup")), salt, pad(publicA), publicB, key);
            if (!MessageDigest.isEqual(expected, proof)) throw new IOException("Client SRP proof rejected by fixture");
            byte[] serverProof = hash(pad(publicA), proof, key);
            if (badSrp) serverProof[0] ^= 1;
            return CarPlayPairing.tlv(6, new byte[] {4}, 4, serverProof);
        }
        private byte[] setup6(Map<Integer, byte[]> fields) throws IOException {
            byte[] encryption = CarPlayPairing.hkdf(key, "Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info");
            Map<Integer, byte[]> inner = CarPlayPairing.untlv(CarPlayPairing.open(encryption, CarPlayPairing.nonceLabel("PS-Msg05"), fields.get(5), new byte[0]));
            byte[] signKey = CarPlayPairing.hkdf(key, "Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info");
            if (!CarPlayPairing.verify(inner.get(3), concat(signKey, inner.get(1), inner.get(3)), inner.get(10))) throw new IOException("Client setup signature rejected");
            controllers.put(new String(inner.get(1), StandardCharsets.UTF_8), inner.get(3));
            byte[] accessory = CarPlayPairing.hkdf(key, "Pair-Setup-Accessory-Sign-Salt", "Pair-Setup-Accessory-Sign-Info");
            byte[] id = utf8(identifier), signature = CarPlayPairing.sign(seed, concat(accessory, id, publicKey));
            if (badSetupSignature) signature[0] ^= 1;
            byte[] envelope = CarPlayPairing.tlv(1, id, 3, publicKey, 10, signature);
            return CarPlayPairing.tlv(6, new byte[] {6}, 5, CarPlayPairing.seal(encryption, CarPlayPairing.nonceLabel("PS-Msg06"), envelope, new byte[0]));
        }
        private byte[] verify2(Map<Integer, byte[]> fields) throws IOException {
            controllerEphemeral = fields.get(3);
            X25519PrivateKeyParameters ephemeral = new X25519PrivateKeyParameters(RANDOM);
            pvPublic = ephemeral.generatePublicKey().getEncoded(); pvShared = new byte[32];
            ephemeral.generateSecret(new X25519PublicKeyParameters(controllerEphemeral, 0), pvShared, 0);
            pvKey = CarPlayPairing.hkdf(pvShared, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info");
            byte[] id = utf8(identifier), signature = CarPlayPairing.sign(seed, concat(pvPublic, id, controllerEphemeral));
            if (badVerifySignature) signature[0] ^= 1;
            byte[] envelope = CarPlayPairing.tlv(1, id, 10, signature);
            return CarPlayPairing.tlv(6, new byte[] {2}, 3, pvPublic, 5, CarPlayPairing.seal(pvKey, CarPlayPairing.nonceLabel("PV-Msg02"), envelope, new byte[0]));
        }
        private byte[] verify4(Map<Integer, byte[]> fields) throws IOException {
            Map<Integer, byte[]> inner = CarPlayPairing.untlv(CarPlayPairing.open(pvKey, CarPlayPairing.nonceLabel("PV-Msg03"), fields.get(5), new byte[0]));
            byte[] key = controllers.get(new String(inner.get(1), StandardCharsets.UTF_8));
            if (!CarPlayPairing.verify(key, concat(controllerEphemeral, inner.get(1), pvPublic), inner.get(10))) throw new IOException("Client verify signature rejected");
            controlRead = CarPlayPairing.hkdf(pvShared, "Control-Salt", "Control-Write-Encryption-Key");
            controlWrite = CarPlayPairing.hkdf(pvShared, "Control-Salt", "Control-Read-Encryption-Key");
            return CarPlayPairing.tlv(6, new byte[] {4});
        }
    }



    private static void yes(boolean ok, String message) { if (!ok) throw new AssertionError(message); checks++; }
    private static byte[] random(int size) { byte[] result = new byte[size]; RANDOM.nextBytes(result); return result; }
    private static byte[] utf8(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static byte[] hash(byte[]... parts) { return CarPlayPairing.hash(parts); }
    private static byte[] concat(byte[]... parts) { return CarPlayPairing.concat(parts); }
    private static BigInteger positive(byte[] bytes) { return new BigInteger(1, bytes); }
    private static byte[] raw(BigInteger number) { byte[] value = number.toByteArray(); return value.length > 1 && value[0] == 0 ? Arrays.copyOfRange(value, 1, value.length) : value; }
    private static byte[] pad(BigInteger number) { byte[] raw = raw(number), result = new byte[384]; System.arraycopy(raw, 0, result, result.length - raw.length, raw.length); return result; }
    private static byte[] hex(String value) { byte[] result = new byte[value.length() / 2]; for (int n = 0; n < result.length; n++) result[n] = (byte) Integer.parseInt(value.substring(n * 2, n * 2 + 2), 16); return result; }
}
