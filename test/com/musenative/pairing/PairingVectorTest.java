package com.musenative.pairing;

import static com.musenative.pairing.TestSupport.*;

import com.musenative.store.Json;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** esp32/tests/vectors/link_pairing_v5.json, byte for byte. */
public final class PairingVectorTest {
    public static void main(String[] args) throws Exception {
        List<Map<String, Object>> all = vectors("vectors.pairing");
        eq(Integer.valueOf(5), Integer.valueOf(all.size()), "five pairing vectors");
        for (Map<String, Object> v : all) {
            String name = s(v, "name");
            boolean community = Boolean.TRUE.equals(v.get("community"));

            // Transcript and its hash.
            String transcript = PairingCrypto.buildTranscript(
                    community, ((Number) v.get("pairing_auth_epoch")).intValue(), s(v, "pairing_policy"),
                    s(v, "device_id"), s(v, "node_id"), s(v, "mac"), s(v, "firmware_version"),
                    s(v, "mobile_pub"), s(v, "device_pub"), s(v, "mobile_nonce"), s(v, "device_nonce"));
            eq(s(v, "transcript"), transcript, name + ": transcript");
            byte[] hash = PairingCrypto.sha256(transcript.getBytes(StandardCharsets.UTF_8));
            eq(s(v, "transcript_hash"), PairingCrypto.b64urlEncode(hash), name + ": transcript_hash");

            // ECDH from each side's private scalar and the other's public point.
            byte[] viaDevice = PairingCrypto.ecdh(
                    PairingCrypto.privateKeyFromScalar(new BigInteger(s(v, "device_private_scalar_hex"), 16)),
                    PairingCrypto.decodePublicPoint(PairingCrypto.b64urlDecode(s(v, "mobile_pub"))));
            byte[] viaMobile = PairingCrypto.ecdh(
                    PairingCrypto.privateKeyFromScalar(new BigInteger(s(v, "mobile_private_scalar_hex"), 16)),
                    PairingCrypto.decodePublicPoint(PairingCrypto.b64urlDecode(s(v, "device_pub"))));
            eq(s(v, "ecdh_secret_hex"), hex(viaDevice), name + ": ecdh (device side)");
            eq(s(v, "ecdh_secret_hex"), hex(viaMobile), name + ": ecdh (mobile side)");

            // Key schedule.
            PairingCrypto.SessionKeys keys = PairingCrypto.deriveSessionKeys(
                    viaDevice, PairingCrypto.b64urlDecode(s(v, "mobile_nonce")),
                    PairingCrypto.b64urlDecode(s(v, "device_nonce")), hash);
            eq(s(v, "session_secret_hex"), hex(keys.sessionSecret), name + ": session_secret");
            eq(s(v, "mobile_tx_key_hex"), hex(keys.mobileTxKey), name + ": mobile_tx_key");
            eq(s(v, "mobile_rx_key_hex"), hex(keys.mobileRxKey), name + ": mobile_rx_key");
            eq(s(v, "session_id"), PairingCrypto.b64urlEncode(keys.sessionId), name + ": session_id");

            // The client-finished record: AAD, ciphertext and tag.
            byte[] aad = PairingCrypto.recordAad(s(v, "session_id"), PairingCrypto.TO_DEVICE, BigInteger.ZERO);
            eq(s(v, "client_finished_aad"), new String(aad, StandardCharsets.UTF_8), name + ": aad");
            byte[] sealed = PairingCrypto.seal(
                    keys.mobileTxKey, PairingCrypto.recordNonce(PairingCrypto.TO_DEVICE, BigInteger.ZERO),
                    s(v, "client_finished_plaintext").getBytes(StandardCharsets.UTF_8), aad);
            int split = sealed.length - 16;
            eq(s(v, "client_finished_ciphertext"),
                    PairingCrypto.b64urlEncode(java.util.Arrays.copyOfRange(sealed, 0, split)), name + ": ciphertext");
            eq(s(v, "client_finished_tag"),
                    PairingCrypto.b64urlEncode(java.util.Arrays.copyOfRange(sealed, split, sealed.length)), name + ": tag");

            if (!community) continue;   // official pairing (a manufacturer proof) isn't what this device does

            // The state machine, fed the vector's hello, answers the vector's pairing_ready and opens
            // the vector's client-finished record.
            PairingSession.Policy policy = "confirm_press".equals(s(v, "pairing_policy"))
                    ? PairingSession.Policy.CONFIRM_PRESS : PairingSession.Policy.CONFIRM_APP;
            PairingSession device = vectorDevice(v, policy, null, null);
            Map<String, Object> ready = device.handleHello(hello(v));
            eq("pairing_ready", ready.get("type"), name + ": ready type");
            eq(Long.valueOf(5), ready.get("version"), name + ": ready version");
            for (String key : new String[] {"device_id", "node_id", "mac", "model", "firmware_version",
                    "pairing_auth", "pairing_policy", "device_pub", "device_nonce", "transcript_hash", "session_id"}) {
                eq(v.get(key), ready.get(key), name + ": ready " + key);
            }
            eq(Long.valueOf(0), ready.get("pairing_auth_epoch"), name + ": ready epoch");
            String plain = device.decrypt(clientFinishedRecord(v));
            eq(s(v, "client_finished_plaintext"), plain, name + ": client finished plaintext");
            int generation = device.handleClientFinished(Json.parseObject(plain));
            check(generation != 0, name + ": client finished accepted");
            eq(policy == PairingSession.Policy.CONFIRM_PRESS
                            ? PairingSession.State.CONFIRM_REQUIRED : PairingSession.State.READY,
                    device.state(), name + ": state after client finished");
        }
        System.out.println("PairingVectorTest: " + all.size() + " vectors");
    }
}
