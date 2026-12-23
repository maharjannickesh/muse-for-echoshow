package com.musenative.avatar;

import com.musenative.voice.Json;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What {@code GET /api/gadget/identity} (the VM's Gadget API) says about the
 * Muse's avatar. Port of the SDK's esp32/main/avatar_identity.c/.h and
 * avatar_clip_refs.c:
 *
 * <pre>
 * {"ok":true,"result":{"name":..., "updated_ms":N, "avatar":{
 *     "image":{"light":URL,"dark":URL},
 *     "still_renditions":{"sizes":[128,256,512],"formats":["webp","jpeg"]},
 *     "video_variants":{"idle":{"light":URL,"dark":URL},"working":{...}}}}}
 * </pre>
 *
 * Every URL is a Gadget API path under {@link #FILE_PREFIX}; anything else in
 * a reply is refused rather than requested. No Android imports.
 */
public final class AvatarIdentity {
    public static final String IDENTITY_PATH = "/api/gadget/identity";
    public static final String FILE_PREFIX = "/api/gadget/identity/avatar?";
    /** avatar_identity_t.path is char[512]: a URL of at most 511 bytes. */
    public static final int MAX_URL = 511;
    /** The ESP32 reads at most 8 KiB of identity; this port allows more room. */
    public static final int MAX_JSON = 64 * 1024;
    /** The clips the SDK knows (avatar_clip_refs.c), in its order. */
    public static final String[] CLIP_NAMES = {
        "idle", "waking", "working", "making_something", "waiting_for_subagents", "milestone_level_up"};
    private static final int MAX_SOURCE_EDGE = 2048;   // AVATAR_WEBP_MAX_SOURCE

    /** {@link #AVAILABLE}: a still to fetch. {@link #ABSENT}: no avatar (yet). {@link #INVALID}: keep the last good one. */
    public static final int AVAILABLE = 1;
    public static final int ABSENT = 0;
    public static final int INVALID = -1;

    public final int state;
    /** The still to request: its URL, with {@code &size=N&format=F} when the VM lists a copy. "" unless AVAILABLE. */
    public final String path;
    /** The still's own URL as the identity gave it (no size/format). */
    public final String sourcePath;
    /** "webp" or "jpeg" when {@link #path} asks for a copy, else "" (the still as stored, any format). */
    public final String renditionFormat;
    /** updated_ms in decimal: changes whenever the identity or any avatar file does. "" when unknown. */
    public final String revision;
    /** The Muse's name, trimmed, or "". */
    public final String name;
    /** Clip name to Gadget API URL (720x720 H.264 MP4s on the VMs the SDK examined). May be empty. */
    public final Map<String, String> clips;

    private AvatarIdentity(int state, String path, String sourcePath, String renditionFormat, String revision,
                           String name, Map<String, String> clips) {
        this.state = state;
        this.path = path;
        this.sourcePath = sourcePath;
        this.renditionFormat = renditionFormat;
        this.revision = revision;
        this.name = name;
        this.clips = clips;
    }

    private static AvatarIdentity invalid() {
        return new AvatarIdentity(INVALID, "", "", "", "", "", Collections.<String, String>emptyMap());
    }

    /** avatar_identity_url_ok: a Gadget API avatar file URL of visible ASCII, no quote, backslash or fragment. */
    public static boolean urlOk(String url) {
        return urlOk(url, MAX_URL);
    }

    static boolean urlOk(String url, int maxLen) {
        if (url == null || url.length() <= FILE_PREFIX.length() || url.length() > maxLen
            || !url.startsWith(FILE_PREFIX)) {
            return false;
        }
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c <= ' ' || c >= 0x7f || c == '"' || c == '\\' || c == '#') return false;
        }
        return true;
    }

    /** avatar_identity_etag_ok: a strong ETag ("...", visible ASCII, no quote or backslash inside, under 96 bytes). */
    public static boolean etagOk(String etag) {
        int n = etag == null ? 0 : etag.length();
        if (n < 2 || n >= 96 || etag.charAt(0) != '"' || etag.charAt(n - 1) != '"') return false;
        for (int i = 1; i + 1 < n; i++) {
            char c = etag.charAt(i);
            if (c <= ' ' || c >= 0x7f || c == '"' || c == '\\') return false;
        }
        return true;
    }

    /**
     * avatar_identity_json_ok: size, no NUL (raw or \u0000), nesting at most
     * 12 deep and at most {@code maxNodes} nodes, every string and bracket closed.
     */
    static boolean jsonOk(byte[] json, int maxLen, int maxNodes) {
        if (json == null || json.length == 0 || json.length > maxLen) return false;
        int nodes = 0;
        int depth = 0;
        boolean quoted = false;
        boolean escape = false;
        for (int i = 0; i < json.length; i++) {
            int c = json[i] & 0xff;
            if (c == 0) return false;
            if (quoted) {
                if (escape) {
                    escape = false;
                    continue;
                }
                if (c == '\\') {
                    if (i + 5 < json.length && json[i + 1] == 'u' && json[i + 2] == '0' && json[i + 3] == '0'
                        && json[i + 4] == '0' && json[i + 5] == '0') {
                        return false;
                    }
                    escape = true;
                } else if (c == '"') {
                    quoted = false;
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == '{' || c == '[') {
                if (++depth > 12 || ++nodes > maxNodes) return false;
            } else if (c == '}' || c == ']') {
                if (depth == 0) return false;
                depth--;
            } else if ((c == ',' || c == ':') && ++nodes > maxNodes) {
                return false;
            }
        }
        return !quoted && depth == 0;
    }

    private static String pick(Map<String, Object> urls, String first, String then) {
        for (String appearance : new String[] {first, then}) {
            Object url = urls.get(appearance);
            if (url instanceof String && urlOk((String) url)) return (String) url;
        }
        return null;
    }

    /** An exact positive integer no larger than the decoder's source bound, else 0. */
    private static int sizeOf(Object item) {
        double v;
        if (item instanceof Long) v = ((Long) item).doubleValue();
        else if (item instanceof Double) v = ((Double) item).doubleValue();
        else return 0;
        if (!(v >= 1 && v <= MAX_SOURCE_EDGE) || v != Math.floor(v)) return 0;
        return (int) v;
    }

    /** rendition_size: the smallest listed size covering {@code edge}, else the largest below it. 0 without one. */
    private static int renditionSize(List<Object> sizes, int edge) {
        int above = 0;
        int below = 0;
        for (Object item : sizes) {
            int size = sizeOf(item);
            if (size == 0) continue;
            if (size >= edge) {
                if (above == 0 || size < above) above = size;
            } else if (size > below) {
                below = size;
            }
        }
        return above != 0 ? above : below;
    }

    /** updated_ms as decimal digits: exact non-negative integers only (revision_digits). */
    private static String revisionOf(Object updated) {
        if (updated instanceof Long) {
            long v = ((Long) updated).longValue();
            return v >= 0 && v < 9007199254740992L ? Long.toString(v) : "";
        }
        if (updated instanceof Double) {
            double d = ((Double) updated).doubleValue();
            return d >= 0 && d < 9007199254740992.0 ? Long.toString((long) d) : "";
        }
        return "";
    }

    /** As the Android app wants it: a copy covering {@code edge} pixels, WebP first, else JPEG; the dark still first. */
    public static AvatarIdentity parse(byte[] json, int edge) {
        return parse(json, edge, new String[] {"webp", "jpeg"}, true, MAX_JSON, 4096);
    }

    /**
     * avatar_identity_parse.
     *
     * @param edge      the pixels the picture is shown at (the ESP32's 466)
     * @param formats   the copies this client can decode, most wanted first (the ESP32: only "webp")
     * @param darkFirst the avatar on black first (the ESP32 without its white matte), else the light one first
     */
    public static AvatarIdentity parse(byte[] json, int edge, String[] formats, boolean darkFirst, int maxJson,
                                       int maxNodes) {
        if (!jsonOk(json, maxJson, maxNodes)) return invalid();
        Object parsed;
        try {
            parsed = Json.parse(json);
        } catch (RuntimeException e) {
            return invalid();
        }
        Map<String, Object> root = Json.asObject(parsed);
        if (root == null || !Boolean.TRUE.equals(root.get("ok"))) return invalid();
        Map<String, Object> result = Json.asObject(root.get("result"));
        if (result == null) return invalid();
        Object updated = result.get("updated_ms");
        if (result.containsKey("updated_ms") && updated != null && !(updated instanceof Long)
            && !(updated instanceof Double)) {
            return invalid();
        }
        if (result.containsKey("updated_ms") && updated == null) return invalid();   // cJSON_IsNumber(null) is false
        String name = result.get("name") instanceof String ? ((String) result.get("name")).trim() : "";
        Object avatarValue = result.get("avatar");
        Map<String, Object> avatar = Json.asObject(avatarValue);
        Map<String, String> none = Collections.<String, String>emptyMap();
        // No avatar, or no still yet: it can be still being made.
        if (avatarValue == null) return new AvatarIdentity(ABSENT, "", "", "", "", name, none);
        if (avatar == null) return invalid();
        Object imageValue = avatar.get("image");
        if (imageValue == null) return new AvatarIdentity(ABSENT, "", "", "", "", name, none);
        Map<String, Object> image = Json.asObject(imageValue);
        if (image == null) return invalid();
        String first = darkFirst ? "dark" : "light";
        String then = darkFirst ? "light" : "dark";
        String url = pick(image, first, then);
        if (url == null) return invalid();

        String path = url;
        String format = "";
        Map<String, Object> renditions = Json.asObject(avatar.get("still_renditions"));
        if (renditions != null) {
            List<Object> sizes = Json.asList(renditions.get("sizes"));
            List<Object> listed = Json.asList(renditions.get("formats"));
            if (sizes != null && listed != null) {
                int size = renditionSize(sizes, edge);
                String chosen = null;
                for (String want : formats) {
                    if (chosen == null && listed.contains(want)) chosen = want;
                }
                if (size != 0 && chosen != null) {
                    String copy = url + "&size=" + size + "&format=" + chosen;
                    if (copy.length() <= MAX_URL) {
                        path = copy;
                        format = chosen;
                    }
                }
            }
        }

        // Each clip is {"light": URL, "dark": URL}; one that isn't is left out (the ESP32 refuses the whole export).
        Map<String, String> clips = new LinkedHashMap<String, String>();
        Map<String, Object> variants = Json.asObject(avatar.get("video_variants"));
        if (variants != null) {
            for (String clip : CLIP_NAMES) {
                Map<String, Object> urls = Json.asObject(variants.get(clip));
                String clipUrl = urls == null ? null : pick(urls, first, then);
                if (clipUrl != null) clips.put(clip, clipUrl);
            }
        }
        return new AvatarIdentity(AVAILABLE, path, url, format, revisionOf(updated), name,
            Collections.unmodifiableMap(clips));
    }

    /** For tests and logs: never the URL's query (it names the asset), only what was decided. */
    @Override
    public String toString() {
        return "AvatarIdentity{state=" + state + ", copy=" + renditionFormat + ", revision=" + revision
            + ", clips=" + clips.keySet() + "}";
    }

    static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
