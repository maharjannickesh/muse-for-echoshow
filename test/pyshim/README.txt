Pure-Python stand-in for the few `cryptography` APIs that the Muse Gadget SDK's
noise modules import (X25519, HMAC-SHA256, AES-256-GCM). It exists only so
test/gen_vectors.py can run the SDK's real Python noise code on a Mac without
installing anything. It is NOT used by the app and is not constant time.
Its primitives are independent of the Java ones (JDK AES-GCM, the Java X25519),
so byte-equal vectors check both sides.
