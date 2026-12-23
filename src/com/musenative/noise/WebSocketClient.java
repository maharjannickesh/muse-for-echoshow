package com.musenative.noise;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import javax.net.ssl.SSLSocket;

/**
 * Minimal RFC 6455 client: masked client frames, binary messages, fragmented
 * messages, ping/pong, close. No extensions (the Python client connects with
 * compression=None), no redirects (a 3xx is an upgrade failure).
 * One reader thread; any number of senders.
 */
public final class WebSocketClient implements NoiseSession.Wire, NoiseSession.Probe {
    /** Largest inbound message, as the Python client's max_size. */
    public static final int MAX_MESSAGE_BYTES = 128 * 1024;
    private static final int MAX_HEAD_BYTES = 16 * 1024;
    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    /** The server answered the upgrade with something other than 101. */
    public static final class UpgradeException extends IOException {
        public final int status;

        public UpgradeException(int status) {
            super("WebSocket upgrade refused: HTTP " + status);
            this.status = status;
        }
    }

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final SecureRandom random = new SecureRandom();
    private final Object writeLock = new Object();
    private final Object stateLock = new Object();
    private boolean closeSent;
    private boolean peerClosed;
    private volatile long lastPongNanos = System.nanoTime();
    private volatile long lastReceivedNanos = System.nanoTime();
    private Thread keepalive;

    private WebSocketClient(Socket socket, InputStream in, OutputStream out) {
        this.socket = socket;
        this.in = in;
        this.out = out;
    }

    /** wss://host:port + resource, verified against the platform trust store ({@link Tls}). */
    public static WebSocketClient connectTls(String host, int port, String resource, Map<String, String> headers,
                                             int timeoutMs) throws IOException {
        long deadline = System.nanoTime() + timeoutMs * 1000000L;
        Socket raw = new Socket();
        try {
            raw.connect(new InetSocketAddress(host, port), timeoutMs);
            raw.setSoTimeout(remaining(deadline));
            SSLSocket tls = (SSLSocket) Tls.socketFactory().createSocket(raw, host, port, true);
            Tls.secure(tls);
            tls.startHandshake();
            return upgrade(tls, port == 443 ? host : host + ":" + port, resource, headers, deadline);
        } catch (IOException e) {
            closeQuietly(raw);
            throw e;
        } catch (RuntimeException e) {
            closeQuietly(raw);
            throw e;
        }
    }

    /** ws:// without TLS. For loopback tests only; never used for a real server. */
    public static WebSocketClient connectPlain(String host, int port, String resource, Map<String, String> headers,
                                               int timeoutMs) throws IOException {
        long deadline = System.nanoTime() + timeoutMs * 1000000L;
        Socket raw = new Socket();
        try {
            raw.connect(new InetSocketAddress(host, port), timeoutMs);
            return upgrade(raw, port == 80 ? host : host + ":" + port, resource, headers, deadline);
        } catch (IOException e) {
            closeQuietly(raw);
            throw e;
        }
    }

    private static int remaining(long deadline) throws IOException {
        long ms = (deadline - System.nanoTime()) / 1000000L;
        if (ms <= 0) throw new java.net.SocketTimeoutException("WebSocket open timed out");
        return (int) ms;
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // nothing to do
        }
    }

    private static WebSocketClient upgrade(Socket socket, String hostHeader, String resource,
                                           Map<String, String> headers, long deadline) throws IOException {
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(remaining(deadline));
        InputStream in = new BufferedInputStream(socket.getInputStream(), 16 * 1024);
        OutputStream out = socket.getOutputStream();
        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(nonce);
        String key = Base64.getEncoder().encodeToString(nonce);
        StringBuilder req = new StringBuilder();
        req.append("GET ").append(resource).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(hostHeader).append("\r\n");
        req.append("Upgrade: websocket\r\nConnection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
        req.append("Sec-WebSocket-Version: 13\r\n");
        if (headers != null) {
            for (Map.Entry<String, String> h : headers.entrySet()) {
                String name = h.getKey(), value = h.getValue();
                if (name.indexOf('\r') >= 0 || name.indexOf('\n') >= 0 || name.indexOf(':') >= 0
                    || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
                    throw new IllegalArgumentException("invalid header");
                }
                req.append(name).append(": ").append(value).append("\r\n");
            }
        }
        req.append("\r\n");
        out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();

        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
            socket.setSoTimeout(remaining(deadline));
            int b = in.read();
            if (b < 0) throw new EOFException("connection closed during WebSocket upgrade");
            head.write(b);
            if (head.size() > MAX_HEAD_BYTES) throw new IOException("WebSocket upgrade response too large");
            state = (b == '\r' && (state == 0 || state == 2)) || (b == '\n' && (state == 1 || state == 3))
                ? state + 1 : (b == '\r' ? 1 : 0);
        }
        String[] lines = new String(head.toByteArray(), StandardCharsets.ISO_8859_1).split("\r\n");
        String[] statusLine = lines[0].split(" ", 3);
        int status;
        try {
            if (statusLine.length < 2 || !statusLine[0].startsWith("HTTP/1.1")) throw new NumberFormatException();
            status = Integer.parseInt(statusLine[1]);
        } catch (NumberFormatException e) {
            closeQuietly(socket);
            throw new IOException("invalid WebSocket upgrade response");
        }
        if (status != 101) {
            closeQuietly(socket);
            throw new UpgradeException(status);
        }
        String upgrade = null, connection = null, accept = null, extensions = null;
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon <= 0) continue;
            String name = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = lines[i].substring(colon + 1).trim();
            if (name.equals("upgrade")) upgrade = value;
            else if (name.equals("connection")) connection = value;
            else if (name.equals("sec-websocket-accept")) accept = value;
            else if (name.equals("sec-websocket-extensions")) extensions = value;
        }
        String expected;
        try {
            expected = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                .digest((key + GUID).getBytes(StandardCharsets.ISO_8859_1)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        if (upgrade == null || !upgrade.equalsIgnoreCase("websocket") || connection == null
            || !connection.toLowerCase(Locale.ROOT).contains("upgrade") || !expected.equals(accept)
            || extensions != null) {
            closeQuietly(socket);
            throw new IOException("invalid WebSocket upgrade response");
        }
        socket.setSoTimeout(0);
        return new WebSocketClient(socket, in, out);
    }

    @Override
    public void setReadTimeout(int millis) throws IOException {
        socket.setSoTimeout(millis);
    }

    /** Sends one unfragmented, masked binary message. */
    @Override
    public void send(byte[] data) throws IOException {
        writeFrame(0x2, data);
    }

    private void writeFrame(int opcode, byte[] payload) throws IOException {
        byte[] mask = new byte[4];
        int n = payload.length;
        byte[] frame;
        int offset;
        if (n < 126) {
            frame = new byte[6 + n];
            frame[1] = (byte) (0x80 | n);
            offset = 2;
        } else if (n < 65536) {
            frame = new byte[8 + n];
            frame[1] = (byte) (0x80 | 126);
            frame[2] = (byte) (n >>> 8);
            frame[3] = (byte) n;
            offset = 4;
        } else {
            frame = new byte[14 + n];
            frame[1] = (byte) (0x80 | 127);
            for (int i = 0; i < 8; i++) frame[2 + i] = (byte) ((long) n >>> (8 * (7 - i)));
            offset = 10;
        }
        frame[0] = (byte) (0x80 | opcode);
        synchronized (writeLock) {
            random.nextBytes(mask);
            System.arraycopy(mask, 0, frame, offset, 4);
            for (int i = 0; i < n; i++) frame[offset + 4 + i] = (byte) (payload[i] ^ mask[i & 3]);
            out.write(frame);
            out.flush();
        }
    }

    private void readFully(byte[] buf, int off, int len) throws IOException {
        while (len > 0) {
            int r = in.read(buf, off, len);
            if (r < 0) throw new EOFException("WebSocket connection closed");
            off += r;
            len -= r;
        }
    }

    private IOException protocolError(int code, String what) {
        sendClose(code);
        markPeerClosed();
        closeQuietly(socket);
        return new IOException("WebSocket protocol error: " + what);
    }

    private void markPeerClosed() {
        synchronized (stateLock) {
            peerClosed = true;
            stateLock.notifyAll();
        }
    }

    /**
     * The next complete message: its bytes for a binary message, null for a
     * text message (callers ignore or reject those). Pings are answered and
     * pongs noted on the way. Throws once the connection is closed.
     */
    @Override
    public byte[] receive() throws IOException {
        ByteArrayOutputStream message = null;
        boolean text = false;
        byte[] head = new byte[8];
        try {
            while (true) {
                readFully(head, 0, 2);
                lastReceivedNanos = System.nanoTime();
                boolean fin = (head[0] & 0x80) != 0;
                if ((head[0] & 0x70) != 0) throw protocolError(1002, "reserved bits");
                int opcode = head[0] & 0x0f;
                boolean masked = (head[1] & 0x80) != 0;
                long len = head[1] & 0x7f;
                if (len == 126) {
                    readFully(head, 0, 2);
                    len = ((head[0] & 0xff) << 8) | (head[1] & 0xff);
                } else if (len == 127) {
                    readFully(head, 0, 8);
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | (head[i] & 0xff);
                    if (len < 0) throw protocolError(1002, "frame length");
                }
                if (masked) throw protocolError(1002, "masked server frame");
                if (opcode >= 8) {
                    if (!fin || len > 125) throw protocolError(1002, "control frame");
                    byte[] payload = new byte[(int) len];
                    readFully(payload, 0, payload.length);
                    if (opcode == 0x8) {
                        int code = payload.length >= 2 ? ((payload[0] & 0xff) << 8) | (payload[1] & 0xff) : 1005;
                        sendClose(1000);
                        throw new EOFException("WebSocket closed by peer (" + code + ")");
                    } else if (opcode == 0x9) {
                        writeFrame(0xA, payload);
                    } else if (opcode == 0xA) {
                        lastPongNanos = System.nanoTime();
                    } else {
                        throw protocolError(1002, "unknown control opcode");
                    }
                    continue;
                }
                if (opcode == 0x0) {
                    if (message == null) throw protocolError(1002, "continuation without a message");
                } else if (opcode == 0x1 || opcode == 0x2) {
                    if (message != null) throw protocolError(1002, "new message inside a fragmented one");
                    message = new ByteArrayOutputStream();
                    text = opcode == 0x1;
                } else {
                    throw protocolError(1002, "unknown opcode");
                }
                if (message.size() + len > MAX_MESSAGE_BYTES) throw protocolError(1009, "message too large");
                byte[] payload = new byte[(int) len];
                readFully(payload, 0, payload.length);
                message.write(payload, 0, payload.length);
                if (fin) return text ? null : message.toByteArray();
            }
        } catch (IOException e) {
            if (!(e instanceof java.net.SocketTimeoutException)) markPeerClosed();
            throw e;
        }
    }

    private void sendClose(int code) {
        synchronized (stateLock) {
            if (closeSent) return;
            closeSent = true;
        }
        try {
            writeFrame(0x8, new byte[] {(byte) (code >>> 8), (byte) code});
        } catch (IOException ignored) {
            // the connection is going away anyway
        } catch (RuntimeException ignored) {
            // same
        }
    }

    /** Sends one ping now; its pong shows up in {@link #lastReceivedNanos()} once a reader sees it. */
    @Override
    public void ping() throws IOException {
        writeFrame(0x9, new byte[0]);
    }

    /** System.nanoTime() of the last frame of any kind read from the peer (the connect time before the first). */
    @Override
    public long lastReceivedNanos() {
        return lastReceivedNanos;
    }

    /**
     * Client pings, as websockets' ping_interval/ping_timeout: a ping every
     * {@code intervalMs}; no pong within {@code timeoutMs} drops the connection.
     */
    public void startKeepalive(final int intervalMs, final int timeoutMs) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    while (true) {
                        Thread.sleep(intervalMs);
                        long sent = System.nanoTime();
                        writeFrame(0x9, new byte[0]);
                        Thread.sleep(timeoutMs);
                        if (lastPongNanos - sent < 0) {
                            closeQuietly(socket);
                            return;
                        }
                    }
                } catch (InterruptedException e) {
                    // closed
                } catch (IOException e) {
                    closeQuietly(socket);
                }
            }
        }, "muse-ws-keepalive");
        t.setDaemon(true);
        synchronized (stateLock) {
            keepalive = t;
        }
        t.start();
    }

    /** Close handshake: sends Close, gives the peer up to two seconds to answer, then drops the socket. */
    @Override
    public void close() {
        Thread k;
        synchronized (stateLock) {
            k = keepalive;
            keepalive = null;
        }
        if (k != null) k.interrupt();
        sendClose(1000);
        synchronized (stateLock) {
            long deadline = System.nanoTime() + 2000000000L;
            while (!peerClosed) {
                long ms = (deadline - System.nanoTime()) / 1000000L;
                if (ms <= 0) break;
                try {
                    stateLock.wait(ms);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        closeQuietly(socket);
    }
}
