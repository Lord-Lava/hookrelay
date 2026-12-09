#!/usr/bin/env python3
"""Verify the TLS trust store of a built hookrelay-postgres image (deploy/postgres/Dockerfile, v0.1.1).

v0.1.0 shipped without a CA bundle: the official postgres:18.7 base installs none and pgBackRest
does not depend on one, so every archive-push and backup to Azure Blob Storage failed with
"unable to verify certificate presented by ...: [20] unable to get local issuer certificate". The
CI and local drills use a posix repository and never exercised TLS. Standard library only.

Every check runs a container of the FINAL image as its runtime user (uid 999), with a read-only root
file system, no capability and no-new-privileges, as deploy/compose.prod.yml runs it; the offline
checks also run without a network:
  ca-package              dpkg reports ca-certificates installed
  ca-bundle-readable      /etc/ssl/certs/ca-certificates.crt is a non-empty, world-readable file that
                          uid 999 can read
  ca-bundle-certificates  it holds at least 100 certificates and OpenSSL parses all of them
  tls-chain-ca-file       the committed chain of Azure Blob Storage (scripts/fixtures/azure-blob-storage,
                          public certificates only) verifies against the bundle for a *.blob.core.windows.net
                          name, at the fixed time VERIFY_AT (deterministic, offline)
  tls-chain-default-store the same chain verifies through OpenSSL's default locations, which pgBackRest
                          used in v0.1.0 (no repo1-storage-ca-file); v0.1.0 fails it with error 20
  tls-hostname-mismatch   negative control: the chain is refused for another host name (error 62)
  pgbackrest-ca-config    render-pgbackrest.sh writes repo1-storage-verify-tls=y and
                          repo1-storage-ca-file=/etc/ssl/certs/ca-certificates.crt for an Azure repository
  pgbackrest-rejects-untrusted
                          pgBackRest refuses a self-signed TLS server on loopback ([18]): verification is on
  pgbackrest-repo-path    render-pgbackrest.sh writes repo1-path=/hookrelay for an Azure repository without
                          HOOKRELAY_PGBACKREST_REPO_PATH, the setting's value with it, and refuses a path
                          with a .. segment (maintainer decision of 2026-12-09: a new repository path)
--live-tls HOST (optional; HOST is a primary Blob endpoint <account>.blob.core.windows.net; needs
outbound HTTPS, never behind a TLS-inspecting proxy) adds:
  live-tls-openssl        openssl s_client -verify_return_error to HOST:443 with the bundle
  live-tls-pgbackrest     pgBackRest lists an Azure repository on HOST with a placeholder SAS: any HTTP
                          status from Azure (403 for the placeholder) proves the TLS handshake was
                          verified; a CryptoError fails
A live check whose host cannot be resolved or reached, or does not answer within its timeout, is
reported as [SKIP] (not verified), never as passed.
Exit status: 0 when every check passes (skips allowed), 1 on a failure, 2 on a usage problem.
"""
import argparse
import hashlib
import re
import secrets
import shutil
import ssl
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
FIXTURES = Path(__file__).resolve().parent / 'fixtures' / 'azure-blob-storage'
BUNDLE = '/etc/ssl/certs/ca-certificates.crt'
MINIMUM_CERTIFICATES = 100
RUNTIME_USER = '999:999'
# 2026-12-01T00:00:00Z: inside the validity of the leaf (2026-11-06 to 2027-02-14), both
# intermediates (to 2029) and DigiCert Global Root G2 (to 2038).
VERIFY_AT = 1796083200
VERIFY_HOST = 'hookrelaybackups.blob.core.windows.net'
# SHA-256 fingerprints of the fixture certificates (DER), in file order. The leaf, intermediate and
# cross-signed root were presented by azureopendatastorage.blob.core.windows.net on 2026-12-06; the two
# CA certificates are byte-identical to Microsoft's AIA downloads (docs/operations/backup-restore.md).
FIXTURE_FINGERPRINTS = {
    'leaf.crt': ('9dd8f9af58ec299049a32a4f2209d3089b99196ad18f843617320c33c9f4aaf0',),
    'intermediates.crt': ('ea7a25255d111fc3ce4cb8fabe3adf9c27bbe6db203f955066bab4c5a71f3d08',
                          'ddcd1e8a20638d4aaff7201bb1d56452acd2c759f1686bdc38f73dd15732bdc2'),
}
CHECKS = ('ca-package', 'ca-bundle-readable', 'ca-bundle-certificates', 'tls-chain-ca-file',
          'tls-chain-default-store', 'tls-hostname-mismatch', 'pgbackrest-ca-config',
          'pgbackrest-rejects-untrusted', 'pgbackrest-repo-path')
LIVE_CHECKS = ('live-tls-openssl', 'live-tls-pgbackrest')
# The primary Blob endpoint of a storage account, the only form render-pgbackrest.sh can configure
# (repo1-azure-account must match ^[a-z0-9]{3,24}$).
BLOB_HOST = re.compile(r'^([a-z0-9]{3,24})\.blob\.core\.windows\.net$')
# Exit status of coreutils timeout(1) when it killed the command.
TIMED_OUT = 124
# Hosts that are not reachable: DNS or TCP failures of openssl s_client and pgBackRest.
UNREACHABLE = re.compile(r'(BIO_lookup|Name or service not known|Temporary failure in name resolution|'
                         r'No address associated|connect:errno|Connection refused|Network is unreachable|'
                         r'unable to get address|unable to connect|timeout|timed out)', re.IGNORECASE)
PASS, FAIL, SKIP = 'PASS', 'FAIL', 'SKIP'
# A repository path other than the default (docs/secrets.md, "Rotating the backup cipher passphrase").
REPOSITORY_PATH = '/hookrelay-202612'


# ==================== PURE HELPERS (scripts/test_verify_postgres_image.py) ====================

def pem_fingerprints(text):
    """SHA-256 fingerprints (hex, lower case) of the PEM certificates in text, in order."""
    blocks = re.findall(r'-----BEGIN CERTIFICATE-----\s.*?-----END CERTIFICATE-----', text, re.DOTALL)
    return tuple(hashlib.sha256(ssl.PEM_cert_to_DER_cert(block)).hexdigest() for block in blocks)


def fixture_problems(directory, expected=None):
    """Differences between the fixture files and their pinned fingerprints (empty = intact)."""
    problems = []
    for name, fingerprints in (expected or FIXTURE_FINGERPRINTS).items():
        path = Path(directory) / name
        if not path.is_file():
            problems.append(f'{name} is missing')
            continue
        text = path.read_text(encoding='ascii')
        if 'PRIVATE KEY' in text:
            problems.append(f'{name} contains a private key')
        actual = pem_fingerprints(text)
        if actual != tuple(fingerprints):
            problems.append(f'{name} fingerprints {actual}, expected {tuple(fingerprints)}')
    return problems


def storeutl_total(output):
    """The certificate count of `openssl storeutl -noout -certs`, or None."""
    match = re.search(r'^Total found: (\d+)$', output, re.MULTILINE)
    return int(match.group(1)) if match else None


def world_readable(mode):
    """True for a regular file's symbolic mode (stat %A) with the read bit for others."""
    return re.fullmatch(r'-[r-][w-][xsS-][r-][w-][xsS-]r[w-][xtT-]', mode) is not None


def classify_s_client(returncode, output):
    """PASS when s_client verified the server, SKIP when the host was unreachable or did not answer
    before timeout(1) killed s_client (status 124, often without output), else FAIL."""
    if returncode == 0 and re.search(r'^Verification: OK$', output, re.MULTILINE):
        return PASS
    if re.search(r'verify error|Verification error|certificate verify failed', output, re.IGNORECASE):
        return FAIL
    return SKIP if returncode == TIMED_OUT or UNREACHABLE.search(output) else FAIL


def blob_account(host):
    """The storage account of a primary Blob endpoint <account>.blob.core.windows.net, or None."""
    match = BLOB_HOST.match(host or '')
    return match.group(1) if match else None


def classify_pgbackrest(returncode, output):
    """pgBackRest against Azure with a placeholder SAS: an HTTP error means TLS was verified (PASS);
    a certificate error FAILs; an unreachable host, or a run that timeout(1) ended (exit 124, often
    with no output), is a SKIP."""
    if re.search(r'unable to verify certificate|CryptoError|\[095\]', output):
        return FAIL
    if re.search(r'HTTP request failed with [1-5][0-9]{2}\b', output):
        return PASS
    return SKIP if returncode == TIMED_OUT or UNREACHABLE.search(output) else FAIL


def repository_path_verdict(default, configured, invalid):
    """PASS when render-pgbackrest.sh wrote repo1-path=/hookrelay without the setting and
    REPOSITORY_PATH with it, and refused a path with a .. segment; each is (returncode, output)."""
    return PASS if (default == (0, 'repo1-path=/hookrelay')
                    and configured == (0, f'repo1-path={REPOSITORY_PATH}')
                    and invalid[0] != 0 and 'HOOKRELAY_PGBACKREST_REPO_PATH' in invalid[1]) else FAIL


def hardened_run(image, *command, network='none', mounts=(), environment=None, tmpfs=('/tmp',)):
    """docker run arguments for a container of image as compose.prod.yml runs PostgreSQL."""
    arguments = ['docker', 'run', '--rm', '--user', RUNTIME_USER, '--read-only', '--cap-drop', 'ALL',
                 '--security-opt', 'no-new-privileges', '--network', network]
    for path in tmpfs:
        arguments += ['--tmpfs', path]
    for source, target in mounts:
        arguments += ['-v', f'{source}:{target}:ro']
    for name, value in (environment or {}).items():
        arguments += ['-e', f'{name}={value}']
    return arguments + ['--entrypoint', 'bash', image, '-c', ' '.join(command)]


# ==================== CHECKS ====================

class Runner:
    def __init__(self, image):
        self.image = image
        self.results = []

    def shell(self, script, timeout=120, **options):
        result = subprocess.run(hardened_run(self.image, script, **options), text=True,
                                capture_output=True, timeout=timeout)
        return result.returncode, (result.stdout + result.stderr).strip()

    def report(self, name, outcome, detail):
        self.results.append((name, outcome))
        print(f'[{outcome}] {name}: {detail}', flush=True)


def verify_chain(extra):
    return (f'openssl verify -attime {VERIFY_AT} {extra} -untrusted /fixtures/intermediates.crt '
            f'/fixtures/leaf.crt')


def run_offline(runner, secrets_dir):
    fixtures = [(str(FIXTURES), '/fixtures')]
    code, out = runner.shell("dpkg-query -W -f='${db:Status-Abbrev}${Version}' ca-certificates")
    runner.report('ca-package', PASS if code == 0 and out.startswith('ii ') else FAIL,
                  f'dpkg-query ca-certificates: {out or "not installed"}')

    code, out = runner.shell(f'test -f {BUNDLE} -a -s {BUNDLE} && head -c 1 {BUNDLE} >/dev/null '
                             f"&& stat -L -c '%A %U' {BUNDLE} && id -u")
    lines = out.splitlines()
    readable = code == 0 and len(lines) == 2 and world_readable(lines[0].split()[0]) \
        and lines[1] == RUNTIME_USER.split(':')[0]
    runner.report('ca-bundle-readable', PASS if readable else FAIL,
                  f'as uid {RUNTIME_USER.split(":")[0]}: {" / ".join(lines)[-200:] or "no bundle"}')

    code, out = runner.shell(f"grep -c -e '-----BEGIN CERTIFICATE-----' {BUNDLE}; "
                             f'openssl storeutl -noout -certs {BUNDLE} 2>&1 | tail -n 1')
    lines = out.splitlines()
    count = int(lines[0]) if lines and lines[0].isdigit() else 0
    loaded = storeutl_total(out)
    runner.report('ca-bundle-certificates',
                  PASS if count >= MINIMUM_CERTIFICATES and loaded == count else FAIL,
                  f'{count} PEM certificates, OpenSSL loads {loaded} (at least {MINIMUM_CERTIFICATES})')

    code, out = runner.shell(verify_chain(f'-verify_hostname {VERIFY_HOST} -CAfile {BUNDLE}'), mounts=fixtures)
    runner.report('tls-chain-ca-file', PASS if code == 0 and out.endswith(': OK') else FAIL,
                  f'Azure Blob Storage chain, -CAfile {BUNDLE}, at {VERIFY_AT}: {out.splitlines()[-1] if out else ""}'
                  + ('' if code == 0 else f' ({first_error(out)})'))

    code, out = runner.shell(verify_chain(f'-verify_hostname {VERIFY_HOST}'), mounts=fixtures)
    runner.report('tls-chain-default-store', PASS if code == 0 and out.endswith(': OK') else FAIL,
                  'Azure Blob Storage chain through OpenSSL\'s default locations: '
                  + ('OK' if code == 0 else first_error(out)))

    code, out = runner.shell(verify_chain(f'-verify_hostname evil.example.com -CAfile {BUNDLE}'), mounts=fixtures)
    runner.report('tls-hostname-mismatch', PASS if code != 0 and 'hostname mismatch' in out else FAIL,
                  f'chain refused for evil.example.com: {first_error(out) or out[-120:]}')

    azure = {'HOOKRELAY_SECRETS_PATH': '/secrets', 'HOOKRELAY_PGBACKREST_AZURE_ACCOUNT': 'smokebackups'}
    pgbackrest_tmpfs = ('/tmp', '/run/pgbackrest:uid=999,gid=999,mode=0700')
    code, out = runner.shell("render-pgbackrest.sh && grep -E '^repo1-storage-' \"$PGBACKREST_CONFIG\"",
                             mounts=[(str(secrets_dir), '/secrets')], environment=azure, tmpfs=pgbackrest_tmpfs)
    expected = ['repo1-storage-verify-tls=y', f'repo1-storage-ca-file={BUNDLE}']
    runner.report('pgbackrest-ca-config', PASS if code == 0 and out.splitlines() == expected else FAIL,
                  f'rendered for an Azure repository: {out.splitlines() if out else "no repo1-storage-* setting"}')

    rendered = []
    for path in (None, REPOSITORY_PATH, '/hookrelay/../x'):
        environment = dict(azure) if path is None else {**azure, 'HOOKRELAY_PGBACKREST_REPO_PATH': path}
        rendered.append(runner.shell("render-pgbackrest.sh && grep -E '^repo1-path=' \"$PGBACKREST_CONFIG\"",
                                     mounts=[(str(secrets_dir), '/secrets')], environment=environment,
                                     tmpfs=pgbackrest_tmpfs))
    runner.report('pgbackrest-repo-path', repository_path_verdict(*rendered),
                  'without the setting, with ' + REPOSITORY_PATH + ' and with /hookrelay/../x: '
                  + ' / '.join(output.splitlines()[-1][-120:] if output else f'exit {code}' for code, output in rendered))

    # A throw-away self-signed server on loopback; bounded wait for its port (5 s), no fixed sleep.
    script = ("render-pgbackrest.sh && cd /tmp && openssl req -x509 -newkey rsa:2048 -nodes -keyout key "
              "-out crt -days 2 -subj /CN=127.0.0.1 2>/dev/null && "
              "{ openssl s_server -quiet -accept 127.0.0.1:8443 -cert crt -key key -www >/dev/null 2>&1 & } && "
              "for _ in $(seq 1 50); do (exec 3<>/dev/tcp/127.0.0.1/8443) 2>/dev/null && break; sleep 0.1; done; "
              "timeout 60 pgbackrest --stanza=hookrelay --repo1-azure-host=127.0.0.1 --repo1-azure-port=8443 "
              "--repo1-azure-uri-style=path repo-ls 2>&1 | head -n 1")
    code, out = runner.shell(script, mounts=[(str(secrets_dir), '/secrets')], environment=azure,
                             tmpfs=pgbackrest_tmpfs)
    refused = re.search(r'unable to verify certificate presented by .*\[18\]', out) is not None
    runner.report('pgbackrest-rejects-untrusted', PASS if refused else FAIL,
                  f'pgBackRest against a self-signed loopback server: {strip_log_prefix(out)[-160:]}')


def run_live(runner, secrets_dir, host):
    code, out = runner.shell(f'timeout 30 openssl s_client -brief -connect {host}:443 -servername {host} '
                             f'-verify_hostname {host} -verify_return_error -CAfile {BUNDLE} </dev/null',
                             network='bridge', timeout=60)
    outcome = classify_s_client(code, out)
    runner.report('live-tls-openssl', outcome,
                  f'{host}:443: ' + ('verified' if outcome == PASS else first_error(out) or out[-160:])
                  + (' (host unreachable: not verified)' if outcome == SKIP else ''))

    account = blob_account(host)
    environment = {'HOOKRELAY_SECRETS_PATH': '/secrets', 'HOOKRELAY_PGBACKREST_AZURE_ACCOUNT': account}
    # The first line of pgBackRest's output, and the exit status of timeout(1) or pgBackRest itself
    # (a pipe into head would report head's status and hide a timeout).
    code, out = runner.shell('render-pgbackrest.sh && { output=$(timeout 60 pgbackrest --stanza=hookrelay repo-ls 2>&1); '
                             'status=$?; printf \'%s\\n\' "${output%%$\'\\n\'*}"; exit "$status"; }',
                             network='bridge', timeout=120, mounts=[(str(secrets_dir), '/secrets')],
                             environment=environment, tmpfs=('/tmp', '/run/pgbackrest:uid=999,gid=999,mode=0700'))
    outcome = classify_pgbackrest(code, out)
    runner.report('live-tls-pgbackrest', outcome,
                  f'pgBackRest repo-ls on {host} with a placeholder SAS: {strip_log_prefix(out)[-200:]}'
                  + (' (host unreachable: not verified)' if outcome == SKIP else ''))


def first_error(output):
    for line in output.splitlines():
        if re.search(r'error \d+ at|Error|error:', line):
            return line.strip()[:200]
    return ''


def strip_log_prefix(output):
    return re.sub(r'^\S+ \S+ P00 +', '', output.splitlines()[0] if output else '')


def placeholder_secrets(directory):
    """A cipher passphrase and a placeholder SAS (never a real credential), readable by uid 999."""
    (directory / 'pgbackrest-repo1-cipher-pass').write_text(secrets.token_urlsafe(48) + '\n')
    (directory / 'pgbackrest-repo1-azure-key').write_text('sv=2025-11-05&sr=c&sig=placeholder\n')
    for path in directory.iterdir():
        path.chmod(0o444)
    directory.chmod(0o755)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--image', required=True, help='the hookrelay-postgres image to verify')
    parser.add_argument('--live-tls', metavar='HOST',
                        help='also verify TLS to this primary Blob endpoint, <account>.blob.core.windows.net')
    args = parser.parse_args(argv)
    if args.live_tls is not None and blob_account(args.live_tls) is None:
        print('--live-tls must be a primary Blob endpoint <account>.blob.core.windows.net whose account '
              'name is 3 to 24 lower-case letters or digits (the form render-pgbackrest.sh accepts)', flush=True)
        return 2
    if shutil.which('docker') is None:
        print('NOT VERIFIED: docker is required', flush=True)
        return 2
    problems = fixture_problems(FIXTURES)
    if problems:
        print('[FAIL] fixtures: ' + '; '.join(problems), flush=True)
        return 1
    runner = Runner(args.image)
    with tempfile.TemporaryDirectory(prefix='hookrelay-postgres-image-') as scratch:
        secrets_dir = Path(scratch) / 'secrets'
        secrets_dir.mkdir()
        placeholder_secrets(secrets_dir)
        Path(scratch).chmod(0o755)
        run_offline(runner, secrets_dir)
        if args.live_tls:
            run_live(runner, secrets_dir, args.live_tls)
        else:
            print('[SKIP] live-tls-openssl, live-tls-pgbackrest: not requested (--live-tls HOST)', flush=True)
    failed = [name for name, outcome in runner.results if outcome == FAIL]
    skipped = [name for name, outcome in runner.results if outcome == SKIP]
    print(f'{args.image}: {len(runner.results) - len(failed) - len(skipped)} passed, {len(failed)} failed'
          + (f', not verified: {", ".join(skipped)}' if skipped else ''), flush=True)
    return 1 if failed else 0


if __name__ == '__main__':
    sys.exit(main())
