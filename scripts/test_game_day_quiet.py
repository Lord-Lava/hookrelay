"""No script of scripts/game-day/ prints a value (P11, item 3: "No secret value may ever appear in the
agent's terminal, output or transcript"). One value store is filled with a synthetic sentinel for
every value name the scripts know; each script then runs its main paths, successful and failing,
against local fakes (TLS API, IMAP, ssh, docker), and neither standard output nor standard error may
hold a sentinel or a derived form of one. gd-browser.py runs with a fake docker that misbehaves on
purpose: it prints sentinels, an error message with a link and an address, and writes stray files."""
import contextlib
import hashlib
import io
import os
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent / 'fixtures' / 'game-day'))
import case  # noqa: E402

fakes = case.fakes
gdlib = case.gdlib
browser = case.load('gd_browser_quiet', case.GAME_DAY / 'gd-browser.py')

LEAKY_DOCKER = r'''#!/usr/bin/env python3
import os, sys
args = sys.argv[1:]
if args[:1] != ['run']:
    sys.exit(0)
mounts = [args[i + 1] for i, a in enumerate(args) if a == '-v']
out = next(m.split(':')[0] for m in mounts if m.endswith(':/gd/out'))
inputs = {m.split(':')[1].rsplit('/', 1)[1]: m.split(':')[0] for m in mounts if ':/gd/in/' in m}
values = {name: open(path).read() for name, path in inputs.items()}
leak = ' '.join(values.values())
print('Error: page.goto: net::ERR_FAILED at ' + os.environ.get('GD_LEAK_LINK', '') + ' ' + leak)
print('gd-browser: ' + leak)
print('gd-browser: sign-in-owner passed')
print('gd-browser: new cookie ' + os.environ['GD_LEAK_COOKIE'])
with open(os.path.join(out, 'report'), 'w') as handle:
    handle.write('gd-owner: organizations gd-tenant-a; others: 0\n' + leak + '\ncookie ' + os.environ['GD_LEAK_COOKIE'] + '\n')
with open(os.path.join(out, 'state-gd-owner'), 'w') as handle:
    handle.write('{"cookies": [{"name": "__Host-hr_session", "value": "' + os.environ['GD_LEAK_COOKIE'] + '"}], "origins": []}')
with open(os.path.join(out, 'cookie-gd-owner'), 'w') as handle:
    handle.write(os.environ['GD_LEAK_COOKIE'])
with open(os.path.join(out, 'stray'), 'w') as handle:
    handle.write(leak)
sys.exit(0)
'''


class GdQuietTest(case.GameDayCase):

    def setUp(self):
        super().setUp()
        self.init_values()
        self.bin, self.fake_env = fakes.fake_bin(self.tmp / 'fake')
        self.tls = fakes.tls_material(self.tmp)
        self.address = {label: self.put(f'{label}-address', f'{label}-{case.token(6).lower()}@mailbox.example.invalid')
                        for label in gdlib.USERS}
        for label in gdlib.USERS:
            self.put(f'{label}-password', case.token(24))
        self.put('mailbox-user', f'synthetic-{case.token(6).lower()}@mailbox.example.invalid')
        self.put('mailbox-password', case.token(24))
        self.keys = {t: self.put(f'key-{t}', case.api_key()) for t in gdlib.TENANTS}
        self.put('cookie-gd-owner', case.token(48))
        self.kc = self.put('kc-admin-password', case.token(43))
        self.fake_env['FAKE_KC_PASSWORD_SHA256'] = hashlib.sha256(self.kc.encode()).hexdigest()
        self.link = self.remember('link', 'https://app.staging.hook-relay.dev/invitations/accept#token=hri_' + case.token(43))

    def test_givenSentinelsEverywhere_whenEveryScriptRuns_thenNoneIsPrinted(self):
        # Given: the machine API and the mailbox
        ids = {name: f'0a0a0a0a-0000-4000-8000-00000000000{i}' for i, name in enumerate(gdlib.ENDPOINTS)}
        secrets = {name: self.remember(f'secret-{name}', case.signing_secret()) for name in gdlib.ENDPOINTS}
        endpoints = {self.keys[t]: [{'id': ids[n], 'url': f'https://receiver.example.invalid/hook/ok?ep={n}'}
                                    for n, tenant in gdlib.ENDPOINTS.items() if tenant == t] for t in gdlib.TENANTS}
        api = fakes.FakeApi(self.tls['cert'], self.tls['key'], endpoints, {ids[n]: s for n, s in secrets.items()})
        self.addCleanup(api.close)
        imap = fakes.FakeImap(self.tls['cert'], self.tls['key'], self.sentinels['mailbox-user'], self.sentinels['mailbox-password'],
                              [(datetime.now(timezone.utc), fakes.invitation_message(self.address['gd-member'], self.link))])
        self.addCleanup(imap.close)
        self.put('mailbox-host', f'localhost:{imap.port}')
        trusted = dict(self.fake_env, SSL_CERT_FILE=self.tls['ca'])
        since = datetime.now(timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')
        runs = [
            ('gd-values.py', ['list'], {}),
            ('gd-values.py', ['push-keys'], self.fake_env),
            ('gd-values.py', ['push-cookie'], self.fake_env),
            ('gd-values.py', ['rotate-endpoint-secrets', '--api', api.url], trusted),
            ('gd-values.py', ['rotate-endpoint-secrets', '--api', api.url], self.fake_env),  # TLS refused
            ('gd-mailbox.py', ['fetch', '--purpose', 'invitation', '--recipient', 'gd-member', '--since', since,
                               '--timeout', '5', '--interval', '0.5'], trusted),
            ('gd-mailbox.py', ['fetch', '--purpose', 'invitation', '--recipient', 'gd-owner', '--since', since,
                               '--timeout', '1', '--interval', '0.5'], trusted),  # nothing for gd-owner
            ('gd-keycloak.py', ['kcadm', '--', 'get', 'users', '-r', 'hookrelay', '-q', 'username=gd-'],
             dict(self.fake_env, FAKE_KCADM_OUTPUT=f'[{{"email": "{self.address["gd-owner"]}"}}]')),
            ('gd-keycloak.py', ['configure-realm'], self.fake_env),
            ('gd-keycloak.py', ['kcadm', '--', 'get', 'users', '-r', 'master'], dict(self.fake_env, FAKE_KC_PASSWORD_SHA256='x')),  # sign-in fails
            ('gd-keycloak.py', ['delete-admin'], self.fake_env),
            ('gd-keycloak.py', ['create-admin'], self.fake_env),
        ]
        codes = []

        # When
        for script, arguments, env in runs:
            with self.subTest(script=script, command=arguments[0]):
                result = self.run_script(script, *arguments, env=env)
                codes.append(result.returncode)
        self.remember('kc-admin-password-new', self.read(self.values / 'kc-admin-password'))
        self.remember('link-invitation', self.read(self.values / 'link-invitation'))
        leak = self.tmp / 'leak.txt'
        leak.write_text(f'a transcript line with {self.keys["b"]} in it\n')
        self.env['GD_ROOT'] = str(self.root)
        hygiene = [self.run_script('gd-hygiene.py', str(self.root / 'values.log')).returncode,
                   self.run_script('gd-hygiene.py', str(leak)).returncode]

        # Then
        self.assertEqual(codes, [0, 0, 0, 0, 1, 0, 3, 0, 0, 1, 0, 0])
        self.assertEqual(hygiene, [0, 1])

    def test_givenLeakyRunner_whenBrowserStep_thenOnlyFixedRedactedLinesAndAllowedOutputs(self):
        # Given: a fake docker that prints every input value and an error message with a link
        (self.bin / 'docker').write_text(LEAKY_DOCKER)
        cookie = self.remember('new-cookie', case.token(48))
        self.put('state-gd-owner', '{"cookies": [], "origins": []}')
        environment = dict(self.fake_env, GD_ROOT=str(self.root), GD_LEAK_LINK=self.link, GD_LEAK_COOKIE=cookie)
        printed = io.StringIO()

        # When
        with mock.patch.dict(os.environ, environment), mock.patch.object(browser, 'installed_playwright', return_value='1.65.2'), \
                contextlib.redirect_stdout(printed), contextlib.redirect_stderr(printed):
            code = browser.run_step('sign-in-owner')

        # Then
        result = subprocess.CompletedProcess(['gd-browser'], code, printed.getvalue(), '')
        self.assertQuiet(result)
        self.assertEqual(code, 0, printed.getvalue())
        self.assertIn('gd-browser: gd-owner: organizations gd-tenant-a; others: 0', printed.getvalue())
        self.assertIn('gd-browser: sign-in-owner passed', printed.getvalue())
        self.assertNotIn('ERR_FAILED', printed.getvalue())
        self.assertTrue(self.read(self.values / 'cookie-gd-owner') == cookie, 'the new cookie was captured')
        self.assertFalse((self.values / 'stray').exists())
        self.assertEqual([p.name for p in self.root.iterdir() if p.name.startswith('browser-out-')], [])


if __name__ == '__main__':
    import unittest
    unittest.main()
