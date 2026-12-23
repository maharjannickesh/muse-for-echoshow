package com.musenative.voice;

/**
 * What a voice call reads from the pairing store. Each getter maps to one
 * field of the Python SDK's pairing.json (linux/src/musegadget/config.py
 * PAIRING_FILE, written by pair.py). See CREDENTIALS_CONTRACT.md.
 *
 * No private keys: the Noise XX initiator (noise/noise_xx.py) makes a fresh
 * ephemeral and static key per connection. The VM bearer and VM id are not
 * stored either; they come from GET /fetch_vms at the start of each call.
 */
public interface Credentials {
    /**
     * pairing.json "access_token" (cli.py cmd_voice_call, muse_api.fetch_vms_with_status).
     * The device token; sent only as "Authorization: Bearer ..." to the Muse API's /fetch_vms.
     * Must return the current value on every call.
     */
    String getAccessToken();

    /**
     * pairing.json "api_url_v2" (muse_api.api_root). May be null or empty.
     * Only https://api.muse.ai and https://hatch-api.meta.ai are honoured
     * (server_hosts.API_URLS); anything else falls back to https://api.muse.ai.
     */
    String getApiUrlV2();

    /**
     * pairing.json "noise_host" (server_hosts.noise_host). May be null or empty.
     * Only hatch.metaaivm.com is honoured; anything else falls back to it.
     */
    String getNoiseHost();

    /**
     * pairing.json "node_id" (identity.paired_node_id; must match [a-z]+-[0-9a-f]{6}).
     * Sent as device_id in hatch.voice.call.start.
     */
    String getNodeId();

    /**
     * pairing.json "preferred_vm_id" (pair.py, service.select_vm). May be null or empty:
     * then the account's default VM is called, else the first listed.
     */
    String getPreferredVmId();

    /**
     * config.pairing_is(config.pairing_owner(pairing)): whether the pairing these
     * values came from is still the saved one. Asked before the bearer is sent and
     * before every encrypted send; false ends the call with nothing more sent.
     */
    boolean isCurrent();
}
