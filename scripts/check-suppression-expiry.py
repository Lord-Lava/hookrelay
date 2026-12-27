#!/usr/bin/env python3
"""Fail when a dependency-check suppression, an OSV exception or a Trivy exception is about to expire
or is malformed.

Remediation step R8.7 (audit finding L-12). Every <suppress until="YYYY-MM-DD"> in
backend/gradle/dependency-check-suppressions.xml must be re-reviewed or removed before it lapses;
the nightly workflow runs this check so the expiry cannot pass unnoticed. A suppression without an
until attribute also fails (AGENTS.md 4.5 requires an expiry). The same rule applies to every
ignoreUntil date of backend/osv-scanner.toml, whose entries each need one. Both fail from 30 days
before the date.

Every tracked *trivyignore.yaml is read too, wherever it is. Its limit is 7 days, not 30: these
exceptions wait for an upstream image and are approved for as little as 14 days, so a 30-day limit
would fail from the day of their approval and stop meaning anything. Seven days leave time for a new
review and the maintainer's decision. Trivy compares expired_at with the current time, so
expired_at is the FIRST day (UTC) on which an entry no longer works; the day before is the last one
covered. An entry without expired_at (which Trivy would honour for ever), a date that is not a plain
YYYY-MM-DD, or an entry in a form this line reader does not know fails as well, so none is skipped.
Standard library only (hence no YAML parser).
"""
import datetime
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
DEFAULT_FILE = REPOSITORY / 'backend/gradle/dependency-check-suppressions.xml'
DEFAULT_OSV_FILE = REPOSITORY / 'backend/osv-scanner.toml'
WARNING_DAYS = 30
TRIVY_WARNING_DAYS = 7
TRIVY_ITEM = re.compile(r'^ *- *(\{?) *(.*)$')
TRIVY_ID = re.compile(r'^id: *([^\s,}]+)')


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


def trivy_ignore_files(root: Path = REPOSITORY) -> list[Path]:
    """Every tracked Trivy ignore file: the scan scripts refuse an untracked one."""
    listed = subprocess.run(['git', '-C', str(root), 'ls-files', '-z', '--', '*trivyignore.yaml'],
                            capture_output=True, text=True, check=True).stdout
    return sorted(root / name for name in listed.split('\0') if name)


def trivy_entries(text: str) -> tuple[list[tuple[int, str, list[str]]], list[str]]:
    """The entries of a Trivy ignore file as (line, advisory, expired_at values), and what could not be read.

    Entries are the list items at the indent of the first one, as `- id: ...` with one key per line
    below it, or as `- {id: ..., expired_at: ...}` on one line. Deeper lines (package URLs, the text
    of a statement) are not read.
    """
    entries: list[tuple[int, str, list[str]]] = []
    problems: list[str] = []
    item_indent = None
    expiries: list[str] = []
    for number, raw in enumerate(text.splitlines(), start=1):
        line = re.sub(r'(^|\s+)#.*$', '', raw).rstrip()
        if not line:
            continue
        indent = len(line) - len(line.lstrip(' '))
        item = TRIVY_ITEM.match(line)
        if indent == 0 and item is None:
            if not re.fullmatch(r'[a-z]+:( \[\])?', line):
                problems.append(f'{number}: cannot read this line; write one entry per "- id:"')
            item_indent = None
        elif item is not None and item_indent in (None, indent):
            item_indent = indent
            flow = item.group(1) == '{'
            identifier = TRIVY_ID.match(item.group(2))
            expiries = re.findall(r'\bexpired_at: *([^,}]*)', line) if flow else []
            if identifier is None or flow != line.endswith('}'):
                problems.append(f'{number}: cannot read this entry; start it with its id and keep a '
                                f'{{...}} entry on one line')
            else:
                entries.append((number, identifier.group(1), expiries))
        elif item_indent is None:
            problems.append(f'{number}: cannot read this line; write one entry per "- id:"')
        elif indent == item_indent + 2 and line.lstrip().startswith('expired_at:'):
            expiries.append(line.split(':', 1)[1])
    return entries, problems


def check_trivy(name: str, text: str, today: datetime.date) -> list[str]:
    """Every entry needs one plain expired_at date more than TRIVY_WARNING_DAYS ahead."""
    entries, unreadable = trivy_entries(text)
    problems = [f'{name}:{problem}' for problem in unreadable]
    for number, advisory, expiries in entries:
        where = f'{name}:{number}: {advisory}'
        values = [value.strip() for value in expiries]
        if not values:
            problems.append(f'{where}: no expired_at (an expiry is required)')
            continue
        try:
            if len(values) != 1 or not re.fullmatch(r'\d{4}-\d{2}-\d{2}', values[0]):
                raise ValueError
            expiry = datetime.date.fromisoformat(values[0])
        except ValueError:
            problems.append(f'{where}: malformed expired_at {values} (one plain YYYY-MM-DD is required)')
            continue
        remaining = (expiry - today).days
        if remaining <= 0:
            problems.append(f'{where}: no longer works since {expiry}, so Trivy reports the finding again; '
                            f're-review or remove it')
        elif remaining <= TRIVY_WARNING_DAYS:
            problems.append(f'{where}: stops working on {expiry}, in {remaining} day{"s" if remaining > 1 else ""} '
                            f'(limit {TRIVY_WARNING_DAYS}); re-review or remove it')
    return problems


def main(today: datetime.date | None = None) -> int:
    today = today or datetime.datetime.now(datetime.timezone.utc).date()
    problems = check(DEFAULT_FILE.read_text(encoding='utf-8'), today)
    problems += check_osv(DEFAULT_OSV_FILE.read_text(encoding='utf-8'), today)
    trivy_files = trivy_ignore_files()
    for file in trivy_files:
        problems += check_trivy(file.relative_to(REPOSITORY).as_posix(), file.read_text(encoding='utf-8'), today)
    for problem in problems:
        print(f'FAIL {problem}')
    if problems:
        return 1
    print(f'Suppression expiry: every suppression in {DEFAULT_FILE.name} and every exception in '
          f'{DEFAULT_OSV_FILE.name} expires in more than {WARNING_DAYS} days; '
          f'every exception in the {len(trivy_files)} Trivy ignore files works for more than {TRIVY_WARNING_DAYS} days')
    return 0


if __name__ == '__main__':
    sys.exit(main())
