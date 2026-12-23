package com.musenative.app;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import com.musenative.wake.HeyMuse;

/** Always-listening "Hey Muse", using Meta's own wake-word model from the Muse Gadget SDK. */
final class MetaWake {
    static final String TAG = "MuseWake";
    static final int RATE = 16000, CHUNK = 480;          // 30 ms, the model's step
    static final float THRESHOLD = 0.15f;                // tuned on the owner's recording
    private final WakeWord.Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile int generation;
    private boolean running;
    private long retryAfter;

    MetaWake(WakeWord.Listener l) { listener = l; }
    /** Called (on the microphone thread) while someone is rubbing the Echo's case. */
    static volatile Runnable onPet;
    // rubbing, measured on the owner's own recording: on the top it is far louder than speech (rms 3000-20000 against 100-800);
    // on the sides it is faint but almost all hiss (high-frequency share 0.5-1.5 against 0.02-0.13 for speech and room noise)
    private final boolean[] loudH = new boolean[12], softH = new boolean[20]; private int blkN, blkI, blkP; private double blkE, blkD; private int prevS; private long petAt, lastStroke;
    private void petFeed(short[] buf, int n) {
        for (int i = 0; i < n; i++) { int v = buf[i], d = v - prevS; prevS = v; blkE += (double) v * v; blkD += (double) d * d; if (v > blkP) blkP = v; else if (-v > blkP) blkP = -v; }
        blkN += n; if (blkN < RATE / 4) return;
        double rms = Math.sqrt(blkE / blkN), hi = blkD / (blkE + 1); int pk = blkP; blkN = 0; blkE = 0; blkD = 0; blkP = 0;
        boolean lq = rms > 2500, sq = hi > 0.9 && rms >= 10 && rms < 500 && pk < 9 * rms;   // a click (keyboard, mouse) is hissy too, but its peak is 11-19 times its rms; a rub is 5-8 times
        loudH[blkI % loudH.length] = lq; softH[blkI % softH.length] = sq; blkI++; if (lq || sq) lastStroke = System.currentTimeMillis();
        int loud = 0, soft = 0; for (boolean b : loudH) if (b) loud++; for (boolean b : softH) if (b) soft++;
        // a hand rubbing the side goes back and forth, so its hiss comes as separate strokes; one unbroken hiss (a breath, a passing car, a tap running) is a single run and is not petting
        int runs = 0; boolean was = false; for (int k = 0; k < softH.length; k++) { boolean b = softH[(blkI + k) % softH.length]; if (b && !was) runs++; was = b; }
        long now = System.currentTimeMillis();
        if ((loud >= 3 || (soft >= 4 && runs >= 3)) && now - lastStroke < 900 && now - petAt > 700) { petAt = now; Log.i(TAG, "petting heard (" + (loud >= 3 ? "on top, rms " + (int) rms : "on the case, hiss " + hi) + ")"); Runnable r = onPet; if (r != null) r.run(); keep(now); }
    }
    /** Where to keep the sound of each petting moment (null = keep none): the last 20, 10 s each, so false alarms can be listened to afterwards. */
    static volatile java.io.File petDir; private long keptAt;
    private void keep(final long now) {
        final java.io.File d = petDir; if (d == null || now - keptAt < 6000) return; keptAt = now;
        new Thread(new Runnable() { public void run() {
            try { Thread.sleep(2000); d.mkdirs(); dump(new java.io.File(d, "pet-" + new java.text.SimpleDateFormat("MMdd-HHmmss", java.util.Locale.US).format(new java.util.Date(now)) + ".wav"), 10);
                java.io.File[] all = d.listFiles(); if (all != null && all.length > 20) { java.util.Arrays.sort(all); for (int i = 0; i < all.length - 20; i++) all[i].delete(); } } catch (Throwable ignored) { }
        } }, "pet-keep").start();
    }
    // the last 90 s the wake microphone heard, kept in memory only, for tuning sound detectors
    private static final short[] RING = new short[RATE * 90]; private static int ringPos; private static long ringTotal;
    static int dump(java.io.File f, int seconds) {
        try { int n = (int) Math.min(Math.min(ringTotal, RING.length), (long) RATE * seconds), start = ((ringPos - n) % RING.length + RING.length) % RING.length; java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(44 + n * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            b.put("RIFF".getBytes()).putInt(36 + n * 2).put("WAVEfmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1).putInt(RATE).putInt(RATE * 2).putShort((short) 2).putShort((short) 16).put("data".getBytes()).putInt(n * 2);
            for (int i = 0; i < n; i++) b.putShort(RING[(start + i) % RING.length]);
            java.io.FileOutputStream o = new java.io.FileOutputStream(f); o.write(b.array()); o.close(); return n; } catch (Throwable t) { return -1; }
    }

    void start() {
        if (running || System.currentTimeMillis() < retryAfter) return;
        running = true;
        final int gen = ++generation;
        new Thread(new Runnable() { public void run() { loop(gen); } }, "hey-muse").start();
    }
    void stop() { if (!running) return; running = false; generation++; }

    private void post(final boolean on) { ui.post(new Runnable() { public void run() { listener.onListening(on); } }); }

    private void loop(int gen) {
        long h = 0; AudioRecord rec = null; boolean fired = false;
        try {
            h = HeyMuse.create(HeyMuse.SENS_HIGH);
            if (h == 0) throw new IllegalStateException("wake engine did not start");
            HeyMuse.setThreshold(h, THRESHOLD);
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, CHUNK * 2 * 8));
            rec.startRecording();
            post(true);
            Log.i(TAG, "hey-muse listening (Meta model, threshold " + THRESHOLD + ")");
            short[] buf = new short[CHUNK];
            long lastLog = System.currentTimeMillis(); float peak = 0;
            while (gen == generation) {
                int n = 0;
                while (n < CHUNK) { int k = rec.read(buf, n, CHUNK - n); if (k <= 0) throw new IllegalStateException("microphone read " + k); n += k; }
                if (gen != generation) break;
                for (int i = 0; i < CHUNK; i++) { RING[ringPos] = buf[i]; ringPos = (ringPos + 1) % RING.length; } ringTotal += CHUNK;
                petFeed(buf, CHUNK);
                int hit = HeyMuse.feed(h, buf, CHUNK);
                float sc = HeyMuse.lastScore(h); if (sc > peak) peak = sc;
                if (hit == 1) { Log.i(TAG, "heard HEY_MUSE score " + sc); fired = true; break; }
                long now = System.currentTimeMillis();
                if (now - lastLog > 30000) { Log.i(TAG, "listening: peak score " + peak + " in the last 30 s"); lastLog = now; peak = 0; }
            }
        } catch (Throwable t) {
            Log.w(TAG, "wake word stopped: " + t);
            retryAfter = System.currentTimeMillis() + 15000;
        } finally {
            try { if (rec != null) { rec.stop(); rec.release(); } } catch (Throwable ignored) {}   // free the mic before the call takes it
            if (h != 0) { try { HeyMuse.destroy(h); } catch (Throwable ignored) {} }
            if (gen == generation) running = false;
            post(false);
        }
        if (fired) ui.post(new Runnable() { public void run() { listener.onWake(); } });
    }
}
