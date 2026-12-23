package com.musenative.noise;

/** A violated Noise handshake or transport state machine (Python: NoiseProtocolError). */
public class NoiseProtocolException extends RuntimeException {
    public NoiseProtocolException(String message) {
        super(message);
    }

    public NoiseProtocolException(String message, Throwable cause) {
        super(message, cause);
    }
}
