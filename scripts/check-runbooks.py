#!/usr/bin/env python3
"""Lint the operator runbooks, the alert rules and the Alertmanager config (remediation step R8.6).

Checks, exit 1 with one line per violation:
  - every canonical runbook of docs/runbooks/README.md exists, is listed in the index and has the
    seven level-2 sections in order (Trigger, Severity, Diagnosis, Actions, Verification, Rollback,
    Escalation);
  - every rule of deploy/alerts/*.yml has annotations.runbook_url that names an existing runbook
    and an existing heading anchor;
  - no ```sql block holds a bind placeholder (?, :name, $1, <name>) or mutates deliveries or
    delivery_attempts (fencing: delivery state changes only through the application);
  - the inhibition rules of deploy/observability/alertmanager.yml name existing alerts and no
    receiver is called "placeholder".
The SQL itself is validated against the migrated schema by RunbookQueriesIntegrationTest. Python
standard library only; rules and Alertmanager config are read with a small line parser.
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SECTIONS = ['Trigger', 'Severity', 'Diagnosis', 'Actions', 'Verification', 'Rollback', 'Escalation']
URL_PREFIX = 'https://github.com/Lord-Lava/hookrelay/blob/main/docs/runbooks/'
SQL_BLOCK = re.compile(r'^[ \t]*```sql[ \t]*\n(.*?)^[ \t]*```', re.S | re.M)
FENCE = re.compile(r'^[ \t]*```')
HEADING = re.compile(r'^(#{1,6})[ \t]+(.+?)[ \t]*$')
FORBIDDEN_WRITE = re.compile(r'\b(UPDATE|DELETE\s+FROM|INSERT\s+INTO)\s+(deliveries|delivery_attempts)\b', re.I)
# The canonical set of docs/runbooks/README.md: 21 (R6.3, completed by R8.6) + 2 (R8.4) + 2 (step A.1,
# Keycloak) + 1 (R8.4b, the unlock after a boot) + 1 (E5, transactional email) + 1 (step DD.5, the
# developer documentation's deploy) + 3 (step MW.5, the marketing site's deploy, secrets and restore)
# + 1 (step MW.6, the waitlist on production) + 1 (step MW.8, the end of the waitlist).
CANONICAL_COUNT = 33


def headings(text):
    """(level, title) of every Markdown heading outside fenced code."""
    found, fenced = [], False
    for line in text.splitlines():
        if FENCE.match(line):
            fenced = not fenced
        elif not fenced:
            match = HEADING.match(line)
            if match:
                found.append((len(match.group(1)), match.group(2)))
    return found


def slug(title):
    """GitHub's heading anchor: lower case, punctuation dropped, spaces to hyphens."""
    title = title.lower().replace('`', '')
    title = re.sub(r'[^\w\- ]', '', title)
    return title.replace(' ', '-')


def canonical_runbooks(readme):
    return re.findall(r'^\| \[`([a-z0-9-]+\.md)`\]', readme, re.M)


def lint_runbook(name, text, index):
    problems = []
    levels = headings(text)
    if not levels or levels[0][0] != 1:
        problems.append(f'{name}: no level-1 title')
    sections = [title for level, title in levels if level == 2]
    if sections != SECTIONS:
        missing = [section for section in SECTIONS if section not in sections]
        detail = f'missing {missing}' if missing else f'found {sections}'
        problems.append(f'{name}: sections must be {SECTIONS} in order ({detail})')
    if f'[`{name}`]' not in index:
        problems.append(f'{name}: not listed in docs/runbooks/README.md')
    for number, block in enumerate(SQL_BLOCK.findall(text), 1):
        problems += lint_sql(f'{name} sql block {number}', block)
    return problems


def lint_sql(where, block):
    code = '\n'.join(line for line in block.splitlines() if not line.strip().startswith('--'))
    code = re.sub(r"'(?:[^']|'')*'", "''", code)  # string literals hold ':' and '?' legitimately
    code = code.replace('::', '')
    problems = []
    if re.search(r'\?|(?<![\w:]):[A-Za-z_]\w*|\$\d+|<[A-Za-z_][\w -]*>', code):
        problems.append(f'{where}: bind placeholder or value to fill in; use literal example values')
    if FORBIDDEN_WRITE.search(code):
        problems.append(f'{where}: writes deliveries or delivery_attempts; recovery is a code path (fencing)')
    return problems


def rules(text):
    """[(alert, runbook_url or None)] from a Prometheus rules file."""
    found = []
    for line in text.splitlines():
        alert = re.match(r'\s*- alert:\s*(\S+)', line)
        url = re.match(r'\s*runbook_url:\s*(\S+)', line)
        if alert:
            found.append([alert.group(1), None])
        elif url and found:
            found[-1][1] = url.group(1)
    return [tuple(item) for item in found]


def lint_rules(name, text, runbooks):
    problems = []
    for alert, url in rules(text):
        if not url:
            problems.append(f'{name}: {alert} has no runbook_url')
        elif not url.startswith(URL_PREFIX) or '#' not in url:
            problems.append(f'{name}: {alert} runbook_url must be {URL_PREFIX}<file>.md#<anchor>')
        else:
            file, anchor = url[len(URL_PREFIX):].split('#', 1)
            if file not in runbooks:
                problems.append(f'{name}: {alert} points at missing runbook {file}')
            elif anchor not in {slug(title) for _, title in headings(runbooks[file])}:
                problems.append(f'{name}: {alert} points at missing anchor {file}#{anchor}')
    return problems


def lint_alertmanager(text, alerts):
    problems = []
    if re.search(r'^\s*-?\s*name:\s*placeholder\b|receiver:\s*placeholder\b', text, re.M):
        problems.append('alertmanager.yml: the placeholder receiver must be replaced by real receivers')
    names = set(re.findall(r'HookRelay[A-Za-z0-9]+', text))
    for unknown in sorted(names - set(alerts)):
        problems.append(f'alertmanager.yml: inhibition names unknown alert {unknown}')
    return problems


def lint(root):
    root = Path(root)
    runbook_dir = root / 'docs' / 'runbooks'
    readme = (runbook_dir / 'README.md').read_text()
    names = canonical_runbooks(readme)
    problems = []
    runbooks = {}
    if len(names) != CANONICAL_COUNT:
        problems.append(f'README.md: {len(names)} canonical runbooks listed, expected {CANONICAL_COUNT}')
    for name in names:
        path = runbook_dir / name
        if not path.is_file():
            problems.append(f'{name}: listed in README.md but missing')
            continue
        runbooks[name] = path.read_text()
        problems += lint_runbook(name, runbooks[name], readme)
    extra = {p.name for p in runbook_dir.glob('*.md')} - set(names) - {'README.md'}
    problems += [f'{name}: not in the canonical list of README.md' for name in sorted(extra)]
    alerts = []
    for file in sorted((root / 'deploy' / 'alerts').glob('*.yml')):
        text = file.read_text()
        alerts += [alert for alert, _ in rules(text)]
        problems += lint_rules(file.name, text, runbooks)
    problems += lint_alertmanager((root / 'deploy' / 'observability' / 'alertmanager.yml').read_text(), alerts)
    return problems


def main():
    problems = lint(ROOT)
    for problem in problems:
        print(problem, file=sys.stderr)
    if problems:
        return 1
    print('check-runbooks: ok')
    return 0


if __name__ == '__main__':
    sys.exit(main())
