package app.gearslip.carplay;

/** Bounded mDNS receiver metadata; unknown features never select the unpaired profile. */
final class ReceiverFeatures {
    private ReceiverFeatures() {}
    static Boolean requiresHap(String features) {
        if (features == null || features.trim().isEmpty()) return null;
        String[] words = features.split(",", -1);
        if (words.length > 2) return null;
        long high = 0;
        for (int i = 0; i < words.length; i++) {
            String word = words[i].trim().replaceFirst("^0[xX]", "");
            if (!word.matches("[0-9a-fA-F]{1,8}")) return null;
            long value = Long.parseLong(word, 16);
            if (i == 1) high = value;
        }
        return (high & (1L << 6)) != 0;
    }
    static byte[] publicKey(String value) {
        if (value == null || !value.matches("[0-9A-Fa-f]{64}")) return null;
        byte[] result = new byte[32];
        for (int n = 0; n < 32; n++) result[n] = (byte) Integer.parseInt(value.substring(n * 2, n * 2 + 2), 16);
        return result;
    }
}
