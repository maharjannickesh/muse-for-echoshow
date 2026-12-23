package com.musenative.voice;

import com.musenative.noise.NoiseSession;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Differential test of the call logic: replays the scripted server event
 * streams of test/vectors/voice.json through VoiceCall.handleEvent and
 * compares state after EVERY event, the listener events, and the outcome with
 * what the SDK's Python VoiceCall._receive did with the same stream
 * (test/gen_vectors.py). Also checks the exact call-start and end-call bytes.
 */
public final class VoiceVectorTest {
    static int checks = 0;

    static void eq(String name, Object want, Object got) {
        checks++;
        if (want == null ? got != null : !want.equals(got)) {
            throw new AssertionError(name + "\n want " + want + "\n got  " + got);
        }
    }

    static String show(String v) {
        return v == null ? "~" : v;
    }

    static byte[] hex(String s) {
        byte[] o = new byte[s.length() / 2];
        for (int i = 0; i < o.length; i++) o[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return o;
    }

    static final class Recorder implements VoiceListener, AudioSink {
        final List<String> log = new ArrayList<String>();
        int flushes;

        @Override
        public void onResponseStarted(String responseId) {
            log.add("started:" + show(responseId));
        }

        @Override
        public void onTranscriptDelta(String responseId, String text) {
            log.add("delta:" + show(responseId) + ":" + text);
        }

        @Override
        public void onTranscriptDone(String responseId, String text) {
            log.add("done:" + show(responseId) + ":" + text);
        }

        @Override
        public void onResponseDone(String responseId, String status) {
            log.add("rdone:" + show(responseId) + ":" + show(status));
        }

        @Override
        public void onAudio(String responseId, int sampleOffset, byte[] pcm) {
            log.add("audio:" + show(responseId) + ":" + sampleOffset + ":" + pcm.length + ":"
                + VoiceCall.sha256Hex(pcm).substring(0, 8));
        }

        @Override
        public void onWorking(boolean working) {
            log.add("working:" + (working ? 1 : 0));
        }

        @Override
        public void onInputSuppressed() {
            log.add("suppressed");
        }

        @Override
        public void onPlaybackFlushed(List<String> responseIds) {
            StringBuilder sb = new StringBuilder("flushed:");
            for (int i = 0; i < responseIds.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(show(responseIds.get(i)));
            }
            log.add(sb.toString());
        }

        @Override
        public void write(byte[] pcm, String responseId) {}

        @Override
        public void flush() {
            flushes++;
        }
    }

    public static void main(String[] args) throws Exception {
        File file = new File(args.length > 0 ? args[0] : "test/vectors/voice.json");
        Map<String, Object> root = Json.asObject(Json.parse(Files.readAllBytes(file.toPath())));

        // --- scripted event streams ---
        int cases = 0, events = 0;
        Map<String, Integer> outcomes = new TreeMap<String, Integer>();
        for (Object o : Json.asList(root.get("cases"))) {
            Map<String, Object> c = Json.asObject(o);
            boolean observed = (Boolean) c.get("observed");
            VoiceCall.Options options = new VoiceCall.Options();
            options.threadId = (String) c.get("thread_id");
            options.halfDuplex = (Boolean) c.get("half_duplex");
            Recorder rec = new Recorder();
            VoiceCall call = new VoiceCall(null, "gadget-abcdef", options, observed ? rec : null);
            call.callId = "call-fixed";
            call.attachSink(rec);
            List<Object> script = Json.asList(c.get("events"));
            List<Object> steps = Json.asList(c.get("steps"));
            String outcome = null;
            int step = 0;
            for (Object raw : script) {
                // Through the same bytes the Python client parsed: one compact NDJSON line.
                byte[] line = (Json.compact(raw) + "\n").getBytes(StandardCharsets.UTF_8);
                boolean stop;
                try {
                    stop = call.handleEvent(VoiceCall.parseRecord(line));
                } catch (Fault f) {
                    outcome = f.pyType + ": " + f.getMessage();
                    break;
                }
                events++;
                if (stop) {
                    call.markRemoteEnded();
                    outcome = "remote_stop";
                    break;
                }
                String snap = call.debugSnapshot(rec.log, rec.flushes);
                checks++;
                String digest = VoiceCall.sha256Hex(snap.getBytes(StandardCharsets.UTF_8)).substring(0, 12);
                if (step >= steps.size() || !digest.equals(steps.get(step))) {
                    throw new AssertionError("case " + cases + " diverges from Python after event " + step + ": "
                        + Json.compact(raw).substring(0, Math.min(300, Json.compact(raw).length()))
                        + "\n java state: " + snap);
                }
                step++;
            }
            if (outcome == null) {
                if (!call.isReady()) {
                    outcome = "ConnectionError: voice response ended before readiness";
                } else {
                    call.markRemoteEnded();
                    outcome = "remote_end";
                }
            }
            eq("case " + cases + " outcome", c.get("outcome"), outcome);
            eq("case " + cases + " steps", steps.size(), step);
            eq("case " + cases + " final state", c.get("final"), call.debugSnapshot(rec.log, rec.flushes));
            Integer n = outcomes.get(outcome);
            outcomes.put(outcome, n == null ? 1 : n + 1);
            cases++;
        }

        // --- exact wire bytes at call start and end ---
        for (Object o : Json.asList(root.get("wire"))) {
            Map<String, Object> w = Json.asObject(o);
            VoiceCall.Options options = new VoiceCall.Options();
            options.threadId = (String) w.get("thread_id");
            options.screen = (Boolean) w.get("screen");
            VoiceCall call = new VoiceCall(null, "gadget-abcdef", options, null);
            call.callId = (String) w.get("call_id");
            call.startedAtMillis = ((Number) w.get("started_at_ms")).longValue();
            List<Object> start = Json.asList(w.get("start"));
            eq("start method", start.get(0), "POST");
            eq("start path", start.get(1), "/voice/realtime?call_id=" + call.callId);
            eq("start headers", Json.compact(start.get(2)), "[[\"Content-Type\",\"application/x-ndjson; charset=utf-8\"]]");
            List<Object> lines = Json.asList(w.get("lines"));
            eq("line count", 2, lines.size());
            eq("hatch.voice.call.start bytes", lines.get(0), Json.compact(call.startEvent()) + "\n");
            eq("capability offer bytes", lines.get(1), Json.compact(VoiceCall.endCallStopOffer()) + "\n");
            List<Object> end = Json.asList(w.get("end"));
            eq("end method", end.get(0), "POST");
            eq("end path", end.get(1), "/voice/end-call");
            eq("end headers", Json.compact(end.get(2)), "[[\"Content-Type\",\"application/json\"]]");
            eq("end-call body bytes", end.get(3),
                new String(call.endCallBody(call.startedAtMillis + 1), StandardCharsets.UTF_8));
            eq("end-call timeout", 10L, ((Number) end.get(4)).longValue());
        }

        // --- JSON writer parity with json.dumps ---
        for (Object o : Json.asList(root.get("json"))) {
            Map<String, Object> j = Json.asObject(o);
            Object value = Json.parse((String) j.get("compact"));
            eq("json compact", j.get("compact"), Json.compact(value));
            eq("json spaced", j.get("spaced"), Json.spaced(Json.parse((String) j.get("spaced"))));
        }

        // --- helpers and constants ---
        for (Object o : Json.asList(root.get("rms"))) {
            Map<String, Object> r = Json.asObject(o);
            byte[] pcm = hex((String) r.get("pcm"));
            double want = Double.parseDouble((String) r.get("rms"));
            double got = VoiceCall.pcmRms(pcm, 0, pcm.length);
            checks++;
            if (Math.abs(want - got) > 1e-9 * Math.max(1, want)) throw new AssertionError("rms " + want + " " + got);
            eq("audible", r.get("audible"), got >= 300);
        }
        for (Object o : Json.asList(root.get("slots"))) {
            Map<String, Object> s = Json.asObject(o);
            List<Object> a = Json.asList(s.get("args"));
            double got = VoiceCall.nextSlot(Double.parseDouble((String) a.get(0)), Double.parseDouble((String) a.get(1)),
                Double.parseDouble((String) a.get(2)), Double.parseDouble((String) a.get(3)));
            eq("next_slot", Double.parseDouble((String) s.get("next")), got);
        }
        Map<String, Object> k = Json.asObject(root.get("consts"));
        eq("SAMPLE_RATE", k.get("SAMPLE_RATE"), (long) VoiceCall.SAMPLE_RATE);
        eq("FRAME_SAMPLES", k.get("FRAME_SAMPLES"), (long) VoiceCall.FRAME_SAMPLES);
        eq("FRAME_BYTES", k.get("FRAME_BYTES"), (long) VoiceCall.FRAME_BYTES);
        eq("TRANSPORT_READY_TIMEOUT_S", k.get("TRANSPORT_READY_TIMEOUT_S"), (long) VoiceCall.TRANSPORT_READY_TIMEOUT_S);
        eq("READY_TIMEOUT_S", k.get("READY_TIMEOUT_S"), (long) VoiceCall.READY_TIMEOUT_S);
        eq("MAX_AUDIO_BYTES", k.get("MAX_AUDIO_BYTES"), (long) VoiceCall.MAX_AUDIO_BYTES);
        eq("MAX_PLAYBACK_BYTES", k.get("MAX_PLAYBACK_BYTES"), (long) VoiceCall.MAX_PLAYBACK_BYTES);
        eq("MAX_HELD_TEXT_BYTES", k.get("MAX_HELD_TEXT_BYTES"), (long) VoiceCall.MAX_HELD_TEXT_BYTES);
        eq("MAX_HELD_ITEMS", k.get("MAX_HELD_ITEMS"), (long) VoiceCall.MAX_HELD_ITEMS);
        eq("MAX_TRACKED_TURNS", k.get("MAX_TRACKED_TURNS"), (long) VoiceCall.MAX_TRACKED_TURNS);
        eq("MAX_SETTLED_TURNS", k.get("MAX_SETTLED_TURNS"), (long) VoiceCall.MAX_SETTLED_TURNS);
        eq("END_CALL_STOP_OFFER", Json.compact(k.get("END_CALL_STOP_OFFER")), Json.compact(VoiceCall.endCallStopOffer()));
        eq("MAX_LINE_BYTES", k.get("MAX_LINE_BYTES"), (long) VoiceCall.MAX_LINE_BYTES);
        eq("HANDSHAKE_TIMEOUT_S", k.get("HANDSHAKE_TIMEOUT_S"), (long) NoiseSession.HANDSHAKE_TIMEOUT_S);
        eq("PING_INTERVAL_S", k.get("PING_INTERVAL_S"), (long) NoiseSession.PING_INTERVAL_S);
        eq("REQUEST_TIMEOUT_S", k.get("REQUEST_TIMEOUT_S"), (long) NoiseSession.REQUEST_TIMEOUT_S);
        eq("MAX_RESPONSE_BYTES", k.get("MAX_RESPONSE_BYTES"), (long) NoiseSession.MAX_RESPONSE_BYTES);
        eq("MAX_BUFFER_BYTES", k.get("MAX_BUFFER_BYTES"), (long) NoiseSession.MAX_BUFFER_BYTES);
        eq("MAX_BUFFER_CHUNKS", k.get("MAX_BUFFER_CHUNKS"), (long) NoiseSession.MAX_BUFFER_CHUNKS);
        eq("MAX_SEND_BYTES", k.get("MAX_SEND_BYTES"), (long) NoiseSession.MAX_SEND_BYTES);
        eq("FETCH_TIMEOUT_S", k.get("FETCH_TIMEOUT_S"), (long) MuseApi.FETCH_TIMEOUT_S);
        eq("API_BASE", k.get("API_BASE"), MuseApi.API_BASE);
        eq("NOISE_HOST", k.get("NOISE_HOST"), MuseApi.NOISE_HOST);
        eq("NOISE_PATH", k.get("NOISE_PATH"), NoiseSession.NOISE_PATH);
        VoiceCall.Options defaults = new VoiceCall.Options();
        eq("default idle timeout", 45.0, defaults.idleTimeout);
        eq("default overall timeout", 300.0, defaults.overallTimeout);
        eq("default cleanup timeout", 10.0, defaults.cleanupTimeout);
        eq("default half duplex", true, defaults.halfDuplex);
        for (Object o : Json.asList(root.get("urls"))) {
            Map<String, Object> u = Json.asObject(o);
            eq("noise url", u.get("url"), "wss://h.example"
                + NoiseSession.noiseResource((String) u.get("vm_id"), (String) u.get("app_id")));
        }

        StringBuilder summary = new StringBuilder();
        for (Map.Entry<String, Integer> e : outcomes.entrySet()) {
            summary.append("\n    ").append(e.getValue()).append("  ").append(e.getKey());
        }
        System.out.println("VoiceVectorTest OK (" + checks + " checks; " + cases + " scripted calls, " + events
            + " server events, state equal to the Python VoiceCall after every event; outcomes:" + summary + ")");
    }
}
