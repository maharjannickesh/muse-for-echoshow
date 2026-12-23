package com.musenative.voice;

/**
 * Speaker output, supplied by the app: PCM16LE, mono, 24 kHz.
 * (Python: the output object passed to VoiceCall.run, in its simplest form,
 * one that returns None from write() and flush(), i.e. plays at once.)
 */
public interface AudioSink {
    /**
     * Plays one chunk (at most 1920 bytes). Should not block: the call paces
     * writes in real time itself (one chunk per chunk duration), so a sink
     * with a little buffer (an AudioTrack in non-blocking mode) never fills.
     * {@code responseId} is the response the audio belongs to, or null when
     * unknown or when no listener was given. Called from one thread, outside
     * the call's lock: a write that does block delays only later writes, and
     * {@link #flush()} may arrive from another thread while it is blocked.
     */
    void write(byte[] pcm, String responseId) throws Exception;

    /**
     * Discards whatever was written and has not played yet (barge-in, end of
     * call). Must not block. May be called from any thread, also during a
     * write(); when it was, it is called once more after that write returns.
     */
    void flush() throws Exception;
}
