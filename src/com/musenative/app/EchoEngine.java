package com.musenative.app;

/** Test stand-in: plays your own voice back 1.5 s later. Proves mic, speaker and timing on the device. */
final class EchoEngine implements CallEngine {
    private final AudioIo audio;
    private volatile boolean on;
    EchoEngine(AudioIo a) { audio = a; }
    public void warm() { audio.openSpeaker(); }
    public boolean inCall() { return on; }
    public void interrupt() { audio.flush(); }
    public void end() { on = false; }
    public void start(final Events ev) {
        if (on) return;
        on = true;
        ev.onConnecting();
        new Thread(new Runnable() { public void run() {
            long t0 = System.currentTimeMillis();
            audio.halfDuplex = false;
            audio.start();
            java.util.ArrayDeque<byte[]> delay = new java.util.ArrayDeque<>();
            boolean told = false; long frames = 0; double peak = 0;
            while (on) {
                byte[] f = audio.nextFrame(200);
                if (f == null) continue;
                if (!told) { told = true; android.util.Log.i("MuseNative", "echo: first mic frame after " + (System.currentTimeMillis() - t0) + " ms"); ev.onLive(); }
                frames++;
                for (int i = 0; i + 1 < f.length; i += 2) { int s = (short) ((f[i] & 0xff) | (f[i + 1] << 8)); if (Math.abs(s) > peak) peak = Math.abs(s); }
                if (frames % 50 == 0) { android.util.Log.i("MuseNative", "echo: " + frames + " frames in " + (System.currentTimeMillis() - t0) + " ms, peak " + (int) peak); peak = 0; }
                delay.add(f);
                if (delay.size() > 37) audio.write(delay.poll());
            }
            audio.stop();
            ev.onEnded(null);
        } }, "echo").start();
    }
}
