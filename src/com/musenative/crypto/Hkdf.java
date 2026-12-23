package com.musenative.crypto;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** HKDF-SHA256 (RFC 5869) plus the raw HMAC-SHA256 it is built on. */
public final class Hkdf {
    private Hkdf() {}

    public static final int HASH_LEN = 32;

    public static byte[] hmac(byte[] key, byte[]... parts) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            // An empty key is legal for HMAC but SecretKeySpec rejects length 0;
            // a 32-zero-byte key is identical after HMAC's zero padding.
            byte[] k = (key == null || key.length == 0) ? new byte[HASH_LEN] : key;
            mac.init(new SecretKeySpec(k, "HmacSHA256"));
            for (byte[] p : parts) mac.update(p);
            return mac.doFinal();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    /** PRK = HMAC(salt, ikm). A null or empty salt means HashLen zero bytes. */
    public static byte[] extract(byte[] salt, byte[] ikm) {
        return hmac(salt, ikm == null ? new byte[0] : ikm);
    }

    /** OKM of {@code length} bytes (at most 255 * 32). Null info means empty. */
    public static byte[] expand(byte[] prk, byte[] info, int length) {
        if (length < 0 || length > 255 * HASH_LEN) throw new IllegalArgumentException("bad HKDF length");
        byte[] inf = info == null ? new byte[0] : info;
        byte[] out = new byte[length];
        byte[] t = new byte[0];
        int pos = 0;
        for (int counter = 1; pos < length; counter++) {
            t = hmac(prk, t, inf, new byte[] {(byte) counter});
            int n = Math.min(HASH_LEN, length - pos);
            System.arraycopy(t, 0, out, pos, n);
            pos += n;
        }
        return out;
    }

    public static byte[] derive(byte[] salt, byte[] ikm, byte[] info, int length) {
        return expand(extract(salt, ikm), info, length);
    }
}
