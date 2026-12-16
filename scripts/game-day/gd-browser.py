#!/usr/bin/env python3
"""Runs one headless browser step of the delegated conductor (staging-game-day.md, section 1,
Delegated conductor (P11), item 3, "Headless browser") in the pinned Playwright image.

  gd-browser.py STEP [--tenant T]... [--organization gd-tenant-X]...

  sign-in-owner          gd-owner signs in; captures state-gd-owner and cookie-gd-owner (the console
                         loop's session cookie; gd-values.py push-cookie sends it to the receiver)
  sign-in-member         gd-member signs in; captures state-gd-member
  sa1-new-sign-in        S-A1: a new sign-in of gd-owner after Keycloak's start (nothing kept)
  rekey                  section 20: per tenant, revoke the project's API keys and create one; captures
                         key-T (gd-values.py push-keys sends them to the receiver)
  sa4-invite             S-A4: gd-owner invites gd-member to gd-tenant-a as a developer
  sa4-accept             S-A4: gd-member opens link-invitation (gd-mailbox.py), signs in and accepts
  sa4-lower              S-A4: gd-owner lowers gd-member to viewer while gd-member's write form is open;
                         the write must be refused
  sa4-remove             S-A4: gd-owner removes gd-member; gd-member's next page and the audit log
  deactivate             S-A5 and the cleanup: gd-owner deactivates --organization (exact names)
  ga3-check              G-A3 (P8): gd-owner's next page through Keycloak without a password prompt
  ga2-admin-console      G-A2: tmp-admin signs in to the admin console through the agent's SSH tunnel
                         (http://localhost:8081; the container uses the host's network for this step)
  delete-account-owner, delete-account-member   the cleanup's account deletions (step F.7)

The container runs as the caller's user with no capability, a read-only root file system and its
own tmpfs; it mounts the step's input value files one by one, read-only, the browser directory and
frontend/node_modules read-only, and one fresh 0700 output directory outside any repository. Trace,
video, screenshots and HAR are off (browser/playwright.gd.config.ts). Only the reporter's lines and
the step's observation lines are printed, each checked against a fixed pattern and redacted; output
files are moved into the value store (0600, superseded files deleted). Exit 0 when the step passed,
1 when it failed (with its fixed code), 2 on a usage or precondition error.
"""
import argparse
import json
import os
import re
import secrets
import shutil
import stat
import subprocess
import sys
from pathlib import Path

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import gdlib  # noqa: E402
from gdlib import GdError  # noqa: E402

ROOT = HERE.parents[1]
BROWSER = HERE / 'browser'
NODE_MODULES = ROOT / 'frontend' / 'node_modules'
CONFIG = '/gd/browser/playwright.gd.config.ts'
APP = 'https://app.staging.hook-relay.dev'
AUTH = 'https://auth.staging.hook-relay.dev'
ADMIN_CONSOLE = 'http://localhost:8081/admin/master/console/'
OWNER = ('gd-owner-address', 'gd-owner-password')
MEMBER = ('gd-member-address', 'gd-member-password')
# step: (required inputs, optional inputs, outputs). Outputs `key-*` follow --tenant.
STEPS = {
    'sign-in-owner': (OWNER, (), ('state-gd-owner', 'cookie-gd-owner')),
    'sign-in-member': (MEMBER, (), ('state-gd-member',)),
    'sa1-new-sign-in': (OWNER, (), ()),
    'rekey': (('state-gd-owner', *OWNER), (), ('state-gd-owner',)),
    'sa4-invite': (('state-gd-owner', *OWNER, 'gd-member-address'), (), ('state-gd-owner',)),
    'sa4-accept': (('link-invitation', *MEMBER), (), ('state-gd-member',)),
    'sa4-lower': (('state-gd-owner', *OWNER, 'state-gd-member', *MEMBER), (),
                  ('state-gd-owner', 'state-gd-member', 'unexpected-key')),
    'sa4-remove': (('state-gd-owner', *OWNER, 'state-gd-member', *MEMBER), (), ('state-gd-owner',)),
    'deactivate': (('state-gd-owner', *OWNER), (), ('state-gd-owner',)),
    'ga3-check': (('state-gd-owner',), (), ('state-gd-owner',)),
    'ga2-admin-console': (('kc-admin-password',), (), ()),
    'delete-account-owner': (('state-gd-owner', *OWNER), (), ()),
    'delete-account-member': (('state-gd-member', *MEMBER), (), ()),
}
# Lines that may be printed: the reporter's and the observations', without '@', '#', '?', '%' or '&'.
LINE = re.compile(r'[][A-Za-z0-9 :;._,()=/+\'-]{1,300}')
MAX_OUTPUT = 1 << 20


def playwright_image():
    """PLAYWRIGHT_IMAGE of scripts/verify-dashboard-e2e.py (by digest), read without importing it."""
    text = (ROOT / 'scripts' / 'verify-dashboard-e2e.py').read_text(encoding='utf-8')
    match = re.search(r"^PLAYWRIGHT_IMAGE = '(mcr\.microsoft\.com/playwright:v[0-9.]+-noble@sha256:[0-9a-f]{64})'$", text, re.M)
    if match is None:
        raise GdError('scripts/verify-dashboard-e2e.py has no digest-pinned PLAYWRIGHT_IMAGE', 2)
    return match.group(1)


def installed_playwright(node_modules=NODE_MODULES):
    try:
        return json.loads((node_modules / '@playwright' / 'test' / 'package.json').read_text())['version']
    except (OSError, ValueError, KeyError):
        return None


def container_user():
    """The container user that is the caller on the host: the caller's UID and GID with a rootful daemon;
    root inside the container with rootless Docker, whose container root maps to the daemon's user (a
    non-zero container user would map to a subordinate ID that cannot read the 0600 input files)."""
    try:
        info = subprocess.run(['docker', 'info', '--format', '{{json .SecurityOptions}}'], capture_output=True,
                              text=True, timeout=60, check=False)
    except subprocess.TimeoutExpired:
        raise GdError('docker info timed out', 2) from None
    if info.returncode != 0:
        raise GdError('docker info failed; is the daemon running?', 2)
    if 'name=userns' in info.stdout:
        raise GdError('the Docker daemon remaps user namespaces (userns-remap): the container could not read '
                      'the 0600 input files; use a rootful daemon without it, or rootless Docker', 2)
    return '0:0' if 'rootless' in info.stdout else f'{os.getuid()}:{os.getgid()}'


def docker_command(step, inputs, out_dir, *, image, network, settings, config=CONFIG, name=None, extra_mounts=(), user=None):
    """The docker run of one step: inputs are (value name, host path) pairs, mounted one by one, read-only."""
    command = ['docker', 'run', '--rm', '--name', name or f'gd-browser-{step}-{secrets.token_hex(4)}',
               '--user', user or f'{os.getuid()}:{os.getgid()}', '--log-driver', 'none',
               '--read-only', '--tmpfs', '/tmp:rw,exec,nosuid,size=1g',
               '--shm-size', '1g', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges:true',
               '--pids-limit', '1024', '--memory', '3g', '--network', network,
               '-v', f'{BROWSER}:/gd/browser:ro', '-v', f'{NODE_MODULES}:/gd/node_modules:ro']
    for value, path in inputs:
        command += ['-v', f'{path}:/gd/in/{value}:ro']
    command += ['-v', f'{out_dir}:/gd/out', *extra_mounts]
    for key, value in {'HOME': '/tmp', 'CI': '1', 'GD_STEP': step, **settings}.items():
        command += ['-e', f'{key}={value}']
    command += ['-w', '/gd/browser', image, 'node', '/gd/node_modules/@playwright/test/cli.js', 'test', '--config', config]
    return command


def collect(out_dir, allowed):
    """Moves the step's output files into the value store; returns the observation lines."""
    lines, refused = [], 0
    for entry in sorted(os.scandir(out_dir), key=lambda e: e.name):
        data, usable = b'', False
        try:
            descriptor = os.open(entry.path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        except OSError:
            descriptor = None
        if descriptor is not None:
            with os.fdopen(descriptor, 'rb') as handle:
                info = os.fstat(handle.fileno())
                usable = stat.S_ISREG(info.st_mode) and info.st_uid == os.geteuid() and info.st_size <= MAX_OUTPUT
                data = handle.read(MAX_OUTPUT + 1) if usable else b''
        if os.path.isdir(entry.path) and not os.path.islink(entry.path):
            shutil.rmtree(entry.path, ignore_errors=True)
        else:
            os.unlink(entry.path)
        if usable and entry.name == 'report':
            lines = data.decode('utf-8', errors='replace').splitlines()
        elif usable and entry.name in allowed and data:
            gdlib.write_value(entry.name, data, replace=True)
        else:
            refused += 1
    if refused:
        lines.append(f'{refused} unexpected output file(s) deleted unread')
    return lines


def show(lines, values):
    shown = dropped = 0
    for line in lines:
        line = gdlib.redact(line.rstrip('\r'), values)
        if LINE.fullmatch(line):
            print(f'gd-browser: {line}' if not line.startswith('gd-browser: ') else line, flush=True)
            shown += 1
        else:
            dropped += 1
    if dropped:
        print(f'gd-browser: {dropped} line(s) not shown (outside the fixed pattern)', flush=True)
    return shown


def run_step(step, *, tenants=(), organizations=(), network=None, config=CONFIG, app=APP, auth=AUTH,
             admin_console=ADMIN_CONSOLE, extra_mounts=(), timeout=900):
    required, optional, outputs = STEPS[step]
    if shutil.which('docker') is None:
        raise GdError('docker is required', 2)
    image = playwright_image()
    installed = installed_playwright()
    if installed is None or f':v{installed}-' not in image:
        raise GdError(f'frontend/node_modules has @playwright/test {installed or "missing"} but the image is '
                      f'{image.split("@")[0]}; run npm ci --ignore-scripts in frontend/ first', 2)
    inputs = []
    for value in required:
        gdlib.read_bytes(value)
        inputs.append((value, gdlib.value_path(value)))
    for value in optional:
        if gdlib.exists(value):
            gdlib.read_bytes(value)
            inputs.append((value, gdlib.value_path(value)))
    allowed = set(outputs) | {f'key-{tenant}' for tenant in tenants if step == 'rekey'}
    settings = {'GD_APP_URL': app, 'GD_AUTH_URL': auth}
    if step == 'rekey':
        settings['GD_TENANTS'] = ','.join(tenants)
    if step == 'deactivate':
        settings['GD_ORGANIZATIONS'] = ','.join(organizations)
    if step == 'ga2-admin-console':
        settings['GD_ADMIN_CONSOLE_URL'] = admin_console
    network = network or ('host' if step == 'ga2-admin-console' else 'bridge')
    root = gdlib.private_dir(gdlib.run_root())
    out_dir = root / f'browser-out-{secrets.token_hex(6)}'
    os.mkdir(out_dir, 0o700)
    name = f'gd-browser-{step}-{secrets.token_hex(4)}'
    try:
        command = docker_command(step, inputs, out_dir, image=image, network=network, settings=settings,
                                 config=config, name=name, extra_mounts=extra_mounts, user=container_user())
        try:
            result = subprocess.run(command, capture_output=True, timeout=timeout, check=False)
        except subprocess.TimeoutExpired:
            result = None
        finally:
            try:
                subprocess.run(['docker', 'rm', '-f', name], capture_output=True, check=False, timeout=120)
            except subprocess.TimeoutExpired:
                raise GdError(f'docker rm -f {name} timed out; remove the container before going on') from None
        reporter = [line for line in (result.stdout.decode('utf-8', 'replace').splitlines() if result else [])
                    if line.startswith('gd-browser: ')]
        observations = collect(out_dir, allowed)
        values = gdlib.known_values()  # after collect(): the step's own new values are redacted too
        show(observations, values)
        show(reporter, values)
        if result is None:
            raise GdError(f'step {step} timed out after {timeout} s; container removed')
        if result.returncode != 0 or not any(line == f'gd-browser: {step} passed' for line in reporter):
            raise GdError(f'step {step} did not pass (exit {result.returncode})')
        return 0
    finally:
        shutil.rmtree(out_dir, ignore_errors=True)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    parser.add_argument('step', choices=sorted(STEPS))
    parser.add_argument('--tenant', action='append', choices=gdlib.TENANTS, help='rekey: the tenants (default a to d)')
    parser.add_argument('--organization', action='append', choices=[f'gd-tenant-{t}' for t in gdlib.TENANTS],
                        help='deactivate: the organizations (required)')
    args = parser.parse_args(argv)
    if args.step == 'deactivate' and not args.organization:
        return gdlib.fail('deactivate needs --organization', 2)
    try:
        return run_step(args.step, tenants=tuple(dict.fromkeys(args.tenant or gdlib.TENANTS)),
                        organizations=tuple(dict.fromkeys(args.organization or ())))
    except GdError as error:
        return gdlib.fail(str(error), error.code)


if __name__ == '__main__':
    sys.exit(main())
