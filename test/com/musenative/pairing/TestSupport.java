package com.musenative.pairing;

import com.musenative.store.Json;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Shared test plumbing: assertions, fakes, and a phone written from the protocol contract. */
final class TestSupport {
    private TestSupport() {}

    static int checks;
    static int failures;

    static void check(boolean ok, String what) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("  FAIL: " + what);
        }
    }

    static void eq(Object expected, Object actual, String what) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        check(ok, what + (ok ? "" : "\n    expected: " + expected + "\n    actual:   " + actual));
    }

    static void eqBytes(byte[] expected, byte[] actual, String what) { eq(hex(expected), hex(actual), what); }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    static byte[] unhex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    static String readFile(String path) throws IOException {
        InputStream in = new FileInputStream(new File(path));
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            in.close();
        }
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> vectors(String property) throws Exception {
        String path = System.getProperty(property);
        if (path == null) throw new IllegalStateException("-D" + property + " not set");
        return (List<Map<String, Object>>) (List<?>) Json.parseObject(readFile(path)).get("vectors");
    }

    static Map<String, Object> vector(List<Map<String, Object>> all, String name) {
        for (Map<String, Object> v : all) if (name.equals(v.get("name"))) return v;
        throw new IllegalArgumentException(name);
    }

    static String s(Map<String, Object> m, String key) { return (String) m.get(key); }

    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    static final class FakeClock implements PairingSession.Clock {
        long now = 1_000_000;
        @Override public long nowMillis() { return now; }
    }

    /** The device as a vector fixes it: its private scalar, and its nonce. */
    static PairingSession vectorDevice(final Map<String, Object> v, PairingSession.Policy policy, FakeClock clock,
                                       String sdkToken) {
        final KeyPair pair = new KeyPair(
                PairingCrypto.decodePublicPoint(PairingCrypto.b64urlDecode(s(v, "device_pub"))),
                PairingCrypto.privateKeyFromScalar(new BigInteger(s(v, "device_private_scalar_hex"), 16)));
        return new PairingSession(s(v, "node_id"), s(v, "device_id"), s(v, "mac"), s(v, "firmware_version"),
                sdkToken, policy, clock == null ? new FakeClock() : clock,
                new PairingSession.KeySource() {
                    @Override public KeyPair generate() { return pair; }
                },
                new PairingSession.RandomSource() {
                    @Override public byte[] bytes(int n) { return PairingCrypto.b64urlDecode(s(v, "device_nonce")); }
                });
    }

    static Map<String, Object> hello(Map<String, Object> v) {
        return map("action", "pairing_client_hello", "version", Long.valueOf(5), "pairing_auth", "none",
                "pairing_policy", s(v, "pairing_policy"), "mobile_pub", s(v, "mobile_pub"),
                "mobile_nonce", s(v, "mobile_nonce"));
    }

    static Map<String, Object> clientFinishedRecord(Map<String, Object> v) {
        return map("action", "pairing_encrypted", "session_id", s(v, "session_id"), "counter", "0",
                "ciphertext", s(v, "client_finished_ciphertext"), "tag", s(v, "client_finished_tag"));
    }

    // ---- The mobile side of the record layer, written from the contract, not the device code ----

    static final class Mobile {
        final byte[] txKey;
        final byte[] rxKey;
        final String sessionId;
        long txCounter;

        Mobile(byte[] txKey, byte[] rxKey, String sessionId) {
            this.txKey = txKey;
            this.rxKey = rxKey;
            this.sessionId = sessionId;
        }

        static Mobile fromVector(Map<String, Object> v) {
            return new Mobile(unhex(s(v, "mobile_tx_key_hex")), unhex(s(v, "mobile_rx_key_hex")), s(v, "session_id"));
        }

        private static byte[] nonce(int direction, long counter) {
            byte[] n = new byte[12];
            n[0] = (byte) direction;
            for (int i = 0; i < 8; i++) n[11 - i] = (byte) (counter >>> (8 * i));
            return n;
        }

        private byte[] aad(String arrow, long counter) {
            return ("hatch-link ble setup v1|" + sessionId + "|" + arrow + "|" + counter)
                    .getBytes(StandardCharsets.UTF_8);
        }

        Map<String, Object> seal(String plaintext) throws Exception { return seal(plaintext, txCounter++); }

        Map<String, Object> seal(String plaintext, long counter) throws Exception {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(txKey, "AES"), new GCMParameterSpec(128, nonce(0, counter)));
            c.updateAAD(aad("m2d", counter));
            byte[] sealed = c.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] ct = java.util.Arrays.copyOfRange(sealed, 0, sealed.length - 16);
            byte[] tag = java.util.Arrays.copyOfRange(sealed, sealed.length - 16, sealed.length);
            return map("action", "pairing_encrypted", "session_id", sessionId, "counter", Long.toString(counter),
                    "ciphertext", PairingCrypto.b64urlEncode(ct), "tag", PairingCrypto.b64urlEncode(tag));
        }

        /** Open a record and insist it carries the counter the phone expects. */
        Map<String, Object> open2(Map<String, Object> envelope, long expectedCounter) throws Exception {
            if (Long.parseLong((String) envelope.get("counter")) != expectedCounter) {
                throw new IllegalStateException("counter " + envelope.get("counter") + ", expected " + expectedCounter);
            }
            return open(envelope);
        }

        Map<String, Object> open(Map<String, Object> envelope) throws Exception {
            if (!"pairing_encrypted".equals(envelope.get("type"))) throw new IllegalStateException("not a record");
            if (!sessionId.equals(envelope.get("session_id"))) throw new IllegalStateException("wrong session");
            long counter = Long.parseLong((String) envelope.get("counter"));
            byte[] ct = PairingCrypto.b64urlDecode(envelope.get("ciphertext"), 16384);
            byte[] tag = PairingCrypto.b64urlDecode(envelope.get("tag"));
            byte[] sealed = new byte[ct.length + tag.length];
            System.arraycopy(ct, 0, sealed, 0, ct.length);
            System.arraycopy(tag, 0, sealed, ct.length, tag.length);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(rxKey, "AES"), new GCMParameterSpec(128, nonce(1, counter)));
            c.updateAAD(aad("d2m", counter));
            return Json.parseObject(new String(c.doFinal(sealed), StandardCharsets.UTF_8));
        }
    }

    /** HKDF-SHA256 written out again for the phone, so it shares no code with the device. */
    static byte[] hmac(byte[] key, byte[]... parts) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        for (byte[] p : parts) mac.update(p);
        return mac.doFinal();
    }

    static byte[] sha256(byte[]... parts) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (byte[] p : parts) md.update(p);
        return md.digest();
    }

    // ---- Fakes -------------------------------------------------------------------------------

    /** An in-memory BLE link: checks packet sizes, reassembles what the device notifies. */
    static final class FakeServer implements SetupServer {
        final int mtu;
        final List<Object> messages = new ArrayList<Object>();   // Map (chunked JSON) or String (plain status)
        final List<Long> disconnects = new ArrayList<Long>();
        private final ChunkFraming.Assembler assembler = new ChunkFraming.Assembler();
        Callbacks callbacks;
        String name;
        boolean open;
        boolean closed;
        boolean oversize;

        FakeServer(int mtu) { this.mtu = mtu; }

        @Override public synchronized void sendPackets(List<byte[]> packets) {
            for (byte[] packet : packets) {
                if (packet.length > Math.max(mtu - 3, 20)) oversize = true;
                byte[] message = assembler.feed(packet);
                if (message == null) continue;
                String text = new String(message, StandardCharsets.UTF_8);
                try {
                    messages.add((packet[0] & 0xFF) == 0xFE ? (Object) Json.parseObject(text) : text);
                } catch (Json.JsonException e) {
                    messages.add("BAD JSON: " + text);
                }
            }
            notifyAll();
        }

        @Override public int mtu() { return mtu; }
        @Override public synchronized void disconnect(long delayMs) { disconnects.add(Long.valueOf(delayMs)); }
        @Override public void open(String localName, Callbacks cb) { name = localName; callbacks = cb; open = true; }
        @Override public void close() { open = false; closed = true; }

        synchronized Object last() { return messages.isEmpty() ? null : messages.get(messages.size() - 1); }
        synchronized int count() { return messages.size(); }

        /** Wait until at least {@code n} messages arrived. */
        synchronized Object await(int n) throws InterruptedException {
            long deadline = System.currentTimeMillis() + 5000;
            while (messages.size() < n) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) throw new IllegalStateException("no message #" + n + "; have " + messages.size());
                wait(left);
            }
            return messages.get(n - 1);
        }

        /** The phone writes a message, chunked to this link's MTU, to the RX characteristic. */
        void write(Map<String, Object> message) {
            for (byte[] packet : ChunkFraming.encodeChunks(Json.compact(message).getBytes(StandardCharsets.UTF_8), mtu)) {
                callbacks.onWrite(packet);
            }
        }
    }

    static final class FakeNetwork implements SetupNetwork {
        volatile boolean online = true;
        @Override public boolean isOnline() { return online; }
        @Override public boolean cachedOnline() { return online; }
        @Override public String currentSsid() { return "HomeNet"; }
    }

    static final class ManualScheduler implements Scheduler {
        static final class Task {
            final Runnable run;
            final long delayMs;
            boolean cancelled;
            Task(Runnable run, long delayMs) { this.run = run; this.delayMs = delayMs; }
        }

        final List<Task> tasks = new ArrayList<Task>();

        @Override public synchronized Cancellable schedule(Runnable task, long delayMs) {
            final Task t = new Task(task, delayMs);
            tasks.add(t);
            notifyAll();
            return new Cancellable() {
                @Override public void cancel() { t.cancelled = true; }
            };
        }

        /** Run the live task scheduled with this delay; false when there is none. */
        boolean fire(long delayMs) {
            Task found = null;
            synchronized (this) {
                for (Task t : tasks) if (!t.cancelled && t.delayMs == delayMs) found = t;
                if (found != null) found.cancelled = true;
            }
            if (found != null) found.run.run();
            return found != null;
        }

        synchronized boolean awaitTask(long delayMs) throws InterruptedException {
            long deadline = System.currentTimeMillis() + 5000;
            while (true) {
                for (Task t : tasks) if (!t.cancelled && t.delayMs == delayMs) return true;
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) return false;
                wait(left);
            }
        }
    }

    static final class RecordingUi implements PairingUi {
        final List<String> events = new ArrayList<String>();
        @Override public synchronized void confirmRequested() { events.add("confirmRequested"); notifyAll(); }
        @Override public synchronized void confirmCleared() { events.add("confirmCleared"); notifyAll(); }
        @Override public synchronized void status(String status) { events.add("status:" + status); notifyAll(); }

        synchronized boolean await(String event) throws InterruptedException {
            long deadline = System.currentTimeMillis() + 5000;
            while (!events.contains(event)) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) return false;
                wait(left);
            }
            return true;
        }

        synchronized List<String> statuses() {
            List<String> out = new ArrayList<String>();
            for (String e : events) if (e.startsWith("status:")) out.add(e.substring(7));
            return out;
        }
    }

    /** Canned HTTPS: records every request, answers from a script. Nothing leaves the process. */
    static final class FakeHttp implements MuseApi.Http {
        static final class Request {
            String method;
            String url;
            Map<String, String> headers;
            String body;
        }

        final List<Request> requests = new ArrayList<Request>();
        int status = 200;
        String body = "{}";
        IOException failure;

        @Override public synchronized MuseApi.Response send(String method, String url, Map<String, String> headers,
                                                            byte[] body, int timeoutMs) throws IOException {
            Request r = new Request();
            r.method = method;
            r.url = url;
            r.headers = new LinkedHashMap<String, String>(headers);
            r.body = body == null ? null : new String(body, StandardCharsets.UTF_8);
            requests.add(r);
            if (failure != null) throw failure;
            return new MuseApi.Response(status, this.body.getBytes(StandardCharsets.UTF_8));
        }
    }
}
