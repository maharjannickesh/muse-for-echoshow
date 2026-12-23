package com.musenative.wake;

/** Meta's "Hey Muse" wake-word engine (libmuse_wakeword.so). One thread per handle. */
public final class HeyMuse {
    static { System.loadLibrary("muse_wakeword"); }

    private HeyMuse() {}

    public static final int SENS_LOW = 0, SENS_DEFAULT = 1, SENS_HIGH = 2;

    /** Returns a native handle, or 0 on failure. */
    public static native long create(int sensitivity);
    /** Feed 16 kHz mono PCM. Returns 1 when the wake word was detected in this chunk, else 0. */
    public static native int feed(long handle, short[] pcm, int length);
    /** Latest smoothed probability (0..1) from the score hook, for tuning/logging. */
    public static native float lastScore(long handle);
    /** Highest smoothed probability since create or the last reset. */
    public static native float maxScore(long handle);
    /**
     * Custom cutoff on the smoothed probability (mean of the last five inferences),
     * replacing the built-in sensitivity cutoff; 0 or negative = use the built-in sensitivity.
     */
    public static native void setThreshold(long handle, float t);
    public static native void reset(long handle);
    public static native void destroy(long handle);
}
