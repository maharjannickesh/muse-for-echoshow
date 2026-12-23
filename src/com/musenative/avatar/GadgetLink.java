package com.musenative.avatar;

import com.musenative.noise.CipherState;
import com.musenative.noise.Envelope;
import com.musenative.noise.NoiseSession;
import com.musenative.noise.NoiseTransport;
import com.musenative.noise.NoiseXX;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.util.List;

/**
 * A short-lived Noise connection of its own for Gadget API reads, one request
 * at a time, read on the calling thread (no reader thread).
 *
 * Why not the call's {@link NoiseSession}: its request() addresses every frame
 * to the daemon (SERVICE_DAEMON) and drops reply headers, while the avatar
 * lives on the Gadget API (SERVICE_GADGET) and its download needs the ETag and
 * Content-Range. The Linux SDK also runs its service and a voice call on two
 * sessions at once, so a second connection is how the SDK itself works. This
 * one never touches the call's cipher or nonce.
 *
 * Not thread safe: one thread uses it, then closes it. Any failure leaves it
 * closed (a half-read reply cannot be resynchronised).
 */
public final class GadgetLink implements GadgetApi, Closeable {
    private final NoiseSession.Wire wire;
    private final NoiseSession.OwnerGuard guard;
    private NoiseTransport transport;
    private boolean closed;

    private GadgetLink(NoiseSession.Wire wire, NoiseSession.OwnerGuard guard) {
        this.wire = wire;
        this.guard = guard;
    }

    /** Runs the Noise XX handshake on an upgraded connection (as NoiseSession.open does). Closes the wire on failure. */
    public static GadgetLink open(NoiseSession.Wire wire, NoiseSession.OwnerGuard guard, int handshakeTimeoutMillis)
        throws IOException {
        GadgetLink link = new GadgetLink(wire, guard);
        try {
            if (!link.owned()) throw new IOException("this session's pairing is gone; no handshake for it");
            wire.setReadTimeout(Math.max(1, handshakeTimeoutMillis));
            NoiseXX.Initiator initiator = new NoiseXX.Initiator(NoiseXX.RANDOM_KEYS);
            initiator.initialize();
            wire.send(initiator.writeMessage1());
            byte[] msg2 = wire.receive();
            if (msg2 == null) throw new IOException("Noise handshake got a text frame");
            initiator.readMessage2(msg2);
            if (!link.owned()) throw new IOException("this session's pairing is gone; no handshake for it");
            wire.send(initiator.writeMessage3());
            CipherState[] ciphers = initiator.split();
            link.transport = new NoiseTransport(ciphers[0], ciphers[1]);
            return link;
        } catch (IOException e) {
            link.close();
            throw e;
        } catch (RuntimeException e) {
            link.close();
            throw new IOException("Noise handshake failed: " + e.getMessage(), e);
        }
    }

    private boolean owned() {
        return guard == null || guard.owned();
    }

    @Override
    public Reply get(String path, List<Envelope.Header> headers, int maxBody, long timeoutMillis)
        throws IOException {
        if (closed) throw new IOException("link closed");
        if (!owned()) {
            close();
            throw new IOException("this session's pairing is gone; nothing more is sent on it");
        }
        long deadline = System.nanoTime() + timeoutMillis * 1000000L;
        try {
            NoiseTransport.EncryptedFrames sent = transport.encryptHttpRequest("GET", path, new byte[0],
                Envelope.SERVICE_GADGET, headers);
            for (byte[] frame : sent.frames) wire.send(frame);
            int status = 0;
            List<Envelope.Header> replyHeaders = null;
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            while (true) {
                long left = (deadline - System.nanoTime()) / 1000000L;
                if (left <= 0) throw new IOException("request timed out");
                wire.setReadTimeout((int) Math.min(left, Integer.MAX_VALUE));
                byte[] raw = wire.receive();
                if (raw == null) continue;   // a text frame on the Noise connection is ignored
                Envelope.ServiceFrame frame = transport.decryptFrame(raw);
                if (frame == null || frame.streamId != sent.streamId) continue;
                if (frame.kind == Envelope.KIND_RESET) throw new IOException("stream reset: " + frame.reason);
                if (frame.kind == Envelope.KIND_RESPONSE) {
                    if (status != 0 || frame.status < 100 || frame.status > 599) {
                        throw new IOException("invalid or duplicate response head");
                    }
                    status = frame.status;
                    replyHeaders = frame.headers;
                } else if (!(frame.kind == Envelope.KIND_BODY_CHUNK && status != 0)) {
                    throw new IOException("response body before head");
                }
                if ((long) body.size() + frame.body.length > maxBody) throw new IOException("response too large");
                body.write(frame.body, 0, frame.body.length);
                if (frame.endBody) return new Reply(status, replyHeaders, body.toByteArray());
            }
        } catch (IOException e) {
            close();
            throw e;
        } catch (RuntimeException e) {
            close();
            throw new IOException("Gadget API request failed: " + e.getMessage(), e);
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        wire.close();
    }
}
