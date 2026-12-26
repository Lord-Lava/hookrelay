#!/usr/bin/env python3
"""Checks a run log and a transcript export for any file-captured value (staging-game-day.md,
section 1, Delegated conductor (P11), item 3: a value that reaches an output or the transcript is
section 5's stop "a secret value appears in an output").

  gd-hygiene.py PATH...      files or directories (searched recursively) to scan

It compares SHA-256 digests only: the values directory's hygiene index (.hygiene-index, written by
every capture of gdlib.write_value, superseded values included) holds the digest and byte length of
each value and of its derived forms (JSON-escaped, URL-encoded, lower case, a link's token, a
browser state's cookies); the digests of the value files present now are added in memory. Each file
is scanned as written, with JSON string escapes decoded, and with all white space removed (a value
wrapped across lines). It prints names, file paths and counts only. Run it before gd-values.py delete --all, which deletes
the index. Exit 0 when no value appears, 1 when one does, 2 on a usage error.
"""
import argparse
import hashlib
import os
import re
import sys
from collections import Counter, defaultdict
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import gdlib  # noqa: E402
from gdlib import GdError  # noqa: E402

JSON_ESCAPE = re.compile(rb'\\(u[0-9a-fA-F]{4}|["\\/bfnrt])')
SIMPLE = {b'"': b'"', b'\\': b'\\', b'/': b'/', b'b': b'\b', b'f': b'\f', b'n': b'\n', b'r': b'\r', b't': b'\t'}


def load_index():
    """{(length, scope): {digest: name}}; scope 'run' (the form holds no separator) or 'whole'."""
    data = gdlib.read_index()
    if data is None:
        raise GdError('no hygiene index: no value was captured with gdlib (or it was deleted)', 2)
    index = defaultdict(dict)
    for line in data.decode('utf-8').splitlines():
        name, length, digest, scope = line.split('\t')
        index[(int(length), scope)][bytes.fromhex(digest)] = name
    # the current value files too, whoever wrote them (digests in memory only)
    for name, forms in gdlib.known_values().items():
        for form in forms:
            encoded = form.encode()
            scope = 'whole' if gdlib.SEPARATORS.search(encoded) else 'run'
            index[(len(encoded), scope)][hashlib.sha256(encoded).digest()] = name
    if not index:
        raise GdError('the hygiene index is empty', 2)
    return index


def unescape_json(data):
    def replace(match):
        token = match.group(1)
        if token[:1] == b'u':
            return chr(int(token[1:], 16)).encode('utf-8', errors='replace')
        return SIMPLE[token]
    return JSON_ESCAPE.sub(replace, data)


def matches(text, index, scope):
    """Counter of the names whose indexed digests of `scope` match a window of `text`."""
    found = Counter()
    for (length, entry_scope), digests in index.items():
        if entry_scope != scope or length > len(text):
            continue
        for start in range(len(text) - length + 1):
            name = digests.get(hashlib.sha256(text[start:start + length]).digest())
            if name:
                found[name] += 1
    return found


def scan(data, index):
    """{name: occurrences} of the indexed values in `data`: the most found in any of its three readings
    (as written, JSON escapes decoded, white space removed)."""
    counts = Counter()
    for reading in (data, unescape_json(data), re.sub(rb'\s+', b'', data)):
        found = matches(reading, index, 'whole')
        for run in gdlib.SEPARATORS.split(reading):
            found.update(matches(run, index, 'run'))
        for name, count in found.items():
            counts[name] = max(counts[name], count)
    return dict(counts)


def files(paths):
    for path in paths:
        if path.is_file():
            yield path
        elif path.is_dir():
            for root, _, names in os.walk(path):
                for name in sorted(names):
                    candidate = Path(root) / name
                    if candidate.is_file() and not candidate.is_symlink():
                        yield candidate
        else:
            raise GdError(f'{path}: not a readable file or directory', 2)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    parser.add_argument('paths', nargs='+', type=Path)
    args = parser.parse_args(argv)
    try:
        index = load_index()
        names = {name for digests in index.values() for name in digests.values()}
        scanned, leaks = 0, 0
        for path in files(args.paths):
            scanned += 1
            for name, count in sorted(scan(path.read_bytes(), index).items()):
                leaks += 1
                print(f'{path}: {name} appears {count} time(s)', flush=True)
        if leaks:
            print(f'gd-hygiene: FAIL: {leaks} value(s) found in {scanned} files (section 5: a secret value '
                  f'appears in an output)', flush=True)
            return 1
        print(f'gd-hygiene: clean: {scanned} files, {len(names)} values ({sum(map(len, index.values()))} digests)')
        return 0
    except GdError as error:
        return gdlib.fail(str(error), error.code)


if __name__ == '__main__':
    sys.exit(main())
