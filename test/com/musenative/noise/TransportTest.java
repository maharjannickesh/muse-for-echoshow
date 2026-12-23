package com.musenative.noise;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** WebSocket client against a local RFC 6455 server, the Noise session over it, and the trust-store filter. */
public final class TransportTest {
    static int checks = 0;

    static void check(String name, boolean ok) {
        checks++;
        if (!ok) throw new AssertionError(name);
    }

    static void eq(String name, Object want, Object got) {
        checks++;
        if (want == null ? got != null : !want.equals(got)) {
            throw new AssertionError(name + "\n want " + want + "\n got  " + got);
        }
    }

    public static void main(String[] args) throws Exception {
        webSocket();
        session();
        trustStore(new File(args.length > 0 ? args[0] : "test/vectors/distrusted_roots.pem"));
        System.out.println("TransportTest OK (" + checks + " checks: RFC 6455 masking/fragments/ping/pong/close/"
            + "limits, upgrade refusals, Noise session streams over a socket, trust-anchor filter)");
    }

    static void webSocket() throws Exception {
        final byte[] big = new byte[70000];
        for (int i = 0; i < big.length; i++) big[i] = (byte) (i * 31);
        FakeWsServer server = new FakeWsServer(101, new FakeWsServer.Handler() {
            @Override
            public void serve(FakeWsServer.Conn conn) throws Exception {
                while (true) {
                    byte[] m = conn.receive();
                    if (m.length == 1 && m[0] == 'T') {
                        conn.sendText("ignored");
                        conn.send(new byte[] {9});
                    } else if (m.length == 1 && m[0] == 'F') {
                        conn.sendFragmented(big, 5);
                    } else if (m.length == 1 && m[0] == 'H') {
                        conn.send(new byte[200 * 1024]);   // over the client's 128 KiB limit
                    } else {
                        conn.send(m);   // echo
                    }
                }
            }
        });
        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("Authorization", "Bearer test-bearer");
        headers.put("User-Agent", "ua/1");
        WebSocketClient ws = WebSocketClient.connectPlain("127.0.0.1", server.port(), "/v1/noise?vm_id=a%20b&app_id=hatch-web",
            headers, 5000);
        FakeWsServer.Conn conn = server.connections.get(0);
        eq("request line", "GET /v1/noise?vm_id=a%20b&app_id=hatch-web HTTP/1.1", conn.requestLine);
        eq("bearer header", "Bearer test-bearer", conn.headers.get("authorization"));
        eq("user agent", "ua/1", conn.headers.get("user-agent"));
        eq("version", "13", conn.headers.get("sec-websocket-version"));
        check("no extensions offered", !conn.headers.containsKey("sec-websocket-extensions"));
        eq("host", "127.0.0.1:" + server.port(), conn.headers.get("host"));
        for (int size : new int[] {0, 1, 125, 126, 65535, 65536, 100000}) {
            byte[] data = new byte[size];
            for (int i = 0; i < size; i++) data[i] = (byte) (i * 7 + size);
            ws.send(data);
            check("echo " + size, java.util.Arrays.equals(data, ws.receive()));
        }
        eq("every client frame masked", 0, conn.unmaskedFrames);
        ws.send(new byte[] {'T'});
        eq("text message is null", null, ws.receive());
        eq("binary after text", 1, ws.receive().length);
        ws.send(new byte[] {'F'});
        check("fragmented message reassembled, pings between fragments answered",
            java.util.Arrays.equals(big, ws.receive()));
        ws.send(new byte[0]);
        ws.receive();
        check("server saw pongs", conn.pongsSeen >= 4);
        ws.startKeepalive(50, 200);
        for (int i = 0; i < 8; i++) {   // pongs are noted by whoever reads, as the session's reader does
            Thread.sleep(50);
            ws.send(new byte[] {5});
            eq("alive under keepalive", 1, ws.receive().length);
        }
        check("client pings sent", conn.pingsSeen >= 2);
        ws.send(new byte[] {'H'});
        try {
            ws.receive();
            check("oversized message rejected", false);
        } catch (java.io.IOException e) {
            check("oversized message rejected", e.getMessage().contains("too large"));
        }
        ws.close();
        server.close();

        // A peer that stops answering pings is dropped.
        FakeWsServer silent = new FakeWsServer(101, new FakeWsServer.Handler() {
            @Override
            public void serve(FakeWsServer.Conn c) throws Exception {
                c.answerPings = false;
                while (true) c.receive();
            }
        });
        WebSocketClient dead = WebSocketClient.connectPlain("127.0.0.1", silent.port(), "/", null, 5000);
        dead.startKeepalive(50, 100);
        long start = System.nanoTime();
        try {
            dead.receive();
            check("dead peer dropped", false);
        } catch (java.io.IOException e) {
            check("dead peer dropped within a second", System.nanoTime() - start < 1000000000L);
        }
        silent.close();

        // Clean close from the client: the server sees code 1000.
        FakeWsServer closing = new FakeWsServer(101, new FakeWsServer.Handler() {
            @Override
            public void serve(FakeWsServer.Conn c) throws Exception {
                while (true) c.receive();
            }
        });
        final WebSocketClient polite = WebSocketClient.connectPlain("127.0.0.1", closing.port(), "/", null, 5000);
        Thread reader = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    polite.receive();
                } catch (java.io.IOException expected) {
                    // closed
                }
            }
        });
        reader.start();
        long t0 = System.nanoTime();
        polite.close();
        reader.join(3000);
        check("close handshake completes quickly", System.nanoTime() - t0 < 1500000000L);
        eq("close code", 1000, closing.connections.get(0).closeCode);
        closing.close();

        for (int status : new int[] {401, 403, 503, 302, 500}) {
            FakeWsServer refusing = new FakeWsServer(status, null);
            try {
                WebSocketClient.connectPlain("127.0.0.1", refusing.port(), "/v1/noise?vm_id=x", null, 5000);
                check("upgrade " + status + " refused", false);
            } catch (WebSocketClient.UpgradeException e) {
                eq("upgrade status", status, e.status);
            }
            refusing.close();
        }
    }

    /** Fake VM: Noise responder plus plain request/response streams. */
    static void session() throws Exception {
        final List<String> seen = Collections.synchronizedList(new ArrayList<String>());
        FakeWsServer server = new FakeWsServer(101, new FakeWsServer.Handler() {
            @Override
            public void serve(FakeWsServer.Conn conn) throws Exception {
                NoiseXX.Responder responder = new NoiseXX.Responder();
                responder.initialize();
                conn.send(responder.readMessage1AndWriteMessage2(conn.receive()));
                responder.readMessage3(conn.receive());
                CipherState[] c = responder.split();
                NoiseFraming.Decoder decoder = new NoiseFraming.Decoder();
                long chunkId = 1;
                while (true) {
                    byte[] whole = decoder.decode(c[1].decryptWithAd(new byte[0], conn.receive()));
                    if (whole == null) continue;
                    Envelope.ServiceRequest request = Envelope.decodeServiceRequest(whole);
                    Envelope.ServiceFrame f = Envelope.decodeServiceFrame(request.payload);
                    seen.add(f.kind + ":" + f.streamId + ":" + f.path + ":" + f.endBody + ":" + f.reason + ":"
                        + new String(f.body, StandardCharsets.UTF_8));
                    List<Envelope.ServiceFrame> replies = new ArrayList<Envelope.ServiceFrame>();
                    if (f.kind == Envelope.KIND_REQUEST && f.path.equals("/echo")) {
                        replies.add(Envelope.ServiceFrame.response(f.streamId, 200, null, f.body, false));
                        replies.add(Envelope.ServiceFrame.bodyChunk(f.streamId, new byte[150000], false));
                        replies.add(Envelope.ServiceFrame.bodyChunk(f.streamId, "tail".getBytes(StandardCharsets.UTF_8), true));
                    } else if (f.kind == Envelope.KIND_REQUEST && f.path.equals("/refuse")) {
                        replies.add(Envelope.ServiceFrame.response(f.streamId, 403, null, "no".getBytes(StandardCharsets.UTF_8), true));
                    } else if (f.kind == Envelope.KIND_REQUEST && f.path.equals("/duplex")) {
                        replies.add(Envelope.ServiceFrame.response(f.streamId, 200, null, null, false));
                    } else if (f.kind == Envelope.KIND_BODY_CHUNK) {
                        replies.add(Envelope.ServiceFrame.bodyChunk(f.streamId, f.body, f.endBody));
                    }
                    for (Envelope.ServiceFrame reply : replies) {
                        for (byte[] part : NoiseFraming.encodeFrames(Envelope.encodeResponseEnvelope(reply), chunkId++)) {
                            conn.sendFragmented(c[0].encryptWithAd(new byte[0], part), 2);
                        }
                    }
                }
            }
        });
        WebSocketClient ws = WebSocketClient.connectPlain("127.0.0.1", server.port(), "/v1/noise?vm_id=vm", null, 5000);
        final boolean[] owned = {true};
        NoiseSession session = NoiseSession.open(ws, new NoiseSession.OwnerGuard() {
            @Override
            public boolean owned() {
                return owned[0];
            }
        });
        NoiseSession.Response r = session.request("POST", "/echo", "hi".getBytes(StandardCharsets.UTF_8), null, 5000);
        eq("status", 200, r.status);
        eq("body: head + 150 kB chunk (3 noise frames) + tail", 2 + 150000 + 4, r.body.length);
        eq("refused status", 403, session.request("GET", "/refuse", new byte[0], null, 5000).status);
        NoiseSession.StreamingRequest stream = session.streamRequest("POST", "/duplex", null);
        eq("stream status", 200, stream.waitResponse());
        stream.sendBody("one\n".getBytes(StandardCharsets.UTF_8), null);
        eq("stream echo", "one\n", new String(stream.read(), StandardCharsets.UTF_8));
        final RuntimeException gated = new RuntimeException("gated");
        try {
            stream.sendBody("never".getBytes(StandardCharsets.UTF_8), new NoiseSession.SendCheck() {
                @Override
                public void check() {
                    throw gated;
                }
            });
            check("send check runs", false);
        } catch (RuntimeException e) {
            check("send check cancels the send", e == gated);
        }
        // The cancelled send used no nonce: the next frame still decrypts on the VM.
        stream.sendBody("two\n".getBytes(StandardCharsets.UTF_8), null);
        eq("stream echo after a cancelled send", "two\n", new String(stream.read(), StandardCharsets.UTF_8));
        stream.halfClose();
        eq("clean EOF after half close", null, stream.read());
        stream.close();
        NoiseSession.StreamingRequest refused = session.streamRequest("POST", "/refuse", null);
        try {
            refused.waitResponse();
            check("non-2xx raises", false);
        } catch (NoiseSession.HttpStatusException e) {
            eq("non-2xx status", 403, e.status);
            eq("non-2xx body", "no", new String(e.body, StandardCharsets.UTF_8));
        }
        NoiseSession.StreamingRequest abandoned = session.streamRequest("POST", "/duplex", null);
        abandoned.waitResponse();
        abandoned.close();
        Thread.sleep(100);
        check("abandoned stream is reset", seen.contains(Envelope.KIND_RESET + ":" + abandoned.streamId
            + "::false:client closed stream:"));
        check("never-sent chunk absent", !seen.toString().contains("never"));
        owned[0] = false;
        try {
            session.streamRequest("POST", "/duplex", null);
            check("nothing sent once the pairing is gone", false);
        } catch (java.io.IOException e) {
            check("nothing sent once the pairing is gone", e.getMessage().contains("pairing is gone"));
        }
        session.close();
        check("closed", session.isClosed());
        check("server healthy: " + server.failure, server.failure == null);
        server.close();

        // A VM that answers the handshake with garbage.
        FakeWsServer bad = new FakeWsServer(101, new FakeWsServer.Handler() {
            @Override
            public void serve(FakeWsServer.Conn conn) throws Exception {
                conn.receive();
                conn.send(new byte[96]);
                while (true) conn.receive();
            }
        });
        try {
            NoiseSession.open(WebSocketClient.connectPlain("127.0.0.1", bad.port(), "/", null, 5000), null);
            check("bad handshake rejected", false);
        } catch (java.io.IOException e) {
            check("bad handshake rejected", e.getMessage().startsWith("Noise handshake failed"));
        }
        bad.close();
    }

    static void trustStore(File pem) throws Exception {
        String text = new String(Files.readAllBytes(pem.toPath()), StandardCharsets.US_ASCII);
        Matcher m = Pattern.compile("# ([^\\n]+)\\n-----BEGIN CERTIFICATE-----(.+?)-----END CERTIFICATE-----",
            Pattern.DOTALL).matcher(text);
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        List<X509Certificate> published = new ArrayList<X509Certificate>();
        int compromised = 0, retired = 0;
        while (m.find()) {
            byte[] der = Base64.getMimeDecoder().decode(m.group(2));
            X509Certificate cert = (X509Certificate) factory.generateCertificate(new ByteArrayInputStream(der));
            published.add(cert);
            String name = m.group(1);
            String bad = Tls.compromisedName(cert), old = Tls.retiredName(cert);
            check(name + " is recognised", bad != null || old != null);
            check(name + " is in exactly one list", (bad == null) != (old == null));
            eq(name + " name", name, bad != null ? bad : old);
            if (bad != null) compromised++;
            else retired++;
        }
        eq("compromised roots in the SDK's vector file", 2, compromised);
        eq("retired roots in the SDK's vector file", 2, retired);
        // Anchors = platform store + all four published roots: only the compromised two are dropped.
        List<X509Certificate> anchors = new ArrayList<X509Certificate>();
        for (X509Certificate c : Tls.platformAnchors()) anchors.add(c);
        int platform = anchors.size();
        check("platform store readable", platform > 10);
        anchors.addAll(published);
        List<String> dropped = new ArrayList<String>(), retiredFound = new ArrayList<String>();
        KeyStore store = Tls.filteredAnchors(anchors.toArray(new X509Certificate[0]), dropped, retiredFound);
        eq("dropped", "[Comodo AAA Services root, emSign ECC Root CA - G3]", sorted(dropped));
        check("retired kept and reported", retiredFound.size() == 2);
        for (String alias : Collections.list(store.aliases())) {
            check("no compromised anchor kept", Tls.compromisedName((X509Certificate) store.getCertificate(alias)) == null);
        }
        check("socket factory builds", Tls.socketFactory() != null);
        System.out.println("  trust store on this JVM: " + platform + " anchors, compromised roots left out: "
            + Tls.excludedRoots() + ", retired still trusted: " + Tls.retiredRootsTrusted());
    }

    static String sorted(List<String> list) {
        List<String> copy = new ArrayList<String>(list);
        Collections.sort(copy);
        return copy.toString();
    }
}
