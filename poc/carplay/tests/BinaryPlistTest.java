import app.gearslip.carplay.BinaryPlist;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;

public final class BinaryPlistTest {
    private static int checks;
    public static void main(String[] args) throws Exception {
        // Generated independently by Python 3 plistlib, not this encoder.
        byte[] python = Base64.getDecoder().decode("YnBsaXN0MDDUAQIDBAUGDg9UZGF0YVhkaXNwbGF5c18QGGtlZXBBbGl2ZVNlbmRTdGF0c0FzQm9keVhuZWdhdGl2ZUIA/6EH0wgJCgsMDVxoZWlnaHRQaXhlbHNUdXVpZFt3aWR0aFBpeGVscxEB4GYAdABlAHMAdAAtAPwRAyAJE///////////CBEWHzpDRkhPXGFtcH2AgQAAAAAAAAEBAAAAAAAAABAAAAAAAAAAAAAAAAAAAACK");
        Map<String, Object> dict = BinaryPlist.dictionary(BinaryPlist.decode(python));
        yes(Boolean.TRUE.equals(dict.get("keepAliveSendStatsAsBody")), "Python boolean");
        yes(dict.get("negative").equals(-1L), "Python signed integer");
        yes(Arrays.equals((byte[]) dict.get("data"), new byte[] {0, (byte) 255}), "Python binary data");
        Map<String, Object> display = BinaryPlist.dictionary(((List<?>) dict.get("displays")).get(0));
        yes(display.get("widthPixels").equals(800L), "Python display width");
        yes(display.get("uuid").equals("test-ü"), "Python UTF16 string");
        Map<String, Object> ours = BinaryPlist.dictionary(BinaryPlist.decode(BinaryPlist.encode(dict)));
        yes(ours.get("negative").equals(-1L), "Preserve signed value");
        yes(Arrays.equals((byte[]) ours.get("data"), (byte[]) dict.get("data")), "Preserve data");
        List<Object> large = new ArrayList<>();
        for (int i = 0; i < 600; i++) large.add("entry " + i);
        List<?> decoded = (List<?>) BinaryPlist.decode(BinaryPlist.encode(large));
        yes(decoded.size() == 600 && decoded.get(599).equals("entry 599"), "Wide reference/offset tables");
        yes(BinaryPlist.decode(BinaryPlist.encode(null)) == null, "Null round trip");
        yes(BinaryPlist.decode(BinaryPlist.encode(1.25)).equals(1.25), "Double round trip");
        yes(BinaryPlist.number("0x854", 0) == 0x854, "Numeric strings from receiver");
        rejects(new byte[40]);
        rejects(Arrays.copyOf(python, python.length - 1));
        byte[] cyclic = BinaryPlist.encode(Arrays.asList("x"));
        // First object is the array, and its first reference follows its marker.
        cyclic[9] = 0;
        rejects(cyclic);
        byte[] badRoot = python.clone(); Arrays.fill(badRoot, badRoot.length - 16, badRoot.length - 8, (byte) 255); rejects(badRoot);
        System.out.println("Binary plist checks passed: " + checks);
    }
    private static void rejects(byte[] input) throws Exception {
        try { BinaryPlist.decode(input); throw new AssertionError("Malformed plist accepted"); }
        catch (IOException expected) { checks++; }
    }
    private static void yes(boolean condition, String message) { if (!condition) throw new AssertionError(message); checks++; }
}
