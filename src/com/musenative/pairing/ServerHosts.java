package com.musenative.pairing;

/**
 * The servers the device sends its account and VM credentials to ({@code server_hosts.py}). Pairing
 * names them (provision_v2's api_url, api_url_v2 and noise_host), so only the ones the Muse app sends
 * are taken, exactly as it sends them. A missing or empty value means the default and always passes.
 */
public final class ServerHosts {
    public static final String API_BASE = "https://api.muse.ai";
    private static final String[] API_URLS = {API_BASE, "https://hatch-api.meta.ai"};
    public static final String NOISE_HOST = "hatch.metaaivm.com";

    private final boolean custom;

    /** @param customHosts development only: take any server host */
    public ServerHosts(boolean customHosts) { this.custom = customHosts; }

    public boolean apiAllowed(Object url) { return listed(url, API_URLS); }

    public boolean noiseAllowed(Object host) { return listed(host, new String[] {NOISE_HOST}); }

    /** The URL that API paths are appended to: {@code apiUrlV2} if allowed, else the Muse API. */
    public String apiRoot(String apiUrlV2) {
        String base = apiUrlV2 == null || apiUrlV2.isEmpty() || !apiAllowed(apiUrlV2) ? API_BASE : apiUrlV2;
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base;
    }

    /** The Noise host to dial: {@code saved}, or the default for none or one not allowed. */
    public String noiseHost(String saved) {
        return saved == null || saved.isEmpty() || !noiseAllowed(saved) ? NOISE_HOST : saved;
    }

    private boolean listed(Object value, String[] allowed) {
        if (value == null || "".equals(value)) return true;
        if (!(value instanceof String)) return false;
        if (custom) return true;
        for (String a : allowed) {
            if (a.equals(value)) return true;
        }
        return false;
    }
}
