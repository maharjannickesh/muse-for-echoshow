package com.musenative.store;

import java.io.File;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The device's stable identity ({@code linux/src/musegadget/identity.py}): a random, locally
 * administered MAC-shaped value generated once and kept across unpairing, in its own JSON file
 * ({@code {"mac": "02:..."}}). It is not a hardware address. The node id and the BLE name end in the
 * same six hex digits.
 */
public final class IdentityStore {
    public static final String NODE_ID_PREFIX = "gadget-";
    public static final String BLE_NAME_PREFIX = "MuseGadget";
    private static final Pattern MAC = Pattern.compile("[0-9a-f]{2}(:[0-9a-f]{2}){5}");

    private IdentityStore() {}

    public static final class Identity {
        public final String mac;

        public Identity(String mac) {
            if (mac == null || !MAC.matcher(mac).matches()) throw new IllegalArgumentException("not a MAC");
            this.mac = mac;
        }

        /** The last six hex digits, lowercase. */
        public String suffix() {
            String hex = mac.replace(":", "");
            return hex.substring(hex.length() - 6);
        }

        /** The node id a new pairing offers and stores: {@code gadget-xxxxxx}. */
        public String setupNodeId() { return NODE_ID_PREFIX + suffix(); }

        public String deviceId() { return "hatch-link:" + mac; }

        /** {@code MuseGadgetXXXXXX}: no separator, as the Python client advertises. */
        public String bleName() { return BLE_NAME_PREFIX + suffix().toUpperCase(Locale.ROOT); }
    }

    /** A new random identity: unicast, locally administered. */
    public static Identity generate(byte[] sixRandomBytes) {
        if (sixRandomBytes == null || sixRandomBytes.length != 6) throw new IllegalArgumentException("need 6 bytes");
        byte[] o = sixRandomBytes.clone();
        o[0] = (byte) ((o[0] & 0xFC) | 0x02);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            if (i > 0) sb.append(':');
            sb.append(Character.forDigit((o[i] >> 4) & 0xf, 16)).append(Character.forDigit(o[i] & 0xf, 16));
        }
        return new Identity(sb.toString());
    }

    /** The identity in {@code file}, made and saved there if it holds none. */
    public static Identity loadOrCreate(File file) throws IOException {
        Map<String, Object> stored = CredentialStore.read(file);
        String mac = Json.str(stored, "mac");
        if (mac != null && MAC.matcher(mac).matches()) return new Identity(mac);
        if (file.exists() && !file.canRead()) {
            // Not the same as a missing file: never mint a new identity over one that merely can't be read.
            throw new IOException("identity file can't be read");
        }
        byte[] bytes = new byte[6];
        new SecureRandom().nextBytes(bytes);
        Identity identity = generate(bytes);
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("mac", identity.mac);
        CredentialStore.writeAtomically(file, new File(file.getPath() + ".tmp"), Json.pretty(data));
        return identity;
    }
}
