package com.musenative.noise;

import java.io.ByteArrayOutputStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** NoiseTransportFrame chunking. Port of linux/src/musegadget/noise/framing.py. */
public final class NoiseFraming {
    private NoiseFraming() {}

    public static final int MAX_CHUNK_PAYLOAD = 65489;
    public static final int MAX_PENDING_ASSEMBLIES = 16;
    public static final int MAX_TOTAL_CHUNKS = 256;
    public static final int MAX_ASSEMBLY_BYTES = 16 * 1024 * 1024;
    public static final int ASSEMBLY_TTL_SECONDS = 60;

    /** Where chunk ids come from (Python: framing._random_int64). Injectable for byte-exact tests. */
    public interface ChunkIds {
        long next();
    }

    public static final ChunkIds RANDOM_CHUNK_IDS = new ChunkIds() {
        private final SecureRandom random = new SecureRandom();

        @Override
        public long next() {
            return random.nextLong();
        }
    };

    public static final class Frame {
        public long chunkId;
        public long chunkIndex;
        public long totalChunks = 1;
        public byte[] payload = new byte[0];

        public Frame() {}

        public Frame(long chunkId, long chunkIndex, long totalChunks, byte[] payload) {
            this.chunkId = chunkId;
            this.chunkIndex = chunkIndex;
            this.totalChunks = totalChunks;
            this.payload = payload;
        }
    }

    public static byte[] encodeFrame(Frame frame) {
        Proto.Writer w = new Proto.Writer();
        if (frame.chunkId != 0) w.int64Field(1, frame.chunkId);
        if (frame.chunkIndex != 0) w.uint32Field(2, frame.chunkIndex);
        if (frame.totalChunks != 0) w.uint32Field(3, frame.totalChunks);
        if (frame.payload.length > 0) w.bytesField(4, frame.payload);
        return w.toByteArray();
    }

    public static Frame decodeFrame(byte[] data) {
        Frame f = new Frame();
        Proto.Reader r = new Proto.Reader(data);
        while (r.hasMore()) {
            r.readKey();
            switch (r.field) {
                case 1:
                    r.expect(Proto.WIRE_VARINT, "NoiseTransportFrame.chunk_id");
                    f.chunkId = r.readVarint();
                    break;
                case 2:
                    r.expect(Proto.WIRE_VARINT, "NoiseTransportFrame.chunk_index");
                    f.chunkIndex = Proto.decodeUint32(r.readVarint());
                    break;
                case 3:
                    r.expect(Proto.WIRE_VARINT, "NoiseTransportFrame.total_chunks");
                    f.totalChunks = Proto.decodeUint32(r.readVarint());
                    break;
                case 4:
                    r.expect(Proto.WIRE_DELIMITED, "NoiseTransportFrame.payload");
                    f.payload = r.readDelimited();
                    break;
                default:
                    r.skip();
            }
        }
        return f;
    }

    /** Splits {@code data} into encoded frames sharing one chunk id. */
    public static List<byte[]> encodeFrames(byte[] data, long chunkId) {
        int total = Math.max(1, (data.length + MAX_CHUNK_PAYLOAD - 1) / MAX_CHUNK_PAYLOAD);
        if (total > MAX_TOTAL_CHUNKS) {
            throw new IllegalArgumentException("payload too large for noise framing (" + data.length + " bytes, "
                + total + " chunks > " + MAX_TOTAL_CHUNKS + ")");
        }
        List<byte[]> frames = new ArrayList<byte[]>(total);
        if (data.length == 0) {
            frames.add(encodeFrame(new Frame(chunkId, 0, 1, new byte[0])));
            return frames;
        }
        for (int index = 0; index < total; index++) {
            int start = index * MAX_CHUNK_PAYLOAD;
            int n = Math.min(MAX_CHUNK_PAYLOAD, data.length - start);
            byte[] chunk = new byte[n];
            System.arraycopy(data, start, chunk, 0, n);
            frames.add(encodeFrame(new Frame(chunkId, index, total, chunk)));
        }
        return frames;
    }

    /** Reassembles chunked frames. Poisoned for good after any failure. */
    public static final class Decoder {
        private static final class Assembly {
            final Map<Long, byte[]> chunks = new HashMap<Long, byte[]>();
            long total;
            long totalBytes;
            long createdAtNanos;
        }

        private final Map<Long, Assembly> pending = new LinkedHashMap<Long, Assembly>();
        private boolean poisoned;

        /** The reassembled payload, or null while more chunks are due. */
        public byte[] decode(byte[] frameBytes) {
            if (poisoned) throw new IllegalStateException("NoiseFrameDecoder: poisoned after prior failure");
            try {
                Frame frame = decodeFrame(frameBytes);
                if (frame.totalChunks < 1 || frame.totalChunks > MAX_TOTAL_CHUNKS) {
                    throw new IllegalArgumentException("invalid totalChunks: " + frame.totalChunks);
                }
                if (frame.chunkIndex < 0 || frame.chunkIndex >= frame.totalChunks) {
                    throw new IllegalArgumentException("chunkIndex " + frame.chunkIndex + " out of range [0, "
                        + frame.totalChunks + ")");
                }
                if (frame.payload.length > MAX_CHUNK_PAYLOAD) {
                    throw new IllegalArgumentException("payload too large for noise frame (" + frame.payload.length
                        + " bytes)");
                }
                long now = System.nanoTime();
                for (Iterator<Assembly> it = pending.values().iterator(); it.hasNext();) {
                    if (now - it.next().createdAtNanos > ASSEMBLY_TTL_SECONDS * 1000000000L) it.remove();
                }
                Long id = Long.valueOf(frame.chunkId);
                Assembly assembly = pending.get(id);
                if (assembly == null) {
                    if (pending.size() >= MAX_PENDING_ASSEMBLIES) {
                        throw new IllegalArgumentException("too many pending noise frame assemblies");
                    }
                    assembly = new Assembly();
                    assembly.total = frame.totalChunks;
                    assembly.createdAtNanos = now;
                    pending.put(id, assembly);
                }
                if (assembly.total != frame.totalChunks) {
                    pending.remove(id);
                    throw new IllegalArgumentException("inconsistent totalChunks for chunkId: expected "
                        + assembly.total + ", got " + frame.totalChunks);
                }
                Long index = Long.valueOf(frame.chunkIndex);
                if (assembly.chunks.containsKey(index)) {
                    pending.remove(id);
                    throw new IllegalArgumentException("duplicate chunkIndex " + frame.chunkIndex);
                }
                assembly.totalBytes += frame.payload.length;
                if (assembly.totalBytes > MAX_ASSEMBLY_BYTES) {
                    pending.remove(id);
                    throw new IllegalArgumentException("assembly exceeded byte budget");
                }
                assembly.chunks.put(index, frame.payload);
                if (assembly.chunks.size() < assembly.total) return null;
                pending.remove(id);
                if (assembly.total == 1) return assembly.chunks.get(Long.valueOf(0));
                ByteArrayOutputStream out = new ByteArrayOutputStream((int) assembly.totalBytes);
                for (long i = 0; i < assembly.total; i++) {
                    byte[] part = assembly.chunks.get(Long.valueOf(i));
                    out.write(part, 0, part.length);
                }
                return out.toByteArray();
            } catch (RuntimeException e) {
                poisoned = true;
                throw e;
            }
        }
    }
}
