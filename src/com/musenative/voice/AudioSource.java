package com.musenative.voice;

/**
 * Live microphone capture, supplied by the app: PCM16LE, mono, 24 kHz.
 * (Python: the async frame iterator passed to VoiceCall.run with realtime_input=True.)
 */
public interface AudioSource {
    /**
     * Blocks until the next frame is captured and returns it: 2 to 1920 bytes
     * (1 to 960 samples, an even byte count); 960 samples every 40 ms is the
     * expected shape. The call does not pace live frames, it sends each as it
     * arrives, and it drops frames captured while the microphone is gated
     * (half duplex playback, server hold), so return in real time and never
     * replay a backlog. Returning null means the capture ended; the call then
     * sends paced silence until it ends. Should return promptly (within a
     * frame) or throw InterruptedException when the calling thread is
     * interrupted at the end of the call.
     */
    byte[] nextFrame() throws Exception;
}
