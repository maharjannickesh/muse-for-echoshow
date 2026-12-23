"""RFC 7748 X25519 with Python integers (the RFC's own reference algorithm)."""
import os

P = 2 ** 255 - 19
A24 = 121665


def _decode_u(u):
    b = bytearray(u)
    b[31] &= 0x7F
    return int.from_bytes(b, "little") % P


def _decode_scalar(k):
    b = bytearray(k)
    b[0] &= 248
    b[31] &= 127
    b[31] |= 64
    return int.from_bytes(b, "little")


def scalarmult(k_bytes, u_bytes):
    k = _decode_scalar(k_bytes)
    x1 = _decode_u(u_bytes)
    x2, z2, x3, z3, swap = 1, 0, x1, 1, 0
    for t in reversed(range(255)):
        kt = (k >> t) & 1
        swap ^= kt
        if swap:
            x2, x3, z2, z3 = x3, x2, z3, z2
        swap = kt
        a = (x2 + z2) % P
        aa = a * a % P
        b = (x2 - z2) % P
        bb = b * b % P
        e = (aa - bb) % P
        c = (x3 + z3) % P
        d = (x3 - z3) % P
        da = d * a % P
        cb = c * b % P
        x3 = (da + cb) ** 2 % P
        z3 = x1 * (da - cb) ** 2 % P
        x2 = aa * bb % P
        z2 = e * (aa + A24 * e) % P
    if swap:
        x2, x3, z2, z3 = x3, x2, z3, z2
    return (x2 * pow(z2, P - 2, P) % P).to_bytes(32, "little")


class X25519PublicKey:
    def __init__(self, raw):
        self._raw = bytes(raw)

    @classmethod
    def from_public_bytes(cls, data):
        if len(data) != 32:
            raise ValueError("An X25519 public key is 32 bytes long")
        return cls(data)

    def public_bytes(self, encoding=None, format=None):
        return self._raw


class X25519PrivateKey:
    def __init__(self, raw):
        self._raw = bytes(raw)

    @classmethod
    def generate(cls):
        return cls(os.urandom(32))

    @classmethod
    def from_private_bytes(cls, data):
        if len(data) != 32:
            raise ValueError("An X25519 private key is 32 bytes long")
        return cls(data)

    def public_key(self):
        return X25519PublicKey(scalarmult(self._raw, (9).to_bytes(32, "little")))

    def exchange(self, peer):
        return scalarmult(self._raw, peer._raw)
