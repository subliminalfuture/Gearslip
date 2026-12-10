/* SPDX-License-Identifier: GPL-3.0-only
 * HAP DataStream framing from DroidCar/OrangeCar GPL-3.0 protocol references,
 * revisions1325ea70bff4a7027f425f157414e92d09fa63e6/31a4625c6e6e8d7de2cc5a53d4ec28b437dfcbdd.
 */
package app.gearslip.carplay;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Paired HAP screen stream: header is AAD, counter nonce, 16-byte tag. */
public final class CarPlayPairedVideoPacket {
    private final byte[] key;
    private final CarPlayVideoPacket plaintextHeaders;
    private long counter;
    public CarPlayPairedVideoPacket(long streamId, byte[] pairingSharedSecret) {
        if (pairingSharedSecret == null || pairingSharedSecret.length != 32 || streamId <= 0)
            throw new IllegalArgumentException("Valid paired stream secret/id required");
        key = CarPlayPairing.hkdf(pairingSharedSecret, "DataStream-Salt" + streamId, "DataStream-Output-Encryption-Key");
        // The legacy object's configuration/keepalive functions are plaintext
        // header builders only; its AES state is never used in this profile.
        plaintextHeaders = new CarPlayVideoPacket(streamId, new byte[16], true);
    }
    public synchronized byte[] configuration(byte[] annexB, int width, int height) {
        return plaintextHeaders.configuration(annexB, width, height);
    }
    public synchronized byte[] keepAlive(boolean statsAsBody) { return plaintextHeaders.keepAlive(statsAsBody); }
    public synchronized byte[] frame(byte[] annexB, long ntp) throws IOException {
        if (counter == -1L) throw new IOException("HAP video counter exhausted");
        byte[] plain = CarPlayVideoPacket.accessUnitToAvcc(annexB);
        if (plain.length > CarPlayVideoPacket.MAX_PAYLOAD - 16) throw new IOException("HAP video size limit");
        byte[] header = new byte[128];
        ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).putInt(0, plain.length + 16).putLong(8, ntp);
        byte[] sealed = CarPlayPairing.seal(key, CarPlayPairing.nonce(counter), plain, header);
        counter++;
        return CarPlayPairing.concat(header, sealed);
    }
}
