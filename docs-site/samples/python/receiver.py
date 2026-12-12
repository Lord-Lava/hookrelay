"""A minimal webhook receiver with Python's standard library (no dependencies): it reads the raw body,
verifies the signature, ignores repeated webhook-id values and acknowledges at once.

Run: WEBHOOK_SECRET='whsec_...' python3 receiver.py (listens on port 8080, or PORT; expose it through
public HTTPS on port 443, for example with a tunnel of your choice).
"""
import json
import os
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from verify import verify

SECRET = os.environ["WEBHOOK_SECRET"]
MAX_BODY_BYTES = 300 * 1024
# In production keep processed ids in your database, in the same transaction as the work.
processed = set()


def for_log(value: str) -> str:
    """A header value as a JSON string with everything outside printable ASCII escaped (control
    characters, DEL, the C1 controls, line separators and bidirectional controls), so it cannot forge
    a log line, send terminal escape sequences or reorder the text."""
    return json.dumps(value, ensure_ascii=True)


class Receiver(BaseHTTPRequestHandler):
    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        if length > MAX_BODY_BYTES:
            self.send_response(413)
            self.end_headers()
            return
        body = self.rfile.read(length)
        msg_id = self.headers.get("webhook-id", "")
        if not verify(SECRET, msg_id, self.headers.get("webhook-timestamp", ""), body,
                      self.headers.get("webhook-signature", "")):
            self.send_response(401)
            self.end_headers()
            return
        self.send_response(204)
        self.end_headers()
        if msg_id not in processed:
            processed.add(msg_id)
            print("received delivery", for_log(msg_id))


if __name__ == "__main__":
    ThreadingHTTPServer(("", int(os.environ.get("PORT", "8080"))), Receiver).serve_forever()
