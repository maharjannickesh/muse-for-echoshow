package com.musenative.voice;

import com.musenative.noise.Tls;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.net.ssl.HttpsURLConnection;

/**
 * The Muse device API calls a voice call needs: leased VM lookup (and wake).
 * Port of the relevant parts of linux/src/musegadget/muse_api.py,
 * server_hosts.py and service.select_vm.
 */
public final class MuseApi {
    private MuseApi() {}

    public static final String API_BASE = "https://api.muse.ai";
    static final String[] API_URLS = {"https://api.muse.ai", "https://hatch-api.meta.ai"};
    public static final String NOISE_HOST = "hatch.metaaivm.com";
    public static final String FETCH_PATH = "/fetch_vms";
    public static final String WAKE_PATH = "/vm/wake";
    public static final int FETCH_TIMEOUT_S = 15;
    public static final int WAKE_TIMEOUT_S = 10;
    private static final int MAX_BODY_BYTES = 1024 * 1024;

    /** One leased VM from fetch_vms. */
    public static final class Vm {
        public String vmUrl = "";
        public String vmAuthToken = "";
        public String vmName = "";
        public String vmId = "";
        public boolean isDefault;
    }

    /** VMs plus the HTTP status, or -1 when no HTTP response was obtained. */
    public static final class FetchResult {
        public final List<Vm> vms;
        public final int status;

        FetchResult(List<Vm> vms, int status) {
            this.vms = vms;
            this.status = status;
        }
    }

    /** muse_api.api_root: api_url_v2 if it is one of the allowed bases, else the Muse API; no trailing slash. */
    public static String apiRoot(String apiUrlV2) {
        String chosen = "";
        if (apiUrlV2 != null && !apiUrlV2.isEmpty()) {
            for (String allowed : API_URLS) {
                if (allowed.equals(apiUrlV2)) chosen = apiUrlV2;
            }
        }
        if (chosen.isEmpty()) chosen = API_BASE;
        while (chosen.endsWith("/")) chosen = chosen.substring(0, chosen.length() - 1);
        return chosen;
    }

    /** server_hosts.noise_host: the saved host if allowed, else the default. */
    public static String noiseHost(String saved) {
        return NOISE_HOST.equals(saved) ? saved : NOISE_HOST;
    }

    /**
     * muse_api.vm_session_id: the VM id a session names: its vm_id, else the
     * first host label of its vm_url (letters, digits and dashes only). "" if none.
     */
    public static String vmSessionId(Vm vm) {
        if (vm.vmId != null && !vm.vmId.isEmpty()) return vm.vmId;
        String url = vm.vmUrl;
        if (url == null) return "";
        int scheme = url.indexOf("://");
        if (scheme < 0) return "";
        String host = url.substring(scheme + 3);
        int dot = host.indexOf('.');
        if (dot < 0) return "";
        String label = host.substring(0, dot);
        if (label.isEmpty()) return "";
        for (int i = 0; i < label.length(); i++) {
            char c = label.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-';
            if (!ok) return "";
        }
        return label;
    }

    /** service.select_vm: the VM setup named, else the account's default, else the first; null if none. */
    public static Vm selectVm(List<Vm> vms, String preferredVmId) {
        if (preferredVmId != null && !preferredVmId.isEmpty()) {
            for (Vm vm : vms) {
                if (vmSessionId(vm).equals(preferredVmId)) return vm;
            }
        }
        for (Vm vm : vms) {
            if (vm.isDefault) return vm;
        }
        return vms.isEmpty() ? null : vms.get(0);
    }

    private static boolean truthy(Object v) {
        if (v == null) return false;
        if (v instanceof String) return !((String) v).isEmpty();
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        if (v instanceof Number) return ((Number) v).doubleValue() != 0;
        if (v instanceof Map) return !((Map<?, ?>) v).isEmpty();
        if (v instanceof List) return !((List<?>) v).isEmpty();
        return true;
    }

    /** The VM entries of a fetch_vms answer; null when the answer is not a usable one. */
    static List<Vm> parseVms(Object data) {
        Map<String, Object> root = Json.asObject(data);
        if (root == null) return null;
        if (truthy(root.get("error_title")) || truthy(root.get("backend_error_code"))) return null;
        List<Object> list = Json.asList(root.get("vm_list"));
        if (list == null) return null;
        List<Vm> vms = new ArrayList<Vm>();
        for (Object o : list) {
            Map<String, Object> entry = Json.asObject(o);
            if (entry == null) continue;
            Object url = truthy(entry.get("vm_ws_url")) ? entry.get("vm_ws_url") : entry.get("vm_url");
            Object token = entry.get("vm_auth_token");
            if (!(url instanceof String) || !(token instanceof String) || !truthy(url) || !truthy(token)) continue;
            Vm vm = new Vm();
            vm.vmUrl = (String) url;
            vm.vmAuthToken = (String) token;
            vm.vmName = entry.get("vm_name") instanceof String ? (String) entry.get("vm_name") : "";
            vm.vmId = entry.get("vm_id") instanceof String ? (String) entry.get("vm_id") : "";
            vm.isDefault = truthy(entry.get("default"));
            vms.add(vm);
        }
        return vms;
    }

    private static HttpURLConnection open(String url, String method, String accessToken, String userAgent,
                                          int timeoutS) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        if (!(conn instanceof HttpsURLConnection)) throw new IOException("the Muse API is https only");
        ((HttpsURLConnection) conn).setSSLSocketFactory(Tls.socketFactory());
        // The Python follows a redirect only within the origin; this client follows none (a 3xx is a failure).
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(timeoutS * 1000);
        conn.setReadTimeout(timeoutS * 1000);
        conn.setUseCaches(false);
        conn.setRequestMethod(method);
        conn.setRequestProperty("Authorization", "Bearer " + accessToken);
        conn.setRequestProperty("X-API-Version", "1.0.0");
        conn.setRequestProperty("User-Agent", userAgent);
        return conn;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) >= 0) {
            out.write(buf, 0, n);
            if (out.size() > MAX_BODY_BYTES) throw new IOException("response too large");
        }
        return out.toByteArray();
    }

    /**
     * muse_api.fetch_vms_with_status: GET root/fetch_vms with the device token.
     * Status 401 means the token was rejected; -1 is a transport failure worth retrying.
     * Never throws for the network.
     */
    public static FetchResult fetchVms(String accessToken, String root, String userAgent) {
        List<Vm> none = new ArrayList<Vm>();
        HttpURLConnection conn = null;
        try {
            conn = open(root + FETCH_PATH, "GET", accessToken, userAgent, FETCH_TIMEOUT_S);
            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) return new FetchResult(none, status);
            Object data;
            InputStream in = conn.getInputStream();
            try {
                data = Json.parse(readAll(in));
            } finally {
                in.close();
            }
            List<Vm> vms = parseVms(data);
            return new FetchResult(vms == null ? none : vms, status);
        } catch (IOException e) {
            return new FetchResult(none, -1);
        } catch (RuntimeException e) {
            return new FetchResult(none, -1);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * muse_api.wake_vm: asks the API to start a suspended VM. Returns the HTTP
     * status (200 also for a VM already up), or -1 when no response arrived.
     * Not called by the voice client itself; the Python voice-call command
     * does not wake either (its long-running service does).
     */
    public static int wakeVm(String accessToken, String vmId, String root, String userAgent) {
        HttpURLConnection conn = null;
        try {
            conn = open(root + WAKE_PATH, "POST", accessToken, userAgent, WAKE_TIMEOUT_S);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            Map<String, Object> body = Json.object();
            body.put("vm_id", vmId);
            OutputStream out = conn.getOutputStream();
            try {
                out.write(Json.spaced(body).getBytes(StandardCharsets.UTF_8));
            } finally {
                out.close();
            }
            return conn.getResponseCode();
        } catch (IOException e) {
            return -1;
        } catch (RuntimeException e) {
            return -1;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
