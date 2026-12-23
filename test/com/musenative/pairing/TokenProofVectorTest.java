package com.musenative.pairing;

import static com.musenative.pairing.TestSupport.*;

import java.util.List;
import java.util.Map;

/** protocols/test-vectors/mg-token-proof-v1.json, byte for byte (the device's side of the exchange). */
public final class TokenProofVectorTest {
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        List<Map<String, Object>> all = vectors("vectors.tokenproof");
        eq(Integer.valueOf(5), Integer.valueOf(all.size()), "five token proof vectors");
        for (Map<String, Object> v : all) {
            String name = s(v, "name");
            Map<String, Object> frames = (Map<String, Object>) v.get("frames");
            byte[] clientNonce = unhex(s(v, "client_nonce"));
            byte[] deviceNonce = unhex(s(v, "device_nonce"));
            byte[] k = TokenProof.deriveKey(s(v, "access_token"), s(v, "node_id"));
            eq(s(v, "K"), hex(k), name + ": K");
            eq(s(v, "device_mac"), hex(TokenProof.deviceMac(k, clientNonce, deviceNonce)), name + ": device_mac");
            eq(s(v, "client_mac"), hex(TokenProof.clientMac(k, clientNonce, deviceNonce)), name + ": client_mac");
            eq(s(frames, "response"), hex(TokenProof.responseFrame(k, unhex(s(frames, "challenge")), deviceNonce)),
                    name + ": response frame");
            check(TokenProof.verifyConfirm(k, clientNonce, deviceNonce, unhex(s(frames, "confirm"))),
                    name + ": confirm verifies");
            byte[] wrong = unhex(s(frames, "confirm"));
            wrong[wrong.length - 1] ^= 1;
            check(!TokenProof.verifyConfirm(k, clientNonce, deviceNonce, wrong), name + ": tampered confirm fails");
            eq(s(frames, "result"), hex(TokenProof.resultFrame(true)), name + ": result frame");
        }
        System.out.println("TokenProofVectorTest: " + all.size() + " vectors");
    }
}
