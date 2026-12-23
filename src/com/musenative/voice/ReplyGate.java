package com.musenative.voice;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provider-audio fencing after a local or server-side interruption.
 * Line-for-line port of linux/src/musegadget/voice_gate.py (see its module
 * docstring for the rules).
 */
final class ReplyGate {
    static final int MAX_IDS = 128;
    static final int STALE = 0, WAITING = 1, PLAYING = 2, CONTINUING = 3;
    static final int DROP = 0, HOLD = 1, PLAY = 2;

    final Map<String, Integer> ids = new LinkedHashMap<String, Integer>();
    final Set<String> items = new HashSet<String>();
    boolean fenced;
    String item;
    boolean confirmed, blocked, turnFresh;
    boolean flushPlaying, flushWaiting;
    String openResponse;
    boolean wordsFenced;
    List<String> wordsIds = new ArrayList<String>();   // providers first heard since the latest response.created

    /** voice_gate.identifier: a non-empty string without NUL, valid Unicode, at most 128 UTF-8 bytes; else null. */
    static String identifier(Object value) {
        if (!(value instanceof String)) return null;
        String s = (String) value;
        if (s.isEmpty() || s.indexOf('\0') >= 0) return null;
        int bytes = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                bytes += 1;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c)) {
                if (i + 1 >= s.length() || !Character.isLowSurrogate(s.charAt(i + 1))) return null;
                bytes += 4;
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return null;
            } else {
                bytes += 3;
            }
        }
        return bytes <= 128 ? s : null;
    }

    static String providerId(Map<String, Object> event) {
        if (!"continuous_audio_video.delta".equals(event.get("type"))) return null;
        return identifier(event.get("response_id"));
    }

    void interrupt(String newItem) {
        fenced = wordsFenced = true;
        for (Map.Entry<String, Integer> e : ids.entrySet()) e.setValue(STALE);
        item = newItem;
        confirmed = blocked = turnFresh = false;
        openResponse = null;
        flushPlaying = flushWaiting = true;
    }

    private void replace(int a, int b, int target) {
        for (Map.Entry<String, Integer> e : ids.entrySet()) {
            int state = e.getValue();
            if (state == a || state == b) e.setValue(target);
        }
    }

    private boolean has(int a, int b) {
        for (int state : ids.values()) {
            if (state == a || state == b) return true;
        }
        return false;
    }

    boolean waiting() {
        return has(WAITING, WAITING);
    }

    boolean playing() {
        return has(PLAYING, CONTINUING);
    }

    boolean holding() {
        return fenced && item != null && !item.isEmpty() && !blocked && !confirmed;
    }

    /** {playing, waiting} flush flags, cleared by the call. */
    boolean[] takeFlush() {
        boolean[] flags = {flushPlaying, flushWaiting};
        flushPlaying = flushWaiting = false;
        return flags;
    }

    void event(Map<String, Object> event) {
        Object kind = event.get("type");
        if ("input_audio_buffer.speech_started".equals(kind)) {
            String newItem = identifier(event.get("item_id"));
            if (newItem != null) {
                if (items.contains(newItem)) return;   // a delayed/repeated speech start cannot select an older caller
                if (items.size() == MAX_IDS) throw Fault.value("too many caller input identities");
                items.add(newItem);
            }
            interrupt(newItem);
        } else if ("hatch.voice.turn_started".equals(kind)) {
            String turnItem = identifier(event.get("item_id"));
            if (item == null || item.isEmpty() || turnItem == null
                || identifier(event.get("submission_message_id")) == null) {
                return;
            }
            if (!turnItem.equals(item)) {
                flushWaiting |= waiting();
                flushPlaying |= has(CONTINUING, CONTINUING);
                replace(WAITING, CONTINUING, STALE);
                blocked = true;
                turnFresh = false;
                return;
            }
            boolean hadReply = waiting() || playing();
            replace(WAITING, CONTINUING, PLAYING);
            confirmed = true;
            blocked = false;
            turnFresh = !hadReply;
        } else if ("hatch.voice.input_suppressed".equals(kind)) {
            if (item != null && !item.isEmpty() && item.equals(identifier(event.get("item_id")))) interrupt(null);
        } else if ("response.created".equals(kind) || "response.done".equals(kind)
            || "response.completed".equals(kind)) {
            if ("response.created".equals(kind)) {
                wordsFenced = false;
                wordsIds = new ArrayList<String>();
            }
            Map<String, Object> response = Json.asObject(event.get("response"));
            String responseId = response == null ? null : identifier(response.get("id"));
            if (responseId != null) {
                if ("response.created".equals(kind)) {
                    openResponse = responseId;
                } else if (responseId.equals(openResponse)) {
                    openResponse = null;
                }
            }
        }
    }

    int words() {
        if (wordsFenced) return DROP;
        if (!wordsIds.isEmpty()) {
            // Words go with the response's own audio. A dropped provider first heard in it too,
            // such as a late foreign turn's reply, doesn't silence one still playing.
            boolean playing = false, waiting = false;
            for (String id : wordsIds) {
                int state = ids.get(id);
                if (state == PLAYING || state == CONTINUING) playing = true;
                if (state == WAITING) waiting = true;
            }
            if (playing) return PLAY;
            return waiting ? HOLD : DROP;
        }
        if (fenced && (item == null || item.isEmpty() || blocked)) return DROP;
        return holding() ? HOLD : PLAY;
    }

    int audio(Map<String, Object> event) {
        String responseId = providerId(event);
        if (responseId == null) return fenced ? DROP : PLAY;
        Integer known = ids.get(responseId);
        if (known != null) return known == WAITING ? HOLD : known == STALE ? DROP : PLAY;
        if (ids.size() == MAX_IDS) throw Fault.value("too many provider response identities");
        int state;
        if (!fenced) {
            state = PLAYING;
        } else if (item == null || item.isEmpty() || blocked) {
            state = STALE;
        } else if (confirmed) {
            flushPlaying |= playing();
            replace(PLAYING, CONTINUING, STALE);
            state = turnFresh ? PLAYING : CONTINUING;
            turnFresh = false;
        } else {
            flushWaiting |= waiting();
            replace(WAITING, WAITING, STALE);
            state = WAITING;
        }
        ids.put(responseId, state);
        wordsIds.add(responseId);
        return state == WAITING ? HOLD : state == STALE ? DROP : PLAY;
    }
}
