package com.musenative.crypto;

import java.util.Arrays;

public final class CryptoTest {
    static int checks = 0;

    static byte[] hex(String s) {
        byte[] o = new byte[s.length() / 2];
        for (int i = 0; i < o.length; i++) o[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return o;
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    static void eq(String name, String want, byte[] got) {
        checks++;
        if (!want.equals(hex(got))) throw new AssertionError(name + "\n want " + want + "\n got  " + hex(got));
    }

    public static void main(String[] a) {
        // RFC 7748 section 5.2 vectors
        eq("7748 v1", "c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552",
            X25519.shared(hex("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4"),
                hex("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c")));
        eq("7748 v2", "95cbde9476e8907d7aade45cb4b873f88b595a68799fa152e6f8f7647aac7957",
            X25519.shared(hex("4b66e9d4d1b4673c5ad22691957d6af5c11b6421e0ea01d42ca4169e7918ba0d"),
                hex("e5210f12786811d3f4b7959d0538ae2c31dbe7106fc03c3efc4cd549c715a493")));
        // iteration vectors
        byte[] k = hex("0900000000000000000000000000000000000000000000000000000000000000");
        byte[] u = k.clone();
        for (int i = 1; i <= 1000; i++) {
            byte[] r = X25519.shared(k, u);
            u = k;
            k = r;
            if (i == 1) eq("7748 iter1", "422c8e7a6227d7bca1350b3e2bb7279f7897b87bb6854b783c60e80311ae3079", k);
        }
        eq("7748 iter1000", "684cf59ba83309552800ef566f2f4d3c1c3887c49360e3875f2eb94d99532c51", k);
        // RFC 7748 section 6.1 DH
        byte[] ask = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a");
        byte[] bsk = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb");
        eq("7748 alice pub", "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a", X25519.publicKey(ask));
        eq("7748 bob pub", "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f", X25519.publicKey(bsk));
        eq("7748 shared a", "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742",
            X25519.shared(ask, X25519.publicKey(bsk)));
        eq("7748 shared b", "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742",
            X25519.shared(bsk, X25519.publicKey(ask)));
        checks++;
        if (!X25519.isAllZero(X25519.shared(ask, new byte[32]))) throw new AssertionError("zero point");

        // RFC 5869 A.1
        byte[] ikm = hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b");
        byte[] salt = hex("000102030405060708090a0b0c");
        byte[] info = hex("f0f1f2f3f4f5f6f7f8f9");
        eq("5869 A1 prk", "077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5", Hkdf.extract(salt, ikm));
        eq("5869 A1 okm", "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            Hkdf.derive(salt, ikm, info, 42));
        // A.2
        StringBuilder i2 = new StringBuilder(), s2 = new StringBuilder(), n2 = new StringBuilder();
        for (int i = 0; i < 80; i++) {
            i2.append(String.format("%02x", i));
            s2.append(String.format("%02x", 0x60 + i));
            n2.append(String.format("%02x", 0xb0 + i));
        }
        eq("5869 A2 prk", "06a6b88c5853361a06104c9ceb35b45cef760014904671014a193f40c15fc244",
            Hkdf.extract(hex(s2.toString()), hex(i2.toString())));
        eq("5869 A2 okm", "b11e398dc80327a1c8e7f78c596a49344f012eda2d4efad8a050cc4c19afa97c59045a99cac7827271cb41c65e590e09da3275600c2f09b8367793a9aca3db71cc30c58179ec3e87c14c01d5c1f3434f1d87",
            Hkdf.expand(Hkdf.extract(hex(s2.toString()), hex(i2.toString())), hex(n2.toString()), 82));
        // A.3 (empty salt and info)
        eq("5869 A3 prk", "19ef24a32c717b167f33a91d6f648bdf96596776afdb6377ac434c1c293ccb04", Hkdf.extract(new byte[0], ikm));
        eq("5869 A3 okm", "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
            Hkdf.derive(null, ikm, new byte[0], 42));
        System.out.println("CryptoTest OK (" + checks + " checks: RFC 7748 incl. 1 and 1000 iterations, RFC 5869 A.1-A.3)");
    }
}
