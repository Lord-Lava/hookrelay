"""Shared helpers of the delegated conductor's scripts (staging-game-day.md, section 1, P11, item 3).

The value store: one value per file, mode 0600, in a 0700 directory owned by the caller, outside any
repository (default ~/hookrelay-gameday/values; GD_ROOT or GD_VALUES move it). Nothing here prints a
value: the log line of a capture names the value and the UTC time only (P11 forbids fingerprints in
the record), and every remote output that a script prints first passes redact(). Values reach the
staging hosts only on an SSH pipe's standard input (ssh()). Standard library only.
"""
import errno
import hashlib
import json
import os
import re
import secrets
import shutil
import stat
import subprocess
import sys
import urllib.parse
from datetime import datetime, timezone
from pathlib import Path

NAME = re.compile(r'^[a-z0-9][a-z0-9-]{0,62}$')
HOSTS = {'hr-staging', 'hr-staging-receiver'}
INDEX = '.hygiene-index'
MIN_INDEXED = 8
# Characters that may surround a value without being part of it (gd-hygiene.py scans the runs between
# them); a derived form that holds one is marked in the index and scanned across the whole file.
SEPARATORS = re.compile(rb'[\s"\'<>()\[\]{}`\\,;|^]+')
MAX_VALUE_BYTES = 1 << 20
# Names the maintainer writes before slot 1 (gd-values.py put); every other name is the agent's.
MAINTAINER_VALUES = ('gd-owner-address', 'gd-owner-password', 'gd-member-address', 'gd-member-password',
                     'mailbox-host', 'mailbox-user', 'mailbox-password')
USERS = ('gd-owner', 'gd-member')
TENANTS = ('a', 'b', 'c', 'd')
ENDPOINTS = {'a1': 'a', 'b1': 'b', 'a-dlq': 'a', 'c1': 'c', 'd1': 'd'}
API_KEY = re.compile(r'^hr_live_[A-Za-z0-9]{12}_[A-Za-z0-9_-]{43}$')
SIGNING_SECRET = re.compile(r'^whsec_[A-Za-z0-9+/]{43}=$')
SSH_OPTIONS = ('-T', '-o', 'BatchMode=yes', '-o', 'RequestTTY=no', '-o', 'ForwardAgent=no', '-o', 'ForwardX11=no',
               '-o', 'ClearAllForwardings=yes', '-o', 'PermitLocalCommand=no', '-o', 'StrictHostKeyChecking=yes',
               '-o', 'UpdateHostKeys=no', '-o', 'ControlMaster=no', '-o', 'ControlPath=none', '-o', 'ConnectTimeout=15',
               '-o', 'ServerAliveInterval=15', '-o', 'ServerAliveCountMax=3', '-o', 'LogLevel=ERROR')


class GdError(Exception):
    """A failure whose message holds no value (names, counts, statuses and paths only). Exit code
    `code`: 1 for a failed step, 2 for a usage or precondition error."""

    def __init__(self, message, code=1):
        super().__init__(message)
        self.code = code


def utc_now():
    return datetime.now(timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')


def run_root():
    return Path(os.environ.get('GD_ROOT') or Path.home() / 'hookrelay-gameday')


def values_dir():
    return Path(os.environ.get('GD_VALUES') or run_root() / 'values')


def log_file():
    return run_root() / 'values.log'


def check_name(name):
    if not NAME.fullmatch(name or ''):
        raise GdError('invalid value name', 2)
    return name


def _private(info, kind):
    return stat.S_IMODE(info.st_mode) & 0o077 == 0 and info.st_uid == os.geteuid() and kind(info.st_mode)


def private_dir(path, create=False):
    """`path` as a directory of the caller's own, mode 0700 (no group or other bits), not a symlink."""
    path = Path(path)
    if create:
        for directory in reversed([path, *path.parents][:2]):
            try:
                os.mkdir(directory, 0o700)
            except FileExistsError:
                pass
    try:
        info = os.lstat(path)
    except FileNotFoundError:
        raise GdError(f'{path} does not exist; run gd-values.py init', 2) from None
    if not _private(info, stat.S_ISDIR):
        raise GdError(f'{path} is not a private directory (a directory of yours, mode 0700, no symlink)', 2)
    return path


def value_path(name):
    return private_dir(values_dir()) / check_name(name)


def exists(name):
    return os.path.lexists(value_path(name))


def read_bytes(name):
    """A value file's bytes, refused unless it is a regular file of the caller's, mode 0600 or stricter."""
    return _read_private(value_path(name), name)


def read_index():
    """The hygiene index's bytes (a private file like a value), or None when there is none."""
    path = private_dir(values_dir()) / INDEX
    return _read_private(path, 'the hygiene index') if os.path.lexists(path) else None


def _read_private(path, name):
    try:
        descriptor = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    except FileNotFoundError:
        raise GdError(f'value {name} is missing', 2) from None
    except OSError as error:
        if error.errno == errno.ELOOP:
            raise GdError(f'value {name} is a symlink; refused', 2) from None
        raise GdError(f'value {name} cannot be opened ({errno.errorcode.get(error.errno, error.errno)})') from None
    with os.fdopen(descriptor, 'rb') as handle:
        info = os.fstat(handle.fileno())
        if not _private(info, stat.S_ISREG) or info.st_nlink != 1:
            raise GdError(f'value {name} is not a private file (yours, mode 0600, one link)', 2)
        if info.st_size > MAX_VALUE_BYTES:
            raise GdError(f'value {name} is larger than {MAX_VALUE_BYTES} bytes')
        return handle.read()


def read_value(name):
    """A one-line value without its trailing line feed; refused if empty or if it holds a control character."""
    raw = read_bytes(name)
    try:
        text = raw.decode('utf-8')
    except UnicodeDecodeError:
        raise GdError(f'value {name} is not UTF-8') from None
    if text.endswith('\r\n'):
        text = text[:-2]
    elif text.endswith('\n'):
        text = text[:-1]
    if not text or any(ord(c) < 32 or ord(c) == 127 for c in text):
        raise GdError(f'value {name} is empty or holds a line break or control character', 2)
    return text


def derived(name, raw):
    """The strings whose appearance in an output would disclose value `name`: the value and its
    JSON-escaped, URL-encoded and lower-case forms, a link's token, a browser state's cookie and
    storage values. Shorter than MIN_INDEXED characters: not indexed (too many false matches)."""
    text = raw.decode('utf-8', errors='replace') if isinstance(raw, bytes) else raw
    pieces = set()
    if name.startswith('state-'):
        try:
            state = json.loads(text)
        except ValueError:
            state = {}
        for cookie in state.get('cookies', []) if isinstance(state, dict) else []:
            pieces.add(str(cookie.get('value', '')))
        for origin in state.get('origins', []) if isinstance(state, dict) else []:
            for item in origin.get('localStorage', []):
                pieces.add(str(item.get('value', '')))
    else:
        pieces.add(text.rstrip('\r\n'))
    if name.startswith('link-') and '#token=' in text:
        pieces.add(text.split('#token=', 1)[1].strip())
    out = set()
    for piece in pieces:
        for form in (piece, json.dumps(piece)[1:-1], urllib.parse.quote(piece, safe=''), piece.lower()):
            if len(form) >= MIN_INDEXED:
                out.add(form)
    return out


def _append_index(name, raw):
    path = private_dir(values_dir()) / INDEX
    lines = ''.join(f'{name}\t{len(form.encode())}\t{hashlib.sha256(form.encode()).hexdigest()}\t'
                    f'{"whole" if SEPARATORS.search(form.encode()) else "run"}\n'
                    for form in sorted(derived(name, raw)))
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_APPEND | os.O_NOFOLLOW, 0o600)
    with os.fdopen(descriptor, 'a', encoding='utf-8') as handle:
        if not _private(os.fstat(handle.fileno()), stat.S_ISREG):
            raise GdError('the hygiene index is not a private file')
        handle.write(lines)


def log(event, name, detail=''):
    """Appends `UTC event name [detail]` to the run's values log (0600) and prints it; never a value."""
    line = f'{utc_now()} {event} {name}{" " + detail if detail else ""}'
    private_dir(run_root())
    descriptor = os.open(log_file(), os.O_WRONLY | os.O_CREAT | os.O_APPEND | os.O_NOFOLLOW, 0o600)
    with os.fdopen(descriptor, 'a', encoding='utf-8') as handle:
        handle.write(line + '\n')
    print(line, flush=True)


def write_value(name, raw, replace=False, event='captured'):
    """Writes value `name` atomically as a 0600 file. With replace, the superseded file is deleted by the
    same rename; without it an existing value is refused. Indexes its digests for gd-hygiene.py."""
    check_name(name)
    data = raw.encode('utf-8') if isinstance(raw, str) else bytes(raw)
    if not data:
        raise GdError(f'value {name} would be empty; not written')
    directory = private_dir(values_dir())
    final = directory / name
    existed = os.path.lexists(final)
    if existed and not replace:
        raise GdError(f'value {name} exists; not replaced')
    temporary = directory / f'.{name}.{secrets.token_hex(8)}.tmp'
    descriptor = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    try:
        with os.fdopen(descriptor, 'wb') as handle:
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
        if os.path.lexists(final) and not os.path.isfile(final) or os.path.islink(final):
            raise GdError(f'value {name} is not a regular file; not replaced')
        os.replace(temporary, final)
    finally:
        if os.path.lexists(temporary):
            os.unlink(temporary)
    _append_index(name, data)
    log('replaced' if event == 'captured' and existed else event, name)


def delete_value(name):
    path = value_path(name)
    if os.path.lexists(path):
        os.unlink(path)
        log('deleted', name)
        return True
    return False


def names():
    """The names of the value files (no dot files), sorted."""
    directory = private_dir(values_dir())
    return sorted(entry.name for entry in os.scandir(directory) if not entry.name.startswith('.'))


def known_values():
    """{name: set of disclosing strings} of every readable value file, for redact()."""
    found = {}
    for name in names():
        try:
            found[name] = derived(name, read_bytes(name))
        except GdError:
            continue
    return found


def redact(text, values=None):
    """`text` with every known value (and its derived forms) replaced by [redacted:<name>]."""
    values = known_values() if values is None else values
    for name, forms in values.items():
        for form in sorted(forms, key=len, reverse=True):
            text = text.replace(form, f'[redacted:{name}]')
    return text


def ssh(host, script, stdin=b'', timeout=900):
    """Runs the fixed bash `script` as root (sudo -n) on staging host `host` through the user's SSH alias
    (~/.ssh/config: hr-staging, hr-staging-receiver), with `stdin` on its standard input: the only way a
    value reaches a host. The script is a constant of the caller with checked names only; it is never
    built from a value. The remote side checks that it runs on `host` (exit 96 otherwise)."""
    if host not in HOSTS:
        raise GdError('unexpected SSH target', 2)
    binary = shutil.which('ssh')
    if binary is None:
        raise GdError('ssh is not installed', 2)
    guarded = f'set -euo pipefail; test "$(uname -n)" = {host} || exit 96\n{script}'
    remote = 'sudo -n bash -c ' + _quote(guarded)
    try:
        return subprocess.run([binary, *SSH_OPTIONS, host, remote], input=stdin, capture_output=True,
                              timeout=timeout, check=False)
    except subprocess.TimeoutExpired:
        raise GdError(f'ssh to {host} timed out after {timeout} s') from None


def _quote(text):
    return "'" + text.replace("'", "'\"'\"'") + "'"


def print_remote(result, values=None):
    """Prints a remote command's output, redacted, at most the last 60 lines of each stream."""
    values = known_values() if values is None else values
    for stream, target in ((result.stdout, sys.stdout), (result.stderr, sys.stderr)):
        text = redact(stream.decode('utf-8', errors='replace'), values)
        lines = text.splitlines()
        for line in lines[-60:]:
            print(f'  | {line}', file=target, flush=True)


def fail(message, code=1):
    print(f'{Path(sys.argv[0]).name}: {message}', file=sys.stderr, flush=True)
    return code
