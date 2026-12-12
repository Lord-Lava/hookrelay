"""Runs samples/python/receiver.py as a child process on the container's loopback and sends it raw HTTP
requests signed with a synthetic secret, then checks what it logged: one line per delivery, every
character outside printable ASCII escaped, and no log line forged through CR/LF in a header
(http.server ends the headers at the line without a colon, so the signature header is lost and the
receiver answers 401 before it logs). Prints "PASS <case>" or "FAIL <case>" per case
(scripts/run-samples.ts compares the names)."""
import base64
import hashlib
import hmac
import json
import os
import re
import socket
import subprocess
import sys
import time

PORT = 18080
# Synthetic test key, never a real secret.
KEY = b'receiver-harness-synthetic-key-not-a-credential'
SECRET = 'whsec_' + base64.b64encode(KEY).decode()
BODY = b'{"type":"harness.test"}'
# Printable ASCII only: any other character is escaped as \uXXXX.
WELL_FORMED = re.compile(r'^received delivery "(?:[\x20\x21\x23-\x5b\x5d-\x7e]|\\u[0-9a-f]{4}|\\["\\/bfnrt])*"$')
# The headers end at the line without a colon, so verification fails for want of a signature.
CRLF_STATUS = 401


def signature(msg_id, timestamp):
    signed = msg_id.encode() + b'.' + timestamp.encode() + b'.' + BODY
    return 'v1,' + base64.b64encode(hmac.new(KEY, signed, hashlib.sha256).digest()).decode()


def send(id_bytes, signed_id):
    """Sends one request whose webhook-id header is the given bytes; returns the status code or None."""
    timestamp = str(int(time.time()))
    request = (f'POST / HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n'
               f'Content-Length: {len(BODY)}\r\nConnection: close\r\nwebhook-id: ').encode('latin-1') + id_bytes + (
        f'\r\nwebhook-timestamp: {timestamp}\r\nwebhook-signature: {signature(signed_id, timestamp)}\r\n\r\n'
    ).encode('latin-1') + BODY
    try:
        with socket.create_connection(('127.0.0.1', PORT), timeout=10) as connection:
            connection.sendall(request)
            response = b''
            while chunk := connection.recv(65536):
                response += chunk
    except OSError:
        return None
    match = re.match(rb'HTTP/1\.[01] (\d{3})', response)
    return int(match.group(1)) if match else None


def listening():
    for _ in range(100):
        try:
            socket.create_connection(('127.0.0.1', PORT), timeout=1).close()
            return True
        except OSError:
            time.sleep(0.1)
    return False


def main(argv):
    receiver = argv[1]
    environment = {'WEBHOOK_SECRET': SECRET, 'PORT': str(PORT)}
    # -E -s (not -I, which would drop the script's directory): the receiver imports verify.py from
    # its own directory. -u: unbuffered, so nothing printed is lost when the receiver is stopped;
    # -B: no bytecode files on the read-only mount.
    child = subprocess.Popen([sys.executable, '-E', '-s', '-u', '-B', receiver], env=environment,
                             stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    if not listening():
        child.kill()
        print('FAIL receiver did not listen')
        return 1
    once = [send(b'msg_once', 'msg_once'), send(b'msg_once', 'msg_once')]
    # C1 control characters (bytes 0x85 and 0x9b: NEL and CSI), which HTTP allows as obs-text, and
    # 0xE9 (U+00E9 as header text): not a control character but outside printable ASCII, so a
    # regression to an escaping list limited to control characters would log it raw.
    control_bytes = b'msg_\xe9\x85\x9b[2J'
    control_status = send(control_bytes, control_bytes.decode('latin-1'))
    forged = 'received delivery "forged"'
    crlf_id = f'msg_crlf\r\n{forged}'
    crlf_status = send(crlf_id.encode('latin-1'), crlf_id)
    child.terminate()
    logged = child.communicate(timeout=10)[0].decode('utf-8')
    lines = [line for line in logged.split('\n') if line]

    results = {
        'givenSignedDelivery_whenReceivedTwice_thenAcknowledgedAndLoggedOnce':
            all(status == 204 for status in once) and lines.count('received delivery "msg_once"') == 1,
        'givenC1ControlCharactersInSignedWebhookId_whenLogged_thenEscaped':
            control_status == 204 and 'received delivery "msg_\\u00e9\\u0085\\u009b[2J"' in lines,
        'givenCrLfInWebhookId_whenSent_thenRefusedBeforeLoggingAndNoForgedLine':
            crlf_status == CRLF_STATUS and forged not in lines and all(WELL_FORMED.match(line) for line in lines),
    }
    failures = 0
    for name, passed in results.items():
        failures += 0 if passed else 1
        print(f"{'PASS' if passed else 'FAIL'} {name}")
    if failures:
        print('statuses: ' + json.dumps([once, control_status, crlf_status]) + '; logged: ' + json.dumps(lines))
    return 0 if failures == 0 else 1


if __name__ == '__main__':
    sys.exit(main(sys.argv))
