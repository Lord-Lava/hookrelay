#!/usr/bin/env python3
"""Fail when project documentation contains unfilled template tokens, workstation paths or broken links.

Audit finding M-28: a verification record shipped with a literal template token and a developer
workstation path. This lint keeps such residue out of the documentation set, and keeps every
relative link resolvable (docs/VERIFICATION_POLICY.md, remediation step R7.4).

Rules (applied outside fenced code blocks and HTML comments):
  template-token    a line that consists solely of an UPPER_SNAKE token of six or more characters
  mustache          a {{...}} template expression
  todo-marker       a standalone TODO, TBD, FIXME or XXX word
  workstation-path  a /home/<user>/ or /Users/<user>/ path
  lorem-ipsum       filler text
  broken-link       a relative Markdown link or image ([text](target), ![alt](target) or a
                    "[label]: target" definition) whose file or directory does not exist; the
                    target is resolved against the linking file (a leading / against the
                    repository root), without its #fragment or ?query, as written or
                    percent-decoded. Links with a scheme (https:, mailto:) or only a fragment,
                    and links inside inline code spans, are not checked.

A line that contains the comment ``<!-- docs-lint: allow -->`` is exempt. Use it rarely and say why
in the surrounding text. Output: ``file:line: rule: text``; exit status 1 when anything is found.
Standard library only.
"""
import argparse
import re
import sys
from pathlib import Path
from urllib.parse import unquote

DEFAULT_ROOT = Path(__file__).resolve().parent.parent
SCOPE_FILES = (
    'README.md',
    'CONTRIBUTING.md',
    'AGENTS.md',
    'HOOKRELAY_OVERVIEW.md',
    'postman/README.md',
    'infrastructure/README.md',
    'frontend/README.md',
    'docs-site/README.md',
)
# deploy/**: the deployment READMEs (remediation step R8.3) are operator procedures with links.
# docs-site/src/content/**: the developer documentation site's pages (step DD.1 of
# docs/DEVELOPER_DOCS_PLAN.md), Markdown and MDX.
SCOPE_GLOBS = ('docs/**/*.md', 'deploy/**/*.md', 'docs-site/src/content/**/*.md', 'docs-site/src/content/**/*.mdx')

# Narrow per-file rule exemptions. Each entry needs a reason; never exempt a whole file.
RULE_EXEMPTIONS = {
    # The remediation master plan is frozen for the whole programme (no step may modify it). It
    # names the maintainer's checkout path on purpose and quotes the syntax it specifies
    # (Postman {{base_url}} variables, docker --format templates, the words TODO/TBD that this
    # lint forbids), so those three rules are waived for it. The template-token and lorem-ipsum
    # rules still apply.
    'docs/PRODUCTION_REMEDIATION_MASTER_PLAN.md': frozenset(
        {'workstation-path', 'mustache', 'todo-marker'}),
}

# Rule exemptions for every file under a directory, each with its reason.
PREFIX_EXEMPTIONS = {
    # The site's pages link to site routes (/quickstart/, /guides/verify-signatures/#receivers), not
    # to repository files; scripts/check-docs-site-links.py checks those links and their fragments on
    # the built pages, where the routes exist. Every other rule applies.
    'docs-site/src/content/': frozenset({'broken-link'}),
}

ALLOW_MARKER = '<!-- docs-lint: allow -->'
FENCE = re.compile(r'^\s*(`{3,}|~{3,})')
RULES = (
    ('template-token', re.compile(r'^[A-Z][A-Z0-9_]{5,}$'), True),
    ('mustache', re.compile(r'\{\{.*?\}\}'), False),
    ('todo-marker', re.compile(r'(?<![A-Za-z0-9_])(?:TODO|TBD|FIXME|XXX)(?![A-Za-z0-9_])'), False),
    ('workstation-path', re.compile(r'(?<![\w.:/-])/(?:home|Users)/[^/\s`\'"<>]+/'), False),
    ('lorem-ipsum', re.compile(r'lorem\s+ipsum', re.IGNORECASE), False),
)
INLINE_CODE = re.compile(r'(`+)(?:(?!\1).)+?\1')
INLINE_LINK = re.compile(
    r'!?\[[^\]]*\]\(\s*(<[^>]*>|[^)\s]+)(?:\s+(?:"[^"]*"|\'[^\']*\'))?\s*\)')
REFERENCE_DEFINITION = re.compile(r'^\s{0,3}\[[^\]]+\]:\s*(<[^>]*>|\S+)')
SCHEME = re.compile(r'^[A-Za-z][A-Za-z0-9+.-]*:')


def link_targets(visible):
    """Return the relative link targets of one visible line, without fragment or query."""
    text = INLINE_CODE.sub('', visible)
    raw = [match.group(1) for match in INLINE_LINK.finditer(text)]
    definition = REFERENCE_DEFINITION.match(text)
    if definition:
        raw.append(definition.group(1))
    targets = []
    for target in raw:
        target = target[1:-1] if target.startswith('<') and target.endswith('>') else target
        if not target or target.startswith('#') or SCHEME.match(target):
            continue
        path = re.split(r'[#?]', target, maxsplit=1)[0]
        if path:
            targets.append(path)
    return targets


def resolves(root, relative_path, target):
    base = Path(root) if target.startswith('/') else (Path(root) / relative_path).parent
    candidates = {target.lstrip('/'), unquote(target).lstrip('/')}
    return any((base / candidate).exists() for candidate in candidates)


def strip_html_comments(line, in_comment):
    """Return the line without HTML comment content and whether a comment is still open."""
    visible = []
    position = 0
    while position < len(line):
        if in_comment:
            end = line.find('-->', position)
            if end < 0:
                return ''.join(visible), True
            position = end + 3
            in_comment = False
        else:
            start = line.find('<!--', position)
            if start < 0:
                visible.append(line[position:])
                break
            visible.append(line[position:start])
            position = start + 4
            in_comment = True
    return ''.join(visible), in_comment


def scan_text(relative_path, text, root=None):
    """Return findings as (relative_path, line_number, rule, text) tuples.

    Links are checked only when ``root``, the repository root, is given.
    """
    exempt = RULE_EXEMPTIONS.get(relative_path, frozenset()).union(
        *(rules for prefix, rules in PREFIX_EXEMPTIONS.items() if relative_path.startswith(prefix)))
    findings = []
    fence = None
    in_comment = False
    for number, raw in enumerate(text.splitlines(), start=1):
        if not in_comment:
            match = FENCE.match(raw)
            marker = match.group(1) if match else None
            if fence is None and marker:
                fence = marker
                continue
            if fence is not None:
                # A closing fence repeats the opening character at least as often, alone on its line.
                if marker and marker[0] == fence[0] and len(marker) >= len(fence) \
                        and raw.strip() == marker:
                    fence = None
                continue
        visible, in_comment = strip_html_comments(raw, in_comment)
        if ALLOW_MARKER in raw:
            continue
        for rule, pattern, whole_line in RULES:
            if rule in exempt:
                continue
            candidate = visible.strip() if whole_line else visible
            if (pattern.fullmatch(candidate) if whole_line else pattern.search(candidate)):
                findings.append((relative_path, number, rule, raw.strip()))
        if root is not None and 'broken-link' not in exempt:
            for target in link_targets(visible):
                if not resolves(root, relative_path, target):
                    findings.append((relative_path, number, 'broken-link', target))
    return findings


def scope_paths(root):
    paths = [root / name for name in SCOPE_FILES if (root / name).is_file()]
    for pattern in SCOPE_GLOBS:
        paths.extend(sorted(root.glob(pattern)))
    return paths


def relative_name(root, path):
    try:
        return path.resolve().relative_to(root.resolve()).as_posix()
    except ValueError:
        return path.as_posix()


def scan(root, paths=None):
    root = Path(root)
    selected = [Path(p) if Path(p).is_absolute() else root / p for p in paths] if paths \
        else scope_paths(root)
    findings = []
    for path in selected:
        text = path.read_text(encoding='utf-8')
        findings.extend(scan_text(relative_name(root, path), text, root))
    return selected, findings


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--root', type=Path, default=DEFAULT_ROOT,
                        help='repository root to scan (default: the parent of scripts/)')
    parser.add_argument('--paths', nargs='+',
                        help='scan these files instead of the default scope (relative to --root)')
    args = parser.parse_args(argv)
    selected, findings = scan(args.root, args.paths)
    for path, number, rule, text in findings:
        print(f'{path}:{number}: {rule}: {text}')
    status = 'FAIL' if findings else 'OK'
    print(f'{status}: {len(findings)} documentation findings in {len(selected)} files', file=sys.stderr)
    return 1 if findings else 0


if __name__ == '__main__':
    sys.exit(main())
