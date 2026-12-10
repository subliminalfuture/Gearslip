package app.gearslip.carplay;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/** H.264 packet normalization; contains no Android APIs so it can be checked on the host. */
public final class H264AnnexB {
    public static final int MAX_PACKET = 4 * 1024 * 1024;
    private byte[] sps;
    private byte[] pps;
    private int lengthBytes = 4;
    private boolean avccConfiguration;

    /** Accepts Annex-B, an AVCDecoderConfigurationRecord, or an individual raw SPS/PPS. */
    public void absorbConfig(byte[] packet) {
        requireSize(packet);
        if (packet.length == 0) return;
        if (startCode(packet, 0) != 0) {
            remember(splitAnnexB(packet));
        } else if (packet.length >= 7 && packet[0] == 1) {
            readAvcc(packet);
        } else {
            int type = packet[0] & 31;
            if (type == 7 || type == 8) {
                List<byte[]> single = new ArrayList<>();
                single.add(packet.clone());
                remember(single);
            } else {
                remember(splitLengths(packet));
            }
        }
    }

    /** Both parameter sets, always SPS then PPS, each with a four-byte Annex-B start code. */
    public byte[] configuration() {
        if (sps == null || pps == null) return null;
        List<byte[]> units = new ArrayList<>();
        units.add(sps);
        units.add(pps);
        return join(units);
    }

    /** Normalizes one complete encoded access unit and also retains any in-band SPS/PPS. */
    public byte[] accessUnit(byte[] packet) {
        requireSize(packet);
        if (packet.length == 0) throw new IllegalArgumentException("Empty H.264 access unit");
        List<byte[]> units;
        if (avccConfiguration) {
            // A four-byte AVCC length between 256 and 511 starts with 00 00 01,
            // so checking only the prefix would misidentify it as Annex-B.
            try {
                units = splitLengths(packet);
            } catch (IllegalArgumentException invalidLengths) {
                if (startCode(packet, 0) == 0) throw invalidLengths;
                units = splitAnnexB(packet);
            }
        } else {
            units = startCode(packet, 0) != 0 ? splitAnnexB(packet) : splitLengths(packet);
        }
        remember(units);
        return join(units);
    }

    public static boolean containsType(byte[] annexB, int type) {
        for (byte[] unit : splitAnnexB(annexB)) {
            if ((unit[0] & 31) == type) return true;
        }
        return false;
    }

    private void remember(List<byte[]> units) {
        for (byte[] unit : units) {
            if ((unit[0] & 31) == 7) sps = unit.clone();
            if ((unit[0] & 31) == 8) pps = unit.clone();
        }
    }

    private void readAvcc(byte[] data) {
        lengthBytes = (data[4] & 3) + 1;
        int at = 6;
        int count = data[5] & 31;
        List<byte[]> units = new ArrayList<>();
        for (int group = 0; group < 2; group++) {
            for (int n = 0; n < count; n++) {
                if (at + 2 > data.length) throw new IllegalArgumentException("Truncated AVC config");
                int size = ((data[at] & 255) << 8) | (data[at + 1] & 255);
                at += 2;
                units.add(copyUnit(data, at, size));
                at += size;
            }
            if (group == 0) {
                if (at >= data.length) throw new IllegalArgumentException("Missing AVC PPS count");
                count = data[at++] & 255;
            }
        }
        remember(units);
        avccConfiguration = true;
    }

    private List<byte[]> splitLengths(byte[] data) {
        List<byte[]> units = new ArrayList<>();
        int at = 0;
        while (at < data.length) {
            if (at + lengthBytes > data.length) throw new IllegalArgumentException("Truncated NAL length");
            long size = 0;
            for (int n = 0; n < lengthBytes; n++) size = (size << 8) | (data[at++] & 255);
            if (size <= 0 || size > data.length - at) throw new IllegalArgumentException("Invalid NAL length");
            units.add(copyUnit(data, at, (int) size));
            at += (int) size;
        }
        return units;
    }

    private static List<byte[]> splitAnnexB(byte[] data) {
        List<byte[]> units = new ArrayList<>();
        int at = 0;
        while (at < data.length) {
            int prefix = startCode(data, at);
            if (prefix == 0) throw new IllegalArgumentException("Invalid Annex-B start code");
            int begin = at + prefix;
            int end = begin;
            while (end < data.length && startCode(data, end) == 0) end++;
            // Annex-B trailing_zero_8bits are not part of the NAL unit.
            int payloadEnd = end;
            while (payloadEnd > begin && data[payloadEnd - 1] == 0) payloadEnd--;
            units.add(copyUnit(data, begin, payloadEnd - begin));
            at = end;
        }
        return units;
    }

    private static int startCode(byte[] data, int at) {
        if (at + 2 >= data.length || data[at] != 0 || data[at + 1] != 0) return 0;
        if (data[at + 2] == 1) return 3;
        return at + 3 < data.length && data[at + 2] == 0 && data[at + 3] == 1 ? 4 : 0;
    }

    private static byte[] copyUnit(byte[] data, int begin, int size) {
        if (size <= 0 || begin < 0 || size > data.length - begin) {
            throw new IllegalArgumentException("Empty or truncated H.264 NAL");
        }
        int type = data[begin] & 31;
        if ((data[begin] & 128) != 0 || type == 0 || type > 23) {
            throw new IllegalArgumentException("Invalid H.264 NAL header");
        }
        byte[] unit = new byte[size];
        System.arraycopy(data, begin, unit, 0, size);
        return unit;
    }

    private static byte[] join(List<byte[]> units) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] unit : units) {
            if (out.size() > MAX_PACKET - 4 - unit.length) {
                throw new IllegalArgumentException("Normalized H.264 packet too large");
            }
            out.write(0); out.write(0); out.write(0); out.write(1);
            out.write(unit, 0, unit.length);
        }
        return out.toByteArray();
    }

    private static void requireSize(byte[] packet) {
        if (packet == null || packet.length > MAX_PACKET) {
            throw new IllegalArgumentException("Invalid H.264 packet size");
        }
    }
}
