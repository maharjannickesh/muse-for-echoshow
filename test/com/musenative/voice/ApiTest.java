package com.musenative.voice;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** VM selection against the SDK's shared vectors (protocols/test-vectors/vm-select-v1.json), lookup parsing, JSON. */
public final class ApiTest {
    static int checks = 0;

    static void eq(String name, Object want, Object got) {
        checks++;
        if (want == null ? got != null : !want.equals(got)) {
            throw new AssertionError(name + "\n want " + want + "\n got  " + got);
        }
    }

    static void bad(String json) {
        checks++;
        try {
            Json.parse(json.getBytes(StandardCharsets.ISO_8859_1));
        } catch (Json.ParseException e) {
            return;
        }
        throw new AssertionError("accepted invalid JSON: " + json);
    }

    public static void main(String[] args) throws Exception {
        File file = new File(args.length > 0 ? args[0] : "test/vectors/vm-select-v1.json");
        Map<String, Object> root = Json.asObject(Json.parse(Files.readAllBytes(file.toPath())));
        int cases = 0;
        for (Object o : Json.asList(root.get("cases"))) {
            Map<String, Object> c = Json.asObject(o);
            List<MuseApi.Vm> vms = new ArrayList<MuseApi.Vm>();
            for (Object v : Json.asList(c.get("vms"))) {
                Map<String, Object> m = Json.asObject(v);
                MuseApi.Vm vm = new MuseApi.Vm();
                vm.vmId = (String) m.get("vm_id");
                vm.vmName = (String) m.get("vm_name");
                vm.vmUrl = (String) m.get("vm_url");
                vm.isDefault = Boolean.TRUE.equals(m.get("is_default"));
                vms.add(vm);
            }
            Object preferred = c.get("preferred");
            MuseApi.Vm chosen = MuseApi.selectVm(vms, preferred instanceof String ? (String) preferred : null);
            Map<String, Object> expect = Json.asObject(c.get("expect"));
            if (expect == null) {
                eq(c.get("name") + ": none", null, chosen);
            } else {
                eq(c.get("name") + ": name", expect.get("vm_name"), chosen == null ? null : chosen.vmName);
                eq(c.get("name") + ": session id", expect.get("session_id"),
                    chosen == null || MuseApi.vmSessionId(chosen).isEmpty() ? null : MuseApi.vmSessionId(chosen));
            }
            cases++;
        }

        List<MuseApi.Vm> vms = MuseApi.parseVms(Json.parse("{\"vm_list\":[\"x\",{\"vm_url\":\"wss://a.b/\"},"
            + "{\"vm_ws_url\":\"wss://ws.example/\",\"vm_url\":\"wss://other.example/\",\"vm_auth_token\":\"t\",\"default\":true},"
            + "{\"vm_url\":\"wss://u.example/\",\"vm_auth_token\":\"t2\",\"vm_name\":\"N\",\"vm_id\":\"id-2\"}]}"));
        eq("entries without a URL or token are skipped", 2, vms.size());
        eq("vm_ws_url wins", "wss://ws.example/", vms.get(0).vmUrl);
        eq("default flag", true, vms.get(0).isDefault);
        eq("vm id", "id-2", vms.get(1).vmId);
        eq("not an object", null, MuseApi.parseVms(Json.parse("[]")));
        eq("missing vm_list", null, MuseApi.parseVms(Json.parse("{}")));
        eq("backend error", null, MuseApi.parseVms(Json.parse("{\"backend_error_code\":7,\"vm_list\":[]}")));
        eq("api root default", "https://api.muse.ai", MuseApi.apiRoot(null));
        eq("api root allowed", "https://hatch-api.meta.ai", MuseApi.apiRoot("https://hatch-api.meta.ai"));
        eq("api root not allowed", "https://api.muse.ai", MuseApi.apiRoot("https://api.muse.ai.evil.example"));
        eq("noise host default", "hatch.metaaivm.com", MuseApi.noiseHost(""));
        eq("noise host not allowed", "hatch.metaaivm.com", MuseApi.noiseHost("x.metaaivm.com"));

        eq("identifier ok", "abc", ReplyGate.identifier("abc"));
        eq("identifier empty", null, ReplyGate.identifier(""));
        eq("identifier non-string", null, ReplyGate.identifier(Long.valueOf(5)));
        eq("identifier nul", null, ReplyGate.identifier("a\0b"));
        eq("identifier lone surrogate", null, ReplyGate.identifier("a\ud800"));
        StringBuilder s128 = new StringBuilder();
        for (int i = 0; i < 32; i++) s128.append("\ud83d\ude00");   // 32 * 4 UTF-8 bytes
        eq("identifier 128 bytes", s128.toString(), ReplyGate.identifier(s128.toString()));
        eq("identifier 129 bytes", null, ReplyGate.identifier(s128 + "x"));

        eq("numbers", "[1,-2,3.5,1.0E10,true,null]", Json.compact(Json.parse(" [1, -2, 3.5, 1e10, true, null] ")));
        eq("escapes", "a\"\\/\b\f\n\r\t\u2603\ud83d\ude00", Json.parse("\"a\\\"\\\\\\/\\b\\f\\n\\r\\t\\u2603\\ud83d\\ude00\""));
        eq("duplicate key: last wins", Long.valueOf(2), Json.asObject(Json.parse("{\"a\":1,\"a\":2}")).get("a"));
        for (String invalid : new String[] {"", "{", "[1,]", "{\"a\"}", "{'a':1}", "01", "1.", "\"\t\"", "\"\\x\"", "tru",
            "[1] x", "{\"a\":1,}", "\"abc", "\u00ff\u00fe", "nul", "-"}) {
            bad(invalid);
        }
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 5000; i++) deep.append('[');
        bad(deep.toString());
        eq("blank NDJSON line", null, VoiceCall.parseRecord(" \r\n".getBytes(StandardCharsets.UTF_8)));
        try {
            VoiceCall.parseRecord("[1]\n".getBytes(StandardCharsets.UTF_8));
            throw new AssertionError("array record accepted");
        } catch (Fault f) {
            eq("non-object record", "NDJSON record must be an object", f.getMessage());
        }
        try {
            VoiceCall.parseRecord(new byte[] {'{', '"', (byte) 0xff, '"', ':', '1', '}', '\n'});
            throw new AssertionError("invalid UTF-8 accepted");
        } catch (Fault f) {
            eq("invalid UTF-8 record", "invalid NDJSON record", f.getMessage());
        }
        System.out.println("ApiTest OK (" + checks + " checks; " + cases + " shared vm-select cases)");
    }
}
