"""Local fakes for the tests of scripts/game-day/ (no contact with staging, Keycloak or a mailbox).

- tls_material(): a throw-away CA and leaf certificates made with the openssl CLI at test time
  (nothing is committed): one for 127.0.0.1/localhost, one for another name (a host-name mismatch).
- FakeApi: the machine API's GET /v1/endpoints and POST /v1/endpoints/{id}/rotate-secret over TLS.
- FakeImap: an IMAP4rev1 server over TLS with LOGIN, CAPABILITY, EXAMINE/SELECT, UID SEARCH, UID FETCH,
  NOOP and LOGOUT; it records every command so a test can assert EXAMINE and BODY.PEEK.
- fake_bin(): `ssh`, `sudo`, `uname` and `docker` shims. The fake ssh records its argv and standard
  input, then runs the remote command with bash locally, with the hosts' tmpfs and checkout
  directories mapped to temporary ones; the fake docker answers the Keycloak and PostgreSQL calls of
  scripts/game-day/gd-keycloak.py and records its argv and which environment names it saw.
All values in these fakes are synthetic test sentinels.
"""
import base64
import json
import os
import socketserver
import ssl
import stat
import subprocess
import textwrap
import threading
from email.message import EmailMessage
from email.utils import format_datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path


def tls_material(directory, san='IP:127.0.0.1,DNS:localhost'):
    """{ca, cert, key, wrong_cert, wrong_key} paths of a fresh CA and two leaves (`san` for the first)."""
    d = Path(directory)
    run = lambda *args: subprocess.run(['openssl', *args], check=True, capture_output=True, cwd=d)
    run('req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', 'ca.key', '-out', 'ca.crt', '-days', '2',
        '-subj', '/CN=gd-test-ca', '-addext', 'basicConstraints=critical,CA:TRUE', '-addext', 'keyUsage=critical,keyCertSign')
    for name, names in (('leaf', san), ('wrong', 'DNS:other.invalid')):
        run('req', '-newkey', 'rsa:2048', '-nodes', '-keyout', f'{name}.key', '-out', f'{name}.csr', '-subj', f'/CN={name}')
        (d / f'{name}.ext').write_text(f'subjectAltName={names}\nbasicConstraints=CA:FALSE\nextendedKeyUsage=serverAuth\n')
        run('x509', '-req', '-in', f'{name}.csr', '-CA', 'ca.crt', '-CAkey', 'ca.key', '-CAcreateserial', '-out', f'{name}.crt',
            '-days', '2', '-extfile', f'{name}.ext')
    return {'ca': str(d / 'ca.crt'), 'cert': str(d / 'leaf.crt'), 'key': str(d / 'leaf.key'),
            'wrong_cert': str(d / 'wrong.crt'), 'wrong_key': str(d / 'wrong.key')}


def server_context(cert, key):
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(cert, key)
    return context


# ==================== machine API ====================

class FakeApi:
    """endpoints: {api key: [{'id', 'url'}]}; rotate-secret answers secrets[id] (a sentinel)."""

    def __init__(self, cert, key, endpoints, secrets, statuses=None):
        self.endpoints, self.secrets, self.statuses, self.requests = endpoints, secrets, statuses or {}, []
        api = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def _answer(self, status, body, headers=()):
                data = json.dumps(body).encode()
                self.send_response(status)
                self.send_header('Content-Type', 'application/json')
                self.send_header('Content-Length', str(len(data)))
                for header in headers:
                    self.send_header(*header)
                self.end_headers()
                self.wfile.write(data)

            def _route(self, method):
                key = self.headers.get('X-Api-Key', '')
                api.requests.append((method, self.path, key))
                if self.path in api.statuses:
                    status, location = api.statuses[self.path]
                    return self._answer(status, {'title': 'synthetic'}, [('Location', location)] if location else ())
                if key not in api.endpoints:
                    return self._answer(401, {'title': 'Unauthorized'})
                own = api.endpoints[key]
                if method == 'GET' and self.path.startswith('/v1/endpoints?'):
                    return self._answer(200, {'endpoints': [dict(e, enabled=True) for e in own], 'page': 0,
                                              'size': 100, 'total': len(own)})
                for endpoint in own:
                    if method == 'POST' and self.path == f'/v1/endpoints/{endpoint["id"]}/rotate-secret':
                        return self._answer(200, dict(endpoint, signingSecret=api.secrets[endpoint['id']],
                                                      enabled=True, projectId='p', updatedAt='now'))
                return self._answer(404, {'title': 'Not Found'})

            def do_GET(self):
                self._route('GET')

            def do_POST(self):
                self.rfile.read(int(self.headers.get('Content-Length') or 0))
                self._route('POST')

        self.server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        self.server.socket = server_context(cert, key).wrap_socket(self.server.socket, server_side=True)
        self.url = f'https://127.0.0.1:{self.server.server_address[1]}'
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()


# ==================== IMAP ====================

def invitation_message(to, link, subject="You're invited to join gd-tenant-a", when=None, html=False):
    message = EmailMessage()
    message['From'] = 'HookRelay <no-reply@notify.example.invalid>'
    message['To'] = to
    message['Subject'] = subject
    if when is not None:
        message['Date'] = format_datetime(when)
    message.set_content(f'Hello,\n\nAccept the invitation: {link}\n\nThe link expires in 7 days.\n')
    if html:
        message.add_alternative(f'<p><a href="{link}">Accept</a></p>', subtype='html')
    return message.as_bytes()


class FakeImap:
    """messages: list of (internal datetime, raw bytes). Records commands in .commands."""

    def __init__(self, cert, key, user, password, messages, trailing_meta=False):
        self.user, self.password, self.messages, self.commands = user, password, messages, []
        self.trailing_meta = trailing_meta
        context = server_context(cert, key)
        imap = self

        class Handler(socketserver.StreamRequestHandler):
            def handle(self):
                self.wfile.write(b'* OK fake IMAP ready\r\n')
                authenticated = False
                while True:
                    line = self.rfile.readline()
                    if not line:
                        return
                    tag, _, rest = line.decode().rstrip('\r\n').partition(' ')
                    command, _, argument = rest.partition(' ')
                    command = command.upper()
                    imap.commands.append((command, argument if command != 'LOGIN' else '<redacted>'))
                    if command == 'CAPABILITY':
                        self.wfile.write(b'* CAPABILITY IMAP4rev1 AUTH=PLAIN\r\n' + f'{tag} OK done\r\n'.encode())
                    elif command == 'LOGIN':
                        parts = argument.split(' ', 1)
                        unq = [p.strip('"').replace('\\"', '"').replace('\\\\', '\\') for p in parts]
                        if unq == [imap.user, imap.password]:
                            authenticated = True
                            self.wfile.write(f'{tag} OK LOGIN done\r\n'.encode())
                        else:
                            self.wfile.write(f'{tag} NO [AUTHENTICATIONFAILED] invalid credentials\r\n'.encode())
                    elif command in ('EXAMINE', 'SELECT') and authenticated:
                        mode = 'READ-ONLY' if command == 'EXAMINE' else 'READ-WRITE'
                        self.wfile.write(f'* {len(imap.messages)} EXISTS\r\n* OK [UIDVALIDITY 7] ok\r\n{tag} OK [{mode}] done\r\n'.encode())
                    elif command == 'UID' and authenticated:
                        self._uid(tag, argument)
                    elif command == 'NOOP':
                        self.wfile.write(f'{tag} OK NOOP done\r\n'.encode())
                    elif command == 'LOGOUT':
                        self.wfile.write(f'* BYE\r\n{tag} OK LOGOUT done\r\n'.encode())
                        return
                    else:
                        self.wfile.write(f'{tag} BAD unsupported\r\n'.encode())

            def _uid(self, tag, argument):
                sub, _, rest = argument.partition(' ')
                if sub.upper() == 'SEARCH':
                    uids = ' '.join(str(i + 1) for i in range(len(imap.messages)))
                    self.wfile.write(f'* SEARCH {uids}\r\n{tag} OK SEARCH done\r\n'.encode())
                    return
                sequence, _, items = rest.partition(' ')
                wanted = []
                for part in sequence.split(','):
                    low, _, high = part.partition(':')
                    wanted.extend(range(int(low), int(high or low) + 1))
                for uid in wanted:
                    if not 1 <= uid <= len(imap.messages):
                        continue
                    when, raw = imap.messages[uid - 1]
                    date = when.strftime('%d-%b-%Y %H:%M:%S +0000')
                    if 'HEADER.FIELDS' in items.upper():
                        head = raw.split(b'\n\n', 1)[0].replace(b'\r\n', b'\n').replace(b'\n', b'\r\n') + b'\r\n\r\n'
                        section = items[items.upper().index('BODY.PEEK[') + len('BODY.PEEK'):].split(']')[0] + ']'
                        body = head
                    else:
                        section, body = '[]', raw
                    if imap.trailing_meta:
                        self.wfile.write(f'* {uid} FETCH (BODY{section} {{{len(body)}}}\r\n'.encode() + body
                                         + f' UID {uid} INTERNALDATE "{date}")\r\n'.encode())
                    else:
                        self.wfile.write(f'* {uid} FETCH (UID {uid} INTERNALDATE "{date}" BODY{section} {{{len(body)}}}\r\n'.encode()
                                         + body + b')\r\n')
                self.wfile.write(f'{tag} OK FETCH done\r\n'.encode())

        class Server(socketserver.ThreadingTCPServer):
            daemon_threads = True
            allow_reuse_address = True

            def get_request(self):
                sock, address = super().get_request()
                return context.wrap_socket(sock, server_side=True), address

        self.server = Server(('127.0.0.1', 0), Handler)
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()


# ==================== ssh, sudo, uname, docker ====================

FAKE_SSH = r'''#!/usr/bin/env python3
import json, os, subprocess, sys
args = sys.argv[1:]
data = sys.stdin.buffer.read()
log = os.environ['FAKE_LOG']
host, remote = args[-2], args[-1]
with open(log, 'a') as handle:
    handle.write(json.dumps({'tool': 'ssh', 'argv': sys.argv, 'stdin': data.decode('utf-8', 'replace')}) + '\n')
for real, fake in (('/run/hr-gameday', os.environ['FAKE_RECEIVER']), ('/run/hookrelay/gameday', os.environ['FAKE_HOST_TMPFS']),
                   ('/opt/hookrelay', os.environ['FAKE_OPT'])):
    remote = remote.replace(real, fake)
env = dict(os.environ, FAKE_HOSTNAME=host)
sys.exit(subprocess.run(['bash', '-c', remote], input=data, env=env).returncode)
'''

FAKE_SUDO = '''#!/usr/bin/env bash
[ "$1" = -n ] && shift
exec "$@"
'''

FAKE_UNAME = '''#!/usr/bin/env bash
[ "$1" = -n ] && { printf '%s\\n' "${FAKE_UNAME_OVERRIDE:-$FAKE_HOSTNAME}"; exit 0; }
exec /usr/bin/uname "$@"
'''

FAKE_DOCKER = r'''#!/usr/bin/env python3
"""Answers the Keycloak and PostgreSQL calls of gd-keycloak.py; records argv and the environment names."""
import hashlib, json, os, sys
args = sys.argv[1:]
data = b'' if sys.stdin.isatty() else sys.stdin.buffer.read()
watched = {name: hashlib.sha256(os.environ[name].encode()).hexdigest()
           for name in os.environ if name in ('KC_CLI_PASSWORD', 'HR_GD_TMP_ADMIN_PASSWORD')}
with open(os.environ['FAKE_LOG'], 'a') as handle:
    handle.write(json.dumps({'tool': 'docker', 'argv': sys.argv, 'env': watched, 'stdin': data.decode('utf-8', 'replace')}) + '\n')
expected = os.environ.get('FAKE_KC_PASSWORD_SHA256', '')
joined = ' '.join(args)
if 'config credentials' in joined:
    sys.exit(0 if watched.get('KC_CLI_PASSWORD') == expected else 1)
if 'bootstrap-admin' in joined:
    name = args[args.index('--password:env') + 1]
    sys.exit(0 if watched.get(name) and args[args.index('-e') + 1] == name else 1)
if args[:1] == ['inspect']:
    print('healthy'); sys.exit(0)
if 'ps' in args and '-q' in args:
    print('0123456789ab'); sys.exit(0)
if 'get users' in joined and '--fields id' in joined:
    print('11111111-2222-3333-4444-555555555555'); sys.exit(0)
if 'get users' in joined:
    print(os.environ.get('FAKE_KCADM_OUTPUT', '[ ]')); sys.exit(0)
if 'SELECT count(*)' in joined:
    print(os.environ.get('FAKE_TMP_ADMIN_COUNT', '0')); sys.exit(0)
sys.exit(0)
'''

FAKE_CONFIGURE_REALM = '''#!/usr/bin/env bash
# The fake deploy/keycloak/bin/configure-realm.sh: reads the password on standard input like the real one.
IFS= read -r password || true
[ "$(printf '%s' "$password" | sha256sum | cut -d' ' -f1)" = "$FAKE_KC_PASSWORD_SHA256" ] || { echo "sign-in as tmp-admin failed" >&2; exit 1; }
echo "hookrelay-dashboard: client secret set"
'''


def _executable(path, text):
    path.write_text(text)
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


def fake_bin(directory):
    """Creates the shims and the mapped host directories under `directory`; returns (bin dir, env)."""
    d = Path(directory)
    bin_dir, receiver, host_tmpfs, opt = d / 'bin', d / 'receiver', d / 'host-tmpfs', d / 'opt'
    for path in (bin_dir, receiver, host_tmpfs, opt / 'deploy' / 'keycloak' / 'bin'):
        path.mkdir(parents=True, exist_ok=True)
    _executable(bin_dir / 'ssh', FAKE_SSH)
    _executable(bin_dir / 'sudo', FAKE_SUDO)
    _executable(bin_dir / 'uname', FAKE_UNAME)
    _executable(bin_dir / 'docker', FAKE_DOCKER)
    _executable(opt / 'deploy' / 'keycloak' / 'bin' / 'configure-realm.sh', FAKE_CONFIGURE_REALM)
    env = {'PATH': f'{bin_dir}{os.pathsep}{os.environ["PATH"]}', 'FAKE_LOG': str(d / 'calls.jsonl'),
           'FAKE_RECEIVER': str(receiver), 'FAKE_HOST_TMPFS': str(host_tmpfs), 'FAKE_OPT': str(opt)}
    return bin_dir, env


def calls(env):
    path = Path(env['FAKE_LOG'])
    return [json.loads(line) for line in path.read_text().splitlines()] if path.exists() else []


def b64(text):
    return base64.b64encode(text.encode()).decode()


def dedent(text):
    return textwrap.dedent(text)
