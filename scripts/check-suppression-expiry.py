#!/usr/bin/env python3
"""Fail when a dependency-check suppression or OSV exception expires within 30 days or is malformed.

Remediation step R8.7 (audit finding L-12). Every <suppress until="YYYY-MM-DD"> in
backend/gradle/dependency-check-suppressions.xml must be re-reviewed or removed before it lapses;
the nightly workflow runs this check so the expiry cannot pass unnoticed. A suppression without an
until attribute also fails (AGENTS.md 4.5 requires an expiry). The same rule applies to every
ignoreUntil date of backend/osv-scanner.toml, whose entries each need one. Standard library only.
"""
import datetime
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

DEFAULT_FILE = Path(__file__).resolve().parent.parent / 'backend/gradle/dependency-check-suppressions.xml'
DEFAULT_OSV_FILE = Path(__file__).resolve().parent.parent / 'backend/osv-scanner.toml'
WARNING_DAYS = 30


def check(xml_text: str, today: datetime.date) -> list[str]:
    problems: list[str] = []
    root = ET.fromstring(xml_text)
    index = 0
    for element in root.iter():
        if element.tag.rsplit('}', 1)[-1] != 'suppress':
            continue
        index += 1
        until = element.get('until')
        if until is None:
            problems.append(f'suppression #{index}: no until attribute (an expiry is required)')
            continue
        try:
            expiry = datetime.date.fromisoformat(until[:10])
        except ValueError:
            problems.append(f'suppression #{index}: malformed until="{until}"')
            continue
        remaining = (expiry - today).days
        if remaining <= WARNING_DAYS:
            problems.append(f'suppression #{index}: until="{until}" is {remaining} days away '
                            f'(limit {WARNING_DAYS}); re-review or remove it')
    if index == 0:
        problems.append('no suppressions found; the file or its namespace changed')
    return problems


def check_osv(toml_text: str, today: datetime.date) -> list[str]:
    """Every [[IgnoredVulns]] entry needs a parsable ignoreUntil date beyond the warning window."""
    problems: list[str] = []
    entries = re.split(r'^\[\[IgnoredVulns\]\]\s*$', toml_text, flags=re.M)[1:]
    for index, entry in enumerate(entries, start=1):
        match = re.search(r'^ignoreUntil\s*=\s*(\S+)', entry, flags=re.M)
        if match is None:
            problems.append(f'OSV exception #{index}: no ignoreUntil (an expiry is required)')
            continue
        try:
            expiry = datetime.date.fromisoformat(match.group(1).strip('"\''))
        except ValueError:
            problems.append(f'OSV exception #{index}: malformed ignoreUntil={match.group(1)}')
            continue
        remaining = (expiry - today).days
        if remaining <= WARNING_DAYS:
            problems.append(f'OSV exception #{index}: ignoreUntil={expiry} is {remaining} days away '
                            f'(limit {WARNING_DAYS}); re-review or remove it')
    return problems


def main() -> int:
    today = datetime.date.today()
    problems = check(DEFAULT_FILE.read_text(encoding='utf-8'), today)
    problems += check_osv(DEFAULT_OSV_FILE.read_text(encoding='utf-8'), today)
    for problem in problems:
        print(f'FAIL {problem}')
    if problems:
        return 1
    print(f'Suppression expiry: every suppression in {DEFAULT_FILE.name} and every exception in '
          f'{DEFAULT_OSV_FILE.name} expires in more than {WARNING_DAYS} days')
    return 0


if __name__ == '__main__':
    sys.exit(main())
