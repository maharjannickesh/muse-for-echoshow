package com.musenative.noise;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Test-only RFC 6455 server on 127.0.0.1 (plain TCP): the other end of WebSocketClient. */
public final class FakeWsServer implements Closeable {
    public interface Handler {
        void serve(Conn conn) throws Exception;
    }

    public static final class Conn {
        public String requestLine;
        public final Map<String, String> headers = new LinkedHashMap<String, String>();
        public volatile boolean answerPings = true;
        public volatile int pingsSeen;
        public volatile int pongsSeen;
        public volatile int unmaskedFrames;
        public volatile int closeCode = -1;
        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;

        Conn(Socket socket) throws IOException {
            this.socket = socket;
            this.in = new BufferedInputStream(socket.getInputStream());
            this.out = socket.getOutputStream();
        }

        private synchronized void frame(int opcode, boolean fin, byte[] payload, int off, int len) throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.write((fin ? 0x80 : 0) | opcode);
            if (len < 126) {
                b.write(len);
            } else if (len < 65536) {
                b.write(126);
                b.write(len >>> 8);
                b.write(len);
            } else {
                b.write(127);
                for (int i = 7; i >= 0; i--) b.write((int) (((long) len) >>> (8 * i)));
            }
            b.write(payload, off, len);
            out.write(b.toByteArray());
            out.flush();
        }

        public void send(byte[] data) throws IOException {
            frame(0x2, true, data, 0, data.length);
        }

        public void sendText(String text) throws IOException {
            byte[] data = text.getBytes(StandardCharsets.UTF_8);
            frame(0x1, true, data, 0, data.length);
        }

        public void ping() throws IOException {
            frame(0x9, true, new byte[] {1, 2, 3}, 0, 3);
        }

        /** One message in {@code parts} frames, with a ping between the fragments. */
        public void sendFragmented(byte[] data, int parts) throws IOException {
            int size = Math.max(1, data.length / parts);
            int offset = 0;
            boolean first = true;
            while (offset < data.length || first) {
                int n = Math.min(size, data.length - offset);
                boolean last = offset + n >= data.length;
                frame(first ? 0x2 : 0x0, last, data, offset, n);
                if (!last) ping();
                offset += n;
                first = false;
            }
        }

        private void readFully(byte[] buf) throws IOException {
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r < 0) throw new EOFException("client closed");
                off += r;
            }
        }

        /** Next binary message from the client; throws EOFException once it closes. */
        public byte[] receive() throws IOException {
            ByteArrayOutputStream message = new ByteArrayOutputStream();
            while (true) {
                byte[] head = new byte[2];
                readFully(head);
                boolean fin = (head[0] & 0x80) != 0;
                int opcode = head[0] & 0x0f;
                boolean masked = (head[1] & 0x80) != 0;
                long len = head[1] & 0x7f;
                if (len == 126) {
                    byte[] ext = new byte[2];
                    readFully(ext);
                    len = ((ext[0] & 0xff) << 8) | (ext[1] & 0xff);
                } else if (len == 127) {
                    byte[] ext = new byte[8];
                    readFully(ext);
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | (ext[i] & 0xff);
                }
                byte[] mask = new byte[4];
                if (masked) readFully(mask);
                else unmaskedFrames++;
                byte[] payload = new byte[(int) len];
                readFully(payload);
                for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
                if (opcode == 0x8) {
                    closeCode = payload.length >= 2 ? ((payload[0] & 0xff) << 8) | (payload[1] & 0xff) : 1005;
                    try {
                        frame(0x8, true, payload, 0, Math.min(2, payload.length));
                    } catch (IOException ignored) {
                        // already gone
                    }
                    throw new EOFException("client sent close " + closeCode);
                } else if (opcode == 0x9) {
                    pingsSeen++;
                    if (answerPings) frame(0xA, true, payload, 0, payload.length);
                } else if (opcode == 0xA) {
                    pongsSeen++;
                } else {
                    message.write(payload, 0, payload.length);
                    if (fin) return message.toByteArray();
                }
            }
        }

        public void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // closing
            }
        }
    }

    private final ServerSocket server;
    private final int upgradeStatus;
    private final Handler handler;
    public final List<Conn> connections = new ArrayList<Conn>();
    public volatile Throwable failure;

    public FakeWsServer(int upgradeStatus, Handler handler) throws IOException {
        this.server = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
        this.upgradeStatus = upgradeStatus;
        this.handler = handler;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "fake-ws-accept");
        t.setDaemon(true);
        t.start();
    }

    public int port() {
        return server.getLocalPort();
    }

    private void acceptLoop() {
        while (true) {
            final Socket socket;
            try {
                socket = server.accept();
            } catch (IOException e) {
                return;
            }
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        serve(socket);
                    } catch (EOFException e) {
                        // the client went away
                    } catch (java.net.SocketException e) {
                        // same
                    } catch (Throwable e) {
                        failure = e;
                    } finally {
                        try {
                            socket.close();
                        } catch (IOException ignored) {
                            // closing
                        }
                    }
                }
            }, "fake-ws-conn");
            t.setDaemon(true);
            t.start();
        }
    }

    private void serve(Socket socket) throws Exception {
        socket.setTcpNoDelay(true);
        Conn conn = new Conn(socket);
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        while (matched < 4) {
            int b = conn.in.read();
            if (b < 0) throw new EOFException();
            head.write(b);
            matched = (b == "\r\n\r\n".charAt(matched)) ? matched + 1 : (b == '\r' ? 1 : 0);
        }
        String[] lines = new String(head.toByteArray(), StandardCharsets.ISO_8859_1).split("\r\n");
        conn.requestLine = lines[0];
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) {
                conn.headers.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT),
                    lines[i].substring(colon + 1).trim());
            }
        }
        synchronized (connections) {
            connections.add(conn);
        }
        if (upgradeStatus != 101) {
            conn.out.write(("HTTP/1.1 " + upgradeStatus + " Nope\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1));
            conn.out.flush();
            return;
        }
        String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(
            (conn.headers.get("sec-websocket-key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                .getBytes(StandardCharsets.ISO_8859_1)));
        conn.out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
            + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        conn.out.flush();
        handler.serve(conn);
    }

    @Override
    public void close() {
        try {
            server.close();
        } catch (IOException ignored) {
            // closing
        }
        synchronized (connections) {
            for (Conn c : connections) c.close();
        }
    }
}
