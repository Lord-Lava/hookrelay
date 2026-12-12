"""Verify a webhook signature with Python's standard library (no dependencies).

Pass the raw request body bytes, never re-serialized JSON.
"""
import base64
import hashlib
import hmac
import time

TOLERANCE_SECONDS = 300


def decode_secret(secret: str) -> bytes:
    """The 32-byte HMAC key of a `whsec_` secret, in the standard or the legacy URL-safe alphabet."""
    encoded = secret.removeprefix("whsec_")
    padded = encoded + "=" * (-len(encoded) % 4)
    if "-" in encoded or "_" in encoded:
        # Legacy secrets use the URL-safe alphabet without padding.
        return base64.urlsafe_b64decode(padded)
    return base64.b64decode(padded, validate=True)


def verify(secret: str, msg_id: str, timestamp: str, raw_body: bytes, signature_header: str,
           now: float | None = None) -> bool:
    """Returns True only for a valid signature with a fresh timestamp (now: Unix seconds, default the clock)."""
    now = time.time() if now is None else now
    # str.isdigit() also accepts non-ASCII digits, which int() would parse; only 0-9 is a timestamp.
    if not (timestamp.isascii() and timestamp.isdigit()) or abs(now - int(timestamp)) > TOLERANCE_SECONDS:
        return False
    key = decode_secret(secret)
    signed = msg_id.encode() + b"." + timestamp.encode() + b"." + raw_body
    expected = base64.b64encode(hmac.new(key, signed, hashlib.sha256).digest()).decode()
    return any(
        item.startswith("v1,") and hmac.compare_digest(item[3:], expected)
        for item in signature_header.split(" ")
    )
