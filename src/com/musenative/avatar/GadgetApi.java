package com.musenative.avatar;

import com.musenative.noise.Envelope;

import java.io.IOException;
import java.util.List;

/**
 * One buffered GET on the VM's Gadget API (Noise ServiceType::Gadget, 6), with
 * the reply's headers (the still's ETag, Content-Range, Retry-After), which
 * {@code NoiseSession.request} does not return. {@link GadgetLink} is the
 * implementation; a shared session can implement it later.
 */
public interface GadgetApi {
    /** A reply's status, headers and whole body. */
    final class Reply {
        public final int status;
        public final List<Envelope.Header> headers;
        public final byte[] body;

        public Reply(int status, List<Envelope.Header> headers, byte[] body) {
            this.status = status;
            this.headers = headers;
            this.body = body;
        }

        /** The first header of that name (case-insensitive), or "". */
        public String header(String name) {
            if (headers != null) {
                for (Envelope.Header h : headers) {
                    if (h.key != null && h.key.equalsIgnoreCase(name)) return h.value == null ? "" : h.value;
                }
            }
            return "";
        }
    }

    /**
     * @param maxBody a larger reply fails with an IOException
     * @throws IOException the request did not complete; the connection may be unusable afterwards
     */
    Reply get(String path, List<Envelope.Header> headers, int maxBody, long timeoutMillis) throws IOException;
}
