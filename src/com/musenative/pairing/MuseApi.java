package com.musenative.pairing;

import com.musenative.store.Json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The two Muse device API calls pairing and token rotation need ({@code muse_api.py}): the VM lookup
 * that proves a device token works, and the device token refresh. HTTPS goes through an
 * {@link Http} so tests never touch the network.
 */
public final class MuseApi {
    public static final String FETCH_PATH = "/fetch_vms";
    public static final String REFRESH_PATH = "/device_token/refresh";
    public static final int TIMEOUT_MS = 15_000;
    public static final int MAX_REDIRECTS = 5;
    /**
     * {@link RefreshResult#status} when the request went but no usable answer came back: the API may
     * have rotated the pair. {@link #NOT_SENT} is for a request that never reached it whole.
     */
    public static final int NO_ANSWER = 0;
    public static final int NOT_SENT = -1;

    public static final class Response {
        public final int status;
        public final byte[] body;

        public Response(int status, byte[] body) {
            this.status = status;
            this.body = body == null ? new byte[0] : body;
        }
    }

    /** The request never reached the server whole (connecting, TLS or sending failed). */
    public static final class NotSentException extends IOException {
        private static final long serialVersionUID = 1L;
        public NotSentException(String message) { super(message); }
    }

    public interface Http {
        /**
         * One request. Returns whatever status the server answers. Throws {@link NotSentException}
         * when the request never went, and any other IOException when it went and the answer was lost.
         */
        Response send(String method, String url, Map<String, String> headers, byte[] body, int timeoutMs)
                throws IOException;
    }

    public static final class VmLookup {
        /** The usable VMs (each with vm_url, vm_auth_token, vm_name, vm_id, is_default). */
        public final List<Map<String, Object>> vms;
        /** The HTTP status, or {@link #NOT_SENT} when no response was obtained. */
        public final int status;

        VmLookup(List<Map<String, Object>> vms, int status) {
            this.vms = vms;
            this.status = status;
        }
    }

    public static final class RefreshResult {
        /** Non-null on success. */
        public final String accessToken;
        public final String refreshToken;
        /** 200, the failing HTTP status, {@link #NO_ANSWER} or {@link #NOT_SENT}. */
        public final int status;

        RefreshResult(String accessToken, String refreshToken, int status) {
            this.accessToken = accessToken;
            this.refreshToken = refreshToken;
            this.status = status;
        }

        public boolean ok() { return accessToken != null; }

        /**
         * Whether a refresh that ended without tokens may still have rotated the pair on the server.
         * A request that never went, a redirect not followed, a 4xx and a 503 can't have; a missing or
         * unreadable answer and any other 5xx can.
         */
        public boolean mayHaveRotated() {
            if (ok() || status == NOT_SENT || (status >= 300 && status < 500) || status == 503) return false;
            return status == NO_ANSWER || status >= 500;
        }
    }

    private final Http http;
    private final String userAgent;

    public MuseApi(Http http, String userAgent) {
        this.http = http;
        this.userAgent = userAgent;
    }

    /** Leased VMs for the device token. A 401 means the token was rejected. Never throws. */
    public VmLookup fetchVms(String accessToken, String apiRoot) {
        List<Map<String, Object>> vms = new ArrayList<Map<String, Object>>();
        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("Authorization", "Bearer " + accessToken);
        headers.put("X-API-Version", "1.0.0");
        headers.put("User-Agent", userAgent);
        Response resp;
        try {
            resp = http.send("GET", apiRoot + FETCH_PATH, headers, null, TIMEOUT_MS);
        } catch (IOException e) {
            return new VmLookup(vms, NOT_SENT);
        }
        if (resp.status < 200 || resp.status >= 300) return new VmLookup(vms, resp.status);
        try {
            Map<String, Object> data = Json.parseObject(new String(resp.body, StandardCharsets.UTF_8));
            if (truthy(data.get("error_title")) || truthy(data.get("backend_error_code"))) {
                return new VmLookup(vms, resp.status);
            }
            Object list = data.get("vm_list");
            if (!(list instanceof List)) return new VmLookup(vms, resp.status);
            for (Object item : (List<?>) list) {
                if (!(item instanceof Map)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> entry = (Map<String, Object>) item;
                Object url = truthy(entry.get("vm_ws_url")) ? entry.get("vm_ws_url") : entry.get("vm_url");
                Object token = entry.get("vm_auth_token");
                if (!truthy(url) || !truthy(token)) continue;
                Map<String, Object> vm = new LinkedHashMap<String, Object>();
                vm.put("vm_url", url);
                vm.put("vm_auth_token", token);
                vm.put("vm_name", entry.containsKey("vm_name") ? entry.get("vm_name") : "");
                vm.put("vm_id", entry.containsKey("vm_id") ? entry.get("vm_id") : "");
                vm.put("is_default", Boolean.valueOf(truthy(entry.get("default"))));
                vms.add(vm);
            }
        } catch (Json.JsonException e) {
            return new VmLookup(new ArrayList<Map<String, Object>>(), NOT_SENT);
        }
        return new VmLookup(vms, resp.status);
    }

    /**
     * Rotate the device token pair with the refresh token. One attempt: a request that may have
     * reached the API is never sent again here, as each one the server takes rotates the pair. The
     * access token is never presented. {@code deviceId} is the node id the tokens were issued for.
     */
    public RefreshResult refreshDeviceToken(String refreshToken, String deviceId, String apiRoot, String sdkToken) {
        // Apps hand over refresh tokens that may already carry the hatch_refresh: prefix; doubling
        // it makes the server reject it.
        String raw = refreshToken.substring(refreshToken.lastIndexOf(':') + 1);
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("device_id", deviceId);
        if (sdkToken != null && !sdkToken.isEmpty()) body.put("sdk_token", sdkToken);
        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("Authorization", "Bearer hatch_refresh:" + raw);
        headers.put("Content-Type", "application/json");
        headers.put("User-Agent", userAgent);
        Response resp;
        try {
            resp = http.send("POST", apiRoot + REFRESH_PATH, headers,
                    Json.compact(body).getBytes(StandardCharsets.UTF_8), TIMEOUT_MS);
        } catch (NotSentException e) {
            return new RefreshResult(null, null, NOT_SENT);
        } catch (IOException e) {
            return new RefreshResult(null, null, NO_ANSWER);
        }
        if (resp.status < 200 || resp.status >= 300) return new RefreshResult(null, null, resp.status);
        try {
            Map<String, Object> data = Json.parseObject(new String(resp.body, StandardCharsets.UTF_8));
            if (data.get("payload") instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = (Map<String, Object>) data.get("payload");
                data = payload;
            }
            String access = Json.text(data, "access_token");
            String refresh = Json.text(data, "refresh_token");
            if (!access.isEmpty() && !refresh.isEmpty()) return new RefreshResult(access, refresh, 200);
        } catch (Json.JsonException e) {
            // a 200 it couldn't read
        }
        return new RefreshResult(null, null, NO_ANSWER);
    }

    private static boolean truthy(Object v) {
        if (v == null) return false;
        if (v instanceof String) return !((String) v).isEmpty();
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        if (v instanceof Number) return ((Number) v).doubleValue() != 0;
        return true;
    }

    /**
     * {@link Http} over the platform's HttpsURLConnection (system trust store). Follows a redirect
     * only within the request's origin (a GET any, a POST only a 307 or 308), for at most five; any
     * other redirect is returned as its 3xx status with nothing sent to the target.
     */
    public static final class UrlConnectionHttp implements Http {
        @Override public Response send(String method, String url, Map<String, String> headers, byte[] body,
                                       int timeoutMs) throws IOException {
            String current = url;
            for (int hop = 0; ; hop++) {
                URL target;
                HttpURLConnection conn;
                try {
                    target = new URL(current);
                    if (!"https".equals(target.getProtocol())) throw new NotSentException("not https");
                    conn = (HttpURLConnection) target.openConnection();
                    conn.setInstanceFollowRedirects(false);
                    conn.setConnectTimeout(timeoutMs);
                    conn.setReadTimeout(timeoutMs);
                    conn.setUseCaches(false);
                    conn.setRequestMethod(method);
                    for (Map.Entry<String, String> h : headers.entrySet()) {
                        conn.setRequestProperty(h.getKey(), h.getValue());
                    }
                    if (body != null) {
                        conn.setDoOutput(true);
                        conn.setFixedLengthStreamingMode(body.length);
                    }
                    conn.connect();
                    if (body != null) {
                        OutputStream out = conn.getOutputStream();
                        try {
                            out.write(body);
                        } finally {
                            out.close();
                        }
                    }
                } catch (NotSentException e) {
                    throw e;
                } catch (IOException e) {
                    throw new NotSentException(e.getClass().getSimpleName());
                }
                try {
                    int status = conn.getResponseCode();
                    String location = conn.getHeaderField("Location");
                    boolean redirect = status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
                    if (redirect && location != null && hop < MAX_REDIRECTS
                            && ("GET".equals(method) || status == 307 || status == 308)) {
                        URL next;
                        try {
                            next = new URL(target, location);
                        } catch (IOException bad) {
                            return new Response(status, null);
                        }
                        if (sameOrigin(target, next)) {
                            current = next.toString();
                            continue;
                        }
                    }
                    InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
                    return new Response(status, in == null ? null : readAll(in));
                } finally {
                    conn.disconnect();
                }
            }
        }

        static boolean sameOrigin(URL a, URL b) {
            return a.getProtocol().equalsIgnoreCase(b.getProtocol())
                    && a.getHost().equalsIgnoreCase(b.getHost())
                    && port(a) == port(b)
                    && a.getUserInfo() == null && b.getUserInfo() == null;
        }

        private static int port(URL u) { return u.getPort() >= 0 ? u.getPort() : u.getDefaultPort(); }

        private static byte[] readAll(InputStream in) throws IOException {
            try {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int n;
                while ((n = in.read(chunk)) > 0) {
                    buf.write(chunk, 0, n);
                    if (buf.size() > (1 << 20)) throw new IOException("response too large");
                }
                return buf.toByteArray();
            } finally {
                in.close();
            }
        }
    }
}
