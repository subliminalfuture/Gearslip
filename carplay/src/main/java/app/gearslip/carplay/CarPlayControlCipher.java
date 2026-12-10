/* SPDX-License-Identifier: GPL-3.0-only
 * Protocol translation of DroidCar ControlCipher.kt, revision
 * 1325ea70bff4a7027f425f157414e92d09fa63e6, GPL-3.0.
 */
package app.gearslip.carplay;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** HAP AEAD records: LE16 plaintext length as AAD, ciphertext, 16-byte tag.
 * Each direction has its own key and monotonic 64-bit nonce counter.
 */
public final class CarPlayControlCipher {
    public static final int SEND_FRAGMENT = 1422;
    private static final ScheduledExecutorService DEADLINES = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "carplay-record-deadlines"); thread.setDaemon(true); return thread;
    });
    private final byte[] readKey, writeKey;
    private long readCounter, writeCounter;
    public CarPlayControlCipher(byte[] readKey, byte[] writeKey) {
        if (readKey == null || readKey.length != 32 || writeKey == null || writeKey.length != 32)
            throw new IllegalArgumentException("HAP keys must be 32 bytes");
        this.readKey = readKey.clone(); this.writeKey = writeKey.clone();
    }

    public synchronized byte[] encrypt(byte[] plain) throws IOException {
        if (plain == null || plain.length > BinaryPlist.MAX_BYTES + 32768) throw new IOException("HAP record size limit");
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        for (int at = 0; at < plain.length || at == 0; at += SEND_FRAGMENT) {
            if (writeCounter == -1L) throw new IOException("HAP write counter exhausted");
            int length = Math.min(SEND_FRAGMENT, plain.length - at);
            byte[] aad = {(byte) length, (byte) (length >>> 8)};
            byte[] sealed = CarPlayPairing.seal(writeKey, CarPlayPairing.nonce(writeCounter), Arrays.copyOfRange(plain, at, at + length), aad);
            wire.write(aad); wire.write(sealed); writeCounter++;
        }
        return wire.toByteArray();
    }

    public synchronized byte[] decryptRecord(byte[] header, byte[] sealed) throws IOException {
        if (header == null || header.length != 2 || sealed == null) throw new IOException("Invalid HAP frame");
        int length = (header[0] & 255) | ((header[1] & 255) << 8);
        if (sealed.length != length + 16 || readCounter == -1L) throw new IOException("Invalid HAP frame size/counter");
        byte[] plain = CarPlayPairing.open(readKey, CarPlayPairing.nonce(readCounter), sealed, header);
        readCounter++;
        return plain;
    }

    public InputStream input(InputStream raw, Socket socket) {
        return new InputStream() {
            private byte[] plain = new byte[0];
            private int at;
            @Override public int read() throws IOException {
                while (at == plain.length) {
                    int low = raw.read();
                    if (low < 0) return -1;
                    // Idle reads may wait, but a partially delivered encrypted
                    // record cannot stall the event thread forever.
                    ScheduledFuture<?> deadline = socket == null ? null : DEADLINES.schedule(() -> {
                        try { socket.close(); } catch (IOException ignored) {}
                    }, 5, TimeUnit.SECONDS);
                    try {
                        int high = raw.read(); if (high < 0) throw new EOFException("Truncated HAP length");
                        byte[] header = {(byte) low, (byte) high};
                        int length = low | (high << 8);
                        byte[] sealed = new byte[length + 16]; readFully(raw, sealed);
                        plain = decryptRecord(header, sealed); at = 0;
                    } finally { if (deadline != null) deadline.cancel(false); }
                }
                return plain[at++] & 255;
            }
            @Override public int read(byte[] out, int offset, int length) throws IOException {
                if (offset < 0 || length < 0 || offset > out.length - length) throw new IndexOutOfBoundsException();
                if (length == 0) return 0;
                int first = read(); if (first < 0) return -1;
                out[offset] = (byte) first;
                int copied = Math.min(length - 1, plain.length - at);
                System.arraycopy(plain, at, out, offset + 1, copied); at += copied;
                return copied + 1;
            }
            @Override public void close() throws IOException { raw.close(); }
        };
    }

    public OutputStream output(OutputStream raw) {
        return new OutputStream() {
            @Override public void write(int value) throws IOException { write(new byte[] {(byte) value}); }
            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                if (offset < 0 || length < 0 || offset > bytes.length - length) throw new IndexOutOfBoundsException();
                if (length == 0) return;
                raw.write(encrypt(Arrays.copyOfRange(bytes, offset, offset + length)));
            }
            @Override public void flush() throws IOException { raw.flush(); }
            @Override public void close() throws IOException { raw.close(); }
        };
    }

    private static void readFully(InputStream stream, byte[] out) throws IOException {
        int at = 0;
        while (at < out.length) {
            int count = stream.read(out, at, out.length - at);
            if (count < 0) throw new EOFException("Truncated HAP body");
            if (count > 0) at += count;
        }
    }
}
