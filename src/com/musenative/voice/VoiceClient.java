package com.musenative.voice;

import com.musenative.noise.NoiseSession;
import com.musenative.noise.WebSocketClient;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Places one realtime voice call at a time from an already paired device:
 * VM lookup, Noise transport, the call, end-call. This is the flow of
 * `musegadget voice-call --live` (linux/src/musegadget/cli.py cmd_voice_call),
 * with the VM chosen as the long-running service chooses it (service.select_vm).
 *
 * <pre>
 *   VoiceClient client = new VoiceClient(credentials);
 *   client.prepare();                                                // optional, any time: connect ahead of the call
 *   // on a worker thread:
 *   String reason = client.call(micSource, speakerSink, listener);   // blocks until the call is over
 *   // from any thread:
 *   client.bargeIn();   // interrupt Muse's reply
 *   client.end();       // hang up; call() returns "local_end"
 *   client.close();     // drop the prepared connection
 * </pre>
 *
 * <p>Not in the Python: the prepared ("warm") session. Its voice-call command
 * opens one Noise session per call and closes it after. Here {@link #prepare()}
 * opens the session ahead of the call, and a session whose call ended cleanly
 * is kept for the next one. Opening a session sends nothing about a call: the
 * call starts with POST /voice/realtime, which only {@link #call} sends.
 */
public final class VoiceClient {
    public static final class Options {
        /** Connection app identity in the Noise upgrade query: "hatch-web" or a positive int64. */
        public String appId = "hatch-web";
        /** User-Agent for the VM lookup and the upgrade. (The Python sends "musegadget/<version> (...) Python/x".) */
        public String userAgent = "musenative/0.1 (Android)";
        /** Per-call settings. */
        public VoiceCall.Options call = new VoiceCall.Options();
        /** Keep the session of a call that ended cleanly for the next call. False: one session per call, as the Python. */
        public boolean reuseSession = true;
        /**
         * A call on a prepared session that the server has not admitted after this many seconds is
         * abandoned and placed again on a fresh connection (once). Nothing was heard or played by then.
         */
        public double warmReadyTimeout = 6;
        /** A prepared session whose peer sends nothing (not even a pong) this long after the call started is dead. */
        public double warmProbeTimeout = 2;
        /** A prepared session that has heard nothing from its peer for this long is not used (pings go every 20 s). */
        public double warmSilenceLimit = 65;
        /** How long a VM lookup answer (VM id and its bearer) is reused for new connections. It names no expiry itself. */
        public double vmCacheSeconds = 600;
        /**
         * When the edge cannot reach the VM (upgrade 502/503/504: suspended, say), ask the API to wake it
         * (as the Python service does, at most every 30 s) and keep trying to connect for this long. 0: never wake.
         */
        public double wakeWaitSeconds = 20;
        /** Pause between connection attempts while a woken VM resumes. */
        public double wakeRetrySeconds = 2;
    }

    /** The network, replaceable by the loopback test. */
    interface Backend {
        MuseApi.FetchResult fetchVms(String accessToken, String apiRoot, String userAgent);

        NoiseSession.Wire connect(String noiseHost, String resource, Map<String, String> headers, int timeoutMillis)
            throws IOException;

        int wakeVm(String accessToken, String vmId, String apiRoot, String userAgent);
    }

    private static final Backend REAL = new Backend() {
        @Override
        public MuseApi.FetchResult fetchVms(String accessToken, String apiRoot, String userAgent) {
            return MuseApi.fetchVms(accessToken, apiRoot, userAgent);
        }

        @Override
        public NoiseSession.Wire connect(String noiseHost, String resource, Map<String, String> headers,
                                         int timeoutMillis) throws IOException {
            WebSocketClient ws = WebSocketClient.connectTls(noiseHost, 443, resource, headers, timeoutMillis);
            ws.startKeepalive(NoiseSession.PING_INTERVAL_S * 1000, NoiseSession.PING_INTERVAL_S * 1000);
            return ws;
        }

        @Override
        public int wakeVm(String accessToken, String vmId, String apiRoot, String userAgent) {
            return MuseApi.wakeVm(accessToken, vmId, apiRoot, userAgent);
        }
    };

    private static final long WAKE_INTERVAL_NANOS = 30L * 1000000000L;   // service.WAKE_INTERVAL_S

    /** A VM lookup answer kept for reconnects. */
    private static final class CachedVm {
        String accessToken, root, preferred, vmId, vmAuthToken;
        long atNanos;
    }

    /** An open session and what opening it took. */
    private static final class Connected {
        NoiseSession session;
        long lookupMs, connectMs, noiseMs;
        boolean warm;
    }

    private final Credentials credentials;
    private final Options options;
    private final Backend backend;
    /** Serializes connecting: a call that starts while prepare() is connecting takes that connection. */
    private final Object connectLock = new Object();
    private final Object lock = new Object();
    private boolean busy;
    private boolean endRequested;
    private VoiceCall current;
    private VoiceCall last;
    private NoiseSession warm;
    private int closeGeneration;
    private CachedVm cachedVm;
    private long lastWakeNanos;
    private boolean everWoke;
    private long[] callStages = new long[3];
    private VoiceCall timedCall;
    private long[] prepareStages = new long[3];

    public VoiceClient(Credentials credentials) {
        this(credentials, new Options(), REAL);
    }

    public VoiceClient(Credentials credentials, Options options) {
        this(credentials, options, REAL);
    }

    VoiceClient(Credentials credentials, Options options, Backend backend) {
        this.credentials = credentials;
        this.options = options;
        this.backend = backend;
    }

    private static boolean validNodeId(String id) {
        if (id == null) return false;
        int dash = id.indexOf('-');
        if (dash < 1 || id.length() != dash + 7) return false;
        for (int i = 0; i < dash; i++) {
            char c = id.charAt(i);
            if (c < 'a' || c > 'z') return false;
        }
        for (int i = dash + 1; i < id.length(); i++) {
            char c = id.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    /** The paired node id, after the checks every connection starts with. */
    private String checkPaired() throws VoiceException {
        String token = credentials.getAccessToken();
        String nodeId = credentials.getNodeId();
        if (token == null || token.isEmpty() || !credentials.isCurrent()) {
            throw new VoiceException(VoiceException.Kind.NOT_PAIRED, "not paired");
        }
        if (!validNodeId(nodeId)) {
            throw new VoiceException(VoiceException.Kind.NOT_PAIRED, "the pairing names no node id; pair again");
        }
        NoiseSession.validateAppId(options.appId);
        return nodeId;
    }

    // ---------------------------------------------------------------- connecting

    private static boolean same(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private static long millisSince(long startNanos) {
        return Math.max(0, (System.nanoTime() - startNanos) / 1000000L);
    }

    /** fetch_vms within its limit, then service.select_vm. The answer is kept for reconnects. */
    private CachedVm lookup(final String token, final String root) throws VoiceException {
        final MuseApi.FetchResult[] fetched = new MuseApi.FetchResult[1];
        // The whole lookup within its limit, not just each socket operation.
        Thread lookup = new Thread(new Runnable() {
            @Override
            public void run() {
                fetched[0] = backend.fetchVms(token, root, options.userAgent);
            }
        }, "muse-vm-lookup");
        lookup.setDaemon(true);
        lookup.start();
        try {
            lookup.join(MuseApi.FETCH_TIMEOUT_S * 1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new VoiceException(VoiceException.Kind.LOOKUP_FAILED, "VM lookup interrupted");
        }
        MuseApi.FetchResult result = fetched[0];
        if (result == null) throw new VoiceException(VoiceException.Kind.LOOKUP_FAILED, "VM lookup timed out");
        if (result.status == 401) {
            throw new VoiceException(VoiceException.Kind.AUTH_REJECTED,
                "VM lookup failed; refresh the paired device credentials", 401, null);
        }
        if (result.status != 200) {
            throw new VoiceException(VoiceException.Kind.LOOKUP_FAILED, "VM lookup failed",
                Math.max(result.status, 0), null);
        }
        String preferred = credentials.getPreferredVmId();
        MuseApi.Vm vm = MuseApi.selectVm(result.vms, preferred);
        String vmId = vm == null ? "" : MuseApi.vmSessionId(vm);
        if (vmId.isEmpty()) throw new VoiceException(VoiceException.Kind.NO_VM, "no leased VM to call");
        CachedVm c = new CachedVm();
        c.accessToken = token;
        c.root = root;
        c.preferred = preferred;
        c.vmId = vmId;
        c.vmAuthToken = vm.vmAuthToken;
        c.atNanos = System.nanoTime();
        synchronized (lock) {
            cachedVm = c;
        }
        return c;
    }

    private NoiseSession.OwnerGuard guard() {
        return new NoiseSession.OwnerGuard() {
            @Override
            public boolean owned() {
                return credentials.isCurrent();
            }
        };
    }

    /** One upgrade and Noise handshake. */
    private void connectOnce(CachedVm vm, long deadlineNanos, Connected into) throws VoiceException {
        NoiseSession.OwnerGuard guard = guard();
        if (!guard.owned()) {
            throw new VoiceException(VoiceException.Kind.NOT_PAIRED,
                "this session's pairing is gone; its bearer isn't sent");
        }
        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("Authorization", "Bearer " + vm.vmAuthToken);
        headers.put("User-Agent", options.userAgent);
        long started = System.nanoTime();
        NoiseSession.Wire wire;
        try {
            wire = backend.connect(MuseApi.noiseHost(credentials.getNoiseHost()),
                NoiseSession.noiseResource(vm.vmId, options.appId), headers, NoiseSession.HANDSHAKE_TIMEOUT_S * 1000);
        } catch (WebSocketClient.UpgradeException e) {
            VoiceException.Kind kind = e.status == 401 ? VoiceException.Kind.AUTH_REJECTED
                : e.status == 403 ? VoiceException.Kind.FORBIDDEN
                : (e.status == 502 || e.status == 503 || e.status == 504) ? VoiceException.Kind.VM_UNREACHABLE
                : VoiceException.Kind.CONNECT_FAILED;
            throw new VoiceException(kind, e.getMessage(), e.status, e);
        } catch (IOException e) {
            throw new VoiceException(VoiceException.Kind.CONNECT_FAILED, String.valueOf(e.getMessage()), 0, e);
        }
        into.connectMs += millisSince(started);
        started = System.nanoTime();
        try {
            long left = (deadlineNanos - System.nanoTime()) / 1000000L;
            into.session = NoiseSession.open(wire, guard, (int) Math.max(1, left));
        } catch (IOException e) {
            throw new VoiceException(VoiceException.Kind.CONNECT_FAILED, String.valueOf(e.getMessage()), 0, e);
        }
        into.noiseMs += millisSince(started);
    }

    /** Whether to stop connecting: the call was hung up, or close() was called during prepare(). */
    private boolean abandoned(boolean forCall, int generation) {
        synchronized (lock) {
            return forCall ? endRequested : generation != closeGeneration;
        }
    }

    /** Connects; a VM the edge cannot reach is asked to wake and tried again while it resumes. */
    private void connectWaking(CachedVm vm, long deadlineNanos, Connected into, boolean forCall, int generation)
        throws VoiceException {
        long wakeUntil = 0;
        while (true) {
            try {
                connectOnce(vm, deadlineNanos, into);
                return;
            } catch (VoiceException e) {
                if (e.kind != VoiceException.Kind.VM_UNREACHABLE || options.wakeWaitSeconds <= 0) throw e;
                long now = System.nanoTime();
                if (wakeUntil == 0) {
                    wakeUntil = now + (long) (options.wakeWaitSeconds * 1e9);
                    boolean ask;
                    synchronized (lock) {
                        ask = !everWoke || now - lastWakeNanos >= WAKE_INTERVAL_NANOS;
                        if (ask) {
                            everWoke = true;
                            lastWakeNanos = now;
                        }
                    }
                    // Its answer decides nothing: only a connection shows the VM is up.
                    if (ask) backend.wakeVm(vm.accessToken, vm.vmId, vm.root, options.userAgent);
                }
                long pause = (long) (options.wakeRetrySeconds * 1e9);
                now = System.nanoTime();
                if (now + pause >= Math.min(wakeUntil, deadlineNanos)) throw e;
                synchronized (lock) {
                    long until = now + pause;
                    while (!abandoned(forCall, generation)) {
                        long ms = (until - System.nanoTime()) / 1000000L;
                        if (ms <= 0) break;
                        try {
                            lock.wait(ms);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw e;
                        }
                    }
                }
                if (abandoned(forCall, generation)) throw e;
            }
        }
    }

    /** A new session: VM from the kept lookup answer or a new lookup, then connect. Null when abandoned. */
    private Connected openFresh(boolean forCall, int generation) throws VoiceException {
        checkPaired();
        String token = credentials.getAccessToken();
        String root = MuseApi.apiRoot(credentials.getApiUrlV2());
        Connected c = new Connected();
        CachedVm vm;
        synchronized (lock) {
            vm = cachedVm;
            if (vm != null && (!same(vm.accessToken, token) || !same(vm.root, root)
                || !same(vm.preferred, credentials.getPreferredVmId())
                || System.nanoTime() - vm.atNanos > (long) (options.vmCacheSeconds * 1e9))) {
                vm = cachedVm = null;
            }
        }
        boolean cached = vm != null;
        if (!cached) {
            long started = System.nanoTime();
            vm = lookup(token, root);
            c.lookupMs = millisSince(started);
        }
        if (abandoned(forCall, generation)) return null;
        // The upgrade and the handshake within the start's limit.
        long deadline = System.nanoTime() + VoiceCall.TRANSPORT_READY_TIMEOUT_S * 1000000000L;
        try {
            connectWaking(vm, deadline, c, forCall, generation);
        } catch (VoiceException e) {
            if (abandoned(forCall, generation)) return null;
            // A kept answer may be out of date (bearer rotated, VM replaced): ask again, once.
            if (!cached || e.kind == VoiceException.Kind.VM_UNREACHABLE || e.kind == VoiceException.Kind.NOT_PAIRED) {
                throw e;
            }
            synchronized (lock) {
                if (cachedVm == vm) cachedVm = null;
            }
            long started = System.nanoTime();
            vm = lookup(token, root);
            c.lookupMs = millisSince(started);
            if (abandoned(forCall, generation)) return null;
            deadline = System.nanoTime() + VoiceCall.TRANSPORT_READY_TIMEOUT_S * 1000000000L;
            try {
                connectWaking(vm, deadline, c, forCall, generation);
            } catch (VoiceException again) {
                if (abandoned(forCall, generation)) return null;
                throw again;
            }
        }
        return c;
    }

    private boolean healthy(NoiseSession session) {
        return session != null && !session.isClosed() && session.owned()
            && System.nanoTime() - session.lastReceivedNanos() < (long) (options.warmSilenceLimit * 1e9);
    }

    /** Closing does a WebSocket close handshake of up to two seconds: never on the caller's thread. */
    private static void closeLater(final NoiseSession session) {
        if (session == null) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                session.close();
            }
        }, "muse-session-close");
        t.setDaemon(true);
        t.start();
    }

    // ---------------------------------------------------------------- the warm session

    /**
     * Connects ahead of a call: VM lookup (or the kept answer), wake if the
     * VM is unreachable, upgrade, Noise handshake. The session then stays
     * open with the Python's 20 s pings. Blocks; call it off the main thread,
     * at any time and as often as you like: it returns at once while a healthy
     * prepared session exists or a call is in progress. Nothing here starts,
     * replaces or announces a call.
     *
     * @throws VoiceException as {@link #call} would for the same failure; nothing is kept then
     */
    public void prepare() throws VoiceException {
        synchronized (lock) {
            if (busy || healthy(warm)) return;
        }
        synchronized (connectLock) {
            int generation;
            NoiseSession stale = null;
            synchronized (lock) {
                if (busy || healthy(warm)) return;
                stale = warm;
                warm = null;
                generation = closeGeneration;
            }
            closeLater(stale);
            Connected c = openFresh(false, generation);
            if (c == null) return;
            synchronized (lock) {
                if (generation != closeGeneration) {
                    closeLater(c.session);
                    return;
                }
                warm = c.session;
                prepareStages = new long[] {c.lookupMs, c.connectMs, c.noiseMs};
            }
        }
    }

    /**
     * Not in the Python: one small request on the prepared session, so the VM sees its client
     * as active between calls. Returns the HTTP status, or -1 when there is no usable session.
     */
    public int keepAlive() {
        NoiseSession session;
        synchronized (lock) {
            session = healthy(warm) ? warm : null;
        }
        if (session == null) return -1;
        try {
            return session.request("GET", "/api/gadget/me", new byte[0],
                new java.util.ArrayList<com.musenative.noise.Envelope.Header>(), 8000).status;
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * A separate Noise session under another app id (the gadget link uses "musegadget"), for the
     * caller to own and close. Port of link_client's connect: fresh VM lookup, upgrade, handshake.
     */
    public NoiseSession openSession(String appId) throws VoiceException, IOException {
        checkPaired();
        CachedVm vm = lookup(credentials.getAccessToken(), MuseApi.apiRoot(credentials.getApiUrlV2()));
        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("Authorization", "Bearer " + vm.vmAuthToken);
        headers.put("User-Agent", options.userAgent);
        NoiseSession.Wire wire;
        try {
            wire = backend.connect(MuseApi.noiseHost(credentials.getNoiseHost()),
                NoiseSession.noiseResource(vm.vmId, appId), headers, NoiseSession.HANDSHAKE_TIMEOUT_S * 1000);
        } catch (WebSocketClient.UpgradeException e) {
            throw new VoiceException((e.status == 502 || e.status == 503 || e.status == 504)
                ? VoiceException.Kind.VM_UNREACHABLE : VoiceException.Kind.CONNECT_FAILED, e.getMessage(), e.status, e);
        }
        return NoiseSession.open(wire, guard(), NoiseSession.HANDSHAKE_TIMEOUT_S * 1000);
    }

    /** Whether a prepared session is open and looks alive, so the next call starts with just its request. */
    public boolean isPrepared() {
        synchronized (lock) {
            return healthy(warm);
        }
    }

    /**
     * Drops the prepared session (and a prepare() in flight keeps nothing).
     * A call in progress is not touched, but its session is not kept after it.
     * The kept VM lookup answer stays. Returns at once.
     */
    public void close() {
        NoiseSession session;
        synchronized (lock) {
            closeGeneration++;
            session = warm;
            warm = null;
            lock.notifyAll();
        }
        closeLater(session);
    }

    /**
     * What the last call's start took, in milliseconds: {VM lookup,
     * TCP+TLS+WebSocket upgrade, Noise handshake, call request to admission}.
     * The first three are 0 when the call used a prepared session (and the
     * first alone when only the lookup answer was reused). The last is -1
     * until the server admits the call. Valid from the listener's onReady on.
     */
    public long[] lastTimingsMs() {
        synchronized (lock) {
            return new long[] {callStages[0], callStages[1], callStages[2],
                timedCall == null ? -1 : timedCall.readyAfterMillis()};
        }
    }

    /** What the last prepare() that connected took: {VM lookup, TCP+TLS+WebSocket upgrade, Noise handshake}. */
    public long[] lastPrepareTimingsMs() {
        synchronized (lock) {
            return prepareStages.clone();
        }
    }

    // ---------------------------------------------------------------- the call

    /**
     * Places a call and blocks until it is over. Returns why it ended:
     * "remote_stop" (Muse ended it), "remote_end", "idle_timeout",
     * "overall_timeout", "no_speech" or "local_end" ({@link #end()}).
     * /voice/end-call has been sent whenever the call request was; it has
     * also been acknowledged whenever this returns anything but "local_end"
     * (a requested hang-up waits about a second for it at most; see
     * {@link VoiceCall#endCallAcknowledged()} on {@link #lastCall()}).
     *
     * <p>Uses the prepared session when there is a healthy one. If that
     * session turns out dead, or the call on it fails or stalls before the
     * server admits it, the call is placed again on a fresh connection, once;
     * the source, sink and listener have seen nothing of the first try.
     *
     * @param source   live microphone frames (PCM16LE mono 24 kHz, 960 samples per 40 ms)
     * @param sink     speaker
     * @param listener call events, or null (then transcripts, work state and response ids are not tracked)
     */
    public String call(AudioSource source, AudioSink sink, VoiceListener listener) throws VoiceException {
        int generation;
        synchronized (lock) {
            if (busy) throw new IllegalStateException("a call is already in progress");
            busy = true;
            endRequested = false;
            generation = closeGeneration;
        }
        try {
            String nodeId = checkPaired();
            for (int attempt = 0;; attempt++) {
                Connected c = null;
                synchronized (connectLock) {
                    if (attempt == 0) {
                        NoiseSession stale = null;
                        synchronized (lock) {
                            if (healthy(warm)) {
                                c = new Connected();
                                c.session = warm;
                                c.warm = true;
                            } else {
                                stale = warm;
                            }
                            warm = null;
                        }
                        closeLater(stale);
                    }
                    if (c == null) {
                        if (ended()) return "local_end";
                        c = openFresh(true, generation);
                        if (c == null) return "local_end";
                    }
                }
                final NoiseSession session = c.session;
                if (ended()) {
                    keepOrClose(session, generation);
                    return "local_end";
                }
                final VoiceCall call = new VoiceCall(session, nodeId, options.call, listener);
                synchronized (lock) {
                    current = last = timedCall = call;
                    callStages = new long[] {c.lookupMs, c.connectMs, c.noiseMs};
                    if (endRequested) call.end();
                }
                final boolean[] over = {false};
                if (c.warm) watchWarm(session, call, over);
                try {
                    String reason = call.run(source, sink);
                    boolean clean = call.endCallAcknowledged();
                    synchronized (lock) {
                        current = null;
                    }
                    if (clean) keepOrClose(session, generation);
                    else closeLater(session);
                    return reason;
                } catch (VoiceException e) {
                    synchronized (lock) {
                        current = null;
                    }
                    closeLater(session);
                    if (!(c.warm && attempt == 0 && !call.wasReady() && !ended())) throw e;
                    // The prepared session was no good; the caller never notices: once more, fresh.
                } catch (RuntimeException e) {
                    closeLater(session);
                    throw e;
                } finally {
                    synchronized (over) {
                        over[0] = true;
                        over.notifyAll();
                    }
                }
            }
        } finally {
            synchronized (lock) {
                current = null;
                busy = false;
            }
        }
    }

    private void keepOrClose(NoiseSession session, int generation) {
        NoiseSession old = null;
        boolean keep;
        synchronized (lock) {
            keep = options.reuseSession && generation == closeGeneration && healthy(session);
            if (keep) {
                old = warm;
                warm = session;
            }
        }
        if (!keep) closeLater(session);
        else if (old != session) closeLater(old);
    }

    /**
     * Guards a call placed on a prepared session, whose socket may have died
     * unnoticed (Wi-Fi gone and back, NAT timeout): pings at once and expects
     * to hear anything back, then expects the admission. Failing either, the
     * session is closed, which fails the call at once so that call() places
     * it again on a fresh connection.
     */
    private void watchWarm(final NoiseSession session, final VoiceCall call, final boolean[] over) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                long start = System.nanoTime();
                long probeUntil = start + (long) (options.warmProbeTimeout * 1e9);
                long readyUntil = start + (long) (options.warmReadyTimeout * 1e9);
                boolean heard = !session.canProbe();
                try {
                    session.ping();
                } catch (IOException e) {
                    // the call fails by itself
                } catch (RuntimeException e) {
                    // same
                }
                while (true) {
                    synchronized (over) {
                        if (over[0]) return;
                        try {
                            over.wait(20);
                        } catch (InterruptedException e) {
                            return;
                        }
                        if (over[0]) return;
                    }
                    if (call.wasReady()) return;
                    long now = System.nanoTime();
                    if (!heard && session.lastReceivedNanos() - start > 0) heard = true;
                    if ((!heard && now - probeUntil > 0) || now - readyUntil > 0) {
                        session.close();
                        return;
                    }
                }
            }
        }, "muse-warm-guard");
        t.setDaemon(true);
        t.start();
    }

    private boolean ended() {
        synchronized (lock) {
            return endRequested;
        }
    }

    /**
     * Hangs up. The blocked {@link #call} stops the audio at once, sends
     * end-call, waits at most about a second for its acknowledgement, and
     * returns "local_end" without an exception. Safe from any thread.
     */
    public void end() {
        synchronized (lock) {
            endRequested = true;
            if (current != null) current.end();
            lock.notifyAll();
        }
    }

    /** Interrupts Muse's reply (see {@link VoiceCall#bargeIn()}). No effect without a call. Safe from any thread. */
    public void bargeIn() {
        VoiceCall call;
        synchronized (lock) {
            call = current;
        }
        if (call != null) call.bargeIn();
    }

    /** Whether microphone audio is being sent right now. */
    public boolean micOpen() {
        VoiceCall call;
        synchronized (lock) {
            call = current;
        }
        return call != null && call.micOpen();
    }

    /** The call in progress, else the last one (for its ids and end-call flags); null before the first. */
    public VoiceCall lastCall() {
        synchronized (lock) {
            return current != null ? current : last;
        }
    }
}
