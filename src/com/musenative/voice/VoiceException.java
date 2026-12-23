package com.musenative.voice;

/** Why a call could not start, or how it failed. */
public final class VoiceException extends Exception {
    public enum Kind {
        /** No device token or node id in the store. */
        NOT_PAIRED,
        /** GET /fetch_vms got no usable answer (network, 5xx, bad body). Retry later. */
        LOOKUP_FAILED,
        /** The device token (fetch_vms 401) or the VM bearer (upgrade 401) was refused: refresh the token. */
        AUTH_REJECTED,
        /** The upgrade answered 403. */
        FORBIDDEN,
        /** The account lists no VM this device can call. */
        NO_VM,
        /** The edge answered 502/503/504: the VM is suspended or unreachable (MuseApi.wakeVm, then retry). */
        VM_UNREACHABLE,
        /** TLS, WebSocket or Noise handshake failed, or timed out. */
        CONNECT_FAILED,
        /** /voice/realtime answered a non-2xx status ({@link #status}). */
        CALL_REFUSED,
        /** The server broke the voice protocol (Python ValueError), or a buffer bound was hit. */
        PROTOCOL,
        /** The connection or the voice session ended unexpectedly (Python ConnectionError). */
        CONNECTION,
        /** Readiness or worker shutdown timed out (Python TimeoutError). */
        TIMEOUT,
        /** The AudioSource, AudioSink or a listener threw. */
        LOCAL,
        /** The call ran, but /voice/end-call was not acknowledged. */
        END_CALL_FAILED
    }

    public final Kind kind;
    /** HTTP status when one is known, else 0. */
    public final int status;

    public VoiceException(Kind kind, String message, int status, Throwable cause) {
        super(message, cause);
        this.kind = kind;
        this.status = status;
    }

    public VoiceException(Kind kind, String message) {
        this(kind, message, 0, null);
    }
}
