# Credentials contract (voice call side)

`com.musenative.voice.Credentials` is the only thing the voice/Noise code reads
from the pairing store. The pairing/store side implements it; the voice side
never writes credentials.

```java
package com.musenative.voice;

public interface Credentials {
    String getAccessToken();
    String getApiUrlV2();
    String getNoiseHost();
    String getNodeId();
    String getPreferredVmId();
    boolean isCurrent();
}
```

| Getter | Type | Python source (linux/src/musegadget) | Notes |
|---|---|---|---|
| `getAccessToken()` | `String`, required, non-empty | `pairing.json["access_token"]` (written in `pair.py`, read in `cli.py cmd_voice_call`, `service.py`) | Device token. Sent only as `Authorization: Bearer <token>` to `GET <api>/fetch_vms`. Return the *current* value on every call (it is re-read for each call, so a rotated token is picked up). |
| `getApiUrlV2()` | `String`, may be `null` or `""` | `pairing.json["api_url_v2"]` (`muse_api.api_root`) | Only `https://api.muse.ai` and `https://hatch-api.meta.ai` are accepted (`server_hosts.API_URLS`); anything else, or empty, falls back to `https://api.muse.ai`. |
| `getNoiseHost()` | `String`, may be `null` or `""` | `pairing.json["noise_host"]` (`server_hosts.noise_host`) | Bare hostname. Only `hatch.metaaivm.com` is accepted; anything else, or empty, falls back to it. |
| `getNodeId()` | `String`, required | `pairing.json["node_id"]` (`identity.paired_node_id`, regex `[a-z]+-[0-9a-f]{6}`, e.g. `gadget-1a2b3c`) | Sent as `device_id` in `hatch.voice.call.start`. The call refuses to start if it does not match the regex. |
| `getPreferredVmId()` | `String`, may be `null` or `""` | `pairing.json["preferred_vm_id"]` (`pair.py`, `service.select_vm`) | Which leased VM to call. Empty: the account default VM, else the first listed. |
| `isCurrent()` | `boolean` | `config.pairing_is(config.pairing_owner(pairing))` (the `owner_guard` of `LinkSession`) | `true` while the pairing this object was created from is still the saved one. Checked before the bearer is sent and before every encrypted send; `false` ends the call with nothing more sent. Return `true` always if you have no notion of re-pairing. |

Not needed by the voice path (do not add getters for them):

- **No private keys.** The Noise XX initiator in `noise/noise_xx.py` generates a
  fresh ephemeral *and* a fresh static X25519 key for every connection
  (`write_message1`, `write_message3`); nothing is persisted. Authentication is
  the VM bearer on the WebSocket upgrade.
- **No VM bearer / VM id in the store.** `vm_auth_token` and the VM id come from
  `GET /fetch_vms` at the start of every call (`muse_api.fetch_vms_with_status`).
- **No refresh token / SDK token.** Token rotation (`/device_token/refresh`) is
  not part of the voice path. If the VM lookup answers 401 the call fails with
  `VoiceException` kind `AUTH_REJECTED`; the store side must refresh
  the token and the app retries.
