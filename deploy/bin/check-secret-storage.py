#!/usr/bin/env python3
"""Refuse secret storage that could reach a disk (remediation step R8.4b, ADR-025, docs/secrets.md).

  check-secret-storage.py --path /run/hookrelay/secrets [--path DIRECTORY ...]

deploy/bin/unlock.sh runs it before it reads the age identity, and deploy/bin/deploy.sh before any
container changes. It refuses, naming each reason and never a value:

  tmpfs      a --path (or, while it does not exist yet, its nearest existing parent) whose mount is
             not tmpfs. The path is resolved first (a symbolic link counts where it points), then
             the mount is the last entry of the mount table with the longest mount point that
             contains it (a later mount on the same point hides an earlier one).
  swap       an active swap area that is not encrypted: tmpfs pages can be swapped out, so any swap
             would put rendered secrets and the identity on a disk. Accepted: zram (compressed RAM),
             and a swap partition or a swap file on a filesystem whose block device is dm-crypt
             (device-mapper UUID CRYPT-..., as cryptsetup creates for LUKS and plain mode), directly
             or below LVM (every lower device of a device-mapper device must then be encrypted).
             Everything else, and a device that cannot be resolved, is refused.
  identity   an age identity on a disk: a file at one of the paths that earlier procedures or SOPS's
             defaults use (IDENTITY_PATHS below), or any regular file under /etc/hookrelay that holds
             an age secret key (AGE-SECRET-KEY-1...). The host identity lives only in the private
             tmpfs file of an unlock.

Linux only: the mount table is /proc/self/mountinfo, the swap table /proc/swaps and the devices
/sys/dev/block/<major>:<minor>. The functions take the table texts and a device resolver, so
scripts/test_check_secret_storage.py exercises them without a Linux host; the command line always
reads the real tables. Standard library only. Exit status 1 on any refusal, 2 on a usage error.
"""
import argparse
import os
import re
import stat
import sys
from pathlib import Path

MOUNTINFO = Path('/proc/self/mountinfo')
SWAPS = Path('/proc/swaps')
SYS_DEV_BLOCK = Path('/sys/dev/block')
# Where an age identity was documented to live before R8.4b (the host identity of R8.4's
# deploy/README.md step 3 and docs/secrets.md; the dump identity of the restore example in
# docs/runbooks/keycloak-outage.md) and where SOPS looks for one by default
# ($XDG_CONFIG_HOME/sops/age/keys.txt) for root and the operator account of deploy/azure/README.md.
IDENTITY_PATHS = (Path('/etc/hookrelay/age.key'), Path('/root/hookrelay-backup.age.key'),
                  Path('/root/.config/sops/age/keys.txt'), Path('/home/deploy/.config/sops/age/keys.txt'))
IDENTITY_SCAN = (Path('/etc/hookrelay'),)
IDENTITY_MARKER = b'AGE-SECRET-KEY-1'
SCAN_LIMIT = 1024 * 1024
TMPFS = 'tmpfs'
ZRAM = re.compile(r'^/dev/zram[0-9]+$')


def unescape(field):
    """Mount table fields escape space, tab, newline and backslash as octal (\\040 and so on)."""
    return re.sub(r'\\([0-7]{3})', lambda match: chr(int(match.group(1), 8)), field)


def parse_mountinfo(text):
    """[(mount point, filesystem type, source, major:minor)] in table order."""
    mounts = []
    for line in text.splitlines():
        fields = line.split()
        if ' - ' not in line or len(fields) < 7:
            continue
        before, after = line.split(' - ', 1)
        head, tail = before.split(), after.split()
        if len(head) < 5 or len(tail) < 2:
            continue
        mounts.append((unescape(head[4]), tail[0], unescape(tail[1]), head[2]))
    return mounts


def contains(mount_point, path):
    return mount_point == '/' or path == mount_point or path.startswith(mount_point.rstrip('/') + '/')


def mount_of(path, mounts):
    """The mount that holds an absolute, resolved path: the longest mount point containing it, the
    last such entry when several share that point."""
    best = None
    for mount in mounts:
        if contains(mount[0], path) and (best is None or len(mount[0]) >= len(best[0])):
            best = mount
    return best


def existing_ancestor(path):
    """The path resolved (symbolic links followed, a dangling one to where it points), then that
    path itself if it exists, otherwise its nearest existing parent."""
    resolved = Path(os.path.realpath(path))
    while not resolved.exists() and resolved != resolved.parent:
        resolved = resolved.parent
    return resolved


def tmpfs_problems(paths, mounts, resolve=existing_ancestor):
    problems = []
    for path in paths:
        if not os.path.isabs(path):
            problems.append(f'{path}: give an absolute path')
            continue
        resolved = str(resolve(path))
        mount = mount_of(resolved, mounts)
        if mount is None:
            problems.append(f'{path}: no mount of the mount table holds {resolved}')
        elif mount[1] != TMPFS:
            where = '' if resolved == path else f' ({resolved})'
            problems.append(f'{path}{where} is on {mount[1]} mounted at {mount[0]}, not on tmpfs: '
                            'rendered secrets and the age identity live in memory only (ADR-025)')
    return problems


def parse_swaps(text):
    """[(name, kind)] of /proc/swaps; the first line is the header."""
    entries = []
    for line in text.splitlines()[1:]:
        fields = line.split()
        if len(fields) >= 2:
            entries.append((unescape(fields[0]), fields[1]))
    return entries


def encrypted(device, sys_dev_block, seen=()):
    """True when the block device major:minor is dm-crypt, or a device-mapper device all of whose
    lower devices are encrypted (LVM on LUKS)."""
    if device in seen:
        return False
    base = Path(sys_dev_block) / device
    uuid_file = base / 'dm' / 'uuid'
    try:
        uuid = uuid_file.read_text(encoding='ascii').strip()
    except OSError:
        return False
    if uuid.startswith('CRYPT-'):
        return True
    lower = []
    try:
        for entry in sorted((base / 'slaves').iterdir()):
            dev_file = entry / 'dev'
            lower.append(dev_file.read_text(encoding='ascii').strip())
    except OSError:
        return False
    return bool(lower) and all(encrypted(item, sys_dev_block, seen + (device,)) for item in lower)


def device_number(path):
    """major:minor of a block device file."""
    mode = os.stat(path)
    if not stat.S_ISBLK(mode.st_mode):
        raise OSError(f'{path} is not a block device')
    return f'{os.major(mode.st_rdev)}:{os.minor(mode.st_rdev)}'


def swap_problems(swaps, mounts, sys_dev_block=SYS_DEV_BLOCK, device_of=device_number,
                  resolve=os.path.realpath):
    problems = []
    for name, kind in swaps:
        if ZRAM.match(name):
            continue
        if kind == 'partition':
            try:
                device = device_of(name)
            except OSError:
                device = None
            where = f'swap partition {name}'
        else:
            mount = mount_of(resolve(name), mounts) if os.path.isabs(name) else None
            device = mount[3] if mount else None
            where = f'swap file {name}' + (f' (on {mount[0]}, {mount[1]})' if mount else '')
        if device is None or not encrypted(device, sys_dev_block):
            problems.append(f'{where} is active and not encrypted: tmpfs pages could be written to '
                            'disk; swapoff it and remove it from /etc/fstab, or use dm-crypt swap '
                            '(docs/secrets.md, "Where the files live")')
    return problems


def holds_identity(path):
    try:
        with open(path, 'rb') as file:
            return IDENTITY_MARKER in file.read(SCAN_LIMIT)
    except OSError:
        return False


def identity_problems(paths=IDENTITY_PATHS, scan=IDENTITY_SCAN):
    problems = []
    for path in paths:
        if os.path.lexists(path):
            problems.append(f'{path} exists: an age identity is never stored on a disk of the host '
                            '(ADR-025); delete it (docs/secrets.md, "Migrating a host")')
    for directory in scan:
        for root, directories, files in os.walk(directory):
            directories.sort()
            for name in sorted(files):
                path = Path(root) / name
                if path in paths or path.is_symlink() or not path.is_file():
                    continue
                if holds_identity(path):
                    problems.append(f'{path} holds an age secret key: an age identity is never '
                                    'stored on a disk of the host (ADR-025)')
    return problems


def read_table(path):
    try:
        return Path(path).read_text(encoding='utf-8', errors='replace')
    except OSError as error:
        raise SystemExit(f'check-secret-storage: cannot read {path} ({error.strerror}); this check '
                         'runs on the Linux host only') from None


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n', 1)[0])
    parser.add_argument('--path', action='append', required=True,
                        help='a directory that holds or will hold secrets; repeatable')
    arguments = parser.parse_args(argv)
    mounts = parse_mountinfo(read_table(MOUNTINFO))
    problems = (tmpfs_problems(arguments.path, mounts)
                + swap_problems(parse_swaps(read_table(SWAPS)), mounts)
                + identity_problems())
    for problem in problems:
        print(f'check-secret-storage: {problem}', file=sys.stderr)
    if problems:
        return 1
    print(f'check-secret-storage: {", ".join(arguments.path)} on tmpfs; no unencrypted swap; '
          'no age identity on disk')
    return 0


if __name__ == '__main__':
    sys.exit(main())
