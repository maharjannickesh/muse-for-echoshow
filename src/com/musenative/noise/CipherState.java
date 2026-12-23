package com.musenative.noise;

import java.security.GeneralSecurityException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * AES-256-GCM cipher state with a counting nonce. Port of CipherState in
 * linux/src/musegadget/noise/noise_xx.py. IV = 4 zero bytes + big-endian
 * 64-bit counter; 16-byte tag appended to the ciphertext.
 */
public final class CipherState {
    public static final int TAG_LEN = 16;
    static final long MAX_SAFE_NONCE = (1L << 53) - 1;

    private SecretKeySpec key;
    private long nonce;
    private boolean poisoned;

    private void assertAlive() {
        if (poisoned) throw new NoiseProtocolException("CipherState: poisoned after prior failure");
    }

    public synchronized void initializeKey(byte[] rawKey) {
        assertAlive();
        if (rawKey == null || rawKey.length != 32) {
            throw new NoiseProtocolException("CipherState: AES-GCM key must be 32 bytes");
        }
        key = new SecretKeySpec(rawKey, "AES");
        nonce = 0;
    }

    public synchronized boolean hasKey() {
        return key != null;
    }

    static byte[] nonceIv(long n) {
        byte[] iv = new byte[12];
        for (int i = 0; i < 8; i++) iv[11 - i] = (byte) (n >>> (8 * i));
        return iv;
    }

    private long nextNonce() {
        if (nonce >= MAX_SAFE_NONCE) {
            poisoned = true;
            throw new NoiseProtocolException("CipherState: nonce exhausted");
        }
        return nonce++;
    }

    /** Without a key this returns the plaintext unchanged (Noise handshake rule). */
    public synchronized byte[] encryptWithAd(byte[] ad, byte[] plaintext) {
        assertAlive();
        if (key == null) return plaintext;
        long n = nextNonce();
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_LEN * 8, nonceIv(n)));
            if (ad.length > 0) cipher.updateAAD(ad);
            return cipher.doFinal(plaintext);
        } catch (GeneralSecurityException e) {
            poisoned = true;
            throw new NoiseProtocolException("CipherState: encrypt failed", e);
        } catch (RuntimeException e) {
            poisoned = true;
            throw e;
        }
    }

    public synchronized byte[] decryptWithAd(byte[] ad, byte[] ciphertext) {
        assertAlive();
        if (key == null) return ciphertext;
        long n = nextNonce();
        try {
            if (ciphertext.length < TAG_LEN) throw new GeneralSecurityException("short ciphertext");
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_LEN * 8, nonceIv(n)));
            if (ad.length > 0) cipher.updateAAD(ad);
            return cipher.doFinal(ciphertext);
        } catch (GeneralSecurityException e) {
            poisoned = true;
            throw new NoiseProtocolException("CipherState: decrypt failed", e);
        } catch (RuntimeException e) {
            poisoned = true;
            throw e;
        }
    }
}
