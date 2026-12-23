package com.musenative.pairing;

/** The BLE peripheral that carries setup: {@code com.musenative.pairing.android.BleSetupServer}. */
public interface SetupServer extends SetupTransport {
    interface Callbacks {
        /** One write to the RX characteristic. */
        void onWrite(byte[] packet);

        void onDisconnect();

        /** Advertising or the GATT service stopped working after {@link SetupServer#open}. */
        void onFailure(String reason);
    }

    /** Bluetooth can't be used; the message says why. */
    final class UnavailableException extends Exception {
        private static final long serialVersionUID = 1L;
        public UnavailableException(String message) { super(message); }
    }

    /** Register the setup service and start advertising as {@code localName}. */
    void open(String localName, Callbacks callbacks) throws UnavailableException;

    /** Stop advertising, drop the phone and remove the service. Safe to call twice. */
    void close();
}
