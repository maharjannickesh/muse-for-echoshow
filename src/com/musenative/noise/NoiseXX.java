package com.musenative.noise;

import com.musenative.crypto.Hkdf;
import com.musenative.crypto.X25519;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Noise_XX_25519_AESGCM_SHA256. Port of linux/src/musegadget/noise/noise_xx.py.
 *
 * As in the Python, the initiator makes a fresh ephemeral AND a fresh static
 * key for every handshake and sends an empty message-3 payload: the VM bearer
 * on the WebSocket upgrade is what authenticates the device.
 */
public final class NoiseXX {
    private NoiseXX() {}

    static final byte[] PROTOCOL_NAME = ascii("Noise_XX_25519_AESGCM_SHA256");
    public static final int DH_LEN = 32;
    public static final int TAG_LEN = 16;
    static final int MIN_MSG2_LEN = DH_LEN + (DH_LEN + TAG_LEN) + TAG_LEN;
    static final int MIN_MSG3_LEN = DH_LEN + TAG_LEN + TAG_LEN;
    private static final byte[] EMPTY = new byte[0];

    private static final byte[][] LOW_ORDER_POINTS = {
        new byte[32],
        hex("0100000000000000000000000000000000000000000000000000000000000000"),
        hex("e0eb7a7c3b41b8ae1656e3faf19fc46ada098deb9c32b1fd866205165f49b800"),
        hex("5f9c95bca3508c24b1d0b1559c83ef5b04445cc4581c8e86d8224eddd09f1157"),
        hex("ecffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f"),
        hex("edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f"),
        hex("eeffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f"),
    };

    private static byte[] ascii(String s) {
        return s.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }

    private static byte[] hex(String s) {
        byte[] o = new byte[s.length() / 2];
        for (int i = 0; i < o.length; i++) o[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return o;
    }

    static byte[] sha256(byte[] a, byte[] b) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(a);
            md.update(b);
            return md.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Noise HKDF with two outputs: {ck', k}. */
    static byte[][] hkdf2(byte[] chainingKey, byte[] ikm) {
        byte[] temp = Hkdf.hmac(chainingKey, ikm);
        byte[] out1 = Hkdf.hmac(temp, new byte[] {1});
        byte[] out2 = Hkdf.hmac(temp, out1, new byte[] {2});
        return new byte[][] {out1, out2};
    }

    static byte[] dh(byte[] privateKey, byte[] publicKey) {
        if (publicKey == null || publicKey.length != DH_LEN) {
            throw new NoiseProtocolException("x25519: invalid public key length");
        }
        for (byte[] low : LOW_ORDER_POINTS) {
            if (MessageDigest.isEqual(publicKey, low)) {
                throw new NoiseProtocolException("x25519: rejected low-order public key");
            }
        }
        byte[] shared = X25519.shared(privateKey, publicKey);
        if (X25519.isAllZero(shared)) throw new NoiseProtocolException("x25519: DH produced all-zeros output");
        return shared;
    }

    /** Source of X25519 private keys; tests inject fixed ones. */
    public interface KeySource {
        byte[] nextPrivateKey();
    }

    public static final KeySource RANDOM_KEYS = new KeySource() {
        private final SecureRandom random = new SecureRandom();

        @Override
        public byte[] nextPrivateKey() {
            byte[] k = new byte[32];
            random.nextBytes(k);
            return k;
        }
    };

    private static final class SymmetricState {
        byte[] ck = new byte[32];
        byte[] h = new byte[32];
        CipherState cipher = new CipherState();

        void initialize() {
            byte[] padded = new byte[32];
            System.arraycopy(PROTOCOL_NAME, 0, padded, 0, PROTOCOL_NAME.length);
            h = padded;
            ck = padded.clone();
            mixHash(EMPTY);
        }

        void mixHash(byte[] data) {
            h = sha256(h, data);
        }

        void mixKey(byte[] ikm) {
            byte[][] out = hkdf2(ck, ikm);
            ck = out[0];
            cipher = new CipherState();
            cipher.initializeKey(out[1]);
        }

        byte[] encryptAndHash(byte[] plaintext) {
            byte[] ciphertext = cipher.encryptWithAd(h, plaintext);
            mixHash(ciphertext);
            return ciphertext;
        }

        byte[] decryptAndHash(byte[] ciphertext) {
            byte[] plaintext = cipher.decryptWithAd(h, ciphertext);
            mixHash(ciphertext);
            return plaintext;
        }

        CipherState[] split() {
            byte[][] out = hkdf2(ck, EMPTY);
            ck = new byte[32];
            h = new byte[32];
            CipherState c1 = new CipherState();
            c1.initializeKey(out[0]);
            CipherState c2 = new CipherState();
            c2.initializeKey(out[1]);
            return new CipherState[] {c1, c2};
        }
    }

    private static final int CREATED = 0, INITIALIZED = 1, MSG1_SENT = 2, MSG2_READ = 3, MSG3_SENT = 4, SPLIT = 5,
        DEAD = 6;

    private static void requirePhase(int actual, int expected, String method) {
        if (actual == DEAD) throw new NoiseProtocolException("NoiseXX: " + method + " called on dead handshake");
        if (actual != expected) {
            throw new NoiseProtocolException("NoiseXX: " + method + " called in wrong phase (expected " + expected
                + ", got " + actual + ")");
        }
    }

    private static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        int o = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, o, p.length);
            o += p.length;
        }
        return out;
    }

    public static final class Initiator {
        private final SymmetricState ss = new SymmetricState();
        private final KeySource keys;
        private byte[] ePriv, ePub, sPriv, sPub, re, rs;
        private int phase = CREATED;

        public Initiator() {
            this(RANDOM_KEYS);
        }

        public Initiator(KeySource keys) {
            this.keys = keys;
        }

        public void initialize() {
            requirePhase(phase, CREATED, "initialize");
            ss.initialize();
            phase = INITIALIZED;
        }

        /** -> e */
        public byte[] writeMessage1() {
            requirePhase(phase, INITIALIZED, "write_message1");
            try {
                ePriv = keys.nextPrivateKey();
                ePub = X25519.publicKey(ePriv);
                ss.mixHash(ePub);
                ss.encryptAndHash(EMPTY);
                phase = MSG1_SENT;
                return ePub.clone();
            } catch (RuntimeException e) {
                phase = DEAD;
                throw e;
            }
        }

        /** <- e, ee, s, es. Returns the responder's payload. */
        public byte[] readMessage2(byte[] msg) {
            requirePhase(phase, MSG1_SENT, "read_message2");
            if (msg.length < MIN_MSG2_LEN) {
                phase = DEAD;
                throw new NoiseProtocolException("NoiseXX: message 2 too short (" + msg.length + " < " + MIN_MSG2_LEN + ")");
            }
            try {
                int offset = 0;
                re = Arrays.copyOfRange(msg, offset, offset + DH_LEN);
                ss.mixHash(re);
                offset += DH_LEN;
                ss.mixKey(dh(ePriv, re));
                rs = ss.decryptAndHash(Arrays.copyOfRange(msg, offset, offset + DH_LEN + TAG_LEN));
                offset += DH_LEN + TAG_LEN;
                ss.mixKey(dh(ePriv, rs));
                byte[] payload = ss.decryptAndHash(Arrays.copyOfRange(msg, offset, msg.length));
                phase = MSG2_READ;
                return payload;
            } catch (RuntimeException e) {
                phase = DEAD;
                throw e;
            }
        }

        /** -> s, se (empty payload) */
        public byte[] writeMessage3() {
            requirePhase(phase, MSG2_READ, "write_message3");
            try {
                sPriv = keys.nextPrivateKey();
                sPub = X25519.publicKey(sPriv);
                byte[] encS = ss.encryptAndHash(sPub);
                ss.mixKey(dh(sPriv, re));
                byte[] encPayload = ss.encryptAndHash(EMPTY);
                phase = MSG3_SENT;
                return concat(encS, encPayload);
            } catch (RuntimeException e) {
                phase = DEAD;
                throw e;
            }
        }

        /** {send, recv} transport ciphers. */
        public CipherState[] split() {
            requirePhase(phase, MSG3_SENT, "split");
            phase = SPLIT;
            CipherState[] result = ss.split();
            wipe();
            return result;
        }

        public void destroy() {
            wipe();
            phase = DEAD;
        }

        private void wipe() {
            if (ePriv != null) Arrays.fill(ePriv, (byte) 0);
            if (sPriv != null) Arrays.fill(sPriv, (byte) 0);
            ePriv = sPriv = ePub = sPub = re = null;
        }

        public byte[] remoteStaticPublicKey() {
            return rs == null ? null : rs.clone();
        }

        public byte[] handshakeHash() {
            return ss.h.clone();
        }
    }

    /** Responder, for the fake VM in tests (Python: NoiseXXResponder, "test responder"). */
    public static final class Responder {
        private final SymmetricState ss = new SymmetricState();
        private final KeySource keys;
        private final byte[] payload;
        private byte[] ePriv, sPriv, re;
        private int phase = CREATED;

        public Responder() {
            this(RANDOM_KEYS, EMPTY);
        }

        public Responder(KeySource keys, byte[] payload) {
            this.keys = keys;
            this.payload = payload.clone();
        }

        public void initialize() {
            requirePhase(phase, CREATED, "initialize");
            ss.initialize();
            phase = INITIALIZED;
        }

        public byte[] readMessage1AndWriteMessage2(byte[] msg1) {
            requirePhase(phase, INITIALIZED, "read_message1_and_write_message2");
            if (msg1.length < DH_LEN) {
                phase = DEAD;
                throw new NoiseProtocolException("NoiseXX: message 1 too short (" + msg1.length + " < " + DH_LEN + ")");
            }
            try {
                re = Arrays.copyOfRange(msg1, 0, DH_LEN);
                ss.mixHash(re);
                ss.decryptAndHash(Arrays.copyOfRange(msg1, DH_LEN, msg1.length));
                ePriv = keys.nextPrivateKey();
                byte[] ePub = X25519.publicKey(ePriv);
                ss.mixHash(ePub);
                ss.mixKey(dh(ePriv, re));
                sPriv = keys.nextPrivateKey();
                byte[] encS = ss.encryptAndHash(X25519.publicKey(sPriv));
                ss.mixKey(dh(sPriv, re));
                byte[] encPayload = ss.encryptAndHash(payload);
                phase = MSG2_READ;
                return concat(ePub, encS, encPayload);
            } catch (RuntimeException e) {
                phase = DEAD;
                throw e;
            }
        }

        public void readMessage3(byte[] msg3) {
            requirePhase(phase, MSG2_READ, "read_message3");
            if (msg3.length < MIN_MSG3_LEN) {
                phase = DEAD;
                throw new NoiseProtocolException("NoiseXX: message 3 too short (" + msg3.length + " < " + MIN_MSG3_LEN + ")");
            }
            try {
                byte[] rs = ss.decryptAndHash(Arrays.copyOfRange(msg3, 0, DH_LEN + TAG_LEN));
                ss.mixKey(dh(ePriv, rs));
                ss.decryptAndHash(Arrays.copyOfRange(msg3, DH_LEN + TAG_LEN, msg3.length));
                phase = MSG3_SENT;
            } catch (RuntimeException e) {
                phase = DEAD;
                throw e;
            }
        }

        /** {send, recv} transport ciphers (the initiator's pair, swapped). */
        public CipherState[] split() {
            requirePhase(phase, MSG3_SENT, "split");
            phase = SPLIT;
            CipherState[] c = ss.split();
            ePriv = sPriv = re = null;
            return new CipherState[] {c[1], c[0]};
        }

        public byte[] handshakeHash() {
            return ss.h.clone();
        }
    }
}
