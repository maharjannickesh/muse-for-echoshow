package com.musenative.voice;

/** Internal: a failure the Python raises as ValueError / ConnectionError / TimeoutError, with the same message. */
final class Fault extends RuntimeException {
    final String pyType;

    Fault(String pyType, String message) {
        super(message);
        this.pyType = pyType;
    }

    static Fault value(String message) {
        return new Fault("ValueError", message);
    }

    static Fault connection(String message) {
        return new Fault("ConnectionError", message);
    }

    static Fault timeout(String message) {
        return new Fault("TimeoutError", message);
    }
}
