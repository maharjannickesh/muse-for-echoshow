package com.musenative.store;

import com.musenative.voice.Credentials;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The saved pairing: one JSON file with the fields the Python SDK's {@code pairing.json} has
 * ({@code linux/src/musegadget/pair.py _verify_and_save}, {@code config.save_pairing}):
 * access_token, refresh_token, token_type, username, api_url, api_url_v2, noise_host,
 * access_token_saved_at, sdk_token_hint, node_id, preferred_vm_id (only when setup named one) and
 * pairing_id.
 *
 * Writes are atomic (a copy beside the file, synced, then renamed over it). The file holds device
 * tokens: keep it in the app's private directory. Thread safe.
 */
public final class CredentialStore implements Credentials {
    /** A node id as a pairing stores it. */
    public static final Pattern NODE_ID = Pattern.compile("[a-z]+-[0-9a-f]{6}");
    public static final String NO_NODE_ID = "Saved pairing has no node id (it was made by an earlier version).";

    private final File file;
    private final SecureRandom random = new SecureRandom();
    private Map<String, Object> record;   // null: not paired

    public CredentialStore(File file) {
        this.file = file;
        this.record = read(file);
    }

    public File file() { return file; }

    /** Read the file again (another process, or a test, may have changed it). */
    public synchronized void reload() { record = read(file); }

    // ---- The Python pairing-store fields -----------------------------------------------------

    @Override public synchronized String getAccessToken() { return field("access_token"); }
    public synchronized String getRefreshToken() { return field("refresh_token"); }
    public synchronized String getTokenType() { return field("token_type"); }
    public synchronized String getUsername() { return field("username"); }
    public synchronized String getApiUrl() { return field("api_url"); }
    @Override public synchronized String getApiUrlV2() { return field("api_url_v2"); }
    @Override public synchronized String getNoiseHost() { return field("noise_host"); }
    public synchronized String getSdkTokenHint() { return field("sdk_token_hint"); }
    @Override public synchronized String getPreferredVmId() { return field("preferred_vm_id"); }
    public synchronized String getPairingId() { return field("pairing_id"); }

    /** The node id the tokens were issued for, or "" when the record names none it can use. */
    @Override public synchronized String getNodeId() {
        String id = field("node_id");
        return NODE_ID.matcher(id).matches() ? id : "";
    }

    /** Unix seconds when the access token was saved; 0 when unknown (refresh on first use). */
    public synchronized long getAccessTokenSavedAt() {
        Object v = record == null ? null : record.get("access_token_saved_at");
        return v instanceof Number ? ((Number) v).longValue() : 0L;
    }

    /** True while a usable pairing is saved. This object is the live store, so that is the saved one. */
    @Override public synchronized boolean isCurrent() { return pairingProblem() == null; }

    public synchronized boolean isPaired() { return record != null; }

    /** A copy of the whole record, or null when not paired. */
    public synchronized Map<String, Object> record() {
        return record == null ? null : new LinkedHashMap<String, Object>(record);
    }

    /** Why the saved pairing can't be used, without any credential value; null when it can. */
    public synchronized String pairingProblem() {
        if (record == null || field("access_token").trim().isEmpty() || field("refresh_token").trim().isEmpty()) {
            return "Saved pairing lacks device tokens.";
        }
        Object stamp = record.get("access_token_saved_at");
        if (stamp != null) {
            if (!(stamp instanceof Number)) return "Saved pairing has an invalid token timestamp.";
            double d = ((Number) stamp).doubleValue();
            if (!(d >= 0) || Double.isInfinite(d)) return "Saved pairing has an invalid token timestamp.";
        }
        if (!NODE_ID.matcher(field("node_id")).matches()) return NO_NODE_ID;
        return null;
    }

    /**
     * What names this pairing's owner whatever its tokens: its pairing_id, else a hash of its refresh
     * token (never the token). null: not paired. A token rotation keeps it.
     */
    public synchronized String pairingOwner() {
        if (record == null) return null;
        String id = field("pairing_id");
        if (!id.isEmpty()) return id;
        String token = field("refresh_token");
        return token.isEmpty() ? "" : "token-" + sha256Hex(token).substring(0, 32);
    }

    /**
     * Credentials pinned to the pairing saved now: the getters read the current values (so a rotated
     * access token is picked up), and {@link Credentials#isCurrent()} turns false once the device is
     * unpaired or paired again.
     */
    public synchronized Credentials snapshot() {
        final String owner = pairingOwner();
        final CredentialStore store = this;
        return new Credentials() {
            @Override public String getAccessToken() { return store.getAccessToken(); }
            @Override public String getApiUrlV2() { return store.getApiUrlV2(); }
            @Override public String getNoiseHost() { return store.getNoiseHost(); }
            @Override public String getNodeId() { return store.getNodeId(); }
            @Override public String getPreferredVmId() { return store.getPreferredVmId(); }
            @Override public boolean isCurrent() {
                return owner != null && owner.equals(store.pairingOwner()) && store.pairingProblem() == null;
            }
        };
    }

    // ---- Writing -----------------------------------------------------------------------------

    /** A new pairing, first or forced over another; it gets a new pairing_id. */
    public synchronized void savePairing(Map<String, Object> newRecord) throws IOException {
        Map<String, Object> next = new LinkedHashMap<String, Object>(newRecord);
        byte[] id = new byte[16];
        random.nextBytes(id);
        next.put("pairing_id", hex(id));
        write(next);
        record = next;
    }

    /**
     * Save a rotated token pair over the pairing whose owner is {@code owner}; the owner is kept.
     * Returns false, with nothing written, when that pairing is no longer the saved one.
     */
    public synchronized boolean saveRotatedTokens(String owner, String accessToken, String refreshToken,
                                                  long savedAtSeconds) throws IOException {
        if (record == null || owner == null || !owner.equals(pairingOwner())) return false;
        Map<String, Object> next = new LinkedHashMap<String, Object>(record);
        next.put("access_token", accessToken);
        next.put("refresh_token", refreshToken);
        next.put("access_token_saved_at", Long.valueOf(savedAtSeconds));
        next.put("pairing_id", owner);
        write(next);
        record = next;
        return true;
    }

    /** Unpair: remove the saved pairing (and a copy a cut write left). */
    public synchronized void clear() throws IOException {
        File tmp = tmpFile();
        if (tmp.exists() && !tmp.delete()) throw new IOException("could not remove " + tmp.getName());
        if (file.exists() && !file.delete()) throw new IOException("could not remove " + file.getName());
        record = null;
    }

    // ---- Files -------------------------------------------------------------------------------

    private String field(String key) {
        Object v = record == null ? null : record.get(key);
        return v instanceof String ? (String) v : "";
    }

    private File tmpFile() { return new File(file.getPath() + ".tmp"); }

    private void write(Map<String, Object> data) throws IOException {
        writeAtomically(file, tmpFile(), Json.pretty(data));
    }

    static void writeAtomically(File file, File tmp, String text) throws IOException {
        File dir = file.getAbsoluteFile().getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("could not create " + dir);
        }
        if (tmp.exists() && !tmp.delete()) throw new IOException("could not replace " + tmp.getName());
        boolean done = false;
        try {
            if (!tmp.createNewFile()) throw new IOException("could not create " + tmp.getName());
            // Owner only, before any token is in it. Best effort: the app's private directory is the real guard.
            tmp.setReadable(false, false);
            tmp.setWritable(false, false);
            tmp.setExecutable(false, false);
            tmp.setReadable(true, true);
            tmp.setWritable(true, true);
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(text.getBytes(StandardCharsets.UTF_8));
                out.flush();
                out.getFD().sync();
            } finally {
                out.close();
            }
            // rename(2): replaces the old file in one step on the same filesystem.
            if (!tmp.renameTo(file)) throw new IOException("could not put " + file.getName() + " in place");
            done = true;
        } finally {
            if (!done) tmp.delete();
        }
    }

    static Map<String, Object> read(File file) {
        try {
            InputStream in = new FileInputStream(file);
            try {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int n;
                while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
                return Json.parseObject(new String(buf.toByteArray(), StandardCharsets.UTF_8));
            } finally {
                in.close();
            }
        } catch (IOException missing) {
            return null;
        } catch (Json.JsonException bad) {
            return null;
        }
    }

    public static String sha256Hex(String text) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }
}
