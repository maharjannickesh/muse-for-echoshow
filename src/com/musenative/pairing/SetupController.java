package com.musenative.pairing;

import com.musenative.store.Json;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * BLE setup commands: the protocol logic behind the GATT characteristics ({@code ble_setup.py}).
 * Independent of Android: a {@link SetupTransport} delivers writes and sends framed notifications.
 * Messages are handled one at a time on a worker thread, in arrival order, and every send happens
 * under one lock so encrypted record counters reach the phone in order.
 *
 * Under {@link PairingSession.Policy#CONFIRM_PRESS} a finished handshake sends the encrypted
 * {@code confirm_required}, asks {@link PairingUi#confirmRequested()} and waits for
 * {@link #confirm()}, as the firmware waits for its button ({@code esp32/main/app.c}).
 */
public final class SetupController {
    private static final Set<String> SENSITIVE_ACTIONS = new HashSet<String>(Arrays.asList(
            "provision", "provision_v2", "wifi_scan", "ota", "device.ota", "unpair", "set_wifi", "set_auth"));
    private static final Set<String> PLAINTEXT_STATUSES = new HashSet<String>(Arrays.asList(
            "error_encryption_required", "error_pairing_invalid_hello", "error_pairing_unavailable",
            "error_pairing_decrypt"));
    public static final long DISCONNECT_AFTER_ERROR_MS = 300;
    public static final String CURRENT_CONNECTION_LABEL = "Use current connection";
    public static final int VM_ID_MAX = 64;

    /** What provision_v2 handed over. The Wi-Fi fields are deliberately dropped. */
    public static final class Provision {
        public final String accessToken;
        public final String refreshToken;
        public final String username;
        public final String apiUrl;
        public final String apiUrlV2;
        public final String noiseHost;
        /** The VM the Muse app was connected to during setup, or "". */
        public final String preferredVmId;

        public Provision(String accessToken, String refreshToken, String username, String apiUrl, String apiUrlV2,
                         String noiseHost, String preferredVmId) {
            this.accessToken = accessToken;
            this.refreshToken = refreshToken;
            this.username = username;
            this.apiUrl = apiUrl;
            this.apiUrlV2 = apiUrlV2;
            this.noiseHost = noiseHost;
            this.preferredVmId = preferredVmId;
        }
    }

    /** Setup could not finish; {@code status} is what the app is told. */
    public static final class ProvisionFailed extends Exception {
        private static final long serialVersionUID = 1L;
        public final String status;

        public ProvisionFailed(String status) {
            super(status);
            this.status = status;
        }
    }

    /** Persists through the pairing lock: false when the session is no longer the one provisioning. */
    public interface CommitGate { boolean commit(PairingSession.Commit save); }

    /** Verifies the credentials and persists them through {@code gate}; runs on its own thread. */
    public interface Provisioner { void provision(Provision credentials, CommitGate gate) throws ProvisionFailed; }

    private final PairingSession pairing;
    private final String setupNodeId;
    private final String version;
    private final SetupTransport transport;
    private final SetupNetwork network;
    private final Provisioner provisioner;
    private final ServerHosts hosts;
    private final PairingUi ui;
    private final Scheduler scheduler;
    private final Runnable onComplete;

    private final ChunkFraming.Assembler assembler = new ChunkFraming.Assembler();
    private final LinkedBlockingQueue<Runnable> inbox = new LinkedBlockingQueue<Runnable>();
    private final Object txLock = new Object();
    private final Object stateLock = new Object();
    private boolean plaintextBlocked;
    private boolean provisioning;
    private int promptGeneration;               // the session whose press prompt is up, or 0
    private Scheduler.Cancellable promptTimer;
    private volatile Thread worker;
    private static final Runnable STOP = new Runnable() {
        @Override public void run() {}
    };

    public SetupController(PairingSession pairing, String setupNodeId, String version, SetupTransport transport,
                           SetupNetwork network, Provisioner provisioner, ServerHosts hosts, PairingUi ui,
                           Scheduler scheduler, Runnable onComplete) {
        this.pairing = pairing;
        this.setupNodeId = setupNodeId;
        this.version = version;
        this.transport = transport;
        this.network = network;
        this.provisioner = provisioner;
        this.hosts = hosts != null ? hosts : new ServerHosts(false);
        this.ui = ui;
        this.scheduler = scheduler != null ? scheduler : new Scheduler.Default();
        this.onComplete = onComplete;
    }

    // ---- Transport callbacks (any thread) ----------------------------------------------------

    public void onWrite(byte[] packet) {
        final byte[] message = assembler.feed(packet);
        if (message != null) {
            post(new Runnable() {
                @Override public void run() { handleMessage(message, false); }
            });
        }
    }

    public void onDisconnect() {
        assembler.reset();
        synchronized (stateLock) {
            plaintextBlocked = false;
        }
        pairing.reset();
        clearPromptIfStale();
    }

    // ---- The press (any thread) --------------------------------------------------------------

    /**
     * The user pressed Confirm. Returns true when a waiting session was confirmed;
     * {@code pairing_confirmed} (with the SDK token) then goes to the phone from the worker thread.
     */
    public boolean confirm() {
        final int generation = pairing.confirmActiveSession();
        if (generation == 0) return false;
        endPrompt();
        post(new Runnable() {
            @Override public void run() { sendStatus("pairing_confirmed", generation); }
        });
        return true;
    }

    /** The user dismissed the prompt: the phone is told the confirmation timed out and is dropped. */
    public void cancelConfirm() {
        final int generation;
        synchronized (stateLock) {
            generation = promptGeneration;
        }
        if (generation == 0 || !pairing.isCurrent(generation)) return;
        pairing.disarmConfirmation(generation);
        endPrompt();
        post(new Runnable() {
            @Override public void run() { endUnconfirmed(generation); }
        });
    }

    private void endUnconfirmed(int generation) {
        if (!pairing.isCurrent(generation)) return;
        sendStatus(PairingSession.TIMEOUT_STATUS, generation);
        transport.disconnect(100);
    }

    private void startPrompt(final int generation) {
        // Emit the required prompt before arming: an early press must not make pairing_confirmed
        // overtake the record the phone expects first.
        if (!sendEncryptedStatus("confirm_required", generation)) {
            transport.disconnect(DISCONNECT_AFTER_ERROR_MS);
            return;
        }
        if (!pairing.armConfirmation(generation)) return;
        synchronized (stateLock) {
            if (promptTimer != null) promptTimer.cancel();
            promptGeneration = generation;
            promptTimer = scheduler.schedule(new Runnable() {
                @Override public void run() { promptTimedOut(generation); }
            }, PairingSession.CONFIRM_TIMEOUT_MS + 50);
        }
        if (ui != null) ui.confirmRequested();
    }

    private void promptTimedOut(final int generation) {
        synchronized (stateLock) {
            if (promptGeneration != generation) return;
        }
        endPrompt();
        post(new Runnable() {
            @Override public void run() { endUnconfirmed(generation); }
        });
    }

    private void endPrompt() {
        synchronized (stateLock) {
            if (promptGeneration == 0) return;
            promptGeneration = 0;
            if (promptTimer != null) promptTimer.cancel();
            promptTimer = null;
        }
        if (ui != null) ui.confirmCleared();
    }

    /** A reset, a new hello or a disconnect ended the session the prompt belonged to. */
    private void clearPromptIfStale() {
        int generation;
        synchronized (stateLock) {
            generation = promptGeneration;
        }
        if (generation != 0 && !pairing.isCurrent(generation)) endPrompt();
    }

    // ---- Lifecycle ---------------------------------------------------------------------------

    public void start() {
        Thread t = new Thread(new Runnable() {
            @Override public void run() { runLoop(); }
        }, "ble-setup");
        t.setDaemon(true);
        worker = t;
        t.start();
    }

    public void stop() {
        if (worker != null) inbox.add(STOP);
        endPrompt();
    }

    private void runLoop() {
        while (true) {
            Runnable task;
            try {
                task = inbox.take();
            } catch (InterruptedException e) {
                return;
            }
            if (task == STOP) {
                worker = null;
                return;
            }
            try {
                task.run();
            } catch (RuntimeException e) {
                // one bad command must not end setup
            }
        }
    }

    /** Runs on the worker thread once {@link #start()} was called; inline before that (tests). */
    private void post(Runnable task) {
        if (worker != null) inbox.add(task); else task.run();
    }

    // ---- Dispatch ----------------------------------------------------------------------------

    public void handleMessage(byte[] raw, boolean decrypted) {
        Map<String, Object> command;
        try {
            command = Json.parseObject(PairingCrypto.utf8Strict(raw));
        } catch (Exception e) {
            sendStatus("error_invalid_command", 0);
            return;
        }
        String action = Json.text(command, "action");
        boolean blocked;
        synchronized (stateLock) {
            blocked = plaintextBlocked;
        }

        if (!decrypted && action.equals("pairing_client_hello")) {
            handleHello(command);
        } else if (!decrypted && action.equals("pairing_encrypted")) {
            handleRecord(command);
        } else if (action.equals("get_device_info")) {
            // Public metadata, safe in plaintext at any point. Apps re-read it when they restart a
            // handshake on the same connection.
            sendJson(deviceInfo());
        } else if (!decrypted && blocked) {
            // plaintext command ignored after pairing started
        } else if (!decrypted && SENSITIVE_ACTIONS.contains(action)) {
            sendStatus("error_encryption_required", 0);
        } else if (decrypted && action.equals("pairing_client_finished")) {
            handleClientFinished(command);
        } else if (decrypted && SENSITIVE_ACTIONS.contains(action) && !pairing.confirmed()) {
            sendStatus("error_pairing_confirm_required", 0);
        } else if (decrypted && action.equals("wifi_scan")) {
            handleWifiScan();
        } else if (decrypted && action.equals("provision_v2")) {
            handleProvision(command);
        } else {
            sendStatus("error_unknown_action", 0);
        }
        clearPromptIfStale();
    }

    public Map<String, Object> deviceInfo() {
        Map<String, Object> info = new LinkedHashMap<String, Object>();
        info.put("type", "device_info");
        info.put("node_id", setupNodeId);
        info.put("version", version);
        info.putAll(pairing.deviceInfo());
        info.put("build_sha", "");
        info.put("network_ready", Boolean.valueOf(network.cachedOnline()));
        return info;
    }

    private void handleHello(Map<String, Object> command) {
        Map<String, Object> ready;
        try {
            ready = pairing.handleHello(command);
        } catch (PairingSession.PairingException e) {
            sendStatus(e.status, 0);
            return;
        }
        synchronized (stateLock) {
            plaintextBlocked = true;
        }
        sendJson(ready);
    }

    private void handleRecord(Map<String, Object> envelope) {
        String plaintext;
        try {
            plaintext = pairing.decrypt(envelope);
        } catch (PairingSession.PairingException e) {
            sendStatus(e.status, 0);
            transport.disconnect(DISCONNECT_AFTER_ERROR_MS);
            return;
        }
        handleMessage(plaintext.getBytes(StandardCharsets.UTF_8), true);
    }

    private void handleClientFinished(Map<String, Object> command) {
        int generation = pairing.handleClientFinished(command);
        if (generation == 0) {
            sendStatus("error_pairing_decrypt", 0);
            transport.disconnect(DISCONNECT_AFTER_ERROR_MS);
            return;
        }
        if (pairing.policy() == PairingSession.Policy.CONFIRM_PRESS) {
            startPrompt(generation);
        } else {
            sendStatus("pairing_confirmed", generation);   // the app collected consent
        }
    }

    private void handleWifiScan() {
        List<Object> networks = new ArrayList<Object>();
        if (network.cachedOnline()) {
            // Marked open so the apps skip the password field; whatever comes back is ignored.
            String ssid = network.currentSsid();
            Map<String, Object> entry = new LinkedHashMap<String, Object>();
            entry.put("ssid", ssid == null || ssid.isEmpty() ? CURRENT_CONNECTION_LABEL : ssid);
            entry.put("rssi", Long.valueOf(-40));
            entry.put("secure", Boolean.FALSE);
            networks.add(entry);
        }
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("type", "wifi_scan_result");
        result.put("networks", networks);
        sendEncryptedJson(result, 0);
    }

    /** provision_v2's preferred_vm_id when it is a VM id (1 to 64 printable ASCII, no spaces), else "". */
    static String preferredVm(Object value) {
        if (!(value instanceof String)) return "";
        String s = (String) value;
        if (s.isEmpty() || s.length() > VM_ID_MAX) return "";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '!' || c > '~') return "";
        }
        return s;
    }

    private void handleProvision(Map<String, Object> command) {
        if (!(command.get("ssid") instanceof String)
                || !(command.get("password") instanceof String)
                || Json.text(command, "access_token").isEmpty()
                || Json.text(command, "refresh_token").isEmpty()
                || !Json.text(command, "token_type").equals("device")) {
            sendStatus("error_missing_credentials", 0);
            return;
        }
        // Setup may name the servers the device sends its credentials to; one this client doesn't
        // allow refuses the whole command before any of it is applied.
        if (!(hosts.apiAllowed(Json.text(command, "api_url"))
                && hosts.apiAllowed(Json.text(command, "api_url_v2"))
                && hosts.noiseAllowed(Json.text(command, "noise_host")))) {
            sendStatus("error_invalid_host", 0);
            return;
        }
        int generation = 0;
        String refusal;
        synchronized (stateLock) {
            if (provisioning) {
                refusal = "error_operation_in_progress";
            } else {
                generation = pairing.markProvisioning();
                refusal = generation != 0 ? null : "error_pairing_confirm_required";
                provisioning = generation != 0;
            }
        }
        // Sent after the lock is released: sendStatus() takes stateLock itself.
        if (refusal != null) {
            sendStatus(refusal, 0);
            return;
        }
        final Provision credentials = new Provision(
                Json.text(command, "access_token"), Json.text(command, "refresh_token"),
                Json.text(command, "username"), Json.text(command, "api_url"), Json.text(command, "api_url_v2"),
                Json.text(command, "noise_host"), preferredVm(command.get("preferred_vm_id")));
        final int gen = generation;
        Thread t = new Thread(new Runnable() {
            @Override public void run() { runProvision(credentials, gen); }
        }, "provision");
        t.setDaemon(true);
        t.start();
    }

    private void runProvision(Provision credentials, final int generation) {
        try {
            sendStatus("wifi_connecting", generation);
            if (!network.isOnline()) {
                // Stay in provisioning so the app can retry, as the firmware does.
                pairing.extendProvisioning(generation);
                sendStatus("wifi_failed", generation);
                return;
            }
            sendStatus("wifi_connected", generation);
            try {
                provisioner.provision(credentials, new CommitGate() {
                    @Override public boolean commit(PairingSession.Commit save) {
                        return pairing.commitProvisioning(generation, save);
                    }
                });
            } catch (ProvisionFailed e) {
                sendStatus(e.status, generation);
                transport.disconnect(500);
                return;
            }
            sendStatus("auth_ok", generation);
            if (onComplete != null) onComplete.run();
        } finally {
            synchronized (stateLock) {
                provisioning = false;
            }
        }
    }

    // ---- Sending -----------------------------------------------------------------------------

    public void sendStatus(String status, int generation) {
        synchronized (txLock) {
            Map<String, Object> envelope = pairing.encryptStatus(status, generation);
            if (envelope != null) {
                sendLocked(Json.compact(envelope));
                if (ui != null) ui.status(status);
                return;
            }
            boolean blocked;
            synchronized (stateLock) {
                blocked = plaintextBlocked;
            }
            if (generation != 0 || blocked || !PLAINTEXT_STATUSES.contains(status)) return;   // suppressed
            transport.sendPackets(Collections.singletonList(status.getBytes(StandardCharsets.UTF_8)));
            if (ui != null) ui.status(status);
        }
    }

    /** A status that must go encrypted or not at all; true when it went. */
    private boolean sendEncryptedStatus(String status, int generation) {
        synchronized (txLock) {
            Map<String, Object> envelope = pairing.encryptStatus(status, generation);
            if (envelope == null) return false;
            sendLocked(Json.compact(envelope));
            if (ui != null) ui.status(status);
            return true;
        }
    }

    public void sendJson(Map<String, Object> obj) {
        synchronized (txLock) {
            sendLocked(Json.compact(obj));
        }
    }

    public void sendEncryptedJson(Map<String, Object> obj, int generation) {
        synchronized (txLock) {
            Map<String, Object> envelope = pairing.encryptJson(Json.compact(obj), generation);
            if (envelope == null) return;   // no session
            sendLocked(Json.compact(envelope));
        }
    }

    private void sendLocked(String text) {
        transport.sendPackets(ChunkFraming.encodeChunks(text.getBytes(StandardCharsets.UTF_8), transport.mtu()));
    }
}
