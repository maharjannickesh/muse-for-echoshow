package com.musenative.app;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import java.util.concurrent.ArrayBlockingQueue;

/** Microphone and speaker for a call: PCM16LE mono 24 kHz, 960-sample (40 ms) frames. */
final class AudioIo {
    static final int RATE = 24000, FRAME_SAMPLES = 960, FRAME_BYTES = FRAME_SAMPLES * 2;

    private AudioRecord rec;
    private AudioTrack track;
    private Thread micThread, playThread;
    private volatile boolean running;
    private final ArrayBlockingQueue<byte[]> mic = new ArrayBlockingQueue<>(50);
    private final ArrayBlockingQueue<byte[]> play = new ArrayBlockingQueue<>(1500);
    private volatile long playingUntil;       // wall clock time the queued audio ends
    /** Called when the owner says "Hey Muse" over Muse's own voice: stop talking and listen. */
    volatile Runnable onBarge;
    private long bargeWake; private final short[] bargeBuf = new short[480]; private int bargeN; private long bargeAt; private float bargePeak;
    // talking over Muse: the microphone hears Muse's own voice at a steady fraction of what is played; a jump above that is the owner speaking
    private final float[] refRing = new float[18]; private int refI, quietFrames, logN; private boolean settled; private float logSum;
    private volatile float playRef; private volatile long playRefAt; private float couple = 0.5f; private int overFrames, seenFrames; private long talkLogAt, speakStart; private float logMic, logRef, logRatio;
    volatile boolean halfDuplex = true;       // mute the mic while Muse is audible (no reliable AEC here)

    /** The speaker is kept open and primed between calls so the first word is not clipped. */
    void openSpeaker() {
        if (track != null) return;
        int min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(Math.max(min, FRAME_BYTES * 4))
                .setTransferMode(AudioTrack.MODE_STREAM).build();
        track.play();
    }

    void start() {
        if (running) return;
        running = true;
        mic.clear(); play.clear(); playingUntil = 0;
        openSpeaker();
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, FRAME_BYTES * 6));
        try {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.getAudioSessionId()).setEnabled(true);
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.getAudioSessionId()).setEnabled(true);
        } catch (Throwable ignored) {}
        rec.startRecording();
        try { bargeWake = com.musenative.wake.HeyMuse.create(com.musenative.wake.HeyMuse.SENS_HIGH); if (bargeWake != 0) com.musenative.wake.HeyMuse.setThreshold(bargeWake, 0.12f); } catch (Throwable t) { bargeWake = 0; }
        bargeN = 0;
        settled = false; quietFrames = 0; overFrames = 0; java.util.Arrays.fill(refRing, 0);
        micThread = new Thread(new Runnable() { public void run() { micLoop(); } }, "muse-mic");
        playThread = new Thread(new Runnable() { public void run() { playLoop(); } }, "muse-play");
        micThread.start(); playThread.start();
    }

    private void micLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        AudioRecord r = rec;
        while (running) {
            byte[] f = new byte[FRAME_BYTES];
            int n = 0;
            while (n < FRAME_BYTES && running) {
                int k = r.read(f, n, FRAME_BYTES - n);
                if (k <= 0) { running = false; break; }
                n += k;
            }
            if (!running) break;
            if (bargeWake != 0) try {                             // listen for "Hey Muse" all through the call, also while Muse talks
                for (int i = 0; i + 5 < FRAME_BYTES; i += 6) {    // 24 kHz -> 16 kHz: three samples in, two out
                    int a = (short) ((f[i] & 255) | (f[i + 1] << 8)), b = (short) ((f[i + 2] & 255) | (f[i + 3] << 8)), c = (short) ((f[i + 4] & 255) | (f[i + 5] << 8));
                    for (int k = 0; k < 2; k++) { bargeBuf[bargeN++] = (short) (k == 0 ? (a * 2 + b) / 3 : (b + c * 2) / 3);
                        if (bargeN == 480) { bargeN = 0; int hit = com.musenative.wake.HeyMuse.feed(bargeWake, bargeBuf, 480); float sc = com.musenative.wake.HeyMuse.lastScore(bargeWake); if (sc > bargePeak) bargePeak = sc;
                            long now = System.currentTimeMillis();
                            if (hit == 1 && now - bargeAt > 1500) { bargeAt = now; android.util.Log.i("MuseNative", "heard Hey Muse during the call (score " + sc + ", Muse talking: " + speaking() + ")"); Runnable r2 = onBarge; if (r2 != null && speaking()) r2.run(); } } }
                }
            } catch (Throwable ignored) { }
            try {
                long now = System.currentTimeMillis(); boolean sp = speaking();
                // loudest thing played in the last ~0.7 s: what the echo in this frame can be made of
                refRing[refI] = playRef; refI = (refI + 1) % refRing.length; playRef = 0; float ref = 0; for (float v : refRing) if (v > ref) ref = v;
                if (!sp) { overFrames = 0; quietFrames = 0; }
                else if (ref > 1500f) {
                    long e = 0; for (int i = 0; i + 1 < FRAME_BYTES; i += 4) { int v = (short) ((f[i] & 255) | (f[i + 1] << 8)); e += (long) v * v; } float micE = (float) Math.sqrt(e / (FRAME_BYTES / 4)), ratio = micE / ref;
                    if (!settled) { if (ratio < 0.2f) { if (++quietFrames > 25) { settled = true; android.util.Log.i("MuseNative", "talk-over armed: echo is down to " + ratio + " of what is played"); } } else quietFrames = Math.max(0, quietFrames - 2); }
                    else { if (ratio > 0.30f && micE > 900) overFrames = Math.min(overFrames + 2, 14); else overFrames = Math.max(0, overFrames - 1);
                        if (overFrames >= 10 && now - bargeAt > 1500) { bargeAt = now; overFrames = 0; android.util.Log.i("MuseNative", "voice over Muse heard locally (mic " + (int) micE + ", " + ratio + " of what is played); left to Muse"); } }
                    logMic = Math.max(logMic, micE); logRef = Math.max(logRef, ref); logRatio = Math.max(logRatio, ratio); logSum += ratio; logN++;
                    if (now - talkLogAt > 2000) { android.util.Log.i("MuseNative", "talk-over: mic peak " + (int) logMic + ", played " + (int) logRef + ", ratio avg " + (logSum / Math.max(1, logN)) + " peak " + logRatio + (settled ? "" : " (not armed)")); talkLogAt = now; logMic = logRef = logRatio = logSum = 0; logN = 0; }
                }
            } catch (Throwable ignored) { }
            if (halfDuplex && System.currentTimeMillis() < playingUntil + 250) f = new byte[FRAME_BYTES];
            if (!mic.offer(f)) { mic.poll(); mic.offer(f); }     // never fall behind real time
        }
    }

    private void playLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        while (running) {
            byte[] p;
            try { p = play.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (InterruptedException e) { break; }
            if (p == null || !running) continue;
            AudioTrack t = track;
            { long e = 0; for (int i = 0; i + 1 < p.length; i += 8) { int v = (short) ((p[i] & 255) | (p[i + 1] << 8)); e += (long) v * v; } float rms = (float) Math.sqrt(e / Math.max(1, p.length / 8)); if (rms > playRef) playRef = rms; playRefAt = System.currentTimeMillis(); }
            if (t != null) t.write(p, 0, p.length);
        }
    }

    /** Next 40 ms microphone frame, or null if none arrives within the wait. */
    byte[] nextFrame(long waitMs) {
        try { return mic.poll(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (InterruptedException e) { return null; }
    }

    /** Muse's audio arrives well below full scale, so it is amplified here; a soft limiter keeps peaks clean. */
    volatile float gain = 2.0f;
    private int peakIn; private long peakLogAt;
    private byte[] boost(byte[] pcm) {
        byte[] o = new byte[pcm.length];
        float g = gain;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int v = (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8));
            int a = v < 0 ? -v : v; if (a > peakIn) peakIn = a;
            float x = v * g / 32768f, ax = x < 0 ? -x : x;
            if (ax > 0.6f) { float y = 0.6f + 0.4f * (1f - 1f / (1f + (ax - 0.6f) * 2.5f)); x = x < 0 ? -y : y; }     // knee at 60 %, never clips
            int q = (int) (x * 32767f);
            o[i] = (byte) q; o[i + 1] = (byte) (q >> 8);
        }
        long now = System.currentTimeMillis();
        if (now - peakLogAt > 4000 && peakIn > 0) { android.util.Log.i("MuseNative", "reply audio peak before boost: " + peakIn + " of 32767 (gain " + g + ")"); peakLogAt = now; peakIn = 0; }
        return o;
    }

    void write(byte[] pcm) {
        if (!running || pcm == null || pcm.length == 0) return;
        boolean audible = false;
        for (int i = 0; i + 1 < pcm.length; i += 64) {
            int s = (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8));
            if (s > 300 || s < -300) { audible = true; break; }
        }
        long now = System.currentTimeMillis();
        long ms = pcm.length * 1000L / (RATE * 2);
        if (audible) playingUntil = Math.max(playingUntil, now) + ms;
        byte[] out = boost(pcm);
        if (!play.offer(out)) { play.clear(); play.offer(out); }
    }

    /** True while Muse's voice is coming out of the speaker. */
    boolean speaking() { return System.currentTimeMillis() < playingUntil + 300; }

    /** Barge-in: drop whatever is still queued for the speaker. */
    void flush() {
        play.clear(); playingUntil = 0;
        AudioTrack t = track;
        if (t != null) { try { t.pause(); t.flush(); t.play(); } catch (Throwable ignored) {} }
    }

    void stop() {
        running = false;
        try { if (rec != null) { rec.stop(); rec.release(); } } catch (Throwable ignored) {}
        rec = null;
        try { Thread t = micThread; if (t != null && t != Thread.currentThread()) t.join(300); } catch (Throwable ignored) {}
        if (bargeWake != 0) { long h = bargeWake; bargeWake = 0; android.util.Log.i("MuseNative", "call wake peak " + bargePeak); bargePeak = 0; try { com.musenative.wake.HeyMuse.destroy(h); } catch (Throwable ignored) {} }
        play.clear(); mic.clear();
    }

    static int volumePercent(AudioManager am) {
        return Math.round(100f * am.getStreamVolume(AudioManager.STREAM_MUSIC) / am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
    }
    static void setVolumePercent(AudioManager am, int pct) {
        pct = Math.max(0, Math.min(100, pct));
        am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * pct / 100f), 0);
    }
}
