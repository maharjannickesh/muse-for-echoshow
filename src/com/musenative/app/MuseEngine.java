package com.musenative.app;

import android.util.Log;
import com.musenative.pairing.ServerHosts;
import com.musenative.pairing.TokenRefresher;
import com.musenative.voice.AudioSink;
import com.musenative.voice.AudioSource;
import com.musenative.voice.VoiceClient;
import com.musenative.voice.VoiceException;
import com.musenative.voice.VoiceListener;

/** A real Muse voice call over the Gadget SDK protocol. */
final class MuseEngine implements CallEngine {
    static final String TAG = "MuseNative";
    private final AudioIo audio;
    private final PairingFlow pairing;
    private volatile VoiceClient client;      // the call in progress, if any
    private VoiceClient shared;               // ONE long-lived client: it owns the warm session
    private String sharedToken;
    private volatile boolean keeperOn, linkUp;
    private volatile String linkProblem = "";

    private synchronized VoiceClient shared() {
        String tok = pairing.store.getAccessToken();
        if (shared == null || tok == null || !tok.equals(sharedToken)) {     // new client after a token rotation
            if (shared != null) { try { shared.close(); } catch (Throwable ignored) {} }
            VoiceClient.Options o = new VoiceClient.Options();
            o.userAgent = PairingFlow.USER_AGENT;
            o.call.halfDuplex = false;                 // stream the microphone the whole time, as the phone app does; Muse decides when it is being interrupted
            o.call.idleTimeout = 10;                  // ten quiet seconds (nobody speaking, Muse not speaking or working) end the call
            o.call.overallTimeout = 1800;
            o.wakeWaitSeconds = 2;          // a suspended VM: fail fast and try again, do not sit in one long attempt
            shared = new VoiceClient(pairing.store.snapshot(), o);
            sharedToken = tok;
        }
        return shared;
    }
    boolean linkUp() { return linkUp; }

    /** Keeps a live, authenticated connection to the Muse VM at all times, so the VM stays
     *  reachable and a call is a single request on a link that is already open. */
    private void startKeeper() {
        if (keeperOn) return;
        keeperOn = true;
        new GadgetLink(new GadgetLink.Source() {
            public VoiceClient client() { return shared(); }
            public String nodeId() { return pairing.store.getNodeId(); }
            public boolean paired() { return pairing.isPaired(); }
        }).start();
        new Thread(new Runnable() { public void run() {
            long lastLog = 0, lastKeep = 0; int fails = 0, lastKeepStatus = -99;
            while (true) {
                try {
                    if (pairing.isPaired() && !on) {
                        refreshIfDue(false);
                        VoiceClient c = shared();
                        if (!c.isPrepared()) {
                            long t = System.currentTimeMillis();
                            try {
                                c.prepare();
                                linkUp = true; linkProblem = ""; fails = 0;
                                long[] tm = c.lastPrepareTimingsMs();
                                Log.i(TAG, "link up in " + (System.currentTimeMillis() - t) + " ms " + java.util.Arrays.toString(tm));
                            } catch (VoiceException e) {
                                linkUp = false; fails++;
                                linkProblem = String.valueOf(e.kind);
                                if (System.currentTimeMillis() - lastLog > 10000) { lastLog = System.currentTimeMillis(); Log.w(TAG, "link down: " + e.kind + " status " + e.status + " (try " + fails + ")"); }
                                if (String.valueOf(e.kind).contains("AUTH")) refreshIfDue(true);
                            }
                        } else {
                            linkUp = true;
                            if (System.currentTimeMillis() - lastKeep > 25000) {       // activity, so the VM does not go idle and suspend
                                lastKeep = System.currentTimeMillis();
                                int st = c.keepAlive();
                                if (st != lastKeepStatus || st < 0) Log.i(TAG, "keep-alive -> " + st);
                                lastKeepStatus = st;
                            }
                        }
                    }
                    Thread.sleep(linkUp ? 2000 : 3000);
                } catch (InterruptedException e) { return; }
                catch (Throwable t) { Log.w(TAG, "keeper: " + t); try { Thread.sleep(3000); } catch (InterruptedException e) { return; } }
            }
        } }, "muse-link").start();
    }
    private volatile boolean on, endAsked;
    private volatile long lastRefreshTry;

    MuseEngine(AudioIo audio, PairingFlow pairing) { this.audio = audio; this.pairing = pairing; }

    public boolean inCall() { return on && !endAsked; }
    private volatile Events endedTold, cur;

    public void warm() {
        audio.openSpeaker();
        startKeeper();
        new Thread(new Runnable() { public void run() { refreshIfDue(false); } }, "muse-warm").start();
    }

    private synchronized void refreshIfDue(boolean force) {
        try {
            if (!pairing.isPaired()) return;
            long now = System.currentTimeMillis();
            if (!force && now - lastRefreshTry < 60000) return;
            TokenRefresher r = new TokenRefresher(pairing.store, pairing.api, new ServerHosts(false), pairing.sdkToken());
            if (force || r.isDue(now / 1000)) {
                lastRefreshTry = now;
                Log.i(TAG, "token refresh -> " + r.rotate());
            }
        } catch (Throwable t) { Log.w(TAG, "token refresh failed: " + t); }
    }

    private static volatile long lastWake;
    /** POST /vm/wake for the VM we call, at most once per 30 s (the SDK's own floor). */
    private void wakeVm() {
        try {
            long now = System.currentTimeMillis();
            if (now - lastWake < 30000) return;
            lastWake = now;
            com.musenative.voice.Credentials c = pairing.store.snapshot();
            String root = com.musenative.voice.MuseApi.apiRoot(c.getApiUrlV2());
            com.musenative.voice.MuseApi.FetchResult r = com.musenative.voice.MuseApi.fetchVms(c.getAccessToken(), root, PairingFlow.USER_AGENT);
            com.musenative.voice.MuseApi.Vm vm = r.vms == null ? null : com.musenative.voice.MuseApi.selectVm(r.vms, c.getPreferredVmId());
            if (vm == null) { Log.w(TAG, "wake: no VM (lookup status " + r.status + ")"); return; }
            int st = com.musenative.voice.MuseApi.wakeVm(c.getAccessToken(), vm.vmId, root, PairingFlow.USER_AGENT);
            Log.i(TAG, "vm wake -> HTTP " + st);
        } catch (Throwable t) { Log.w(TAG, "wake failed: " + t); }
    }

    public void start(final Events ev) {
        if (on && !endAsked) return;
        if (on) {            // the previous call is still closing: start as soon as it has
            ev.onConnecting();
            new Thread(new Runnable() { public void run() {
                long until = System.currentTimeMillis() + 15000;
                while (on && System.currentTimeMillis() < until) { try { Thread.sleep(50); } catch (InterruptedException e) { return; } }
                if (on) ev.onEnded("Still closing the last call \u2013 try again"); else start(ev);
            } }).start();
            return;
        }
        on = true; endAsked = false; endedTold = null; cur = ev;
        ev.onConnecting();
        new Thread(new Runnable() { public void run() {
            String problem = null;
            final long t0 = System.currentTimeMillis();
            try {
                boolean refreshed = false;
                long wakeDeadline = 0;
                while (on && !endAsked) {
                    try { runCall(ev, t0); problem = null; break; }
                    catch (VoiceException e) {
                        Log.w(TAG, "call failed: " + e.kind + " status " + e.status + " " + e.getMessage());
                        if (endAsked) { problem = null; break; }     // the user hung up: not a failure
                        problem = "Couldn\u2019t connect (" + e.kind + ")";
                        String kind = String.valueOf(e.kind);
                        if (kind.contains("AUTH") && !refreshed) { refreshed = true; refreshIfDue(true); continue; }
                        if (kind.contains("VM_UNREACHABLE") || e.status == 502 || e.status == 503 || e.status == 504) {
                            // The VM is asleep: ask Muse to wake it (as the SDK's service does), then keep trying.
                            long now = System.currentTimeMillis();
                            if (wakeDeadline == 0) wakeDeadline = now + 90000;
                            if (now < wakeDeadline) {
                                ev.onStatus("Waking Muse\u2026");
                                audio.stop();
                                try { Thread.sleep(800); } catch (InterruptedException ie) { break; }
                                continue;
                            }
                            problem = "Muse didn\u2019t wake up \u2013 try again";
                        }
                        break;
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "call crashed", t);
                problem = "Call error: " + t.getClass().getSimpleName();
            } finally {
                audio.stop();
                client = null;
                on = false;
                if (endedTold != ev) ev.onEnded(problem);
            }
        } }, "muse-call").start();
    }

    private void runCall(final Events ev, final long t0) throws VoiceException {
        final VoiceClient c = shared();
        client = c;
        audio.halfDuplex = false;     // the call does its own echo gating
        audio.start();
        final boolean[] firstAudio = { false };
        String how = c.call(
            new AudioSource() { public byte[] nextFrame() {
                byte[] f = audio.nextFrame(200);
                return f != null ? f : new byte[AudioIo.FRAME_BYTES];
            } },
            new AudioSink() {
                public void write(byte[] pcm, String responseId) {
                    if (!firstAudio[0]) { firstAudio[0] = true; Log.i(TAG, "first reply audio " + (System.currentTimeMillis() - t0) + " ms after start"); }
                    audio.write(pcm);
                }
                public void flush() { audio.flush(); }
            },
            new VoiceListener() {
                @Override public void onReady(String sessionId, String threadId) {
                    Log.i(TAG, "voice session ready " + (System.currentTimeMillis() - t0) + " ms after start, stages " + java.util.Arrays.toString(c.lastTimingsMs()));
                    ev.onLive();
                }
                @Override public void onTranscriptDone(String responseId, String text) { Log.i(TAG, "muse said " + (text == null ? 0 : text.length()) + " chars"); }
            });
        Log.i(TAG, "call finished: " + how + " after " + (System.currentTimeMillis() - t0) + " ms");
    }

    public void end() {
        final VoiceClient c = client;
        endAsked = true;
        audio.flush();
        if (cur != null) { endedTold = cur; cur.onEnded(null); }
        if (c != null) new Thread(new Runnable() { public void run() { try { c.end(); } catch (Throwable t) { Log.w(TAG, "end: " + t); } } }).start();
    }

    public void interrupt() {
        final VoiceClient c = client;
        if (c != null) new Thread(new Runnable() { public void run() { try { c.bargeIn(); } catch (Throwable t) { Log.w(TAG, "bargeIn: " + t); } } }).start();
    }
}
