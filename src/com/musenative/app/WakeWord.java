package com.musenative.app;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotter;
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * On-device wake phrase listener (sherpa-onnx keyword spotting, no network).
 * Phrases live in assets/kws/keywords.txt. Holds the mic only while listening.
 */
final class WakeWord {
    interface Listener {
        void onWake();
        void onListening(boolean listening);
    }

    private static final String TAG = "MuseWake";
    private static final int RATE = 16000;
    private static final String[] FILES = {"encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt", "keywords.txt"};
    // Higher score / lower threshold = triggers more easily.
    static final float SCORE = 1.5f, THRESHOLD = 0.2f;

    private final Context ctx;
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile int generation = 0;   // bumping it stops the running loop
    private boolean running = false;
    private KeywordSpotter spotter;
    private long retryAfter = 0;

    WakeWord(Context ctx, Listener listener) { this.ctx = ctx; this.listener = listener; }

    void start() {
        if (running || System.currentTimeMillis() < retryAfter) return;
        running = true;
        final int gen = ++generation;
        new Thread(new Runnable() { public void run() { loop(gen); } }, "wake-word").start();
    }

    void stop() {
        if (!running) return;
        running = false;
        generation++;
    }

    private synchronized KeywordSpotter spotter() throws Exception {
        if (spotter != null) return spotter;
        File dir = new File(ctx.getFilesDir(), "kws");
        dir.mkdirs();
        for (String f : FILES) extract("kws/" + f, new File(dir, f));
        String d = dir.getAbsolutePath() + "/";
        // tuning overrides for the on-device self-test: <external files>/waketest/{cfg,keywords.txt}
        float[] tune = { SCORE, THRESHOLD, 4, 1 };
        String kwFile = d + "keywords.txt";
        try {
            File t = new File(ctx.getExternalFilesDir(null), "waketest");
            File c = new File(t, "cfg"), k = new File(t, "keywords.txt");
            if (c.exists()) {
                java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(c));
                String[] parts = br.readLine().trim().split("\\s+"); br.close();
                for (int i = 0; i < parts.length && i < 4; i++) tune[i] = Float.parseFloat(parts[i]);
            }
            if (k.exists()) kwFile = k.getAbsolutePath();
            Log.i(TAG, "config score=" + tune[0] + " threshold=" + tune[1] + " paths=" + tune[2] + " blanks=" + tune[3] + " kw=" + kwFile);
        } catch (Throwable e) { Log.w(TAG, "tuning override ignored", e); }
        KeywordSpotterConfig cfg = KeywordSpotterConfig.builder()
                .setFeatureConfig(FeatureConfig.builder().setSampleRate(RATE).setFeatureDim(80).build())
                .setOnlineModelConfig(OnlineModelConfig.builder()
                        .setTransducer(OnlineTransducerModelConfig.builder()
                                .setEncoder(d + "encoder.onnx").setDecoder(d + "decoder.onnx").setJoiner(d + "joiner.onnx").build())
                        .setTokens(d + "tokens.txt").setNumThreads(1).setProvider("cpu").build())
                .setMaxActivePaths(tune[2] > 0 ? (int) tune[2] : 4)
                .setKeywordsFile(kwFile)
                .setKeywordsScore(tune[0]).setKeywordsThreshold(tune[1]).setNumTrailingBlanks(tune[3] >= 0 ? (int) tune[3] : 1)
                .build();
        long t = System.currentTimeMillis();
        spotter = new KeywordSpotter(cfg);
        Log.i(TAG, "spotter ready in " + (System.currentTimeMillis() - t) + " ms");
        return spotter;
    }

    private void loop(final int gen) {
        AudioRecord rec = null;
        OnlineStream stream = null;
        boolean woke = false;
        try {
            KeywordSpotter kws = spotter();
            stream = kws.createStream();
            int chunk = RATE / 10;   // 100 ms
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, chunk * 8));
            rec.startRecording();
            if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IllegalStateException("mic busy");
            post(true);
            short[] pcm = new short[chunk];
            // Silence gate: the model only runs while there is sound (plus a
            // short lead-in and tail), so a quiet room costs almost no CPU.
            final int PRE = 4, HOLD = 12;                 // 0.4 s lead-in, 1.2 s tail
            float[][] ring = new float[PRE][];
            int ringAt = 0, quiet = HOLD + 1;
            float floor = 0.003f;                          // running estimate of room noise
            long lastLog = 0;
            while (gen == generation) {
                int n = rec.read(pcm, 0, chunk);
                if (n <= 0) throw new IllegalStateException("mic read " + n);
                float[] in = new float[n];
                double sum = 0;
                for (int i = 0; i < n; i++) { in[i] = pcm[i] / 32768f; sum += in[i] * in[i]; }
                float rms = (float) Math.sqrt(sum / n);
                boolean loud = rms > Math.max(0.004f, floor * 2.5f);
                if (!loud) floor = floor * 0.95f + rms * 0.05f;
                boolean wasActive = quiet <= HOLD;
                quiet = loud ? 0 : quiet + 1;
                boolean active = quiet <= HOLD;
                if (System.currentTimeMillis() - lastLog > 60000) {
                    lastLog = System.currentTimeMillis();
                    Log.i(TAG, "listening: noise floor " + floor + ", level " + rms);
                }
                if (!active) {
                    if (wasActive) kws.reset(stream);
                    ring[ringAt] = in; ringAt = (ringAt + 1) % PRE;
                    continue;
                }
                if (!wasActive) {                          // sound just started: replay the lead-in
                    for (int k = 0; k < PRE; k++) {
                        float[] old = ring[(ringAt + k) % PRE];
                        if (old != null) stream.acceptWaveform(old, RATE);
                    }
                    java.util.Arrays.fill(ring, null);
                }
                stream.acceptWaveform(in, RATE);
                while (kws.isReady(stream)) kws.decode(stream);
                String hit = kws.getResult(stream).getKeyword();
                if (hit != null && hit.length() > 0) {
                    Log.i(TAG, "heard " + hit);
                    kws.reset(stream);
                    woke = true;
                    break;
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "wake word stopped: " + t, t);
            retryAfter = System.currentTimeMillis() + 30000;
        } finally {
            if (rec != null) { try { rec.stop(); } catch (Exception ignored) {} rec.release(); }
            if (stream != null) { try { stream.release(); } catch (Throwable ignored) {} }
        }
        final boolean fire = woke;
        ui.post(new Runnable() { public void run() {
            if (gen == generation) { running = false; generation++; }
            listener.onListening(false);
            if (fire) listener.onWake();
        }});
    }

    /**
     * Tuning aid: runs every 16 kHz mono 16-bit WAV in <external files>/waketest/
     * through the spotter and logs what it heard. No-op when the folder is empty.
     */
    void selfTest() {
        new Thread(new Runnable() { public void run() {
            try {
                File dir = new File(ctx.getExternalFilesDir(null), "waketest");
                File[] wavs = dir.listFiles();
                if (wavs == null || wavs.length == 0) return;
                java.util.Arrays.sort(wavs);
                KeywordSpotter kws = spotter();
                for (File w : wavs) {
                    if (!w.getName().endsWith(".wav")) continue;
                    byte[] b = readAll(new FileInputStream(w));
                    int n = (b.length - 44) / 2;
                    float[] f = new float[n + RATE];           // 1 s of trailing silence
                    for (int i = 0; i < n; i++) f[i] = (short) ((b[44 + 2 * i] & 0xff) | (b[45 + 2 * i] << 8)) / 32768f;
                    OnlineStream s = kws.createStream();
                    long t = System.currentTimeMillis();
                    StringBuilder hits = new StringBuilder();
                    for (int off = 0; off < f.length; off += 1600) {
                        int len = Math.min(1600, f.length - off);
                        float[] part = new float[len];
                        System.arraycopy(f, off, part, 0, len);
                        s.acceptWaveform(part, RATE);
                        while (kws.isReady(s)) kws.decode(s);
                        String hit = kws.getResult(s).getKeyword();
                        if (hit != null && hit.length() > 0) { hits.append(hit).append('@').append(off / 1600 / 10f).append("s "); kws.reset(s); }
                    }
                    long ms = System.currentTimeMillis() - t;
                    s.release();
                    Log.i(TAG, "TEST " + w.getName() + " -> " + (hits.length() == 0 ? "nothing" : hits.toString().trim())
                            + "  [" + ms + " ms for " + (f.length / (RATE / 10) / 10f) + " s audio]");
                }
                Log.i(TAG, "TEST done");
            } catch (Throwable t) { Log.e(TAG, "self test failed: " + t, t); }
        }}, "wake-selftest").start();
    }

    private void post(final boolean on) {
        ui.post(new Runnable() { public void run() { listener.onListening(on); } });
    }

    private void extract(String asset, File out) throws Exception {
        byte[] data = readAll(ctx.getAssets().open(asset));
        FileOutputStream o = new FileOutputStream(out);
        try { o.write(data); } finally { o.close(); }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        try {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384]; int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return b.toByteArray();
        } finally { in.close(); }
    }
}
