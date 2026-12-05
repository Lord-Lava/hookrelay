"""Unit tests for scripts/check-azure-host.py (remediation step R8.3a).

The repository tests run the checker on the real deploy/azure files; every rule test copies them
into a temporary tree, changes one thing and expects that rule to report it. No network, no Azure.
"""
import contextlib
import importlib.util
import io
import json
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location('azure_host', Path(__file__).with_name('check-azure-host.py'))
azure_host = importlib.util.module_from_spec(spec)
spec.loader.exec_module(azure_host)

ROOT = Path(__file__).resolve().parent.parent
FILES = (azure_host.CLOUD_INIT, azure_host.README, azure_host.STACK_VERSIONS)
NSG_SSH_SOURCE = '--source-address-prefixes <admin-ip>/32 --source-port-ranges'
HTTPS_RULE = "--name allow-https --priority 120 --direction Inbound --access Allow --protocol Tcp"


class YamlSubsetTest(unittest.TestCase):

    # ==================== PARSING TESTS ====================

    def test_givenRealCloudInit_whenLoaded_thenDocumentAndHostScriptParsed(self):
        # Given
        text = (ROOT / azure_host.CLOUD_INIT).read_text(encoding='utf-8')

        # When
        document = azure_host.load_yaml(text)

        # Then
        self.assertEqual(azure_host.TOP_LEVEL_KEYS, set(document))
        self.assertIs(False, document['ssh_pwauth'])
        self.assertEqual([[azure_host.HOST_SCRIPT]], document['runcmd'])
        script = next(item['content'] for item in document['write_files'] if item['path'] == azure_host.HOST_SCRIPT)
        self.assertTrue(script.startswith('#!/usr/bin/env bash\n'))
        self.assertTrue(script.endswith('fi\n'))

    def test_givenScalarVariations_whenParsed_thenTypedLikeYaml(self):
        cases = (
            ('true', True), ('false', False), ('~', None), ('42', 42), ("'0644'", '0644'),
            ('"a\\tb"', 'a\tb'), ("'it''s'", "it's"), ('root:root', 'root:root'),
            ('/usr/local/sbin/tool  # comment', '/usr/local/sbin/tool'), ('[a, "b c", 3]', ['a', 'b c', 3]),
            ('[]', []),
        )
        for raw, expected in cases:
            with self.subTest(raw):
                # Given
                text = f'key: {raw}\n'

                # When
                document = azure_host.load_yaml(text)

                # Then
                self.assertEqual({'key': expected}, document)

    def test_givenAmbiguousOrUnsupportedYaml_whenParsed_thenRefusedWithLine(self):
        cases = (
            ('yes boolean', 'a:\n  b: yes\n', 2), ('octal mode', 'mode: 0644\n', 1),
            ('version number', 'v: 24.04\n', 1), ('date', 'd: 2026-12-04\n', 1),
            ('sexagesimal', 't: 1:30\n', 1), ('plain with colon space', 'k: a: b\n', 1),
            ('tab indentation', 'a:\n\tb: 1\n', 2), ('duplicate key', 'a: 1\na: 2\n', 2),
            ('folded scalar', 'a: >\n  text\n', 1), ('flow mapping', 'a: {b: 1}\n', 1),
            ('anchor', 'a: &x 1\n', 1), ('unterminated quote', "a: 'b\n", 1),
            ('bad indentation', 'a:\n  b: 1\n c: 2\n', 3),
        )
        for label, text, line in cases:
            with self.subTest(label):
                # When
                with self.assertRaises(azure_host.YamlError) as raised:
                    azure_host.load_yaml(text)

                # Then
                self.assertEqual(line, raised.exception.line)

    def test_givenLiteralBlockChomping_whenParsed_thenClipStripAndKeepApply(self):
        cases = (('|', 'one\n  two\n'), ('|-', 'one\n  two'), ('|+', 'one\n  two\n\n'))
        for header, expected in cases:
            with self.subTest(header):
                # Given
                text = f'a: {header}\n  one\n    two\n\nb: 1\n'

                # When
                document = azure_host.load_yaml(text)

                # Then
                self.assertEqual({'a': expected, 'b': 1}, document)

    def test_givenSequenceOfMappingsWithLiteral_whenParsed_thenStructurePreserved(self):
        # Given
        text = ('files:\n  - path: /a\n    content: |\n      # kept\n      x\n  - path: /b\n'
                '    permissions: \'0700\'\nrun:\n  - [/a, --flag]\n')

        # When
        document = azure_host.load_yaml(text)

        # Then
        self.assertEqual({'files': [{'path': '/a', 'content': '# kept\nx\n'},
                                    {'path': '/b', 'permissions': '0700'}],
                          'run': [['/a', '--flag']]}, document)


class CheckAzureHostTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        self.texts = {relative: (ROOT / relative).read_text(encoding='utf-8') for relative in FILES}

    def tearDown(self):
        self.directory.cleanup()

    def write(self, relative=None, old=None, new=None, count=1):
        texts = dict(self.texts)
        if relative is not None:
            self.assertIn(old, texts[relative])
            texts[relative] = texts[relative].replace(old, new, count)
        for name, text in texts.items():
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text, encoding='utf-8')

    def rules(self):
        violations, _ = azure_host.check(self.root)
        return {violation.rule for violation in violations}

    def assertReported(self, rule, relative, old, new, count=1):
        # Given
        self.write(relative, old, new, count)

        # When
        rules = self.rules()

        # Then
        self.assertIn(rule, rules)

    # ==================== REPOSITORY TESTS ====================

    def test_givenRepositoryFiles_whenChecked_thenNoViolations(self):
        # When
        violations, document = azure_host.check(ROOT)

        # Then
        self.assertEqual([], violations)
        self.assertIsNotNone(document)

    def test_givenRepositoryFiles_whenMainRuns_thenExitZeroAndPrintsJsonAndScript(self):
        # Given
        self.write()
        outputs = {}

        # When
        for option in ('', '--print-json', '--print-script'):
            buffer = io.StringIO()
            with contextlib.redirect_stdout(buffer), contextlib.redirect_stderr(io.StringIO()):
                status = azure_host.main(['--root', str(self.root)] + ([option] if option else []))
            outputs[option] = (status, buffer.getvalue())

        # Then
        self.assertEqual(0, outputs[''][0])
        self.assertEqual(azure_host.TOP_LEVEL_KEYS, set(json.loads(outputs['--print-json'][1])))
        self.assertTrue(outputs['--print-script'][1].startswith('#!/usr/bin/env bash\n'))

    def test_givenViolation_whenMainRuns_thenExitOneWithFileLineAndRule(self):
        # Given
        self.write(azure_host.README, '--protocol Udp', '--protocol Tcp')
        buffer = io.StringIO()

        # When
        with contextlib.redirect_stdout(buffer), contextlib.redirect_stderr(io.StringIO()):
            status = azure_host.main(['--root', str(self.root)])

        # Then
        self.assertEqual(1, status)
        self.assertRegex(buffer.getvalue(), r'deploy/azure/README\.md:[0-9]+: nsg-rules: ')

    # ==================== CLOUD-CONFIG TESTS ====================

    def test_givenCloudConfigDeviations_whenChecked_thenCloudConfigReported(self):
        cases = (
            ('missing header', '#cloud-config\n', '# cloud-config\n'),
            ('extra top-level key', 'ssh_pwauth: false\n', 'ssh_pwauth: false\nusers:\n  - default\n'),
            ('extra file', '  - path: /etc/docker/daemon.json\n',
             '  - path: /etc/extra\n    owner: root:root\n    permissions: \'0644\'\n    content: x\n'
             '  - path: /etc/docker/daemon.json\n'),
            ('world-writable script', "permissions: '0700'", "permissions: '0777'"),
            ('second runcmd', '  - [/usr/local/sbin/hookrelay-prepare-host]\n',
             '  - [/usr/local/sbin/hookrelay-prepare-host]\n  - [touch, /tmp/x]\n'),
            ('unparsable', 'package_update: true\n', 'package_update: yes\n'),
        )
        for label, old, new in cases:
            with self.subTest(label):
                self.assertReported('cloud-config', azure_host.CLOUD_INIT, old, new)

    # ==================== NO-SECRET TESTS ====================

    def test_givenSecretLookingValues_whenChecked_thenNoSecretReported(self):
        cases = (
            ('private key', '-----BEGIN OPENSSH PRIVATE KEY-----'),
            ('ssh public key', 'ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleOnly operator'),
            ('connection string', 'DefaultEndpointsProtocol=https;AccountName=x'),
            ('sas token', 'sv=2026-11-01&ss=b&sig=AbCdEfGhIjKlMnOpQrStUv%3D'),
            ('subscription id', '01234567-89ab-cdef-0123-456789abcdef'),
            ('account key', 'T+9+aov82qNhrcXSNGZCzm9mjd4d75/oxxOr6r1JVpgTLA0123456789abcdEFGH=='),
            ('public address', 'the host is 20.61.12.34'),
            ('e-mail address', 'mail operator@contoso.example'),
        )
        for label, secret in cases:
            for relative in (azure_host.README, azure_host.CLOUD_INIT):
                with self.subTest(label=label, file=relative):
                    anchor = '# Azure host' if relative == azure_host.README else '#cloud-config\n'
                    replacement = (f'# Azure host {secret}' if relative == azure_host.README
                                   else f'#cloud-config\n# {secret}\n')
                    self.assertReported('no-secret', relative, anchor, replacement)

    def test_givenPasswordSettingInCloudInit_whenChecked_thenNoSecretReported(self):
        self.assertReported('no-secret', azure_host.CLOUD_INIT, 'ssh_pwauth: false\n',
                            'ssh_pwauth: false\nchpasswd:\n  expire: false\n')

    # ==================== DOCKER-PINNED TESTS ====================

    def test_givenDockerPinDeviations_whenChecked_thenDockerPinnedReported(self):
        cases = (
            ('unpinned engine', '    docker-ce=5:29.10.1-1~ubuntu.24.04~noble\n', '    docker-ce\n'),
            ('engine and cli differ', 'docker-ce-cli=5:29.10.1-1', 'docker-ce-cli=5:29.10.0-1'),
            ('missing package', '    containerd.io=2.4.2-4~ubuntu.24.04~noble\n', ''),
            ('fingerprint changed', 'DOCKER_KEY_FINGERPRINT=9DC858229FC7DD38854AE2D88D81803C0EBFCD88',
             'DOCKER_KEY_FINGERPRINT=0000000000000000000000000000000000000000'),
            ('key not verified', '          verify_docker_key "$key"\n', ''),
            ('recommends installed', '--no-install-recommends "${DOCKER_PACKAGES[@]}"', '"${DOCKER_PACKAGES[@]}"'),
            ('not held', 'apt-mark hold "${DOCKER_PACKAGES[@]%%=*}"', 'true'),
            ('distribution package', '  - curl\n', '  - curl\n  - docker.io\n'),
            ('latest', 'docker-compose-plugin=5.8.1-1~ubuntu.24.04~noble', 'docker-compose-plugin=latest'),
            ('convenience script', '      set -euo pipefail\n',
             '      set -euo pipefail\n      curl -fsSL https://get.docker.com | sh\n'),
            ('other repository', 'DOCKER_APT_URI=https://download.docker.com/linux/ubuntu',
             'DOCKER_APT_URI=https://mirror.invalid/docker'),
        )
        for label, old, new in cases:
            with self.subTest(label):
                self.assertReported('docker-pinned', azure_host.CLOUD_INIT, old, new)

    def test_givenPinMissingFromStackVersions_whenChecked_thenDockerPinnedReported(self):
        self.assertReported('docker-pinned', azure_host.STACK_VERSIONS,
                            '`5.8.1-1~ubuntu.24.04~noble`', '`5.8.0-1~ubuntu.24.04~noble`')

    # ==================== HOST-BASELINE TESTS ====================

    def test_givenHostBaselineDeviations_whenChecked_thenHostBaselineReported(self):
        cases = (
            ('password login', 'ssh_pwauth: false', 'ssh_pwauth: true'),
            ('root keys', 'disable_root: true', 'disable_root: false'),
            ('root login', '      PermitRootLogin no\n', '      PermitRootLogin prohibit-password\n'),
            ('no unattended upgrades', 'APT::Periodic::Unattended-Upgrade "1";', 'APT::Periodic::Unattended-Upgrade "0";'),
            ('data root on the OS disk', '"data-root": "/srv/hookrelay-data/docker"', '"data-root": "/var/lib/docker"'),
            ('docker starts without the disk', '      ExecStartPre=/usr/bin/mountpoint --quiet /srv/hookrelay-data\n', ''),
            ('mount without nofail', 'ext4 defaults,nofail,x-systemd', 'ext4 defaults,x-systemd'),
            ('wipe before format', '              log "formatting the empty data disk',
             '              wipefs --all "$device"\n              log "formatting the empty data disk'),
            ('forced format', 'mkfs.ext4 -q -L', 'mkfs.ext4 -F -q -L'),
            ('partitioning', '      set -euo pipefail\n', '      set -euo pipefail\n      sgdisk --zap-all /dev/sdc\n'),
            ('deploy user not in docker group', '          usermod --append --groups docker "$DEPLOY_USER"\n', ''),
            ('no unattended package', '  - unattended-upgrades\n', ''),
            ('pipe into grep -q under pipefail', '      set -euo pipefail\n',
             "      set -euo pipefail\n      sshd -T | grep -qx 'permitrootlogin no'\n"),
            ('pipe into grep --quiet', '      set -euo pipefail\n',
             "      set -euo pipefail\n      sshd -T | grep --quiet -x 'permitrootlogin no'\n"),
            ('pipe into head', '      set -euo pipefail\n', '      set -euo pipefail\n      sshd -T | head -1\n'),
            ('apt-get update without retry', 'apt_retry apt-get update', 'apt-get update'),
            ('apt-get install without retry', 'apt_retry apt-get install', 'apt-get install'),
            ('apt-mark without retry', 'apt_retry apt-mark hold', 'apt-mark hold'),
        )
        for label, old, new in cases:
            with self.subTest(label):
                self.assertReported('host-baseline', azure_host.CLOUD_INIT, old, new)

    # ==================== EGRESS-SOURCE TESTS ====================

    def test_givenEmbeddedFirewallCopy_whenChecked_thenEgressSourceReported(self):
        cases = (
            (azure_host.CLOUD_INIT, '      DATA_LUN=0\n',
             '      DATA_LUN=0\n      nft -f - <<<"table inet hookrelay_egress { }"\n'),
            (azure_host.CLOUD_INIT, '      DATA_LUN=0\n',
             '      DATA_LUN=0\n      systemctl enable hookrelay-egress.service\n'),
            (azure_host.README, '../README.md#provisioning-order', '../README.md'),
        )
        for relative, old, new in cases:
            with self.subTest(relative=relative, new=new):
                self.assertReported('egress-source', relative, old, new)

    # ==================== NSG-RULES TESTS ====================

    def test_givenNsgRuleDeviations_whenChecked_thenNsgRulesReported(self):
        cases = (
            ('ssh from everywhere', NSG_SSH_SOURCE, "--source-address-prefixes Internet --source-port-ranges"),
            ('extra port', f'{HTTPS_RULE} \\\n  --source-address-prefixes Internet --source-port-ranges \'*\' \\\n'
                           '  --destination-address-prefixes \'*\' --destination-port-ranges 443',
             f'{HTTPS_RULE} \\\n  --source-address-prefixes Internet --source-port-ranges \'*\' \\\n'
             '  --destination-address-prefixes \'*\' --destination-port-ranges 443 8443'),
            ('port range', '--destination-port-ranges 80\n', '--destination-port-ranges 80-81\n'),
            ('implicit default port', ' --destination-port-ranges 22\n', '\n'),
            ('outbound rule', '--name allow-http --priority 110 --direction Inbound',
             '--name allow-http --priority 110 --direction Outbound'),
            ('no deny-all', "--access Deny --protocol '*'", "--access Deny --protocol Tcp"),
            ('narrowed deny destination',
             "--name deny-all-inbound --priority 4096 --direction Inbound --access Deny --protocol '*' \\\n"
             "  --source-address-prefixes '*' --source-port-ranges '*' \\\n"
             "  --destination-address-prefixes '*' --destination-port-ranges '*'",
             "--name deny-all-inbound --priority 4096 --direction Inbound --access Deny --protocol '*' \\\n"
             "  --source-address-prefixes '*' --source-port-ranges '*' \\\n"
             "  --destination-address-prefixes 10.42.0.4/32 --destination-port-ranges '*'"),
            ('narrowed deny source port',
             "--source-address-prefixes '*' --source-port-ranges '*'",
             "--source-address-prefixes '*' --source-port-ranges 12345"),
            ('deny-all first', '--name deny-all-inbound --priority 4096', '--name deny-all-inbound --priority 90'),
            ('open-port', 'az group create --name <resource-group>',
             'az vm open-port --resource-group <resource-group> --name <vm-name> --port 8443\naz group create --name <resource-group>'),
            ('update widens a rule', '--name allow-ssh-admin --source-address-prefixes <admin-ip>/32',
             "--name allow-ssh-admin --source-address-prefixes '*'"),
        )
        for label, old, new in cases:
            with self.subTest(label):
                self.assertReported('nsg-rules', azure_host.README, old, new)

    # ==================== PRIVATE-PORTS TESTS ====================

    def test_givenPrivatePortExposure_whenChecked_thenPrivatePortsReported(self):
        cases = (
            (azure_host.README, '--destination-port-ranges 443\n', '--destination-port-ranges 9090\n'),
            (azure_host.README, '--destination-port-ranges 80\n', '--destination-port-ranges 5000-6000\n'),
            (azure_host.README, 'az group create --name <resource-group>',
             'docker run -p 15672:15672 rabbitmq\naz group create --name <resource-group>'),
            (azure_host.README, 'az group create --name <resource-group>',
             'ssh -L 5432:127.0.0.1:5432 deploy@host\naz group create --name <resource-group>'),
            (azure_host.README, '--destination-port-ranges 80\n', '--destination-port-ranges 80 5432\n'),
            (azure_host.README, '--destination-port-ranges 80\n', '--destination-port-ranges=5672\n'),
            (azure_host.README, 'az group create --name <resource-group>',
             'az vm open-port --resource-group <resource-group> --name <vm-name> --port 8443 15672\n'
             'az group create --name <resource-group>'),
            (azure_host.CLOUD_INIT, '      DATA_LUN=0\n', '      DATA_LUN=0\n      MANAGEMENT_PORT=9090\n'),
        )
        for relative, old, new in cases:
            with self.subTest(relative=relative, new=new):
                self.assertReported('private-ports', relative, old, new)

    def test_givenPortOptionFollowedByOtherOptions_whenChecked_thenOnlyItsOwnValuesScanned(self):
        # Given
        self.write(azure_host.README, 'az group create --name <resource-group>',
                   'az vm open-port --resource-group <resource-group> --port 8443 --name 5432\n'
                   'az group create --name <resource-group>')

        # When
        violations, _ = azure_host.check(self.root)

        # Then
        self.assertEqual([], [violation for violation in violations if violation.rule == 'private-ports'])

    # ==================== VM-CREATE TESTS ====================

    def test_givenVmCreateDeviations_whenChecked_thenVmCreateReported(self):
        cases = (
            ('latest image', 'Canonical:ubuntu-24_04-lts:server:<image-version>', 'Canonical:ubuntu-24_04-lts:server:latest'),
            ('password authentication', '--authentication-type ssh', '--authentication-type all'),
            ('admin password', '--admin-username deploy', '--admin-username deploy --admin-password "$password"'),
            ('other user', '--admin-username deploy', '--admin-username azureuser'),
            ('no custom data', ' --custom-data deploy/azure/cloud-init.yaml', ''),
            ('new NSG', ' --nsg <vm-name>-nsg', ''),
            ('no trusted launch', '--security-type TrustedLaunch', '--security-type Standard'),
            ('new data disk', '--attach-data-disks <vm-name>-data', '--data-disk-sizes-gb 64'),
        )
        for label, old, new in cases:
            with self.subTest(label):
                self.assertReported('vm-create', azure_host.README, old, new)

    # ==================== COST-CONTROLS TESTS ====================

    def test_givenCostControlsMissing_whenChecked_thenCostControlsReported(self):
        cases = (
            ('no auto-shutdown', 'az vm auto-shutdown --resource-group <resource-group> --name <vm-name> --time 1900',
             'az vm show --resource-group <resource-group> --name <vm-name>'),
            ('no notifications', '"notifications": {', '"other": {'),
            ('no budget request', 'Microsoft.Consumption/budgets/hookrelay-monthly?api-version=2026-06-01" \\\n  --body',
             'Microsoft.Consumption/usageDetails" \\\n  --body'),
        )
        for label, old, new in cases:
            with self.subTest(label):
                self.assertReported('cost-controls', azure_host.README, old, new)

    # ==================== STORAGE TESTS ====================

    def test_givenStorageDeviations_whenChecked_thenStorageReported(self):
        cases = (
            ('anonymous blobs', '--allow-blob-public-access false', '--allow-blob-public-access true'),
            ('old TLS', '--min-tls-version TLS1_2', '--min-tls-version TLS1_0'),
            ('open by default', '--default-action Deny', '--default-action Allow'),
            ('public container', '--name hookrelay-backups --public-access off', '--name hookrelay-backups --public-access blob'),
            ('broad policy', '--permissions rwdl', '--permissions racwdlxy'),
            ('printed SAS', '--output tsv >hookrelay-backups.sas)', '--output tsv)'),
            ('ad-hoc SAS', '--policy-name <sas-policy> --https-only', '--permissions rwdl --expiry <sas-expiry> --https-only'),
            ('key listed', 'az group create --name <resource-group>',
             'az storage account keys list --account-name <storage-account>\naz group create --name <resource-group>'),
        )
        for label, old, new in cases:
            with self.subTest(label):
                self.assertReported('storage', azure_host.README, old, new)

    # ==================== PLACEHOLDER TESTS ====================

    def test_givenPlaceholderDeviations_whenChecked_thenPlaceholdersReported(self):
        cases = (
            (azure_host.README, '--resource-group <resource-group> --name <vm-name>-nsg',
             '--resource-group <subscription-id> --name <vm-name>-nsg'),
            (azure_host.README, '| `<sas-expiry>` |', '| sas expiry |'),
            (azure_host.CLOUD_INIT, 'DEPLOY_USER=deploy', 'DEPLOY_USER=deploy  # <admin-user>'),
        )
        for relative, old, new in cases:
            with self.subTest(relative=relative, new=new):
                self.assertReported('placeholders', relative, old, new)

    def test_givenUnparsableShellInReadme_whenChecked_thenReadmeSyntaxReported(self):
        self.assertReported('readme-syntax', azure_host.README, 'az group create --name <resource-group>',
                            "az group create --name '<resource-group>")

    def test_givenEmptyOrCommentOnlyRequiredFile_whenChecked_thenViolation(self):
        for relative in (azure_host.CLOUD_INIT, azure_host.README, azure_host.STACK_VERSIONS):
            with self.subTest(empty=relative):
                self.write(relative, self.texts[relative], '')
                self.assertIn('missing', self.rules())
        with self.subTest(comment_only_cloud_init=True):
            self.write(azure_host.CLOUD_INIT, self.texts[azure_host.CLOUD_INIT], '#cloud-config\n# comment\n')
            self.assertIn('cloud-config', self.rules())


if __name__ == '__main__':
    unittest.main()
