package com.musenative.noise;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Service envelopes carried inside Noise frames. Port of linux/src/musegadget/noise/envelope.py. */
public final class Envelope {
    private Envelope() {}

    // ServiceType
    public static final int SERVICE_DAEMON = 0;
    public static final int SERVICE_SENTINEL = 1;
    public static final int SERVICE_VAULT = 2;
    public static final int SERVICE_AUTHD = 3;
    public static final int SERVICE_GADGET = 6;

    // ResetCode
    public static final int RESET_UNSPECIFIED = 0;
    public static final int RESET_CANCELLED = 1;
    public static final int RESET_TIMEOUT = 2;
    public static final int RESET_PROTOCOL_ERROR = 3;
    public static final int RESET_REFUSED_STREAM = 4;
    public static final int RESET_INTERNAL_ERROR = 5;
    public static final int RESET_SERVICE_UNAVAILABLE = 6;

    public static final int KIND_NONE = 0;
    public static final int KIND_REQUEST = 1;
    public static final int KIND_RESPONSE = 2;
    public static final int KIND_BODY_CHUNK = 3;
    public static final int KIND_RESET = 4;

    private static final byte[] EMPTY = new byte[0];

    public static final class Header {
        public final String key;
        public final String value;

        public Header(String key, String value) {
            this.key = key == null ? "" : key;
            this.value = value == null ? "" : value;
        }
    }

    /**
     * One ServiceFrame. Only the fields of its {@link #kind} are meaningful:
     * request (verb, path, headers, body, endBody), response (status, headers,
     * body, endBody), body chunk (body, endBody), reset (resetCode, reason).
     */
    public static final class ServiceFrame {
        public long streamId;
        public int kind = KIND_NONE;
        public String verb = "";
        public String path = "";
        public List<Header> headers = Collections.emptyList();
        public byte[] body = EMPTY;
        public boolean endBody;
        public int status;
        public int resetCode = RESET_UNSPECIFIED;
        public String reason = "";

        public static ServiceFrame request(long streamId, String verb, String path, List<Header> headers,
                                           byte[] body, boolean endBody) {
            ServiceFrame f = new ServiceFrame();
            f.streamId = streamId;
            f.kind = KIND_REQUEST;
            f.verb = verb;
            f.path = path;
            f.headers = headers == null ? Collections.<Header>emptyList() : headers;
            f.body = body == null ? EMPTY : body;
            f.endBody = endBody;
            return f;
        }

        public static ServiceFrame response(long streamId, int status, List<Header> headers, byte[] body,
                                            boolean endBody) {
            ServiceFrame f = new ServiceFrame();
            f.streamId = streamId;
            f.kind = KIND_RESPONSE;
            f.status = status;
            f.headers = headers == null ? Collections.<Header>emptyList() : headers;
            f.body = body == null ? EMPTY : body;
            f.endBody = endBody;
            return f;
        }

        public static ServiceFrame bodyChunk(long streamId, byte[] data, boolean endBody) {
            ServiceFrame f = new ServiceFrame();
            f.streamId = streamId;
            f.kind = KIND_BODY_CHUNK;
            f.body = data == null ? EMPTY : data;
            f.endBody = endBody;
            return f;
        }

        public static ServiceFrame reset(long streamId, int code, String reason) {
            ServiceFrame f = new ServiceFrame();
            f.streamId = streamId;
            f.kind = KIND_RESET;
            f.resetCode = code;
            f.reason = reason == null ? "" : reason;
            return f;
        }
    }

    static void checkService(long value) {
        if (value != SERVICE_DAEMON && value != SERVICE_SENTINEL && value != SERVICE_VAULT
            && value != SERVICE_AUTHD && value != SERVICE_GADGET) {
            throw new ProtoException("unknown service type");
        }
    }

    static void checkResetCode(long value) {
        if (value < RESET_UNSPECIFIED || value > RESET_SERVICE_UNAVAILABLE) throw new ProtoException("unknown reset code");
    }

    static byte[] encodeHeader(Header h) {
        Proto.Writer w = new Proto.Writer();
        if (!h.key.isEmpty()) w.stringField(1, h.key);
        if (!h.value.isEmpty()) w.stringField(2, h.value);
        return w.toByteArray();
    }

    static Header decodeHeader(byte[] data) {
        String key = "";
        String value = "";
        Proto.Reader r = new Proto.Reader(data);
        while (r.hasMore()) {
            r.readKey();
            if (r.field == 1) {
                r.expect(Proto.WIRE_DELIMITED, "Header.key");
                key = r.readString();
            } else if (r.field == 2) {
                r.expect(Proto.WIRE_DELIMITED, "Header.value");
                value = r.readString();
            } else {
                r.skip();
            }
        }
        return new Header(key, value);
    }

    public static byte[] encodeServiceFrame(ServiceFrame f) {
        Proto.Writer w = new Proto.Writer();
        if (f.streamId != 0) w.int64Field(1, f.streamId);
        Proto.Writer inner = new Proto.Writer();
        switch (f.kind) {
            case KIND_NONE:
                return w.toByteArray();
            case KIND_REQUEST:
                if (!f.verb.isEmpty()) inner.stringField(1, f.verb);
                if (!f.path.isEmpty()) inner.stringField(2, f.path);
                for (Header h : f.headers) inner.bytesField(3, encodeHeader(h));
                if (f.body.length > 0) inner.bytesField(4, f.body);
                if (f.endBody) inner.boolField(5, true);
                w.bytesField(2, inner.toByteArray());
                break;
            case KIND_RESPONSE:
                if (f.status != 0) inner.int32Field(1, f.status);
                for (Header h : f.headers) inner.bytesField(2, encodeHeader(h));
                if (f.body.length > 0) inner.bytesField(3, f.body);
                if (f.endBody) inner.boolField(4, true);
                w.bytesField(3, inner.toByteArray());
                break;
            case KIND_BODY_CHUNK:
                if (f.body.length > 0) inner.bytesField(1, f.body);
                if (f.endBody) inner.boolField(2, true);
                w.bytesField(4, inner.toByteArray());
                break;
            case KIND_RESET:
                checkResetCode(f.resetCode);
                if (f.resetCode != RESET_UNSPECIFIED) inner.int32Field(1, f.resetCode);
                if (!f.reason.isEmpty()) inner.stringField(2, f.reason);
                w.bytesField(5, inner.toByteArray());
                break;
            default:
                throw new ProtoException("unknown ServiceFrame kind");
        }
        return w.toByteArray();
    }

    public static ServiceFrame decodeServiceFrame(byte[] data) {
        ServiceFrame out = new ServiceFrame();
        Proto.Reader r = new Proto.Reader(data);
        while (r.hasMore()) {
            r.readKey();
            switch (r.field) {
                case 1:
                    r.expect(Proto.WIRE_VARINT, "ServiceFrame.stream_id");
                    out.streamId = r.readVarint();
                    break;
                case 2:
                    r.expect(Proto.WIRE_DELIMITED, "ServiceFrame.request");
                    decodeRequest(r.readDelimited(), clear(out, KIND_REQUEST));
                    break;
                case 3:
                    r.expect(Proto.WIRE_DELIMITED, "ServiceFrame.response");
                    decodeResponse(r.readDelimited(), clear(out, KIND_RESPONSE));
                    break;
                case 4:
                    r.expect(Proto.WIRE_DELIMITED, "ServiceFrame.body_chunk");
                    decodeBodyChunk(r.readDelimited(), clear(out, KIND_BODY_CHUNK));
                    break;
                case 5:
                    r.expect(Proto.WIRE_DELIMITED, "ServiceFrame.reset");
                    decodeReset(r.readDelimited(), clear(out, KIND_RESET));
                    break;
                default:
                    r.skip();
            }
        }
        return out;
    }

    /** A repeated oneof member replaces the earlier one entirely, as in Python. */
    private static ServiceFrame clear(ServiceFrame f, int kind) {
        f.kind = kind;
        f.verb = "";
        f.path = "";
        f.headers = Collections.emptyList();
        f.body = EMPTY;
        f.endBody = false;
        f.status = 0;
        f.resetCode = RESET_UNSPECIFIED;
        f.reason = "";
        return f;
    }

    private static void decodeRequest(byte[] data, ServiceFrame f) {
        List<Header> headers = new ArrayList<Header>();
        Proto.Reader r = new Proto.Reader(data);
        while (r.hasMore()) {
            r.readKey();
            switch (r.field) {
                case 1:
                    r.expect(Proto.WIRE_DELIMITED, "ApplicationRequest.verb");
                    f.verb = r.readString();
                    break;
                case 2:
                    r.expect(Proto.WIRE_DELIMITED, "ApplicationRequest.path");
                    f.path = r.readString();
                    break;
                case 3:
                    r.expect(Proto.WIRE_DELIMITED, "ApplicationRequest.headers");
                    headers.add(decodeHeader(r.readDelimited()));
                    break;
                case 4:
                    r.expect(Proto.WIRE_DELIMITED, "ApplicationRequest.body");
                    f.body = r.readDelimited();
                    break;
                case 5:
                    r.expect(Proto.WIRE_VARINT, "ApplicationRequest.end_body");
                    f.endBody = r.readVarint() != 0;
                    break;
                default:
                    r.skip();
            }
        }
        f.headers = headers;
    }

    private static void decodeResponse(byte[] data, ServiceFrame f) {
        List<Header> headers = new ArrayList<Header>();
        Proto.Reader r = new Proto.Reader(data);
        while (r.hasMore()) {
            r.readKey();
            switch (r.field) {
                case 1:
                    r.expect(Proto.WIRE_VARINT, "ApplicationResponse.status");
                    f.status = Proto.decodeInt32(r.readVarint());
                    break;
                case 2:
                    r.expect(Proto.WIRE_DELIMITED, "ApplicationResponse.headers");
                    headers.add(decodeHeader(r.readDelimited()));
                    break;
                case 3:
                    r.expect(Proto.WIRE_DELIMITED, "ApplicationResponse.body");
                    f.body = r.readDelimited();
                    break;
                case 4:
                    r.expect(Proto.WIRE_VARINT, "ApplicationResponse.end_body");
                    f.endBody = r.readVarint() != 0;
                    break;
                default:
                    r.skip();
            }
        }
        f.headers = headers;
    }

    private static void decodeBodyChunk(byte[] data, ServiceFrame f) {
        Proto.Reader r = new Proto.Reader(data);
        while (r.hasMore()) {
            r.readKey();
            if (r.field == 1) {
                r.expect(Proto.WIRE_DELIMITED, "BodyChunk.data");
                f.body = r.readDelimited();
            } else if (r.field == 2) {
                r.expect(Proto.WIRE_VARINT, "BodyChunk.end_body");
                f.endBody = r.readVarint() != 0;
            } else {
                r.skip();
            }
        }
    }

    private static void decodeReset(byte[] data, ServiceFrame f) {
        Proto.Reader r = new Proto.Reader(data);
        while (r.hasMore()) {
            r.readKey();
            if (r.field == 1) {
                r.expect(Proto.WIRE_VARINT, "Reset.code");
                int code = Proto.decodeInt32(r.readVarint());
                checkResetCode(code);
                f.resetCode = code;
            } else if (r.field == 2) {
                r.expect(Proto.WIRE_DELIMITED, "Reset.reason");
                f.reason = r.readString();
            } else {
                r.skip();
            }
        }
    }

    /** ServiceRequest{service, payload}: what the client sends. */
    public static byte[] encodeServiceRequest(int service, byte[] payload) {
        checkService(service);
        Proto.Writer w = new Proto.Writer();
        if (service != SERVICE_DAEMON) w.varintField(1, service);
        if (payload.length > 0) w.bytesField(2, payload);
        return w.toByteArray();
    }

    public static final class ServiceRequest {
        public int service = SERVICE_DAEMON;
        public byte[] payload = EMPTY;
    }

    public static ServiceRequest decodeServiceRequest(byte[] data) {
        ServiceRequest out = new ServiceRequest();
        Proto.Reader r = new Proto.Reader(data);
        while (r.hasMore()) {
            r.readKey();
            if (r.field == 1) {
                r.expect(Proto.WIRE_VARINT, "ServiceRequest.service");
                long raw = r.readVarint();
                checkService(raw);
                out.service = (int) raw;
            } else if (r.field == 2) {
                r.expect(Proto.WIRE_DELIMITED, "ServiceRequest.payload");
                out.payload = r.readDelimited();
            } else {
                r.skip();
            }
        }
        return out;
    }

    /** ServiceResponse{payload}: what the VM sends. */
    public static byte[] encodeServiceResponse(byte[] payload) {
        if (payload.length == 0) return EMPTY;
        return new Proto.Writer().bytesField(1, payload).toByteArray();
    }

    public static byte[] decodeServiceResponse(byte[] data) {
        byte[] payload = EMPTY;
        Proto.Reader r = new Proto.Reader(data);
        while (r.hasMore()) {
            r.readKey();
            if (r.field == 1) {
                r.expect(Proto.WIRE_DELIMITED, "ServiceResponse.payload");
                payload = r.readDelimited();
            } else {
                r.skip();
            }
        }
        return payload;
    }

    /** Test/fake-VM side: transport.encode_response_envelope. */
    public static byte[] encodeResponseEnvelope(ServiceFrame frame) {
        return encodeServiceResponse(encodeServiceFrame(frame));
    }

    /** Test/fake-VM side: transport.decode_request_envelope. */
    public static ServiceFrame decodeRequestEnvelope(byte[] data) {
        return decodeServiceFrame(decodeServiceRequest(data).payload);
    }
}
