/* SPDX-License-Identifier: GPL-3.0-only
 * Peer-first fixture adapted from DroidCar ListeningLinkEngineTest, revision
 * 1325ea70bff4a7027f425f157414e92d09fa63e6.
 */
import app.gearslip.carplay.Iap2Packet;
import app.gearslip.carplay.Iap2Link;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;

public final class Iap2LinkTest {
    private static int checks;
    private static byte[] syn(int window, int maxLength, int session) {
        return new byte[] {1, (byte) window, (byte) (maxLength >>> 8), (byte) maxLength,
                3, (byte) 0xe8, 1, (byte) 0xf4, 4, 0, (byte) session, 0, 2};
    }
    public static void main(String[] args) throws Exception {
        peerFirst(); fallback(); delayedHandshake(); retransmit(); duplicateData(); cumulativeWrap(); reset();
        System.out.println("iAP2 link checks passed: " + checks);
    }
    private static Iap2Link ready(int window, int maxLength, int session) {
        Iap2Link link = new Iap2Link(99); link.start(0);
        byte[] table = syn(window, maxLength, session);
        link.feed(new Iap2Packet(Iap2Packet.SYN, 41, 0, 0, table).encode(), 1);
        Iap2Packet echo = Iap2Packet.decode(link.takeOutput().get(0));
        link.feed(new Iap2Packet(Iap2Packet.ACK, 41, echo.sequence, 0, null).encode(), 2);
        yes(link.isReady(), "Peer-first negotiation completes on final ACK"); link.takeOutput(); return link;
    }
    private static void peerFirst() throws Exception {
        Iap2Link link = new Iap2Link(99); link.start(0);
        yes(link.takeOutput().isEmpty(), "Listen first without flooding SYN");
        for (byte b : Iap2Packet.MARKER) link.feed(new byte[] {b}, 10);
        same(link.takeOutput().get(0), Iap2Packet.MARKER, "Answer peer marker");
        byte[] table = syn(1, 128, 2);
        byte[] peerSyn = new Iap2Packet(0x80, 120, 0, 0, table).encode();
        link.feed(peerSyn, 20);
        byte[] first = link.takeOutput().get(0);
        Iap2Packet echo = Iap2Packet.decode(first);
        yes(echo.control == 0xc0 && echo.acknowledgement == 120 && echo.sequence == 100, "SYN|ACK fields consume new own sequence");
        same(echo.payload, table, "Exact peer synchronization table echoed");
        link.feed(peerSyn, 21); same(link.takeOutput().get(0), first, "Duplicate SYN replay is byte-exact");
        link.feed(new Iap2Packet(0x40, 120, echo.sequence, 0, null).encode(), 22);
        yes(link.isReady() && link.controlSession() == 2, "Adopt peer control-session ID");
        byte[] csm = Iap2Packet.message(0x5703, Iap2Packet.param(0, new byte[260]));
        link.sendControl(csm, true, 23);
        ByteArrayOutputStream restored = new ByteArrayOutputStream();
        int fragments = 0;
        while (true) {
            List<byte[]> output = link.takeOutput();
            if (output.isEmpty()) break;
            yes(output.size() == 1, "One-packet negotiated window enforced");
            Iap2Packet packet = Iap2Packet.decode(output.get(0));
            yes(packet.session == 2 && output.get(0).length <= 128, "Fragment session/size");
            restored.write(packet.payload); fragments++;
            link.feed(new Iap2Packet(0x40, 120, packet.sequence, 0, null).encode(), 24 + fragments);
        }
        yes(fragments == 3, "CSM split into three bounded link fragments");
        same(restored.toByteArray(), csm, "CSM reassembled exactly");
    }
    private static void fallback() {
        Iap2Link link = new Iap2Link(99); link.start(0); link.tick(2999);
        yes(link.takeOutput().isEmpty(), "Fallback waits for its deadline");
        link.tick(3000); List<byte[]> opener = link.takeOutput();
        yes(opener.size() == 2, "Fallback marker plus SYN");
        Iap2Packet ownSyn = Iap2Packet.decode(opener.get(1));
        link.feed(new Iap2Packet(0xc0, 88, ownSyn.sequence, 0, syn(4, 1024, 10)).encode(), 3001);
        yes(link.isReady(), "Initiator accepts SYN|ACK");
        Iap2Packet finalAck = Iap2Packet.decode(link.takeOutput().get(0));
        yes(finalAck.control == 0x40 && finalAck.payload == null && finalAck.acknowledgement == 88, "No SYN|ACK ping-pong");
        link.feed(new Iap2Packet(0xc0, 88, ownSyn.sequence, 0, syn(4, 1024, 10)).encode(), 3002);
        yes(link.isReady() && link.peerRestarts() == 0, "Late SYN|ACK does not restart a live link");
        link.takeOutput();
        Iap2Link quiet = new Iap2Link(99); quiet.start(0);
        for (long now = 3000; now < 20000; now += 500) { quiet.tick(now); quiet.takeOutput(); }
        yes(quiet.state() == Iap2Link.State.NEGOTIATING, "Negotiation uses the full overall deadline");
        quiet.tick(20000);
        yes(quiet.state() == Iap2Link.State.DEAD, "Negotiation deadline remains bounded");
        yes(quiet.failure().contains("rxBytes=0") && quiet.failure().contains("peerSYN=0"),
                "Quiet-peer failure includes non-secret receive diagnostics");
    }
    private static void delayedHandshake() {
        Iap2Link link = new Iap2Link(99); link.start(0); link.tick(3000);
        byte[] first = link.takeOutput().get(1);
        for (long now = 3500; now <= 12000; now += 500) {
            link.tick(now);
            List<byte[]> output = link.takeOutput();
            yes(output.size() == 2, "Keep retrying marker and SYN while the peer starts");
            same(output.get(1), first, "Slow negotiation retransmits the original SYN exactly");
        }
        Iap2Packet ownSyn = Iap2Packet.decode(first);
        link.feed(Iap2Packet.MARKER, 12001); link.takeOutput();
        link.feed(new Iap2Packet(0xc0, 88, ownSyn.sequence, 0, syn(4, 1024, 10)).encode(), 12002);
        yes(link.isReady(), "Delayed receiver completes after the former early retry limit");
        yes(link.diagnostics().contains("markers=1") && link.diagnostics().contains("frames=1")
                && link.diagnostics().contains("peerSYN=1"), "Count actual received handshake traffic");
    }
    private static void retransmit() {
        Iap2Link link = ready(1, 128, 2);
        link.sendControl(Iap2Packet.message(0x1d00, new byte[0]), true, 10);
        byte[] first = link.takeOutput().get(0);
        for (long at = 1010; at <= 4010; at += 1000) {
            link.tick(at); same(link.takeOutput().get(0), first, "Data retransmission keeps sequence and bytes");
        }
        link.tick(5010); yes(link.state() == Iap2Link.State.DEAD, "Data retry budget expires");
        link = ready(1, 128, 2);
        link.sendControl(Iap2Packet.message(0x4e0e, new byte[0]), false, 10); link.takeOutput(); link.tick(1000000);
        yes(link.isReady() && link.inFlight() == 0, "Unacknowledged transport notice does not kill link");
    }
    private static void duplicateData() {
        Iap2Link link = ready(4, 128, 2);
        byte[] message = Iap2Packet.message(0x1d01, new byte[0]);
        byte[] packet = new Iap2Packet(0x40, 42, 100, 2, message).encode();
        link.feed(packet, 10); yes(link.takeControl().size() == 1, "Deliver fresh control payload"); link.takeOutput();
        link.feed(packet, 11); yes(link.takeControl().isEmpty(), "Suppress duplicate payload");
        yes(Iap2Packet.decode(link.takeOutput().get(0)).acknowledgement == 42, "Duplicate gets current ACK");
    }
    private static void cumulativeWrap() {
        Iap2Link link = new Iap2Link(254); link.start(0);
        link.feed(new Iap2Packet(0x80, 41, 0, 0, syn(4, 128, 2)).encode(), 1);
        Iap2Packet echo = Iap2Packet.decode(link.takeOutput().get(0));
        yes(echo.sequence == 255, "SYN sequence near wrap");
        link.feed(new Iap2Packet(0x40, 41, 255, 0, null).encode(), 2);
        for (int i = 0; i < 3; i++) link.sendControl(Iap2Packet.message(0x1d00, new byte[0]), true, 3);
        List<byte[]> frames = link.takeOutput();
        yes(Iap2Packet.decode(frames.get(0)).sequence == 0 && Iap2Packet.decode(frames.get(2)).sequence == 2, "u8 sequence wraps");
        link.feed(new Iap2Packet(0x40, 41, 2, 0, null).encode(), 4);
        yes(link.inFlight() == 0, "Cumulative ACK across sequence wrap");
    }
    private static void reset() {
        Iap2Link link = ready(4, 128, 2);
        link.feed(new Iap2Packet(0x10, 42, 100, 0, null).encode(), 10);
        yes(link.state() == Iap2Link.State.DEAD, "Peer RST terminates link");
        try { Iap2Link.validateSynchronization(new byte[10]); throw new AssertionError("Missing sessions accepted"); }
        catch (IllegalArgumentException expected) { checks++; }
    }
    private static void same(byte[] a, byte[] b, String name) { yes(Arrays.equals(a, b), name); }
    private static void yes(boolean condition, String name) { if (!condition) throw new AssertionError(name); checks++; }
}
