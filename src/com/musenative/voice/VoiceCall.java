package com.musenative.voice;

import com.musenative.noise.Envelope;
import com.musenative.noise.NoiseSession;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

/**
 * One bounded, half-duplex-by-default realtime voice call over a Noise
 * session. Port of VoiceCall in linux/src/musegadget/voice_call.py for a live
 * microphone and an output that plays at once (no WAV mode, no video, no
 * wake-word backlog, no buffered-output accounting).
 *
 * The Python runs four asyncio tasks on one loop; here they are four threads
 * (receive, input, play, watchdog) sharing one state lock.
 */
public final class VoiceCall {
    public static final int SAMPLE_RATE = 24000;
    public static final int FRAME_SAMPLES = 960;
    public static final int FRAME_BYTES = FRAME_SAMPLES * 2;
    public static final double FRAME_SECONDS = (double) FRAME_SAMPLES / SAMPLE_RATE;
    /** How long the Noise transport may take to come up (used by VoiceClient). */
    public static final int TRANSPORT_READY_TIMEOUT_S = 35;
    public static final int READY_TIMEOUT_S = 35;
    static final int MAX_AUDIO_BYTES = SAMPLE_RATE * 2 * 4;
    static final int MAX_PLAYBACK_BYTES = SAMPLE_RATE * 2 * 5;
    static final int MAX_HELD_TEXT_BYTES = 64 * 1024;
    static final int MAX_HELD_ITEMS = 4096;
    static final double SETTLE_SECONDS = 0.2;
    static final int MAX_TRACKED_TURNS = 64;
    static final int MAX_SETTLED_TURNS = 1024;
    static final int MAX_LINE_BYTES = 1024 * 1024;

    /** Per-call settings; the defaults are the Python's. */
    public static final class Options {
        /** Target conversation, or null for the primary thread. */
        public String threadId;
        /** Gate the microphone during audible playback and a 0.2 s tail. Turn off only with headphones or AEC. */
        public boolean halfDuplex = true;
        /** RMS level (0..32767) under which microphone frames become silence after a 0.4 s tail. 0 disables. */
        public int micThreshold = 0;
        /** Seconds without activity (and without an open turn) before the call ends as "idle_timeout". */
        public double idleTimeout = 45;
        /** Hard limit on the call's length in seconds ("overall_timeout"). */
        public double overallTimeout = 300;
        /** Seconds the server has to admit the call (hatch.voice.session). */
        public double readyTimeout = READY_TIMEOUT_S;
        /** Seconds end-call and the media drain may take together. */
        public double cleanupTimeout = 10;
        /** False-wake guard: end as "no_speech" after this many seconds of sent audio with no voiced frame; 0 = off. */
        public double speechTimeout = 0;
        /** Capture bytes (wake-word pre-roll) that never count toward {@link #speechTimeout}. */
        public int speechAfterBytes = 0;
        /** Whether the device has a screen. False sends "screen": false, as the Python does. */
        public boolean screen = false;
        /**
         * After {@link VoiceCall#end()}: seconds to wait for the end-call acknowledgement before returning
         * anyway (the request has been sent; no error is raised). Not in the Python, which waits cleanupTimeout.
         */
        public double localEndAckTimeout = 1.0;
        /** After {@link VoiceCall#end()}: seconds to wait for the server to finish the media stream before resetting it. */
        public double localEndDrainTimeout = 0.15;
    }

    private static final long NANO_BASE = System.nanoTime();

    /** Monotonic seconds, always positive (the Python compares against 0.0 defaults). */
    static double now() {
        return (System.nanoTime() - NANO_BASE) / 1e9 + 1000.0;
    }

    private static final class Chunk {
        final byte[] pcm;
        final boolean audible;
        final String responseId;

        Chunk(byte[] pcm, boolean audible, String responseId) {
            this.pcm = pcm;
            this.audible = audible;
            this.responseId = responseId;
        }
    }

    /** Held PCM (pcm != null) or held words (text != null), waiting for the caller's turn to confirm the reply. */
    private static final class Held {
        ByteArrayOutputStream pcm;
        String responseId;
        boolean done;          // words: TranscriptDone rather than TranscriptDelta
        String text;
        List<String> providers;
    }

    /** Wall clock, replaceable in tests. */
    interface WallClock {
        long millis();
    }

    private final NoiseSession session;
    private final String deviceId;
    private final Options options;
    private final VoiceListener listener;
    final Object lock = new Object();

    String callId = UUID.randomUUID().toString();
    WallClock wallClock = new WallClock() {
        @Override
        public long millis() {
            return System.currentTimeMillis();
        }
    };
    long startedAtMillis;
    String threadId;
    String sessionId;
    boolean ready;
    boolean held;
    int micEpoch;
    String reason = "";
    Throwable cleanupError;
    boolean endCallAcknowledged;
    boolean mediaDrainIncomplete;
    int advisoryErrorCount;
    final LinkedHashMap<String, String> activeTurns = new LinkedHashMap<String, String>();
    final LinkedHashMap<String, String> settledTurns = new LinkedHashMap<String, String>();
    private volatile NoiseSession.StreamingRequest stream;
    private boolean admissionSent;
    boolean remoteEnded;
    final ReplyGate gate = new ReplyGate();
    private String responseId;
    private final Map<String, String> audioSources = new LinkedHashMap<String, String>();
    private final LinkedHashMap<String, Integer> audioOffsets = new LinkedHashMap<String, Integer>();
    private boolean working;
    private final Set<String> workRetired = new HashSet<String>();
    private boolean awaitingCaller, awaitingReply, replyKept;
    private String replyItem, replyResponse, openResponse;
    private boolean openUnmarked;
    private final List<Held> waiting = new ArrayList<Held>();
    private int waitingBytes, waitingTextBytes;
    private boolean waitingAudio;
    private final ArrayDeque<Chunk> playback = new ArrayDeque<Chunk>();
    private int playbackBytes;
    private int audibleFrames;
    private boolean receivedAudio;
    private double playingUntil, nextWrite, outputUntil;
    private double activity = now();
    private double dbgMic, dbgAt; private int dbgLoud, dbgVad;   // what kept the call from going idle, printed every 2 s
    private AudioSink output;
    private long sourceBytes;
    private boolean quietCounting;
    private double quietLeft;
    private double startedMono, readyDeadline;
    private boolean used;
    private volatile boolean stopped;
    private int flushCount;
    private double readyMono = -1;
    private volatile boolean workersAbandoned;

    // run() coordination
    private final Object doneLock = new Object();
    private boolean anyDone;
    private Throwable firstError;
    private boolean cancelRequested;
    private boolean running;

    public VoiceCall(NoiseSession session, String deviceId, Options options, VoiceListener listener) {
        Options o = options == null ? new Options() : options;
        if (o.micThreshold < 0 || o.micThreshold > 32767) {
            throw new IllegalArgumentException("mic threshold must be between 0 and 32767");
        }
        positive(o.idleTimeout);
        positive(o.overallTimeout);
        positive(o.readyTimeout);
        positive(o.cleanupTimeout);
        if (o.speechTimeout != 0) positive(o.speechTimeout);
        if (o.speechAfterBytes < 0) throw new IllegalArgumentException("speech_after_bytes must be a non-negative integer");
        this.session = session;
        this.deviceId = deviceId;
        this.options = o;
        this.listener = listener;
        this.threadId = o.threadId;
        this.quietCounting = o.speechTimeout != 0;
        this.quietLeft = o.speechTimeout * SAMPLE_RATE * 2;
        this.startedAtMillis = System.currentTimeMillis();
    }

    private static void positive(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value) || value <= 0) {
            throw new IllegalArgumentException("timeout must be finite and positive");
        }
    }

    public String callId() {
        return callId;
    }

    /** The server's session id, known once the call is ready; else null. */
    public String sessionId() {
        synchronized (lock) {
            return sessionId;
        }
    }

    public boolean endCallAcknowledged() {
        synchronized (lock) {
            return endCallAcknowledged;
        }
    }

    /** True when end-call was acknowledged but the media stream did not drain in time. */
    public boolean mediaDrainIncomplete() {
        synchronized (lock) {
            return mediaDrainIncomplete;
        }
    }

    /** Whether microphone frames are being sent right now (ready, not held, not gated by playback). */
    /** Whether the server admitted the call (hatch.voice.session arrived). */
    public boolean wasReady() {
        synchronized (lock) {
            return readyMono >= 0;
        }
    }

    /** Milliseconds from run() to the server admitting the call; -1 if it has not (yet). */
    public long readyAfterMillis() {
        synchronized (lock) {
            return readyMono < 0 ? -1 : Math.max(0, Math.round((readyMono - startedMono) * 1000));
        }
    }

    /**
     * True when run() returned while a worker was still inside the app's
     * AudioSource.nextFrame() or AudioSink.write(), which did not react to
     * an interrupt. That worker takes no further frame for this call: it ends
     * as soon as the app's method returns.
     */
    public boolean workersAbandoned() {
        return workersAbandoned;
    }

    public boolean micOpen() {
        synchronized (lock) {
            return ready && !gated();
        }
    }

    // ---------------------------------------------------------------- audio helpers

    static boolean numberEquals(Object value, long expected) {
        if (value instanceof Boolean) return (((Boolean) value).booleanValue() ? 1 : 0) == expected;
        return value instanceof Number && ((Number) value).doubleValue() == (double) expected;
    }

    /** voice_call.audio_from_event: the PCM a server event carries, null if it carries none. */
    static byte[] audioFromEvent(Map<String, Object> event) {
        Object kind = event.get("type");
        Object encoded;
        if ("continuous_audio_video.delta".equals(kind)) {
            Object raw = event.get("audio_delta");
            if (raw == null) return null;
            Map<String, Object> audio = Json.asObject(raw);
            if (audio == null) throw Fault.value("invalid audio delta");
            Object fmtRaw = audio.get("format");
            if (fmtRaw != null) {
                Map<String, Object> fmt = Json.asObject(fmtRaw);
                Object type = fmt == null ? null : (fmt.containsKey("type") ? fmt.get("type") : "");
                if (fmt == null || !("".equals(type) || "audio/pcm".equals(type))
                    || !numberEquals(fmt.get("rate"), SAMPLE_RATE)) {
                    throw Fault.value("unsupported audio format; expected PCM16LE mono 24 kHz");
                }
            }
            if (audio.containsKey("num_channels") && !numberEquals(audio.get("num_channels"), 1)) {
                throw Fault.value("voice audio must be mono");
            }
            encoded = audio.get("audio_frames");
        } else if ("response.output_audio.delta".equals(kind) || "response.audio.delta".equals(kind)) {
            encoded = event.get("delta");
        } else {
            return null;
        }
        if (!(encoded instanceof String) || ((String) encoded).length() > ((MAX_AUDIO_BYTES + 2) / 3) * 4) {
            throw Fault.value("invalid or oversized audio delta");
        }
        byte[] pcm = strictBase64((String) encoded);
        if (pcm == null) throw Fault.value("invalid audio base64");
        if (pcm.length % 2 != 0 || pcm.length > MAX_AUDIO_BYTES) throw Fault.value("invalid PCM16 audio length");
        return pcm;
    }

    /** base64.b64decode(validate=True): standard alphabet, padded, no other characters. Null if invalid. */
    static byte[] strictBase64(String s) {
        int n = s.length();
        if (n % 4 != 0) return null;
        int pad = 0;
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            boolean alpha = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '+'
                || c == '/';
            if (c == '=') {
                pad++;
            } else if (!alpha || pad > 0) {
                return null;
            }
        }
        if (pad > 2) return null;
        try {
            return Base64.getDecoder().decode(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static double pcmRms(byte[] pcm, int offset, int length) {
        int samples = length / 2;
        if (samples == 0) return 0;
        double sum = 0;
        for (int i = 0; i < samples; i++) {
            int v = (short) ((pcm[offset + 2 * i] & 0xff) | (pcm[offset + 2 * i + 1] << 8));
            sum += (double) v * v;
        }
        return Math.sqrt(sum / samples);
    }

    /** voice_call.next_slot: when the next paced frame is due. */
    static double nextSlot(double slot, double started, double sent, double duration) {
        boolean onTime = started - slot <= FRAME_SECONDS / 4 && sent - slot <= duration;
        return (onTime ? slot : sent) + duration;
    }

    private static int utf8Length(String s) {
        int bytes = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                bytes += 1;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < s.length()
                && Character.isLowSurrogate(s.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }

    private static boolean same(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private static String pyStrip(String s) {
        int start = 0, end = s.length();
        while (start < end && Character.isWhitespace(s.charAt(start))) start++;
        while (end > start && Character.isWhitespace(s.charAt(end - 1))) end--;
        return s.substring(start, end);
    }

    // ---------------------------------------------------------------- server events (state lock held)

    private void confirm(Map<String, Object> event) {
        if (ready || !callId.equals(event.get("call_id"))) {
            throw Fault.value("duplicate or mismatched voice call identity");
        }
        Object sid = event.get("session_id");
        Object tid = event.get("thread_id");
        if (!(sid instanceof String) || pyStrip((String) sid).isEmpty()) {
            throw Fault.value("voice readiness is missing session identity");
        }
        if (threadId != null && !threadId.isEmpty() && !threadId.equals(tid)) {
            throw Fault.value("voice thread identity mismatch");
        }
        if (tid != null && (!(tid instanceof String) || pyStrip((String) tid).isEmpty())) {
            throw Fault.value("invalid voice thread identity");
        }
        sessionId = (String) sid;
        threadId = (String) tid;
        activity = now();
        readyMono = activity;
        ready = true;
        lock.notifyAll();
        if (listener != null) listener.onReady(sessionId, threadId);
    }

    private boolean trackTurn(Map<String, Object> event) {
        if ("hatch.voice.turn_started".equals(event.get("type"))) {
            String messageId = ReplyGate.identifier(event.get("submission_message_id"));
            String itemId = ReplyGate.identifier(event.get("item_id"));
            if (messageId == null || itemId == null) throw Fault.value("invalid voice turn identity");
            String previous = activeTurns.get(messageId);
            if (previous == null) previous = settledTurns.get(messageId);
            if (previous != null) {
                if (!previous.equals(itemId)) throw Fault.value("conflicting voice turn identity");
                return true;   // valid replay: the gate still needs its caller lineage
            }
            if (activeTurns.size() >= MAX_TRACKED_TURNS) throw Fault.value("too many active voice turns");
            activeTurns.put(messageId, itemId);
            activity = now();
            return true;
        }
        String messageId = ReplyGate.identifier(event.get("response_message_id"));
        if (messageId == null) return false;   // an unidentified settlement cannot retire newer work
        String itemId = activeTurns.get(messageId);
        if (itemId == null) return false;
        // A delayed response has its own submission ID but aliases the original
        // input item. Settle that item, never a later caller's unrelated work.
        List<String> completed = new ArrayList<String>();
        for (Map.Entry<String, String> e : activeTurns.entrySet()) {
            if (e.getValue().equals(itemId)) completed.add(e.getKey());
            if (e.getKey().equals(messageId)) break;   // newer aliases for this item still own active work
        }
        if (settledTurns.size() + completed.size() > MAX_SETTLED_TURNS) {
            throw Fault.value("too many settled voice turns");
        }
        for (String key : completed) settledTurns.put(key, activeTurns.remove(key));
        activity = now();   // a fresh idle window after settlement
        return true;
    }

    private void serverError(Map<String, Object> event) {
        Map<String, Object> error = Json.asObject(event.get("error"));
        if (error == null) throw Fault.value("invalid voice error event");
        if (!ready || "session_dead".equals(error.get("code"))) throw Fault.connection("voice session failed");
        // Operation/turn errors do not mean this media session ended. The
        // server message is never logged: it may contain user data.
        advisoryErrorCount++;
    }

    private void followWork(Map<String, Object> event, boolean newTurn, boolean repeat) {
        if ("hatch.voice.turn_started".equals(event.get("type"))) {
            String item = ReplyGate.identifier(event.get("item_id"));
            if (newTurn) {
                // A replay changes nothing. The new turn is the newest entry.
                awaitingCaller = false;
                List<String> values = new ArrayList<String>(activeTurns.values());
                List<String> older = values.subList(0, Math.max(0, values.size() - 1));
                if (!same(item, replyItem) && !older.contains(item) && !settledTurns.containsValue(item)) {
                    // A new caller turn; a delayed reply's turn names an earlier item.
                    awaitingReply = true;
                    replyKept = false;
                    replyItem = item;
                    replyResponse = openUnmarked ? openResponse : null;
                }
            }
        } else if (!repeat) {
            Object pending = event.get("async_handoffs_pending");
            if (pending instanceof Long && ((Long) pending).longValue() >= 0) {
                long count = ((Long) pending).longValue();
                // pending >= 1 is a boundary, such as a spoken approval prompt:
                // Muse waits on the caller until a new caller turn starts.
                awaitingCaller = count > 0;
                List<String> openTurns = new ArrayList<String>();
                for (String key : activeTurns.keySet()) {
                    if (!workRetired.contains(key)) openTurns.add(key);
                }
                if (count == 0 && !openTurns.isEmpty()) {
                    // Muse doesn't settle every caller turn by name. Retire the
                    // open ones, except, once, the latest turn awaiting its reply.
                    boolean keep = awaitingReply && !replyKept;
                    for (String key : openTurns) {
                        if (!keep || !same(activeTurns.get(key), replyItem)) workRetired.add(key);
                    }
                    if (keep) replyKept = true;
                    else awaitingReply = false;
                }
            }
        }
        workRetired.retainAll(activeTurns.keySet());
        boolean anyOpen = false;
        for (String key : activeTurns.keySet()) {
            if (!workRetired.contains(key)) anyOpen = true;
        }
        boolean nowWorking = !awaitingCaller && anyOpen;
        if (nowWorking != working) {
            working = nowWorking;
            listener.onWorking(nowWorking);
        }
    }

    private void responseEvent(String kind, Map<String, Object> event) {
        Map<String, Object> response = Json.asObject(event.get("response"));
        if (response == null) response = Collections.emptyMap();
        String id = ReplyGate.identifier(response.get("id"));
        if (kind.equals("response.created")) {
            responseId = id;
            String submission = ReplyGate.identifier(response.get("submission_message_id"));
            openResponse = id;
            openUnmarked = submission == null;
            if (awaitingReply && id != null && (submission == null
                || (!workRetired.contains(submission) && same(activeTurns.get(submission), replyItem)))) {
                replyResponse = id;
            }
            listener.onResponseStarted(id);
        } else {
            if (id != null) {
                if (id.equals(openResponse)) openResponse = null;
                if (awaitingReply && id.equals(replyResponse)) awaitingReply = false;
            }
            Object status = response.get("status");
            listener.onResponseDone(id, status instanceof String ? (String) status : null);
        }
    }

    private void words(boolean done, String text) {
        int verdict = gate.words();
        if (verdict == ReplyGate.HOLD) {
            Held h = new Held();
            h.done = done;
            h.text = text;
            h.responseId = responseId;
            h.providers = gate.wordsIds;   // each response.created replaces this list, even if its ID repeats
            hold(h, utf8Length(text));
        } else if (verdict == ReplyGate.PLAY) {
            emitWords(done, responseId, text);
        }
    }

    private void emitWords(boolean done, String id, String text) {
        if (listener == null) return;
        if (done) listener.onTranscriptDone(id, text);
        else listener.onTranscriptDelta(id, text);
    }

    private void hold(Held h, int size) {
        boolean audio = h.pcm != null;
        Held last = waiting.isEmpty() ? null : waiting.get(waiting.size() - 1);
        boolean joins = audio && last != null && last.pcm != null && same(last.responseId, h.responseId);
        if ((!joins && waiting.size() >= MAX_HELD_ITEMS)
            || (audio && waitingBytes + size > MAX_PLAYBACK_BYTES)
            || (!audio && waitingTextBytes + size > MAX_HELD_TEXT_BYTES)) {
            throw Fault.value("unconfirmed voice reply buffer full");
        }
        if (joins) {
            byte[] more = h.pcm.toByteArray();
            last.pcm.write(more, 0, more.length);
        } else {
            waiting.add(h);
        }
        if (audio) {
            waitingBytes += size;
            waitingAudio = true;
        } else {
            waitingTextBytes += size;
        }
    }

    private String audioResponseId(Map<String, Object> event) {
        if (listener == null) return null;
        String source = ReplyGate.providerId(event);
        if (source == null) return responseId;
        if (!audioSources.containsKey(source)) audioSources.put(source, responseId);
        return audioSources.get(source);
    }

    private void clearWaiting() {
        waiting.clear();
        waitingBytes = waitingTextBytes = 0;
        waitingAudio = false;
    }

    private void queuePcm(byte[] pcm, String id) {
        receivedAudio = true;
        if (playbackBytes + pcm.length > MAX_PLAYBACK_BYTES) throw Fault.value("voice playback buffer full");
        for (int offset = 0; offset < pcm.length; offset += FRAME_BYTES) {
            int n = Math.min(FRAME_BYTES, pcm.length - offset);
            byte[] part = new byte[n];
            System.arraycopy(pcm, offset, part, 0, n);
            boolean audible = pcmRms(part, 0, n) >= 300;
            playback.add(new Chunk(part, audible, id));
            if (audible) {
                audibleFrames++;
                if (options.halfDuplex) micEpoch++;
                activity = now();
            }
        }
        playbackBytes += pcm.length;
        if (listener != null) {
            // Queued first: if the callback throws, cleanup still reports this
            // audio in onPlaybackFlushed. Nothing plays before it returns.
            Integer before = audioOffsets.remove(id);
            int offset = before == null ? 0 : before.intValue();
            audioOffsets.put(id, offset + pcm.length / 2);
            if (audioOffsets.size() > ReplyGate.MAX_IDS) trimOffsets();
            listener.onAudio(id, offset, pcm);
        }
    }

    private void trimOffsets() {
        Set<String> live = new HashSet<String>();
        live.add(responseId);
        for (Chunk c : playback) live.add(c.responseId);
        for (Held h : waiting) {
            if (h.pcm != null) live.add(h.responseId);
        }
        for (Map.Entry<String, String> e : audioSources.entrySet()) {
            Integer state = gate.ids.get(e.getKey());
            if (state != null && state.intValue() != ReplyGate.STALE) live.add(e.getValue());
        }
        int excess = audioOffsets.size() - ReplyGate.MAX_IDS;
        for (Iterator<String> it = audioOffsets.keySet().iterator(); it.hasNext() && excess > 0;) {
            if (!live.contains(it.next())) {
                it.remove();
                excess--;
            }
        }
    }

    private void applyReplyFlush() {
        boolean[] flags = gate.takeFlush();
        if (flags[0]) {
            flush();
        } else if (flags[1]) {
            if (gate.holding()) {
                int text = 0;
                for (Iterator<Held> it = waiting.iterator(); it.hasNext();) {
                    Held h = it.next();
                    boolean keep = h.pcm == null;
                    if (keep && !h.providers.isEmpty()) {
                        keep = false;
                        for (String source : h.providers) {
                            if (gate.ids.get(source).intValue() != ReplyGate.STALE) keep = true;
                        }
                    }
                    if (keep) text += utf8Length(h.text);
                    else it.remove();
                }
                waitingBytes = 0;
                waitingTextBytes = text;
                waitingAudio = false;
            } else {
                clearWaiting();
            }
        }
    }

    /** Discards queued and held audio and tells the sink to drop what it has not played. */
    private void flush() {
        List<String> queued = new ArrayList<String>();
        for (Chunk c : playback) queued.add(c.responseId);
        // What played up to now stays activity; what's discarded doesn't.
        double t = now();
        activity = Math.min(t, lastActivity());
        clearWaiting();
        playback.clear();
        playbackBytes = 0;
        audibleFrames = 0;
        receivedAudio = false;
        playingUntil = outputUntil = 0;
        flushCount++;
        Throwable error = null;
        try {
            if (output != null) output.flush();
        } catch (Throwable e) {
            error = e;
        }
        if (listener != null && !queued.isEmpty()) {
            try {
                listener.onPlaybackFlushed(new ArrayList<String>(new LinkedHashSet<String>(queued)));
            } catch (RuntimeException e) {
                if (error == null) throw e;
            }
        }
        if (error != null) throw new SinkFailure(error);
    }

    /** The AudioSource, AudioSink or listener threw. */
    static final class SinkFailure extends RuntimeException {
        SinkFailure(Throwable cause) {
            super(cause);
        }
    }

    private boolean gated() {
        return remoteEnded || held || (options.halfDuplex && (audibleFrames > 0 || now() < playingUntil));
    }

    private double lastActivity() {
        return Math.max(activity, playingUntil - SETTLE_SECONDS);
    }

    /**
     * One server event, as one pass of the Python receive loop.
     * Returns true when the call must end as "remote_stop" (after draining playback).
     */
    boolean handleEvent(Map<String, Object> event) {
        synchronized (lock) {
            Object kindRaw = event.get("type");
            if (!(kindRaw instanceof String)) throw Fault.value("voice event has no type");
            String kind = (String) kindRaw;
            if (kind.equals("error")) {
                serverError(event);
                return false;
            }
            if (kind.equals("hatch.voice.session")) {
                confirm(event);
            } else if (kind.equals("hatch.voice.switch_input_hold")) {
                Object h = event.get("held");
                if (!(h instanceof Boolean)) throw Fault.value("invalid input hold event");
                boolean value = ((Boolean) h).booleanValue();
                if (held != value) micEpoch++;
                held = value;
            } else if (kind.equals("input_audio_buffer.speech_started")) {
                activity = now(); dbgVad++;
            } else if (kind.equals("conversation.item.added")) {
                Map<String, Object> item = Json.asObject(event.get("item"));
                Object controlId = item == null ? null : item.get("call_id");
                if (item != null && "session_control".equals(item.get("type")) && controlId instanceof String) {
                    String cid = (String) controlId;
                    int length = cid.codePointCount(0, cid.length());
                    Object name = item.containsKey("name") ? item.get("name") : "";
                    if (length > 0 && length <= 128 && name instanceof String
                        && pyStrip((String) name).toLowerCase(Locale.ROOT).equals("stop")) {
                        if (!ready) throw Fault.value("stop received before voice readiness");
                        // call_id here is a CONTROL id, not the admission call id.
                        return true;
                    }
                }
            } else if (kind.equals("hatch.voice.turn_started") || kind.equals("hatch.voice.turn_settled")) {
                if (listener == null) {
                    if (!trackTurn(event)) return false;
                } else {
                    String messageId = ReplyGate.identifier(event.get("response_message_id"));
                    boolean repeat = kind.equals("hatch.voice.turn_settled") && messageId != null
                        && (workRetired.contains(messageId)
                            || (settledTurns.containsKey(messageId) && !activeTurns.containsKey(messageId)));
                    int turns = activeTurns.size();
                    boolean tracked = trackTurn(event);
                    followWork(event, activeTurns.size() != turns, repeat);
                    if (!tracked) return false;
                }
            } else if (kind.equals("response.created") || kind.equals("response.done")
                || kind.equals("response.completed")) {
                // A response (including cancelled/failed) is NOT the call and
                // does not settle a caller turn's asynchronous work.
                activity = now();
                if (listener != null) responseEvent(kind, event);
            } else if (kind.equals("response.output_audio_transcript.delta")) {
                Object delta = event.get("delta");
                if (listener != null && delta instanceof String && !((String) delta).isEmpty()) {
                    words(false, (String) delta);
                }
            } else if (kind.equals("response.output_audio_transcript.done")) {
                Object transcript = event.get("transcript");
                if (listener != null && transcript instanceof String) words(true, (String) transcript);
            }
            boolean wasHolding = gate.holding();
            String previousItem = gate.item;
            gate.event(event);
            applyReplyFlush();
            if (wasHolding && !gate.holding()) {
                if (gate.confirmed && !waiting.isEmpty()) {
                    if (playbackBytes + waitingBytes > MAX_PLAYBACK_BYTES) {
                        throw Fault.value("voice playback buffer full");
                    }
                    for (Held h : new ArrayList<Held>(waiting)) {
                        if (h.pcm != null) queuePcm(h.pcm.toByteArray(), h.responseId);
                        else emitWords(h.done, h.responseId, h.text);
                    }
                }
                clearWaiting();
            }
            // The gate clears the current item only on a matching suppression.
            if (kind.equals("hatch.voice.input_suppressed") && listener != null && previousItem != null
                && !previousItem.isEmpty() && gate.item == null) {
                listener.onInputSuppressed();
            }
            byte[] pcm = audioFromEvent(event);
            if (pcm != null && pcm.length > 0) {
                boolean any = false;
                for (byte b : pcm) {
                    if (b != 0) {
                        any = true;
                        break;
                    }
                }
                // Validated zero keepalives may arrive before readiness. Drop
                // them without activating audio or renewing either deadline.
                if (!any && !receivedAudio && !waitingAudio) {
                    if (ready) {
                        if (gate.audio(event) != ReplyGate.DROP) audioResponseId(event);
                        applyReplyFlush();
                    }
                    return false;
                }
                if (!ready) throw Fault.value("audio received before voice readiness");
                int verdict = gate.audio(event);
                String id = verdict == ReplyGate.DROP ? null : audioResponseId(event);
                applyReplyFlush();
                if (verdict == ReplyGate.DROP) return false;
                if (verdict == ReplyGate.HOLD) {
                    Held h = new Held();
                    h.pcm = new ByteArrayOutputStream();
                    h.pcm.write(pcm, 0, pcm.length);
                    h.responseId = id;
                    hold(h, pcm.length);
                } else {
                    queuePcm(pcm, id);
                }
            }
            return false;
        }
    }

    // ---------------------------------------------------------------- test support (package private)

    /** Gives the call a sink without running it, so tests can feed {@link #handleEvent} directly. */
    void attachSink(AudioSink sink) {
        synchronized (lock) {
            output = sink;
        }
    }

    private static String show(String v) {
        return v == null ? "~" : v;
    }

    private static String bit(boolean v) {
        return v ? "1" : "0";
    }

    /** One line describing the call's state, built exactly as test/gen_vectors.py snapshot() builds it. */
    String debugSnapshot(List<String> log, int flushes) {
        synchronized (lock) {
            StringBuilder sb = new StringBuilder();
            sb.append("ready=").append(bit(ready)).append("|held=").append(bit(held)).append("|epoch=")
                .append(micEpoch).append("|sid=").append(show(sessionId)).append("|tid=").append(show(threadId))
                .append("|adv=").append(advisoryErrorCount).append("|active=");
            join(sb, activeTurns);
            sb.append("|settled=");
            join(sb, settledTurns);
            sb.append("|working=").append(bit(working)).append("|pb=").append(playback.size()).append(':')
                .append(playbackBytes).append(':').append(audibleFrames).append("|pbids=");
            boolean first = true;
            for (Chunk c : playback) {
                if (!first) sb.append(',');
                first = false;
                sb.append(show(c.responseId)).append(c.audible ? '!' : '.').append(c.pcm.length);
            }
            sb.append("|wait=").append(waiting.size()).append(':').append(waitingBytes).append(':')
                .append(waitingTextBytes).append(':').append(bit(waitingAudio)).append("|waiting=");
            first = true;
            for (Held h : waiting) {
                if (!first) sb.append(',');
                first = false;
                if (h.pcm != null) {
                    sb.append("a:").append(show(h.responseId)).append(':').append(h.pcm.size());
                } else {
                    sb.append(h.done ? "D:" : "d:").append(show(h.responseId)).append(':').append(h.text).append(':');
                    for (int i = 0; i < h.providers.size(); i++) {
                        if (i > 0) sb.append('+');
                        sb.append(h.providers.get(i));
                    }
                }
            }
            sb.append("|recv=").append(bit(receivedAudio)).append("|gate=").append(bit(gate.fenced)).append(',')
                .append(show(gate.item)).append(',').append(bit(gate.confirmed)).append(',')
                .append(bit(gate.blocked)).append(',').append(bit(gate.turnFresh)).append(',')
                .append(show(gate.openResponse)).append(',').append(bit(gate.wordsFenced)).append("|ids=");
            first = true;
            for (Map.Entry<String, Integer> e : gate.ids.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(e.getKey()).append(':').append(e.getValue());
            }
            sb.append("|wids=");
            for (int i = 0; i < gate.wordsIds.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(gate.wordsIds.get(i));
            }
            StringBuilder all = new StringBuilder();
            for (int i = 0; i < log.size(); i++) {
                if (i > 0) all.append('\n');
                all.append(log.get(i));
            }
            sb.append("|flushes=").append(flushes).append("|events=").append(log.size()).append("|evhash=")
                .append(sha256Hex(all.toString().getBytes(StandardCharsets.UTF_8)).substring(0, 16));
            return sb.toString();
        }
    }

    private static void join(StringBuilder sb, Map<String, String> map) {
        boolean first = true;
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(e.getKey()).append(':').append(e.getValue());
        }
    }

    static String sha256Hex(byte[] data) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte x : d) sb.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Marks the remote end, as the Python's drain does first; for tests that bypass the receive loop. */
    void markRemoteEnded() {
        synchronized (lock) {
            remoteEnded = true;
        }
    }

    boolean isReady() {
        synchronized (lock) {
            return ready;
        }
    }

    // ---------------------------------------------------------------- workers

    private static void sleepSeconds(double seconds) throws InterruptedException {
        if (seconds <= 0) {
            if (Thread.interrupted()) throw new InterruptedException();
            return;
        }
        long nanos = (long) (seconds * 1e9);
        Thread.sleep(nanos / 1000000L, (int) (nanos % 1000000L));
    }

    /** A queued input frame lost admission before encryption. */
    private static final class InputGated extends RuntimeException {
        InputGated() {
            super("input gated", null, false, false);
        }
    }

    /** Sends one event as an NDJSON line. For microphone input, returns when it got the send lock. */
    private double sendEvent(Map<String, Object> event) throws IOException {
        byte[] data = (Json.compact(event) + "\n").getBytes(StandardCharsets.UTF_8);
        Object type = event.get("type");
        if (!"input_audio_buffer.append".equals(type) && !"input_audio_buffer.commit".equals(type)) {
            stream.sendBody(data, null);
            return Double.NaN;
        }
        final int epoch;
        synchronized (lock) {
            epoch = micEpoch;
        }
        final double[] admitted = {Double.NaN};
        stream.sendBody(data, new NoiseSession.SendCheck() {
            @Override
            public void check() {
                synchronized (lock) {
                    if (gated() || epoch != micEpoch) throw new InputGated();
                    admitted[0] = now();   // under the send lock, before encryption
                }
            }
        });
        return admitted[0];
    }

    /** The admission records, in the Python's key order. */
    Map<String, Object> startEvent() {
        Map<String, Object> start = Json.object();
        start.put("type", "hatch.voice.call.start");
        start.put("call_id", callId);
        start.put("device_id", deviceId);
        start.put("call_media_type", "audio");
        start.put("proactive_greeting_enabled", Boolean.FALSE);
        // No device class: Muse's wearable class drops speech it takes as not addressed to it.
        if (threadId != null && !threadId.isEmpty()) start.put("thread_id", threadId);
        if (!options.screen) start.put("screen", Boolean.FALSE);   // never true: a caller with a screen leaves it out
        return start;
    }

    static Map<String, Object> endCallStopOffer() {
        Map<String, Object> offer = Json.object();
        offer.put("type", "hatch.voice.capability.offer");
        offer.put("end_call_stop", Long.valueOf(1));
        return offer;
    }

    private void startCall() throws IOException, InterruptedException {
        List<Envelope.Header> headers = new ArrayList<Envelope.Header>();
        headers.add(new Envelope.Header("Content-Type", "application/x-ndjson; charset=utf-8"));
        // urlencode({"call_id": ...}): a UUID needs no escaping.
        NoiseSession.StreamingRequest s = session.streamRequest("POST", "/voice/realtime?call_id=" + callId, headers);
        Map<String, Object> start;
        synchronized (lock) {
            stream = s;
            start = startEvent();
            // Even an ambiguous send or a rejected readiness record may have made
            // admission side effects; cleanup uses our own call id, never the peer's.
            admissionSent = true;
        }
        sendEvent(start);
        // This client ends the call on a session_control stop (drain, then
        // end-call), so Muse may end a call that way when the caller says
        // goodbye. A VM that doesn't know the key ignores the offer.
        sendEvent(endCallStopOffer());
        s.waitResponse();
    }

    private void receiveLoop() throws IOException, InterruptedException {
        startCall();
        ByteArrayOutputStream pending = new ByteArrayOutputStream();
        while (true) {
            byte[] chunk = stream.read();
            if (chunk == null) break;
            int offset = 0;
            while (offset < chunk.length) {
                int newline = -1;
                for (int i = offset; i < chunk.length; i++) {
                    if (chunk[i] == '\n') {
                        newline = i;
                        break;
                    }
                }
                int end = newline < 0 ? chunk.length : newline + 1;
                if (pending.size() + end - offset > MAX_LINE_BYTES) throw Fault.value("NDJSON line too large");
                pending.write(chunk, offset, end - offset);
                offset = end;
                if (newline >= 0) {
                    byte[] line = pending.toByteArray();
                    pending.reset();
                    Map<String, Object> record = parseRecord(line);
                    if (record != null && handleEvent(record)) {
                        drainPlayback();
                        synchronized (lock) {
                            reason = "remote_stop";
                        }
                        return;
                    }
                }
            }
        }
        if (pending.size() > 0) throw Fault.value("response ended within an NDJSON record");
        synchronized (lock) {
            if (!ready) throw Fault.connection("voice response ended before readiness");
        }
        drainPlayback();
        synchronized (lock) {
            reason = "remote_end";
        }
    }

    /** One NDJSON line: null for a blank line, else the object; anything else is a protocol error. */
    static Map<String, Object> parseRecord(byte[] line) {
        boolean blank = true;
        for (byte b : line) {
            if (b != ' ' && b != '\t' && b != '\n' && b != '\r' && b != 0x0b && b != 0x0c) blank = false;
        }
        if (blank) return null;
        Object value;
        try {
            value = Json.parse(line);
        } catch (Json.ParseException e) {
            throw Fault.value("invalid NDJSON record");
        }
        Map<String, Object> record = Json.asObject(value);
        if (record == null) throw Fault.value("NDJSON record must be an object");
        return record;
    }

    private void drainPlayback() throws InterruptedException {
        double deadline;
        synchronized (lock) {
            remoteEnded = true;
            // Keep final speech, but a stalled sink cannot postpone hangup forever.
            deadline = Math.max(now(), outputUntil) + (double) MAX_PLAYBACK_BYTES / (SAMPLE_RATE * 2) + SETTLE_SECONDS;
        }
        while (true) {
            synchronized (lock) {
                double t = now();
                if (t >= deadline || !(!playback.isEmpty() || t < Math.max(playingUntil, outputUntil))) break;
            }
            sleepSeconds(FRAME_SECONDS);
        }
    }

    private void inputLoop(AudioSource source) throws Exception {
        synchronized (lock) {
            while (!ready) lock.wait();
        }
        double lastSpeech = 0.0;
        double nextSend = now();
        boolean eof = false;
        while (true) {
            byte[] pcm = null;
            if (stopped) throw new InterruptedException();
            if (!eof) {
                try {
                    pcm = source.nextFrame();
                } catch (InterruptedException e) {
                    throw e;
                } catch (Exception e) {
                    if (stopped) throw new InterruptedException();
                    throw new SinkFailure(e);
                }
                if (stopped) throw new InterruptedException();   // the call is over: this frame goes nowhere
                if (pcm == null) eof = true;
            }
            if (eof) {
                // Automatic endpointing needs a continuing quiet microphone.
                pcm = new byte[FRAME_BYTES];
            }
            if (pcm.length == 0 || pcm.length > FRAME_BYTES || pcm.length % 2 != 0) {
                throw Fault.value("input must contain 1\u2013960 PCM16LE samples per frame");
            }
            long position;
            int epoch;
            boolean belowThreshold, muted;
            double rms;
            synchronized (lock) {
                position = sourceBytes;   // in the capture, whether sent or dropped
                sourceBytes += eof ? 0 : pcm.length;
                if (!eof && gated()) continue;   // live capture is discarded while gated, never replayed
            }
            while (true) {
                synchronized (lock) {
                    if (!gated()) break;
                }
                sleepSeconds(FRAME_SECONDS);
            }
            synchronized (lock) {
                epoch = micEpoch;
                double t = now();
                rms = pcmRms(pcm, 0, pcm.length);
                if (rms > dbgMic) dbgMic = rms; if (rms >= Math.max(300, options.micThreshold)) { activity = lastSpeech = t; dbgLoud++; }
                belowThreshold = rms < options.micThreshold;
                muted = eof || (belowThreshold && t - lastSpeech > 0.4);
            }
            if (muted) {
                // Provider VAD owns turn boundaries; filtered frames become zeros, not missing audio.
                pcm = new byte[pcm.length];
            }
            if (eof) sleepSeconds(Math.max(0, nextSend - now()));
            else if (Thread.interrupted()) throw new InterruptedException();
            boolean skip = false;
            synchronized (lock) {
                // A hold/playback cycle during pacing invalidates this frame even if the gate reopened.
                if (epoch != micEpoch) skip = true;
                else if (gated() && !eof) skip = true;
            }
            if (skip) continue;
            while (true) {
                synchronized (lock) {
                    if (!gated()) break;
                }
                sleepSeconds(FRAME_SECONDS);
            }
            Map<String, Object> append = Json.object();
            append.put("type", "input_audio_buffer.append");
            append.put("audio", Base64.getEncoder().encodeToString(pcm));
            append.put("send_timestamp_ms", Long.valueOf(wallClock.millis()));
            double started;
            try {
                started = sendEvent(append);
            } catch (InputGated e) {
                continue;   // never replay a frame invalidated while it waited for the wire
            }
            synchronized (lock) {
                if (quietCounting && (eof || position >= options.speechAfterBytes)) {
                    if (!muted && rms >= 300) quietCounting = false;
                    else quietLeft -= pcm.length;
                }
            }
            double duration = (double) pcm.length / (SAMPLE_RATE * 2);
            double sent = now();
            if (!eof) {
                // Live capture isn't paced; quiet frames after it start one frame after its last send.
                nextSend = sent + duration;
            } else {
                nextSend = nextSlot(nextSend, started, sent, duration);
            }
        }
    }

    private void playLoop() throws InterruptedException {
        while (true) {
            double wait;
            if (stopped) throw new InterruptedException();
            Chunk chunk;
            int flushes;
            AudioSink sink;
            synchronized (lock) {
                chunk = playback.peek();
                if (chunk == null) nextWrite = 0.0;   // the next write starts the clock again
                flushes = flushCount;
                sink = output;
            }
            if (chunk != null) {
                // Outside the lock (the Python writes inside its loop's single thread): a sink that
                // blocks must not stall event handling, barge-in or hang-up. The chunk stays queued
                // meanwhile, so the microphone gate sees it exactly as before.
                try {
                    sink.write(chunk.pcm, chunk.responseId);
                } catch (InterruptedException e) {
                    throw e;
                } catch (Exception e) {
                    if (stopped) throw new InterruptedException();
                    throw new SinkFailure(e);
                }
            }
            synchronized (lock) {
                if (chunk == null) {
                    wait = 0.01;
                } else if (stopped || flushes != flushCount || playback.peek() != chunk) {
                    // Flushed (barge-in, hang-up) while it was being written: drop what just went in.
                    try {
                        sink.flush();
                    } catch (Throwable e) {
                        // could not flush voice playback
                    }
                    wait = 0;
                } else {
                    playback.poll();
                    playbackBytes -= chunk.pcm.length;
                    if (chunk.audible) audibleFrames--;
                    double duration = (double) chunk.pcm.length / (SAMPLE_RATE * 2);
                    double t = now();
                    outputUntil = Math.max(outputUntil, t) + duration;
                    if (chunk.audible) {
                        playingUntil = outputUntil + SETTLE_SECONDS;
                        activity = t;
                    }
                    // Keep to a schedule while audio keeps coming: sleeps that wake late
                    // don't add up, and playback falls at most 0.2 s behind.
                    nextWrite = Math.max((nextWrite != 0.0 ? nextWrite : t) + duration, t - 0.2);
                    wait = Math.max(0.0, nextWrite - t);
                }
            }
            sleepSeconds(wait);
        }
    }

    private void watchdogLoop() throws InterruptedException {
        while (true) {
            synchronized (lock) {
                double t = now();
                if (t - startedMono >= options.overallTimeout) {
                    reason = "overall_timeout";
                    return;
                }
                if (!ready && t >= readyDeadline) throw Fault.timeout("voice readiness timed out");
                if (ready && t - dbgAt >= 2) { dbgAt = t; System.out.println("MuseIdle: quiet " + Math.round((t - lastActivity()) * 10) / 10.0 + " s, open turns " + activeTurns.size() + ", mic max " + Math.round(dbgMic) + ", loud frames " + dbgLoud + ", server heard speech " + dbgVad + ", playing for " + Math.round(Math.max(0, playingUntil - t) * 10) / 10.0); dbgMic = 0; dbgLoud = 0; dbgVad = 0; }
                if (ready && activeTurns.isEmpty() && t - lastActivity() >= options.idleTimeout) {
                    reason = "idle_timeout";
                    return;
                }
                if (quietCounting && quietLeft <= 0) {
                    reason = "no_speech";
                    return;
                }
            }
            sleepSeconds(Math.min(0.1, Math.min(options.idleTimeout, options.overallTimeout)));
        }
    }

    // ---------------------------------------------------------------- public control

    /**
     * Interrupts Muse's reply: discards queued audio, fences the interrupted
     * provider audio until a new caller turn, and best-effort cancels the open
     * response. Safe from any thread, including listener callbacks.
     */
    public void bargeIn() {
        final String id;
        boolean ended;
        RuntimeException error = null;
        synchronized (lock) {
            id = gate.openResponse;
            gate.interrupt(null);
            try {
                applyReplyFlush();
            } catch (RuntimeException e) {
                error = e;
            }
            ended = remoteEnded;
        }
        if (id != null && !ended && stream != null) {
            Thread cancel = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Map<String, Object> event = Json.object();
                        event.put("type", "response.cancel");
                        event.put("response_id", id);
                        sendEvent(event);
                    } catch (IOException e) {
                        // could not cancel the interrupted response
                    } catch (RuntimeException e) {
                        // same
                    }
                }
            }, "muse-voice-cancel");
            cancel.setDaemon(true);
            cancel.start();
            if (!Thread.holdsLock(lock)) {
                try {
                    cancel.join(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        if (error != null) {
            // While run() waits, the call ends with this failure; afterwards the caller owns it.
            boolean handed;
            synchronized (doneLock) {
                handed = running && !anyDone;
                if (handed) workerDone(error);
            }
            if (!handed) throw error;
        }
    }

    /** Ends the call from this side: run() cleans up (end-call) and returns "local_end". Safe from any thread. */
    public void end() {
        synchronized (doneLock) {
            cancelRequested = true;
            doneLock.notifyAll();
        }
    }

    private void workerDone(Throwable error) {
        synchronized (doneLock) {
            anyDone = true;
            if (error != null && firstError == null) firstError = error;
            doneLock.notifyAll();
        }
    }

    private interface Body {
        void run() throws Exception;
    }

    private Thread worker(String name, final Body body) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    body.run();
                    workerDone(null);
                } catch (InterruptedException e) {
                    // cancelled at shutdown
                } catch (Throwable e) {
                    workerDone(e);
                }
            }
        }, name);
        t.setDaemon(true);
        return t;
    }

    /**
     * Runs the call until the remote stops or ends it, a deadline passes, or
     * {@link #end()} is called; then always ends the call on the server
     * (POST /voice/end-call) and closes the media stream. Blocks; call it on
     * a thread of its own. Returns the termination reason: "remote_stop",
     * "remote_end", "idle_timeout", "overall_timeout", "no_speech" or
     * "local_end". Does not close the Noise session.
     */
    public String run(final AudioSource source, AudioSink sink) throws VoiceException {
        synchronized (lock) {
            if (used) throw new IllegalStateException("a VoiceCall can only run once");
            used = true;
            output = sink;
            startedMono = now();
            readyDeadline = startedMono + Math.min(options.readyTimeout, options.overallTimeout);
        }
        List<Thread> workers = new ArrayList<Thread>();
        workers.add(worker("muse-voice-receive", new Body() {
            @Override
            public void run() throws Exception {
                receiveLoop();
            }
        }));
        workers.add(worker("muse-voice-input", new Body() {
            @Override
            public void run() throws Exception {
                inputLoop(source);
            }
        }));
        workers.add(worker("muse-voice-play", new Body() {
            @Override
            public void run() throws Exception {
                playLoop();
            }
        }));
        workers.add(worker("muse-voice-watchdog", new Body() {
            @Override
            public void run() throws Exception {
                watchdogLoop();
            }
        }));
        Throwable error = null;
        boolean interrupted = false;
        boolean local = false;
        synchronized (doneLock) {
            running = true;
        }
        for (Thread t : workers) t.start();
        synchronized (doneLock) {
            while (!anyDone && !cancelRequested) {
                try {
                    doneLock.wait();
                } catch (InterruptedException e) {
                    interrupted = true;
                    cancelRequested = true;
                }
            }
            // Prefer a real failure when EOF and another worker finish together.
            error = firstError;
            local = !anyDone;
            running = false;
        }
        String result;
        synchronized (lock) {
            if (local && reason.isEmpty()) reason = "local_end";
            result = reason.isEmpty() ? "remote_end" : reason;
            remoteEnded = true;   // invalidate queued input before shutdown
        }
        // Shutdown: stop the workers, flush playback, end the call remotely.
        stopped = true;
        for (Thread t : workers) t.interrupt();
        // A worker inside the app's nextFrame()/write() may not react to the interrupt. It is not
        // waited for long, least of all on a requested hang-up: it stops by itself when that returns.
        long joinDeadline = System.nanoTime() + (long) (Math.min(local ? 0.1 : 1.0, options.cleanupTimeout) * 1e9);
        boolean stuck = false;
        for (Thread t : workers) {
            long ms = Math.max(1, (joinDeadline - System.nanoTime()) / 1000000L);
            try {
                t.join(ms);
            } catch (InterruptedException e) {
                interrupted = true;
            }
            if (t.isAlive()) stuck = true;
        }
        Throwable cleanupFailure = null;
        try {
            try {
                synchronized (lock) {
                    flush();
                }
            } catch (RuntimeException e) {
                // could not flush voice playback
            } finally {
                cleanup(local);
            }
        } catch (Throwable e) {
            cleanupFailure = e;
            synchronized (lock) {
                cleanupError = e;
            }
        }
        workersAbandoned = stuck;
        if (interrupted) Thread.currentThread().interrupt();
        if (error != null) throw translate(error, false);
        // A requested hang-up always returns: end-call was sent; see endCallAcknowledged() and cleanupError().
        if (cleanupFailure != null && !local) throw translate(cleanupFailure, true);
        return result;
    }

    /** The failure of cleanup, if any, when run() reported an earlier error instead. */
    public Throwable cleanupError() {
        synchronized (lock) {
            return cleanupError;
        }
    }

    private static VoiceException translate(Throwable e, boolean duringCleanup) {
        if (e instanceof NoiseSession.HttpStatusException) {
            int status = ((NoiseSession.HttpStatusException) e).status;
            return new VoiceException(VoiceException.Kind.CALL_REFUSED, e.getMessage(), status, e);
        }
        if (e instanceof Fault) {
            Fault f = (Fault) e;
            if (duringCleanup && f.getMessage().equals("voice end-call was not acknowledged")) {
                return new VoiceException(VoiceException.Kind.END_CALL_FAILED, f.getMessage(), 0, e);
            }
            VoiceException.Kind kind = f.pyType.equals("ValueError") ? VoiceException.Kind.PROTOCOL
                : f.pyType.equals("TimeoutError") ? VoiceException.Kind.TIMEOUT : VoiceException.Kind.CONNECTION;
            return new VoiceException(kind, f.getMessage(), 0, e);
        }
        if (e instanceof SinkFailure) {
            Throwable cause = e.getCause();
            return new VoiceException(VoiceException.Kind.LOCAL, String.valueOf(cause), 0, cause);
        }
        if (e instanceof IOException || e instanceof TimeoutException) {
            return new VoiceException(duringCleanup ? VoiceException.Kind.END_CALL_FAILED
                : VoiceException.Kind.CONNECTION, String.valueOf(e.getMessage()), 0, e);
        }
        if (e instanceof Json.ParseException || e instanceof com.musenative.noise.ProtoException
            || e instanceof com.musenative.noise.NoiseProtocolException) {
            return new VoiceException(VoiceException.Kind.PROTOCOL, String.valueOf(e.getMessage()), 0, e);
        }
        return new VoiceException(VoiceException.Kind.LOCAL, String.valueOf(e), 0, e);
    }

    static String isoMillis(long millis) {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date(millis)) + "+00:00";
    }

    /** The /voice/end-call body: json.dumps(body) with Python's default separators. */
    byte[] endCallBody(long endedMillis) {
        Map<String, Object> body = Json.object();
        body.put("call_id", callId);
        body.put("call_started_at", isoMillis(startedAtMillis));
        body.put("call_ended_at", isoMillis(endedMillis));
        if (threadId != null && !threadId.isEmpty()) body.put("thread_id", threadId);
        return Json.spaced(body).getBytes(StandardCharsets.UTF_8);
    }

    private void cleanup(boolean local) throws Exception {
        final NoiseSession.StreamingRequest s;
        boolean admitted;
        synchronized (lock) {
            s = stream;
            admitted = admissionSent;
        }
        long deadline = System.nanoTime() + (long) (options.cleanupTimeout * 1e9);
        double ackTimeout = local ? Math.min(options.cleanupTimeout, options.localEndAckTimeout) : options.cleanupTimeout;
        Exception drainError = null;
        try {
            try {
                if (admitted) {
                    byte[] body;
                    synchronized (lock) {
                        body = endCallBody(Math.max(wallClock.millis(), startedAtMillis + 1));
                    }
                    List<Envelope.Header> headers = new ArrayList<Envelope.Header>();
                    headers.add(new Envelope.Header("Content-Type", "application/json"));
                    NoiseSession.Response result = session.request("POST", "/voice/end-call", body, headers,
                        Math.max(1, (long) (ackTimeout * 1000)));
                    Map<String, Object> response = null;
                    if (result.body.length > 0) {
                        try {
                            response = Json.asObject(Json.parse(result.body));
                        } catch (Json.ParseException e) {
                            response = null;
                        }
                    }
                    Map<String, Object> inner = response == null ? null : Json.asObject(response.get("result"));
                    if (!result.ok() || response == null || !Boolean.TRUE.equals(response.get("ok"))
                        || inner == null || !Boolean.TRUE.equals(inner.get("ok"))) {
                        throw Fault.connection("voice end-call was not acknowledged");
                    }
                    synchronized (lock) {
                        endCallAcknowledged = true;
                    }
                }
                if (s != null) {
                    s.halfClose();
                    if (local) {
                        deadline = Math.min(deadline, System.nanoTime() + (long) (options.localEndDrainTimeout * 1e9));
                    }
                    while (s.read(deadline) != null) {
                        // discard the rest of the media stream
                    }
                }
            } finally {
                try {
                    synchronized (lock) {
                        flush();
                    }
                } catch (RuntimeException e) {
                    // could not flush voice playback
                }
            }
        } catch (Exception e) {
            boolean acknowledged;
            synchronized (lock) {
                acknowledged = endCallAcknowledged;
                if (acknowledged) mediaDrainIncomplete = true;
            }
            if (!acknowledged) throw e;
            // The application has ended the call. A delayed media EOF must not
            // undo that ACK if the residual stream can be reset within a bound.
            drainError = e;
        } finally {
            if (s != null) {
                final Exception[] closeError = new Exception[1];
                Thread closer = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            s.close();
                        } catch (Exception e) {
                            closeError[0] = e;
                        }
                    }
                }, "muse-voice-close");
                closer.setDaemon(true);
                closer.start();
                closer.join(local ? 300 : 1000);
                if (drainError != null && (closer.isAlive() || closeError[0] != null)) {
                    throw closeError[0] != null ? closeError[0] : new TimeoutException("voice stream close timed out");
                }
            }
        }
    }
}
