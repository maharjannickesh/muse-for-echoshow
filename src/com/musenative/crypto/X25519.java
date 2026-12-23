package com.musenative.crypto;

/**
 * Pure-Java X25519 (RFC 7748). Android 11 (API 30) has no XDH provider, so this
 * is implemented here. Field arithmetic follows the public-domain TweetNaCl
 * layout: 16 limbs of 16 bits held in longs; no secret-dependent branches.
 */
public final class X25519 {
    private X25519() {}

    private static final long[] A24 = {0xDB41, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
    private static final byte[] BASE = new byte[32];
    static { BASE[0] = 9; }

    /** Public key for a 32-byte private key (scalar is clamped internally). */
    public static byte[] publicKey(byte[] privateKey32) {
        return scalarMult(privateKey32, BASE);
    }

    /**
     * Raw X25519 shared secret (32 bytes). Does NOT reject an all-zero result;
     * callers that need that check use {@link #isAllZero(byte[])}.
     */
    public static byte[] shared(byte[] privateKey32, byte[] peerPublic32) {
        return scalarMult(privateKey32, peerPublic32);
    }

    /** Constant-time all-zero check, for low-order point rejection. */
    public static boolean isAllZero(byte[] b) {
        int acc = 0;
        for (int i = 0; i < b.length; i++) acc |= b[i];
        return acc == 0;
    }

    private static byte[] scalarMult(byte[] n, byte[] p) {
        if (n == null || n.length != 32) throw new IllegalArgumentException("private key must be 32 bytes");
        if (p == null || p.length != 32) throw new IllegalArgumentException("public key must be 32 bytes");
        byte[] z = new byte[32];
        System.arraycopy(n, 0, z, 0, 32);
        z[31] = (byte) ((n[31] & 127) | 64);
        z[0] &= (byte) 248;
        long[] x = new long[16];
        unpack(x, p);
        long[] a = new long[16], b = new long[16], c = new long[16], d = new long[16];
        long[] e = new long[16], f = new long[16];
        for (int i = 0; i < 16; i++) b[i] = x[i];
        a[0] = 1;
        d[0] = 1;
        for (int i = 254; i >= 0; --i) {
            int r = ((z[i >>> 3] & 0xff) >>> (i & 7)) & 1;
            sel(a, b, r);
            sel(c, d, r);
            add(e, a, c);
            sub(a, a, c);
            add(c, b, d);
            sub(b, b, d);
            mul(d, e, e);
            mul(f, a, a);
            mul(a, c, a);
            mul(c, b, e);
            add(e, a, c);
            sub(a, a, c);
            mul(b, a, a);
            sub(c, d, f);
            mul(a, c, A24);
            add(a, a, d);
            mul(c, c, a);
            mul(a, d, f);
            mul(d, b, x);
            mul(b, e, e);
            sel(a, b, r);
            sel(c, d, r);
        }
        inv(c, c);
        mul(a, a, c);
        byte[] q = new byte[32];
        pack(q, a);
        java.util.Arrays.fill(z, (byte) 0);
        return q;
    }

    private static void car(long[] o) {
        for (int i = 0; i < 16; i++) {
            o[i] += (1L << 16);
            long c = o[i] >> 16;
            if (i < 15) o[i + 1] += c - 1;
            else o[0] += 38 * (c - 1);
            o[i] -= c << 16;
        }
    }

    private static void sel(long[] p, long[] q, int b) {
        long c = ~((long) b - 1);
        for (int i = 0; i < 16; i++) {
            long t = c & (p[i] ^ q[i]);
            p[i] ^= t;
            q[i] ^= t;
        }
    }

    private static void pack(byte[] o, long[] n) {
        long[] m = new long[16], t = new long[16];
        System.arraycopy(n, 0, t, 0, 16);
        car(t);
        car(t);
        car(t);
        for (int j = 0; j < 2; j++) {
            m[0] = t[0] - 0xffed;
            for (int i = 1; i < 15; i++) {
                m[i] = t[i] - 0xffff - ((m[i - 1] >> 16) & 1);
                m[i - 1] &= 0xffff;
            }
            m[15] = t[15] - 0x7fff - ((m[14] >> 16) & 1);
            int b = (int) ((m[15] >> 16) & 1);
            m[14] &= 0xffff;
            sel(t, m, 1 - b);
        }
        for (int i = 0; i < 16; i++) {
            o[2 * i] = (byte) (t[i] & 0xff);
            o[2 * i + 1] = (byte) (t[i] >> 8);
        }
    }

    private static void unpack(long[] o, byte[] n) {
        for (int i = 0; i < 16; i++) o[i] = (n[2 * i] & 0xffL) + ((n[2 * i + 1] & 0xffL) << 8);
        o[15] &= 0x7fff;
    }

    private static void add(long[] o, long[] a, long[] b) {
        for (int i = 0; i < 16; i++) o[i] = a[i] + b[i];
    }

    private static void sub(long[] o, long[] a, long[] b) {
        for (int i = 0; i < 16; i++) o[i] = a[i] - b[i];
    }

    private static void mul(long[] o, long[] a, long[] b) {
        long[] t = new long[31];
        for (int i = 0; i < 16; i++) {
            long ai = a[i];
            for (int j = 0; j < 16; j++) t[i + j] += ai * b[j];
        }
        for (int i = 0; i < 15; i++) t[i] += 38 * t[i + 16];
        System.arraycopy(t, 0, o, 0, 16);
        car(o);
        car(o);
    }

    private static void inv(long[] o, long[] in) {
        long[] c = new long[16];
        long[] src = new long[16];
        System.arraycopy(in, 0, src, 0, 16);
        System.arraycopy(in, 0, c, 0, 16);
        for (int a = 253; a >= 0; a--) {
            mul(c, c, c);
            if (a != 2 && a != 4) mul(c, c, src);
        }
        System.arraycopy(c, 0, o, 0, 16);
    }
}
