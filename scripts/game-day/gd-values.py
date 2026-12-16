#!/usr/bin/env python3
"""The delegated conductor's value store and the re-keying of staging-deployment.md section 20
(staging-game-day.md, section 1, Delegated conductor (P11), item 3, "Capture").

  gd-values.py init                          the run root and its values directory, both 0700
  gd-values.py put NAME                      (maintainer, before slot 1) one value, typed twice without echo
  gd-values.py list                          the value files by name and UTC time
  gd-values.py delete NAME... | --all        delete value files (--all: every file, the hygiene index too)
  gd-values.py push-keys [--tenant T]...     key-T to /run/hr-gameday/key-T and hdr-T on the receiver
  gd-values.py push-cookie                   cookie-gd-owner to /run/hr-gameday/console.curlrc on the receiver
  gd-values.py rotate-endpoint-secrets [--endpoint NAME]... [--api URL]
                                             POST /v1/endpoints/{id}/rotate-secret with the tenant's key,
                                             the new secret captured to secret-NAME (the superseded one
                                             deleted) and piped with endpoint-NAME to the receiver

Every value stays in its 0600 file; none is printed, put on a command line or in an environment
variable, and a value reaches the receiver only on an SSH pipe's standard input. Output: names,
counts, HTTP statuses and UTC times. Exit 0 on success, 1 on a failed step, 2 on a usage or
precondition error. Standard library only.
"""
import argparse
import getpass
import json
import os
import ssl
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import gdlib  # noqa: E402
from gdlib import GdError  # noqa: E402

API = 'https://api.staging.hook-relay.dev'
COOKIE_VALUE = r'[A-Za-z0-9._~+/=-]{16,4096}'
RECEIVER = '/run/hr-gameday'

# The receiver's files of section 20, written as root from standard input, never echoed. {t} and
# {name} are checked names (a-d, the endpoint table); the script holds no value.
PUSH_KEY = '''umask 077
install -d -m 0700 {dir}
IFS= read -r key || true
[[ "$key" =~ ^hr_live_[A-Za-z0-9]{{12}}_[A-Za-z0-9_-]{{43}}$ ]] || {{ unset key; echo "not an API key on standard input" >&2; exit 3; }}
printf '%s\\n' "$key" > {dir}/.key-{t}.new
printf 'X-Api-Key: %s\\n' "$key" > {dir}/.hdr-{t}.new
unset key
mv -f {dir}/.key-{t}.new {dir}/key-{t}
mv -f {dir}/.hdr-{t}.new {dir}/hdr-{t}
echo "key-{t} on hr-staging-receiver: $(wc -c < {dir}/key-{t}) bytes"
'''
PUSH_SECRET = '''umask 077
install -d -m 0700 {dir}
IFS= read -r secret || true
IFS= read -r id || true
[[ "$secret" =~ ^whsec_[A-Za-z0-9+/]{{43}}=$ ]] || {{ unset secret; echo "not a signing secret on standard input" >&2; exit 3; }}
[[ "$id" =~ ^[0-9a-f-]{{36}}$ ]] || {{ unset secret; echo "not an endpoint id on standard input" >&2; exit 3; }}
printf '%s' "$secret" > {dir}/.secret-{name}.new
unset secret
printf '%s' "$id" > {dir}/.endpoint-{name}.new
mv -f {dir}/.secret-{name}.new {dir}/secret-{name}
mv -f {dir}/.endpoint-{name}.new {dir}/endpoint-{name}
echo "secret-{name} and endpoint-{name} on hr-staging-receiver"
'''
PUSH_COOKIE = '''umask 077
install -d -m 0700 {dir}
IFS= read -r line || true
[[ "$line" =~ ^cookie\\ =\\ \\"__Host-hr_session=[A-Za-z0-9._~+/=-]+\\"$ ]] || {{ unset line; echo "not a cookie line on standard input" >&2; exit 3; }}
printf '%s\\n' "$line" > {dir}/.console.curlrc.new
unset line
mv -f {dir}/.console.curlrc.new {dir}/console.curlrc
echo "console.curlrc on hr-staging-receiver"
'''


def remote(host, script, stdin, what):
    result = gdlib.ssh(host, script, stdin=stdin)
    if result.returncode != 0:
        gdlib.print_remote(result)
        raise GdError(f'{what} on {host} failed (exit {result.returncode})')
    gdlib.print_remote(result)


# ==================== store commands ====================

def cmd_init(_):
    gdlib.private_dir(gdlib.values_dir(), create=True)
    gdlib.private_dir(gdlib.run_root())
    print(f'run root {gdlib.run_root()} and values directory {gdlib.values_dir()}: private (0700)')
    return 0


def cmd_put(args):
    name = gdlib.check_name(args.name)
    if name not in gdlib.MAINTAINER_VALUES:
        return gdlib.fail(f'{name} is not a value the maintainer writes ({", ".join(gdlib.MAINTAINER_VALUES)})', 2)
    first = getpass.getpass(f'{name} (not echoed): ')
    second = getpass.getpass(f'{name} again: ')
    if first != second:
        return gdlib.fail('the two entries differ; nothing written')
    if not first or any(ord(c) < 32 or ord(c) == 127 for c in first):
        return gdlib.fail('empty, or a control character; nothing written')
    gdlib.write_value(name, first, replace=args.replace, event='put')
    return 0


def cmd_list(_):
    for name in gdlib.names():
        info = os.lstat(gdlib.value_path(name))
        print(f'{name} {gdlib.datetime.fromtimestamp(info.st_mtime, gdlib.timezone.utc):%Y-%m-%dT%H:%M:%SZ}')
    return 0


def cmd_delete(args):
    directory = gdlib.private_dir(gdlib.values_dir())
    if args.all:
        targets = sorted(entry.name for entry in os.scandir(directory))
    else:
        targets = [gdlib.check_name(name) for name in args.names]
    deleted = 0
    for name in targets:
        path = directory / name
        if os.path.lexists(path):
            if os.path.isdir(path) and not os.path.islink(path):
                raise GdError(f'{name} is a directory; not deleted')
            os.unlink(path)
            deleted += 1
            gdlib.log('deleted', name)
    remaining = sorted(entry.name for entry in os.scandir(directory))
    print(f'deleted {deleted} files at {gdlib.utc_now()}; remaining: {", ".join(remaining) if remaining else "none"}')
    return 0


# ==================== receiver pipes ====================

def cmd_push_keys(args):
    for tenant in args.tenant or gdlib.TENANTS:
        key = gdlib.read_value(f'key-{tenant}')
        if not gdlib.API_KEY.fullmatch(key):
            return gdlib.fail(f'key-{tenant} is not an API key (hr_live_<12>_<43>); not pushed')
        remote('hr-staging-receiver', PUSH_KEY.format(dir=RECEIVER, t=tenant), (key + '\n').encode(), f'key-{tenant}')
    return 0


def cmd_push_cookie(_):
    cookie = gdlib.read_value('cookie-gd-owner')
    if not gdlib.re.fullmatch(COOKIE_VALUE, cookie):
        return gdlib.fail('cookie-gd-owner has a character outside the cookie alphabet; not pushed')
    line = f'cookie = "__Host-hr_session={cookie}"\n'
    remote('hr-staging-receiver', PUSH_COOKIE.format(dir=RECEIVER), line.encode(), 'console.curlrc')
    return 0


# ==================== endpoint secrets ====================

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def api_call(opener, method, url, key):
    request = urllib.request.Request(url, method=method, data=b'' if method == 'POST' else None,
                                     headers={'X-Api-Key': key, 'Accept': 'application/json'})
    what = f'{method} {urllib.parse.urlsplit(url).path}'
    try:
        with opener.open(request, timeout=30) as response:
            return json.loads(response.read(1 << 20))
    except urllib.error.HTTPError as error:
        raise GdError(f'{what} answered HTTP {error.code}') from None
    except urllib.error.URLError as error:
        if isinstance(error.reason, ssl.SSLCertVerificationError):
            raise GdError('TLS certificate verification failed') from None
        raise GdError(f'{what} failed: {type(error.reason).__name__}') from None
    except (ValueError, OSError) as error:
        raise GdError(f'{what} failed: {type(error).__name__}') from None


def endpoint_by_name(endpoints, name):
    found = [e for e in endpoints
             if urllib.parse.parse_qs(urllib.parse.urlsplit(str(e.get('url', ''))).query).get('ep') == [name]]
    if len(found) != 1:
        raise GdError(f'{len(found)} endpoints of the project are named ep={name}; expected 1')
    endpoint_id = str(found[0].get('id', ''))
    if not gdlib.re.fullmatch(r'[0-9a-f-]{36}', endpoint_id):
        raise GdError(f'endpoint {name} has no usable id')
    return endpoint_id


def cmd_rotate(args):
    origin = urllib.parse.urlsplit(args.api)
    if (origin.scheme != 'https' or not origin.hostname or origin.path not in ('', '/') or origin.query
            or origin.fragment or origin.username or origin.password):
        return gdlib.fail('--api must be an https:// origin', 2)
    if args.api.rstrip('/') != API and origin.hostname not in ('127.0.0.1', 'localhost'):
        return gdlib.fail(f'--api must be {API} (or a loopback origin for a local test)', 2)
    base = args.api.rstrip('/')
    context = ssl.create_default_context()
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    opener = urllib.request.build_opener(urllib.request.HTTPSHandler(context=context), NoRedirect,
                                         urllib.request.ProxyHandler({}))
    for name in args.endpoint or list(gdlib.ENDPOINTS):
        tenant = gdlib.ENDPOINTS[name]
        key = gdlib.read_value(f'key-{tenant}')
        listing = api_call(opener, 'GET', f'{base}/v1/endpoints?page=0&size=100', key)
        endpoint_id = endpoint_by_name(listing.get('endpoints', []) if isinstance(listing, dict) else [], name)
        rotated = api_call(opener, 'POST', f'{base}/v1/endpoints/{endpoint_id}/rotate-secret', key)
        secret = str(rotated.get('signingSecret', '')) if isinstance(rotated, dict) else ''
        if not gdlib.SIGNING_SECRET.fullmatch(secret) or rotated.get('id') != endpoint_id:
            raise GdError(f'the rotation of {name} answered no signing secret of the documented form')
        gdlib.write_value(f'secret-{name}', secret, replace=True)
        remote('hr-staging-receiver', PUSH_SECRET.format(dir=RECEIVER, name=name),
               f'{secret}\n{endpoint_id}\n'.encode(), f'secret-{name}')
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    commands = parser.add_subparsers(dest='command', required=True)
    commands.add_parser('init').set_defaults(run=cmd_init)
    put = commands.add_parser('put')
    put.add_argument('name')
    put.add_argument('--replace', action='store_true', help='replace an existing value (the old file is deleted)')
    put.set_defaults(run=cmd_put)
    commands.add_parser('list').set_defaults(run=cmd_list)
    delete = commands.add_parser('delete')
    group = delete.add_mutually_exclusive_group(required=True)
    group.add_argument('names', nargs='*', default=[])
    group.add_argument('--all', action='store_true')
    delete.set_defaults(run=cmd_delete)
    keys = commands.add_parser('push-keys')
    keys.add_argument('--tenant', action='append', choices=gdlib.TENANTS)
    keys.set_defaults(run=cmd_push_keys)
    commands.add_parser('push-cookie').set_defaults(run=cmd_push_cookie)
    rotate = commands.add_parser('rotate-endpoint-secrets')
    rotate.add_argument('--endpoint', action='append', choices=list(gdlib.ENDPOINTS))
    rotate.add_argument('--api', default=API, help=f'the machine API origin (default {API})')
    rotate.set_defaults(run=cmd_rotate)
    args = parser.parse_args(argv)
    try:
        return args.run(args)
    except GdError as error:
        return gdlib.fail(str(error), error.code)


if __name__ == '__main__':
    sys.exit(main())
