#!/usr/bin/env python3
"""Regenerates test/vectors/*.json by running the Muse Gadget SDK's own Python
modules (noise handshake/framing/envelope/transport, voice gate, voice call)
with fixed keys and scripted inputs.

    python3 -I test/gen_vectors.py /path/to/muse-gadget-sdk/repo

The `cryptography` package is not needed: test/pyshim provides the three
primitives the SDK imports. Nothing is installed and nothing touches the network.
The committed vectors are what the Java tests read; this script is only needed
to regenerate them.
"""
import asyncio
import base64
import hashlib
import json
import random
import struct
import sys
from pathlib import Path

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
REPO = Path(sys.argv[1]).resolve()
sys.path.insert(0, str(HERE / "pyshim"))
sys.path.insert(0, str(REPO / "linux" / "src"))

from cryptography.hazmat.primitives.asymmetric import x25519  # noqa: E402  (the shim)
from musegadget.noise import (  # noqa: E402
    ApplicationRequest, ApplicationResponse, BodyChunk, Header, NoiseTransport, NoiseTransportFrame,
    NoiseXXInitiator, NoiseXXResponder, Reset, ResetCode, ServiceFrame, ServiceRequest, ServiceType,
    encode_noise_frames, encode_service_frame, encode_service_request,
)
from musegadget.noise import framing, noise_xx  # noqa: E402
from musegadget.noise.framing import encode_noise_frame  # noqa: E402
from musegadget.noise.transport import encode_response_envelope  # noqa: E402

OUT = HERE / "vectors"
rng = random.Random(20261218)


def rb(n):
    return bytes(rng.getrandbits(8) for _ in range(n))


class FixedKeys:
    """Replaces noise_xx._generate_x25519_key_pair with a queue of fixed private keys."""

    def __init__(self):
        self.queue = []

    def __call__(self):
        private = x25519.X25519PrivateKey.from_private_bytes(self.queue.pop(0))
        return noise_xx._X25519KeyPair(private_key=private, public_key_bytes=private.public_key().public_bytes())


def describe(frame):
    v = frame.value
    d = {"stream_id": frame.stream_id, "kind": frame.kind}
    if frame.kind == "request":
        d.update(verb=v.verb, path=v.path, headers=[[h.key, h.value] for h in v.headers], body=v.body.hex(),
                 end_body=v.end_body)
    elif frame.kind == "response":
        d.update(status=v.status, headers=[[h.key, h.value] for h in v.headers], body=v.body.hex(),
                 end_body=v.end_body)
    elif frame.kind == "body_chunk":
        d.update(body=v.data.hex(), end_body=v.end_body)
    elif frame.kind == "reset":
        d.update(code=int(v.code), reason=v.reason)
    return d


def noise_vectors():
    keys = FixedKeys()
    noise_xx._generate_x25519_key_pair = keys
    chunk_ids = []
    framing._random_int64 = lambda: chunk_ids.pop(0)
    handshakes = []
    for case in range(4):
        i_e, i_s, r_e, r_s = rb(32), rb(32), rb(32), rb(32)
        r_payload = [b"", b"hello", rb(300), b""][case]
        initiator, responder = NoiseXXInitiator(), NoiseXXResponder(r_payload)
        initiator.initialize()
        responder.initialize()
        keys.queue = [i_e]
        msg1 = initiator.write_message1()
        keys.queue = [r_e, r_s]
        msg2 = responder.read_message1_and_write_message2(msg1)
        payload = initiator.read_message2(msg2)
        assert payload == r_payload
        keys.queue = [i_s]
        msg3 = initiator.write_message3()
        responder.read_message3(msg3)
        assert initiator.handshake_hash() == responder.handshake_hash()
        hs_hash = initiator.handshake_hash()
        send, recv = initiator.split()
        r_send, r_recv = responder.split()
        transport = NoiseTransport(send, recv)
        headers = [Header("Content-Type", "application/x-ndjson; charset=utf-8"), Header("x-empty", ""),
                   Header("", "novalue"), Header("ünï", "cödé ☃")]
        client_ops = []

        def client(op, **kw):
            cid = rng.choice([0, 1, -1, rng.getrandbits(63), -rng.getrandbits(63), (1 << 63) - 1, -(1 << 63)])
            chunk_ids.append(cid)
            rec = dict(kw, op=op, chunk_id=cid)
            if op == "http":
                enc = transport.encrypt_http_request(kw["method"], kw["path"], bytes.fromhex(kw["body"]),
                                                     ServiceType(kw["service"]),
                                                     [Header(*h) for h in kw["headers"]])
                rec["stream_id"], frames = enc.stream_id, enc.frames
            elif op == "stream":
                enc = transport.start_stream_request(kw["method"], kw["path"], ServiceType(kw["service"]),
                                                     [Header(*h) for h in kw["headers"]])
                rec["stream_id"], frames = enc.stream_id, enc.frames
            elif op == "chunk":
                frames = transport.encrypt_body_chunk(kw["stream_id"], bytes.fromhex(kw["body"]),
                                                      ServiceType(kw["service"]), kw["end_body"])
            else:
                frames = transport.encrypt_reset(kw["stream_id"], ServiceType(kw["service"]), kw["reason"],
                                                 ResetCode(kw["code"]))
            rec["frames"] = [f.hex() for f in frames]
            # The fake VM must be able to read them back.
            decoder = framing.NoiseFrameDecoder()
            for f in frames:
                decoder.decode(r_recv.decrypt_with_ad(b"", f))
            client_ops.append(rec)

        hl = [[h.key, h.value] for h in headers]
        client("stream", method="POST", path="/voice/realtime?call_id=00000000-0000-4000-8000-000000000001",
               service=0, headers=hl[:1])
        client("chunk", stream_id=1, body=b'{"type":"hatch.voice.call.start"}\n'.hex(), service=0, end_body=False)
        client("http", method="POST", path="/voice/end-call", body=b'{"call_id": "x"}'.hex(), service=0,
               headers=[["Content-Type", "application/json"]])
        client("http", method="GET", path="/api/gadget/me", body="", service=6, headers=hl)
        client("chunk", stream_id=1, body=rb(1920).hex(), service=0, end_body=False)
        client("chunk", stream_id=1, body="", service=0, end_body=True)
        client("reset", stream_id=1, service=0, reason="client closed stream", code=1)
        client("reset", stream_id=7, service=3, reason="", code=0)
        if case == 0:
            client("http", method="POST", path="/big", body=rb(70000).hex(), service=2, headers=[])
            client("chunk", stream_id=1, body=rb(65489 * 2).hex(), service=1, end_body=False)
        client("http", method="", path="", body="", service=0, headers=[])

        server_ops = []

        def server(frame, cid):
            chunks = encode_noise_frames(encode_response_envelope(frame), cid)
            server_ops.append({"frame": describe(frame), "chunk_id": cid,
                               "cipher": [r_send.encrypt_with_ad(b"", c).hex() for c in chunks]})

        server(ServiceFrame.response(1, ApplicationResponse(status=200)), 5)
        server(ServiceFrame.response(2, ApplicationResponse(
            status=404, headers=[Header("a", "b"), Header("Content-Type", "application/json")],
            body=b'{"ok":false}', end_body=True)), -9)
        server(ServiceFrame.body_chunk(1, BodyChunk(data=b'{"type":"hatch.voice.session"}\n')), 0)
        server(ServiceFrame.body_chunk(1, BodyChunk(data=b"", end_body=True)), 123456789012345)
        server(ServiceFrame.reset(3, Reset(code=ResetCode.SERVICE_UNAVAILABLE, reason="gone ☃")), 77)
        server(ServiceFrame.reset(-4, Reset()), 78)
        server(ServiceFrame.response(9, ApplicationResponse(status=-1, end_body=True)), 79)
        if case == 0:
            server(ServiceFrame.body_chunk(1, BodyChunk(data=rb(150000))), -(1 << 63))
        handshakes.append({
            "i_e": i_e.hex(), "i_s": i_s.hex(), "r_e": r_e.hex(), "r_s": r_s.hex(), "r_payload": r_payload.hex(),
            "msg1": msg1.hex(), "msg2": msg2.hex(), "msg3": msg3.hex(), "hash": hs_hash.hex(),
            "client_ops": client_ops, "server_ops": server_ops,
        })

    frames = []
    for cid, index, total, payload in [
        (0, 0, 1, b""), (0, 0, 0, b""), (1, 0, 1, b"x"), (-1, 3, 4, rb(40)), ((1 << 63) - 1, 255, 256, rb(5)),
        (-(1 << 63), 0, 1, rb(200)), (300, 1, 2, b""), (5, 0xFFFFFFFF, 0xFFFFFFFF, b"z"),
    ]:
        frames.append({"chunk_id": cid, "chunk_index": index, "total_chunks": total, "payload": payload.hex(),
                       "encoded": encode_noise_frame(NoiseTransportFrame(cid, index, total, payload)).hex()})

    service_frames = []
    samples = [
        ServiceFrame(), ServiceFrame(stream_id=5),
        ServiceFrame.request(1, ApplicationRequest("POST", "/p?q=1", [Header("k", "v"), Header("", "")], b"body", True)),
        ServiceFrame.request(0, ApplicationRequest()),
        ServiceFrame.request(-2, ApplicationRequest("GET", "/ünï", [], b"", False)),
        ServiceFrame.response(3, ApplicationResponse(200, [Header("h", "ü")], b"\x00\x01", False)),
        ServiceFrame.response(3, ApplicationResponse(0, [], b"", True)),
        ServiceFrame.response((1 << 63) - 1, ApplicationResponse(-2147483648, [], b"", False)),
        ServiceFrame.response(4, ApplicationResponse(2147483647, [], b"", False)),
        ServiceFrame.body_chunk(8, BodyChunk(rb(33), False)), ServiceFrame.body_chunk(8, BodyChunk(b"", True)),
        ServiceFrame.body_chunk(-(1 << 63), BodyChunk()),
        ServiceFrame.reset(2, Reset(ResetCode.CANCELLED, "request ended")),
        ServiceFrame.reset(2, Reset(ResetCode.CODE_UNSPECIFIED, "")),
        ServiceFrame.reset(2, Reset(ResetCode.SERVICE_UNAVAILABLE, "x" * 300)),
    ]
    for index, frame in enumerate(samples):
        service = [0, 1, 2, 3, 6][index % 5]
        encoded = encode_service_frame(frame)
        service_frames.append({
            "frame": describe(frame), "encoded": encoded.hex(), "service": service,
            "request_envelope": encode_service_request(ServiceRequest(ServiceType(service), encoded)).hex(),
            "response_envelope": encode_response_envelope(frame).hex(),
        })
    return {"handshakes": handshakes, "frames": frames, "service_frames": service_frames}


def write(name, data):
    OUT.mkdir(exist_ok=True)
    path = OUT / name
    path.write_text(json.dumps(data, ensure_ascii=True, separators=(",", ":")) + "\n")
    print(f"wrote {path} ({path.stat().st_size} bytes)")



# --------------------------------------------------------------------------- voice

def snapshot(call, log, flushes):
    """One line describing the call's state; VoiceCall.debugSnapshot() in Java builds the same."""
    gate = call._reply_gate

    def s(v):
        return "~" if v is None else str(v)

    def b(v):
        return "1" if v else "0"

    waiting_items = []
    for held in call._waiting:
        if isinstance(held, tuple):
            waiting_items.append("a:%s:%d" % (s(held[1]), len(held[0])))
        else:
            kind = "D" if type(held.event).__name__ == "TranscriptDone" else "d"
            waiting_items.append("%s:%s:%s:%s" % (kind, s(held.event.response_id), held.event.text,
                                                 "+".join(held.providers)))
    parts = [
        "ready=" + b(call.ready.is_set()), "held=" + b(call.held), "epoch=%d" % call._mic_epoch,
        "sid=" + s(call.session_id), "tid=" + s(call.thread_id), "adv=%d" % call.advisory_error_count,
        "active=" + ",".join("%s:%s" % kv for kv in call._active_turns.items()),
        "settled=" + ",".join("%s:%s" % kv for kv in call._settled_turns.items()),
        "working=" + b(call._working),
        "pb=%d:%d:%d" % (len(call._playback), call._playback_bytes, call._audible_frames),
        "pbids=" + ",".join("%s%s%d" % (s(rid), "!" if audible else ".", len(pcm))
                            for pcm, audible, rid in call._playback),
        "wait=%d:%d:%d:%s" % (len(call._waiting), call._waiting_bytes, call._waiting_text_bytes,
                              b(call._waiting_audio)),
        "waiting=" + ",".join(waiting_items),
        "recv=" + b(call._received_audio),
        "gate=%s,%s,%s,%s,%s,%s,%s" % (b(gate.fenced), s(gate.item), b(gate.confirmed), b(gate.blocked),
                                      b(gate.turn_fresh), s(gate.open_response), b(gate.words_fenced)),
        "ids=" + ",".join("%s:%d" % kv for kv in gate.ids.items()),
        "wids=" + ",".join(gate.words_ids),
        "flushes=%d" % flushes[0],
        "events=%d" % len(log),
        "evhash=" + hashlib.sha256("\n".join(log).encode("utf-8")).hexdigest()[:16],
    ]
    return "|".join(parts)


def b64(data):
    return base64.b64encode(data).decode("ascii")


def make_events(r, thread_id=None):
    turn_items = {}
    items = ["i1", "i2", "i3", "i4"]
    subs = ["m1", "m2", "m3", "m4", "m5"]
    providers = ["p1", "p2", "p3", "p4", "p5"]
    responses = ["r1", "r2", "r3", "r4"]

    def pcm():
        samples = r.choice([1, 50, 240, 480, 960, 961, 1100])
        kind = r.random()
        if kind < 0.2:
            return bytes(samples * 2)
        if kind < 0.35:
            return struct.pack("<%dh" % samples, *[r.randint(-200, 200) for _ in range(samples)])
        return struct.pack("<%dh" % samples, *[r.randint(-20000, 20000) for _ in range(samples)])

    def session():
        e = {"type": "hatch.voice.session", "call_id": "call-fixed", "session_id": "sess-1"}
        roll = r.random()
        if roll < (0.94 if thread_id else 0.5):
            e["thread_id"] = "thread-1"
        elif roll < 0.96:
            e["thread_id"] = "thread-2"
        elif roll < 0.97:
            e["thread_id"] = " "
        elif roll < 0.98:
            e["thread_id"] = 5
        if r.random() < 0.02:
            e["call_id"] = "other"
        if r.random() < 0.02:
            e["session_id"] = r.choice(["", "  ", None, 7])
        return e

    def one():
        roll = r.random()
        if roll < 0.10:
            e = {"type": "input_audio_buffer.speech_started"}
            if r.random() < 0.9:
                e["item_id"] = r.choice(items * 3 + [7, "", "bad\0id", "x" * 129])
            return e
        if roll < 0.22:
            sub = r.choice(subs)
            # A submission keeps its item, as a real VM's replay does; rarely it conflicts.
            item = turn_items.setdefault(sub, r.choice(items))
            e = {"type": "hatch.voice.turn_started", "submission_message_id": sub,
                 "item_id": item if r.random() < 0.995 else r.choice(items)}
            if r.random() < 0.005:
                del e[r.choice(["submission_message_id", "item_id"])]
            return e
        if roll < 0.30:
            e = {"type": "hatch.voice.turn_settled"}
            if r.random() < 0.9:
                e["response_message_id"] = r.choice(subs)
            if r.random() < 0.85:
                e["async_handoffs_pending"] = r.choice([0, 0, 0, 1, 2, True, False, "1", 1.0, -1, None])
            return e
        if roll < 0.33:
            return {"type": "hatch.voice.input_suppressed", "item_id": r.choice(items + [None])}
        if roll < 0.43:
            response = {"id": r.choice(responses + [None, 3])}
            if r.random() < 0.4:
                response["submission_message_id"] = r.choice(subs)
            return {"type": "response.created", "response": response if r.random() < 0.95 else "nope"}
        if roll < 0.50:
            response = {"id": r.choice(responses), "status": r.choice(["completed", "cancelled", None, 5])}
            return {"type": r.choice(["response.done", "response.completed"]),
                    "response": response if r.random() < 0.95 else None}
        if roll < 0.58:
            return {"type": "response.output_audio_transcript.delta",
                    "delta": r.choice(["Hello", " there", "", "caf\u00e9 \u2603", "\U0001f600", 5, None, "a" * 50])}
        if roll < 0.62:
            return {"type": "response.output_audio_transcript.done",
                    "transcript": r.choice(["Hello there", "", None, "done \u2603"])}
        if roll < 0.86:
            audio = {"audio_frames": b64(pcm())}
            fmt = r.random()
            if fmt < 0.3:
                audio["format"] = {"type": "audio/pcm", "rate": 24000}
            elif fmt < 0.4:
                audio["format"] = {"type": "", "rate": 24000.0}
            elif fmt < 0.45:
                audio["format"] = {"rate": 24000}
            elif fmt < 0.453:
                audio["format"] = r.choice([{"type": "audio/opus", "rate": 24000}, {"type": "audio/pcm", "rate": 16000},
                                            {"type": None, "rate": 24000}, "pcm", {"type": "audio/pcm"}])
            if r.random() < 0.2:
                audio["num_channels"] = r.choice([1.0, True, 1, 1, 2, None]) if r.random() < 0.05 else 1
            e = {"type": "continuous_audio_video.delta", "audio_delta": audio}
            if r.random() < 0.85:
                e["response_id"] = r.choice(providers)
            if r.random() < 0.006:
                e["audio_delta"] = r.choice([None, "x", {"audio_frames": 5}, {"audio_frames": "!!!!"},
                                             {"audio_frames": "QUJD"}, {"audio_frames": "QUI"},
                                             {"audio_frames": "QUJDRA=="}, {"audio_frames": ""}, {}])
            return e
        if roll < 0.89:
            return {"type": r.choice(["response.output_audio.delta", "response.audio.delta"]),
                    "delta": b64(pcm()) if r.random() < 0.97 else r.choice([None, "QQ==", "=AAA"])}
        if roll < 0.92:
            return {"type": "hatch.voice.switch_input_hold",
                    "held": r.choice([True, False]) if r.random() < 0.99 else r.choice([1, None, "true"])}
        if roll < 0.935:
            return {"type": "error", "error": {"code": r.choice(["rate_limited", "server_error", None])}
                    if r.random() < 0.95 else r.choice([None, "boom", {"code": "session_dead"}])}
        if roll < 0.95:
            item = {"type": r.choice(["session_control", "session_control", "message"]),
                    "call_id": r.choice(["ctl-1", "", 5, "c" * 129, "ctl-2"]),
                    "name": r.choice(["stop", " Stop ", "pause", "pause", "resume", None, 5])}
            if r.random() < 0.3:
                del item["name"]
            return {"type": "conversation.item.added", "item": item if r.random() < 0.9 else "x"}
        if roll < 0.99:
            return r.choice([{"type": "session.created", "session": {"id": "synthetic"}},
                             {"type": "future.synthetic.event", "extra": {"ignored": True}},
                             {"type": "hatch.voice.turn_settled"}])
        if roll < 0.992:
            return session()
        if roll < 0.999:
            return {"type": "future.synthetic.event"}
        return r.choice([{"no_type": 1}, {"type": 5}, {"type": None}])

    events = []
    if r.random() < 0.93:
        if r.random() < 0.15:
            # Zero keepalives (and sometimes real audio) before readiness.
            events.append({"type": "continuous_audio_video.delta", "response_id": "p1",
                           "audio_delta": {"audio_frames": b64(bytes(1920) if r.random() < 0.8 else b"\1\2" * 100)}})
        events.append(session())
    for _ in range(r.randint(5, 120)):
        events.append(one())
    return events


def run_voice_case(voice_call, events, observed, thread_id, half_duplex):
    log, flushes, steps = [], [0], []

    def on_event(event):
        name = type(event).__name__

        def s(v):
            return "~" if v is None else str(v)

        if name == "ResponseStarted":
            log.append("started:" + s(event.response_id))
        elif name == "TranscriptDelta":
            log.append("delta:%s:%s" % (s(event.response_id), event.text))
        elif name == "TranscriptDone":
            log.append("done:%s:%s" % (s(event.response_id), event.text))
        elif name == "ResponseDone":
            log.append("rdone:%s:%s" % (s(event.response_id), s(event.status)))
        elif name == "AudioChunk":
            log.append("audio:%s:%d:%d:%s" % (s(event.response_id), event.offset, len(event.pcm),
                                             hashlib.sha256(event.pcm).hexdigest()[:8]))
        elif name == "Working":
            log.append("working:%d" % event.working)
        elif name == "InputSuppressed":
            log.append("suppressed")
        elif name == "PlaybackFlushed":
            log.append("flushed:" + ",".join(s(i) for i in event.response_ids))
        else:
            raise AssertionError(name)

    class Output:
        def write(self, pcm):
            return None

        def flush(self):
            flushes[0] += 1
            return None

    async def scenario():
        call = voice_call.VoiceCall(None, device_id="gadget-abcdef", thread_id=thread_id, half_duplex=half_duplex,
                                    on_event=on_event if observed else None)
        call.call_id = "call-fixed"
        call._output = Output()

        class Stream:
            def __init__(self):
                self.index = 0

            def __aiter__(self):
                return self

            async def __anext__(self):
                if self.index:
                    steps.append(snapshot(call, log, flushes))
                if self.index >= len(events):
                    raise StopAsyncIteration
                self.index += 1
                return json.dumps(events[self.index - 1], separators=(",", ":")).encode() + b"\n"

        call._stream = Stream()

        async def no_start():
            return None

        async def no_drain():
            call._remote_ended = True

        call._start = no_start
        call._drain_playback = no_drain
        try:
            await call._receive()
            outcome = call.reason
        except Exception as exc:  # noqa: BLE001 - the outcome is the vector
            outcome = "%s: %s" % (type(exc).__name__, exc)
        return outcome, snapshot(call, log, flushes)

    outcome, final = asyncio.run(scenario())
    return {"observed": observed, "thread_id": thread_id, "half_duplex": half_duplex, "events": events,
            "steps": [hashlib.sha256(x.encode("utf-8")).hexdigest()[:12] for x in steps],
            "outcome": outcome, "final": final}


def voice_vectors():
    import logging
    from musegadget import voice_call
    logging.disable(logging.CRITICAL)
    cases = []
    for seed in range(160):
        r = random.Random(7000 + seed)
        thread_id = r.choice([None, None, "thread-1"])
        cases.append(run_voice_case(voice_call, make_events(r, thread_id), observed=seed % 4 != 0,
                                    thread_id=thread_id, half_duplex=seed % 3 != 0))
    # Buffer bounds: five seconds of queued audio, and of audio held for an unconfirmed reply.
    loud = b64(struct.pack("<960h", *([12000, -12000] * 480)))
    ready = {"type": "hatch.voice.session", "call_id": "call-fixed", "session_id": "sess-1"}
    delta = {"type": "continuous_audio_video.delta", "response_id": "p1", "audio_delta": {"audio_frames": loud}}
    speech = {"type": "input_audio_buffer.speech_started", "item_id": "i1"}
    turn = {"type": "hatch.voice.turn_started", "submission_message_id": "m1", "item_id": "i1"}
    cases.append(run_voice_case(voice_call, [ready] + [delta] * 126, True, None, True))
    cases.append(run_voice_case(voice_call, [ready, speech] + [delta] * 126, True, None, True))
    cases.append(run_voice_case(voice_call, [ready, speech] + [delta] * 100 + [turn] + [delta] * 30, True, None, True))
    cases.append(run_voice_case(voice_call, [ready] + [delta] * 100 + [speech] + [delta] * 100 + [turn], False, None,
                                False))
    words = {"type": "response.output_audio_transcript.delta", "delta": "w" * 1000}
    created = {"type": "response.created", "response": {"id": "r1"}}
    cases.append(run_voice_case(voice_call, [ready, speech, created] + [words] * 70, True, None, True))
    outcomes = {}
    for case in cases:
        key = case["outcome"].split(":")[0] if ": " in case["outcome"] else case["outcome"]
        outcomes[case["outcome"]] = outcomes.get(case["outcome"], 0) + 1
    for key in sorted(outcomes):
        print("  %4d  %s" % (outcomes[key], key))
    print("  %d scripted events in %d cases" % (sum(len(c["steps"]) for c in cases), len(cases)))

    # The exact bytes the Python client puts on the wire at call start and end.
    from datetime import datetime, timezone
    wire = []
    for thread_id, screen in [(None, False), ("thread-\u00e9 1", False), (None, True), ("t2", True)]:
        sent = {}

        class Stream:
            async def send_body(self, data, check=None):
                sent.setdefault("lines", []).append(data.decode("utf-8"))

            async def wait_response(self):
                return 200

            async def half_close(self):
                sent["half_closed"] = True

            def __aiter__(self):
                return self

            async def __anext__(self):
                raise StopAsyncIteration

            async def aclose(self):
                return None

        class Session:
            async def stream_request(self, method, path, headers=None):
                sent["start"] = [method, path, [[h.key, h.value] for h in headers]]
                return Stream()

            async def request(self, method, path, body, headers=None, timeout=None):
                sent["end"] = [method, path, [[h.key, h.value] for h in headers], body.decode("utf-8"), timeout]
                return {"ok": True, "status": 200, "response": {"ok": True, "result": {"ok": True}}}

        async def scenario():
            call = voice_call.VoiceCall(Session(), device_id="gadget-abcdef", thread_id=thread_id, screen=screen)
            call.call_id = "0f0e0d0c-0b0a-4908-8706-050403020100"
            call.started_at = datetime(2099, 12, 31, 23, 59, 59, 999000, tzinfo=timezone.utc)

            class Output:
                def write(self, pcm):
                    return None

                def flush(self):
                    return None

            call._output = Output()
            await call._start()
            await call._cleanup()
            assert call.end_call_acknowledged
            sent["append"] = None

        asyncio.run(scenario())
        started_ms = int(datetime(2099, 12, 31, 23, 59, 59, 999000, tzinfo=timezone.utc).timestamp() * 1000)
        wire.append({"thread_id": thread_id, "screen": screen, "call_id": "0f0e0d0c-0b0a-4908-8706-050403020100",
                     "started_at_ms": started_ms, "start": sent["start"], "lines": sent["lines"],
                     "end": sent["end"]})

    append = {"type": "input_audio_buffer.append", "audio": b64(bytes(range(256)) * 7 + bytes(128)),
              "send_timestamp_ms": 1797552000123}
    samples = [append, {}, {"a": []}, {"k": [1, -2, 0, 9007199254740993, True, False, None, "x"]},
               {"s": "quote\" back\\ slash/ nl\n cr\r tab\t bs\b ff\f nul\u0000 del\u007f e\u00e9 snow\u2603 emoji\U0001f600"},
               {"nested": {"a": {"b": [{"c": {}}]}}, "ünï": "cödé"}]
    dumps = [{"compact": json.dumps(x, separators=(",", ":")), "spaced": json.dumps(x)} for x in samples]
    rms = []
    r = random.Random(5)
    for _ in range(40):
        n = r.choice([0, 1, 2, 480, 960])
        amp = r.choice([0, 1, 299, 300, 301, 5000, 32767])
        pcm = struct.pack("<%dh" % n, *[r.randint(-amp, amp) for _ in range(n)]) if n else b""
        rms.append({"pcm": pcm.hex(), "rms": repr(voice_call.pcm_rms(pcm)), "audible": voice_call.pcm_rms(pcm) >= 300})
    slots = []
    for _ in range(40):
        a = [r.uniform(0, 1) for _ in range(3)] + [r.choice([0.04, 0.02])]
        a[1] = a[0] + r.uniform(-0.02, 0.03)
        a[2] = a[1] + r.uniform(0, 0.08)
        slots.append({"args": [repr(x) for x in a], "next": repr(voice_call.next_slot(*a))})
    consts = {name: getattr(voice_call, name) for name in (
        "SAMPLE_RATE", "FRAME_SAMPLES", "FRAME_BYTES", "TRANSPORT_READY_TIMEOUT_S", "READY_TIMEOUT_S",
        "MAX_AUDIO_BYTES", "MAX_PLAYBACK_BYTES", "MAX_HELD_TEXT_BYTES", "MAX_HELD_ITEMS", "MAX_TRACKED_TURNS",
        "MAX_SETTLED_TURNS", "END_CALL_STOP_OFFER")}
    from musegadget import link_client, muse_api, server_hosts, streaming
    consts.update({
        "HANDSHAKE_TIMEOUT_S": link_client.HANDSHAKE_TIMEOUT_S, "PING_INTERVAL_S": link_client.PING_INTERVAL_S,
        "REQUEST_TIMEOUT_S": link_client.REQUEST_TIMEOUT_S, "MAX_RESPONSE_BYTES": link_client.MAX_RESPONSE_BYTES,
        "MAX_BUFFER_BYTES": streaming.MAX_BUFFER_BYTES, "MAX_BUFFER_CHUNKS": streaming.MAX_BUFFER_CHUNKS,
        "MAX_SEND_BYTES": streaming.MAX_SEND_BYTES, "MAX_LINE_BYTES": streaming.MAX_LINE_BYTES,
        "FETCH_TIMEOUT_S": muse_api.FETCH_TIMEOUT_S, "API_BASE": muse_api.API_BASE,
        "NOISE_HOST": server_hosts.NOISE_HOST, "NOISE_PATH": link_client.NOISE_PATH,
    })
    urls = [{"vm_id": v, "app_id": a, "url": link_client.noise_url("h.example", v, a)}
            for v, a in [("vm 1&x", None), ("a-b_c.d!~*'()?&=", None), ("vm-123", "hatch-web"),
                         ("caf\u00e9/\u2603+%", "0042"), ("plain", "9223372036854775807")]]
    return {"cases": cases, "wire": wire, "json": dumps, "rms": rms, "slots": slots, "consts": consts,
            "urls": urls}


PARTS = {"noise": lambda: write("noise.json", noise_vectors()),
         "voice": lambda: write("voice.json", voice_vectors())}


if __name__ == "__main__":
    wanted = sys.argv[2:] or None
    # Later parts are registered below by name; run them in definition order.
    for name, part in list(PARTS.items()):
        if wanted is None or name in wanted:
            part()
