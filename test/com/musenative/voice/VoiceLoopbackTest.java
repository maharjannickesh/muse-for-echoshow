package com.musenative.voice;

import com.musenative.noise.FakeWsServer;
import com.musenative.noise.NoiseSession;
import com.musenative.noise.WebSocketClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Whole simulated calls with no network beyond 127.0.0.1: VoiceClient ->
 * WebSocketClient -> Noise XX -> /voice/realtime and /voice/end-call against
 * the in-process {@link FakeVm}.
 */
public final class VoiceLoopbackTest {
    static int checks = 0;

    static void check(String name, boolean ok) {
        checks++;
        if (!ok) throw new AssertionError(name);
    }

    static void eq(String name, Object want, Object got) {
        checks++;
        if (want == null ? got != null : !want.equals(got)) {
            throw new AssertionError(name + "\n want " + want + "\n got  " + got);
        }
    }

    static final class Creds implements Credentials {
        volatile String token = "device-token-1";
        volatile String node = "gadget-abcdef";
        volatile boolean current = true;
        volatile String preferred = "vm-two";

        @Override
        public String getAccessToken() {
            return token;
        }

        @Override
        public String getApiUrlV2() {
            return "https://evil.example";   // not allowed: must fall back to the Muse API
        }

        @Override
        public String getNoiseHost() {
            return "evil.example";           // not allowed: must fall back to the default host
        }

        @Override
        public String getNodeId() {
            return node;
        }

        @Override
        public String getPreferredVmId() {
            return preferred;
        }

        @Override
        public boolean isCurrent() {
            return current;
        }
    }

    /** A microphone: frame k starts with sample k, then a square wave (loud) or zeros (silent). */
    static final class Mic implements AudioSource {
        final int amplitude;
        final int frameMillis;
        final int frames;
        int produced;

        Mic(int amplitude, int frameMillis, int frames) {
            this.amplitude = amplitude;
            this.frameMillis = frameMillis;
            this.frames = frames;
        }

        static byte[] frame(int k, int amplitude) {
            byte[] pcm = new byte[VoiceCall.FRAME_BYTES];
            pcm[0] = (byte) k;
            pcm[1] = (byte) (k >> 8);
            for (int i = 1; i < VoiceCall.FRAME_SAMPLES; i++) {
                int v = (i % 2 == 0) ? amplitude : -amplitude;
                pcm[2 * i] = (byte) v;
                pcm[2 * i + 1] = (byte) (v >> 8);
            }
            return pcm;
        }

        @Override
        public byte[] nextFrame() throws InterruptedException {
            if (produced >= frames) return null;
            Thread.sleep(frameMillis);
            return frame(produced++, amplitude);
        }
    }

    static final class Speaker implements AudioSink {
        final List<byte[]> writes = Collections.synchronizedList(new ArrayList<byte[]>());
        final List<String> ids = Collections.synchronizedList(new ArrayList<String>());
        final List<Long> times = Collections.synchronizedList(new ArrayList<Long>());
        volatile int flushes;

        @Override
        public void write(byte[] pcm, String responseId) {
            writes.add(pcm);
            ids.add(String.valueOf(responseId));
            times.add(System.nanoTime());
        }

        @Override
        public void flush() {
            flushes++;
        }
    }

    static final class Events implements VoiceListener {
        final List<String> log = Collections.synchronizedList(new ArrayList<String>());

        @Override
        public void onReady(String sessionId, String threadId) {
            log.add("ready:" + sessionId + ":" + threadId);
        }

        @Override
        public void onResponseStarted(String responseId) {
            log.add("started:" + responseId);
        }

        @Override
        public void onTranscriptDelta(String responseId, String text) {
            log.add("delta:" + responseId + ":" + text);
        }

        @Override
        public void onTranscriptDone(String responseId, String text) {
            log.add("done:" + responseId + ":" + text);
        }

        @Override
        public void onResponseDone(String responseId, String status) {
            log.add("rdone:" + responseId + ":" + status);
        }

        @Override
        public void onAudio(String responseId, int sampleOffset, byte[] pcm) {
            log.add("audio:" + responseId + ":" + sampleOffset);
        }

        @Override
        public void onWorking(boolean working) {
            log.add("working:" + working);
        }

        @Override
        public void onPlaybackFlushed(List<String> responseIds) {
            log.add("flushed:" + responseIds);
        }
    }

    /** One fake VM on a local port and a client wired to it. */
    static final class Rig {
        final FakeVm vm;
        final FakeWsServer server;
        final Creds creds = new Creds();
        final VoiceClient.Options options = new VoiceClient.Options();
        final List<String> lookups = Collections.synchronizedList(new ArrayList<String>());
        volatile int fetchStatus = 200;
        volatile String fetchBody = "{\"vm_list\":["
            + "{\"vm_url\":\"wss://vm-one.example/\",\"vm_auth_token\":\"vm-token-1\",\"vm_name\":\"One\",\"vm_id\":\"vm-one\",\"default\":true},"
            + "{\"vm_ws_url\":\"wss://vm-two.example/\",\"vm_auth_token\":\"vm-token-2\",\"vm_name\":\"Two\",\"vm_id\":\"\"},"
            + "{\"vm_url\":\"wss://no-token.example/\"}]}";
        final List<String> wakes = Collections.synchronizedList(new ArrayList<String>());
        volatile String connectedHost;
        /** The next connect is refused with this upgrade status, before reaching the fake server. */
        volatile int refuseNext;
        volatile int refused;
        volatile int pingTimeoutMs = 2000;
        final VoiceClient client;

        Rig(FakeVm.Script script, int upgradeStatus) throws IOException {
            vm = new FakeVm(script);
            options.wakeWaitSeconds = 0;
            server = new FakeWsServer(upgradeStatus, vm);
            client = new VoiceClient(creds, options, new VoiceClient.Backend() {
                @Override
                public MuseApi.FetchResult fetchVms(String accessToken, String apiRoot, String userAgent) {
                    lookups.add(accessToken + " " + apiRoot + " " + userAgent);
                    List<MuseApi.Vm> vms = fetchStatus == 200 ? MuseApi.parseVms(Json.parse(fetchBody)) : null;
                    return new MuseApi.FetchResult(vms == null ? new ArrayList<MuseApi.Vm>() : vms, fetchStatus);
                }

                @Override
                public NoiseSession.Wire connect(String noiseHost, String resource, Map<String, String> headers,
                                                 int timeoutMillis) throws IOException {
                    connectedHost = noiseHost;
                    int refuse = refuseNext;
                    if (refuse != 0) {
                        refuseNext = 0;
                        refused++;
                        throw new WebSocketClient.UpgradeException(refuse);
                    }
                    WebSocketClient ws = WebSocketClient.connectPlain("127.0.0.1", server.port(), resource, headers,
                        timeoutMillis);
                    ws.startKeepalive(100, pingTimeoutMs);
                    return ws;
                }

                @Override
                public int wakeVm(String accessToken, String vmId, String apiRoot, String userAgent) {
                    wakes.add(accessToken + " " + vmId + " " + apiRoot);
                    return 200;
                }
            });
        }

        FakeWsServer.Conn conn() {
            return server.connections.get(0);
        }
    }

    interface Wait {
        boolean done();
    }

    static void await(String what, Wait w) throws InterruptedException {
        long deadline = System.nanoTime() + 8000000000L;
        while (!w.done()) {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(5);
        }
    }

    static final class Result {
        volatile String reason;
        volatile VoiceException error;
        volatile Throwable crash;
        Thread thread;

        void join() throws InterruptedException {
            thread.join(15000);
            if (thread.isAlive()) throw new AssertionError("call did not end");
            if (crash != null) throw new AssertionError("call crashed: " + crash);
        }
    }

    static Result start(final Rig rig, final AudioSource mic, final AudioSink speaker, final VoiceListener listener) {
        final Result r = new Result();
        r.thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    r.reason = rig.client.call(mic, speaker, listener);
                } catch (VoiceException e) {
                    r.error = e;
                } catch (Throwable e) {
                    r.crash = e;
                }
            }
        }, "test-call");
        r.thread.start();
        return r;
    }

    static VoiceException.Kind failure(Rig rig, AudioSource mic) throws InterruptedException {
        Result r = start(rig, mic, new Speaker(), null);
        r.join();
        if (r.error == null) throw new AssertionError("expected a failure, got " + r.reason);
        return r.error.kind;
    }

    static final byte[] LOUD = Mic.frame(0x1234, 9000);

    static int count(List<String> list, String item) {
        int n = 0;
        synchronized (list) {
            for (String s : list) {
                if (s.equals(item)) n++;
            }
        }
        return n;
    }

    /** Runs one call until the server admits it, hangs up, and returns the listener's log. */
    static List<String> shortCall(final Rig rig, String expectReason) throws Exception {
        final Events events = new Events();
        Result r = start(rig, new Mic(8000, 10, 100000), new Speaker(), events);
        final Result rr = r;
        await("admission", new Wait() {
            @Override
            public boolean done() {
                return events.log.toString().contains("ready:") || !rr.thread.isAlive();
            }
        });
        if (r.error != null) throw new AssertionError("call failed: " + r.error.kind + " " + r.error.getMessage(), r.error);
        rig.client.end();
        r.join();
        if (r.error != null) throw new AssertionError("call failed: " + r.error.kind + " " + r.error.getMessage(), r.error);
        eq("reason", expectReason, r.reason);
        return events.log;
    }

    /** prepare(), session reuse, and the one transparent fallback from a prepared session that is no good. */
    static void warmPath() throws Exception {
        // --- prepare, then two calls on the one session ---
        final Rig rig = new Rig(new FakeVm.Script(), 101);
        rig.pingTimeoutMs = 200;   // a ping every 0.3 s
        check("not prepared at first", !rig.client.isPrepared());
        rig.client.prepare();
        check("prepared", rig.client.isPrepared());
        rig.client.prepare();
        rig.client.prepare();
        eq("prepare is idempotent: one connection", 1, rig.server.connections.size());
        await("server side of the handshake", new Wait() {
            @Override
            public boolean done() {
                return rig.vm.handshakes >= 1;
            }
        });
        eq("one handshake", 1, rig.vm.handshakes);
        eq("one lookup", 1, rig.lookups.size());
        eq("preparing sends no request at all, so starts no call", "[]", rig.vm.order.toString());
        eq("nothing addressed to the VM's services yet", 0, rig.vm.services.size());
        eq("prepare timings has three stages", 3, rig.client.lastPrepareTimingsMs().length);
        Thread.sleep(1000);   // idle: only pings keep it open
        check("still prepared after idling", rig.client.isPrepared());
        check("idle pings went out", rig.conn().pingsSeen >= 2);
        eq("idling sent no request either", "[]", rig.vm.order.toString());

        long t0 = System.nanoTime();
        List<String> first = shortCall(rig, "local_end");
        String firstId = rig.client.lastCall().callId();
        long[] timings = rig.client.lastTimingsMs();
        eq("warm call: lookup, connect and handshake stages skipped", "0,0,0",
            timings[0] + "," + timings[1] + "," + timings[2]);
        check("warm call: admission time reported (" + timings[3] + " ms)", timings[3] >= 0 && timings[3] < 2000);
        eq("one admission", 1, count(first, "ready:sess-loopback:thread-loopback"));
        check("session kept after the call", rig.client.isPrepared());
        shortCall(rig, "local_end");
        check("second call is a new call", !firstId.equals(rig.client.lastCall().callId()));
        eq("both calls on the one connection", 1, rig.server.connections.size());
        eq("no second handshake", 1, rig.vm.handshakes);
        eq("no second lookup", 1, rig.lookups.size());
        eq("two call requests", 2, count(rig.vm.order, "realtime"));
        eq("two end-calls", 2, count(rig.vm.order, "end-call"));
        eq("two starts", 2, rig.vm.starts);
        check("fake VM healthy: " + rig.server.failure, rig.server.failure == null);

        // --- close(), then a cold call that reuses the kept lookup answer ---
        rig.client.close();
        check("closed", !rig.client.isPrepared());
        await("websocket close", new Wait() {
            @Override
            public boolean done() {
                return rig.conn().closeCode == 1000;
            }
        });
        shortCall(rig, "local_end");
        eq("cold call connects again", 2, rig.server.connections.size());
        eq("with the kept lookup answer", 1, rig.lookups.size());
        eq("lookup stage skipped", 0L, rig.client.lastTimingsMs()[0]);

        // --- the kept answer is refused: looked up again, once, unnoticed ---
        rig.client.close();
        rig.refuseNext = 401;
        shortCall(rig, "local_end");
        eq("refused once", 1, rig.refused);
        eq("looked up again", 2, rig.lookups.size());

        // --- an unreachable VM is woken and the connection tried again ---
        rig.client.close();
        rig.options.wakeWaitSeconds = 5;
        rig.options.wakeRetrySeconds = 0.05;
        rig.refuseNext = 503;
        rig.client.prepare();
        check("prepared after a wake", rig.client.isPrepared());
        eq("woken once, by its session id", "[device-token-1 vm-two https://api.muse.ai]", rig.wakes.toString());
        rig.client.close();
        rig.options.wakeWaitSeconds = 0;
        rig.refuseNext = 503;
        try {
            rig.client.prepare();
            check("prepare reports failure", false);
        } catch (VoiceException e) {
            eq("prepare failure kind", VoiceException.Kind.VM_UNREACHABLE, e.kind);
        }
        check("nothing kept after a failed prepare", !rig.client.isPrepared());
        eq("no wake when turned off", 1, rig.wakes.size());

        // --- prepare() while a call is in progress does nothing ---
        final Events during = new Events();
        Result running = start(rig, new Mic(8000, 10, 100000), new Speaker(), during);
        await("admission", new Wait() {
            @Override
            public boolean done() {
                return during.log.toString().contains("ready:");
            }
        });
        int before = rig.server.connections.size();
        rig.client.prepare();
        eq("prepare during a call connects nothing", before, rig.server.connections.size());
        rig.client.end();
        running.join();
        rig.server.close();

        // --- the server drops the prepared connection: seen before the call, fresh connect ---
        final Rig dropped = new Rig(new FakeVm.Script(), 101);
        dropped.client.prepare();
        dropped.conn().close();
        await("drop noticed", new Wait() {
            @Override
            public boolean done() {
                return !dropped.client.isPrepared();
            }
        });
        shortCall(dropped, "local_end");
        eq("fresh connection", 2, dropped.server.connections.size());
        dropped.server.close();

        // --- the prepared socket died silently: the call falls back once, the caller never notices ---
        final Rig stale = new Rig(new FakeVm.Script(), 101);
        stale.options.warmProbeTimeout = 0.3;
        stale.client.prepare();
        stale.conn().answerPings = false;
        stale.vm.deadConn = stale.conn();
        check("a silently dead socket still looks prepared", stale.client.isPrepared());
        t0 = System.nanoTime();
        final Events staleEvents = new Events();
        Result sr = start(stale, new Mic(8000, 10, 100000), new Speaker(), staleEvents);
        await("admission after the fallback", new Wait() {
            @Override
            public boolean done() {
                return staleEvents.log.toString().contains("ready:");
            }
        });
        long fallbackMs = (System.nanoTime() - t0) / 1000000L;
        check("fallback within the probe timeout plus a connect (" + fallbackMs + " ms)", fallbackMs < 1500);
        eq("fell back to a second connection", 2, stale.server.connections.size());
        eq("exactly once", 2, stale.vm.handshakes);
        eq("the server saw one call", 1, stale.vm.starts);
        check("the mic was not consumed by the dead try", stale.vm.micFrames.size() < 200);
        stale.client.end();
        sr.join();
        eq("stale: no failure surfaced", null, sr.error);
        eq("stale: reason", "local_end", sr.reason);
        eq("stale: one admission seen by the listener", 1, count(staleEvents.log, "ready:sess-loopback:thread-loopback"));
        check("stale: fresh-connect stages reported", stale.client.lastTimingsMs()[3] >= 0);
        stale.server.close();

        // --- a server that will not admit a second call on a used session: fallback after warmReadyTimeout ---
        final Rig once = new Rig(new FakeVm.Script() {
            @Override
            void onStart(FakeVm vm, Map<String, Object> start) throws Exception {
                if (vm.starts == 2) return;   // the second call on the first session: silence
                super.onStart(vm, start);
            }
        }, 101);
        once.options.warmReadyTimeout = 0.4;
        shortCall(once, "local_end");
        check("session kept", once.client.isPrepared());
        t0 = System.nanoTime();
        List<String> second = shortCall(once, "local_end");
        eq("stalled call placed again on a new connection", 2, once.server.connections.size());
        eq("three starts in all", 3, once.vm.starts);
        eq("one admission seen", 1, count(second, "ready:sess-loopback:thread-loopback"));
        check("abandoned try was ended or its session closed", count(once.vm.order, "end-call") >= 2);
        once.server.close();

        // --- one session per call when reuse is off (the Python's way) ---
        final Rig single = new Rig(new FakeVm.Script(), 101);
        single.options.reuseSession = false;
        shortCall(single, "local_end");
        check("not kept", !single.client.isPrepared());
        await("websocket close", new Wait() {
            @Override
            public boolean done() {
                return single.conn().closeCode == 1000;
            }
        });
        single.server.close();
    }

    static void uninterruptibleSleep(long millis) {
        long until = System.nanoTime() + millis * 1000000L;
        while (true) {
            long left = (until - System.nanoTime()) / 1000000L;
            if (left <= 0) return;
            try {
                Thread.sleep(left);
            } catch (InterruptedException ignored) {
                // like AudioRecord.read(): does not react to interrupts
            }
        }
    }

    /** Hang-up on request with a capture that blocks 200 ms a frame and a speaker that blocks in write(). */
    static void fastEnd() throws Exception {
        for (int variant = 0; variant < 3; variant++) {
            final boolean acked = variant != 1;
            final boolean eofAfterEnd = variant == 2;   // a source that answers null once the user hung up
            Rig rig = new Rig(new FakeVm.Script() {
                @Override
                void onMic(FakeVm vm, int count, byte[] pcm) throws Exception {
                    if (count == 1) {
                        vm.event("{\"type\":\"response.created\",\"response\":{\"id\":\"r1\"}}");
                        for (int i = 0; i < 100; i++) vm.audio("p1", LOUD);   // 4 s of speech
                    }
                }
            }, 101);
            rig.options.call.halfDuplex = false;
            rig.vm.answerEndCall = acked;
            final int[] frames = {0};
            final boolean[] hungUp = {false};
            AudioSource slowMic = new AudioSource() {
                @Override
                public byte[] nextFrame() {
                    if (eofAfterEnd && hungUp[0]) return null;
                    uninterruptibleSleep(200);
                    frames[0]++;
                    return Mic.frame(frames[0], 8000);
                }
            };
            final Speaker inner = new Speaker();
            AudioSink slowSpeaker = new AudioSink() {
                @Override
                public void write(byte[] pcm, String responseId) {
                    uninterruptibleSleep(70);   // slower than real time
                    inner.write(pcm, responseId);
                }

                @Override
                public void flush() {
                    inner.flush();
                }
            };
            Result r = start(rig, slowMic, slowSpeaker, null);
            await("playback under way", new Wait() {
                @Override
                public boolean done() {
                    return inner.writes.size() >= 3;
                }
            });
            long t0 = System.nanoTime();
            hungUp[0] = true;
            rig.client.end();
            r.join();
            long ms = (System.nanoTime() - t0) / 1000000L;
            String name = "fast end (" + (acked ? "acked" : "end-call unanswered") + (eofAfterEnd ? ", EOF source" : "") + ")";
            eq(name + ": no exception", null, r.error);
            eq(name + ": reason", "local_end", r.reason);
            if (acked) check(name + ": call() returned " + ms + " ms after end()", ms < 500);
            else check(name + ": bounded by the 1 s acknowledgement wait (" + ms + " ms)", ms >= 900 && ms < 1700);
            check(name + ": end-call was sent", rig.vm.endCallBody != null);
            eq(name + ": acknowledged flag", acked, rig.client.lastCall().endCallAcknowledged());
            eq(name + ": session kept only after a clean end", acked, rig.client.isPrepared());
            check(name + ": speaker flushed", inner.flushes >= 1);
            System.out.println("  " + name + ": call() returned " + ms + " ms after end()");
            // Workers that were inside the app's blocking calls stop by themselves and take nothing more.
            Thread.sleep(350);
            int written = inner.writes.size(), captured = frames[0], sent = rig.vm.micFrames.size();
            Thread.sleep(450);
            eq(name + ": no write after the call", written, inner.writes.size());
            eq(name + ": no capture after the call", captured, frames[0]);
            eq(name + ": no mic frame sent after the call", sent, rig.vm.micFrames.size());
            check(name + ": fake VM healthy: " + rig.server.failure, rig.server.failure == null);
            rig.server.close();
        }
    }

    public static void main(String[] args) throws Exception {
        fullCall();
        bargeInAndLocalEnd();
        holdsAndTimeouts();
        refusals();
        warmPath();
        fastEnd();
        System.out.println("VoiceLoopbackTest OK (" + checks + " checks: full call with remote stop, barge-in, "
            + "held reply, local end, input hold, EOF silence, timeouts, refusals, warm session reuse, "
            + "stale-session fallback, fast requested end)");
    }

    /** Handshake, admission, audio both ways, half duplex, session_control stop, end-call. */
    static void fullCall() throws Exception {
        final int[] replyAt = {-1};
        Rig rig = new Rig(new FakeVm.Script() {
            @Override
            void onMic(FakeVm vm, int count, byte[] pcm) throws Exception {
                if (count == 5) {
                    vm.event("{\"type\":\"input_audio_buffer.speech_started\",\"item_id\":\"i1\"}");
                    vm.event("{\"type\":\"hatch.voice.turn_started\",\"submission_message_id\":\"m1\",\"item_id\":\"i1\"}");
                    vm.event("{\"type\":\"response.created\",\"response\":{\"id\":\"r1\",\"submission_message_id\":\"m1\"}}");
                    for (int i = 0; i < 3; i++) vm.audio("p1", Mic.frame(100 + i, 9000));
                    vm.event("{\"type\":\"response.output_audio_transcript.delta\",\"delta\":\"Hello\"}");
                    vm.event("{\"type\":\"response.output_audio_transcript.done\",\"transcript\":\"Hello there\"}");
                    vm.event("{\"type\":\"response.done\",\"response\":{\"id\":\"r1\",\"status\":\"completed\"}}");
                    vm.event("{\"type\":\"hatch.voice.turn_settled\",\"response_message_id\":\"m1\",\"async_handoffs_pending\":0}");
                    vm.event("{\"type\":\"future.unknown.event\",\"x\":[1,2,{\"y\":null}]}");
                    replyAt[0] = count;
                } else if (replyAt[0] > 0 && count == replyAt[0] + 6) {
                    vm.event("{\"type\":\"conversation.item.added\",\"item\":{\"type\":\"session_control\",\"call_id\":\"ctl-1\",\"name\":\"stop\"}}");
                }
            }
        }, 101);
        Speaker speaker = new Speaker();
        Events events = new Events();
        Result r = start(rig, new Mic(8000, 10, 100000), speaker, events);
        r.join();
        if (r.error != null) throw new AssertionError("call failed: " + r.error.kind + " " + r.error.getMessage(), r.error);
        FakeVm vm = rig.vm;
        eq("reason", "remote_stop", r.reason);

        // VM lookup and upgrade.
        eq("lookup: token, fallback API root, user agent",
            "[device-token-1 https://api.muse.ai musenative/0.1 (Android)]", rig.lookups.toString());
        eq("noise host falls back to the default", "hatch.metaaivm.com", rig.connectedHost);
        eq("upgrade resource (preferred VM, named by its URL label)",
            "GET /v1/noise?vm_id=vm-two&app_id=hatch-web HTTP/1.1", rig.conn().requestLine);
        eq("VM bearer on the upgrade", "Bearer vm-token-2", rig.conn().headers.get("authorization"));
        eq("client frames masked", 0, rig.conn().unmaskedFrames);

        // Admission.
        VoiceCall call = rig.client.lastCall();
        eq("realtime request", "POST /voice/realtime?call_id=" + call.callId(), vm.realtimePath);
        eq("realtime headers", "[Content-Type: application/x-ndjson; charset=utf-8]", vm.realtimeHeaders.toString());
        eq("start record bytes", "{\"type\":\"hatch.voice.call.start\",\"call_id\":\"" + call.callId()
            + "\",\"device_id\":\"gadget-abcdef\",\"call_media_type\":\"audio\",\"proactive_greeting_enabled\":false,"
            + "\"screen\":false}\n", vm.lines.get(0));
        eq("capability offer bytes", "{\"type\":\"hatch.voice.capability.offer\",\"end_call_stop\":1}\n", vm.lines.get(1));
        check("append record shape", vm.lines.get(2).startsWith("{\"type\":\"input_audio_buffer.append\",\"audio\":\"")
            && vm.lines.get(2).matches(".*\",\"send_timestamp_ms\":\\d{13}\\}\\n"));
        eq("session id learned", "sess-loopback", call.sessionId());
        eq("only the daemon service is addressed", "[0]", new java.util.TreeSet<Integer>(vm.services).toString());

        // Microphone up: whole frames, in order, never replayed.
        check("mic frames sent", vm.micFrames.size() >= 11);
        int previous = -1;
        for (byte[] pcm : vm.micFrames) {
            eq("mic frame size", VoiceCall.FRAME_BYTES, pcm.length);
            int k = (pcm[0] & 0xff) | ((pcm[1] & 0xff) << 8);
            check("mic frames in capture order", k > previous);
            check("mic frame content", Arrays.equals(Mic.frame(k, 8000), pcm));
            previous = k;
        }
        // Reply down.
        eq("reply chunks played", 3, speaker.writes.size());
        for (int i = 0; i < 3; i++) check("reply pcm " + i, Arrays.equals(Mic.frame(100 + i, 9000), speaker.writes.get(i)));
        eq("reply response ids", "[r1, r1, r1]", speaker.ids.toString());
        eq("listener events", "[ready:sess-loopback:thread-loopback, working:true, started:r1, audio:r1:0, "
            + "audio:r1:960, audio:r1:1920, delta:r1:Hello, done:r1:Hello there, rdone:r1:completed, working:false]",
            events.log.toString());
        // Real-time pacing of playback: three 40 ms chunks take about 80 ms from first to last write.
        long span = (speaker.times.get(2) - speaker.times.get(0)) / 1000000L;
        check("playback paced in real time (" + span + " ms)", span >= 60 && span <= 400);
        // Half duplex: the mic is gated from the first audible chunk until 0.2 s after the last one.
        long from = speaker.times.get(0) + 30000000L, to = speaker.times.get(2) + 200000000L;
        int during = 0;
        synchronized (vm.micTimes) {
            for (long t : vm.micTimes) {
                if (t > from && t < to) during++;
            }
        }
        check("mic gated while the reply plays (" + during + " frames leaked)", during == 0);
        check("capture during playback was dropped, not replayed", previous + 1 > vm.micFrames.size());

        // Hang-up.
        check("end-call acknowledged", call.endCallAcknowledged());
        check("media stream drained", !call.mediaDrainIncomplete());
        Map<String, Object> end = Json.asObject(Json.parse(vm.endCallBody));
        eq("end-call keys", "[call_id, call_started_at, call_ended_at, thread_id]", end.keySet().toString());
        eq("end-call call id", call.callId(), end.get("call_id"));
        eq("end-call thread (from readiness)", "thread-loopback", end.get("thread_id"));
        String stamp = "\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}\\+00:00";
        check("timestamps", ((String) end.get("call_started_at")).matches(stamp)
            && ((String) end.get("call_ended_at")).matches(stamp)
            && ((String) end.get("call_ended_at")).compareTo((String) end.get("call_started_at")) > 0);
        check("end-call body uses json.dumps default separators", vm.endCallBody.startsWith("{\"call_id\": \""));
        eq("end-call headers", "Content-Type: application/json;", vm.endCallHeaders);
        eq("wire order", "[realtime, hatch.voice.call.start, hatch.voice.capability.offer, end-call, half-close]",
            vm.order.toString());
        check("session kept for the next call", rig.client.isPrepared());
        rig.client.close();
        check("close() drops it", !rig.client.isPrepared());
        await("websocket close", new Wait() {
            @Override
            public boolean done() {
                return rig.conn().closeCode == 1000;
            }
        });
        check("fake VM healthy: " + rig.server.failure, rig.server.failure == null);
        check("server pings answered by the client", rig.conn().pongsSeen > 0);
        rig.server.close();
    }

    static void bargeInAndLocalEnd() throws Exception {
        final Rig rig = new Rig(new FakeVm.Script() {
            @Override
            void onMic(FakeVm vm, int count, byte[] pcm) throws Exception {
                if (count == 3) {
                    vm.event("{\"type\":\"response.created\",\"response\":{\"id\":\"r1\"}}");
                    for (int i = 0; i < 60; i++) vm.audio("p1", LOUD);   // 2.4 s of speech
                }
            }
        }, 101);
        rig.options.call.halfDuplex = false;   // headphones: the mic stays open, so the VM keeps hearing frames
        final Speaker speaker = new Speaker();
        Events events = new Events();
        Result r = start(rig, new Mic(8000, 10, 100000), speaker, events);
        await("three chunks played", new Wait() {
            @Override
            public boolean done() {
                return speaker.writes.size() >= 3;
            }
        });
        rig.client.bargeIn();
        int played = speaker.writes.size();
        check("sink flushed on barge-in", speaker.flushes >= 1);
        check("queued audio discarded (" + played + " of 60 played)", played < 20);
        await("response.cancel at the VM", new Wait() {
            @Override
            public boolean done() {
                return rig.vm.lines.contains("{\"type\":\"response.cancel\",\"response_id\":\"r1\"}\n");
            }
        });
        // More audio of the interrupted provider stays fenced.
        for (int i = 0; i < 3; i++) rig.vm.audio("p1", LOUD);
        Thread.sleep(200);
        eq("interrupted provider audio dropped", played, speaker.writes.size());
        // A new caller input: its reply waits for the matching turn, then plays.
        rig.vm.event("{\"type\":\"input_audio_buffer.speech_started\",\"item_id\":\"i2\"}");
        rig.vm.event("{\"type\":\"response.created\",\"response\":{\"id\":\"r2\"}}");
        rig.vm.audio("p2", Mic.frame(7, 9000));
        rig.vm.audio("p2", Mic.frame(8, 9000));
        rig.vm.event("{\"type\":\"response.output_audio_transcript.delta\",\"delta\":\"held words\"}");
        Thread.sleep(200);
        eq("unconfirmed reply held", played, speaker.writes.size());
        check("held words not delivered yet", !events.log.contains("delta:r2:held words"));
        rig.vm.event("{\"type\":\"hatch.voice.turn_started\",\"submission_message_id\":\"m2\",\"item_id\":\"i2\"}");
        await("held reply released", new Wait() {
            @Override
            public boolean done() {
                return speaker.writes.size() == played + 2;
            }
        });
        check("held pcm intact", Arrays.equals(Mic.frame(7, 9000), speaker.writes.get(played))
            && Arrays.equals(Mic.frame(8, 9000), speaker.writes.get(played + 1)));
        eq("held reply's response id", "r2", speaker.ids.get(played));
        check("held words delivered after the audio was admitted", events.log.contains("delta:r2:held words"));
        check("flush reported to the listener", events.log.toString().contains("flushed:[r1]"));
        check("mic open at full duplex", rig.client.micOpen());
        rig.client.end();
        r.join();
        if (r.error != null) throw new AssertionError("call failed: " + r.error.kind + " " + r.error.getMessage(), r.error);
        eq("reason", "local_end", r.reason);
        check("end-call sent on local end", rig.vm.endCallBody != null && rig.client.lastCall().endCallAcknowledged());
        check("half-closed", rig.vm.halfClosed);
        check("fake VM healthy: " + rig.server.failure, rig.server.failure == null);
        rig.server.close();
    }

    static void holdsAndTimeouts() throws Exception {
        // Server input hold pauses the microphone; EOF of the capture turns into paced silence.
        final int[] heldAt = {-1};
        final Rig hold = new Rig(new FakeVm.Script() {
            @Override
            void onMic(FakeVm vm, int count, byte[] pcm) throws Exception {
                if (count == 4) {
                    vm.event("{\"type\":\"hatch.voice.switch_input_hold\",\"held\":true}");
                    heldAt[0] = count;
                }
            }
        }, 101);
        Result r = start(hold, new Mic(8000, 10, 30), new Speaker(), null);
        await("hold", new Wait() {
            @Override
            public boolean done() {
                return heldAt[0] > 0;
            }
        });
        Thread.sleep(150);
        int whileHeld = hold.vm.micFrames.size();
        check("mic paused by the server hold (" + whileHeld + ")", whileHeld <= heldAt[0] + 2);
        check("micOpen() false while held", !hold.client.micOpen());
        Thread.sleep(300);   // the 30-frame capture ends during the hold
        eq("still paused", whileHeld, hold.vm.micFrames.size());
        hold.vm.event("{\"type\":\"hatch.voice.switch_input_hold\",\"held\":false}");
        await("silence after EOF", new Wait() {
            @Override
            public boolean done() {
                return hold.vm.micFrames.size() >= whileHeld + 6;
            }
        });
        int n = hold.vm.micFrames.size();
        check("EOF frames are whole zero frames", Arrays.equals(new byte[VoiceCall.FRAME_BYTES], hold.vm.micFrames.get(n - 1)));
        long gap = (hold.vm.micTimes.get(n - 1) - hold.vm.micTimes.get(n - 5)) / 1000000L;
        check("EOF silence paced at 40 ms a frame (" + gap + " ms for 4)", gap >= 120 && gap <= 400);
        hold.client.end();
        r.join();
        eq("reason", "local_end", r.reason);
        hold.server.close();

        // Idle timeout: a quiet microphone never renews activity.
        Rig idle = new Rig(new FakeVm.Script(), 101);
        idle.options.call.idleTimeout = 0.5;
        long t0 = System.nanoTime();
        Result ri = start(idle, new Mic(0, 10, 100000), new Speaker(), null);
        ri.join();
        eq("idle reason", "idle_timeout", ri.reason);
        long took = (System.nanoTime() - t0) / 1000000L;
        check("idle timeout after about 0.5 s (" + took + " ms)", took >= 450 && took < 3000);
        check("end-call sent after idle", idle.vm.endCallBody != null);
        idle.server.close();

        // A loud microphone keeps the call alive past the idle timeout, until the overall limit.
        Rig overall = new Rig(new FakeVm.Script(), 101);
        overall.options.call.idleTimeout = 0.3;
        overall.options.call.overallTimeout = 1.0;
        Result ro = start(overall, new Mic(8000, 10, 100000), new Speaker(), null);
        ro.join();
        eq("overall reason", "overall_timeout", ro.reason);
        overall.server.close();

        // False-wake guard.
        Rig quiet = new Rig(new FakeVm.Script(), 101);
        quiet.options.call.speechTimeout = 0.4;
        Result rq = start(quiet, new Mic(0, 5, 100000), new Speaker(), null);
        rq.join();
        eq("no speech reason", "no_speech", rq.reason);
        quiet.server.close();

        // The VM ends the response stream: remote_end.
        Rig eof = new Rig(new FakeVm.Script() {
            @Override
            void onMic(FakeVm vm, int count, byte[] pcm) throws Exception {
                if (count == 3) vm.finish();
            }
        }, 101);
        Result re = start(eof, new Mic(8000, 10, 100000), new Speaker(), null);
        re.join();
        eq("eof reason", "remote_end", re.reason);
        check("end-call after remote end", eof.vm.endCallBody != null);
        eof.server.close();
    }

    static void refusals() throws Exception {
        Mic mic = new Mic(8000, 10, 100000);
        // Before any network.
        Rig r1 = new Rig(new FakeVm.Script(), 101);
        r1.creds.token = "";
        eq("no token", VoiceException.Kind.NOT_PAIRED, failure(r1, mic));
        r1.creds.token = "t";
        r1.creds.node = "Gadget-ABCDEF";
        eq("bad node id", VoiceException.Kind.NOT_PAIRED, failure(r1, mic));
        r1.creds.node = "gadget-abcdef";
        r1.creds.current = false;
        eq("pairing replaced", VoiceException.Kind.NOT_PAIRED, failure(r1, mic));
        eq("no lookup without a pairing", 0, r1.lookups.size());
        r1.creds.current = true;
        // VM lookup.
        r1.fetchStatus = 401;
        eq("lookup 401", VoiceException.Kind.AUTH_REJECTED, failure(r1, mic));
        r1.fetchStatus = -1;
        eq("lookup unreachable", VoiceException.Kind.LOOKUP_FAILED, failure(r1, mic));
        r1.fetchStatus = 500;
        eq("lookup 500", VoiceException.Kind.LOOKUP_FAILED, failure(r1, mic));
        r1.fetchStatus = 200;
        r1.fetchBody = "{\"vm_list\":[]}";
        eq("no VMs", VoiceException.Kind.NO_VM, failure(r1, mic));
        r1.fetchBody = "{\"error_title\":\"nope\",\"vm_list\":[{\"vm_url\":\"wss://a.example/\",\"vm_auth_token\":\"t\"}]}";
        eq("lookup error body", VoiceException.Kind.NO_VM, failure(r1, mic));
        eq("nothing connected so far", 0, r1.server.connections.size());
        r1.server.close();
        // Upgrade refusals.
        int[] statuses = {401, 403, 502, 503, 504, 500};
        VoiceException.Kind[] kinds = {VoiceException.Kind.AUTH_REJECTED, VoiceException.Kind.FORBIDDEN,
            VoiceException.Kind.VM_UNREACHABLE, VoiceException.Kind.VM_UNREACHABLE, VoiceException.Kind.VM_UNREACHABLE,
            VoiceException.Kind.CONNECT_FAILED};
        for (int i = 0; i < statuses.length; i++) {
            Rig r = new Rig(new FakeVm.Script(), statuses[i]);
            eq("upgrade " + statuses[i], kinds[i], failure(r, mic));
            r.server.close();
        }
        // The VM refuses the call itself: the client still ends the call it may have admitted.
        Rig refused = new Rig(new FakeVm.Script() {
            @Override
            void onStart(FakeVm vm, Map<String, Object> start) throws Exception {
                vm.respond(403);
            }
        }, 101);
        Result rr = start(refused, mic, new Speaker(), null);
        rr.join();
        eq("call refused kind", VoiceException.Kind.CALL_REFUSED, rr.error.kind);
        eq("call refused status", 403, rr.error.status);
        check("end-call still sent", refused.vm.endCallBody != null);
        refused.server.close();
        // Never admitted: readiness times out.
        Rig mute = new Rig(new FakeVm.Script() {
            @Override
            void onStart(FakeVm vm, Map<String, Object> start) throws Exception {
                vm.respond(200);
            }
        }, 101);
        mute.options.call.readyTimeout = 0.4;
        Result rm = start(mute, mic, new Speaker(), null);
        rm.join();
        eq("readiness timeout kind", VoiceException.Kind.TIMEOUT, rm.error.kind);
        eq("readiness timeout message", "voice readiness timed out", rm.error.getMessage());
        eq("no mic audio before readiness", 0, mute.vm.micFrames.size());
        check("end-call sent after a failed start", mute.vm.endCallBody != null);
        mute.server.close();
        // Audio before readiness is a protocol error.
        Rig early = new Rig(new FakeVm.Script() {
            @Override
            void onStart(FakeVm vm, Map<String, Object> start) throws Exception {
                vm.respond(200);
                vm.audio("p1", new byte[VoiceCall.FRAME_BYTES]);   // a zero keepalive is fine
                vm.audio("p1", LOUD);
            }
        }, 101);
        Result rearly = start(early, mic, new Speaker(), null);
        rearly.join();
        eq("early audio kind", VoiceException.Kind.PROTOCOL, rearly.error.kind);
        eq("early audio message", "audio received before voice readiness", rearly.error.getMessage());
        early.server.close();
        // end-call not acknowledged.
        Rig unacked = new Rig(new FakeVm.Script() {
            @Override
            void onMic(FakeVm vm, int count, byte[] pcm) throws Exception {
                if (count == 2) vm.finish();
            }
        }, 101);
        unacked.vm.endCallReply = "{\"ok\":true,\"result\":{\"ok\":false}}";
        Result ru = start(unacked, mic, new Speaker(), null);
        ru.join();
        eq("unacknowledged end-call", VoiceException.Kind.END_CALL_FAILED, ru.error.kind);
        check("flag stays false", !unacked.client.lastCall().endCallAcknowledged());
        unacked.server.close();
        // end-call never answered: bounded by the cleanup timeout.
        Rig silent = new Rig(new FakeVm.Script() {
            @Override
            void onMic(FakeVm vm, int count, byte[] pcm) throws Exception {
                if (count == 2) vm.finish();
            }
        }, 101);
        silent.vm.answerEndCall = false;
        silent.options.call.cleanupTimeout = 0.5;
        long t0 = System.nanoTime();
        Result rs = start(silent, mic, new Speaker(), null);
        rs.join();
        eq("unanswered end-call", VoiceException.Kind.END_CALL_FAILED, rs.error.kind);
        check("bounded by the cleanup timeout", (System.nanoTime() - t0) / 1000000L < 4000);
        check("abandoned end-call request reset", silent.vm.order.toString().contains("reset:request ended"));
        silent.server.close();
        // The session dies.
        Rig dead = new Rig(new FakeVm.Script() {
            @Override
            void onMic(FakeVm vm, int count, byte[] pcm) throws Exception {
                if (count == 2) vm.event("{\"type\":\"error\",\"error\":{\"code\":\"session_dead\",\"message\":\"secret\"}}");
            }
        }, 101);
        Result rd = start(dead, mic, new Speaker(), null);
        rd.join();
        eq("session_dead kind", VoiceException.Kind.CONNECTION, rd.error.kind);
        eq("server text never surfaces", "voice session failed", rd.error.getMessage());
        dead.server.close();
        // An advisory error does not end the call.
        Rig advisory = new Rig(new FakeVm.Script() {
            @Override
            void onMic(FakeVm vm, int count, byte[] pcm) throws Exception {
                if (count == 2) vm.event("{\"type\":\"error\",\"error\":{\"code\":\"rate_limited\"}}");
                if (count == 6) vm.finish();
            }
        }, 101);
        Result ra = start(advisory, mic, new Speaker(), null);
        ra.join();
        eq("advisory error survives", "remote_end", ra.reason);
        advisory.server.close();
        // The connection drops mid-call.
        Rig cut = new Rig(new FakeVm.Script() {
            @Override
            void onMic(FakeVm vm, int count, byte[] pcm) throws Exception {
                if (count == 3) vm.drop();
            }
        }, 101);
        Result rc = start(cut, mic, new Speaker(), null);
        rc.join();
        eq("dropped connection", VoiceException.Kind.CONNECTION, rc.error.kind);
        cut.server.close();
        // The pairing is replaced mid-call: nothing more is sent, not even end-call.
        final Rig[] holder = new Rig[1];
        Rig replaced = new Rig(new FakeVm.Script() {
            @Override
            void onMic(FakeVm vm, int count, byte[] pcm) throws Exception {
                if (count == 3) holder[0].creds.current = false;
            }
        }, 101);
        holder[0] = replaced;
        Result rp = start(replaced, mic, new Speaker(), null);
        rp.join();
        eq("pairing replaced mid-call", VoiceException.Kind.CONNECTION, rp.error.kind);
        check("message names the pairing", rp.error.getMessage().contains("pairing is gone"));
        check("at most one more frame after the pairing changed", replaced.vm.micFrames.size() <= 4);
        eq("no end-call for the old owner", null, replaced.vm.endCallBody);
        replaced.server.close();
        // A sink that throws ends the call and still hangs up.
        Rig broken = new Rig(new FakeVm.Script() {
            @Override
            void onMic(FakeVm vm, int count, byte[] pcm) throws Exception {
                if (count == 2) vm.audio("p1", LOUD);
            }
        }, 101);
        Result rb = start(broken, mic, new AudioSink() {
            @Override
            public void write(byte[] pcm, String responseId) throws Exception {
                throw new IOException("speaker unplugged");
            }

            @Override
            public void flush() {}
        }, null);
        rb.join();
        eq("sink failure kind", VoiceException.Kind.LOCAL, rb.error.kind);
        check("end-call after a local failure", broken.vm.endCallBody != null);
        broken.server.close();
    }
}
