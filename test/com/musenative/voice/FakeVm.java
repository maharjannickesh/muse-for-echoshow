package com.musenative.voice;

import com.musenative.noise.CipherState;
import com.musenative.noise.Envelope;
import com.musenative.noise.FakeWsServer;
import com.musenative.noise.NoiseFraming;
import com.musenative.noise.NoiseXX;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Just enough of a Muse VM for a voice call, in-process: Noise XX responder,
 * the /voice/realtime duplex stream and /voice/end-call. What it does during
 * the call is a {@link Script}.
 */
final class FakeVm implements FakeWsServer.Handler {
    static class Script {
        /** hatch.voice.call.start arrived. Default: answer 200 and admit the call. */
        void onStart(FakeVm vm, Map<String, Object> start) throws Exception {
            vm.respond(200);
            vm.admit();
        }

        /** The {@code count}-th microphone frame arrived. */
        void onMic(FakeVm vm, int count, byte[] pcm) throws Exception {}

        /** Any other client event on the voice stream. */
        void onEvent(FakeVm vm, Map<String, Object> event) throws Exception {}

        /** The client half-closed the voice stream. Default: end the response. */
        void onHalfClose(FakeVm vm) throws Exception {
            vm.finish();
        }
    }

    final Script script;
    String endCallReply = "{\"ok\":true,\"result\":{\"ok\":true}}";
    int endCallStatus = 200;
    boolean answerEndCall = true;

    // What the client did.
    volatile String realtimePath;
    final List<String> realtimeHeaders = Collections.synchronizedList(new ArrayList<String>());
    final List<String> lines = Collections.synchronizedList(new ArrayList<String>());
    final List<byte[]> micFrames = Collections.synchronizedList(new ArrayList<byte[]>());
    final List<Long> micTimes = Collections.synchronizedList(new ArrayList<Long>());
    final List<String> order = Collections.synchronizedList(new ArrayList<String>());
    final List<Integer> services = Collections.synchronizedList(new ArrayList<Integer>());
    volatile String endCallBody;
    volatile String endCallHeaders;
    volatile boolean halfClosed;
    volatile String startCallId;

    private FakeWsServer.Conn conn;
    private CipherState send;
    /** A connection that has silently died: nothing sent on it is answered any more, pings included. */
    volatile FakeWsServer.Conn deadConn;
    volatile int handshakes;
    volatile int starts;
    private long voiceStream = -1;
    private long chunkId = 100;
    private int sends;

    FakeVm(Script script) {
        this.script = script;
    }

    @Override
    public void serve(FakeWsServer.Conn c) throws Exception {
        NoiseXX.Responder responder = new NoiseXX.Responder();
        responder.initialize();
        c.send(responder.readMessage1AndWriteMessage2(c.receive()));
        responder.readMessage3(c.receive());
        CipherState[] ciphers = responder.split();
        final CipherState recv = ciphers[1];
        synchronized (this) {
            conn = c;
            send = ciphers[0];
            handshakes++;
        }
        NoiseFraming.Decoder decoder = new NoiseFraming.Decoder();
        ByteArrayOutputStream pending = new ByteArrayOutputStream();
        while (true) {
            byte[] message = c.receive();
            if (c == deadConn) Thread.sleep(Long.MAX_VALUE);
            byte[] whole = decoder.decode(recv.decryptWithAd(new byte[0], message));
            if (whole == null) continue;
            Envelope.ServiceRequest request = Envelope.decodeServiceRequest(whole);
            services.add(request.service);
            Envelope.ServiceFrame f = Envelope.decodeServiceFrame(request.payload);
            if (f.kind == Envelope.KIND_REQUEST && f.path.startsWith("/voice/realtime")) {
                order.add("realtime");
                realtimePath = f.verb + " " + f.path;
                for (Envelope.Header h : f.headers) realtimeHeaders.add(h.key + ": " + h.value);
                if (f.endBody) throw new AssertionError("the realtime request must stay open");
                synchronized (this) {
                    voiceStream = f.streamId;
                }
            } else if (f.kind == Envelope.KIND_REQUEST && f.path.equals("/voice/end-call")) {
                order.add("end-call");
                if (!f.verb.equals("POST") || !f.endBody) throw new AssertionError("end-call must be one POST");
                StringBuilder hs = new StringBuilder();
                for (Envelope.Header h : f.headers) hs.append(h.key).append(": ").append(h.value).append(';');
                endCallHeaders = hs.toString();
                endCallBody = new String(f.body, StandardCharsets.UTF_8);
                if (answerEndCall) {
                    frame(Envelope.ServiceFrame.response(f.streamId, endCallStatus, null,
                        endCallReply.getBytes(StandardCharsets.UTF_8), true));
                }
            } else if (f.kind == Envelope.KIND_BODY_CHUNK && f.streamId == voiceStream) {
                pending.write(f.body, 0, f.body.length);
                byte[] buffered = pending.toByteArray();
                int startOfLine = 0;
                for (int i = 0; i < buffered.length; i++) {
                    if (buffered[i] != '\n') continue;
                    String line = new String(buffered, startOfLine, i + 1 - startOfLine, StandardCharsets.UTF_8);
                    startOfLine = i + 1;
                    line(line);
                }
                pending.reset();
                pending.write(buffered, startOfLine, buffered.length - startOfLine);
                if (f.endBody) {
                    order.add("half-close");
                    halfClosed = true;
                    script.onHalfClose(this);
                }
            } else if (f.kind == Envelope.KIND_RESET) {
                order.add("reset:" + f.reason);
            } else {
                throw new AssertionError("unexpected frame kind " + f.kind + " path " + f.path);
            }
        }
    }

    private void line(String line) throws Exception {
        Map<String, Object> event = Json.asObject(Json.parse(line));
        Object type = event.get("type");
        if ("input_audio_buffer.append".equals(type)) {
            byte[] pcm = Base64.getDecoder().decode((String) event.get("audio"));
            micTimes.add(System.nanoTime());
            micFrames.add(pcm);
            if (micFrames.size() == 1) lines.add(line);   // keep one whole append line for the byte check
            script.onMic(this, micFrames.size(), pcm);
            return;
        }
        lines.add(line);
        order.add(String.valueOf(type));
        if ("hatch.voice.call.start".equals(type)) {
            startCallId = (String) event.get("call_id");
            starts++;
            script.onStart(this, event);
        } else {
            script.onEvent(this, event);
        }
    }

    private synchronized void frame(Envelope.ServiceFrame f) throws IOException {
        for (byte[] part : NoiseFraming.encodeFrames(Envelope.encodeResponseEnvelope(f), chunkId++)) {
            byte[] sealed = send.encryptWithAd(new byte[0], part);
            // Every third message goes as three WebSocket fragments with pings in between.
            if (++sends % 3 == 0) conn.sendFragmented(sealed, 3);
            else conn.send(sealed);
        }
    }

    synchronized void respond(int status) throws IOException {
        frame(Envelope.ServiceFrame.response(voiceStream, status, null,
            status == 200 ? null : "{\"error\":\"refused\"}".getBytes(StandardCharsets.UTF_8), status != 200));
    }

    void admit() throws IOException {
        Map<String, Object> session = Json.object();
        session.put("type", "hatch.voice.session");
        session.put("call_id", startCallId);
        session.put("session_id", "sess-loopback");
        session.put("thread_id", "thread-loopback");
        event(session);
    }

    /** One server event as an NDJSON line; every other line is split across two body chunks. */
    synchronized void event(Map<String, Object> event) throws IOException {
        byte[] data = (Json.compact(event) + "\n").getBytes(StandardCharsets.UTF_8);
        if (sends % 2 == 0 && data.length > 10) {
            int cut = data.length / 2;
            frame(Envelope.ServiceFrame.bodyChunk(voiceStream, java.util.Arrays.copyOfRange(data, 0, cut), false));
            frame(Envelope.ServiceFrame.bodyChunk(voiceStream, java.util.Arrays.copyOfRange(data, cut, data.length),
                false));
        } else {
            frame(Envelope.ServiceFrame.bodyChunk(voiceStream, data, false));
        }
    }

    void event(String json) throws IOException {
        event(Json.asObject(Json.parse(json)));
    }

    void audio(String provider, byte[] pcm) throws IOException {
        Map<String, Object> format = Json.object();
        format.put("type", "audio/pcm");
        format.put("rate", Long.valueOf(24000));
        Map<String, Object> delta = Json.object();
        delta.put("audio_frames", Base64.getEncoder().encodeToString(pcm));
        delta.put("format", format);
        Map<String, Object> event = Json.object();
        event.put("type", "continuous_audio_video.delta");
        event.put("response_id", provider);
        event.put("audio_delta", delta);
        event(event);
    }

    /** Ends the response body of the voice stream (clean EOF for the client). */
    synchronized void finish() throws IOException {
        frame(Envelope.ServiceFrame.bodyChunk(voiceStream, new byte[0], true));
    }

    synchronized void drop() {
        conn.close();
    }
}
