package com.musenative.pairing;

import static com.musenative.pairing.TestSupport.*;

import com.musenative.store.CredentialStore;
import com.musenative.store.IdentityStore;
import com.musenative.store.Json;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A fake phone drives the whole device side (PairingManager, SetupController, PairingSession, framing,
 * the credential store) through a pairing, over an in-memory BLE link. The phone's handshake is
 * written here from the protocol, with fresh random keys on both sides. Nothing leaves the process.
 */
public final class LoopbackPairingTest {
    static final String FAKE_SDK_TOKEN = "mgst_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";   // synthetic
    static final String VMS = "{\"vm_list\":[{\"vm_ws_url\":\"wss://vm-test.example.invalid/\","
            + "\"vm_auth_token\":\"vm-token\",\"vm_name\":\"Test\",\"vm_id\":\"vm-test\",\"default\":true}]}";

    static final class Results implements PairingManager.Listener {
        final List<String> events = new ArrayList<String>();
        @Override public synchronized void onOpen(String bleName, int timeoutSeconds, boolean hasSdkToken) {
            events.add("open:" + bleName + ":" + timeoutSeconds + ":" + hasSdkToken);
        }
        @Override public synchronized void onResult(PairingManager.Outcome outcome, String detail) {
            events.add("result:" + outcome);
        }
        synchronized String last() { return events.isEmpty() ? null : events.get(events.size() - 1); }
    }

    /** One device under test with its fakes. */
    static final class Rig {
        final File dir;
        final CredentialStore store;
        final IdentityStore.Identity identity;
        final FakeServer server;
        final FakeNetwork network = new FakeNetwork();
        final FakeHttp http = new FakeHttp();
        final ManualScheduler scheduler = new ManualScheduler();
        final RecordingUi ui = new RecordingUi();
        final Results results = new Results();
        final PairingManager manager;
        int seen;   // messages the phone has read

        Rig(PairingSession.Policy policy, int mtu, String sdkToken) throws Exception {
            dir = new File(System.getProperty("test.tmp"), "rig-" + System.nanoTime());
            store = new CredentialStore(new File(dir, "pairing.json"));
            identity = IdentityStore.loadOrCreate(new File(dir, "identity.json"));
            server = new FakeServer(mtu);
            http.body = VMS;
            PairingManager.Config config = new PairingManager.Config();
            config.sdkToken = sdkToken;
            config.policy = policy;
            config.version = "0.1.0";
            manager = new PairingManager(config, server, store, identity, network,
                    new MuseApi(http, "musenative-test"), ui, results, scheduler);
        }

        Object next() throws InterruptedException { return server.await(++seen); }
    }

    /** The phone: its own keys, its own transcript and key schedule. */
    static final class Phone {
        final Rig rig;
        final KeyPair key = PairingCrypto.generateKeyPair();
        final byte[] nonce = new byte[16];
        Mobile records;

        Phone(Rig rig) {
            this.rig = rig;
            new SecureRandom().nextBytes(nonce);
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> deviceInfo() throws Exception {
            rig.server.write(map("action", "get_device_info"));
            return (Map<String, Object>) rig.next();
        }

        @SuppressWarnings("unchecked")
        void handshake(Map<String, Object> info) throws Exception {
            String mobilePub = PairingCrypto.b64urlEncode(PairingCrypto.encodePublicPoint(key.getPublic()));
            String mobileNonce = PairingCrypto.b64urlEncode(nonce);
            rig.server.write(map("action", "pairing_client_hello", "version", Long.valueOf(5),
                    "pairing_auth", info.get("pairing_auth"), "pairing_policy", info.get("pairing_policy"),
                    "mobile_pub", mobilePub, "mobile_nonce", mobileNonce));
            Map<String, Object> ready = (Map<String, Object>) rig.next();
            eq("pairing_ready", ready.get("type"), "phone got pairing_ready");
            eq(info.get("node_id"), ready.get("node_id"), "pairing_ready names device_info's node id");
            boolean press = "confirm_press".equals(ready.get("pairing_policy"));
            String transcript = "hatch-link-pairing-v5\nversion=5\ninitiator_role=mobile\nresponder_role=link\n"
                    + "device_id=" + ready.get("device_id") + "\nnode_id=" + ready.get("node_id")
                    + "\nmac=" + ready.get("mac") + "\nmodel=hatch_link\nfirmware_version=" + ready.get("firmware_version")
                    + "\nselected_cipher_suite=p256-hkdf-sha256-aes-gcm-v1\npairing_auth=none\npairing_auth_epoch=0"
                    + "\npairing_policy=" + ready.get("pairing_policy")
                    + "\nconfirm_timeout_seconds=" + (press ? 60 : 0)
                    + "\nmobile_pub=" + mobilePub + "\ndevice_pub=" + ready.get("device_pub")
                    + "\nmobile_nonce=" + mobileNonce + "\ndevice_nonce=" + ready.get("device_nonce");
            byte[] hash = sha256(transcript.getBytes(StandardCharsets.UTF_8));
            eq(PairingCrypto.b64urlEncode(hash), ready.get("transcript_hash"), "phone's transcript hash matches the device's");
            byte[] deviceNonce = PairingCrypto.b64urlDecode(ready.get("device_nonce"));
            byte[] ecdh = PairingCrypto.ecdh(key.getPrivate(),
                    PairingCrypto.decodePublicPoint(PairingCrypto.b64urlDecode(ready.get("device_pub"))));
            byte[] one = {1};
            byte[] prk = hmac(sha256(nonce, deviceNonce, hash), ecdh);
            byte[] secret = hmac(prk, "hatch-link ble setup v1".getBytes(StandardCharsets.US_ASCII), one);
            byte[] tx = hmac(secret, "mobile->device".getBytes(StandardCharsets.US_ASCII), one);
            byte[] rx = hmac(secret, "device->mobile".getBytes(StandardCharsets.US_ASCII), one);
            byte[] sid = java.util.Arrays.copyOf(
                    sha256("hatch-link session id v1".getBytes(StandardCharsets.US_ASCII), hash, ecdh), 16);
            eq(PairingCrypto.b64urlEncode(sid), ready.get("session_id"), "phone's session id matches the device's");
            records = new Mobile(tx, rx, (String) ready.get("session_id"));
            send(map("action", "pairing_client_finished"));
        }

        void send(Map<String, Object> command) throws Exception { rig.server.write(records.seal(Json.compact(command))); }

        @SuppressWarnings("unchecked")
        Map<String, Object> receive() throws Exception { return records.open((Map<String, Object>) rig.next()); }

        String status() throws Exception {
            Map<String, Object> m = receive();
            eq("status", m.get("type"), "a status record");
            return (String) m.get("status");
        }
    }

    static Map<String, Object> provision() {
        return map("action", "provision_v2", "ssid", "HomeNet", "password", "wifi-secret-not-stored",
                "access_token", "device-access", "refresh_token", "device-refresh", "token_type", "device",
                "username", "someone", "api_url", "https://hatch-api.meta.ai", "api_url_v2", "https://api.muse.ai",
                "noise_host", "hatch.metaaivm.com", "preferred_vm_id", "vm-test");
    }

    public static void main(String[] args) throws Exception {
        pressFlow();
        appFlowAtMinimumMtu();
        rejectedToken();
        pressTimeoutAndDismiss();
        guards();
        System.out.println("LoopbackPairingTest: done");
    }

    /** confirm_press, MTU 185: the full pairing to a stored credential file. */
    static void pressFlow() throws Exception {
        Rig rig = new Rig(PairingSession.Policy.CONFIRM_PRESS, 185, FAKE_SDK_TOKEN);
        check(rig.manager.start(false) == null, "setup opened");
        String suffix = rig.identity.suffix();
        eq("MuseGadget" + suffix.toUpperCase(), rig.server.name, "advertised name");
        eq("open:MuseGadget" + suffix.toUpperCase() + ":600:true", rig.results.last(), "listener told setup is open");

        Phone phone = new Phone(rig);
        Map<String, Object> info = phone.deviceInfo();
        eq("device_info", info.get("type"), "device_info");
        eq("gadget-" + suffix, info.get("node_id"), "device_info node id");
        eq("hatch-link:" + rig.identity.mac, info.get("device_id"), "device_info device id");
        eq("confirm_press", info.get("pairing_policy"), "device_info policy");
        eq(Long.valueOf(5), info.get("pairing_protocol"), "device_info protocol");
        eq(Boolean.TRUE, info.get("network_ready"), "device_info network_ready");
        check(!Json.compact(info).contains("mgst_"), "device_info does not carry the SDK token in plaintext");

        phone.handshake(info);
        eq("confirm_required", phone.status(), "the phone is told to wait for the press");
        check(rig.ui.await("confirmRequested"), "the UI was asked to show Confirm");
        check(!rig.store.isPaired(), "nothing stored before the press");

        // A sensitive command before the press is refused.
        phone.send(map("action", "wifi_scan"));
        eq("error_pairing_confirm_required", phone.status(), "wifi_scan before the press is refused");

        check(rig.manager.confirm(), "confirm() confirmed the waiting phone");
        check(!rig.manager.confirm(), "a second confirm() does nothing");
        Map<String, Object> confirmed = phone.receive();
        eq("pairing_confirmed", confirmed.get("status"), "pairing_confirmed after the press");
        eq(FAKE_SDK_TOKEN, confirmed.get("sdk_token"), "pairing_confirmed carries the SDK token, encrypted");
        check(rig.ui.await("confirmCleared"), "the Confirm prompt was cleared");

        phone.send(map("action", "wifi_scan"));
        eq("{\"type\":\"wifi_scan_result\",\"networks\":[{\"ssid\":\"HomeNet\",\"rssi\":-40,\"secure\":false}]}",
                Json.compact(phone.receive()), "wifi_scan offers the current connection");

        phone.send(provision());
        eq("wifi_connecting", phone.status(), "wifi_connecting");
        eq("wifi_connected", phone.status(), "wifi_connected");
        eq("auth_ok", phone.status(), "auth_ok");

        // The device checked the token with the (fake) API before saving.
        eq(Integer.valueOf(1), Integer.valueOf(rig.http.requests.size()), "one API request");
        FakeHttp.Request req = rig.http.requests.get(0);
        eq("GET https://api.muse.ai/fetch_vms", req.method + " " + req.url, "the VM lookup");
        eq("Bearer device-access", req.headers.get("Authorization"), "with the device token");
        eq("1.0.0", req.headers.get("X-API-Version"), "API version header");

        // The stored credential file.
        check(rig.store.file().isFile(), "pairing.json exists");
        Map<String, Object> saved = Json.parseObject(readFile(rig.store.file().getPath()));
        eq("[access_token, refresh_token, token_type, username, api_url, api_url_v2, noise_host, "
                        + "access_token_saved_at, sdk_token_hint, node_id, preferred_vm_id, pairing_id]",
                saved.keySet().toString(), "the Python pairing record's fields, in its order");
        eq("device-access", saved.get("access_token"), "access_token");
        eq("device-refresh", saved.get("refresh_token"), "refresh_token");
        eq("device", saved.get("token_type"), "token_type");
        eq("someone", saved.get("username"), "username");
        eq("https://hatch-api.meta.ai", saved.get("api_url"), "api_url");
        eq("https://api.muse.ai", saved.get("api_url_v2"), "api_url_v2");
        eq("hatch.metaaivm.com", saved.get("noise_host"), "noise_host");
        eq("gadget-" + suffix, saved.get("node_id"), "node_id");
        eq("vm-test", saved.get("preferred_vm_id"), "preferred_vm_id");
        eq(FAKE_SDK_TOKEN.substring(0, 12), saved.get("sdk_token_hint"), "sdk_token_hint");
        check(((String) saved.get("pairing_id")).matches("[0-9a-f]{32}"), "pairing_id");
        long age = System.currentTimeMillis() / 1000 - ((Number) saved.get("access_token_saved_at")).longValue();
        check(age >= 0 && age < 60, "access_token_saved_at is now");
        String raw = readFile(rig.store.file().getPath());
        check(!raw.contains("wifi-secret-not-stored") && !raw.contains("HomeNet"), "no Wi-Fi is stored");
        check(!raw.contains(FAKE_SDK_TOKEN), "the SDK token itself is not stored");
        CredentialStore reopened = new CredentialStore(rig.store.file());
        check(reopened.isCurrent() && reopened.pairingProblem() == null, "a new store reads it as a usable pairing");
        eq("device-access", reopened.getAccessToken(), "getAccessToken()");
        eq("gadget-" + suffix, reopened.getNodeId(), "getNodeId()");

        // Setup closes 1.5 s after auth_ok and reports PAIRED.
        check(rig.scheduler.awaitTask(PairingManager.BLE_SHUTDOWN_DELAY_MS), "shutdown scheduled");
        check(rig.server.open, "the link stays up for the phone to read auth_ok");
        check(rig.scheduler.fire(PairingManager.BLE_SHUTDOWN_DELAY_MS), "shutdown fires");
        check(rig.server.closed, "Bluetooth setup closed");
        eq("result:PAIRED", rig.results.last(), "listener told PAIRED");
        check(!rig.server.oversize, "no packet exceeded the MTU");
        eq(PairingManager.Outcome.ALREADY_PAIRED, rig.manager.start(false), "a paired device is left alone unless forced");
        eq("[confirm_required, error_pairing_confirm_required, pairing_confirmed, wifi_connecting, wifi_connected, auth_ok]",
                rig.ui.statuses().toString(), "the UI saw every status");
    }

    /** confirm_app (the Python client's policy) at the minimum ATT MTU, without an SDK token. */
    static void appFlowAtMinimumMtu() throws Exception {
        Rig rig = new Rig(PairingSession.Policy.CONFIRM_APP, 23, null);
        check(rig.manager.start(false) == null, "setup opened (confirm_app)");
        check(rig.results.last().endsWith(":false"), "listener told there is no SDK token");
        Phone phone = new Phone(rig);
        Map<String, Object> info = phone.deviceInfo();
        eq("confirm_app", info.get("pairing_policy"), "device_info policy (confirm_app)");
        eq("[type, node_id, version, device_id, mac, model, pairing_protocol, pairing_auth, pairing_auth_epoch, "
                + "pairing_policy, build_sha, network_ready]", info.keySet().toString(), "device_info fields as Python sends them");
        phone.handshake(info);
        Map<String, Object> confirmed = phone.receive();
        eq("pairing_confirmed", confirmed.get("status"), "confirm_app confirms without a press");
        check(!confirmed.containsKey("sdk_token"), "no sdk_token without one");
        check(!rig.ui.events.contains("confirmRequested"), "no prompt under confirm_app");
        Map<String, Object> p = provision();
        p.remove("preferred_vm_id");
        phone.send(p);
        eq("wifi_connecting", phone.status(), "wifi_connecting (mtu 23)");
        eq("wifi_connected", phone.status(), "wifi_connected (mtu 23)");
        eq("auth_ok", phone.status(), "auth_ok (mtu 23)");
        Map<String, Object> saved = Json.parseObject(readFile(rig.store.file().getPath()));
        check(!saved.containsKey("preferred_vm_id"), "no preferred_vm_id when setup named none");
        eq("none", saved.get("sdk_token_hint"), "sdk_token_hint without a token");
        check(!rig.server.oversize, "no packet exceeded 20 bytes at MTU 23");
        rig.manager.stop();
        eq("result:PAIRED", rig.results.last(), "stop after auth_ok still reports PAIRED");
    }

    /** The API refuses the device token: auth_failed, nothing stored, the phone is dropped. */
    static void rejectedToken() throws Exception {
        Rig rig = new Rig(PairingSession.Policy.CONFIRM_APP, 185, null);
        rig.http.status = 401;
        rig.http.body = "{}";
        rig.manager.start(false);
        Phone phone = new Phone(rig);
        phone.handshake(phone.deviceInfo());
        eq("pairing_confirmed", phone.status(), "confirmed");
        phone.send(provision());
        eq("wifi_connecting", phone.status(), "wifi_connecting");
        eq("wifi_connected", phone.status(), "wifi_connected");
        eq("auth_failed", phone.status(), "auth_failed when the API refuses the token");
        check(!rig.store.file().exists(), "nothing stored after auth_failed");
        long deadline = System.currentTimeMillis() + 2000;
        while (rig.server.disconnects.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10);
        eq("[500]", rig.server.disconnects.toString(), "the phone is dropped");
        check(rig.scheduler.fire(600_000L), "the setup window ends");
        eq("result:WINDOW_CLOSED", rig.results.last(), "listener told WINDOW_CLOSED");

        // Offline: wifi_failed, and the session may try again.
        rig = new Rig(PairingSession.Policy.CONFIRM_APP, 185, null);
        rig.network.online = false;
        rig.manager.start(false);
        phone = new Phone(rig);
        Map<String, Object> info = phone.deviceInfo();
        eq(Boolean.FALSE, info.get("network_ready"), "network_ready false when offline");
        phone.handshake(info);
        phone.status();
        phone.send(map("action", "wifi_scan"));
        eq("[]", Json.compact(phone.receive().get("networks")), "no networks offered when offline");
        phone.send(provision());
        eq("wifi_connecting", phone.status(), "wifi_connecting (offline)");
        eq("wifi_failed", phone.status(), "wifi_failed when offline");
        rig.network.online = true;
        Thread.sleep(50);
        phone.send(provision());
        eq("wifi_connecting", phone.status(), "retry: wifi_connecting");
        eq("wifi_connected", phone.status(), "retry: wifi_connected");
        eq("auth_ok", phone.status(), "retry: auth_ok");
        rig.manager.stop();
    }

    /** The press that never comes, and the user dismissing the prompt. */
    static void pressTimeoutAndDismiss() throws Exception {
        List<Map<String, Object>> all = vectors("vectors.pairing");
        Map<String, Object> v = vector(all, "community_gadget_v5");
        FakeClock clock = new FakeClock();
        PairingSession session = vectorDevice(v, PairingSession.Policy.CONFIRM_PRESS, clock, null);
        FakeServer link = new FakeServer(185);
        ManualScheduler scheduler = new ManualScheduler();
        RecordingUi ui = new RecordingUi();
        SetupController controller = new SetupController(session, s(v, "node_id"), "1.0.0", link, new FakeNetwork(),
                null, null, ui, scheduler, null);
        Mobile mobile = Mobile.fromVector(v);
        controller.handleMessage(Json.compact(hello(v)).getBytes(StandardCharsets.UTF_8), false);
        controller.handleMessage(Json.compact(clientFinishedRecord(v)).getBytes(StandardCharsets.UTF_8), false);
        eq("confirm_required", open(mobile, link.last()).get("status"), "confirm_required sent");
        clock.now += 60_051;
        check(scheduler.fire(60_050), "the press timer fires");
        eq("pairing_confirm_timeout", open(mobile, link.last()).get("status"), "pairing_confirm_timeout sent, sealed");
        eq("[100]", link.disconnects.toString(), "then the phone is dropped");
        eq("[confirmRequested, confirmCleared]", prompts(ui), "prompt shown then cleared");
        check(!controller.confirm(), "a late press confirms nothing");

        // Dismiss.
        session = vectorDevice(v, PairingSession.Policy.CONFIRM_PRESS, new FakeClock(), null);
        link = new FakeServer(185);
        ui = new RecordingUi();
        controller = new SetupController(session, s(v, "node_id"), "1.0.0", link, new FakeNetwork(),
                null, null, ui, new ManualScheduler(), null);
        controller.handleMessage(Json.compact(hello(v)).getBytes(StandardCharsets.UTF_8), false);
        controller.handleMessage(Json.compact(clientFinishedRecord(v)).getBytes(StandardCharsets.UTF_8), false);
        controller.cancelConfirm();
        eq("pairing_confirm_timeout", open(mobile, link.last()).get("status"), "dismiss tells the phone it timed out");
        check(!controller.confirm(), "a press after a dismiss confirms nothing");

        // The phone leaving clears the prompt.
        session = vectorDevice(v, PairingSession.Policy.CONFIRM_PRESS, new FakeClock(), null);
        ui = new RecordingUi();
        controller = new SetupController(session, s(v, "node_id"), "1.0.0", new FakeServer(185), new FakeNetwork(),
                null, null, ui, new ManualScheduler(), null);
        controller.handleMessage(Json.compact(hello(v)).getBytes(StandardCharsets.UTF_8), false);
        controller.handleMessage(Json.compact(clientFinishedRecord(v)).getBytes(StandardCharsets.UTF_8), false);
        controller.onDisconnect();
        eq("[confirmRequested, confirmCleared]", prompts(ui), "a disconnect clears the prompt");
        check(!controller.confirm(), "a press after the phone left confirms nothing");
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> open(Mobile mobile, Object message) throws Exception {
        return mobile.open((Map<String, Object>) message);
    }

    static String prompts(RecordingUi ui) {
        List<String> out = new ArrayList<String>();
        for (String e : ui.events) if (!e.startsWith("status:")) out.add(e);
        return out.toString();
    }

    /** linux/tests/test_ble_setup.py: the plaintext and ordering guards. */
    static void guards() throws Exception {
        List<Map<String, Object>> all = vectors("vectors.pairing");
        Map<String, Object> v = vector(all, "community_app_gadget_v5");
        FakeServer link = new FakeServer(185);
        SetupController c = controller(v, link);
        for (String action : new String[] {"provision_v2", "wifi_scan", "unpair", "set_wifi"}) {
            c.handleMessage(("{\"action\":\"" + action + "\"}").getBytes(StandardCharsets.UTF_8), false);
            eq("error_encryption_required", link.last(), "plaintext " + action + " needs encryption");
        }
        c.handleMessage("not json".getBytes(StandardCharsets.UTF_8), false);
        eq("error_encryption_required", link.last(), "error_invalid_command is never sent in plaintext");
        Map<String, Object> badHello = hello(v);
        badHello.put("version", Long.valueOf(4));
        c.handleMessage(Json.compact(badHello).getBytes(StandardCharsets.UTF_8), false);
        eq("error_pairing_invalid_hello", link.last(), "a bad hello gets a plaintext error");

        link = new FakeServer(185);
        c = controller(v, link);
        c.handleMessage(Json.compact(hello(v)).getBytes(StandardCharsets.UTF_8), false);
        int before = link.count();
        c.handleMessage("{\"action\":\"provision_v2\"}".getBytes(StandardCharsets.UTF_8), false);
        eq(Integer.valueOf(before), Integer.valueOf(link.count()), "plaintext is ignored once pairing starts");
        c.handleMessage("{\"action\":\"get_device_info\"}".getBytes(StandardCharsets.UTF_8), false);
        eq("device_info", ((Map<?, ?>) link.last()).get("type"), "device_info is answered mid-session");

        // A decrypt failure disconnects without a plaintext reply.
        Map<String, Object> rec = clientFinishedRecord(v);
        rec.put("tag", "AAAAAAAAAAAAAAAAAAAAAA");
        before = link.count();
        c.handleMessage(Json.compact(rec).getBytes(StandardCharsets.UTF_8), false);
        eq(Integer.valueOf(before), Integer.valueOf(link.count()), "no reply to a bad record");
        eq("[300]", link.disconnects.toString(), "a bad record disconnects");

        // A wrong first record: the session can never confirm.
        link = new FakeServer(185);
        c = controller(v, link);
        Mobile mobile = Mobile.fromVector(v);
        c.handleMessage(Json.compact(hello(v)).getBytes(StandardCharsets.UTF_8), false);
        c.handleMessage(Json.compact(mobile.seal("{\"action\":\"wifi_scan\"}")).getBytes(StandardCharsets.UTF_8), false);
        eq("error_pairing_confirm_required", open(mobile, link.last()).get("status"), "sensitive command before client finished");
        c.handleMessage(Json.compact(mobile.seal("{\"action\":\"pairing_client_finished\"}")).getBytes(StandardCharsets.UTF_8), false);
        eq("[300]", link.disconnects.toString(), "client finished as the second record ends the session");

        // provision_v2 validation.
        Object[][] changes = {{"access_token", ""}, {"refresh_token", null}, {"token_type", "user"}, {"ssid", null},
                {"password", Long.valueOf(1)}};
        for (Object[] change : changes) {
            link = new FakeServer(185);
            c = controller(v, link);
            mobile = Mobile.fromVector(v);
            c.handleMessage(Json.compact(hello(v)).getBytes(StandardCharsets.UTF_8), false);
            c.handleMessage(Json.compact(clientFinishedRecord(v)).getBytes(StandardCharsets.UTF_8), false);
            mobile.txCounter = 1;
            Map<String, Object> p = provision();
            if (change[1] == null) p.remove((String) change[0]); else p.put((String) change[0], change[1]);
            c.handleMessage(Json.compact(mobile.seal(Json.compact(p))).getBytes(StandardCharsets.UTF_8), false);
            eq("error_missing_credentials", open(mobile, link.last()).get("status"), "provision without " + change[0]);
        }
        String[][] hosts = {{"api_url_v2", "https://api.muse.ai.evil.example"}, {"api_url", "http://api.muse.ai"},
                {"noise_host", "evil.example"}};
        for (String[] change : hosts) {
            link = new FakeServer(185);
            c = controller(v, link);
            mobile = Mobile.fromVector(v);
            c.handleMessage(Json.compact(hello(v)).getBytes(StandardCharsets.UTF_8), false);
            c.handleMessage(Json.compact(clientFinishedRecord(v)).getBytes(StandardCharsets.UTF_8), false);
            mobile.txCounter = 1;
            Map<String, Object> p = provision();
            p.put(change[0], change[1]);
            c.handleMessage(Json.compact(mobile.seal(Json.compact(p))).getBytes(StandardCharsets.UTF_8), false);
            eq("error_invalid_host", open(mobile, link.last()).get("status"), "provision naming " + change[1]);
        }
        eq("vm-1", SetupController.preferredVm("vm-1"), "a VM id is kept");
        eq("", SetupController.preferredVm("has space"), "a VM id with a space is dropped");
        eq("", SetupController.preferredVm(Long.valueOf(3)), "a non-string VM id is dropped");

        // SDK token validation.
        Rig rig = new Rig(PairingSession.Policy.CONFIRM_PRESS, 185, "mgst_tooshort");
        eq(PairingManager.Outcome.INVALID_SDK_TOKEN, rig.manager.start(false), "an invalid SDK token stops pairing");
        check(!rig.server.open, "before setup opens");
    }

    static SetupController controller(Map<String, Object> v, FakeServer link) {
        return new SetupController(vectorDevice(v, PairingSession.Policy.CONFIRM_APP, null, null), s(v, "node_id"),
                "1.0.0", link, new FakeNetwork(), null, null, null, new ManualScheduler(), null);
    }
}
