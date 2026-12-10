package app.gearslip.carplay;

import java.nio.ByteBuffer;

/** BT.601 limited-range ARGB to YUV420 conversion, including padded/interleaved Image planes. */
public final class Yuv420 {
    private Yuv420() {}

    public static void writeArgb(int[] argb, int width, int height,
            ByteBuffer y, int yRow, int yPixel,
            ByteBuffer u, int uRow, int uPixel,
            ByteBuffer v, int vRow, int vPixel) {
        if (width <= 0 || height <= 0 || (width & 1) != 0 || (height & 1) != 0
                || (long) width * height > argb.length) {
            throw new IllegalArgumentException("Invalid even YUV420 dimensions");
        }
        checkPlane(y, width, height, yRow, yPixel);
        checkPlane(u, width / 2, height / 2, uRow, uPixel);
        checkPlane(v, width / 2, height / 2, vRow, vPixel);
        int yBase = y.position(), uBase = u.position(), vBase = v.position();
        for (int row = 0; row < height; row += 2) {
            for (int col = 0; col < width; col += 2) {
                int sumR = 0, sumG = 0, sumB = 0;
                for (int dy = 0; dy < 2; dy++) {
                    for (int dx = 0; dx < 2; dx++) {
                        int pixel = argb[(row + dy) * width + col + dx];
                        int r = (pixel >>> 16) & 255, g = (pixel >>> 8) & 255, b = pixel & 255;
                        sumR += r; sumG += g; sumB += b;
                        int luma = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
                        y.put(yBase + (row + dy) * yRow + (col + dx) * yPixel, (byte) clamp(luma));
                    }
                }
                int r = (sumR + 2) / 4, g = (sumG + 2) / 4, b = (sumB + 2) / 4;
                int cb = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                int cr = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                u.put(uBase + (row / 2) * uRow + (col / 2) * uPixel, (byte) clamp(cb));
                v.put(vBase + (row / 2) * vRow + (col / 2) * vPixel, (byte) clamp(cr));
            }
        }
    }

    private static void checkPlane(ByteBuffer buffer, int width, int height, int row, int pixel) {
        if (buffer == null || row <= 0 || pixel <= 0 || buffer.isReadOnly()
                || (long) (width - 1) * pixel + 1 > row
                || (long) (height - 1) * row + (long) (width - 1) * pixel >= buffer.remaining()) {
            throw new IllegalArgumentException("YUV plane is too small or has invalid strides");
        }
    }

    private static int clamp(int value) { return Math.max(0, Math.min(255, value)); }
}
