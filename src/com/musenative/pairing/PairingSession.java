package com.musenative.pairing;

import com.musenative.store.Json;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Device side of Muse Link BLE pairing, protocol version 5, community mode ({@code pairing_auth}
 * {@code "none"}). A port of {@code linux/src/musegadget/pairing.py}, plus the firmware's
 * {@code confirm_press} policy ({@code esp32/main/link_pairing.c}): under it a valid client-finished
 * record only opens the wait for a press on the device.
 *
 * Safe to call from several threads. Methods that advance the handshake return a nonzero
 * <em>generation</em>; deferred work holds on to it so work from an abandoned attempt can't act on a
 * newer one.
 *
 * Community pairing protects setup secrets from passive observers. It does not authenticate the
 * ECDH peer, so it cannot stop an active man-in-the-middle.
 */
public final class PairingSession {
    /** How a pairing is confirmed. */
    public enum Policy {
        /** {@code confirm_app}: the Muse app collected consent; what the Python Linux client does. */
        CONFIRM_APP(PairingCrypto.POLICY_APP),
        /** {@code confirm_press}: one press on the device; what the ESP32 firmware does. */
        CONFIRM_PRESS(PairingCrypto.POLICY_BUTTON);

        public final String wire;

        Policy(String wire) { this.wire = wire; }
    }

    public enum State { IDLE, WAIT_CLIENT_FINISHED, CONFIRM_REQUIRED, READY, PROVISIONING }

    /** A handshake step failed; {@code status} is the wire error to report. */
    public static final class PairingException extends Exception {
        private static final long serialVersionUID = 1L;
        public final String status;

        public PairingException(String status) {
            super(status);
            this.status = status;
        }
    }

    public interface Clock { long nowMillis(); }
    public interface KeySource { KeyPair generate(); }
    public interface RandomSource { byte[] bytes(int n); }
    /** Runs under the pairing lock; must only persist local state. */
    public interface Commit { boolean run(); }

    public static final long CLIENT_FINISHED_TIMEOUT_MS = 60_000;
    public static final long CONFIRM_TIMEOUT_MS = PairingCrypto.BUTTON_CONFIRM_TIMEOUT_S * 1000L;
    public static final long CONFIRMED_TIMEOUT_MS = 120_000;
    public static final long PROVISIONING_TIMEOUT_MS = 120_000;

    public static final String ERROR_INVALID_HELLO = "error_pairing_invalid_hello";
    public static final String ERROR_DECRYPT = "error_pairing_decrypt";
    public static final String TIMEOUT_STATUS = "pairing_confirm_timeout";

    private final String nodeId;
    private final String deviceId;
    private final String mac;
    private final String firmwareVersion;
    private final String sdkToken;
    private final Policy policy;
    private final Clock clock;
    private final KeySource keySource;
    private final RandomSource randomSource;

    private final Object lock = new Object();
    private int generation;
    private State state = State.IDLE;
    private long deadline;
    private byte[] rxKey;
    private byte[] txKey;
    private String sessionIdB64 = "";
    private long rxCounter;
    private long txCounter;
    private boolean confirmationArmed;
    // The pairing_confirm_timeout status of a press wait that ran out, sealed as its keys went.
    private Map<String, Object> timeoutRecord;
    private int timeoutRecordGeneration;

    /** Production constructor: system clock, fresh P-256 keys, SecureRandom nonces. */
    public PairingSession(String nodeId, String deviceId, String mac, String firmwareVersion, String sdkToken,
                          Policy policy) {
        this(nodeId, deviceId, mac, firmwareVersion, sdkToken, policy, null, null, null);
    }

    /**
     * @param sdkToken the maker's SDK token ({@code mgst_...}), or null; it goes to the app inside the
     *                 encrypted {@code pairing_confirmed} status and is never logged
     */
    public PairingSession(String nodeId, String deviceId, String mac, String firmwareVersion, String sdkToken,
                          Policy policy, Clock clock, KeySource keySource, RandomSource randomSource) {
        this.nodeId = nodeId;
        this.deviceId = deviceId;
        this.mac = mac;
        this.firmwareVersion = firmwareVersion == null || firmwareVersion.isEmpty() ? "unknown" : firmwareVersion;
        this.sdkToken = sdkToken == null || sdkToken.isEmpty() ? null : sdkToken;
        this.policy = policy == null ? Policy.CONFIRM_APP : policy;
        this.clock = clock != null ? clock : new Clock() {
            @Override public long nowMillis() { return System.nanoTime() / 1_000_000L; }
        };
        this.keySource = keySource != null ? keySource : new KeySource() {
            @Override public KeyPair generate() { return PairingCrypto.generateKeyPair(); }
        };
        final SecureRandom secure = new SecureRandom();
        this.randomSource = randomSource != null ? randomSource : new RandomSource() {
            @Override public byte[] bytes(int n) {
                byte[] out = new byte[n];
                secure.nextBytes(out);
                return out;
            }
        };
        synchronized (lock) {
            resetLocked();
        }
    }

    public Policy policy() { return policy; }

    public boolean hasSdkToken() { return sdkToken != null; }

    /** Pairing fields for the {@code get_device_info} response. */
    public Map<String, Object> deviceInfo() {
        Map<String, Object> info = new LinkedHashMap<String, Object>();
        info.put("device_id", deviceId);
        info.put("mac", mac);
        info.put("model", PairingCrypto.PAIRING_MODEL);
        info.put("pairing_protocol", Long.valueOf(PairingCrypto.PAIRING_VERSION));
        info.put("pairing_auth", PairingCrypto.AUTH_COMMUNITY);
        info.put("pairing_auth_epoch", Long.valueOf(0));
        info.put("pairing_policy", policy.wire);
        // The firmware (confirm_press) also names the running image's version here.
        if (policy == Policy.CONFIRM_PRESS) info.put("firmware_version", firmwareVersion);
        return info;
    }

    public State state() {
        synchronized (lock) {
            expireLocked();
            return state;
        }
    }

    public boolean confirmed() {
        State s = state();
        return s == State.READY || s == State.PROVISIONING;
    }

    /** True while a confirm_press session waits for the press. */
    public boolean confirmationRequired() { return state() == State.CONFIRM_REQUIRED; }

    public int generation() {
        synchronized (lock) {
            return generation;
        }
    }

    public boolean isCurrent(int gen) {
        synchronized (lock) {
            return gen != 0 && gen == generation;
        }
    }

    public void reset() {
        synchronized (lock) {
            resetLocked();
        }
    }

    /** Start a session from {@code pairing_client_hello}; returns {@code pairing_ready}. */
    public Map<String, Object> handleHello(Map<String, Object> message) throws PairingException {
        Object version = message.get("version");
        if (!(version instanceof Number)
                || ((Number) version).doubleValue() != PairingCrypto.PAIRING_VERSION
                || !PairingCrypto.AUTH_COMMUNITY.equals(message.get("pairing_auth"))
                || !policy.wire.equals(message.get("pairing_policy"))) {
            throw new PairingException(ERROR_INVALID_HELLO);
        }
        synchronized (lock) {
            resetLocked();
            byte[] mobilePub;
            byte[] mobileNonce;
            PublicKey peer;
            try {
                mobilePub = PairingCrypto.b64urlDecode(message.get("mobile_pub"));
                mobileNonce = PairingCrypto.b64urlDecode(message.get("mobile_nonce"));
                if (mobilePub.length != PairingCrypto.P256_POINT_BYTES || mobilePub[0] != 0x04
                        || mobileNonce.length != PairingCrypto.NONCE_BYTES) {
                    throw new IllegalArgumentException("invalid hello key material");
                }
                peer = PairingCrypto.decodePublicPoint(mobilePub);
            } catch (IllegalArgumentException e) {
                resetLocked();
                throw new PairingException(ERROR_INVALID_HELLO);
            }

            byte[] devicePub;
            byte[] deviceNonce;
            byte[] transcriptHash;
            PairingCrypto.SessionKeys keys;
            try {
                KeyPair deviceKey = keySource.generate();
                devicePub = PairingCrypto.encodePublicPoint(deviceKey.getPublic());
                deviceNonce = randomSource.bytes(PairingCrypto.NONCE_BYTES);
                String transcript = PairingCrypto.buildTranscript(
                        true, 0, policy.wire, deviceId, nodeId, mac, firmwareVersion,
                        PairingCrypto.b64urlEncode(mobilePub), PairingCrypto.b64urlEncode(devicePub),
                        PairingCrypto.b64urlEncode(mobileNonce), PairingCrypto.b64urlEncode(deviceNonce));
                transcriptHash = PairingCrypto.sha256(transcript.getBytes(StandardCharsets.UTF_8));
                byte[] ecdh = PairingCrypto.ecdh(deviceKey.getPrivate(), peer);
                keys = PairingCrypto.deriveSessionKeys(ecdh, mobileNonce, deviceNonce, transcriptHash);
                java.util.Arrays.fill(ecdh, (byte) 0);
            } catch (Exception e) {
                resetLocked();
                throw new PairingException(ERROR_INVALID_HELLO);
            }

            rxKey = keys.mobileTxKey;
            txKey = keys.mobileRxKey;
            sessionIdB64 = PairingCrypto.b64urlEncode(keys.sessionId);
            rxCounter = 0;
            txCounter = 0;
            state = State.WAIT_CLIENT_FINISHED;
            deadline = clock.nowMillis() + CLIENT_FINISHED_TIMEOUT_MS;

            Map<String, Object> ready = new LinkedHashMap<String, Object>();
            ready.put("type", "pairing_ready");
            ready.put("version", Long.valueOf(PairingCrypto.PAIRING_VERSION));
            ready.put("device_id", deviceId);
            ready.put("node_id", nodeId);
            ready.put("mac", mac);
            ready.put("model", PairingCrypto.PAIRING_MODEL);
            ready.put("firmware_version", firmwareVersion);
            ready.put("pairing_auth", PairingCrypto.AUTH_COMMUNITY);
            ready.put("pairing_auth_epoch", Long.valueOf(0));
            ready.put("pairing_policy", policy.wire);
            ready.put("device_pub", PairingCrypto.b64urlEncode(devicePub));
            ready.put("device_nonce", PairingCrypto.b64urlEncode(deviceNonce));
            ready.put("transcript_hash", PairingCrypto.b64urlEncode(transcriptHash));
            ready.put("session_id", sessionIdB64);
            return ready;
        }
    }

    /**
     * Open one mobile-to-device {@code pairing_encrypted} record. Any failure (wrong session, skipped
     * or replayed counter, bad tag, expiry) clears the session, as the firmware does.
     */
    public String decrypt(Map<String, Object> envelope) throws PairingException {
        synchronized (lock) {
            if (expireLocked() || state == State.IDLE) {
                resetLocked();
                throw new PairingException(ERROR_DECRYPT);
            }
            String plaintext;
            try {
                if (!sessionIdB64.equals(envelope.get("session_id"))) throw new IllegalArgumentException("wrong session");
                BigInteger counter = PairingCrypto.parseCounter(envelope.get("counter"));
                if (!counter.equals(BigInteger.valueOf(rxCounter))) throw new IllegalArgumentException("unexpected counter");
                byte[] ciphertext = PairingCrypto.b64urlDecode(
                        envelope.get("ciphertext"), PairingCrypto.MAX_CIPHERTEXT_B64_CHARS);
                byte[] tag = PairingCrypto.b64urlDecode(envelope.get("tag"));
                if (tag.length != PairingCrypto.TAG_BYTES) throw new IllegalArgumentException("invalid tag length");
                byte[] sealed = new byte[ciphertext.length + tag.length];
                System.arraycopy(ciphertext, 0, sealed, 0, ciphertext.length);
                System.arraycopy(tag, 0, sealed, ciphertext.length, tag.length);
                byte[] plain = PairingCrypto.open(
                        rxKey, PairingCrypto.recordNonce(PairingCrypto.TO_DEVICE, counter), sealed,
                        PairingCrypto.recordAad(sessionIdB64, PairingCrypto.TO_DEVICE, counter));
                plaintext = PairingCrypto.utf8Strict(plain);
            } catch (Exception e) {
                resetLocked();
                throw new PairingException(ERROR_DECRYPT);
            }
            rxCounter++;
            return plaintext;
        }
    }

    /**
     * Take the first decrypted record. {@code command} must be exactly
     * {@code {"action": "pairing_client_finished"}} and must have been the first record. Under
     * {@code confirm_app} this confirms the session; under {@code confirm_press} it opens the wait for
     * the press ({@link #armConfirmation}, {@link #confirmActiveSession}). Returns the new generation,
     * or 0 (after clearing the session) if the record is invalid.
     */
    public int handleClientFinished(Map<String, Object> command) {
        synchronized (lock) {
            boolean ok = command != null && command.size() == 1
                    && "pairing_client_finished".equals(command.get("action"))
                    && !expireLocked()
                    && state == State.WAIT_CLIENT_FINISHED
                    && rxCounter == 1;
            if (!ok) {
                resetLocked();
                return 0;
            }
            generation++;
            if (policy == Policy.CONFIRM_PRESS) {
                state = State.CONFIRM_REQUIRED;
                confirmationArmed = false;
                deadline = clock.nowMillis() + CONFIRM_TIMEOUT_MS;
            } else {
                state = State.READY;
                deadline = clock.nowMillis() + CONFIRMED_TIMEOUT_MS;
            }
            return generation;
        }
    }

    /**
     * Arm the press, once the encrypted {@code confirm_required} went out: only a press after this
     * confirms. Restarts the 60 s press window.
     */
    public boolean armConfirmation(int gen) {
        synchronized (lock) {
            boolean ok = gen != 0 && gen == generation && !expireLocked() && state == State.CONFIRM_REQUIRED;
            if (ok) {
                confirmationArmed = true;
                deadline = clock.nowMillis() + CONFIRM_TIMEOUT_MS;
            }
            return ok;
        }
    }

    public void disarmConfirmation(int gen) {
        synchronized (lock) {
            if (gen != 0 && gen == generation) confirmationArmed = false;
        }
    }

    /** The press: confirms the armed session. Returns its new generation, or 0 if nothing was armed. */
    public int confirmActiveSession() {
        synchronized (lock) {
            boolean ok = !expireLocked() && state == State.CONFIRM_REQUIRED && confirmationArmed;
            if (!ok) return 0;
            generation++;
            confirmationArmed = false;
            state = State.READY;
            deadline = clock.nowMillis() + CONFIRMED_TIMEOUT_MS;
            return generation;
        }
    }

    /** Enter provisioning from a confirmed session; returns its generation, or 0. */
    public int markProvisioning() {
        synchronized (lock) {
            if (!expireLocked() && state == State.READY) {
                generation++;
                state = State.PROVISIONING;
                deadline = clock.nowMillis() + PROVISIONING_TIMEOUT_MS;
            }
            return state == State.PROVISIONING ? generation : 0;
        }
    }

    public boolean extendProvisioning(int gen) {
        synchronized (lock) {
            boolean valid = provisioningLocked(gen);
            if (valid) deadline = clock.nowMillis() + PROVISIONING_TIMEOUT_MS;
            return valid;
        }
    }

    /** Run {@code commit} under the pairing lock if the provisioning session is still valid. */
    public boolean commitProvisioning(int gen, Commit commit) {
        synchronized (lock) {
            return provisioningLocked(gen) && commit.run();
        }
    }

    /**
     * Seal a device-to-mobile record. Returns null when there is no active session, or when a nonzero
     * {@code gen} no longer matches (the work it belongs to is stale).
     */
    public Map<String, Object> encryptJson(String plaintext, int gen) {
        synchronized (lock) {
            if ((gen != 0 && gen != generation) || expireLocked() || state == State.IDLE) return null;
            return sealLocked(plaintext);
        }
    }

    /**
     * Seal a status. {@code pairing_confirmed} carries the SDK token, as the firmware's does: apps read
     * only type and status, so older ones ignore it.
     */
    public Map<String, Object> encryptStatus(String status, int gen) {
        Map<String, Object> envelope = encryptJson(statusJson(status), gen);
        if (envelope == null && TIMEOUT_STATUS.equals(status)) {
            // The press wait ran out and its keys are gone: its timeout status was sealed as they went.
            synchronized (lock) {
                if (timeoutRecord != null && gen != 0 && gen == timeoutRecordGeneration) {
                    envelope = timeoutRecord;
                    timeoutRecord = null;
                }
            }
        }
        return envelope;
    }

    private String statusJson(String status) {
        Map<String, Object> message = new LinkedHashMap<String, Object>();
        message.put("type", "status");
        message.put("status", status);
        if (sdkToken != null && "pairing_confirmed".equals(status)) message.put("sdk_token", sdkToken);
        return Json.compact(message);
    }

    private Map<String, Object> sealLocked(String plaintext) {
        BigInteger counter = BigInteger.valueOf(txCounter);
        byte[] sealed = PairingCrypto.seal(
                txKey, PairingCrypto.recordNonce(PairingCrypto.FROM_DEVICE, counter),
                plaintext.getBytes(StandardCharsets.UTF_8),
                PairingCrypto.recordAad(sessionIdB64, PairingCrypto.FROM_DEVICE, counter));
        txCounter++;
        int split = sealed.length - PairingCrypto.TAG_BYTES;
        Map<String, Object> envelope = new LinkedHashMap<String, Object>();
        envelope.put("type", "pairing_encrypted");
        envelope.put("session_id", sessionIdB64);
        envelope.put("counter", counter.toString());
        envelope.put("ciphertext", PairingCrypto.b64urlEncode(java.util.Arrays.copyOfRange(sealed, 0, split)));
        envelope.put("tag", PairingCrypto.b64urlEncode(java.util.Arrays.copyOfRange(sealed, split, sealed.length)));
        return envelope;
    }

    private boolean provisioningLocked(int gen) {
        return gen != 0 && gen == generation && !expireLocked() && state == State.PROVISIONING;
    }

    private void resetLocked() {
        generation++;
        timeoutRecord = null;
        clearLocked();
    }

    private void clearLocked() {
        state = State.IDLE;
        deadline = 0;
        if (rxKey != null) java.util.Arrays.fill(rxKey, (byte) 0);
        if (txKey != null) java.util.Arrays.fill(txKey, (byte) 0);
        rxKey = null;
        txKey = null;
        sessionIdB64 = "";
        rxCounter = 0;
        txCounter = 0;
        confirmationArmed = false;
    }

    private boolean expireLocked() {
        if (state == State.IDLE || clock.nowMillis() <= deadline) return false;
        if (state == State.CONFIRM_REQUIRED) {
            timeoutRecord = sealLocked(statusJson(TIMEOUT_STATUS));
            timeoutRecordGeneration = generation;
        }
        // Drop the keys but keep the generation, so the owner of the expired session can still
        // recognise it and close the connection.
        clearLocked();
        return true;
    }
}
