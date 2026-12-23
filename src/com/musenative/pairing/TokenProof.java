package com.musenative.pairing;

import com.musenative.crypto.Hkdf;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Token proof v1 ({@code protocols/mgcommands.h}, vectors in
 * {@code protocols/test-vectors/mg-token-proof-v1.json}): how a set-up BLE gadget and the app prove
 * to each other that they hold the device token. K = HKDF-SHA256(salt "mg token proof v1", IKM access
 * token, info node_id, 32). Only gadgets that serve the musegadgets BLE service use it; a device that
 * talks to Muse over the network (the Python Linux client, this app) does not.
 */
public final class TokenProof {
    public static final int NONCE_LEN = 16;
    public static final int MAC_LEN = 32;
    private static final byte[] SALT = ascii("mg token proof v1");
    private static final byte[] DEVICE_LABEL = ascii("mg token proof v1 device");
    private static final byte[] CLIENT_LABEL = ascii("mg token proof v1 client");
    private static final byte COMMAND = 0x22;

    private TokenProof() {}

    public static byte[] deriveKey(String accessToken, String nodeId) {
        return Hkdf.derive(SALT, accessToken.getBytes(StandardCharsets.UTF_8),
                nodeId.getBytes(StandardCharsets.UTF_8), 32);
    }

    public static byte[] deviceMac(byte[] k, byte[] clientNonce, byte[] deviceNonce) {
        return hmac(k, DEVICE_LABEL, clientNonce, deviceNonce);
    }

    public static byte[] clientMac(byte[] k, byte[] clientNonce, byte[] deviceNonce) {
        return hmac(k, CLIENT_LABEL, clientNonce, deviceNonce);
    }

    /** The device's answer to a challenge frame {@code 22 00 || client_nonce}: {@code 22 01 || device_nonce || device_mac}. */
    public static byte[] responseFrame(byte[] k, byte[] challengeFrame, byte[] deviceNonce) {
        if (challengeFrame.length != 2 + NONCE_LEN || challengeFrame[0] != COMMAND || challengeFrame[1] != 0x00
                || deviceNonce.length != NONCE_LEN) {
            throw new IllegalArgumentException("not a token proof challenge");
        }
        byte[] clientNonce = java.util.Arrays.copyOfRange(challengeFrame, 2, 2 + NONCE_LEN);
        byte[] mac = deviceMac(k, clientNonce, deviceNonce);
        byte[] out = new byte[2 + NONCE_LEN + MAC_LEN];
        out[0] = COMMAND;
        out[1] = 0x01;
        System.arraycopy(deviceNonce, 0, out, 2, NONCE_LEN);
        System.arraycopy(mac, 0, out, 2 + NONCE_LEN, MAC_LEN);
        return out;
    }

    /** Check the client's confirm frame {@code 22 02 || client_mac} in constant time. */
    public static boolean verifyConfirm(byte[] k, byte[] clientNonce, byte[] deviceNonce, byte[] confirmFrame) {
        if (confirmFrame.length != 2 + MAC_LEN || confirmFrame[0] != COMMAND || confirmFrame[1] != 0x02) return false;
        byte[] got = java.util.Arrays.copyOfRange(confirmFrame, 2, 2 + MAC_LEN);
        return MessageDigest.isEqual(got, clientMac(k, clientNonce, deviceNonce));
    }

    /** {@code 22 03 01} (matched) or {@code 22 03 00}. */
    public static byte[] resultFrame(boolean matched) {
        return new byte[] {COMMAND, 0x03, (byte) (matched ? 1 : 0)};
    }

    private static byte[] hmac(byte[] key, byte[]... parts) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
            for (byte[] p : parts) mac.update(p);
            return mac.doFinal();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }
}
