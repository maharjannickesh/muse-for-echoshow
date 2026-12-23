import hashlib
import hmac as _hmac


class HMAC:
    def __init__(self, key, algorithm):
        self._h = _hmac.new(bytes(key), digestmod=hashlib.sha256)

    def update(self, data):
        self._h.update(bytes(data))

    def finalize(self):
        return self._h.digest()
