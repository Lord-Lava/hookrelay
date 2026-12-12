#!/usr/bin/env python3
"""Check the Java trust of a built hookrelay-keycloak image (AUTH_PLAN decision D-A21, CVE-2026-91403).

The final stage of deploy/keycloak/Dockerfile deletes the eMudhra root from the image's Java trust
store and blocks, in the JDK's lib/security/blocked.certs, the eMudhra intermediates that roots still
in the store certify. This check runs on the image that was actually built (verify.yml, after the
image builds) and on the running container of the live smoke (scripts/verify-compose-prod.py):

  trust store   `keytool -list -v -cacerts` lists 100 or more entries, one Owner line per entry (the
                listing parsed), no Owner or Issuer of eMudhra or emSign (any case), and not the root
                AAA Certificate Services, to which the 32 revoked eMudhra intermediates of the CCADB
                chain (a store that trusts it again needs the CCADB check repeated);
  blocked.certs starts with "Algorithm=SHA-256" and holds every 64-hex fingerprint of the
                Dockerfile's final stage.

Usage: scripts/check-keycloak-trust.py --image hookrelay-keycloak:local
Prints one line per finding; exit status 0 when the image passes, 1 on a finding or when the image
could not be inspected (not verified), 2 on a usage error. Standard library only; the containers run
without network, as the image's own user.
"""
import argparse
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DOCKERFILE = ROOT / 'deploy' / 'keycloak' / 'Dockerfile'
FINGERPRINT = re.compile(r'\b[0-9A-F]{64}\b')
EMUDHRA = re.compile(r'^(Owner|Issuer): .*(emudhra|emsign)', re.IGNORECASE | re.MULTILINE)
AAA_ROOT = re.compile(r'^Owner: .*AAA Certificate Services', re.MULTILINE)
MINIMUM_ENTRIES = 100
# The JDK's blocked.certs, found through the java binary (lib/security resolves to /etc/java/... on UBI 9).
BLOCKED_CERTS = 'cat "$(readlink -f "$(dirname "$(readlink -f "$(command -v java)")")/../lib/security/blocked.certs")"'


def expected_fingerprints(dockerfile):
    """The fingerprints the final stage of the Dockerfile blocks (none when it has one stage only)."""
    if '\nFROM ' not in dockerfile:
        return []
    final = dockerfile[dockerfile.rindex('\nFROM '):]
    return sorted(set(FINGERPRINT.findall(final)))


def trust_problems(listing, blocked, expected):
    """Findings for a `keytool -list -v -cacerts` listing and the text of blocked.certs."""
    problems = []
    entries = listing.count('trustedCertEntry')
    if entries < MINIMUM_ENTRIES:
        problems.append(f'the trust store lists {entries} entries, expected {MINIMUM_ENTRIES} or more')
    owners = len(re.findall(r'^Owner: ', listing, re.MULTILINE))
    if owners != entries:
        problems.append(f'the listing did not parse: {owners} Owner lines for {entries} entries')
    for match in EMUDHRA.finditer(listing):
        problems.append(f'the trust store still trusts eMudhra: {match.group(0)[:120]}')
    for match in AAA_ROOT.finditer(listing):
        problems.append(f'the trust store holds the root AAA Certificate Services again (CCADB re-check): {match.group(0)[:120]}')
    lines = blocked.splitlines()
    if not lines or lines[0].strip() != 'Algorithm=SHA-256':
        problems.append('blocked.certs does not start with Algorithm=SHA-256')
    present = {line.strip().upper() for line in lines}
    for fingerprint in expected:
        if fingerprint not in present:
            problems.append(f'blocked.certs lacks {fingerprint}')
    return problems


def run(image, *arguments):
    result = subprocess.run(['docker', 'run', '--rm', '--network', 'none', *arguments[:2], image, *arguments[2:]],
                            capture_output=True, text=True, timeout=300, check=False)
    if result.returncode != 0:
        raise RuntimeError(f'docker run {" ".join(arguments)} exited {result.returncode}: '
                           f'{result.stderr.strip()[-300:]}')
    return result.stdout


def main():
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    parser.add_argument('--image', required=True, help='the built hookrelay-keycloak image')
    arguments = parser.parse_args()
    expected = expected_fingerprints(DOCKERFILE.read_text(encoding='utf-8'))
    try:
        listing = run(arguments.image, '--entrypoint', 'keytool', '-list', '-v', '-cacerts', '-storepass', 'changeit')
        blocked = run(arguments.image, '--entrypoint', '/bin/bash', '-c', BLOCKED_CERTS)
    except (RuntimeError, OSError, subprocess.TimeoutExpired) as error:
        print(f'check-keycloak-trust: {arguments.image} could not be inspected (not verified): {error}', file=sys.stderr)
        return 1
    problems = trust_problems(listing, blocked, expected)
    for problem in problems:
        print(f'check-keycloak-trust: {problem}', file=sys.stderr)
    if problems:
        return 1
    print(f'check-keycloak-trust: {arguments.image} trusts no eMudhra root ({listing.count("trustedCertEntry")} '
          f'entries) and blocks the {len(expected)} eMudhra intermediates of deploy/keycloak/Dockerfile')
    return 0


if __name__ == '__main__':
    sys.exit(main())
