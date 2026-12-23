package com.musenative.pairing;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * {@link SetupNetwork} by a TCP connection to the Muse API host on port 443, as the Python client
 * probes ({@code network.is_online}, {@code pair._SystemNetwork}): get_device_info and wifi_scan read
 * the latest answer of a probe on its own thread, run when setup opens and every 10 s after.
 */
public final class TcpSetupNetwork implements SetupNetwork {
    /** Supplies the SSID the device is on, or null. */
    public interface SsidSource { String currentSsid(); }

    private final String host;
    private final int timeoutMs;
    private final long refreshMs;
    private final SsidSource ssid;
    private volatile boolean online;
    private volatile boolean stopped;
    private final Object wake = new Object();

    public TcpSetupNetwork(SsidSource ssid) { this("api.muse.ai", 5000, 10_000, ssid); }

    public TcpSetupNetwork(String host, int timeoutMs, long refreshMs, SsidSource ssid) {
        this.host = host;
        this.timeoutMs = timeoutMs;
        this.refreshMs = refreshMs;
        this.ssid = ssid;
    }

    /** Start probing, and wait at most {@code waitMs} for the first answer (offline until then). */
    public void start(long waitMs) {
        stopped = false;
        final Object answered = new Object();
        final boolean[] done = {false};
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                online = probe();
                synchronized (answered) {
                    done[0] = true;
                    answered.notifyAll();
                }
                while (!stopped) {
                    synchronized (wake) {
                        try {
                            wake.wait(refreshMs);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                    if (!stopped) online = probe();
                }
            }
        }, "network-probe");
        t.setDaemon(true);
        t.start();
        synchronized (answered) {
            long deadline = System.currentTimeMillis() + waitMs;
            while (!done[0]) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                try {
                    answered.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    public void stop() {
        stopped = true;
        synchronized (wake) {
            wake.notifyAll();
        }
    }

    private boolean probe() {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, 443), timeoutMs);
            return true;
        } catch (IOException e) {
            return false;
        } catch (RuntimeException e) {
            return false;
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
                // closing a probe socket
            }
        }
    }

    @Override public boolean isOnline() {
        boolean now = probe();
        online = now;
        return now;
    }

    @Override public boolean cachedOnline() { return online; }

    @Override public String currentSsid() { return ssid == null ? null : ssid.currentSsid(); }
}
