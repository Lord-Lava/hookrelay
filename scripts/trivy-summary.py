#!/usr/bin/env python3
"""Print the unsuppressed findings of a Trivy JSON report as one line each (scripts/scan-containers.sh).

Usage: python3 scripts/trivy-summary.py --subject SUBJECT REPORT.json

Trivy writes the findings of the gates only to their JSON reports, so a failed scan used to show
nothing in the job log. scan-containers.sh calls this after each gate. SUBJECT names what was scanned
(the image reference, or "tracked files" for the secret scan). Each line names:
  vulnerability  FINDING <subject> <target> <advisory> <severity> <package> <installed> -> <fixed>
  secret         FINDING <subject> <file path> secret rule <rule ID>
For a secret, only the rule ID and the path are printed, never the match, the code excerpt or the
title, so no secret material reaches the log. The report holds only what the gate selected: the image
scans pass --severity HIGH,CRITICAL. Findings that an ignore file suppressed (with --show-suppressed
Trivy lists them under ExperimentalModifiedFindings) are counted in the closing line, not listed.
C0 and C1 control characters, the Unicode line and paragraph separators and the bidirectional
marks, embeddings, overrides and isolates in report values are replaced, so a crafted package name
can neither forge log lines nor reorder the text a reader sees. Standard library only. Exit status
0 without unsuppressed findings, 1 with at least one, and 2 when the report is missing, is not a
Trivy JSON report or has a malformed structure or text (the scan did not complete: not verified).
"""
import argparse
import json
import re
import sys
from pathlib import Path

# C0 and C1 controls; U+2028 and U+2029 (line and paragraph separators); U+200E, U+200F and
# U+202A-U+202E, U+2066-U+2069 (bidirectional marks, embeddings, overrides and isolates).
CONTROL = re.compile(r'[\x00-\x1f\x7f-\x9f\u2028\u2029\u200e\u200f\u202a-\u202e\u2066-\u2069]')


def clean(value, missing='?'):
    """A report value as printable text: control and bidirectional characters replaced, empty
    values marked."""
    text = CONTROL.sub('?', str(value if value is not None else ''))
    return text if text else missing


def findings(report, subject):
    """The lines of the unsuppressed findings and the number of suppressed ones."""
    lines = []
    suppressed = 0
    for result in report.get('Results') or []:
        target = clean(result.get('Target'))
        for vulnerability in result.get('Vulnerabilities') or []:
            lines.append(' '.join((
                'FINDING', subject, target,
                clean(vulnerability.get('VulnerabilityID')),
                clean(vulnerability.get('Severity')),
                clean(vulnerability.get('PkgName')),
                clean(vulnerability.get('InstalledVersion')), '->',
                clean(vulnerability.get('FixedVersion'), missing='(no fix)'))))
        for secret in result.get('Secrets') or []:
            lines.append(f'FINDING {subject} {target} secret rule {clean(secret.get("RuleID"))}')
        suppressed += len(result.get('ExperimentalModifiedFindings') or [])
    return lines, suppressed


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--subject', required=True, help='what was scanned, for example the image reference')
    parser.add_argument('report', type=Path, help='Trivy JSON report (--format json)')
    args = parser.parse_args(argv)
    subject = clean(args.subject)
    try:
        report = json.loads(args.report.read_text(encoding='utf-8'))
    except (OSError, UnicodeDecodeError, ValueError) as error:
        print(f'trivy-summary: {subject}: cannot read the report {args.report.name} ({type(error).__name__}); '
              'the scan did not complete (not verified)', file=sys.stderr)
        return 2
    if not isinstance(report, dict) or 'SchemaVersion' not in report:
        print(f'trivy-summary: {subject}: {args.report.name} is not a Trivy JSON report (not verified)',
              file=sys.stderr)
        return 2
    try:
        lines, suppressed = findings(report, subject)
        for line in lines:
            line.encode('utf-8')  # a lone surrogate from the JSON cannot be written to the log
    except (AttributeError, TypeError, UnicodeEncodeError) as error:
        print(f'trivy-summary: {subject}: {args.report.name} has a malformed structure or text '
              f'({type(error).__name__}); not verified', file=sys.stderr)
        return 2
    for line in lines:
        print(line)
    print(f'trivy-summary: {subject}: {len(lines)} unsuppressed finding(s), {suppressed} suppressed '
          f'(listed in {args.report.name})')
    return 1 if lines else 0


if __name__ == '__main__':
    sys.exit(main())
