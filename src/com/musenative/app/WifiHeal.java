package com.musenative.app;

import android.content.Context;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.SystemClock;
import android.util.Log;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.util.concurrent.TimeUnit;

/**
 * The Echo's Wi-Fi radio sometimes comes out of a hop between access points in a slow
 * state: every packet then takes 100-300 ms instead of 2-5 ms, and it stays that way for
 * hours, until the next hop. Calls placed in that state connect and then hear nothing.
 * Joining the network again clears it, so this measures the delay to the router twice a
 * minute and re-joins when it is slow and no call is in progress.
 */
final class WifiHeal {
    interface Busy { boolean busy(); }
    private static final String TAG = "MuseNative";
    private static final int SLOW_MS = 60;
    private static boolean started, first;
    static volatile boolean test;

    static synchronized void start(Context c, final Busy busy) {
        if (started) return;
        started = true;
        final Context app = c.getApplicationContext();
        Thread t = new Thread(new Runnable() { public void run() { loop(app, busy); } }, "muse-wifi-heal");
        t.setDaemon(true);
        t.start();
    }

    private static void loop(Context app, Busy busy) {
        WifiManager wm = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
        File log = new File(app.getFilesDir(), "wifi-heal.log");
        int slow = 0, tries = 0; long lastJoin = 0; boolean told = false;
        while (true) {
            try {
                Thread.sleep(30000);
                WifiInfo wi = wm.getConnectionInfo();
                int gw = wm.getDhcpInfo() == null ? 0 : wm.getDhcpInfo().gateway;
                if (wi == null || wi.getSupplicantState() != SupplicantState.COMPLETED || gw == 0) { slow = 0; continue; }
                String ip = (gw & 255) + "." + ((gw >> 8) & 255) + "." + ((gw >> 16) & 255) + "." + ((gw >> 24) & 255);
                int ms = ping(ip);
                if (!first) { first = true; Log.i(TAG, "wifi check: " + ms + " ms to the router"); }
                if (test) { test = false; ms = 999; slow = 1; lastJoin = 0; }      // --es wifiheal test: run the re-join once
                if (ms < 0) continue;                          // no answer says nothing: some routers do not answer pings
                if (ms <= SLOW_MS) {
                    if (told) note(log, "wifi fine again: " + ms + " ms to the router");
                    slow = 0; tries = 0; told = false;
                    continue;
                }
                slow++;
                if (slow < 2 || busy.busy()) continue;         // two slow readings in a row, and never during a call
                long now = SystemClock.elapsedRealtime();
                if (lastJoin != 0 && now - lastJoin < (tries < 3 ? 60000 : 600000)) continue;   // after three tries it is something else: look again every ten minutes
                lastJoin = now; tries++; told = true;
                boolean d = wm.disconnect();
                Thread.sleep(1500);
                boolean r = wm.reconnect();
                note(log, "wifi slow (" + ms + " ms to the router): joining again, try " + tries + " -> " + (d && r ? "asked" : "REFUSED by the system"));
            } catch (InterruptedException e) { return; }
            catch (Throwable t) { Log.w(TAG, "wifi heal: " + t); }
        }
    }

    /** Average round trip of five pings in ms, or -1 when there was no answer. */
    private static int ping(String ip) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[] { "/system/bin/ping", "-c", "5", "-i", "0.2", "-W", "1", ip });
            BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line, stats = null;
            while ((line = in.readLine()) != null) if (line.contains("min/avg")) stats = line;
            if (!p.waitFor(8, TimeUnit.SECONDS) || stats == null) return -1;
            String[] v = stats.substring(stats.indexOf('=') + 1).trim().split("/");
            return Math.round(Float.parseFloat(v[1]));
        } catch (Throwable t) { return -1; }
        finally { if (p != null) p.destroy(); }
    }

    private static void note(File log, String s) {
        Log.i(TAG, s);
        try {
            if (log.length() > 200000) log.delete();
            FileWriter w = new FileWriter(log, true);
            w.write(new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(new java.util.Date()) + " " + s + "\n");
            w.close();
        } catch (Throwable ignored) {}
    }
}
