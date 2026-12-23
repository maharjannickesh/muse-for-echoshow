package com.musenative.app;

import android.util.Log;
import com.musenative.noise.Envelope;
import com.musenative.noise.NoiseSession;
import com.musenative.voice.VoiceClient;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.UUID;
import org.json.JSONObject;

/**
 * The gadget's standing registration with its Muse, as the SDK's service keeps it
 * (link_client.py): a Noise session under app id "musegadget", a long-lived
 * POST /api/gadget/control stream on the Gadget service, link.register, then
 * length-prefixed JSON messages both ways. While it is up the Muse has this device
 * as a connected client.
 */
final class GadgetLink {
    interface Source { VoiceClient client(); String nodeId(); boolean paired(); }
    static final String TAG = "MuseNative";
    private final Source src;
    private final long bootAt = System.currentTimeMillis();
    volatile boolean registered;
    private boolean started;

    GadgetLink(Source s) { src = s; }

    synchronized void start() {
        if (started) return;
        started = true;
        Thread t = new Thread(new Runnable() { public void run() { loop(); } }, "muse-gadget-link");
        t.setDaemon(true); t.start();
    }

    private static byte[] frame(JSONObject o) {
        byte[] d = o.toString().getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[4 + d.length];
        out[0] = (byte) d.length; out[1] = (byte) (d.length >> 8); out[2] = (byte) (d.length >> 16); out[3] = (byte) (d.length >> 24);
        System.arraycopy(d, 0, out, 4, d.length);
        return out;
    }

    private void loop() {
        long lastLog = 0;
        while (true) {
            NoiseSession session = null;
            long upAt = 0;
            try {
                if (!src.paired()) { Thread.sleep(3000); continue; }
                session = src.client().openSession(null);   // the link names no app id, as link_client.py
                final NoiseSession.StreamingRequest st = session.streamRequest("POST", "/api/gadget/control",
                    new ArrayList<Envelope.Header>(), Envelope.SERVICE_GADGET);
                String regId = UUID.randomUUID().toString();
                JSONObject health = new JSONObject().put("description", "Device status: uptime and software version.")
                    .put("required", new JSONObject()).put("optional", new JSONObject());
                JSONObject params = new JSONObject().put("node_id", src.nodeId()).put("display_name", "Echo Show")
                    .put("platform", "linux").put("version", "0.1.0").put("device_family", "gadget")
                    .put("model_id", "muse-gadget-linux").put("metadata", new JSONObject().put("model_name", "Linux gadget"))
                    .put("is_wakeup_supported", false).put("commands_v2", new JSONObject().put("device.health", health));
                st.sendBody(frame(new JSONObject().put("type", "req").put("id", regId).put("method", "link.register").put("params", params)), null);
                st.waitResponse();
                upAt = System.currentTimeMillis();
                Log.i(TAG, "gadget link open, register sent");
                final NoiseSession fs = session;
                Thread ping = new Thread(new Runnable() { public void run() {          // the Gadget API's own discovery call, every 30 s, as activity
                    int last = -99;
                    try { while (!fs.isClosed()) {
                        ArrayList<Envelope.Header> hd = new ArrayList<Envelope.Header>();
                        hd.add(new Envelope.Header("x-request-id", UUID.randomUUID().toString())); hd.add(new Envelope.Header("x-app-id", "musegadget"));
                        int st = fs.request("GET", "/api/gadget/me", new byte[0], hd, 8000, Envelope.SERVICE_GADGET).status;
                        if (st != last) { Log.i(TAG, "gadget ping -> " + st); last = st; }
                        Thread.sleep(30000);
                    } } catch (Throwable ignored) { }
                } }, "muse-gadget-ping"); ping.setDaemon(true); ping.start();
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                while (true) {
                    byte[] chunk = st.read();
                    if (chunk == null) throw new java.io.IOException("control stream ended");
                    buf.write(chunk, 0, chunk.length);
                    byte[] b = buf.toByteArray(); int off = 0;
                    while (b.length - off >= 4) {
                        int len = (b[off] & 0xff) | (b[off + 1] & 0xff) << 8 | (b[off + 2] & 0xff) << 16 | (b[off + 3] & 0xff) << 24;
                        if (len < 0 || len > 4 * 1024 * 1024) throw new java.io.IOException("control message too large");
                        if (b.length - off < 4 + len) break;
                        if (len > 0) handle(st, new JSONObject(new String(b, off + 4, len, StandardCharsets.UTF_8)), regId);
                        off += 4 + len;                                   // len 0 = the VM's keepalive
                    }
                    buf.reset(); buf.write(b, off, b.length - off);
                }
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                registered = false;
                long now = System.currentTimeMillis();
                if (upAt != 0 || now - lastLog > 15000) { lastLog = now; Log.w(TAG, "gadget link down" + (upAt != 0 ? " after " + (now - upAt) / 1000 + " s" : "") + ": " + t); }
            } finally {
                if (session != null) { try { session.close(); } catch (Throwable ignored) {} }
            }
            try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
        }
    }

    private void handle(NoiseSession.StreamingRequest st, JSONObject m, String regId) throws Exception {
        if (regId.equals(m.optString("id")) && "res".equals(m.optString("type"))) {
            JSONObject res = m.optJSONObject("result");
            registered = m.optBoolean("ok", false) || (res != null && "registered".equals(res.optString("status")));
            Log.i(TAG, registered ? "registered with the Muse" : "link.register rejected: " + (m.toString().length() > 400 ? m.toString().substring(0, 400) : m.toString()));
            return;
        }
        String event = m.optString("event");
        if (event.length() > 0) { Log.i(TAG, "gadget link event: " + event); return; }
        if ("link.invoke".equals(m.optString("method"))) {
            String id = m.optString("id"), cmd = m.optString("command");
            if (id.length() == 0) return;
            JSONObject res = new JSONObject().put("method", "link.result").put("id", id);
            if ("device.health".equals(cmd)) res.put("ok", true).put("payload", new JSONObject().put("uptime_s", (System.currentTimeMillis() - bootAt) / 1000).put("version", "0.1.0"));
            else res.put("ok", false).put("error", "unsupported command: " + cmd);
            Log.i(TAG, "invoke " + cmd);
            st.sendBody(frame(res), null);
        }
    }
}
