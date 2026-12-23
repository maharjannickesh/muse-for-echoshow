package com.musenative.pairing;

import com.musenative.crypto.Hkdf;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPrivateKeySpec;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.EllipticCurve;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The cryptography of Muse Link pairing v5 ({@code linux/src/musegadget/pairing.py},
 * {@code esp32/main/pairing_transcript.c}): the canonical transcript, the key schedule
 * (P-256 ECDH, HKDF-SHA256) and the AES-256-GCM record layer. Platform providers only.
 */
public final class PairingCrypto {
    public static final int PAIRING_VERSION = 5;
    public static final String PAIRING_MODEL = "hatch_link";
    public static final String PAIRING_SUITE = "p256-hkdf-sha256-aes-gcm-v1";
    public static final String POLICY_BUTTON = "confirm_press";
    public static final String POLICY_APP = "confirm_app";
    public static final String AUTH_OFFICIAL = "fleet_ecdsa_p256_v1";
    public static final String AUTH_COMMUNITY = "none";
    public static final int BUTTON_CONFIRM_TIMEOUT_S = 60;
    public static final String RECORD_LABEL = "hatch-link ble setup v1";
    private static final byte[] SESSION_ID_LABEL = "hatch-link session id v1".getBytes(StandardCharsets.US_ASCII);

    public static final int P256_POINT_BYTES = 65;
    public static final int NONCE_BYTES = 16;
    public static final int SESSION_ID_BYTES = 16;
    public static final int TAG_BYTES = 16;
    public static final int MAX_B64_CHARS = 4096;
    public static final int MAX_CIPHERTEXT_B64_CHARS = 16384;
    public static final int TO_DEVICE = 0;
    public static final int FROM_DEVICE = 1;

    private static final Pattern B64URL = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Pattern DECIMAL = Pattern.compile("[0-9]+");
    private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);
    private static final String B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

    private PairingCrypto() {}

    // ---- base64url, unpadded -----------------------------------------------------------------
    // Written out: java.util.Base64 and android.util.Base64 differ, and this must run on both.

    public static String b64urlEncode(byte[] data) {
        StringBuilder sb = new StringBuilder((data.length * 4 + 2) / 3);
        for (int i = 0; i < data.length; i += 3) {
            int n = data.length - i;
            int v = (data[i] & 0xFF) << 16 | (n > 1 ? (data[i + 1] & 0xFF) << 8 : 0) | (n > 2 ? data[i + 2] & 0xFF : 0);
            sb.append(B64_ALPHABET.charAt(v >> 18 & 63)).append(B64_ALPHABET.charAt(v >> 12 & 63));
            if (n > 1) sb.append(B64_ALPHABET.charAt(v >> 6 & 63));
            if (n > 2) sb.append(B64_ALPHABET.charAt(v & 63));
        }
        return sb.toString();
    }

    public static byte[] b64urlDecode(Object text) { return b64urlDecode(text, MAX_B64_CHARS); }

    /** Decode unpadded base64url, rejecting anything the firmware rejects. */
    public static byte[] b64urlDecode(Object value, int maxChars) {
        if (!(value instanceof String)) throw new IllegalArgumentException("invalid base64url");
        String text = (String) value;
        if (text.isEmpty() || text.length() > maxChars) throw new IllegalArgumentException("invalid base64url length");
        if (text.length() % 4 == 1 || !B64URL.matcher(text).matches()) {
            throw new IllegalArgumentException("invalid base64url");
        }
        byte[] out = new byte[text.length() * 3 / 4];
        int o = 0;
        for (int i = 0; i < text.length(); i += 4) {
            int n = Math.min(4, text.length() - i);
            int v = 0;
            for (int j = 0; j < 4; j++) v = v << 6 | (j < n ? B64_ALPHABET.indexOf(text.charAt(i + j)) : 0);
            out[o++] = (byte) (v >> 16);
            if (n > 2) out[o++] = (byte) (v >> 8);
            if (n > 3) out[o++] = (byte) v;
        }
        return out;
    }

    /** A record counter: decimal digits, below 2^64. Returned as its canonical decimal text's value. */
    public static BigInteger parseCounter(Object value) {
        if (!(value instanceof String) || !DECIMAL.matcher((String) value).matches()) {
            throw new IllegalArgumentException("invalid counter");
        }
        String text = (String) value;
        if (text.length() > 40) throw new IllegalArgumentException("counter overflow");
        BigInteger counter = new BigInteger(text);
        if (counter.compareTo(TWO_64) >= 0) throw new IllegalArgumentException("counter overflow");
        return counter;
    }

    // ---- Transcript --------------------------------------------------------------------------

    /** Canonical v5 transcript; SHA-256 of it is the {@code transcript_hash}. */
    public static String buildTranscript(boolean community, int authEpoch, String policy, String deviceId,
                                         String nodeId, String mac, String firmwareVersion, String mobilePub,
                                         String devicePub, String mobileNonce, String deviceNonce) {
        boolean button = POLICY_BUTTON.equals(policy);
        if (!(button || (community && POLICY_APP.equals(policy)))) {
            throw new IllegalArgumentException("unsupported pairing policy");
        }
        if (community ? authEpoch != 0 : authEpoch <= 0) throw new IllegalArgumentException("invalid auth epoch");
        String[] fields = {deviceId, nodeId, mac, firmwareVersion, mobilePub, devicePub, mobileNonce, deviceNonce};
        for (String f : fields) {
            if (f == null || f.isEmpty()) throw new IllegalArgumentException("transcript fields must be non-empty");
        }
        return "hatch-link-pairing-v" + PAIRING_VERSION + "\n"
                + "version=" + PAIRING_VERSION + "\n"
                + "initiator_role=mobile\n"
                + "responder_role=link\n"
                + "device_id=" + deviceId + "\n"
                + "node_id=" + nodeId + "\n"
                + "mac=" + mac + "\n"
                + "model=" + PAIRING_MODEL + "\n"
                + "firmware_version=" + firmwareVersion + "\n"
                + "selected_cipher_suite=" + PAIRING_SUITE + "\n"
                + "pairing_auth=" + (community ? AUTH_COMMUNITY : AUTH_OFFICIAL) + "\n"
                + "pairing_auth_epoch=" + authEpoch + "\n"
                + "pairing_policy=" + policy + "\n"
                + "confirm_timeout_seconds=" + (button ? BUTTON_CONFIRM_TIMEOUT_S : 0) + "\n"
                + "mobile_pub=" + mobilePub + "\n"
                + "device_pub=" + devicePub + "\n"
                + "mobile_nonce=" + mobileNonce + "\n"
                + "device_nonce=" + deviceNonce;
    }

    // ---- Key schedule ------------------------------------------------------------------------

    public static final class SessionKeys {
        /** HKDF output the two record keys are expanded from. */
        public final byte[] sessionSecret;
        /** Decrypts records the device receives. */
        public final byte[] mobileTxKey;
        /** Encrypts records the device sends. */
        public final byte[] mobileRxKey;
        public final byte[] sessionId;

        SessionKeys(byte[] sessionSecret, byte[] mobileTxKey, byte[] mobileRxKey, byte[] sessionId) {
            this.sessionSecret = sessionSecret;
            this.mobileTxKey = mobileTxKey;
            this.mobileRxKey = mobileRxKey;
            this.sessionId = sessionId;
        }
    }

    public static SessionKeys deriveSessionKeys(byte[] ecdhSecret, byte[] mobileNonce, byte[] deviceNonce,
                                                byte[] transcriptHash) {
        byte[] salt = sha256(mobileNonce, deviceNonce, transcriptHash);
        byte[] sessionSecret = Hkdf.derive(salt, ecdhSecret, RECORD_LABEL.getBytes(StandardCharsets.US_ASCII), 32);
        byte[] mobileTx = Hkdf.expand(sessionSecret, "mobile->device".getBytes(StandardCharsets.US_ASCII), 32);
        byte[] mobileRx = Hkdf.expand(sessionSecret, "device->mobile".getBytes(StandardCharsets.US_ASCII), 32);
        byte[] full = sha256(SESSION_ID_LABEL, transcriptHash, ecdhSecret);
        byte[] sessionId = new byte[SESSION_ID_BYTES];
        System.arraycopy(full, 0, sessionId, 0, SESSION_ID_BYTES);
        return new SessionKeys(sessionSecret, mobileTx, mobileRx, sessionId);
    }

    public static byte[] sha256(byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (byte[] p : parts) md.update(p);
            return md.digest();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- Records -----------------------------------------------------------------------------

    public static byte[] recordNonce(int direction, BigInteger counter) {
        byte[] nonce = new byte[12];
        nonce[0] = (byte) direction;
        byte[] c = counter.toByteArray();   // big-endian, maybe with a leading sign byte
        int n = Math.min(8, c.length);
        System.arraycopy(c, c.length - n, nonce, 12 - n, n);
        return nonce;
    }

    public static byte[] recordAad(String sessionIdB64, int direction, BigInteger counter) {
        String arrow = direction == TO_DEVICE ? "m2d" : "d2m";
        return (RECORD_LABEL + "|" + sessionIdB64 + "|" + arrow + "|" + counter.toString())
                .getBytes(StandardCharsets.UTF_8);
    }

    /** AES-256-GCM seal; returns ciphertext followed by the 16-byte tag. */
    public static byte[] seal(byte[] key, byte[] nonce, byte[] plaintext, byte[] aad) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BYTES * 8, nonce));
            cipher.updateAAD(aad);
            return cipher.doFinal(plaintext);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** AES-256-GCM open of ciphertext followed by its tag; throws when the tag does not verify. */
    public static byte[] open(byte[] key, byte[] nonce, byte[] ciphertextAndTag, byte[] aad)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BYTES * 8, nonce));
        cipher.updateAAD(aad);
        return cipher.doFinal(ciphertextAndTag);
    }

    /** Strict UTF-8 decoding: invalid bytes throw, as Python's {@code bytes.decode} does. */
    public static String utf8Strict(byte[] bytes) throws CharacterCodingException {
        CharBuffer chars = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes));
        return chars.toString();
    }

    // ---- P-256 -------------------------------------------------------------------------------

    private static ECParameterSpec p256;

    public static synchronized ECParameterSpec p256() {
        if (p256 == null) {
            try {
                AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
                params.init(new ECGenParameterSpec("secp256r1"));
                p256 = params.getParameterSpec(ECParameterSpec.class);
            } catch (GeneralSecurityException e) {
                // A provider without EC AlgorithmParameters: take them from a generated key.
                p256 = ((ECPublicKey) generateKeyPair().getPublic()).getParams();
            }
        }
        return p256;
    }

    public static KeyPair generateKeyPair() {
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
            gen.initialize(new ECGenParameterSpec("secp256r1"));
            return gen.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The key for an uncompressed P-256 point ({@code 04 || X || Y}); rejects points off the curve. */
    public static PublicKey decodePublicPoint(byte[] point) {
        if (point == null || point.length != P256_POINT_BYTES || point[0] != 0x04) {
            throw new IllegalArgumentException("invalid point encoding");
        }
        ECParameterSpec spec = p256();
        EllipticCurve curve = spec.getCurve();
        BigInteger p = ((ECFieldFp) curve.getField()).getP();
        BigInteger x = new BigInteger(1, java.util.Arrays.copyOfRange(point, 1, 33));
        BigInteger y = new BigInteger(1, java.util.Arrays.copyOfRange(point, 33, 65));
        if (x.compareTo(p) >= 0 || y.compareTo(p) >= 0) throw new IllegalArgumentException("point out of range");
        BigInteger rhs = x.pow(3).add(curve.getA().multiply(x)).add(curve.getB()).mod(p);
        if (!y.multiply(y).mod(p).equals(rhs)) throw new IllegalArgumentException("point not on the curve");
        try {
            return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x, y), spec));
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("invalid point");
        }
    }

    /** {@code 04 || X || Y} for a P-256 public key. */
    public static byte[] encodePublicPoint(PublicKey key) {
        ECPoint w = ((ECPublicKey) key).getW();
        byte[] out = new byte[P256_POINT_BYTES];
        out[0] = 0x04;
        putFixed(w.getAffineX(), out, 1);
        putFixed(w.getAffineY(), out, 33);
        return out;
    }

    private static void putFixed(BigInteger v, byte[] out, int at) {
        byte[] b = v.toByteArray();
        int n = Math.min(32, b.length);
        System.arraycopy(b, b.length - n, out, at + 32 - n, n);
    }

    /** A P-256 private key from its scalar (tests and vectors). */
    public static PrivateKey privateKeyFromScalar(BigInteger scalar) {
        try {
            return KeyFactory.getInstance("EC").generatePrivate(new ECPrivateKeySpec(scalar, p256()));
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** The 32-byte ECDH shared secret (the X coordinate). */
    public static byte[] ecdh(PrivateKey own, PublicKey peer) throws GeneralSecurityException {
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(own);
        ka.doPhase(peer, true);
        byte[] secret = ka.generateSecret();
        if (secret.length == 32) return secret;
        byte[] fixed = new byte[32];   // a provider that trims or pads the coordinate
        int n = Math.min(32, secret.length);
        System.arraycopy(secret, secret.length - n, fixed, 32 - n, n);
        return fixed;
    }
}
