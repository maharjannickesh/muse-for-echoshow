package com.musenative.pairing;

/**
 * What pairing asks of the screen. Calls arrive on pairing's own threads: post to the UI thread.
 * None of the arguments is a secret.
 */
public interface PairingUi {
    /**
     * A phone finished the handshake and the device must be pressed (policy {@code confirm_press}):
     * show a Confirm control and call {@link PairingManager#confirm()} when the user taps it. The
     * phone gives up after 60 s.
     */
    void confirmRequested();

    /** The prompt is over (confirmed, timed out, dismissed, the phone left or started again): hide it. */
    void confirmCleared();

    /** A setup status went to the phone: pairing_confirmed, wifi_connecting, wifi_connected, auth_ok, auth_failed... */
    void status(String status);
}
