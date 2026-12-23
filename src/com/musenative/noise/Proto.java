package com.musenative.noise;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** Minimal protobuf wire helpers. Port of linux/src/musegadget/noise/_proto.py. */
public final class Proto {
    private Proto() {}

    public static final int WIRE_VARINT = 0;
    public static final int WIRE_FIXED64 = 1;
    public static final int WIRE_DELIMITED = 2;
    public static final int WIRE_FIXED32 = 5;

    static final long MAX_FIELD_NUMBER = (1L << 29) - 1;

    static boolean validFieldNumber(long n) {
        return n != 0 && n > 0 && n <= MAX_FIELD_NUMBER && !(n >= 19000 && n <= 19999);
    }

    static boolean validWireType(int w) {
        return w == WIRE_VARINT || w == WIRE_FIXED64 || w == WIRE_DELIMITED || w == WIRE_FIXED32;
    }

    /** Appends fields to a growing buffer. Values are the unsigned 64-bit wire value held in a long. */
    public static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        public Writer varint(long value) {
            while (true) {
                int b = (int) (value & 0x7F);
                value >>>= 7;
                if (value != 0) {
                    out.write(b | 0x80);
                } else {
                    out.write(b);
                    return this;
                }
            }
        }

        public Writer key(int field, int wireType) {
            if (!validFieldNumber(field)) throw new ProtoException("invalid field number");
            if (!validWireType(wireType)) throw new ProtoException("invalid wire type");
            return varint(((long) field << 3) | wireType);
        }

        /** Raw unsigned varint field. */
        public Writer varintField(int field, long value) {
            return key(field, WIRE_VARINT).varint(value);
        }

        /** int64: two's complement, ten bytes when negative. */
        public Writer int64Field(int field, long value) {
            return varintField(field, value);
        }

        /** int32: sign-extended to 64 bits on the wire. */
        public Writer int32Field(int field, int value) {
            return varintField(field, (long) value);
        }

        public Writer uint32Field(int field, long value) {
            if (value < 0 || value > 0xFFFFFFFFL) throw new ProtoException("uint32 value out of range");
            return varintField(field, value);
        }

        public Writer boolField(int field, boolean value) {
            return varintField(field, value ? 1 : 0);
        }

        public Writer bytesField(int field, byte[] payload) {
            key(field, WIRE_DELIMITED).varint(payload.length);
            out.write(payload, 0, payload.length);
            return this;
        }

        public Writer stringField(int field, String value) {
            return bytesField(field, value.getBytes(StandardCharsets.UTF_8));
        }

        public byte[] toByteArray() {
            return out.toByteArray();
        }
    }

    /** Sequential reader over one message. */
    public static final class Reader {
        private final byte[] data;
        private int offset;
        /** Field number and wire type of the key last read by {@link #readKey()}. */
        public int field;
        public int wireType;

        public Reader(byte[] data) {
            this.data = data;
        }

        public boolean hasMore() {
            return offset < data.length;
        }

        /** Unsigned 64-bit value as a long. */
        public long readVarint() {
            long value = 0;
            int shift = 0;
            for (int i = 0; i < 10; i++) {
                if (offset >= data.length) throw new ProtoException("truncated varint");
                int b = data[offset++] & 0xff;
                if (i == 9 && (b & 0xFE) != 0) throw new ProtoException("malformed varint");
                value |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return value;
                shift += 7;
            }
            throw new ProtoException("malformed varint");
        }

        public void readKey() {
            long key = readVarint();
            long fieldNumber = key >>> 3;
            int wire = (int) (key & 0x07);
            if (!validFieldNumber(fieldNumber)) throw new ProtoException("invalid field number");
            if (!validWireType(wire)) throw new ProtoException("invalid wire type");
            field = (int) fieldNumber;
            wireType = wire;
        }

        public byte[] readDelimited() {
            long length = readVarint();
            if (length < 0 || length > data.length - offset) throw new ProtoException("truncated delimited field");
            byte[] out = new byte[(int) length];
            System.arraycopy(data, offset, out, 0, out.length);
            offset += out.length;
            return out;
        }

        public String readString() {
            return decodeString(readDelimited());
        }

        public void skip() {
            switch (wireType) {
                case WIRE_VARINT:
                    readVarint();
                    return;
                case WIRE_FIXED64:
                    if (data.length - offset < 8) throw new ProtoException("truncated fixed64 field");
                    offset += 8;
                    return;
                case WIRE_DELIMITED:
                    readDelimited();
                    return;
                case WIRE_FIXED32:
                    if (data.length - offset < 4) throw new ProtoException("truncated fixed32 field");
                    offset += 4;
                    return;
                default:
                    throw new ProtoException("invalid wire type");
            }
        }

        public void expect(int wire, String what) {
            if (wireType != wire) throw new ProtoException(what + " wrong wire type");
        }
    }

    public static int decodeInt32(long raw) {
        if (raw < Integer.MIN_VALUE || raw > Integer.MAX_VALUE) throw new ProtoException("int32 value out of range");
        return (int) raw;
    }

    public static long decodeUint32(long raw) {
        if (raw < 0 || raw > 0xFFFFFFFFL) throw new ProtoException("uint32 value out of range");
        return raw;
    }

    static String decodeString(byte[] raw) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(raw)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new ProtoException("invalid utf-8 string");
        }
    }
}
