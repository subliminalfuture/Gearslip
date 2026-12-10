/* SPDX-License-Identifier: GPL-3.0-only
 * Wire facts adapted from DroidCar 1325ea70bff4a7027f425f157414e92d09fa63e6.
 */
import app.gearslip.carplay.Iap2Packet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class Iap2PacketTest {
    private static int checks;
    public static void main(String[] args) {
        byte[] csm = Iap2Packet.message(0x1d00, new byte[0]);
        same(csm, hex("404000061d00"), "CSM StartIdentification golden");
        byte[] wire = new Iap2Packet(0x40, 3, 7, 0, csm).encode();
        same(wire, hex("ff5a0010400307004d404000061d005d"), "Link golden/checksums");
        Iap2Packet decoded = Iap2Packet.decode(wire);
        yes(decoded.sequence == 3 && decoded.acknowledgement == 7 && decoded.session == 0, "Link fields");
        same(decoded.payload, csm, "Link payload");
        same(new Iap2Packet(0x40, 0, 0, 0, null).encode(), hex("ff5a0009400000005e"), "Header-only ACK golden");
        byte[] changed = wire.clone(); changed[changed.length - 1]++;
        final byte[] badPayload = changed;
        rejects(() -> Iap2Packet.decode(badPayload), "Corrupt payload checksum");
        changed = wire.clone(); changed[8]++;
        final byte[] badHeader = changed;
        rejects(() -> Iap2Packet.decode(badHeader), "Corrupt header checksum");
        Iap2Packet.Decoder parser = new Iap2Packet.Decoder();
        List<Iap2Packet.Event> events = new ArrayList<>();
        for (byte value : concat(new byte[] {7, 8}, Iap2Packet.MARKER, wire)) events.addAll(parser.feed(new byte[] {value}));
        yes(events.size() == 2 && events.get(0).marker && events.get(1).packet != null, "Split marker/header/payload");
        same(events.get(1).packet.payload, csm, "Bytewise payload retained");
        byte[] params = Iap2Packet.group(1, Iap2Packet.u8(0, 1), Iap2Packet.text(1, "02:47:53:43:50:03"));
        List<Iap2Packet.Param> outer = Iap2Packet.parameters(params);
        yes(outer.size() == 1 && outer.get(0).id == 1, "Nested group");
        List<Iap2Packet.Param> inner = Iap2Packet.parameters(outer.get(0).value);
        yes(inner.get(0).value[0] == 1 && inner.get(1).text().equals("02:47:53:43:50:03"), "Parameter fields");
        yes(Iap2Packet.stringValue(new byte[] {'a', 0, 0, 0}).equals("a"), "All NUL padding stripped");
        Iap2Packet.CsmDecoder messages = new Iap2Packet.CsmDecoder();
        List<Iap2Packet.Message> result = new ArrayList<>();
        byte[] stream = concat(new byte[] {1, 2}, csm, Iap2Packet.message(0x4300, params));
        for (byte value : stream) result.addAll(messages.feed(new byte[] {value}));
        yes(result.size() == 2 && result.get(1).id == 0x4300, "Bytewise CSM reassembly");
        same(result.get(1).body, params, "Nested body preserved through fragmentation");
        rejects(() -> Iap2Packet.parameters(hex("00030000")), "TLV short header size");
        rejects(() -> Iap2Packet.parameters(hex("0009000001")), "TLV truncated body");
        rejects(() -> Iap2Packet.text(0, "bad\0text"), "Embedded NUL");
        rejects(() -> Iap2Packet.param(0, new byte[65532]), "Parameter bound");
        rejects(() -> Iap2Packet.message(0, new byte[65530]), "CSM bound");
        rejects(() -> new Iap2Packet(0, 0, 0, 0, new byte[65526]), "Link bound");
        System.out.println("iAP2 packet checks passed: " + checks);
    }
    private static byte[] concat(byte[]... arrays) {
        int size = 0; for (byte[] bytes : arrays) size += bytes.length;
        byte[] out = new byte[size]; int at = 0;
        for (byte[] bytes : arrays) { System.arraycopy(bytes, 0, out, at, bytes.length); at += bytes.length; } return out;
    }
    private static byte[] hex(String text) {
        byte[] out = new byte[text.length() / 2];
        for (int at = 0; at < out.length; at++) out[at] = (byte) Integer.parseInt(text.substring(at * 2, at * 2 + 2), 16); return out;
    }
    private static void same(byte[] a, byte[] b, String name) { yes(Arrays.equals(a, b), name); }
    private static void yes(boolean condition, String name) { if (!condition) throw new AssertionError(name); checks++; }
    private static void rejects(Runnable action, String name) {
        try { action.run(); } catch (IllegalArgumentException expected) { checks++; return; }
        throw new AssertionError(name + " accepted");
    }
}
