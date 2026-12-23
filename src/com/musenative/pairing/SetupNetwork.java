package com.musenative.pairing;

/** Whether the device is online, for setup. This device sets up only when it already is. */
public interface SetupNetwork {
    /** Checks now; can take seconds. Only provisioning, on its own thread, waits on it. */
    boolean isOnline();

    /** The latest check's answer, at once, for get_device_info and wifi_scan. */
    boolean cachedOnline();

    /** The Wi-Fi network the device is on, or null/"" when unknown (the app then shows a generic entry). */
    String currentSsid();
}
