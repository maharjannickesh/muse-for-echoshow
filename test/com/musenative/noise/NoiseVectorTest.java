package com.musenative.noise;

import com.musenative.voice.Json;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Byte-for-byte checks against vectors produced by the SDK's own Python
 * noise modules (test/gen_vectors.py -> test/vectors/noise.json).
 */
public final class NoiseVectorTest {
    static int checks = 0;

    static byte[] hex(String s) {
        byte[] o = new byte[s.length() / 2];
        for (int i = 0; i < o.length; i++) o[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return o;
    }

    static String hex(byte[] b) {
        char[] d = "0123456789abcdef".toCharArray();
        char[] out = new char[b.length * 2];
        for (int i = 0; i < b.length; i++) {
            out[2 * i] = d[(b[i] >> 4) & 15];
            out[2 * i + 1] = d[b[i] & 15];
        }
        return new String(out);
    }

    static void eq(String name, Object want, Object got) {
        checks++;
        if (want == null ? got != null : !want.equals(got)) {
            String w = String.valueOf(want), g = String.valueOf(got);
            if (w.length() > 300) w = w.substring(0, 300) + "...(" + w.length() + ")";
            if (g.length() > 300) g = g.substring(0, 300) + "...(" + g.length() + ")";
            throw new AssertionError(name + "\n want " + w + "\n got  " + g);
        }
    }

    static void fails(String name, Runnable r) {
        checks++;
        try {
            r.run();
        } catch (RuntimeException e) {
            return;
        }
        throw new AssertionError(name + ": expected a failure");
    }

    static final class Fixed implements NoiseXX.KeySource {
        final List<byte[]> queue = new ArrayList<byte[]>();

        Fixed(String... keys) {
            for (String k : keys) queue.add(hex(k));
        }

        @Override
        public byte[] nextPrivateKey() {
            return queue.remove(0);
        }
    }

    static String str(Map<String, Object> m, String k) {
        return (String) m.get(k);
    }

    static long num(Map<String, Object> m, String k) {
        return ((Number) m.get(k)).longValue();
    }

    static List<Envelope.Header> headers(Object raw) {
        List<Envelope.Header> out = new ArrayList<Envelope.Header>();
        for (Object h : Json.asList(raw)) {
            List<Object> pair = Json.asList(h);
            out.add(new Envelope.Header((String) pair.get(0), (String) pair.get(1)));
        }
        return out;
    }

    static String headerText(List<Envelope.Header> headers) {
        StringBuilder sb = new StringBuilder();
        for (Envelope.Header h : headers) sb.append('[').append(h.key).append('=').append(h.value).append(']');
        return sb.toString();
    }

    static Envelope.ServiceFrame frameOf(Map<String, Object> d) {
        long id = num(d, "stream_id");
        Object kind = d.get("kind");
        if (kind == null) {
            Envelope.ServiceFrame f = new Envelope.ServiceFrame();
            f.streamId = id;
            return f;
        }
        if (kind.equals("request")) {
            return Envelope.ServiceFrame.request(id, str(d, "verb"), str(d, "path"), headers(d.get("headers")),
                hex(str(d, "body")), (Boolean) d.get("end_body"));
        }
        if (kind.equals("response")) {
            return Envelope.ServiceFrame.response(id, (int) num(d, "status"), headers(d.get("headers")),
                hex(str(d, "body")), (Boolean) d.get("end_body"));
        }
        if (kind.equals("body_chunk")) {
            return Envelope.ServiceFrame.bodyChunk(id, hex(str(d, "body")), (Boolean) d.get("end_body"));
        }
        return Envelope.ServiceFrame.reset(id, (int) num(d, "code"), str(d, "reason"));
    }

    static String show(Envelope.ServiceFrame f) {
        return f.streamId + "|" + f.kind + "|" + f.verb + "|" + f.path + "|" + headerText(f.headers) + "|"
            + hex(f.body) + "|" + f.endBody + "|" + f.status + "|" + f.resetCode + "|" + f.reason;
    }

    public static void main(String[] args) throws Exception {
        File file = new File(args.length > 0 ? args[0] : "test/vectors/noise.json");
        Map<String, Object> root = Json.asObject(Json.parse(Files.readAllBytes(file.toPath())));

        // --- framing ---
        for (Object o : Json.asList(root.get("frames"))) {
            Map<String, Object> v = Json.asObject(o);
            NoiseFraming.Frame f = new NoiseFraming.Frame(num(v, "chunk_id"), num(v, "chunk_index"),
                num(v, "total_chunks"), hex(str(v, "payload")));
            eq("frame encode", str(v, "encoded"), hex(NoiseFraming.encodeFrame(f)));
            NoiseFraming.Frame d = NoiseFraming.decodeFrame(hex(str(v, "encoded")));
            eq("frame chunk_id", f.chunkId, d.chunkId);
            eq("frame chunk_index", f.chunkIndex, d.chunkIndex);
            // total_chunks 0 is omitted on the wire and decodes to the default 1, as in Python.
            eq("frame total_chunks", f.totalChunks == 0 ? 1L : f.totalChunks, d.totalChunks);
            eq("frame payload", hex(f.payload), hex(d.payload));
        }

        // --- envelopes ---
        for (Object o : Json.asList(root.get("service_frames"))) {
            Map<String, Object> v = Json.asObject(o);
            Envelope.ServiceFrame f = frameOf(Json.asObject(v.get("frame")));
            byte[] encoded = Envelope.encodeServiceFrame(f);
            eq("service frame encode", str(v, "encoded"), hex(encoded));
            eq("service frame decode", show(f), show(Envelope.decodeServiceFrame(hex(str(v, "encoded")))));
            int service = (int) num(v, "service");
            eq("request envelope", str(v, "request_envelope"), hex(Envelope.encodeServiceRequest(service, encoded)));
            Envelope.ServiceRequest req = Envelope.decodeServiceRequest(hex(str(v, "request_envelope")));
            eq("request envelope service", service, req.service);
            eq("request envelope payload", hex(encoded), hex(req.payload));
            eq("response envelope", str(v, "response_envelope"), hex(Envelope.encodeResponseEnvelope(f)));
            eq("response envelope decode", hex(encoded),
                hex(Envelope.decodeServiceResponse(hex(str(v, "response_envelope")))));
        }

        // --- handshake + transport sealing ---
        int handshakes = 0, clientFrames = 0, serverFrames = 0;
        for (Object o : Json.asList(root.get("handshakes"))) {
            Map<String, Object> v = Json.asObject(o);
            handshakes++;
            NoiseXX.Initiator initiator = new NoiseXX.Initiator(new Fixed(str(v, "i_e"), str(v, "i_s")));
            NoiseXX.Responder responder = new NoiseXX.Responder(new Fixed(str(v, "r_e"), str(v, "r_s")),
                hex(str(v, "r_payload")));
            initiator.initialize();
            responder.initialize();
            byte[] msg1 = initiator.writeMessage1();
            eq("msg1", str(v, "msg1"), hex(msg1));
            byte[] msg2 = responder.readMessage1AndWriteMessage2(msg1);
            eq("msg2 (Java responder)", str(v, "msg2"), hex(msg2));
            eq("msg2 payload", str(v, "r_payload"), hex(initiator.readMessage2(hex(str(v, "msg2")))));
            byte[] msg3 = initiator.writeMessage3();
            eq("msg3", str(v, "msg3"), hex(msg3));
            eq("handshake hash (initiator)", str(v, "hash"), hex(initiator.handshakeHash()));
            responder.readMessage3(msg3);
            eq("handshake hash (responder)", str(v, "hash"), hex(responder.handshakeHash()));
            CipherState[] ic = initiator.split();
            CipherState[] rc = responder.split();

            final List<Long> ids = new ArrayList<Long>();
            NoiseTransport transport = new NoiseTransport(ic[0], ic[1], new NoiseFraming.ChunkIds() {
                @Override
                public long next() {
                    return ids.remove(0);
                }
            });
            NoiseFraming.Decoder vmDecoder = new NoiseFraming.Decoder();
            for (Object c : Json.asList(v.get("client_ops"))) {
                Map<String, Object> op = Json.asObject(c);
                ids.add(num(op, "chunk_id"));
                String kind = str(op, "op");
                int service = (int) num(op, "service");
                List<byte[]> frames;
                if (kind.equals("http")) {
                    NoiseTransport.EncryptedFrames enc = transport.encryptHttpRequest(str(op, "method"),
                        str(op, "path"), hex(str(op, "body")), service, headers(op.get("headers")));
                    eq("stream id", num(op, "stream_id"), enc.streamId);
                    frames = enc.frames;
                } else if (kind.equals("stream")) {
                    NoiseTransport.EncryptedFrames enc = transport.startStreamRequest(str(op, "method"),
                        str(op, "path"), service, headers(op.get("headers")));
                    eq("stream id", num(op, "stream_id"), enc.streamId);
                    frames = enc.frames;
                } else if (kind.equals("chunk")) {
                    frames = transport.encryptBodyChunk(num(op, "stream_id"), hex(str(op, "body")), service,
                        (Boolean) op.get("end_body"));
                } else {
                    frames = transport.encryptReset(num(op, "stream_id"), service, str(op, "reason"),
                        (int) num(op, "code"));
                }
                List<Object> want = Json.asList(op.get("frames"));
                eq(kind + " frame count", want.size(), frames.size());
                for (int i = 0; i < frames.size(); i++) {
                    eq(kind + " ciphertext " + i, want.get(i), hex(frames.get(i)));
                    clientFrames++;
                    // The Java responder's receive cipher reads what the Java initiator sealed.
                    vmDecoder.decode(rc[1].decryptWithAd(new byte[0], frames.get(i)));
                }
            }
            for (Object s : Json.asList(v.get("server_ops"))) {
                Map<String, Object> op = Json.asObject(s);
                Envelope.ServiceFrame want = frameOf(Json.asObject(op.get("frame")));
                List<Object> cipher = Json.asList(op.get("cipher"));
                // Java fake-VM side seals to the same bytes as the Python responder...
                List<byte[]> plain = NoiseFraming.encodeFrames(Envelope.encodeResponseEnvelope(want),
                    num(op, "chunk_id"));
                eq("server frame count", cipher.size(), plain.size());
                Envelope.ServiceFrame got = null;
                for (int i = 0; i < plain.size(); i++) {
                    eq("server ciphertext " + i, cipher.get(i), hex(rc[0].encryptWithAd(new byte[0], plain.get(i))));
                    // ...and the Java client opens the Python-sealed bytes.
                    got = transport.decryptFrame(hex((String) cipher.get(i)));
                    serverFrames++;
                    if (i < plain.size() - 1) eq("partial assembly", null, got);
                }
                eq("server frame", show(want), show(got));
            }
        }

        // --- negative cases ---
        final Map<String, Object> first = Json.asObject(Json.asList(root.get("handshakes")).get(0));
        fails("tampered msg2", new Runnable() {
            @Override
            public void run() {
                NoiseXX.Initiator i = new NoiseXX.Initiator(new Fixed(str(first, "i_e"), str(first, "i_s")));
                i.initialize();
                i.writeMessage1();
                byte[] m = hex(str(first, "msg2"));
                m[40] ^= 1;
                i.readMessage2(m);
            }
        });
        fails("low-order responder ephemeral", new Runnable() {
            @Override
            public void run() {
                NoiseXX.Initiator i = new NoiseXX.Initiator(new Fixed(str(first, "i_e"), str(first, "i_s")));
                i.initialize();
                i.writeMessage1();
                byte[] m = hex(str(first, "msg2"));
                Arrays.fill(m, 0, 32, (byte) 0);
                i.readMessage2(m);
            }
        });
        fails("short msg2", new Runnable() {
            @Override
            public void run() {
                NoiseXX.Initiator i = new NoiseXX.Initiator(new Fixed(str(first, "i_e"), str(first, "i_s")));
                i.initialize();
                i.writeMessage1();
                i.readMessage2(new byte[95]);
            }
        });
        fails("wrong phase", new Runnable() {
            @Override
            public void run() {
                new NoiseXX.Initiator().writeMessage1();
            }
        });
        final CipherState a = new CipherState(), b = new CipherState();
        a.initializeKey(new byte[32]);
        b.initializeKey(new byte[32]);
        final byte[] sealed = a.encryptWithAd(new byte[0], new byte[] {1, 2, 3});
        eq("AES-256-GCM zero key, nonce 0 (NIST-style)", 19, sealed.length);
        sealed[0] ^= 1;
        fails("tampered transport frame", new Runnable() {
            @Override
            public void run() {
                b.decryptWithAd(new byte[0], sealed);
            }
        });
        fails("cipher poisoned after failure", new Runnable() {
            @Override
            public void run() {
                b.decryptWithAd(new byte[0], new byte[32]);
            }
        });
        eq("nonce iv", "000000000000000000000102", hex(CipherState.nonceIv(258)));
        final NoiseFraming.Decoder d = new NoiseFraming.Decoder();
        List<byte[]> parts = NoiseFraming.encodeFrames(new byte[70000], 9);
        eq("chunk count", 2, parts.size());
        eq("first chunk incomplete", null, d.decode(parts.get(1)));
        eq("out-of-order reassembly", 70000, d.decode(parts.get(0)).length);
        fails("duplicate chunk", new Runnable() {
            @Override
            public void run() {
                List<byte[]> p = NoiseFraming.encodeFrames(new byte[70000], 10);
                d.decode(p.get(0));
                d.decode(p.get(0));
            }
        });
        fails("decoder poisoned", new Runnable() {
            @Override
            public void run() {
                d.decode(NoiseFraming.encodeFrames(new byte[1], 11).get(0));
            }
        });
        fails("unknown reset code", new Runnable() {
            @Override
            public void run() {
                Envelope.decodeServiceFrame(hex("2a020807"));
            }
        });
        fails("bad varint", new Runnable() {
            @Override
            public void run() {
                new Proto.Reader(hex("ffffffffffffffffff7f")).readVarint();
            }
        });
        System.out.println("NoiseVectorTest OK (" + checks + " checks; " + handshakes
            + " Python handshakes reproduced byte-for-byte, " + clientFrames + " client ciphertext frames equal, "
            + serverFrames + " Python-sealed server frames opened)");
    }
}
