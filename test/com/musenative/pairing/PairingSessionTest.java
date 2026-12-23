package com.musenative.pairing;

import static com.musenative.pairing.TestSupport.*;

import com.musenative.store.Json;

import java.util.List;
import java.util.Map;

/** linux/tests/test_pairing.py, plus the firmware's confirm_press steps. */
public final class PairingSessionTest {
    static final String FAKE_SDK_TOKEN = "mgst_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";   // synthetic
    static Map<String, Object> app;
    static Map<String, Object> press;

    static final class Confirmed {
        PairingSession device;
        Mobile mobile;
        int generation;
    }

    static Confirmed confirmed(FakeClock clock) throws Exception {
        Confirmed c = new Confirmed();
        c.device = vectorDevice(app, PairingSession.Policy.CONFIRM_APP, clock, null);
        c.device.handleHello(hello(app));
        c.generation = c.device.handleClientFinished(Json.parseObject(c.device.decrypt(clientFinishedRecord(app))));
        c.mobile = Mobile.fromVector(app);
        c.mobile.txCounter = 1;
        return c;
    }

    static String decryptError(PairingSession device, Map<String, Object> envelope) {
        try {
            device.decrypt(envelope);
            return null;
        } catch (PairingSession.PairingException e) {
            return e.status;
        }
    }

    public static void main(String[] args) throws Exception {
        List<Map<String, Object>> all = vectors("vectors.pairing");
        app = vector(all, "community_app_gadget_v5");
        press = vector(all, "community_gadget_v5");

        // device_info
        PairingSession d = vectorDevice(app, PairingSession.Policy.CONFIRM_APP, null, null);
        Map<String, Object> info = d.deviceInfo();
        eq("{\"device_id\":\"hatch-link:02:00:00:00:00:01\",\"mac\":\"02:00:00:00:00:01\",\"model\":\"hatch_link\","
                + "\"pairing_protocol\":5,\"pairing_auth\":\"none\",\"pairing_auth_epoch\":0,"
                + "\"pairing_policy\":\"confirm_app\"}", Json.compact(info), "device_info (confirm_app) as Python sends it");
        eq("confirm_press", vectorDevice(press, PairingSession.Policy.CONFIRM_PRESS, null, null)
                .deviceInfo().get("pairing_policy"), "device_info names confirm_press");

        // Full app-confirmed handshake; pairing_confirmed carries the SDK token.
        d = vectorDevice(app, PairingSession.Policy.CONFIRM_APP, null, FAKE_SDK_TOKEN);
        d.handleHello(hello(app));
        eq(PairingSession.State.WAIT_CLIENT_FINISHED, d.state(), "waits for client finished");
        check(!d.confirmed(), "not confirmed before client finished");
        int gen = d.handleClientFinished(Json.parseObject(d.decrypt(clientFinishedRecord(app))));
        check(gen != 0 && d.confirmed(), "confirm_app confirms on client finished");
        Mobile mobile = Mobile.fromVector(app);
        Map<String, Object> status = mobile.open(d.encryptStatus("pairing_confirmed", gen));
        eq("{\"type\":\"status\",\"status\":\"pairing_confirmed\",\"sdk_token\":\"" + FAKE_SDK_TOKEN + "\"}",
                Json.compact(status), "pairing_confirmed carries the SDK token");
        eq("{\"type\":\"status\",\"status\":\"wifi_connecting\"}",
                Json.compact(mobile.open(d.encryptStatus("wifi_connecting", 0))), "other statuses carry no token");
        Map<String, Object> third = d.encryptStatus("auth_ok", 0);
        eq("2", third.get("counter"), "device records count up from zero");
        d = vectorDevice(app, PairingSession.Policy.CONFIRM_APP, null, null);
        d.handleHello(hello(app));
        gen = d.handleClientFinished(Json.parseObject(d.decrypt(clientFinishedRecord(app))));
        check(!mobile.open(d.encryptStatus("pairing_confirmed", gen)).containsKey("sdk_token"),
                "no sdk_token field without a token");

        // confirm_press: client finished only opens the wait; an unarmed press confirms nothing.
        FakeClock clock = new FakeClock();
        d = vectorDevice(press, PairingSession.Policy.CONFIRM_PRESS, clock, FAKE_SDK_TOKEN);
        check(d.confirmActiveSession() == 0, "a press with no session confirms nothing");
        d.handleHello(hello(press));
        gen = d.handleClientFinished(Json.parseObject(d.decrypt(clientFinishedRecord(press))));
        eq(PairingSession.State.CONFIRM_REQUIRED, d.state(), "confirm_press waits for the press");
        check(!d.confirmed(), "not confirmed before the press");
        check(d.markProvisioning() == 0, "no provisioning before the press");
        check(d.confirmActiveSession() == 0, "a press before the prompt is armed confirms nothing");
        Mobile pm = Mobile.fromVector(press);
        eq("confirm_required", pm.open(d.encryptStatus("confirm_required", gen)).get("status"), "confirm_required");
        check(!d.armConfirmation(gen + 1), "a stale generation can't arm");
        check(d.armConfirmation(gen), "armed");
        int confirmedGen = d.confirmActiveSession();
        check(confirmedGen != 0 && confirmedGen != gen && d.confirmed(), "the press confirms and moves the generation");
        check(d.encryptStatus("pairing_confirmed", gen) == null, "the pre-press generation can't send");
        eq(FAKE_SDK_TOKEN, pm.open(d.encryptStatus("pairing_confirmed", confirmedGen)).get("sdk_token"),
                "pairing_confirmed after the press carries the SDK token");
        check(d.confirmActiveSession() == 0, "a second press does nothing");

        // The press window: 60 s, then a sealed pairing_confirm_timeout.
        clock = new FakeClock();
        d = vectorDevice(press, PairingSession.Policy.CONFIRM_PRESS, clock, null);
        d.handleHello(hello(press));
        gen = d.handleClientFinished(Json.parseObject(d.decrypt(clientFinishedRecord(press))));
        d.encryptStatus("confirm_required", gen);
        d.armConfirmation(gen);
        clock.now += 60_000;
        check(d.confirmationRequired(), "still waiting at 60 s");
        clock.now += 1;
        check(d.confirmActiveSession() == 0, "the press is too late after 60 s");
        eq(PairingSession.State.IDLE, d.state(), "expired");
        check(d.encryptStatus("wifi_connecting", gen) == null, "nothing else is sealed after expiry");
        Map<String, Object> timeout = d.encryptStatus("pairing_confirm_timeout", gen);
        check(timeout != null, "the timeout status was sealed as the keys went");
        eq("pairing_confirm_timeout", Mobile.fromVector(press).open2(timeout, 1).get("status"), "timeout opens at counter 1");
        check(d.encryptStatus("pairing_confirm_timeout", gen) == null, "handed over once");

        // Hello validation.
        Object[][] bad = {
                {"version", Long.valueOf(4)}, {"version", "5"}, {"version", Boolean.TRUE},
                {"pairing_auth", "fleet_ecdsa_p256_v1"}, {"pairing_policy", "confirm_press"},
                {"mobile_pub", "AAAA"}, {"mobile_pub", null}, {"mobile_nonce", "AAAA"},
                {"mobile_pub", "BAAA" + s(app, "mobile_pub").substring(4)},   // not on the curve
                {"mobile_pub", "A" + s(app, "mobile_pub").substring(1)},      // not uncompressed
        };
        for (Object[] change : bad) {
            Map<String, Object> h = hello(app);
            h.put((String) change[0], change[1]);
            PairingSession fresh = vectorDevice(app, PairingSession.Policy.CONFIRM_APP, null, null);
            String err = null;
            try {
                fresh.handleHello(h);
            } catch (PairingSession.PairingException e) {
                err = e.status;
            }
            eq("error_pairing_invalid_hello", err, "hello rejects " + change[0] + "=" + change[1]);
            eq(PairingSession.State.IDLE, fresh.state(), "idle after a bad hello");
        }
        Map<String, Object> floatVersion = hello(app);
        floatVersion.put("version", Double.valueOf(5.0));
        check(vectorDevice(app, PairingSession.Policy.CONFIRM_APP, null, null).handleHello(floatVersion) != null,
                "version 5.0 is 5");

        // A new hello replaces the previous session.
        Confirmed c = confirmed(null);
        c.device.handleHello(hello(app));
        eq(PairingSession.State.WAIT_CLIENT_FINISHED, c.device.state(), "new hello restarts");
        check(!c.device.isCurrent(c.generation), "old generation is stale");
        check(c.device.encryptStatus("auth_ok", c.generation) == null, "stale generation cannot encrypt");

        // Record failures clear the session.
        c = confirmed(null);
        eq("error_pairing_decrypt", decryptError(c.device, clientFinishedRecord(app)), "replayed record");
        eq(PairingSession.State.IDLE, c.device.state(), "replay clears the session");
        c = confirmed(null);
        eq("error_pairing_decrypt", decryptError(c.device, c.mobile.seal("{\"action\":\"wifi_scan\"}", 5)), "skipped counter");
        eq(PairingSession.State.IDLE, c.device.state(), "skip clears the session");
        for (Object counter : new Object[] {"", "-1", "1.0", " 1", "0x1", Long.valueOf(1), null, "18446744073709551616"}) {
            c = confirmed(null);
            Map<String, Object> rec = c.mobile.seal("{\"action\":\"wifi_scan\"}");
            rec.put("counter", counter);
            eq("error_pairing_decrypt", decryptError(c.device, rec), "malformed counter " + counter);
        }
        c = confirmed(null);
        Map<String, Object> rec = c.mobile.seal("{\"action\":\"wifi_scan\"}");
        String ct = (String) rec.get("ciphertext");
        rec.put("ciphertext", (ct.charAt(0) == 'A' ? "B" : "A") + ct.substring(1));
        eq("error_pairing_decrypt", decryptError(c.device, rec), "tampered ciphertext");
        eq(PairingSession.State.IDLE, c.device.state(), "tamper clears the session");
        c = confirmed(null);
        rec = c.mobile.seal("{\"action\":\"wifi_scan\"}");
        rec.put("session_id", "AAAAAAAAAAAAAAAAAAAAAA");
        eq("error_pairing_decrypt", decryptError(c.device, rec), "wrong session id");
        c = confirmed(null);
        rec = c.mobile.seal("{\"action\":\"wifi_scan\"}");
        rec.put("tag", ((String) rec.get("tag")).substring(0, 20));
        eq("error_pairing_decrypt", decryptError(c.device, rec), "short tag");
        eq("error_pairing_decrypt", decryptError(vectorDevice(app, PairingSession.Policy.CONFIRM_APP, null, null),
                clientFinishedRecord(app)), "decrypt without a session");
        c = confirmed(null);
        eq("{\"action\":\"wifi_scan\"}", c.device.decrypt(c.mobile.seal("{\"action\":\"wifi_scan\"}")), "a good record opens");

        // The first record must be exactly client finished.
        String[] wrongFirst = {"{\"action\":\"wifi_scan\"}", "{\"action\":\"pairing_client_finished\",\"extra\":1}", "{}"};
        for (String w : wrongFirst) {
            d = vectorDevice(app, PairingSession.Policy.CONFIRM_APP, null, null);
            d.handleHello(hello(app));
            Mobile m = Mobile.fromVector(app);
            check(d.handleClientFinished(Json.parseObject(d.decrypt(m.seal(w)))) == 0, "first record " + w + " refused");
            eq(PairingSession.State.IDLE, d.state(), "and the session is cleared");
        }
        c = confirmed(null);
        c.device.decrypt(c.mobile.seal("{\"action\":\"pairing_client_finished\"}"));
        check(c.device.handleClientFinished(map("action", "pairing_client_finished")) == 0,
                "client finished only counts as the first record");

        // Timeouts.
        clock = new FakeClock();
        d = vectorDevice(app, PairingSession.Policy.CONFIRM_APP, clock, null);
        d.handleHello(hello(app));
        clock.now += 60_001;
        eq("error_pairing_decrypt", decryptError(d, clientFinishedRecord(app)), "client finished times out after 60 s");
        clock = new FakeClock();
        c = confirmed(clock);
        clock.now += 120_000;
        check(c.device.confirmed(), "confirmed at 120 s");
        clock.now += 1;
        check(!c.device.confirmed(), "confirmed session expires after 120 s");
        check(c.device.isCurrent(c.generation), "expiry keeps the generation");

        // Provisioning.
        d = vectorDevice(app, PairingSession.Policy.CONFIRM_APP, null, null);
        check(d.markProvisioning() == 0, "provisioning requires confirmation");
        c = confirmed(null);
        final int[] runs = {0};
        PairingSession.Commit commit = new PairingSession.Commit() {
            @Override public boolean run() { runs[0]++; return true; }
        };
        check(!c.device.commitProvisioning(c.generation, commit), "no commit before provisioning");
        int prov = c.device.markProvisioning();
        check(prov != 0 && prov != c.generation, "provisioning has its own generation");
        eq(Integer.valueOf(prov), Integer.valueOf(c.device.markProvisioning()), "mark again returns the same");
        check(c.device.commitProvisioning(prov, commit) && runs[0] == 1, "commit runs for the current session");
        c.device.reset();
        check(!c.device.commitProvisioning(prov, commit) && runs[0] == 1, "no commit after a reset");

        // base64url, as the firmware takes it.
        for (Object text : new Object[] {"", "A", "AAAAA", "AA==", "AA+A", "AA/A", "A A", Long.valueOf(5), null}) {
            boolean threw = false;
            try {
                PairingCrypto.b64urlDecode(text);
            } catch (IllegalArgumentException e) {
                threw = true;
            }
            check(threw, "b64url rejects " + text);
        }
        for (int n = 0; n < 40; n++) {
            byte[] data = new byte[n];
            for (int i = 0; i < n; i++) data[i] = (byte) (i * 37 + n);
            String enc = PairingCrypto.b64urlEncode(data);
            check(enc.indexOf('=') < 0, "unpadded");
            eq(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(data), enc, "b64url matches the JDK at " + n);
            if (n > 0) eqBytes(data, PairingCrypto.b64urlDecode(enc), "b64url round trip " + n);
        }
        System.out.println("PairingSessionTest: done");
    }
}
