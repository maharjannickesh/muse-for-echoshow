package com.musenative.pairing;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Chunked framing for messages larger than one BLE packet ({@code ble_framing.py}). Both directions
 * use the same frame: {@code 0xFE}, chunk index, total chunks, then a payload fragment. A write or
 * notification that does not start with {@code 0xFE} is a complete, unchunked message.
 */
public final class ChunkFraming {
    public static final int CHUNK_MAGIC = 0xFE;
    public static final int HEADER_BYTES = 3;
    public static final int MAX_PACKET_BYTES = 160;
    public static final int MAX_CHUNKS = 255;
    public static final int MAX_MESSAGE_BYTES = 8192;
    public static final int DEFAULT_ATT_MTU = 23;
    public static final long CHUNK_STAGGER_MS = 50;

    private ChunkFraming() {}

    /** The largest notification value at {@code mtu}: mtu - 3, capped at 160 bytes. */
    public static int notifyMax(int mtu) {
        return Math.min(mtu > 3 ? mtu - 3 : 20, MAX_PACKET_BYTES);
    }

    /** Split {@code data} into framed packets that fit one notification at {@code mtu}. */
    public static List<byte[]> encodeChunks(byte[] data, int mtu) {
        int usable = notifyMax(mtu) - HEADER_BYTES;
        if (usable <= 0) throw new IllegalArgumentException("mtu too small: " + mtu);
        int total = data.length == 0 ? 1 : (data.length + usable - 1) / usable;
        if (total > MAX_CHUNKS) {
            throw new IllegalArgumentException("message needs " + total + " chunks (max " + MAX_CHUNKS + ")");
        }
        List<byte[]> packets = new ArrayList<byte[]>(total);
        for (int i = 0; i < total; i++) {
            int from = i * usable;
            int n = Math.min(usable, data.length - from);
            byte[] packet = new byte[HEADER_BYTES + n];
            packet[0] = (byte) CHUNK_MAGIC;
            packet[1] = (byte) i;
            packet[2] = (byte) total;
            System.arraycopy(data, from, packet, HEADER_BYTES, n);
            packets.add(packet);
        }
        return packets;
    }

    /**
     * Reassembles chunked writes, strictly in order. Index 0, or a change in the total, starts a new
     * message. An out-of-order chunk or an oversize message discards what has been collected.
     */
    public static final class Assembler {
        private final int maxBytes;
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        private int total;
        private int next;

        public Assembler() { this(MAX_MESSAGE_BYTES); }

        public Assembler(int maxBytes) { this.maxBytes = maxBytes; }

        public synchronized void reset() {
            buf.reset();
            total = 0;
            next = 0;
        }

        /** Add one write; returns a complete message once one is available, else null. */
        public synchronized byte[] feed(byte[] packet) {
            if (packet.length < HEADER_BYTES || (packet[0] & 0xFF) != CHUNK_MAGIC) return packet.clone();
            int index = packet[1] & 0xFF;
            int count = packet[2] & 0xFF;
            if (count == 0) {
                reset();
                return null;
            }
            if (index == 0 || count != total) {
                reset();
                total = count;
            }
            if (index != next || index >= total) {
                reset();
                return null;
            }
            int n = packet.length - HEADER_BYTES;
            if (buf.size() + n > maxBytes) {
                reset();
                return null;
            }
            buf.write(packet, HEADER_BYTES, n);
            next = index + 1;
            if (next < total) return null;
            byte[] message = buf.toByteArray();
            reset();
            return message;
        }
    }
}
