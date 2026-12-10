package app.gearslip.carplay;

public final class ReceiverFeaturesTest {
    public static void main(String[] args) {
        for (String value : new String[] {null, "", "?", "0x1,", "-1", "100000000", "1,100000000", "1,40,1"})
            check(ReceiverFeatures.requiresHap(value) == null);
        for (String value : new String[] {"0x1,0x40", " 0xFFFFFFFF , 0X41 ", "0,40"})
            check(Boolean.TRUE.equals(ReceiverFeatures.requiresHap(value)));
        for (String value : new String[] {"0x1", "1,0", "FFFFFFFF,3F"})
            check(Boolean.FALSE.equals(ReceiverFeatures.requiresHap(value)));
        check(ReceiverFeatures.publicKey("00000000000000000000000000000000000000000000000000000000000000ff")[31] == (byte) 255);
        check(ReceiverFeatures.publicKey("short") == null);
        check(ReceiverFeatures.publicKey(null) == null);
        System.out.println("ReceiverFeaturesTest: 17 checks passed");
    }
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
}
