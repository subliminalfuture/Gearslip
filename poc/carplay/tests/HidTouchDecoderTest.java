package app.gearslip.carplay;

public final class HidTouchDecoderTest {
    private static int checks;
    public static void main(String[] args) {
        // Actual HID grammar shapes: report ID, usage ranges, global push/pop,
        // duplicate Finger collections and signed coordinates.
        byte[] flat=hex("050d0904a10185010942150025017501950181027507950181030501150026ff7f75109502193029318102c0");
        HidTouchDecoder d=HidTouchDecoder.parse(flat);
        yes(d!=null,"Usage range and report ID");
        float[] p=d.decode(hex("0101ff7f0000"));
        yes(p!=null && p[0]==1 && p[1]==1 && p[2]==0,"Report prefix and axes");
        yes(d.decode(hex("0201ff7f0000"))==null,"Wrong report ID");
        yes(d.decode(hex("0101ff7f00"))==null,"Truncated report");
        String finger="050d0922a102094215002501750195018102750795018103a4050109300931150026ff7f751095028102b4c0";
        d=HidTouchDecoder.parse(hex("050d0904a101"+finger+finger+"c0"));
        yes(d!=null,"Push/pop globals and two Finger collections");
        p=d.decode(hex("01ff7f00400000000000"));
        yes(p!=null && p[0]==1 && p[1]==1 && Math.abs(p[2]-.5f)<.001f,"First contact retained when second is inactive");
        p=d.decode(hex("00ff7f00400100000000"));
        yes(p!=null && p[0]==0,"Second contact never mistaken for first finger");
        byte[] signed=hex("050d0904a101094215002501750195018102750795018103050109300931160080267f7f751095028102c0");
        d=HidTouchDecoder.parse(signed);
        yes(d!=null,"Signed coordinate descriptor");
        p=d.decode(hex("0100807f7f"));
        yes(p!=null && p[1]==0 && p[2]==1,"Signed coordinate normalization");
        yes(HidTouchDecoder.parse(hex("b4"))==null,"Reject pop without push");
        yes(HidTouchDecoder.parse(hex("050d0904a101"))==null,"Reject unclosed collection");
        yes(HidTouchDecoder.parse(new byte[5000])==null,"Descriptor size bound");
        byte[] relative=flat.clone();relative[relative.length-2]=6;
        yes(HidTouchDecoder.parse(relative)==null,"Relative axes are not absolute touch");
        System.out.println("HID touch descriptor checks passed: "+checks);
    }
    static byte[] hex(String s) { byte[] b=new byte[s.length()/2];for(int n=0;n<b.length;n++)b[n]=(byte)Integer.parseInt(s.substring(2*n,2*n+2),16);return b; }
    static void yes(boolean value,String message) { if(!value)throw new AssertionError(message);checks++; }
}
