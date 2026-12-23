package com.musenative.app;

import android.content.Context;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.util.Log;
import com.musenative.pairing.MuseApi;
import com.musenative.pairing.PairingManager;
import com.musenative.pairing.PairingSession;
import com.musenative.pairing.PairingUi;
import com.musenative.pairing.TcpSetupNetwork;
import com.musenative.pairing.android.BleSetupServer;
import com.musenative.store.CredentialStore;
import com.musenative.store.IdentityStore;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/** Owns the saved pairing and the one-time Bluetooth pairing with the Muse phone app. */
final class PairingFlow {
    static final String TAG = "MuseNative";
    static final String USER_AGENT = "musegadget/0.1.0 (android; echo-show)";
    interface Ui { void text(String main, String sub); void paired(); void confirmNeeded(boolean on); }

    final CredentialStore store;
    final IdentityStore.Identity identity;
    final MuseApi api = new MuseApi(new MuseApi.UrlConnectionHttp(), USER_AGENT);
    private final Context ctx;
    private final Ui ui;
    private PairingManager manager;
    private TcpSetupNetwork network;

    PairingFlow(Context ctx, Ui ui) throws java.io.IOException {
        this.ctx = ctx; this.ui = ui;
        store = new CredentialStore(new File(ctx.getFilesDir(), "pairing.json"));
        identity = IdentityStore.loadOrCreate(new File(ctx.getFilesDir(), "identity.json"));
    }

    boolean isPaired() { return store.isPaired() && store.pairingProblem() == null; }

    /** The SDK token lives in the app's private storage. A copy dropped in the external files dir is moved in. */
    String sdkToken() {
        File in = new File(ctx.getFilesDir(), "sdk_token");
        try {
            File ext = new File(ctx.getExternalFilesDir(null), "sdk_token");
            if (ext.exists()) {
                byte[] b = read(ext);
                FileOutputStream o = new FileOutputStream(in); o.write(b); o.close();
                in.setReadable(false, false); in.setReadable(true, true);
                ext.delete();
            }
            return in.exists() ? new String(read(in), "UTF-8").trim() : null;
        } catch (Exception e) { Log.w(TAG, "sdk token", e); return null; }
    }

    private static byte[] read(File f) throws java.io.IOException {
        FileInputStream i = new FileInputStream(f);
        try { byte[] b = new byte[(int) f.length()]; int n = 0; while (n < b.length) { int k = i.read(b, n, b.length - n); if (k < 0) break; n += k; } return b; }
        finally { i.close(); }
    }

    void start(final boolean pressToConfirm) {
        new Thread(new Runnable() { public void run() {
            try {
                String token = sdkToken();
                try { token = PairingManager.checkSdkToken(token); } catch (IllegalArgumentException bad) { token = null; }
                if (token == null) { ui.text("No valid SDK token on this device", ""); return; }
                PairingManager.Config cfg = new PairingManager.Config();
                cfg.sdkToken = token;
                cfg.policy = pressToConfirm ? PairingSession.Policy.CONFIRM_PRESS : PairingSession.Policy.CONFIRM_APP;
                network = new TcpSetupNetwork(new TcpSetupNetwork.SsidSource() { public String currentSsid() {
                    try {
                        WifiInfo w = ((WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE)).getConnectionInfo();
                        String s = w == null ? null : w.getSSID();
                        if (s == null || s.contains("unknown")) return "Wi-Fi";
                        return s.replace("\"", "");
                    } catch (Throwable t) { return "Wi-Fi"; }
                } });
                network.start(3000);
                manager = new PairingManager(cfg, new BleSetupServer(ctx), store, identity, network, api,
                    new PairingUi() {
                        public void confirmRequested() { Log.i(TAG, "pairing: confirm requested"); ui.confirmNeeded(true); }
                        public void confirmCleared() { ui.confirmNeeded(false); }
                        public void status(String s) { Log.i(TAG, "pairing status: " + s); }
                    },
                    new PairingManager.Listener() {
                        public void onOpen(String bleName, int timeoutSeconds, boolean hasSdkToken) {
                            Log.i(TAG, "pairing open as " + bleName + " for " + timeoutSeconds + " s, token=" + hasSdkToken);
                            ui.text("Add \u201c" + bleName + "\u201d in the Muse app", "Settings \u203a Devices \u203a Add Device  (Developer mode: Allow community devices)");
                        }
                        public void onResult(PairingManager.Outcome o, String detail) {
                            Log.i(TAG, "pairing result " + o + " " + detail);
                            try { if (network != null) network.stop(); } catch (Throwable ignored) {}
                            if (o == PairingManager.Outcome.PAIRED || o == PairingManager.Outcome.ALREADY_PAIRED) ui.paired();
                            else ui.text(o == PairingManager.Outcome.BLUETOOTH_UNAVAILABLE ? "Bluetooth is not available" : o == PairingManager.Outcome.WINDOW_CLOSED ? "Pairing closed \u2013 tap to open again" : "Pairing failed: " + o, detail == null ? "" : detail);
                        }
                    });
                PairingManager.Outcome o = manager.start(false);
                Log.i(TAG, "pairing start -> " + o);
            } catch (Throwable t) { Log.e(TAG, "pairing", t); ui.text("Pairing could not start", String.valueOf(t.getMessage())); }
        } }, "pairing").start();
    }

    boolean open() { return manager != null && manager.isOpen(); }
    void confirm() { final PairingManager m = manager; if (m != null) new Thread(new Runnable() { public void run() { m.confirm(); } }).start(); }
    void stop() { final PairingManager m = manager; if (m != null) new Thread(new Runnable() { public void run() { m.stop(); } }).start(); }
}
