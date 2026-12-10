/* SPDX-License-Identifier: GPL-3.0-only
 * Adapted from ezn24/DroidCar revision 1325ea70bff4a7027f425f157414e92d09fa63e6,
 * app/src/main/java/io/github/ezn24/droidcar/iap2/Iap2LinkEngine.kt.
 */
package app.gearslip.carplay;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;

/** Deterministic phone-side link engine. All time inputs are monotonic milliseconds. */
public final class Iap2Link {
    public enum State { IDLE, LISTENING, NEGOTIATING, READY, DEAD }
    private static final int MAX_QUEUED_FRAGMENTS = 256;
    private static final int MAX_QUEUED_BYTES = 262144;
    private final Iap2Packet.Decoder decoder = new Iap2Packet.Decoder();
    private final Deque<Pending> backlog = new ArrayDeque<>(), unacknowledged = new ArrayDeque<>();
    private final Deque<byte[]> output = new ArrayDeque<>(), controls = new ArrayDeque<>();
    private State state = State.IDLE;
    private int sentSequence, receivedSequence, controlSession = 10;
    private int window = 4, peerWindow = 4, maxLength = 65535, retries = 4;
    private long retryMillis = 4000, listenUntil, negotiateUntil, nextNegotiationSend;
    private int queuedBytes, outputBytes, negotiationRetries, peerRestarts;
    private boolean originated, adopted;
    private byte[] negotiationPacket, peerSyn;
    private int peerSynSequence = -1;
    private long lastMarker = Long.MIN_VALUE;
    private String failure;
    private long receivedBytes;
    private int markerCount, frameCount, synCount;

    public Iap2Link() { this(new java.security.SecureRandom().nextInt(256)); }
    public Iap2Link(int initialSequence) { sentSequence = initialSequence & 255; }

    public synchronized void start(long now) {
        if (state != State.IDLE) throw new IllegalStateException("Link already started");
        state = State.LISTENING; listenUntil = now + 3000; negotiateUntil = now + 20000;
    }
    public synchronized State state() { return state; }
    public synchronized boolean isReady() { return state == State.READY; }
    public synchronized String failure() { return failure; }
    public synchronized int controlSession() { return controlSession; }
    public synchronized int peerRestarts() { return peerRestarts; }
    public synchronized int inFlight() { return unacknowledged.size(); }
    public synchronized String diagnostics() {
        return "rxBytes=" + receivedBytes + ", markers=" + markerCount + ", frames=" + frameCount
                + ", peerSYN=" + synCount + ", retries=" + negotiationRetries + ", state=" + state;
    }

    public synchronized void feed(byte[] bytes, long now) {
        if (state == State.DEAD) return;
        receivedBytes += bytes.length;
        try {
            for (Iap2Packet.Event event : decoder.feed(bytes)) {
                if (event.marker) { markerCount++; marker(now); }
                else { frameCount++; if ((event.packet.control & Iap2Packet.SYN) != 0) synCount++; process(event.packet, now); }
                if (state == State.DEAD) break;
            }
        } catch (IllegalArgumentException invalid) { die("Malformed iAP2 stream: " + invalid.getMessage()); }
    }

    public synchronized void tick(long now) {
        if (state == State.DEAD || state == State.IDLE) return;
        if ((state == State.LISTENING || state == State.NEGOTIATING) && now >= negotiateUntil) {
            die("iAP2 SYN was not acknowledged within 20 seconds (" + diagnostics() + ")"); return;
        }
        if (state == State.LISTENING && now >= listenUntil) initiate(now);
        if (state == State.NEGOTIATING && negotiationPacket != null && now >= nextNegotiationSend) {
            negotiationRetries++; // The bounded overall negotiation deadline owns this budget.
            if (originated && !adopted) emit(Iap2Packet.MARKER.clone());
            emit(negotiationPacket.clone()); nextNegotiationSend = now + 500;
        }
        if (state == State.READY) {
            for (Pending packet : unacknowledged) {
                if (now < packet.deadline) continue;
                if (++packet.retransmissions > retries) { die("iAP2 data was not acknowledged"); return; }
                emit(new Iap2Packet(Iap2Packet.ACK, packet.sequence, receivedSequence, controlSession, packet.payload).encode());
                packet.deadline = now + retryMillis;
                break;
            }
            drain(now);
        }
    }

    /** Fragments a complete CSM byte stream according to the negotiated packet maximum. */
    public synchronized void sendControl(byte[] bytes, boolean awaitAcknowledgement, long now) {
        if (state != State.READY) throw new IllegalStateException("iAP2 link is not ready");
        if (bytes == null || bytes.length == 0 || bytes.length > 65535) throw new IllegalArgumentException("Invalid CSM length");
        int fragmentLength = maxLength - 10;
        int count = (bytes.length + fragmentLength - 1) / fragmentLength;
        if (backlog.size() + unacknowledged.size() + count > MAX_QUEUED_FRAGMENTS
                || queuedBytes + bytes.length > MAX_QUEUED_BYTES) {
            die("iAP2 send queue exceeded bound"); return;
        }
        for (int at = 0; at < bytes.length; at += fragmentLength) {
            byte[] fragment = Arrays.copyOfRange(bytes, at, Math.min(bytes.length, at + fragmentLength));
            backlog.addLast(new Pending(fragment, awaitAcknowledgement)); queuedBytes += fragment.length;
        }
        drain(now);
    }

    public synchronized List<byte[]> takeOutput() {
        List<byte[]> result = new ArrayList<>(output); output.clear(); outputBytes = 0; return result;
    }
    public synchronized List<byte[]> takeControl() {
        List<byte[]> result = new ArrayList<>(controls); controls.clear(); return result;
    }
    public synchronized void close() { die("Link closed"); }

    private void marker(long now) {
        if (state == State.LISTENING) {
            emit(Iap2Packet.MARKER.clone());
            listenUntil = Math.min(listenUntil, now + 3000);
        } else if (state == State.NEGOTIATING && !originated) {
            emit(Iap2Packet.MARKER.clone());
        } else if (state == State.READY) {
            if (lastMarker != Long.MIN_VALUE && now - lastMarker <= 3000) {
                reset(now); initiate(now);
            }
            lastMarker = now;
        }
    }

    private void initiate(long now) {
        originated = true; adopted = false; state = State.NEGOTIATING;
        byte[] syn = {(byte) 1, 4, (byte) 0xff, (byte) 0xff, 0x0f, (byte) 0xa0,
                1, (byte) 0xf4, 4, 3, 10, 0, 2, 11, 2, 1, 12, 1, 2};
        emit(Iap2Packet.MARKER.clone());
        negotiationPacket = new Iap2Packet(Iap2Packet.SYN, sentSequence, receivedSequence, 0, syn).encode();
        emit(negotiationPacket.clone()); nextNegotiationSend = now + 500; negotiationRetries = 0;
    }

    private void process(Iap2Packet packet, long now) {
        if ((packet.control & Iap2Packet.RST) != 0) { die("Peer reset the iAP2 link"); return; }
        boolean syn = (packet.control & Iap2Packet.SYN) != 0;
        boolean ack = (packet.control & Iap2Packet.ACK) != 0;
        if (syn) {
            if (packet.payload == null) throw new IllegalArgumentException("SYN lacks parameters");
            validateSynchronization(packet.payload);
            if (ack && state == State.READY) {
                // A lost final ACK can make the peer repeat SYN|ACK. It is not
                // a new session and must not restart identification or sequence state.
                emitAcknowledgement(); return;
            }
            if (!ack && peerSynSequence == packet.sequence && Arrays.equals(peerSyn, packet.payload)) {
                // Same SYN gets the same sequence and payload, not a new echo.
                if (negotiationPacket != null) emit(negotiationPacket.clone());
                return;
            }
            if (state == State.READY) reset(now);
            adopt(packet.payload); receivedSequence = packet.sequence;
            peerSyn = packet.payload.clone(); peerSynSequence = packet.sequence;
            adopted = true;
            if (!ack) {
                state = State.NEGOTIATING; sentSequence = (sentSequence + 1) & 255;
                negotiationPacket = new Iap2Packet(Iap2Packet.SYN | Iap2Packet.ACK,
                        sentSequence, receivedSequence, 0, packet.payload).encode();
                emit(negotiationPacket.clone()); nextNegotiationSend = now + 500; negotiationRetries = 0;
            } else {
                // A SYN|ACK answers our SYN. Do not echo it and create a ping-pong.
                emitAcknowledgement(); ready(now);
            }
        }
        if (ack && !syn) {
            acknowledge(packet.acknowledgement, now);
            if (adopted && state == State.NEGOTIATING && packet.acknowledgement == sentSequence) ready(now);
        }
        if (!syn && ack && (packet.control & Iap2Packet.EAK) == 0
                && packet.payload != null && packet.payload.length > 0) {
            if (state == State.NEGOTIATING && adopted) ready(now);
            if (state != State.READY) return;
            int forward = distance(packet.sequence, receivedSequence);
            if (forward == 0 || forward > Math.min(127, peerWindow + 10)) { emitAcknowledgement(); return; }
            receivedSequence = packet.sequence;
            if (packet.session == controlSession || packet.session == 10) {
                if (controls.size() >= 256) { die("iAP2 receive queue exceeded bound"); return; }
                controls.addLast(packet.payload.clone());
            }
            emitAcknowledgement();
        }
    }

    private void adopt(byte[] syn) {
        window = Math.max(1, Math.min(127, syn[1] & 255)); peerWindow = window;
        maxLength = Iap2Packet.get16(syn, 2);
        retryMillis = Math.max(250, Math.min(10000, Iap2Packet.get16(syn, 4)));
        retries = Math.min(4, syn[8] & 255);
        for (int at = 10; at < syn.length; at += 3) if (syn[at + 1] == 0) controlSession = syn[at] & 255;
    }

    public static void validateSynchronization(byte[] syn) {
        if (syn == null || syn.length < 13 || (syn.length - 10) % 3 != 0 || syn[0] != 1
                || (syn[1] & 255) < 1 || (syn[1] & 255) > 127 || Iap2Packet.get16(syn, 2) < 16) {
            throw new IllegalArgumentException("Invalid iAP2 synchronization payload");
        }
        int controls = 0; boolean[] ids = new boolean[256];
        for (int at = 10; at < syn.length; at += 3) {
            int id = syn[at] & 255;
            if (ids[id]) throw new IllegalArgumentException("Duplicate session ID"); ids[id] = true;
            if (syn[at + 1] == 0) controls++;
        }
        if (controls != 1) throw new IllegalArgumentException("A single control session is required");
    }

    private void ready(long now) {
        state = State.READY; nextNegotiationSend = 0; drain(now);
    }
    private void acknowledge(int ack, long now) {
        // Ignore acknowledgements ahead of anything actually sent.
        int future = distance(ack, sentSequence);
        if (future > 0 && future < 128) return;
        while (!unacknowledged.isEmpty() && distance(ack, unacknowledged.peekFirst().sequence) < 128) {
            queuedBytes -= unacknowledged.removeFirst().payload.length;
        }
        drain(now);
    }
    private void drain(long now) {
        if (state != State.READY) return;
        while (!backlog.isEmpty() && unacknowledged.size() < window) {
            Pending packet = backlog.removeFirst(); packet.sequence = sentSequence = (sentSequence + 1) & 255;
            packet.deadline = now + retryMillis;
            emit(new Iap2Packet(Iap2Packet.ACK, packet.sequence, receivedSequence, controlSession, packet.payload).encode());
            if (packet.awaitAcknowledgement && retries > 0) unacknowledged.addLast(packet);
            else queuedBytes -= packet.payload.length;
        }
    }
    private void emitAcknowledgement() { emit(new Iap2Packet(Iap2Packet.ACK, sentSequence, receivedSequence, 0, null).encode()); }
    private void emit(byte[] bytes) {
        if (state == State.DEAD) return;
        if (output.size() >= 256 || outputBytes + bytes.length > MAX_QUEUED_BYTES) { die("iAP2 output exceeded bound"); return; }
        output.addLast(bytes); outputBytes += bytes.length;
    }
    private void reset(long now) {
        peerRestarts++; backlog.clear(); unacknowledged.clear(); controls.clear(); output.clear();
        outputBytes = 0; queuedBytes = 0; negotiationPacket = null; peerSyn = null; peerSynSequence = -1;
        originated = false; adopted = false; sentSequence = (sentSequence + 1) & 255;
        state = State.LISTENING; listenUntil = now + 3000; negotiateUntil = now + 20000;
    }
    private void die(String reason) {
        state = State.DEAD; failure = reason; backlog.clear(); unacknowledged.clear(); controls.clear();
        output.clear(); outputBytes = 0; queuedBytes = 0;
    }
    private static int distance(int sequence, int previous) { return (sequence - previous) & 255; }
    private static final class Pending {
        final byte[] payload; final boolean awaitAcknowledgement;
        int sequence, retransmissions; long deadline;
        Pending(byte[] payload, boolean awaitAcknowledgement) { this.payload = payload; this.awaitAcknowledgement = awaitAcknowledgement; }
    }
}
