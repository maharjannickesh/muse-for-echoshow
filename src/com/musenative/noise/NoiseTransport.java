package com.musenative.noise;

import java.util.ArrayList;
import java.util.List;

/**
 * Encrypts requests and decrypts responses on an established Noise session.
 * Port of linux/src/musegadget/noise/transport.py. Not thread safe: callers
 * serialize sends (NoiseSession's send lock) and have one reader.
 */
public final class NoiseTransport {
    private static final byte[] EMPTY_AD = new byte[0];

    public static final class EncryptedFrames {
        public final long streamId;
        public final List<byte[]> frames;

        EncryptedFrames(long streamId, List<byte[]> frames) {
            this.streamId = streamId;
            this.frames = frames;
        }
    }

    private final CipherState send;
    private final CipherState recv;
    private final NoiseFraming.Decoder decoder = new NoiseFraming.Decoder();
    private final NoiseFraming.ChunkIds chunkIds;
    private long nextStreamId = 1;
    private volatile boolean dead;

    public NoiseTransport(CipherState send, CipherState recv) {
        this(send, recv, NoiseFraming.RANDOM_CHUNK_IDS);
    }

    public NoiseTransport(CipherState send, CipherState recv, NoiseFraming.ChunkIds chunkIds) {
        this.send = send;
        this.recv = recv;
        this.chunkIds = chunkIds;
    }

    private void assertAlive() {
        if (dead) throw new NoiseProtocolException("NoiseTransport: dead after prior failure");
    }

    /** A whole request in one frame (end_body set). */
    public EncryptedFrames encryptHttpRequest(String method, String path, byte[] body, int service,
                                              List<Envelope.Header> headers) {
        return sendRequest(method, path, body, service, headers, true);
    }

    /** A request head whose body follows as body chunks. */
    public EncryptedFrames startStreamRequest(String method, String path, int service,
                                              List<Envelope.Header> headers) {
        return sendRequest(method, path, new byte[0], service, headers, false);
    }

    private EncryptedFrames sendRequest(String method, String path, byte[] body, int service,
                                        List<Envelope.Header> headers, boolean endBody) {
        assertAlive();
        try {
            long streamId = nextStreamId++;
            Envelope.ServiceFrame frame = Envelope.ServiceFrame.request(streamId, method, path, headers, body, endBody);
            return new EncryptedFrames(streamId, encryptRequest(service, frame));
        } catch (RuntimeException e) {
            dead = true;
            throw e;
        }
    }

    public List<byte[]> encryptBodyChunk(long streamId, byte[] data, int service, boolean endBody) {
        assertAlive();
        try {
            return encryptRequest(service, Envelope.ServiceFrame.bodyChunk(streamId, data, endBody));
        } catch (RuntimeException e) {
            dead = true;
            throw e;
        }
    }

    public List<byte[]> encryptReset(long streamId, int service, String reason, int code) {
        assertAlive();
        try {
            return encryptRequest(service, Envelope.ServiceFrame.reset(streamId, code, reason));
        } catch (RuntimeException e) {
            dead = true;
            throw e;
        }
    }

    /** The decrypted response/body_chunk/reset frame, or null while a chunked message is incomplete. */
    public Envelope.ServiceFrame decryptFrame(byte[] ciphertext) {
        assertAlive();
        try {
            byte[] plain = recv.decryptWithAd(EMPTY_AD, ciphertext);
            byte[] reassembled = decoder.decode(plain);
            if (reassembled == null) return null;
            byte[] payload = Envelope.decodeServiceResponse(reassembled);
            if (payload.length == 0) throw new NoiseProtocolException("empty ServiceResponse payload");
            Envelope.ServiceFrame frame = Envelope.decodeServiceFrame(payload);
            if (frame.kind == Envelope.KIND_REQUEST) {
                throw new NoiseProtocolException("NoiseTransport: unexpected request frame from server");
            }
            return frame.kind == Envelope.KIND_NONE ? null : frame;
        } catch (RuntimeException e) {
            dead = true;
            throw e;
        }
    }

    private List<byte[]> encryptRequest(int service, Envelope.ServiceFrame frame) {
        byte[] requestBytes = Envelope.encodeServiceRequest(service, Envelope.encodeServiceFrame(frame));
        List<byte[]> protoFrames = NoiseFraming.encodeFrames(requestBytes, chunkIds.next());
        List<byte[]> out = new ArrayList<byte[]>(protoFrames.size());
        for (byte[] f : protoFrames) out.add(send.encryptWithAd(EMPTY_AD, f));
        return out;
    }
}
