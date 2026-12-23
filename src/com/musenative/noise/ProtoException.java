package com.musenative.noise;

/** A malformed Muse Noise protobuf message (Python: noise/_proto.py ProtoError). */
public class ProtoException extends RuntimeException {
    public ProtoException(String message) {
        super(message);
    }
}
