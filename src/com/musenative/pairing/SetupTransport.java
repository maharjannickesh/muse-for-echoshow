package com.musenative.pairing;

import java.util.List;

/** What the setup protocol needs of the BLE link: the TX characteristic and the connection. */
public interface SetupTransport {
    /** Notify each packet in order; blocks until all are handed to the radio. */
    void sendPackets(List<byte[]> packets);

    /** The connection's ATT MTU (23 until the phone negotiates one). */
    int mtu();

    /** Drop the connected phone after {@code delayMs}. */
    void disconnect(long delayMs);
}
