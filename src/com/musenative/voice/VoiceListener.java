package com.musenative.voice;

import java.util.List;

/**
 * The call's lifecycle, transcript and accepted audio (Python: the on_event
 * callback and its VoiceEvent types in voice_call.py). Callbacks run on the
 * call's own threads while it holds its state lock: return quickly and do
 * not block. Calling bargeIn() or end() from a callback is allowed.
 * An exception thrown from a callback ends the call.
 */
public interface VoiceListener {
    /** hatch.voice.session arrived: the call is admitted and the microphone opens. (Not a Python event.) */
    default void onReady(String sessionId, String threadId) {}

    /** ResponseStarted: Muse opened a response. */
    default void onResponseStarted(String responseId) {}

    /** TranscriptDelta: more of the words Muse speaks. */
    default void onTranscriptDelta(String responseId, String text) {}

    /** TranscriptDone: the whole transcript of one stretch of Muse's speech. */
    default void onTranscriptDone(String responseId, String text) {}

    /** ResponseDone: status as reported ("completed", "cancelled", ...) or null. */
    default void onResponseDone(String responseId, String status) {}

    /** AudioChunk: reply PCM accepted for playback, before the sink gets it. {@code sampleOffset} counts samples of this response delivered before this chunk. */
    default void onAudio(String responseId, int sampleOffset, byte[] pcm) {}

    /** Working: whether Muse is working on a caller turn. */
    default void onWorking(boolean working) {}

    /** InputSuppressed: the server suppressed the current caller input. */
    default void onInputSuppressed() {}

    /** PlaybackFlushed: queued audio was discarded; the responses it belonged to, in playback order. */
    default void onPlaybackFlushed(List<String> responseIds) {}
}
