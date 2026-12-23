package com.musenative.pairing;

import static com.musenative.pairing.TestSupport.*;

import com.musenative.store.CredentialStore;
import com.musenative.store.IdentityStore;
import com.musenative.store.Json;
import com.musenative.voice.Credentials;

import java.io.File;
import java.util.Map;

/** The credential store, the identity file, and device token rotation against a canned API. */
public final class StoreAndRefreshTest {
    static Map<String, Object> record() {
        return map("access_token", "access-1", "refresh_token", "hatch_refresh:refresh-1", "token_type", "device",
                "username", "someone", "api_url", "", "api_url_v2", "https://api.muse.ai",
                "noise_host", "hatch.metaaivm.com", "access_token_saved_at", Long.valueOf(1_700_000_000L),
                "sdk_token_hint", "none", "node_id", "gadget-1a2b3c");
    }

    public static void main(String[] args) throws Exception {
        File dir = new File(System.getProperty("test.tmp"), "store-" + System.nanoTime());

        // JSON helper.
        String text = "{\"a\":[1,-2,3.5,true,false,null,\"x\\n\\u00e9\\\"\"],\"b\":{\"c\":{}},\"d\":[]}";
        eq(text.replace("\\u00e9", "\\u00e9"), Json.compact(Json.parse(text)), "JSON round trip");
        eq("{\n  \"a\": 1,\n  \"b\": [\n    \"x\"\n  ]\n}", Json.pretty(Json.parse("{\"a\":1,\"b\":[\"x\"]}")), "indent=2 layout");
        for (String bad : new String[] {"", "{", "{\"a\":}", "[1,]", "01", "{\"a\":1}x", "\"\\q\"", "nul"}) {
            boolean threw = false;
            try {
                Json.parse(bad);
            } catch (Json.JsonException e) {
                threw = true;
            }
            check(threw, "JSON rejects " + bad);
        }
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 5000; i++) deep.append('[');
        boolean threw = false;
        try {
            Json.parse(deep.toString());
        } catch (Json.JsonException e) {
            threw = true;
        }
        check(threw, "JSON refuses absurd nesting instead of overflowing the stack");

        // Identity.
        IdentityStore.Identity fixed = new IdentityStore.Identity("02:00:00:00:00:01");
        eq("gadget-000001", fixed.setupNodeId(), "setup node id");
        eq("hatch-link:02:00:00:00:00:01", fixed.deviceId(), "device id");
        eq("MuseGadget000001", fixed.bleName(), "BLE name");
        eq("MuseGadget1A2B3C", new IdentityStore.Identity("02:00:00:1a:2b:3c").bleName(), "BLE name is uppercase");
        eq("fe:ff:ff:ff:ff:ff".replace("fe", "fe"), IdentityStore.generate(new byte[] {(byte) 0xFF, -1, -1, -1, -1, -1}).mac,
                "generated MAC is unicast, locally administered");
        File idFile = new File(dir, "identity.json");
        IdentityStore.Identity first = IdentityStore.loadOrCreate(idFile);
        eq(first.mac, IdentityStore.loadOrCreate(idFile).mac, "the identity is stable");
        check((Integer.parseInt(first.mac.substring(0, 2), 16) & 0x03) == 0x02, "locally administered unicast");
        eq("{\n  \"mac\": \"" + first.mac + "\"\n}", readFile(idFile.getPath()), "identity.json as Python writes it");

        // Store.
        CredentialStore store = new CredentialStore(new File(dir, "pairing.json"));
        check(!store.isPaired() && !store.isCurrent(), "empty store is not paired");
        eq("Saved pairing lacks device tokens.", store.pairingProblem(), "problem when unpaired");
        eq("", store.getAccessToken(), "getters are empty when unpaired");
        store.savePairing(record());
        check(store.isPaired() && store.isCurrent(), "paired");
        Credentials creds = store;   // the voice side's interface
        eq("access-1", creds.getAccessToken(), "Credentials.getAccessToken");
        eq("https://api.muse.ai", creds.getApiUrlV2(), "Credentials.getApiUrlV2");
        eq("hatch.metaaivm.com", creds.getNoiseHost(), "Credentials.getNoiseHost");
        eq("gadget-1a2b3c", creds.getNodeId(), "Credentials.getNodeId");
        eq("", creds.getPreferredVmId(), "Credentials.getPreferredVmId when none");
        eq("device", store.getTokenType(), "getTokenType");
        eq(Long.valueOf(1_700_000_000L), Long.valueOf(store.getAccessTokenSavedAt()), "getAccessTokenSavedAt");
        check(!new File(dir, "pairing.json.tmp").exists(), "no temporary copy left");
        Credentials pinned = store.snapshot();
        String owner = store.pairingOwner();
        check(pinned.isCurrent(), "snapshot is current");

        // Rotation.
        FakeHttp http = new FakeHttp();
        http.body = "{\"payload\":{\"access_token\":\"access-2\",\"refresh_token\":\"refresh-2\"}}";
        TokenRefresher refresher = new TokenRefresher(store, new MuseApi(http, "musenative-test"), null, "mgst_fake");
        check(refresher.isDue(1_700_000_000L + 3 * 3600), "due at three hours");
        check(!refresher.isDue(1_700_000_000L + 3 * 3600 - 1), "not due before");
        eq(TokenRefresher.Outcome.SAVED, refresher.rotate(), "rotation saved");
        FakeHttp.Request req = http.requests.get(0);
        eq("POST https://api.muse.ai/device_token/refresh", req.method + " " + req.url, "refresh request");
        eq("Bearer hatch_refresh:refresh-1", req.headers.get("Authorization"), "the prefix is not doubled");
        eq("{\"device_id\":\"gadget-1a2b3c\",\"sdk_token\":\"mgst_fake\"}", req.body, "refresh body");
        eq("application/json", req.headers.get("Content-Type"), "content type");
        CredentialStore reread = new CredentialStore(store.file());
        eq("access-2", reread.getAccessToken(), "rotated access token saved");
        eq("refresh-2", reread.getRefreshToken(), "rotated refresh token saved");
        eq(owner, reread.pairingOwner(), "rotation keeps the owner");
        check(reread.getAccessTokenSavedAt() > 1_700_000_000L, "saved_at moved");
        check(pinned.isCurrent(), "snapshot survives a rotation");
        eq("access-2", pinned.getAccessToken(), "snapshot reads the rotated token");

        http.body = "{\"access_token\":\"access-3\",\"refresh_token\":\"refresh-3\"}";
        eq(TokenRefresher.Outcome.SAVED, refresher.rotate(), "an answer without a payload wrapper is taken too");
        eq("Bearer hatch_refresh:refresh-2", http.requests.get(1).headers.get("Authorization"), "bare token gets the prefix");

        http.status = 401;
        eq(TokenRefresher.Outcome.REFUSED, refresher.rotate(), "401 is a refusal");
        http.status = 503;
        eq(TokenRefresher.Outcome.NOT_USED, refresher.rotate(), "503: the token was not used");
        http.status = 502;
        eq(TokenRefresher.Outcome.UNANSWERED, refresher.rotate(), "502 may have rotated");
        http.status = 200;
        http.body = "{}";
        eq(TokenRefresher.Outcome.UNANSWERED, refresher.rotate(), "a 200 without tokens may have rotated");
        http.failure = new MuseApi.NotSentException("no route");
        eq(TokenRefresher.Outcome.NOT_USED, refresher.rotate(), "a request never sent did not use the token");
        http.failure = new java.io.IOException("reset while reading");
        eq(TokenRefresher.Outcome.UNANSWERED, refresher.rotate(), "a lost answer may have rotated");
        http.failure = null;
        eq("access-3", new CredentialStore(store.file()).getAccessToken(), "failed rotations change nothing");

        // Pairing again: a new owner; the old snapshot goes stale.
        store.savePairing(record());
        check(!owner.equals(store.pairingOwner()), "a new pairing has a new id");
        check(!pinned.isCurrent(), "the old snapshot is no longer current");
        check(!store.saveRotatedTokens(owner, "x", "y", 1), "the old owner's rotation is not saved");
        eq("access-1", store.getAccessToken(), "and changes nothing");

        // Unusable records.
        Map<String, Object> noId = record();
        noId.remove("node_id");
        store.savePairing(noId);
        eq(CredentialStore.NO_NODE_ID, store.pairingProblem(), "a pairing without a node id is refused");
        check(!store.isCurrent(), "and is not current");
        eq(TokenRefresher.Outcome.REPLACED, refresher.rotate(), "and is never rotated");
        store.clear();
        check(!store.isPaired() && !store.file().exists(), "clear() unpairs");

        // VM lookup parsing.
        http.body = "{\"vm_list\":[{\"vm_url\":\"wss://a.example.invalid\",\"vm_auth_token\":\"t\"},{\"vm_url\":\"x\"},3]}";
        MuseApi.VmLookup lookup = new MuseApi(http, "ua").fetchVms("tok", "https://api.muse.ai");
        eq(Integer.valueOf(1), Integer.valueOf(lookup.vms.size()), "only VMs with a URL and a token count");
        http.body = "{\"error_title\":\"nope\",\"vm_list\":[{\"vm_url\":\"wss://a\",\"vm_auth_token\":\"t\"}]}";
        eq(Integer.valueOf(0), Integer.valueOf(new MuseApi(http, "ua").fetchVms("tok", "https://api.muse.ai").vms.size()),
                "an error answer has no VMs");
        ServerHosts hosts = new ServerHosts(false);
        eq("https://api.muse.ai", hosts.apiRoot("https://evil.example"), "a base not allowed gives the Muse API");
        eq("https://hatch-api.meta.ai", hosts.apiRoot("https://hatch-api.meta.ai"), "an allowed base is kept");
        eq("hatch.metaaivm.com", hosts.noiseHost("evil.example"), "a Noise host not allowed gives the default");
        System.out.println("StoreAndRefreshTest: done");
    }
}
