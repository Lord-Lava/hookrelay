#!/usr/bin/env python3
"""Refuse secret storage that could reach a disk (remediation step R8.4b, ADR-025, docs/secrets.md).

  check-secret-storage.py --path /run/hookrelay/secrets [--path DIRECTORY ...]

deploy/bin/unlock.sh runs it before it reads the age identity, and deploy/bin/deploy.sh before any
container changes. It refuses, naming each reason and never a value:

  tmpfs      a --path (or, while it does not exist yet, its nearest existing parent) whose mount is
             not tmpfs. The path is resolved first (a symbolic link counts where it points), then
             its mount is found as `findmnt --target` does: by the device of the filesystem that
             holds it (os.stat st_dev) compared with the major:minor of the mount table's entries,
             so a later mount over a parent directory, which hides an earlier mount below it, is
             the one that counts. A device the mount table does not list is refused.
  swap       an active swap area that is not encrypted: tmpfs pages can be swapped out, so any swap
             would put rendered secrets and the identity on a disk. Accepted: zram (compressed RAM)
             without a writeback device: a partition entry /dev/zramN whose device number resolves,
             through /sys/dev/block, to that zramN, and whose /sys/block/zramN exists with
             backing_dev absent or "none" (the name alone is not enough), and a swap
             partition or a swap file on a filesystem whose block device is dm-crypt in an
             encrypting mode (device-mapper UUID CRYPT-LUKS1-, CRYPT-LUKS2-, CRYPT-PLAIN-,
             CRYPT-TCRYPT- or CRYPT-BITLK-, as cryptsetup names them; not CRYPT-SUBDEV-, the
             dm-integrity device below LUKS2 with integrity, nor CRYPT-VERITY-), directly or below
             LVM (every lower device of a device-mapper device must then be encrypted), and whose
             table (dmsetup table, without keys) has only crypt segments with a real cipher: no
             cipher_null, and no plaintext segment of a LUKS2 reencryption in progress. A swap file
             is judged by the device of its filesystem (st_dev). Everything else, and a device that
             cannot be resolved, is refused.
  identity   an age identity on a disk: a file at one of the paths that earlier procedures or SOPS's
             defaults use (IDENTITY_PATHS below), or any regular file under /etc/hookrelay that holds
             an age secret key (AGE-SECRET-KEY-1... or AGE-SECRET-KEY-PQ-1...). The host identity lives only in the private
             tmpfs file of an unlock.

It also warns when a sudoers file turns on the logging of standard input (log_input or log_stdin, or
the LOG_INPUT tag): sudo would record the identity piped to `sudo unlock.sh` under /var/log/sudo-io on
the OS disk (docs/secrets.md, "The rules and their checks"). With --unlock (unlock.sh's call) that is a
refusal instead: sudo has then already recorded this unlock's identity, which must not be used.

Linux only: the mount table is /proc/self/mountinfo, the swap table /proc/swaps and the devices
/sys/dev/block/<major>:<minor> and /sys/block/zramN. The functions take the table texts, the sysfs
roots and the device resolvers, so scripts/test_check_secret_storage.py exercises them without a
Linux host; the command line always reads the real tables. Standard library only. Exit status 1 on
any refusal, 2 on a usage error.
"""
import argparse
import os
import re
import stat
import subprocess
import sys
from pathlib import Path

MOUNTINFO = Path('/proc/self/mountinfo')
SWAPS = Path('/proc/swaps')
SYS_DEV_BLOCK = Path('/sys/dev/block')
SYS_BLOCK = Path('/sys/block')
SUDOERS = (Path('/etc/sudoers'), Path('/etc/sudoers.d'))
# Where an age identity was documented to live before R8.4b (the host identity of R8.4's
# deploy/README.md step 3 and docs/secrets.md; the dump identity of the restore example in
# docs/runbooks/keycloak-outage.md) and where SOPS looks for one by default
# ($XDG_CONFIG_HOME/sops/age/keys.txt) for root and the operator account of deploy/azure/README.md.
IDENTITY_PATHS = (Path('/etc/hookrelay/age.key'), Path('/root/hookrelay-backup.age.key'),
                  Path('/root/.config/sops/age/keys.txt'), Path('/home/deploy/.config/sops/age/keys.txt'))
IDENTITY_SCAN = (Path('/etc/hookrelay'),)
# Both native identity types: classic X25519 (AGE-SECRET-KEY-1...) and post-quantum
# (AGE-SECRET-KEY-PQ-1..., age-keygen's default since age 1.4.0).
IDENTITY_MARKER = b'AGE-SECRET-KEY-'
SCAN_LIMIT = 1024 * 1024
TMPFS = 'tmpfs'
ZRAM = re.compile(r'^/dev/(zram[0-9]+)$')
# The device-mapper UUID prefixes of cryptsetup's encrypting dm-crypt devices. Not accepted:
# CRYPT-SUBDEV- (the dm-integrity device below a LUKS2 device with integrity: it authenticates, the
# LUKS2 device above it encrypts), CRYPT-VERITY- and CRYPT-INTEGRITY- (no encryption).
DM_CRYPT_PREFIXES = ('CRYPT-LUKS1-', 'CRYPT-LUKS2-', 'CRYPT-PLAIN-', 'CRYPT-TCRYPT-', 'CRYPT-BITLK-')
# sudoers(5): a Defaults line (Defaults, Defaults:user, @host, >runas, !cmnd) whose options turn on
# log_input or log_stdin (the latter logs standard input when it is not a terminal, the case of
# `ssh host 'sudo unlock.sh' < identity`), or the LOG_INPUT tag of a user specification (NOLOG_INPUT
# turns it off). Backslash-continued lines are joined first; a comment starts at a # that is not
# followed by a digit (a uid).
SUDO_DEFAULTS = re.compile(r'^\s*Defaults\S*\s+(.*)$')
SUDO_INPUT_FLAGS = frozenset({'log_input', 'log_stdin'})
SUDO_LOG_INPUT_TAG = re.compile(r'(?<![A-Za-z0-9_])LOG_INPUT:')
SUDO_COMMENT = re.compile(r'#(?![0-9]).*$')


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


def path_device(path):
    """major:minor of the filesystem that holds an existing path (its st_dev)."""
    status = os.stat(path)
    return f'{os.major(status.st_dev)}:{os.minor(status.st_dev)}'


def mount_of(path, device, mounts):
    """The mount that holds an absolute, resolved path whose filesystem is device (major:minor of
    st_dev), as findmnt --target finds it: only entries of that device count, so a later mount over a
    parent directory wins over a mount below it. Of several entries of the device (bind mounts), the
    one with the longest mount point containing the path, the last such entry; None when the mount
    table lists no entry of the device."""
    candidates = [mount for mount in mounts if mount[3] == device]
    best = None
    for mount in candidates:
        if contains(mount[0], path) and (best is None or len(mount[0]) >= len(best[0])):
            best = mount
    return best or (candidates[-1] if candidates else None)


def existing_ancestor(path):
    """The path resolved (symbolic links followed, a dangling one to where it points), then that
    path itself if it exists, otherwise its nearest existing parent."""
    resolved = Path(os.path.realpath(path))
    while not resolved.exists() and resolved != resolved.parent:
        resolved = resolved.parent
    return resolved


def tmpfs_problems(paths, mounts, resolve=existing_ancestor, device_of_path=path_device):
    problems = []
    for path in paths:
        if not os.path.isabs(path):
            problems.append(f'{path}: give an absolute path')
            continue
        resolved = str(resolve(path))
        try:
            device = device_of_path(resolved)
        except OSError:
            device = None
        mount = mount_of(resolved, device, mounts) if device else None
        if mount is None:
            problems.append(f'{path}: no mount of the mount table holds {resolved}'
                            + (f' (device {device})' if device else ''))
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


def read_dm_table(device):
    """`dmsetup table` of the device-mapper device major:minor (root only); None when it cannot be
    read. Without --showkeys dmsetup prints no key, and nothing of the table is printed here."""
    major, minor = device.split(':')
    try:
        result = subprocess.run(['dmsetup', 'table', '-j', major, '-m', minor], capture_output=True,
                                text=True, timeout=30, check=False)
    except (OSError, subprocess.TimeoutExpired):
        return None
    return result.stdout if result.returncode == 0 else None


def encrypting_table(table):
    """True when every segment of a dm table is a crypt target with a real cipher. A CRYPT- UUID alone
    does not prove it: cryptsetup accepts cipher_null, and during a LUKS2 online reencryption part of
    the device is mapped as plaintext (a linear segment) under the same UUID."""
    segments = [line.split() for line in (table or '').splitlines() if line.strip()]
    return bool(segments) and all(len(segment) >= 4 and segment[2] == 'crypt'
                                  and not segment[3].startswith('cipher_null') for segment in segments)


def encrypted(device, sys_dev_block, seen=(), dm_table=read_dm_table):
    """True when the block device major:minor is dm-crypt with an encrypting table, or a
    device-mapper device all of whose lower devices are encrypted (LVM on LUKS)."""
    if device in seen:
        return False
    base = Path(sys_dev_block) / device
    uuid_file = base / 'dm' / 'uuid'
    try:
        uuid = uuid_file.read_text(encoding='ascii').strip()
    except OSError:
        return False
    if uuid.startswith(DM_CRYPT_PREFIXES):
        return encrypting_table(dm_table(device))
    lower = []
    try:
        for entry in sorted((base / 'slaves').iterdir()):
            dev_file = entry / 'dev'
            lower.append(dev_file.read_text(encoding='ascii').strip())
    except OSError:
        return False
    return bool(lower) and all(encrypted(item, sys_dev_block, seen + (device,), dm_table) for item in lower)


def device_number(path):
    """major:minor of a block device file."""
    mode = os.stat(path)
    if not stat.S_ISBLK(mode.st_mode):
        raise OSError(f'{path} is not a block device')
    return f'{os.major(mode.st_rdev)}:{os.minor(mode.st_rdev)}'


def zram_backing_device(name, sys_block):
    """The writeback device of a zram device ('none' without one; also 'none' when the device's
    directory exists but the kernel has no writeback support, so no backing_dev attribute); None when
    it cannot be read, a missing device directory included."""
    directory = Path(sys_block) / name
    if not directory.is_dir():
        return None
    try:
        return (directory / 'backing_dev').read_text(encoding='utf-8').strip()
    except FileNotFoundError:
        return 'none'
    except OSError:
        return None


def zram_problem(name, kind, zram_name, sys_dev_block, device_of, sys_block):
    """Why a /proc/swaps entry named /dev/zramN is not RAM-only swap, or None. The name is not
    proof: the entry must be a partition (the device itself), its device number must be the zram
    device of that name (/sys/dev/block/<major:minor> resolves to .../zramN), and that device must
    have no writeback device."""
    if kind != 'partition':
        return f'zram swap {name} is not a swap partition but a {kind}: only the zram device itself is RAM-only'
    try:
        device = device_of(name)
    except OSError:
        return f'zram swap {name} cannot be resolved to a block device'
    if os.path.basename(os.path.realpath(Path(sys_dev_block) / device)) != zram_name:
        return f'zram swap {name} (device {device}) is not the zram device {zram_name}'
    backing = zram_backing_device(zram_name, sys_block)
    if backing is None:
        return (f'zram swap {name}: {Path(sys_block) / zram_name} cannot be read, so its writeback device is '
                'unknown')
    if backing != 'none':
        return (f'zram swap {name} has the writeback device {backing}: idle or incompressible pages are '
                'written to it; reset the zram device without backing_dev (docs/secrets.md, "Where the '
                'files live")')
    return None


def swap_problems(swaps, mounts, sys_dev_block=SYS_DEV_BLOCK, device_of=device_number,
                  resolve=os.path.realpath, sys_block=SYS_BLOCK, device_of_path=path_device,
                  dm_table=read_dm_table):
    problems = []
    for name, kind in swaps:
        zram = ZRAM.match(name)
        if zram:
            problem = zram_problem(name, kind, zram.group(1), sys_dev_block, device_of, sys_block)
            if problem:
                problems.append(problem)
            continue
        if kind == 'partition':
            try:
                device = device_of(name)
            except OSError:
                device = None
            where = f'swap partition {name}'
        else:
            path = resolve(name) if os.path.isabs(name) else None
            try:
                device = device_of_path(path) if path else None
            except OSError:
                device = None
            mount = mount_of(path, device, mounts) if device else None
            where = f'swap file {name}' + (f' (on {mount[0]}, {mount[1]})' if mount else '')
        if device is None or not encrypted(device, sys_dev_block, dm_table=dm_table):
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


def sudoers_lines(text):
    """The logical lines of a sudoers file: continued lines joined, comments removed."""
    lines, pending = [], ''
    for line in text.splitlines():
        if line.endswith('\\'):
            pending += line[:-1] + ' '
            continue
        lines.append(SUDO_COMMENT.sub('', pending + line))
        pending = ''
    if pending:
        lines.append(SUDO_COMMENT.sub('', pending))
    return lines


def logs_input(line):
    """True when a logical sudoers line turns on the logging of standard input."""
    defaults = SUDO_DEFAULTS.match(line)
    if defaults:
        return any(option.strip() in SUDO_INPUT_FLAGS for option in defaults.group(1).split(','))
    return bool(SUDO_LOG_INPUT_TAG.search(line))


def sudo_input_logging_files(sources=SUDOERS):
    """sudoers files (a file, or every file of a directory) that turn on the logging of standard
    input (log_input or log_stdin in a Defaults line, or the LOG_INPUT tag): sudo records what is
    piped to `sudo unlock.sh`, the identity, under /var/log/sudo-io on the OS disk. A heuristic, not
    a sudoers parser (an @include of another file is not followed); unreadable files (a check run
    without root) are skipped."""
    found = []
    for source in sources:
        source = Path(source)
        try:
            # #includedir skips names that end in ~ or contain a dot (sudoers(5)).
            files = (sorted(path for path in source.iterdir() if '.' not in path.name
                            and not path.name.endswith('~')) if source.is_dir() else [source])
        except OSError:
            continue
        for path in files:
            try:
                lines = sudoers_lines(path.read_text(encoding='utf-8', errors='replace'))
            except OSError:
                continue
            if any(logs_input(line) for line in lines):
                found.append(path)
    return found


def sudo_io_log_warnings(sources=SUDOERS):
    """One warning per sudoers file that turns on the logging of standard input."""
    return [f'{path} turns on the logging of standard input: sudo would record the identity piped to '
            'sudo unlock.sh under /var/log/sudo-io on the OS disk; turn it off (docs/secrets.md, '
            '"The rules and their checks")' for path in sudo_input_logging_files(sources)]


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
    parser.add_argument('--unlock', action='store_true',
                        help='run inside `sudo unlock.sh`: sudo has already read, and logged, the identity')
    arguments = parser.parse_args(argv)
    mounts = parse_mountinfo(read_table(MOUNTINFO))
    problems = (tmpfs_problems(arguments.path, mounts)
                + swap_problems(parse_swaps(read_table(SWAPS)), mounts)
                + identity_problems(IDENTITY_PATHS, IDENTITY_SCAN))
    for path in sudo_input_logging_files(SUDOERS):
        if arguments.unlock:
            # sudo logs standard input as it relays it, so by the time unlock.sh runs this check the
            # identity, a few hundred bytes, is in the I/O log already: refuse to use it as well.
            problems.append(f'{path} turns on the logging of standard input, so sudo has already recorded '
                            'the identity of this unlock under /var/log/sudo-io on the OS disk: turn it off, '
                            'delete the I/O logs and replace the identity (docs/runbooks/secret-compromise.md, '
                            'case 5); refusing to render with a recorded identity')
        else:
            for warning in sudo_io_log_warnings((path,)):
                print(f'check-secret-storage: warning: {warning}', file=sys.stderr)
    for problem in problems:
        print(f'check-secret-storage: {problem}', file=sys.stderr)
    if problems:
        return 1
    print(f'check-secret-storage: {", ".join(arguments.path)} on tmpfs; no unencrypted swap; '
          'no age identity on disk')
    return 0


if __name__ == '__main__':
    sys.exit(main())
