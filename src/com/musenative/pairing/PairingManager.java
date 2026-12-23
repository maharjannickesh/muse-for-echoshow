package com.musenative.pairing;

import com.musenative.store.CredentialStore;
import com.musenative.store.IdentityStore;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Pair this device with the Muse app over Bluetooth and save the pairing ({@code pair.py}). The
 * app's entry point:
 *
 * <pre>
 *   PairingManager pm = new PairingManager(config, server, store, identity, network, api, ui, listener);
 *   pm.start(false);          // opens Bluetooth setup; listener.onOpen() says what to show
 *   pm.confirm();             // from the Confirm tap, after ui.confirmRequested()
 *   // listener.onResult(PAIRED) once the credentials are in the store
 * </pre>
 */
public final class PairingManager {
    public static final int SETUP_WINDOW_S = 600;
    public static final long BLE_SHUTDOWN_DELAY_MS = 1500;   // time for the phone to read the last status
    /** mgst_ plus 43 canonical base64url characters, as issued by gadgets.muse.ai. */
    private static final Pattern SDK_TOKEN = Pattern.compile("mgst_[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]");

    public enum Outcome {
        PAIRED,
        /** A pairing is saved already; pass {@code force} to pair again. */
        ALREADY_PAIRED,
        INVALID_SDK_TOKEN,
        /** The setup window ended (or {@link #stop()} was called) without pairing. */
        WINDOW_CLOSED,
        BLUETOOTH_UNAVAILABLE
    }

    public static final class Config {
        /** The maker's SDK token ({@code mgst_...}) or null. Never logged; goes out only encrypted. */
        public String sdkToken;
        /** Reported as the firmware version; part of the signed-over transcript. */
        public String version = "0.1.0";
        public PairingSession.Policy policy = PairingSession.Policy.CONFIRM_PRESS;
        public int windowSeconds = SETUP_WINDOW_S;
        /** Development only: accept any API or Noise host from the app. */
        public boolean customServerHosts;
    }

    public interface Listener {
        /** Setup is open: tell the user to pick {@code bleName} in the Muse app. */
        void onOpen(String bleName, int timeoutSeconds, boolean hasSdkToken);

        /** Pairing ended. {@code detail} explains INVALID_SDK_TOKEN and BLUETOOTH_UNAVAILABLE, else null. */
        void onResult(Outcome outcome, String detail);
    }

    private final Config config;
    private final SetupServer server;
    private final CredentialStore store;
    private final IdentityStore.Identity identity;
    private final SetupNetwork network;
    private final MuseApi api;
    private final PairingUi ui;
    private final Listener listener;
    private final Scheduler scheduler;
    private final ServerHosts hosts;

    private final Object lock = new Object();
    private SetupController controller;
    private Scheduler.Cancellable window;
    private Scheduler.Cancellable shutdown;
    private boolean open;
    private boolean completed;

    public PairingManager(Config config, SetupServer server, CredentialStore store, IdentityStore.Identity identity,
                          SetupNetwork network, MuseApi api, PairingUi ui, Listener listener) {
        this(config, server, store, identity, network, api, ui, listener, new Scheduler.Default());
    }

    public PairingManager(Config config, SetupServer server, CredentialStore store, IdentityStore.Identity identity,
                          SetupNetwork network, MuseApi api, PairingUi ui, Listener listener, Scheduler scheduler) {
        this.config = config;
        this.server = server;
        this.store = store;
        this.identity = identity;
        this.network = network;
        this.api = api;
        this.ui = ui;
        this.listener = listener;
        this.scheduler = scheduler;
        this.hosts = new ServerHosts(config.customServerHosts);
    }

    /** The validated SDK token, or null for none. Throws for one gadgets.muse.ai could not have issued. */
    public static String checkSdkToken(String token) {
        if (token == null) return null;
        String t = token.trim();
        if (t.isEmpty()) return null;
        if (!SDK_TOKEN.matcher(t).matches()) {
            throw new IllegalArgumentException("the SDK token is not valid; copy it again from gadgets.muse.ai");
        }
        return t;
    }

    /** The part of an SDK token gadgets.muse.ai shows, or "none". Stored with the pairing; never logged. */
    public static String sdkTokenHint(String token) {
        return token == null || token.isEmpty() ? "none" : token.substring(0, Math.min(12, token.length()));
    }

    /**
     * Open Bluetooth setup until the Muse app pairs this device or the window passes. Returns at once:
     * null when setup opened (the result comes later through {@link Listener#onResult}), else why it
     * didn't (ALREADY_PAIRED, INVALID_SDK_TOKEN or BLUETOOTH_UNAVAILABLE, which the listener got too).
     */
    public Outcome start(boolean force) {
        synchronized (lock) {
            if (open) return null;
            if (store.isPaired() && !force) {
                listener.onResult(Outcome.ALREADY_PAIRED, null);
                return Outcome.ALREADY_PAIRED;
            }
            final String sdkToken;
            try {
                sdkToken = checkSdkToken(config.sdkToken);
            } catch (IllegalArgumentException e) {
                listener.onResult(Outcome.INVALID_SDK_TOKEN, e.getMessage());
                return Outcome.INVALID_SDK_TOKEN;
            }
            PairingSession pairing = new PairingSession(
                    identity.setupNodeId(), identity.deviceId(), identity.mac, config.version, sdkToken, config.policy);
            controller = new SetupController(
                    pairing, identity.setupNodeId(), config.version, server, network,
                    new SetupController.Provisioner() {
                        @Override public void provision(SetupController.Provision c, SetupController.CommitGate gate)
                                throws SetupController.ProvisionFailed {
                            verifyAndSave(c, gate, sdkToken);
                        }
                    },
                    hosts, ui, scheduler,
                    new Runnable() {
                        @Override public void run() { finish(); }
                    });
            final SetupController c = controller;
            try {
                server.open(identity.bleName(), new SetupServer.Callbacks() {
                    @Override public void onWrite(byte[] packet) { c.onWrite(packet); }
                    @Override public void onDisconnect() { c.onDisconnect(); }
                    @Override public void onFailure(String reason) { end(Outcome.BLUETOOTH_UNAVAILABLE, reason); }
                });
            } catch (SetupServer.UnavailableException e) {
                controller = null;
                listener.onResult(Outcome.BLUETOOTH_UNAVAILABLE, e.getMessage());
                return Outcome.BLUETOOTH_UNAVAILABLE;
            }
            open = true;
            completed = false;
            c.start();
            window = scheduler.schedule(new Runnable() {
                @Override public void run() { end(Outcome.WINDOW_CLOSED, null); }
            }, config.windowSeconds * 1000L);
            listener.onOpen(identity.bleName(), config.windowSeconds, sdkToken != null);
            return null;
        }
    }

    /** The Confirm tap. True when a waiting phone was confirmed. */
    public boolean confirm() {
        SetupController c;
        synchronized (lock) {
            c = controller;
        }
        return c != null && c.confirm();
    }

    /** The user dismissed the Confirm prompt: that attempt ends; setup stays open for another. */
    public void cancelConfirm() {
        SetupController c;
        synchronized (lock) {
            c = controller;
        }
        if (c != null) c.cancelConfirm();
    }

    /** Close setup now. Reports WINDOW_CLOSED unless pairing already completed. */
    public void stop() { end(Outcome.WINDOW_CLOSED, null); }

    public boolean isOpen() {
        synchronized (lock) {
            return open;
        }
    }

    private void finish() {
        synchronized (lock) {
            if (!open || completed) return;
            completed = true;
            shutdown = scheduler.schedule(new Runnable() {
                @Override public void run() { end(Outcome.PAIRED, null); }
            }, BLE_SHUTDOWN_DELAY_MS);
        }
    }

    private void end(Outcome outcome, String detail) {
        SetupController c;
        Outcome result;
        synchronized (lock) {
            if (!open) return;
            open = false;
            if (window != null) window.cancel();
            if (shutdown != null) shutdown.cancel();
            window = null;
            shutdown = null;
            c = controller;
            controller = null;
            result = completed ? Outcome.PAIRED : outcome;
        }
        if (c != null) c.stop();
        server.close();
        listener.onResult(result, result == outcome ? detail : null);
    }

    /** Check the device token with the Muse API, then save the pairing ({@code pair._verify_and_save}). */
    private void verifyAndSave(SetupController.Provision c, SetupController.CommitGate gate, String sdkToken)
            throws SetupController.ProvisionFailed {
        String apiUrl = c.apiUrl.startsWith("https://") ? c.apiUrl : "";
        String apiUrlV2 = c.apiUrlV2.startsWith("https://") ? c.apiUrlV2 : "";
        MuseApi.VmLookup lookup = api.fetchVms(c.accessToken, hosts.apiRoot(apiUrlV2));
        if (lookup.vms.isEmpty()) throw new SetupController.ProvisionFailed("auth_failed");

        final Map<String, Object> record = new LinkedHashMap<String, Object>();
        record.put("access_token", c.accessToken);
        record.put("refresh_token", c.refreshToken);
        record.put("token_type", "device");
        record.put("username", c.username);
        record.put("api_url", apiUrl);
        record.put("api_url_v2", apiUrlV2);
        record.put("noise_host", c.noiseHost);
        record.put("access_token_saved_at", Long.valueOf(System.currentTimeMillis() / 1000L));
        // Muse records the SDK token only at pairing.
        record.put("sdk_token_hint", sdkTokenHint(sdkToken));
        // The id device_info offered, which the tokens are for.
        record.put("node_id", identity.setupNodeId());
        if (!c.preferredVmId.isEmpty()) record.put("preferred_vm_id", c.preferredVmId);

        boolean saved = gate.commit(new PairingSession.Commit() {
            @Override public boolean run() {
                try {
                    store.savePairing(record);
                    return true;
                } catch (IOException e) {
                    return false;
                }
            }
        });
        if (!saved) throw new SetupController.ProvisionFailed("error_storage");
    }
}
