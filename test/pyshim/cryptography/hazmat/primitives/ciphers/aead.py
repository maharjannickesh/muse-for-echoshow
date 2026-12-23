"""AES-GCM (NIST SP 800-38D) in plain Python: 96-bit nonces, 128-bit tags."""
from cryptography.exceptions import InvalidTag
import hmac as _hmac


def _xtime(a):
    a <<= 1
    return (a ^ 0x11B) & 0xFF if a & 0x100 else a


def _build_sbox():
    # Multiplicative inverse in GF(2^8) followed by the affine transform.
    exp, log = [0] * 510, [0] * 256
    x = 1
    for i in range(255):
        exp[i] = x
        log[x] = i
        x ^= _xtime(x)   # multiply by 3
    for i in range(255, 510):
        exp[i] = exp[i - 255]
    sbox = [0] * 256
    for v in range(256):
        inv = 0 if v == 0 else exp[255 - log[v]]
        s = inv
        for shift in (1, 2, 3, 4):
            s ^= ((inv << shift) | (inv >> (8 - shift))) & 0xFF
        sbox[v] = s ^ 0x63
    return sbox


SBOX = _build_sbox()


def _expand_key(key):
    nk = len(key) // 4
    rounds = nk + 6
    words = [list(key[4 * i:4 * i + 4]) for i in range(nk)]
    rcon = 1
    for i in range(nk, 4 * (rounds + 1)):
        temp = list(words[i - 1])
        if i % nk == 0:
            temp = temp[1:] + temp[:1]
            temp = [SBOX[b] for b in temp]
            temp[0] ^= rcon
            rcon = _xtime(rcon)
        elif nk > 6 and i % nk == 4:
            temp = [SBOX[b] for b in temp]
        words.append([a ^ b for a, b in zip(words[i - nk], temp)])
    return [sum(words[4 * r:4 * r + 4], []) for r in range(rounds + 1)], rounds


def _encrypt_block(round_keys, rounds, block):
    s = [b ^ k for b, k in zip(block, round_keys[0])]
    for r in range(1, rounds + 1):
        s = [SBOX[b] for b in s]
        s = [s[(i + 4 * (i % 4)) % 16] for i in range(16)]   # ShiftRows (column-major state)
        if r != rounds:
            out = []
            for c in range(4):
                a = s[4 * c:4 * c + 4]
                t = a[0] ^ a[1] ^ a[2] ^ a[3]
                out += [a[i] ^ t ^ _xtime(a[i] ^ a[(i + 1) % 4]) for i in range(4)]
            s = out
        s = [b ^ k for b, k in zip(s, round_keys[r])]
    return bytes(s)


def _gf_mult(x, y):
    z = 0
    v = y
    for i in range(127, -1, -1):
        if (x >> i) & 1:
            z ^= v
        v = (v >> 1) ^ (0xE1 << 120) if v & 1 else v >> 1
    return z


class AESGCM:
    def __init__(self, key):
        key = bytes(key)
        if len(key) not in (16, 24, 32):
            raise ValueError("AESGCM key must be 128, 192, or 256 bits.")
        self._rk, self._rounds = _expand_key(key)
        self._h = int.from_bytes(self._block(bytes(16)), "big")

    def _block(self, block):
        return _encrypt_block(self._rk, self._rounds, block)

    def _ctr(self, nonce, data, start):
        out = bytearray()
        for i in range(0, len(data), 16):
            ks = self._block(nonce + (start + i // 16).to_bytes(4, "big"))
            out += bytes(a ^ b for a, b in zip(data[i:i + 16], ks))
        return bytes(out)

    def _tag(self, nonce, ad, ct):
        y = 0
        for part in (ad, ct):
            for i in range(0, len(part), 16):
                block = part[i:i + 16].ljust(16, b"\0")
                y = _gf_mult(y ^ int.from_bytes(block, "big"), self._h)
        lengths = (len(ad) * 8).to_bytes(8, "big") + (len(ct) * 8).to_bytes(8, "big")
        y = _gf_mult(y ^ int.from_bytes(lengths, "big"), self._h)
        s = self._block(nonce + (1).to_bytes(4, "big"))
        return bytes(a ^ b for a, b in zip(y.to_bytes(16, "big"), s))

    def encrypt(self, nonce, data, associated_data):
        nonce, data, ad = bytes(nonce), bytes(data), bytes(associated_data or b"")
        if len(nonce) != 12:
            raise ValueError("this shim supports 96-bit nonces only")
        ct = self._ctr(nonce, data, 2)
        return ct + self._tag(nonce, ad, ct)

    def decrypt(self, nonce, data, associated_data):
        nonce, data, ad = bytes(nonce), bytes(data), bytes(associated_data or b"")
        if len(data) < 16:
            raise InvalidTag
        ct, tag = data[:-16], data[-16:]
        if not _hmac.compare_digest(tag, self._tag(nonce, ad, ct)):
            raise InvalidTag
        return self._ctr(nonce, ct, 2)
