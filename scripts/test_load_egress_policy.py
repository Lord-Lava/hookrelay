"""Tests of deploy/egress/load-egress-policy.sh: the policy's version marker (PR #48 review, comment 4).

The loader writes the SHA-256 of deploy/egress/hookrelay-egress.nft into the loaded table's comment,
and --verify-loaded compares the loaded table with the checkout's file, so deploy/bin/deploy.sh can
refuse a host that still runs an older policy. --print and --verify-loaded need no root and no
kernel: the verification runs against a fake `nft` first on PATH that prints a canned listing.
`nft -c` of the real batch runs in CI ("Parse the host egress policy with nftables").

Every run passes --docker-daemon-config with a file of the test's own, so the result never depends
on the Docker configuration of the machine that runs the tests (a CI runner whose daemon.json sets
"dns" made the loader refuse; PR #53).
"""
import hashlib
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
LOADER = REPOSITORY / 'deploy' / 'egress' / 'load-egress-policy.sh'
POLICY = REPOSITORY / 'deploy' / 'egress' / 'hookrelay-egress.nft'
CONFIG = REPOSITORY / 'deploy' / 'egress' / 'egress.conf.example'
PLACEHOLDER = 'hookrelay-egress-policy sha256:@POLICY_SHA256@'

# `nft list table inet hookrelay_egress` as nftables 1.0.9 prints it (abridged): {comment} is the
# table's comment line or nothing (a policy loaded before the marker existed).
LISTING = """table inet hookrelay_egress {{
{comment}\tset bogons_v4 {{
\t\ttype ipv4_addr
\t\tflags interval
\t}}
\tchain forward {{
\t\ttype filter hook forward priority filter - 10; policy accept;
\t\tiifname "hr-egress" jump from_egress
\t}}
}}
"""
FAKE_NFT = """#!/usr/bin/env bash
if [ "$*" = "list table inet hookrelay_egress" ] && [ -f "$FAKE_NFT_LISTING" ]; then
  cat "$FAKE_NFT_LISTING"
  exit 0
fi
echo "Error: No such file or directory; did you mean table 'filter' in family ip?" >&2
exit 1
"""


def digest(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


class LoadEgressPolicyTest(unittest.TestCase):

    def setUp(self):
        self.work = Path(tempfile.mkdtemp(prefix='load-egress-test-'))
        bin_dir = self.work / 'bin'
        bin_dir.mkdir()
        (bin_dir / 'nft').write_text(FAKE_NFT)
        (bin_dir / 'nft').chmod(0o755)
        self.listing = self.work / 'listing'
        self.daemon_config = self.work / 'daemon.json'
        self.environment = dict(os.environ, PATH=f'{bin_dir}:{os.environ["PATH"]}',
                                FAKE_NFT_LISTING=str(self.listing))

    def tearDown(self):
        subprocess.run(['rm', '-rf', str(self.work)], check=True)

    def run_loader(self, *arguments):
        return subprocess.run(['bash', str(LOADER), '--docker-daemon-config', str(self.daemon_config), *arguments],
                              capture_output=True, text=True, timeout=30, env=self.environment, check=False)

    def config_with_resolvers(self, resolvers):
        config = self.work / 'egress.conf'
        lines = [line for line in CONFIG.read_text(encoding='utf-8').splitlines()
                 if not line.startswith('HOOKRELAY_DNS_RESOLVERS_V4=')]
        config.write_text('\n'.join([*lines, f'HOOKRELAY_DNS_RESOLVERS_V4={resolvers}', '']), encoding='utf-8')
        return config

    def loaded(self, comment):
        self.listing.write_text(LISTING.format(comment=f'\tcomment "{comment}"\n' if comment else ''))

    # ==================== VERSION MARKER IN THE BATCH ====================

    def test_givenRepositoryPolicy_whenRead_thenItCarriesExactlyOnePlaceholderMarker(self):
        # Given
        text = POLICY.read_text(encoding='utf-8')

        # When
        count = text.count(PLACEHOLDER)

        # Then
        self.assertEqual(1, count)
        self.assertIn(f'\tcomment "{PLACEHOLDER}"\n', text)

    def test_givenPolicy_whenBatchPrinted_thenMarkerIsTheFileDigestAndNothingIsIncluded(self):
        # When
        result = self.run_loader('--print', '--config', str(CONFIG))

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn(f'\tcomment "hookrelay-egress-policy sha256:{digest(POLICY)}"\n', result.stdout)
        self.assertNotIn('@POLICY_SHA256@', result.stdout)
        self.assertNotIn('include "', result.stdout)
        self.assertIn('add element inet hookrelay_egress ssh_allowed_v4 { 203.0.113.10/32 }', result.stdout)

    # ==================== DOCKER DNS OVERRIDE ====================

    def test_givenDaemonConfigSettingDnsAndNoResolvers_whenBatchPrinted_thenRefusedNamingTheSetting(self):
        # Given
        self.daemon_config.write_text('{"dns": ["192.0.2.53"]}\n', encoding='utf-8')

        # When
        result = self.run_loader('--print', '--config', str(self.config_with_resolvers('')))

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn(f'{self.daemon_config} sets "dns": set HOOKRELAY_DNS_RESOLVERS_V4', result.stderr)
        self.assertEqual('', result.stdout)

    def test_givenLoaderWithoutTheOption_whenRead_thenItChecksTheHostDockerConfiguration(self):
        # Given
        text = LOADER.read_text(encoding='utf-8')

        # When
        defaults = [line for line in text.splitlines() if line.startswith('docker_daemon_config=')]

        # Then: the systemd unit, deploy.sh and verify-egress.sh pass no option and must keep the host's file
        self.assertEqual(['docker_daemon_config=/etc/docker/daemon.json'], defaults)

    def test_givenDaemonConfigSettingDnsAndMatchingResolvers_whenBatchPrinted_thenResolversAdmitted(self):
        # Given
        self.daemon_config.write_text('{"dns": ["192.0.2.53"]}\n', encoding='utf-8')

        # When
        result = self.run_loader('--print', '--config', str(self.config_with_resolvers('192.0.2.53')))

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('192.0.2.53', result.stdout)

    def test_givenPolicyWithoutOrWithTwoMarkers_whenBatchPrinted_thenRefused(self):
        text = POLICY.read_text(encoding='utf-8')
        variants = {
            'no marker': text.replace(f'\tcomment "{PLACEHOLDER}"\n', ''),
            'two markers': text.replace(f'\tcomment "{PLACEHOLDER}"\n', f'\tcomment "{PLACEHOLDER}"\n# {PLACEHOLDER}\n'),
        }
        for label, variant in variants.items():
            with self.subTest(label):
                # Given
                self.assertNotEqual(text, variant)
                policy = self.work / f'{label.replace(" ", "-")}.nft'
                policy.write_text(variant)

                # When
                result = self.run_loader('--print', '--config', str(CONFIG), '--policy', str(policy))

                # Then
                self.assertEqual(1, result.returncode)
                self.assertIn('version marker', result.stderr)
                self.assertEqual('', result.stdout)

    # ==================== LOADED POLICY VERIFICATION ====================

    def test_givenLoadedTableWithTheFileDigest_whenVerified_thenAccepted(self):
        # Given
        self.loaded(f'hookrelay-egress-policy sha256:{digest(POLICY)}')

        # When
        result = self.run_loader('--verify-loaded')

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn(digest(POLICY), result.stdout)

    def test_givenStaleOrUnmarkedLoadedTable_whenVerified_thenRefusedWithTheReloadStep(self):
        cases = {
            'policy before the marker (pre-A.1 host)': None,
            'older policy': 'hookrelay-egress-policy sha256:' + 'b' * 64,
            'raw file loaded with nft -f (placeholder)': PLACEHOLDER,
        }
        for label, comment in cases.items():
            with self.subTest(label):
                # Given
                self.loaded(comment)

                # When
                result = self.run_loader('--verify-loaded')

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn('systemctl reload hookrelay-egress', result.stderr)
                self.assertIn(digest(POLICY), result.stderr)

    def test_givenNoLoadedTable_whenVerified_thenRefused(self):
        # Given: the fake nft has no listing, as nft without the table

        # When
        result = self.run_loader('--verify-loaded')

        # Then
        self.assertEqual(1, result.returncode)
        self.assertIn('not loaded', result.stderr)

    def test_givenVerifyLoaded_whenRunWithoutAConfigurationFile_thenTheConfigurationIsNotRequired(self):
        # Given
        self.loaded(f'hookrelay-egress-policy sha256:{digest(POLICY)}')

        # When
        result = self.run_loader('--verify-loaded', '--config', str(self.work / 'absent.conf'))

        # Then
        self.assertEqual(0, result.returncode, result.stderr)


if __name__ == '__main__':
    unittest.main()


class AlertSmtpRelayTest(unittest.TestCase):
    """ADR-040: the alert email's SMTP relay, the only SMTP egress besides Keycloak's. From
    HOOKRELAY_ALERT_SMTP_PORT the loader adds one rule to chain alert_smtp_targets: the port on public
    addresses (special-purpose and platform addresses are dropped before the jump), or, with the
    optional HOOKRELAY_ALERT_SMTP_V4, the port on those addresses only. Nothing without the port."""

    # The fake nft and the loader invocation of LoadEgressPolicyTest, without inheriting its tests.
    setUp = LoadEgressPolicyTest.setUp
    tearDown = LoadEgressPolicyTest.tearDown
    run_loader = LoadEgressPolicyTest.run_loader

    def config_with(self, **settings):
        config = self.work / 'egress-smtp.conf'
        lines = [line for line in CONFIG.read_text(encoding='utf-8').splitlines()
                 if line.split('=', 1)[0] not in settings]
        config.write_text('\n'.join([*lines, *(f'{key}={value}' for key, value in settings.items()), '']),
                          encoding='utf-8')
        return config

    def relay_lines(self, stdout):
        return [line for line in stdout.splitlines()
                if line.startswith(('add element inet hookrelay_egress alert_smtp_v4',
                                    'add rule inet hookrelay_egress alert_smtp_targets'))]

    def test_givenRepositoryExample_whenBatchPrinted_thenNoRelayIsAdmitted(self):
        # When: the example leaves the port empty (the staging host, or a host before its relay is set)
        result = self.run_loader('--print', '--config', str(CONFIG))

        # Then: Alertmanager then reaches nothing; the empty chain and set are the policy file's own
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([], self.relay_lines(result.stdout))

    def test_givenOnlyThePort_whenBatchPrinted_thenThatPortIsAdmittedOnPublicAddresses(self):
        for port in ('465', '587'):
            with self.subTest(port=port):
                # Given: Resend's shape, whose addresses belong to a load balancer
                config = self.config_with(HOOKRELAY_ALERT_SMTP_PORT=port)

                # When
                result = self.run_loader('--print', '--config', str(config))

                # Then: one rule, no address list to go stale
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual([f'add rule inet hookrelay_egress alert_smtp_targets tcp dport {port} accept'],
                                 self.relay_lines(result.stdout))

    def test_givenStaticAddressesAndPort_whenBatchPrinted_thenOnlyThoseOnThatPortAreAdmitted(self):
        # Given: the optional tightening for a relay with published static addresses
        config = self.config_with(HOOKRELAY_ALERT_SMTP_V4='192.0.2.25, 198.51.100.0/28', HOOKRELAY_ALERT_SMTP_PORT='587')

        # When
        result = self.run_loader('--print', '--config', str(config))

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['add element inet hookrelay_egress alert_smtp_v4 { 192.0.2.25,198.51.100.0/28 }',
                          'add rule inet hookrelay_egress alert_smtp_targets ip daddr @alert_smtp_v4 tcp dport 587 accept'],
                         self.relay_lines(result.stdout))

    def test_givenIncompleteOrInvalidRelaySettings_whenBatchPrinted_thenRefusedBeforeAnything(self):
        cases = {
            'addresses without a port': ({'HOOKRELAY_ALERT_SMTP_V4': '192.0.2.25'}, 'needs HOOKRELAY_ALERT_SMTP_PORT'),
            'port 25': ({'HOOKRELAY_ALERT_SMTP_PORT': '25'}, 'must be 465 or 587'),
            'port 443': ({'HOOKRELAY_ALERT_SMTP_PORT': '443'}, 'must be 465 or 587'),
            'two ports': ({'HOOKRELAY_ALERT_SMTP_PORT': '465,587'}, 'must be 465 or 587'),
            'a host name instead of addresses': ({'HOOKRELAY_ALERT_SMTP_V4': 'smtp.relay.example', 'HOOKRELAY_ALERT_SMTP_PORT': '587'},
                                                 'not an IPv4 address or CIDR'),
            'every address': ({'HOOKRELAY_ALERT_SMTP_V4': '0.0.0.0/0 x', 'HOOKRELAY_ALERT_SMTP_PORT': '587'},
                              'not an IPv4 address or CIDR'),
        }
        for label, (settings, message) in cases.items():
            with self.subTest(label):
                # When
                result = self.run_loader('--print', '--config', str(self.config_with(**settings)))

                # Then
                self.assertEqual(1, result.returncode, label)
                self.assertIn(message, result.stderr)
                self.assertEqual('', result.stdout)

    def test_givenRepositoryPolicy_whenRead_thenTheRelayChainIsEmptyAndJumpedToAfterTheSpecialPurposeDrops(self):
        # Given
        text = POLICY.read_text(encoding='utf-8')

        # When
        targets = text.split('chain alert_smtp_targets {', 1)[1].split('}', 1)[0]
        egress = text.split('chain from_alert_egress {', 1)[1].split('\n\t}', 1)[0]

        # Then: only the loader admits a destination, and never a special-purpose or platform address,
        # so its port-only rule means public addresses only
        self.assertEqual('', '\n'.join(line for line in targets.splitlines() if line.strip() and not line.strip().startswith('#')))
        self.assertLess(egress.index('ip daddr @bogons_v4'), egress.index('jump alert_smtp_targets'))
        self.assertLess(egress.index('ip daddr @platform_v4'), egress.index('jump alert_smtp_targets'))
        self.assertLess(egress.index('meta nfproto ipv6'), egress.index('jump alert_smtp_targets'))
        self.assertLess(egress.index('ip saddr != 172.34.0.20'), egress.index('jump alert_smtp_targets'))


class AlertHeartbeatTest(unittest.TestCase):
    """ADR-040: the dead man's switch's pings to Healthchecks.io. HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true adds
    one rule to chain alert_heartbeat_targets: TCP 443 on public addresses (special-purpose and platform
    addresses are dropped before the jump). Without it Alertmanager has no HTTPS at all."""

    setUp = LoadEgressPolicyTest.setUp
    tearDown = LoadEgressPolicyTest.tearDown
    run_loader = LoadEgressPolicyTest.run_loader
    config_with = AlertSmtpRelayTest.config_with
    relay_lines = AlertSmtpRelayTest.relay_lines

    def heartbeat_lines(self, stdout):
        return [line for line in stdout.splitlines()
                if line.startswith('add rule inet hookrelay_egress alert_heartbeat_targets')]

    def test_givenRepositoryExample_whenBatchPrinted_thenNoHttpsIsAdmitted(self):
        # When: the example leaves the setting empty (the staging host, or a host before it is set)
        result = self.run_loader('--print', '--config', str(CONFIG))

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([], self.heartbeat_lines(result.stdout))

    def test_givenEnabled_whenBatchPrinted_thenOnlyPort443OnPublicAddressesIsAdmitted(self):
        # Given
        config = self.config_with(HOOKRELAY_ALERT_HEARTBEAT_EGRESS='true')

        # When
        result = self.run_loader('--print', '--config', str(config))

        # Then: one rule, nothing for the SMTP relay's chain
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['add rule inet hookrelay_egress alert_heartbeat_targets tcp dport 443 accept'],
                         self.heartbeat_lines(result.stdout))
        self.assertEqual([], self.relay_lines(result.stdout))

    def test_givenDisabledExplicitly_whenBatchPrinted_thenNoHttpsIsAdmitted(self):
        # Given
        config = self.config_with(HOOKRELAY_ALERT_HEARTBEAT_EGRESS='false')

        # When
        result = self.run_loader('--print', '--config', str(config))

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([], self.heartbeat_lines(result.stdout))

    def test_givenBothEnabled_whenBatchPrinted_thenTheRelayPortAndHttpsAreInTheirOwnChains(self):
        # Given: the beta host and production
        config = self.config_with(HOOKRELAY_ALERT_SMTP_PORT='465', HOOKRELAY_ALERT_HEARTBEAT_EGRESS='true')

        # When
        result = self.run_loader('--print', '--config', str(config))

        # Then
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['add rule inet hookrelay_egress alert_smtp_targets tcp dport 465 accept'],
                         self.relay_lines(result.stdout))
        self.assertEqual(['add rule inet hookrelay_egress alert_heartbeat_targets tcp dport 443 accept'],
                         self.heartbeat_lines(result.stdout))

    def test_givenAnythingButTrueOrFalse_whenBatchPrinted_thenRefusedBeforeAnything(self):
        for value in ('yes', '1', 'TRUE', '443', 'true false'):
            with self.subTest(value):
                # When
                result = self.run_loader('--print', '--config', str(self.config_with(HOOKRELAY_ALERT_HEARTBEAT_EGRESS=value)))

                # Then
                self.assertEqual(1, result.returncode, value)
                self.assertIn('HOOKRELAY_ALERT_HEARTBEAT_EGRESS must be true or false', result.stderr)
                self.assertEqual('', result.stdout)

    def test_givenRepositoryPolicy_whenRead_thenTheHeartbeatChainIsEmptyAndJumpedToAfterTheSpecialPurposeDrops(self):
        # Given
        text = POLICY.read_text(encoding='utf-8')

        # When
        targets = text.split('chain alert_heartbeat_targets {', 1)[1].split('}', 1)[0]
        egress = text.split('chain from_alert_egress {', 1)[1].split('\n\t}', 1)[0]

        # Then: only the loader admits a destination, never a special-purpose or platform address
        self.assertEqual('', '\n'.join(line for line in targets.splitlines() if line.strip() and not line.strip().startswith('#')))
        for earlier in ('meta nfproto ipv6', 'ip saddr != 172.34.0.20', 'ip daddr @bogons_v4', 'ip daddr @platform_v4'):
            self.assertLess(egress.index(earlier), egress.index('jump alert_heartbeat_targets'), earlier)
