package com.musenative.pairing;

import static com.musenative.pairing.TestSupport.*;

import java.util.List;

/** linux/tests/test_ble_framing.py. */
public final class FramingTest {
    public static void main(String[] args) {
        int[][] cases = {{23, 17}, {185, 157}, {247, 157}, {512, 157}, {3, 17}};
        for (int[] c : cases) {
            List<byte[]> packets = ChunkFraming.encodeChunks(new byte[1000], c[0]);
            eq(Integer.valueOf(c[1]), Integer.valueOf(packets.get(0).length - 3), "payload at mtu " + c[0]);
            for (byte[] p : packets) check(p.length <= Math.max(c[0] - 3, 20), "fits mtu " + c[0]);
        }
        List<byte[]> three = ChunkFraming.encodeChunks(new byte[40], 23);
        eq(Integer.valueOf(3), Integer.valueOf(three.size()), "40 bytes at mtu 23 is 3 chunks");
        for (int i = 0; i < 3; i++) {
            eq("fe0" + i + "03", hex(java.util.Arrays.copyOf(three.get(i), 3)), "header " + i);
        }
        List<byte[]> empty = ChunkFraming.encodeChunks(new byte[0], 23);
        eq("fe0001", hex(empty.get(0)), "empty message is one chunk");
        boolean threw = false;
        try {
            ChunkFraming.encodeChunks(new byte[17 * 256], 23);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check(threw, "too many chunks is an error");
        check(ChunkFraming.encodeChunks(new byte[17 * 255], 23).size() == 255, "255 chunks allowed");

        byte[] message = new byte[700];
        for (int i = 0; i < message.length; i++) message[i] = (byte) (i * 7);
        for (int mtu : new int[] {23, 64, 185, 512}) {
            ChunkFraming.Assembler a = new ChunkFraming.Assembler();
            byte[] out = null;
            List<byte[]> packets = ChunkFraming.encodeChunks(message, mtu);
            for (int i = 0; i < packets.size(); i++) {
                out = a.feed(packets.get(i));
                check((out != null) == (i == packets.size() - 1), "complete only at the last chunk, mtu " + mtu);
            }
            eqBytes(message, out, "round trip at mtu " + mtu);
        }

        ChunkFraming.Assembler a = new ChunkFraming.Assembler();
        eq("{\"a\":1}", new String(a.feed("{\"a\":1}".getBytes())), "plain write passes through");

        check(a.feed(new byte[] {(byte) 0xFE, 0, 3, 'a'}) == null, "chunk 0");
        check(a.feed(new byte[] {(byte) 0xFE, 2, 3, 'c'}) == null, "out of order discards");
        check(a.feed(new byte[] {(byte) 0xFE, 1, 3, 'b'}) == null, "nothing after a discard");

        a.feed(new byte[] {(byte) 0xFE, 0, 2, 'x'});
        a.feed(new byte[] {(byte) 0xFE, 0, 2, 'a'});
        eq("ab", new String(a.feed(new byte[] {(byte) 0xFE, 1, 2, 'b'})), "index zero restarts the message");

        a.feed(new byte[] {(byte) 0xFE, 0, 3, 'a'});
        check(a.feed(new byte[] {(byte) 0xFE, 1, 2, 'b'}) == null, "changed total mid-message discards it");

        check(a.feed(new byte[] {(byte) 0xFE, 0, 0, 'a'}) == null, "zero total is ignored");

        ChunkFraming.Assembler small = new ChunkFraming.Assembler(4);
        small.feed(new byte[] {(byte) 0xFE, 0, 2, 'a', 'b', 'c'});
        check(small.feed(new byte[] {(byte) 0xFE, 1, 2, 'd', 'e'}) == null, "oversize message is discarded");
        System.out.println("FramingTest: done");
    }
}
