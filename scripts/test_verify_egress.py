"""Tests of deploy/egress/verify-egress.sh's probe evaluation (CodeRabbit review of PR #95).

verify-egress.sh runs on a host with the policy loaded and is not sourceable, so these tests take
the pieces they need out of the script's own text: the Python TCP probe (the heredoc tcp_probe) and
the shell functions outcome_of, expect_no_route and alert_probe_targets, and run them alone.

  - comment 4897865855: a refusal (TCP reset) means the packets reached the destination, so
    expect_no_route accepts only "timeout" and "unreachable" (ENETUNREACH or EHOSTUNREACH);
  - comment 4897865861: the positive probe of the SMTP relay is HOOKRELAY_ALERT_SMTP_HOST in both
    modes, never the base address of a pinned CIDR, and the restriction probes stay; the address
    that proves the pinning is the first candidate outside every pinned element, or the probe is
    reported as NOT VERIFIED when every candidate is pinned (or an element cannot be read).

InboundDropTest covers what a real host showed first: Docker may drop a probe before the policy does.
"""
import json
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
SCRIPT = REPOSITORY / 'deploy' / 'egress' / 'verify-egress.sh'


def script_text():
    return SCRIPT.read_text(encoding='utf-8')


def shell_function(name):
    """The definition of a top-level shell function of verify-egress.sh, up to its closing brace."""
    match = re.search(rf'^{name}\(\) {{.*?^}}$', script_text(), re.MULTILINE | re.DOTALL)
    if not match:
        raise AssertionError(f'verify-egress.sh defines no function {name}')
    return match.group(0)


def tcp_probe_source():
    match = re.search(r"^read -r -d '' tcp_probe <<'PY'\n(.*?)^PY$", script_text(), re.MULTILINE | re.DOTALL)
    if not match:
        raise AssertionError('verify-egress.sh has no tcp_probe heredoc')
    return match.group(1)


def run_shell(body):
    helpers = ('failures=0\npass() { echo "[PASS] $*"; }\n'
               'failed() { echo "[FAIL] $*"; failures=$((failures + 1)); }\n')
    names = ('outcome_of', 'expect_no_route', 'set_elements', 'outside_pins', 'alert_probe_targets')
    script = helpers + '\n'.join(shell_function(name) for name in names)
    return subprocess.run(['bash', '-c', script + '\n' + body], capture_output=True, text=True, timeout=30, check=False)


class TcpProbeTest(unittest.TestCase):

    def outcome(self, error):
        """tcp() of the probe with socket.create_connection raising error."""
        namespace = {'__name__': 'probe'}
        source = tcp_probe_source().split('\nprint(json.dumps(', 1)[0]  # the functions, without the run
        exec(compile(source, 'tcp_probe', 'exec'), namespace)

        def refuse(*_arguments):
            raise error
        namespace['socket'].create_connection, original = refuse, namespace['socket'].create_connection
        try:
            return namespace['tcp']('192.0.2.1', '443')
        finally:
            namespace['socket'].create_connection = original

    def test_givenConnectErrors_whenProbed_thenOnlyNoRouteErrorsReadAsUnreachable(self):
        import errno
        import socket
        cases = {
            'no route to the network': (OSError(errno.ENETUNREACH, 'Network is unreachable'), 'unreachable'),
            'no route to the host': (OSError(errno.EHOSTUNREACH, 'No route to host'), 'unreachable'),
            'a reset from the destination': (ConnectionRefusedError(errno.ECONNREFUSED, 'refused'), 'refused'),
            'no answer': (socket.timeout('timed out'), 'timeout'),
            'another error': (OSError(errno.EACCES, 'Permission denied'), 'error:PermissionError'),
        }
        for label, (error, expected) in cases.items():
            with self.subTest(label):
                # When / Then
                self.assertEqual(expected, self.outcome(error))


class ExpectNoRouteTest(unittest.TestCase):

    def test_givenProbeOutcomes_whenNoRouteIsExpected_thenOnlyTimeoutAndUnreachablePass(self):
        cases = {'timeout': True, 'unreachable': True, 'refused': False, 'connected': False,
                 'error:OSError': False, 'error:PermissionError': False}
        for outcome, passes in cases.items():
            with self.subTest(outcome):
                # Given
                probe = json.dumps({'172.30.0.20:9090': outcome})

                # When
                result = run_shell(f"expect_no_route '{probe}' Grafana 172.30.0.20:9090; echo failures=$failures")

                # Then: a refusal is a reset from the destination, so its packets got there
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn('[PASS]' if passes else '[FAIL]', result.stdout)
                self.assertIn('failures=0' if passes else 'failures=1', result.stdout)

    def test_givenNoOutcomeForTheTarget_whenNoRouteIsExpected_thenFailed(self):
        # When
        result = run_shell("expect_no_route '{}' Grafana 172.30.0.20:9090; echo failures=$failures")

        # Then
        self.assertIn('failures=1', result.stdout)


class AlertProbeTargetsTest(unittest.TestCase):

    def targets(self, relay_port, pinned, relay_host, heartbeat, *pins):
        quoted = ' '.join(f'"{pin}"' for pin in pins)
        result = run_shell(f'alert_probe_targets "{relay_port}" {pinned} "{relay_host}" {heartbeat} {quoted}; '
                           'printf "reached=%s\\n" "${reached[*]-}"; printf "blocked=%s\\n" "${blocked[*]}"; '
                           'printf "https=%s\\n" "${https_reached[*]-}"')
        self.assertEqual(0, result.returncode, result.stderr)
        values = dict(line.split('=', 1) for line in result.stdout.splitlines() if re.match(r'^\w+=', line))
        values['report'] = '\n'.join(line for line in result.stdout.splitlines() if not re.match(r'^\w+=', line))
        return values

    def test_givenPinnedOrPublicRelay_whenTargetsChosen_thenTheConfiguredRelayIsTheOnePositiveProbe(self):
        for pinned in ('false', 'true'):
            with self.subTest(pinned=pinned):
                # When
                targets = self.targets('465', pinned, 'smtp.resend.com', 'true')

                # Then: never an address taken from the pinned set (a CIDR's base address)
                self.assertEqual('smtp.resend.com:465', targets['reached'])
                self.assertEqual('1.1.1.1:443', targets['https'])

    def test_givenPinnedRelay_whenTargetsChosen_thenAnAddressOutsideThePinsStaysBlocked(self):
        # When
        pinned = self.targets('587', 'true', 'smtp.resend.com', 'false').get('blocked', '').split()
        public = self.targets('587', 'false', 'smtp.resend.com', 'false').get('blocked', '').split()

        # Then
        self.assertIn('1.1.1.1:587', pinned)
        self.assertNotIn('1.1.1.1:587', public)
        for target in ('169.254.169.254:587', '10.0.0.1:587', '1.1.1.1:465', '1.1.1.1:443', '168.63.129.16:443'):
            self.assertIn(target, pinned)

    # CodeRabbit review of PR #95, comment 4897865861 (follow-up): the address that proves the pinning
    # must lie outside every pinned element, or the probe tests nothing.

    def test_givenPinsThatCoverNoCandidate_whenTargetsChosen_thenTheFirstCandidateIsBlocked(self):
        # When
        targets = self.targets('587', 'true', 'smtp.resend.com', 'false', '192.0.2.25', '198.51.100.0/28')

        # Then
        self.assertIn('1.1.1.1:587', targets['blocked'].split())
        self.assertNotIn('NOT VERIFIED', targets['report'])

    def test_givenPinsThatCoverTheFirstCandidate_whenTargetsChosen_thenTheNextOutsideIsBlocked(self):
        for pins in (('1.1.1.0/24',), ('1.1.1.1',), ('192.0.2.25', '1.0.0.0-1.255.255.255')):
            with self.subTest(pins=pins):
                # When
                blocked = self.targets('587', 'true', 'smtp.resend.com', 'false', *pins)['blocked'].split()

                # Then
                self.assertIn('8.8.8.8:587', blocked)
                self.assertNotIn('1.1.1.1:587', blocked)

    def test_givenPinsThatCoverEveryCandidate_whenTargetsChosen_thenTheProbeIsNotVerified(self):
        cases = {
            'every candidate pinned': ('1.0.0.0/7', '8.8.8.0/24', '9.9.9.9'),
            'an element that cannot be read': ('192.0.2.25', 'smtp.resend.com'),
        }
        for label, pins in cases.items():
            with self.subTest(label):
                # When
                targets = self.targets('587', 'true', 'smtp.resend.com', 'false', *pins)

                # Then: reported, not skipped silently, and no pinned address is expected to be dropped
                self.assertIn('[NOT VERIFIED]', targets['report'])
                self.assertIn('HOOKRELAY_ALERT_SMTP_V4', targets['report'])
                for candidate in ('1.1.1.1', '8.8.8.8', '9.9.9.9'):
                    self.assertNotIn(f'{candidate}:587', targets['blocked'].split(), label)

    def test_givenPublicRelay_whenTargetsChosen_thenNoPinningIsProbedOrReported(self):
        # When
        targets = self.targets('465', 'false', 'smtp.resend.com', 'false', '1.1.1.1')

        # Then
        self.assertNotIn('1.1.1.1:465', targets['blocked'].split())
        self.assertEqual('', targets['report'])

    def test_givenNftSetListing_whenElementsRead_thenEachElementOnItsOwnLine(self):
        listing = ('table inet hookrelay_egress {\n\tset alert_smtp_v4 {\n\t\ttype ipv4_addr\n\t\tflags interval\n'
                   '\t\telements = { 192.0.2.25, 198.51.100.0/28,\n\t\t\t     203.0.113.0/24 }\n\t}\n}\n')
        for label, text, expected in (('two lines', listing, ['192.0.2.25', '198.51.100.0/28', '203.0.113.0/24']),
                                      ('an empty set', listing.split('\t\telements', 1)[0] + '\t}\n}\n', [])):
            with self.subTest(label):
                # When
                result = subprocess.run(['bash', '-c', shell_function('set_elements') + '\nset_elements'], input=text,
                                        capture_output=True, text=True, timeout=30, check=False)

                # Then
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(expected, result.stdout.split())

    # The pinned elements as the script reads them: `nft list set` through a fake nft (review of the
    # follow-up, nit 2): a failing listing must not leave an empty list that admits 1.1.1.1 as "outside".

    def relay_targets(self, pinned, nft_body):
        names = ('set_elements', 'outside_pins', 'alert_probe_targets', 'alert_relay_targets')
        script = '\n'.join(shell_function(name) for name in names)
        fake = 'nft() { printf "%s\\n" "$*" >> "$NFT_CALLS"; ' + nft_body + '; }\n'
        body = (f'alert_relay_targets 587 {pinned} smtp.resend.com false; '
                'printf "blocked=%s\\n" "${blocked[*]}"; printf "reached=%s\\n" "${reached[*]-}"')
        with tempfile.TemporaryDirectory() as scratch:
            calls = Path(scratch) / 'nft-calls'
            calls.write_text('')
            result = subprocess.run(['bash', '-c', 'set -uo pipefail\n' + fake + script + '\n' + body], capture_output=True,
                                    text=True, timeout=30, check=False, env={'PATH': '/usr/bin:/bin', 'NFT_CALLS': str(calls)})
            self.assertEqual(0, result.returncode, result.stderr)
            values = dict(line.split('=', 1) for line in result.stdout.splitlines() if re.match(r'^\w+=', line))
            values['report'] = '\n'.join(line for line in result.stdout.splitlines() if not re.match(r'^\w+=', line))
            values['calls'] = calls.read_text().splitlines()
            return values

    def test_givenNftThatCannotListThePinnedSet_whenTargetsChosen_thenTheProbeIsNotVerified(self):
        # Given: nft fails for exactly the listing of the pinned set
        failing = ('if [ "$*" = "list set inet hookrelay_egress alert_smtp_v4" ]; then '
                   'echo "Error: No such file or directory" >&2; return 1; fi; return 0')

        # When
        targets = self.relay_targets('true', failing)

        # Then: reported with its reason, and no candidate taken as lying outside unknown pins
        self.assertIn('[NOT VERIFIED]', targets['report'])
        self.assertIn('nft list set inet hookrelay_egress alert_smtp_v4 failed', targets['report'])
        for candidate in ('1.1.1.1', '8.8.8.8', '9.9.9.9'):
            self.assertNotIn(f'{candidate}:587', targets['blocked'].split())
        self.assertEqual('smtp.resend.com:587', targets['reached'])

    def test_givenNftThatListsThePinnedSet_whenTargetsChosen_thenItsElementsDecideTheOutsideProbe(self):
        # Given: the loaded set holds a range that contains 1.1.1.1
        listing = ('printf "table inet hookrelay_egress {\\n\\tset alert_smtp_v4 {\\n\\t\\ttype ipv4_addr\\n'
                   '\\t\\tflags interval\\n\\t\\telements = { 1.1.1.0/24,\\n\\t\\t\\t     192.0.2.25 }\\n\\t}\\n}\\n"')

        # When
        targets = self.relay_targets('true', listing)

        # Then
        self.assertIn('8.8.8.8:587', targets['blocked'].split())
        self.assertNotIn('1.1.1.1:587', targets['blocked'].split())
        self.assertEqual('', targets['report'])
        self.assertEqual(['list set inet hookrelay_egress alert_smtp_v4'], targets['calls'])

    def test_givenPublicRelay_whenTargetsChosen_thenThePinnedSetIsNotRead(self):
        # When
        targets = self.relay_targets('false', 'return 1')

        # Then
        self.assertEqual([], targets['calls'])
        self.assertEqual('', targets['report'])

    def test_givenNoRelayHost_whenTargetsChosen_thenNothingIsProbedAsTheRelay(self):
        # When
        targets = self.targets('465', 'true', '', 'false')

        # Then
        self.assertEqual('', targets['reached'])



class KeycloakSmtpPathTest(unittest.TestCase):
    """Keycloak's own SMTP probes run only while the keycloak container is attached to kc-egress (review of
    the rebase onto v0.3.1): Compose keeps the overlay's network after a deployment without
    compose.smtp.yml, so once SMTP is off again the network alone would send every probe into a
    container that has no route out."""

    def attached(self, networks, container='hookrelay-prod-keycloak-1', network='hookrelay-prod_kc-egress'):
        """keycloak_on_network with a docker that lists the given networks of the container."""
        docker = ('docker() {\n'
                  "  [ \"$1 $2 $3\" = 'inspect --format {{range $name, $_ := .NetworkSettings.Networks}}{{$name}}{{println}}{{end}}' ]"
                  ' || return 64\n'
                  f"  printf '%s' '{networks}'\n"
                  '}\n')
        script = docker + shell_function('keycloak_on_network') + f'\nkeycloak_on_network {container} {network}; echo "exit=$?"\n'
        result = subprocess.run(['bash', '-c', script], capture_output=True, text=True, timeout=30, check=False)
        return result.stdout.strip()

    def test_givenKeycloakOnKcEgress_whenAttachmentChecked_thenAttached(self):
        # When / Then
        self.assertEqual('exit=0', self.attached('hookrelay-prod_data\nhookrelay-prod_edge\nhookrelay-prod_kc-egress\n'))

    def test_givenKeycloakWithoutKcEgress_whenAttachmentChecked_thenNotAttached(self):
        # Given: the network still exists, but Keycloak was recreated without the overlay; a name that only
        # contains kc-egress is not the network either
        for networks in ('hookrelay-prod_data\nhookrelay-prod_edge\n', '', 'other_hookrelay-prod_kc-egress\n'):
            with self.subTest(networks=networks):
                # When / Then
                self.assertEqual('exit=1', self.attached(networks))

    def test_givenVerifyEgress_whenRead_thenKeycloaksOwnProbesNeedTheAttachmentNotTheNetwork(self):
        # Given
        text = script_text()

        # When: the block of Keycloak's own SMTP path and the network's own probes
        own = text.index('# Keycloak\'s own SMTP path')
        guard = text.rindex('\n', 0, own)
        before = text[:guard]

        # Then: the relay and Keycloak's drops are probed only under keycloak_on_network, while the
        # throwaway container's probes still need only the network
        self.assertRegex(before[before.rindex('\n\t\tif '):],
                         r'^\n\t\tif keycloak_on_network "\$keycloak" "\$\{project\}_kc-egress"; then')
        self.assertIn('if docker network inspect "${project}_kc-egress" >/dev/null 2>&1; then\n'
                      '\t\t\tkc_before=$(counter kc_egress_denied)\n'
                      '\t\t\tkc_output=$(probe_from "${project}_kc-egress" 172.32.0.99', text)


class InboundDropTest(unittest.TestCase):
    """The probes from another bridge into hr-kc-egress and hr-alert-egress on the beta host (2026-12-28,
    Docker Engine 29.10.1): blocked, but by Docker's raw PREROUTING rule, so the policy's counter stayed at 0."""

    ADDRESS, BRIDGE, COUNTER = '172.34.0.20', 'hr-alert-egress', 'alert_egress_denied'
    HEADER = ('Chain PREROUTING (policy ACCEPT 0 packets, 0 bytes)\n'
              '    pkts      bytes target     prot opt in     out     source               destination\n')
    # As nft lists the chain: the hook line's "policy accept;" is no rule, and what follows the drop is moot.
    CHAIN_HEAD = '\t\ttype filter hook forward priority -10; policy accept;\n'
    CHAIN_TAIL = '\t\tiifname "hr-egress" jump from_egress\n'
    POLICY_DROP = '\t\toifname "hr-alert-egress" ct state new counter name "alert_egress_denied" drop\n'

    @staticmethod
    def rule(packets, bridge='!hr-alert-egress', address='172.34.0.20', target='DROP', extra=''):
        return f'{packets:8d} {packets * 60:10d} {target}       0    --  {bridge} *       0.0.0.0/0            {address}{extra}\n'

    def run_functions(self, body, listing='', forward=POLICY_DROP, counter=7, iptables_status=0, nft_status=0):
        names = ('counter', 'docker_direct_drops', 'expect_inbound_drop')
        with tempfile.TemporaryDirectory() as scratch:
            rules, chain = Path(scratch) / 'rules', Path(scratch) / 'chain'
            rules.write_text(self.HEADER + listing)
            chain.write_text('\tchain forward {\n' + self.CHAIN_HEAD + forward + self.CHAIN_TAIL + '\t}\n')
            fakes = ('failures=0\npass() { echo "[PASS] $*"; }\n'
                     'failed() { echo "[FAIL] $*"; failures=$((failures + 1)); }\n'
                     f'iptables() {{ [ "$*" = "-w 5 -t raw -vxnL PREROUTING" ] || return 64; cat "$RULES"; return {iptables_status}; }}\n'
                     'nft() {\n  case "$*" in\n'
                     f'  "list counter inet hookrelay_egress {self.COUNTER}") echo "packets {counter} bytes 0" ;;\n'
                     f'  "list chain inet hookrelay_egress forward") cat "$CHAIN"; return {nft_status} ;;\n'
                     '  *) return 64 ;;\n  esac\n}\n')
            script = 'set -uo pipefail\n' + fakes + '\n'.join(shell_function(name) for name in names) + '\n' + body
            result = subprocess.run(['bash', '-c', script], capture_output=True, text=True, timeout=30, check=False,
                                    env={'PATH': '/usr/bin:/bin', 'RULES': str(rules), 'CHAIN': str(chain)})
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout

    def verdict(self, before, docker_before, **state):
        return self.run_functions(f'expect_inbound_drop {self.COUNTER} {before} {self.ADDRESS} {self.BRIDGE} '
                                  f'"{docker_before}"; echo failures=$failures', **state)

    def test_givenThePolicyCountedTheDrop_whenJudged_thenPassed(self):
        # When: the counter went from 6 to 7, with no rule of Docker
        output = self.verdict(6, 0)

        # Then
        self.assertIn('[PASS] alert_egress_denied grew by 1', output)
        self.assertIn('failures=0', output)

    def test_givenDockersRuleDroppedFirst_whenJudged_thenPassedAndSaid(self):
        # When: the counter stayed at 7 and Docker's rule went from 8 to 16 packets
        output = self.verdict(7, 8, listing=self.rule(16))

        # Then
        self.assertIn("[PASS] Docker's raw PREROUTING rule dropped 8 packet(s) to 172.34.0.20", output)
        self.assertIn('failures=0', output)

    def test_givenNeitherDropped_whenJudged_thenFailed(self):
        cases = {
            'no rule of Docker': {},
            "Docker's rule did not grow": {'listing': self.rule(8)},
        }
        for label, state in cases.items():
            with self.subTest(label):
                # When
                output = self.verdict(7, 8 if 'listing' in state else 0, **state)

                # Then
                self.assertIn('[FAIL] alert_egress_denied grew by 0', output)
                self.assertIn('failures=1', output)

    def test_givenDockersRulesUnreadableBeforeOrAfter_whenJudged_thenFailed(self):
        # Given: old packets in Docker's rule, which an unread count taken as 0 would report as new ones
        for label, docker_before, state in (('before', '', {}), ('after', 8, {'iptables_status': 4})):
            with self.subTest(label):
                # When
                output = self.verdict(7, docker_before, listing=self.rule(16), **state)

                # Then
                self.assertIn("Docker's raw PREROUTING rules cannot be read", output)
                self.assertIn('failures=1', output)

    def test_givenUnreadableRules_whenDockersPacketsRead_thenNothingPrinted(self):
        # When
        output = self.run_functions(f'docker_direct_drops {self.ADDRESS} {self.BRIDGE} || echo status=$?',
                                    listing=self.rule(16), iptables_status=4)

        # Then
        self.assertEqual('status=1', output.strip())

    def test_givenDockersDropAndNoPolicyDrop_whenJudged_thenFailed(self):
        # Given: the policy without its inbound drop, with another bridge's only, with rules before it that
        # let the packets past it, or not readable
        cases = {
            'no drop': {'forward': ''},
            'another bridge': {'forward': self.POLICY_DROP.replace('hr-alert-egress', 'hr-obs')},
            'an accept before it': {'forward': '\t\ttcp dport 443 accept\n' + self.POLICY_DROP},
            'a jump before it': {'forward': '\t\tiifname "hr-egress" jump from_egress\n' + self.POLICY_DROP},
            'nft fails': {'nft_status': 1},
        }
        for label, state in cases.items():
            with self.subTest(label):
                # When
                output = self.verdict(7, 0, listing=self.rule(4), **state)

                # Then
                self.assertIn('is not in the loaded forward chain', output)
                self.assertIn('failures=1', output)

    def test_givenRawRules_whenDockersPacketsRead_thenOnlyTheExactDropCounts(self):
        # Given: another address, another bridge, an accept and a rule with a further condition
        listing = (self.rule(3) + self.rule(100, address='172.34.0.2') + self.rule(200, bridge='!hr-kc-egress')
                   + self.rule(400, target='ACCEPT') + self.rule(800, extra=' tcp dpt:443'))

        # When
        output = self.run_functions(f'docker_direct_drops {self.ADDRESS} {self.BRIDGE}', listing=listing)

        # Then
        self.assertEqual('3', output.strip())

    def test_givenVerifyEgress_whenRead_thenEveryInboundProbeReadsDockersRuleBeforeIt(self):
        # Given
        text = script_text()

        # When / Then: one probe into hr-kc-egress and two into hr-alert-egress
        for name, address, bridge, before, probe, count in (
                ('kc_egress_denied', '172.32.0.30', 'hr-kc-egress', 'kc_docker_before', 'kc_inbound_output=', 1),
                ('alert_egress_denied', '172.34.0.20', 'hr-alert-egress', 'alert_docker_before', '', 2)):
            self.assertEqual(count, text.count(f'{before}=$(docker_direct_drops {address} {bridge})\n'), name)
            self.assertEqual(count, len(re.findall(rf'expect_inbound_drop {name} "\$\w+" {address} {bridge} "\${before}"', text)), name)
            if probe:
                self.assertLess(text.index(f'{before}='), text.index(probe))


if __name__ == '__main__':
    unittest.main()
