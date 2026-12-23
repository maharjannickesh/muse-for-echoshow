package com.musenative.noise;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One voice-only Noise connection to a VM: handshake, a reader thread that
 * routes frames to request streams, and a send lock that keeps ciphertext in
 * nonce order. Port of the parts of linux/src/musegadget/link_client.py
 * (LinkSession with register_device=False) and streaming.py (StreamingRequest)
 * that a voice call uses. No control stream and no link.register.
 */
public final class NoiseSession {
    public static final String NOISE_PATH = "/v1/noise";
    public static final int HANDSHAKE_TIMEOUT_S = 20;
    public static final int PING_INTERVAL_S = 20;
    public static final int REQUEST_TIMEOUT_S = 60;
    public static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    public static final int MAX_INLINE_REQUEST_BYTES = 64 * 1024;
    public static final int MAX_BUFFER_BYTES = 2 * 1024 * 1024;
    public static final int MAX_BUFFER_CHUNKS = 256;
    public static final int MAX_ERROR_BYTES = 64 * 1024;
    public static final int MAX_SEND_BYTES = 64 * 1024;

    /** The byte pipe under the session: WebSocket binary messages. */
    public interface Wire {
        void send(byte[] message) throws IOException;

        /** Next message; null for a text message. */
        byte[] receive() throws IOException;

        void setReadTimeout(int millis) throws IOException;

        void close();
    }

    /** Optional on a Wire: lets an idle session be checked for a live peer without sending a request. */
    public interface Probe {
        void ping() throws IOException;

        long lastReceivedNanos();
    }

    /** Whether the pairing this session acts for is still the saved one (Python: owner_guard). */
    public interface OwnerGuard {
        boolean owned();
    }

    /** Runs under the send lock right before encryption; throwing cancels the send without using a nonce. */
    public interface SendCheck {
        void check();
    }

    /** A request refused with a non-2xx status (Python: streaming.HTTPStatusError). */
    public static final class HttpStatusException extends IOException {
        public final int status;
        public final byte[] body;

        HttpStatusException(int status, byte[] body) {
            super("request refused: HTTP " + status);
            this.status = status;
            this.body = body;
        }
    }

    /** Status and whole body of a buffered request. */
    public static final class Response {
        public final int status;
        public final byte[] body;

        Response(int status, byte[] body) {
            this.status = status;
            this.body = body;
        }

        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    /** A stream's own state refused a send, found under the send lock. */
    private static final class StreamStateException extends RuntimeException {
        StreamStateException(String message) {
            super(message);
        }
    }

    private interface FrameHandler {
        void onFrame(Envelope.ServiceFrame frame);

        void fail(IOException error);
    }

    private interface Encryptor<T> {
        T encrypt();
    }

    private final Wire wire;
    private final OwnerGuard guard;
    private final ReentrantLock sendLock = new ReentrantLock();
    private final Map<Long, FrameHandler> requests = new ConcurrentHashMap<Long, FrameHandler>();
    private NoiseTransport transport;
    private volatile boolean closed;
    private Thread reader;

    private NoiseSession(Wire wire, OwnerGuard guard) {
        this.wire = wire;
        this.guard = guard;
    }

    /** JavaScript encodeURIComponent, as link_client.noise_url quotes the VM id. */
    static String uriComponent(String value, boolean keepMarks) {
        try {
            String s = URLEncoder.encode(value, "UTF-8").replace("+", "%20");
            if (keepMarks) {
                s = s.replace("%21", "!").replace("%7E", "~").replace("%27", "'").replace("%28", "(")
                    .replace("%29", ")");   // '*' is already kept
            } else {
                s = s.replace("*", "%2A").replace("%7E", "~");
            }
            return s;
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** link_client.validate_app_id: "hatch-web" or a positive int64 in decimal. */
    public static String validateAppId(String appId) {
        if ("hatch-web".equals(appId)) return appId;
        if (appId != null && !appId.isEmpty() && appId.length() <= 19) {
            boolean digits = true;
            for (int i = 0; i < appId.length(); i++) {
                char c = appId.charAt(i);
                if (c < '0' || c > '9') digits = false;
            }
            if (digits) {
                try {
                    long v = Long.parseLong(appId);
                    if (v > 0) return Long.toString(v);
                } catch (NumberFormatException e) {
                    // falls through
                }
            }
        }
        throw new IllegalArgumentException("app ID must be a positive int64 or hatch-web");
    }

    /** Path and query of the Noise upgrade: /v1/noise?vm_id=...[&app_id=...] (link_client.noise_url). */
    public static String noiseResource(String vmId, String appId) {
        String resource = NOISE_PATH + "?vm_id=" + uriComponent(vmId, true);
        if (appId != null) resource += "&app_id=" + uriComponent(validateAppId(appId), false);
        return resource;
    }

    /**
     * Runs the Noise XX handshake on an upgraded connection and starts the
     * reader. The bearer already authenticated the device at the upgrade;
     * message 3 carries an empty payload.
     */
    public static NoiseSession open(Wire wire, OwnerGuard guard) throws IOException {
        return open(wire, guard, HANDSHAKE_TIMEOUT_S * 1000, NoiseXX.RANDOM_KEYS);
    }

    /** As {@link #open(Wire, OwnerGuard)} with a shorter limit on the handshake's one read. */
    public static NoiseSession open(Wire wire, OwnerGuard guard, int handshakeTimeoutMillis) throws IOException {
        return open(wire, guard, Math.max(1, Math.min(handshakeTimeoutMillis, HANDSHAKE_TIMEOUT_S * 1000)),
            NoiseXX.RANDOM_KEYS);
    }

    static NoiseSession open(Wire wire, OwnerGuard guard, int handshakeTimeoutMillis, NoiseXX.KeySource keys)
        throws IOException {
        final NoiseSession session = new NoiseSession(wire, guard);
        try {
            if (!session.owned()) throw new IOException("this session's pairing is gone; no handshake for it");
            wire.setReadTimeout(handshakeTimeoutMillis);
            NoiseXX.Initiator initiator = new NoiseXX.Initiator(keys);
            initiator.initialize();
            wire.send(initiator.writeMessage1());
            byte[] msg2 = wire.receive();
            if (msg2 == null) throw new IOException("Noise handshake got a text frame");
            initiator.readMessage2(msg2);
            if (!session.owned()) throw new IOException("this session's pairing is gone; no handshake for it");
            wire.send(initiator.writeMessage3());
            CipherState[] ciphers = initiator.split();
            session.transport = new NoiseTransport(ciphers[0], ciphers[1]);
            wire.setReadTimeout(0);
        } catch (IOException e) {
            session.closed = true;
            wire.close();
            throw e;
        } catch (RuntimeException e) {
            session.closed = true;
            wire.close();
            throw new IOException("Noise handshake failed: " + e.getMessage(), e);
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                session.readLoop();
            }
        }, "muse-noise-reader");
        t.setDaemon(true);
        session.reader = t;
        t.start();
        return session;
    }

    public boolean owned() {
        return guard == null || guard.owned();
    }

    public boolean isClosed() {
        return closed;
    }

    /** Whether {@link #ping()} and {@link #lastReceivedNanos()} mean anything on this session's wire. */
    public boolean canProbe() {
        return wire instanceof Probe;
    }

    /** A transport-level ping (no Noise nonce used). Does nothing on a wire that cannot probe. */
    public void ping() throws IOException {
        if (wire instanceof Probe) ((Probe) wire).ping();
    }

    /** When the peer was last heard from at all (System.nanoTime()); now, on a wire that cannot probe. */
    public long lastReceivedNanos() {
        return wire instanceof Probe ? ((Probe) wire).lastReceivedNanos() : System.nanoTime();
    }

    private void readLoop() {
        try {
            while (true) {
                byte[] raw = wire.receive();
                if (raw == null) continue;   // a text frame on the Noise connection is ignored
                Envelope.ServiceFrame frame = transport.decryptFrame(raw);
                if (frame == null) continue;
                FrameHandler handler = requests.get(Long.valueOf(frame.streamId));
                if (handler != null) handler.onFrame(frame);
            }
        } catch (IOException e) {
            // connection closed
        } catch (RuntimeException e) {
            // a frame that doesn't decrypt or parse ends the session
        } finally {
            closed = true;
            failAll("session ended");
        }
    }

    private void failAll(String why) {
        IOException error = new IOException(why);
        for (FrameHandler handler : new ArrayList<FrameHandler>(requests.values())) handler.fail(error);
    }

    /**
     * Encryption advances the Noise nonce, so the lock is taken BEFORE
     * encrypting: concurrent requests cannot reorder ciphertext. A send that
     * fails part way leaves delivery ambiguous, so the session is closed and
     * the cipher never reused.
     */
    private <T> T sendEncrypted(Encryptor<T> encryptor, SendCheck check) throws IOException {
        sendLock.lock();
        try {
            if (closed) throw new IOException("session closed");
            if (!owned()) throw new IOException("this session's pairing is gone; nothing more is sent on it");
            if (check != null) check.check();   // no nonce consumed: a stale stream need not fail the session
            try {
                T result = encryptor.encrypt();
                List<byte[]> frames = result instanceof NoiseTransport.EncryptedFrames
                    ? ((NoiseTransport.EncryptedFrames) result).frames : castFrames(result);
                for (byte[] frame : frames) wire.send(frame);
                return result;
            } catch (IOException e) {
                sendFailed();
                throw e;
            } catch (RuntimeException e) {
                sendFailed();
                throw e;
            }
        } finally {
            sendLock.unlock();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<byte[]> castFrames(Object result) {
        return (List<byte[]>) result;
    }

    private void sendFailed() {
        closed = true;
        failAll("send failed");
        wire.close();
    }

    /** Opens a duplex request: the head goes now, the body as {@link StreamingRequest#sendBody} chunks. */
    public StreamingRequest streamRequest(final String method, final String path,
                                          final List<Envelope.Header> headers) throws IOException {
        return streamRequest(method, path, headers, Envelope.SERVICE_DAEMON);
    }

    /** As above, to the named VM service (Envelope.SERVICE_GADGET for the Gadget API's control stream). */
    public StreamingRequest streamRequest(final String method, final String path,
                                          final List<Envelope.Header> headers, final int service) throws IOException {
        final StreamingRequest[] holder = new StreamingRequest[1];
        try {
            sendEncrypted(new Encryptor<NoiseTransport.EncryptedFrames>() {
                @Override
                public NoiseTransport.EncryptedFrames encrypt() {
                    NoiseTransport.EncryptedFrames enc = transport.startStreamRequest(method, path,
                        service, headers);
                    holder[0] = new StreamingRequest(enc.streamId);
                    holder[0].service = service;
                    requests.put(Long.valueOf(enc.streamId), holder[0]);
                    return enc;
                }
            }, null);
        } catch (IOException e) {
            if (holder[0] != null) requests.remove(Long.valueOf(holder[0].streamId));
            throw e;
        } catch (RuntimeException e) {
            if (holder[0] != null) requests.remove(Long.valueOf(holder[0].streamId));
            throw e;
        }
        return holder[0];
    }

    /** A buffered request for a small reply (the call's end-call). Bodies over 64 KiB are not supported here. */
    public Response request(final String method, final String path, final byte[] body,
                            final List<Envelope.Header> headers, long timeoutMillis)
        throws IOException, InterruptedException {
        return request(method, path, body, headers, timeoutMillis, Envelope.SERVICE_DAEMON);
    }

    /** As above, to the named VM service (Envelope.SERVICE_GADGET for /api/gadget/...). */
    public Response request(final String method, final String path, final byte[] body,
                            final List<Envelope.Header> headers, long timeoutMillis, final int service)
        throws IOException, InterruptedException {
        if (body.length > MAX_INLINE_REQUEST_BYTES) throw new IllegalArgumentException("request body over 64 KiB");
        final Buffered request = new Buffered();
        final long[] streamId = {-1};
        boolean completed = false;
        try {
            sendEncrypted(new Encryptor<NoiseTransport.EncryptedFrames>() {
                @Override
                public NoiseTransport.EncryptedFrames encrypt() {
                    NoiseTransport.EncryptedFrames enc = transport.encryptHttpRequest(method, path, body,
                        service, headers);
                    streamId[0] = enc.streamId;
                    requests.put(Long.valueOf(enc.streamId), request);
                    return enc;
                }
            }, null);
            Response response = request.await(timeoutMillis);
            completed = true;
            return response;
        } finally {
            if (streamId[0] >= 0) {
                requests.remove(Long.valueOf(streamId[0]));
                if (!completed && !closed) {
                    try {
                        reset(streamId[0], "request ended");
                    } catch (IOException e) {
                        // could not reset the abandoned request
                    } catch (RuntimeException e) {
                        // same
                    }
                }
            }
        }
    }

    private void reset(final long streamId, final String reason) throws IOException {
        sendEncrypted(new Encryptor<List<byte[]>>() {
            @Override
            public List<byte[]> encrypt() {
                return transport.encryptReset(streamId, Envelope.SERVICE_DAEMON, reason, Envelope.RESET_CANCELLED);
            }
        }, null);
    }

    /** Ends the connection (WebSocket close handshake, at most two seconds). */
    public void close() {
        closed = true;
        failAll("session ended");
        wire.close();
        Thread t = reader;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static final class Buffered implements FrameHandler {
        private int status;
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private boolean done;
        private IOException error;

        @Override
        public synchronized void fail(IOException e) {
            if (done) return;
            done = true;
            error = e;
            notifyAll();
        }

        @Override
        public synchronized void onFrame(Envelope.ServiceFrame frame) {
            if (done) return;
            if (frame.kind == Envelope.KIND_RESET) {
                fail(new IOException("stream reset: " + frame.reason));
                return;
            }
            if (frame.kind == Envelope.KIND_RESPONSE) {
                if (status != 0 || frame.status < 100 || frame.status > 599) {
                    fail(new IOException("invalid or duplicate response head"));
                    return;
                }
                status = frame.status;
            } else if (!(frame.kind == Envelope.KIND_BODY_CHUNK && status != 0)) {
                fail(new IOException("response body before head"));
                return;
            }
            if (body.size() + frame.body.length > MAX_RESPONSE_BYTES) {
                fail(new IOException("response too large"));
                return;
            }
            body.write(frame.body, 0, frame.body.length);
            if (frame.endBody) {
                done = true;
                notifyAll();
            }
        }

        synchronized Response await(long timeoutMillis) throws IOException, InterruptedException {
            long deadline = System.nanoTime() + timeoutMillis * 1000000L;
            while (!done) {
                long ms = (deadline - System.nanoTime()) / 1000000L;
                if (ms <= 0) throw new IOException("request timed out");
                wait(ms);
            }
            if (error != null) throw error;
            return new Response(status, body.toByteArray());
        }
    }

    /**
     * One request with independent upload and download lifetimes and a single
     * reader. Receive buffers are bounded; an overflow fails the stream rather
     * than dropping audio silently. Port of streaming.StreamingRequest.
     */
    public final class StreamingRequest implements FrameHandler {
        public final long streamId;
        volatile int service = Envelope.SERVICE_DAEMON;
        private final ArrayDeque<byte[]> chunks = new ArrayDeque<byte[]>();
        private int bufferedBytes;
        private int status = -1;
        private IOException error;
        private boolean ended;
        private boolean closedLocal;
        private volatile boolean inputClosed;
        private volatile boolean inputEofSent;
        private boolean closeComplete;
        private final Object endLock = new Object();

        StreamingRequest(long streamId) {
            this.streamId = streamId;
        }

        public synchronized boolean ended() {
            return ended;
        }

        /** The response status, or -1 before the head has arrived. */
        public synchronized int status() {
            return status;
        }

        @Override
        public synchronized void fail(IOException e) {
            // Chunks already received stay: the reader gets them before the error.
            if (error == null) error = e;
            notifyAll();
        }

        @Override
        public synchronized void onFrame(Envelope.ServiceFrame frame) {
            if (closedLocal || error != null) return;
            if (ended) {
                fail(new IOException("response data after EOF"));
                return;
            }
            if (frame.kind == Envelope.KIND_RESET) {
                fail(new IOException("request stream reset"));
                return;
            }
            if (frame.kind == Envelope.KIND_RESPONSE) {
                if (status != -1 || frame.status < 100 || frame.status > 599) {
                    fail(new IOException("invalid or duplicate response head"));
                    return;
                }
                status = frame.status;
            } else if (!(frame.kind == Envelope.KIND_BODY_CHUNK && status != -1)) {
                fail(new IOException("response body before head"));
                return;
            }
            byte[] data = frame.body;
            if (data.length > 0) {
                if (bufferedBytes + data.length > MAX_BUFFER_BYTES || chunks.size() >= MAX_BUFFER_CHUNKS) {
                    fail(new IOException("response stream buffer full"));
                    return;
                }
                chunks.add(data);
                bufferedBytes += data.length;
            }
            ended = frame.endBody;
            notifyAll();
        }

        private void check() throws IOException {
            if (error != null) throw error;
            if (closedLocal) throw new IOException("request stream closed");
        }

        /** Waits for the response head; a non-2xx status raises with up to 64 KiB of its body. */
        public int waitResponse() throws IOException, InterruptedException {
            synchronized (this) {
                while (status == -1) {
                    check();
                    wait();
                }
                check();
                if (status >= 200 && status < 300) return status;
            }
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            while (body.size() < MAX_ERROR_BYTES) {
                byte[] chunk = read();
                if (chunk == null) break;
                body.write(chunk, 0, Math.min(chunk.length, MAX_ERROR_BYTES - body.size()));
            }
            throw new HttpStatusException(status(), body.toByteArray());
        }

        /** Next nonempty chunk, or null at clean EOF. Chunks received before a failure come first. */
        public byte[] read() throws IOException, InterruptedException {
            try {
                return read(-1);
            } catch (TimeoutException e) {
                throw new IllegalStateException(e);
            }
        }

        /** As {@link #read()}, giving up at {@code deadlineNanos} (System.nanoTime), or never if negative. */
        public synchronized byte[] read(long deadlineNanos) throws IOException, InterruptedException,
            TimeoutException {
            while (true) {
                if (!chunks.isEmpty() && !closedLocal) {
                    byte[] chunk = chunks.poll();
                    bufferedBytes -= chunk.length;
                    return chunk;
                }
                check();
                if (ended) return null;
                if (deadlineNanos < 0) {
                    wait();
                } else {
                    long ms = (deadlineNanos - System.nanoTime()) / 1000000L;
                    if (ms <= 0) throw new TimeoutException("stream read timed out");
                    wait(ms);
                }
            }
        }

        /** Sends one body chunk now. {@code check} runs under the send lock, before encryption. */
        public void sendBody(final byte[] data, final SendCheck check) throws IOException {
            synchronized (this) {
                check();
            }
            if (inputClosed) throw new IOException("request body already closed");
            if (data.length > MAX_SEND_BYTES) throw new IllegalArgumentException("request chunk exceeds 64 KiB");
            try {
                sendChunk(data, false, check);
            } catch (StreamStateException e) {
                throw new IOException(e.getMessage());
            }
        }

        private void sendChunk(final byte[] data, final boolean endBody, final SendCheck check) throws IOException {
            sendEncrypted(new Encryptor<List<byte[]>>() {
                @Override
                public List<byte[]> encrypt() {
                    return transport.encryptBodyChunk(streamId, data, service, endBody);
                }
            }, new SendCheck() {
                @Override
                public void check() {
                    synchronized (StreamingRequest.this) {
                        if (error != null) throw new StreamStateException(error.getMessage());
                        if (closedLocal) throw new StreamStateException("request stream closed");
                    }
                    if (inputEofSent) throw new StreamStateException("request body already closed");
                    if (check != null) check.check();
                }
            });
            if (endBody) inputEofSent = true;
        }

        /** Ends the upload only; the response keeps flowing. */
        public void halfClose() throws IOException {
            inputClosed = true;
            synchronized (endLock) {
                synchronized (this) {
                    check();
                }
                if (!inputEofSent) {
                    try {
                        sendChunk(new byte[0], true, null);
                    } catch (StreamStateException e) {
                        throw new IOException(e.getMessage());
                    }
                }
            }
        }

        /** Closes the stream: a reset unless both directions already ended. */
        public void close() throws IOException {
            synchronized (this) {
                if (closeComplete) return;
                closedLocal = true;
                chunks.clear();
                bufferedBytes = 0;
                notifyAll();
            }
            synchronized (endLock) {
                boolean finished;
                synchronized (this) {
                    if (closeComplete) return;
                    finished = ended && inputEofSent;
                }
                if (!finished) reset(streamId, "client closed stream");
                synchronized (this) {
                    closeComplete = true;
                }
                requests.remove(Long.valueOf(streamId));
            }
        }
    }
}
