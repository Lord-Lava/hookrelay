"""Tests of deploy/egress/load-egress-policy.sh: the policy's version marker (PR #48 review, comment 4).

The loader writes the SHA-256 of deploy/egress/hookrelay-egress.nft into the loaded table's comment,
and --verify-loaded compares the loaded table with the checkout's file, so deploy/bin/deploy.sh can
refuse a host that still runs an older policy. --print and --verify-loaded need no root and no
kernel: the verification runs against a fake `nft` first on PATH that prints a canned listing.
`nft -c` of the real batch runs in CI ("Parse the host egress policy with nftables").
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
        self.environment = dict(os.environ, PATH=f'{bin_dir}:{os.environ["PATH"]}',
                                FAKE_NFT_LISTING=str(self.listing))

    def tearDown(self):
        subprocess.run(['rm', '-rf', str(self.work)], check=True)

    def run_loader(self, *arguments):
        return subprocess.run(['bash', str(LOADER), *arguments], capture_output=True, text=True, timeout=30,
                              env=self.environment, check=False)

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
