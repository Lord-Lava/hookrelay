"""Unit tests for deploy/bin/check-secret-storage.py (remediation step R8.4b, ADR-025).

The checks run against injected mount and swap tables, injected st_dev devices of paths, temporary
directories standing in for /sys/dev/block and /sys/block, and real symbolic links in a temporary
directory, so they need no Linux host and no root. The command line itself reads the real tables, which only a Linux host has (the review ran it
there; docs/secrets.md records the result)."""
import importlib.util
import tempfile
import io
import os
import unittest
from contextlib import redirect_stderr, redirect_stdout
from unittest import mock
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parent.parent
SCRIPT = REPOSITORY / 'deploy' / 'bin' / 'check-secret-storage.py'


def load_checker():
    spec = importlib.util.spec_from_file_location('check_secret_storage', SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


storage = load_checker()


def mountinfo(*mounts):
    """A /proc/self/mountinfo text: (mount point, filesystem type, source, major:minor) per line."""
    lines = []
    for number, (point, kind, source, device) in enumerate(mounts, 20):
        lines.append(f'{number} 1 {device} / {point} rw,relatime shared:{number} - {kind} {source} rw')
    return '\n'.join(lines) + '\n'


UBUNTU_MOUNTS = (('/', 'ext4', '/dev/sda1', '8:1'),
                 ('/run', 'tmpfs', 'tmpfs', '0:25'),
                 ('/run/lock', 'tmpfs', 'tmpfs', '0:27'),
                 ('/srv/hookrelay-data', 'ext4', '/dev/sdc', '8:32'),
                 ('/var/lib/docker/rootfs/overlayfs/abc', 'overlay', 'overlay', '0:60'))
SWAP_HEADER = 'Filename\t\t\t\tType\t\tSize\t\tUsed\t\tPriority\n'


def identity_resolver(path):
    return Path(path)


def devices(table):
    """An injected st_dev lookup: the major:minor of the filesystem that holds each path of the table,
    as the kernel reports it (os.stat); a path not in the table does not exist."""
    def device_of_path(path):
        if str(path) not in table:
            raise FileNotFoundError(path)
        return table[str(path)]
    return device_of_path


# The devices the kernel reports for paths of UBUNTU_MOUNTS (no overmounts).
UBUNTU_DEVICES = devices({'/run/hookrelay/secrets': '0:25', '/run/hookrelay': '0:25', '/run/lock/hookrelay': '0:27',
                          '/etc/hookrelay/secrets': '8:1', '/srv/hookrelay-data/secrets': '8:32',
                          '/var/lib/docker/rootfs/overlayfs/abc/run/secrets': '0:60', '/runner/secrets': '8:1'})


CRYPT_TABLE = '0 4194304 crypt aes-xts-plain64 :64:logon:cryptsetup:0123-d0 0 8:2 4096\n'


class SysBlock:
    """A temporary /sys/dev/block: devices with a device-mapper UUID and lower devices. A device's dm
    table (what `dmsetup table` prints; not part of sysfs) is kept in a file `table` next to it for
    the injected dm_table reader; a device whose UUID names dm-crypt gets a crypt table by default."""

    def __init__(self, root):
        self.root = Path(root)

    def device(self, number, uuid=None, lower=(), table=None):
        base = self.root / number
        base.mkdir(parents=True)
        if uuid is not None:
            (base / 'dm').mkdir()
            (base / 'dm' / 'uuid').write_text(uuid + '\n')
            if table is None and uuid.startswith('CRYPT-'):
                table = CRYPT_TABLE
        if table:
            (base / 'table').write_text(table)
        if lower:
            (base / 'slaves').mkdir()
            for index, item in enumerate(lower):
                entry = base / 'slaves' / f'dm-{index}'
                entry.mkdir()
                (entry / 'dev').write_text(item + '\n')
        return self


class TmpfsCheckTest(unittest.TestCase):

    # ==================== TMPFS ====================

    def test_givenDirectoryOnTmpfs_whenChecked_thenAccepted(self):
        for path in ('/run/hookrelay/secrets', '/run/hookrelay', '/run/lock/hookrelay'):
            with self.subTest(path=path):
                # Given the Ubuntu mount table and a directory below /run
                mounts = storage.parse_mountinfo(mountinfo(*UBUNTU_MOUNTS))

                # When
                problems = storage.tmpfs_problems([path], mounts, resolve=identity_resolver,
                                                  device_of_path=UBUNTU_DEVICES)

                # Then
                self.assertEqual([], problems)

    def test_givenDirectoryOnDiskOrOverlay_whenChecked_thenRefusedWithTheFilesystem(self):
        for path, kind in (('/etc/hookrelay/secrets', 'ext4'), ('/srv/hookrelay-data/secrets', 'ext4'),
                           ('/var/lib/docker/rootfs/overlayfs/abc/run/secrets', 'overlay'),
                           ('/runner/secrets', 'ext4')):
            with self.subTest(path=path):
                # Given
                mounts = storage.parse_mountinfo(mountinfo(*UBUNTU_MOUNTS))

                # When
                problems = storage.tmpfs_problems([path], mounts, resolve=identity_resolver,
                                                  device_of_path=UBUNTU_DEVICES)

                # Then
                self.assertEqual(1, len(problems), problems)
                self.assertIn(f'is on {kind}', problems[0])
                self.assertIn('not on tmpfs', problems[0])

    def test_givenLaterMountOnTheSamePoint_whenChecked_thenTheLastEntryDecides(self):
        # Given /run first mounted as tmpfs, then over-mounted by a disk filesystem
        mounts = storage.parse_mountinfo(mountinfo(('/', 'ext4', '/dev/sda1', '8:1'),
                                                   ('/run', 'tmpfs', 'tmpfs', '0:25'),
                                                   ('/run', 'ext4', '/dev/sdb1', '8:17')))

        # When the kernel reports the device of the later mount for the path
        problems = storage.tmpfs_problems(['/run/hookrelay/secrets'], mounts, resolve=identity_resolver,
                                          device_of_path=devices({'/run/hookrelay/secrets': '8:17'}))

        # Then
        self.assertEqual(1, len(problems))
        self.assertIn('is on ext4 mounted at /run', problems[0])

    def test_givenParentOvermountedAfterATmpfsBelowIt_whenChecked_thenTheDeviceOfThePathDecides(self):
        # Given a tmpfs on /run/hookrelay, then a disk filesystem mounted over /run, which hides it:
        # the longest mount point (/run/hookrelay) is no longer what holds the path
        mounts = storage.parse_mountinfo(mountinfo(('/', 'ext4', '/dev/sda1', '8:1'),
                                                   ('/run/hookrelay', 'tmpfs', 'tmpfs', '0:30'),
                                                   ('/run', 'ext4', '/dev/sdb1', '8:17')))

        # When st_dev of the path is the disk's
        problems = storage.tmpfs_problems(['/run/hookrelay/secrets'], mounts, resolve=identity_resolver,
                                          device_of_path=devices({'/run/hookrelay/secrets': '8:17'}))

        # Then
        self.assertEqual(1, len(problems), problems)
        self.assertIn('is on ext4 mounted at /run,', problems[0])

    def test_givenTmpfsMountedOverADiskParent_whenChecked_thenAccepted(self):
        # Given a disk directory /run/hookrelay over which a tmpfs is mounted later
        mounts = storage.parse_mountinfo(mountinfo(('/', 'ext4', '/dev/sda1', '8:1'),
                                                   ('/run', 'ext4', '/dev/sdb1', '8:17'),
                                                   ('/run', 'tmpfs', 'tmpfs', '0:31')))

        # When
        problems = storage.tmpfs_problems(['/run/hookrelay/secrets'], mounts, resolve=identity_resolver,
                                          device_of_path=devices({'/run/hookrelay/secrets': '0:31'}))

        # Then
        self.assertEqual([], problems)

    def test_givenDeviceTheMountTableDoesNotList_whenChecked_thenRefused(self):
        for label, table in (('unknown device', {'/run/hookrelay/secrets': '0:99'}), ('no such path', {})):
            with self.subTest(label):
                # Given
                mounts = storage.parse_mountinfo(mountinfo(*UBUNTU_MOUNTS))

                # When
                problems = storage.tmpfs_problems(['/run/hookrelay/secrets'], mounts, resolve=identity_resolver,
                                                  device_of_path=devices(table))

                # Then
                self.assertEqual(1, len(problems), problems)
                self.assertIn('no mount of the mount table holds /run/hookrelay/secrets', problems[0])

    def test_givenEscapedMountPoint_whenParsed_thenSpacesAreRestored(self):
        # Given a mount point with a space, which the kernel writes as \040
        text = '30 1 0:40 / /mnt/with\\040space rw - tmpfs tmpfs rw\n'

        # When
        mounts = storage.parse_mountinfo(text)

        # Then
        self.assertEqual([('/mnt/with space', 'tmpfs', 'tmpfs', '0:40')], mounts)

    def test_givenSymlinkIntoTmpfs_whenChecked_thenTheTargetDecides(self):
        with tempfile.TemporaryDirectory() as temporary:
            # Given a disk directory and a memory directory, and links between them
            root = Path(temporary).resolve()
            disk, memory = root / 'disk', root / 'memory'
            (disk / 'real').mkdir(parents=True)
            (memory / 'real').mkdir(parents=True)
            (disk / 'into-memory').symlink_to(memory / 'real')
            (memory / 'onto-disk').symlink_to(disk / 'real')
            mounts = storage.parse_mountinfo(mountinfo(('/', 'apfs', '/dev/disk1', '1:4'),
                                                       (str(disk), 'ext4', '/dev/sda1', '8:1'),
                                                       (str(memory), 'tmpfs', 'tmpfs', '0:25')))

            kernel = devices({str(memory / 'real'): '0:25', str(disk / 'real'): '8:1'})

            # When
            into_memory = storage.tmpfs_problems([str(disk / 'into-memory')], mounts, device_of_path=kernel)
            onto_disk = storage.tmpfs_problems([str(memory / 'onto-disk')], mounts, device_of_path=kernel)

            # Then a link on disk into tmpfs is accepted, a link on tmpfs onto a disk refused
            self.assertEqual([], into_memory)
            self.assertEqual(1, len(onto_disk))
            self.assertIn(f'({disk / "real"}) is on ext4', onto_disk[0])

    def test_givenDanglingSymlinkOntoDisk_whenChecked_thenWhereItPointsDecides(self):
        with tempfile.TemporaryDirectory() as temporary:
            # Given a link on tmpfs that points at a directory not created yet on a disk
            root = Path(temporary).resolve()
            disk, memory = root / 'disk', root / 'memory'
            disk.mkdir()
            memory.mkdir()
            (memory / 'secrets').symlink_to(disk / 'not-yet')
            mounts = storage.parse_mountinfo(mountinfo(('/', 'apfs', '/dev/disk1', '1:4'),
                                                       (str(disk), 'ext4', '/dev/sda1', '8:1'),
                                                       (str(memory), 'tmpfs', 'tmpfs', '0:25')))

            # When (the nearest existing parent of the dangling target is the disk directory)
            problems = storage.tmpfs_problems([str(memory / 'secrets')], mounts,
                                              device_of_path=devices({str(disk): '8:1'}))

            # Then
            self.assertEqual(1, len(problems))
            self.assertIn('is on ext4', problems[0])

    def test_givenTargetNotCreatedYet_whenChecked_thenItsNearestExistingParentDecides(self):
        with tempfile.TemporaryDirectory() as temporary:
            # Given a tmpfs mount without the secrets directory below it yet
            memory = Path(temporary).resolve() / 'run'
            memory.mkdir()
            mounts = storage.parse_mountinfo(mountinfo(('/', 'ext4', '/dev/sda1', '8:1'),
                                                       (str(memory), 'tmpfs', 'tmpfs', '0:25')))

            # When
            problems = storage.tmpfs_problems([str(memory / 'hookrelay' / 'secrets')], mounts,
                                              device_of_path=devices({str(memory): '0:25'}))

            # Then
            self.assertEqual([], problems)

    def test_givenRelativePath_whenChecked_thenRefused(self):
        # Given
        mounts = storage.parse_mountinfo(mountinfo(*UBUNTU_MOUNTS))

        # When
        problems = storage.tmpfs_problems(['run/hookrelay/secrets'], mounts, resolve=identity_resolver)

        # Then
        self.assertEqual(['run/hookrelay/secrets: give an absolute path'], problems)


class SwapCheckTest(unittest.TestCase):

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.sys = SysBlock(Path(self.temporary.name) / 'dev-block')
        self.sys_block = Path(self.temporary.name) / 'block'
        self.sys_block.mkdir()
        self.mounts = storage.parse_mountinfo(mountinfo(
            ('/', 'ext4', '/dev/sda1', '8:1'), ('/run', 'tmpfs', 'tmpfs', '0:25'),
            ('/secure', 'ext4', '/dev/mapper/secure', '253:2'), ('/mnt', 'ext4', '/dev/sdb1', '8:17')))
        self.devices = {'/dev/sda2': '8:2', '/dev/mapper/cryptswap': '253:0', '/dev/dm-1': '253:1'}
        self.file_devices = devices({'/mnt/swapfile': '8:17', '/swap.img': '8:1', '/secure/swapfile': '253:2'})

    def tearDown(self):
        self.temporary.cleanup()

    def device_of(self, path):
        if path not in self.devices:
            raise OSError(f'{path} is not a block device')
        return self.devices[path]

    def dm_table(self, device):
        try:
            return (self.sys.root / device / 'table').read_text()
        except OSError:
            return None

    def problems(self, swaps_text):
        return storage.swap_problems(storage.parse_swaps(swaps_text), self.mounts, self.sys.root,
                                     self.device_of, resolve=lambda path: path, sys_block=self.sys_block,
                                     device_of_path=self.file_devices, dm_table=self.dm_table)

    def zram(self, name, backing_dev=None, sysfs=True):
        """A zram device as the kernel shows it: /dev/zramN with major 252, /sys/dev/block/252:N a
        link into the device's directory, and /sys/block/zramN with its backing_dev attribute."""
        number = f'252:{name[len("zram"):]}'
        self.devices[f'/dev/{name}'] = number
        directory = Path(self.temporary.name) / 'devices' / 'virtual' / 'block' / name
        directory.mkdir(parents=True)
        self.sys.root.mkdir(parents=True, exist_ok=True)
        (self.sys.root / number).symlink_to(directory)
        if sysfs:
            (self.sys_block / name).mkdir()
            if backing_dev is not None:
                (self.sys_block / name / 'backing_dev').write_text(backing_dev + '\n')

    # ==================== SWAP ====================

    def test_givenNoSwap_whenChecked_thenAccepted(self):
        # Given /proc/swaps with its header only (Azure's Ubuntu 24.04 image)
        # When
        problems = self.problems(SWAP_HEADER)

        # Then
        self.assertEqual([], problems)

    def test_givenUnencryptedSwapFileOrPartition_whenChecked_thenRefused(self):
        self.sys.device('8:2').device('8:17').device('8:1')
        for label, line in (('swap file on the resource disk', '/mnt/swapfile file 4194300 0 -2'),
                            ('swap file on the OS disk', '/swap.img file 2097148 0 -2'),
                            ('swap partition', '/dev/sda2 partition 2097148 0 -2'),
                            ('unknown device', '/dev/sdz9 partition 2097148 0 -2')):
            with self.subTest(label):
                # Given
                swaps = SWAP_HEADER + line + '\n'

                # When
                problems = self.problems(swaps)

                # Then
                self.assertEqual(1, len(problems), problems)
                self.assertIn('is active and not encrypted', problems[0])
                self.assertIn(line.split()[0], problems[0])

    def test_givenEachEncryptingDmCryptMode_whenChecked_thenAccepted(self):
        for uuid in ('CRYPT-LUKS1-0123456789abcdef0123456789abcdef-cryptswap',
                     'CRYPT-LUKS2-0123456789abcdef0123456789abcdef-cryptswap', 'CRYPT-PLAIN-cryptswap',
                     'CRYPT-TCRYPT-cryptswap', 'CRYPT-BITLK-0123456789abcdef0123456789abcdef-cryptswap'):
            with self.subTest(uuid=uuid):
                # Given a swap partition on dm-crypt in that mode
                self.sys = SysBlock(Path(self.temporary.name) / uuid).device('253:0', uuid=uuid)

                # When
                problems = self.problems(SWAP_HEADER + '/dev/mapper/cryptswap partition 2097148 0 -2\n')

                # Then
                self.assertEqual([], problems)

    def test_givenDeviceMapperTargetThatDoesNotEncrypt_whenChecked_thenRefused(self):
        for uuid in ('CRYPT-SUBDEV-0123456789abcdef0123456789abcdef-cryptswap_dif',
                     'CRYPT-VERITY-0123456789abcdef0123456789abcdef-root',
                     'CRYPT-INTEGRITY-cryptswap', 'CRYPT-', 'CRYPTO-LUKS2-x', 'LVM-abcdef'):
            with self.subTest(uuid=uuid):
                # Given a swap partition on a device-mapper device that only authenticates or maps
                self.sys = SysBlock(Path(self.temporary.name) / uuid.replace('/', '_')).device('253:0', uuid=uuid)

                # When
                problems = self.problems(SWAP_HEADER + '/dev/mapper/cryptswap partition 2097148 0 -2\n')

                # Then
                self.assertEqual(1, len(problems), problems)
                self.assertIn('is active and not encrypted', problems[0])

    def test_givenDmCryptUuidWithoutAnEncryptingTable_whenChecked_thenRefused(self):
        # Given (maintainer comment 14): a CRYPT- UUID does not prove that the data is encrypted
        for label, table in (
                ('cipher_null', '0 4194304 crypt cipher_null-ecb - 0 8:2 0\n'),
                ('a LUKS2 reencryption in progress, part of it plaintext',
                 CRYPT_TABLE.replace(' 4194304 ', ' 2097152 ') + '2097152 2097152 linear 8:2 2101248\n'),
                ('a table that cannot be read', False),
                ('an empty table', '\n')):
            with self.subTest(label):
                self.sys = SysBlock(Path(self.temporary.name) / label.replace(' ', '-')).device(
                    '253:0', uuid='CRYPT-LUKS2-0123456789abcdef0123456789abcdef-cryptswap', table=table or '')
                if table is False:
                    (self.sys.root / '253:0' / 'table').unlink(missing_ok=True)

                # When
                problems = self.problems(SWAP_HEADER + '/dev/mapper/cryptswap partition 2097148 0 -2\n')

                # Then
                self.assertEqual(1, len(problems), problems)
                self.assertIn('is active and not encrypted', problems[0])

    def test_givenDmTableReader_whenRun_thenItAsksDmsetupForTheTableWithoutKeys(self):
        # Given a fake dmsetup on PATH
        directory = Path(self.temporary.name) / 'bin'
        directory.mkdir()
        log = directory / 'dmsetup.log'
        (directory / 'dmsetup').write_text(f'#!/bin/sh\nprintf "%s " "$@" > "{log}"\nprintf "{CRYPT_TABLE}"\n')
        (directory / 'dmsetup').chmod(0o755)

        # When
        with mock.patch.dict(os.environ, {'PATH': f'{directory}{os.pathsep}{os.environ["PATH"]}'}):
            table = storage.read_dm_table('253:7')

        # Then: never --showkeys
        self.assertEqual(CRYPT_TABLE, table)
        self.assertEqual(['table', '-j', '253', '-m', '7'], log.read_text().split())

    def test_givenDmCryptSwap_whenChecked_thenAccepted(self):
        # Given a LUKS swap partition, a plain dm-crypt one below LVM, and a swap file on an encrypted filesystem
        self.sys.device('253:0', uuid='CRYPT-PLAIN-cryptswap')
        self.sys.device('253:5', uuid='CRYPT-LUKS2-0123456789abcdef-luks')
        self.sys.device('253:1', uuid='LVM-abcdefLVMswap', lower=('253:5',))
        self.sys.device('253:2', uuid='CRYPT-LUKS2-fedcba9876543210-secure')
        swaps = (SWAP_HEADER + '/dev/mapper/cryptswap partition 2097148 0 -2\n'
                 + '/dev/dm-1 partition 2097148 0 -3\n' + '/secure/swapfile file 1048572 0 -4\n')

        # When
        problems = self.problems(swaps)

        # Then
        self.assertEqual([], problems)

    def test_givenLvmSwapWithAnUnencryptedLowerDevice_whenChecked_thenRefused(self):
        # Given an LVM volume over one encrypted and one plain device
        self.sys.device('253:5', uuid='CRYPT-LUKS2-0123456789abcdef-luks').device('8:2')
        self.sys.device('253:1', uuid='LVM-abcdefLVMswap', lower=('253:5', '8:2'))

        # When
        problems = self.problems(SWAP_HEADER + '/dev/dm-1 partition 2097148 0 -2\n')

        # Then
        self.assertEqual(1, len(problems))

    def test_givenZramSwapWithoutAWritebackDevice_whenChecked_thenAccepted(self):
        for label, backing_dev in (('backing_dev none', 'none'), ('no writeback support (no attribute)', None)):
            with self.subTest(label):
                # Given compressed swap in RAM that writes nothing to a disk
                name = f'zram{0 if backing_dev else 1}'
                self.zram(name, backing_dev)

                # When
                problems = self.problems(SWAP_HEADER + f'/dev/{name} partition 4038652 0 100\n')

                # Then
                self.assertEqual([], problems)

    def test_givenZramSwapWithAWritebackDevice_whenChecked_thenRefused(self):
        # Given zram whose idle or incompressible pages are written back to a disk partition
        self.zram('zram0', '/dev/sdb2')

        # When
        problems = self.problems(SWAP_HEADER + '/dev/zram0 partition 4038652 0 100\n')

        # Then
        self.assertEqual(1, len(problems), problems)
        self.assertIn('zram swap /dev/zram0 has the writeback device /dev/sdb2', problems[0])

    def test_givenSomethingThatOnlyLooksLikeZram_whenChecked_thenRefused(self):
        # Given (maintainer comment 13): the name alone does not prove RAM-only swap
        self.zram('zram0', 'none')
        self.zram('zram1', 'none', sysfs=False)
        self.sys.device('8:2')
        self.devices['/dev/zram7'] = '8:2'  # a node made with mknod that points at a disk partition
        (self.sys_block / 'zram7').mkdir()
        for label, line, reason in (
                ('a swap file named like the device', '/dev/zram0 file 4038652 0 100', 'is not a swap partition'),
                ('a node that is not the zram device', '/dev/zram7 partition 4038652 0 100',
                 'is not the zram device'),
                ('no sysfs directory of the device', '/dev/zram1 partition 4038652 0 100', 'cannot be read'),
                ('a node that does not exist', '/dev/zram9 partition 4038652 0 100', 'cannot be resolved')):
            with self.subTest(label):
                # When
                problems = self.problems(SWAP_HEADER + line + '\n')

                # Then
                self.assertEqual(1, len(problems), problems)
                self.assertIn(reason, problems[0])

    def test_givenSwapFileWhoseFilesystemDeviceIsNotTheLongestMountPoint_whenChecked_thenItsStDevDecides(self):
        # Given /secure/data on dm-crypt, then a plain disk filesystem mounted over its parent /secure,
        # which hides it: the longest mount point (/secure/data) no longer holds the swap file
        self.sys.device('253:3', uuid='CRYPT-LUKS2-fedcba9876543210-data').device('8:33')
        self.mounts = self.mounts + storage.parse_mountinfo(mountinfo(
            ('/secure/data', 'ext4', '/dev/mapper/data', '253:3'), ('/secure', 'ext4', '/dev/sdc1', '8:33')))
        self.file_devices = devices({'/secure/data/swapfile': '8:33'})

        # When
        problems = self.problems(SWAP_HEADER + '/secure/data/swapfile file 1048572 0 -4\n')

        # Then
        self.assertEqual(1, len(problems), problems)
        self.assertIn('swap file /secure/data/swapfile (on /secure, ext4) is active and not encrypted', problems[0])


class IdentityCheckTest(unittest.TestCase):

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name)
        self.known = (self.root / 'etc-hookrelay' / 'age.key', self.root / 'root' / 'keys.txt',
                      self.root / 'home-deploy' / 'keys.txt')
        self.scan = (self.root / 'etc-hookrelay',)
        (self.root / 'etc-hookrelay' / 'runtime').mkdir(parents=True)
        (self.root / 'etc-hookrelay' / 'egress.conf').write_text('HOOKRELAY_SSH_ALLOW_V4=192.0.2.10/32\n')
        (self.root / 'etc-hookrelay' / 'hookrelay.prod.enc.yaml').write_text(
            'spring.datasource.password: ENC[AES256_GCM,data:c3ludGhldGlj,type:str]\n'
            'sops:\n  age:\n    - recipient: age1syntheticrecipient\n')

    def tearDown(self):
        self.temporary.cleanup()

    # ==================== IDENTITY ON DISK ====================

    def test_givenNoIdentityOnDisk_whenChecked_thenAccepted(self):
        # Given /etc/hookrelay with the egress configuration, the encrypted store and the runtime directory
        # When
        problems = storage.identity_problems(self.known, self.scan)

        # Then
        self.assertEqual([], problems)

    def test_givenIdentityAtEachKnownPath_whenChecked_thenRefusedWithoutItsContent(self):
        for path in self.known:
            with self.subTest(path=str(path)):
                # Given an identity file at a documented or SOPS default path
                path.parent.mkdir(parents=True, exist_ok=True)
                content = '# created: 2026-12-04\nAGE-SECRET-KEY-1SYNTHETICSYNTHETICSYNTHETICSYNTHETIC\n'
                path.write_text(content)

                # When
                problems = storage.identity_problems(self.known, self.scan)

                # Then
                path.unlink()
                self.assertEqual([f'{path} exists: an age identity is never stored on a disk of the host '
                                  '(ADR-025); delete it (docs/secrets.md, "Migrating a host")'], problems)
                self.assertNotIn('SYNTHETIC', ' '.join(problems))

    def test_givenPostQuantumIdentityUnderAnotherNameInEtcHookrelay_whenChecked_thenRefused(self):
        # Given a post-quantum identity (age-keygen 1.4.0 and later by default) left in /etc/hookrelay
        renamed = self.root / 'etc-hookrelay' / 'runtime' / 'pq-key'
        renamed.write_text('# created: 2026-12-09\nAGE-SECRET-KEY-PQ-1SYNTHETICSYNTHETICSYNTHETICSYNTHETIC\n')

        # When
        problems = storage.identity_problems(self.known, self.scan)

        # Then
        self.assertEqual([f'{renamed} holds an age secret key: an age identity is never stored on a disk '
                          'of the host (ADR-025)'], problems)
        self.assertNotIn('SYNTHETIC', ' '.join(problems))

    def test_givenIdentityUnderAnotherNameInEtcHookrelay_whenChecked_thenRefused(self):
        # Given a copy of an identity renamed inside /etc/hookrelay
        renamed = self.root / 'etc-hookrelay' / 'runtime' / 'backup-of-key'
        renamed.write_text('AGE-SECRET-KEY-1SYNTHETICSYNTHETICSYNTHETICSYNTHETIC\n')

        # When
        problems = storage.identity_problems(self.known, self.scan)

        # Then
        self.assertEqual(1, len(problems))
        self.assertIn(str(renamed), problems[0])

    def test_givenDanglingSymlinkAtAKnownPath_whenChecked_thenRefused(self):
        # Given a symbolic link left where the identity used to be
        self.known[0].symlink_to(self.root / 'gone')

        # When
        problems = storage.identity_problems(self.known, self.scan)

        # Then
        self.assertEqual(1, len(problems))
        self.assertIn('age.key exists', problems[0])


class SudoIoLogTest(unittest.TestCase):

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name)
        self.sudoers = self.root / 'sudoers'
        self.sudoers.write_text('Defaults env_reset\nDefaults use_pty\n%sudo ALL=(ALL:ALL) ALL\n')
        self.included = self.root / 'sudoers.d'
        self.included.mkdir()
        (self.included / 'README').write_text('# Defaults log_input is off by default\n')

    def tearDown(self):
        self.temporary.cleanup()

    # ==================== SUDO I/O LOGGING ====================

    def test_givenUbuntuDefaults_whenChecked_thenNoWarning(self):
        # Given Ubuntu's sudoers, which logs no input
        # When
        warnings = storage.sudo_io_log_warnings((self.sudoers, self.included))

        # Then
        self.assertEqual([], warnings)

    def test_givenLogInputTurnedOn_whenChecked_thenWarnedWithTheFile(self):
        for line in ('Defaults log_input', 'Defaults log_input, log_output', 'Defaults:deploy log_output,log_input',
                     'Defaults\tlog_input'):
            with self.subTest(line=line):
                # Given
                (self.included / 'io-logging').write_text(line + '\n')

                # When
                warnings = storage.sudo_io_log_warnings((self.sudoers, self.included))

                # Then
                self.assertEqual(1, len(warnings), warnings)
                self.assertIn(str(self.included / 'io-logging'), warnings[0])
                self.assertIn('/var/log/sudo-io', warnings[0])

    def test_givenLogInputTurnedOffOrIgnoredBySudo_whenChecked_thenNoWarning(self):
        for name, line in (('off', 'Defaults !log_input'), ('output only', 'Defaults log_output'),
                           ('commented', '# Defaults log_input'), ('a dotted name sudo skips', 'Defaults log_input')):
            with self.subTest(name):
                # Given
                (self.included / ('io.conf' if name.startswith('a dotted') else 'io')).write_text(line + '\n')

                # When
                warnings = storage.sudo_io_log_warnings((self.sudoers, self.included))

                # Then
                for path in self.included.iterdir():
                    if path.name != 'README':
                        path.unlink()
                self.assertEqual([], warnings)


class SudoIoLogMatchingTest(SudoIoLogTest):

    # ==================== WHAT SUDO REALLY LOGS (maintainer comment 11) ====================

    def warned(self, text):
        (self.included / 'hardening').write_text(text)
        try:
            return storage.sudo_io_log_warnings((self.sudoers, self.included))
        finally:
            (self.included / 'hardening').unlink()

    def test_givenEveryFormThatLogsStandardInput_whenChecked_thenWarned(self):
        for label, text in (('the tag on the operator rule', 'deploy ALL=(ALL) LOG_INPUT: ALL\n'),
                            ('the tag scoped to unlock.sh',
                             '%sudo ALL=(ALL:ALL) LOG_INPUT: /opt/hookrelay/deploy/bin/unlock.sh\n'),
                            ('the tag after another tag', 'deploy ALL=(ALL) NOPASSWD:LOG_INPUT: ALL\n'),
                            ('a continued Defaults line', 'Defaults env_reset, \\\n    log_input\n'),
                            ('log_stdin', 'Defaults log_stdin\n'),
                            ('log_stdin with other options', 'Defaults:deploy !log_output, log_stdin\n'),
                            ('a trailing comment', 'Defaults log_input # hardening baseline\n')):
            with self.subTest(label):
                # Given / When
                warnings = self.warned(text)

                # Then
                self.assertEqual(1, len(warnings), warnings)

    def test_givenFormsThatLogNoInput_whenChecked_thenNotWarned(self):
        for label, text in (('the flag as part of a path', 'Defaults iolog_dir=/var/log/sudo-io/log_input\n'),
                            ('the negated tag', 'deploy ALL=(ALL) NOLOG_INPUT: ALL\n'),
                            ('log_stdin negated', 'Defaults !log_stdin\n'),
                            ('a continued comment', '# Defaults env_reset, \\\n# log_input\n'),
                            ('an alias named like the flag', 'Cmnd_Alias LOG_INPUTS = /usr/bin/true\n')):
            with self.subTest(label):
                # Given / When
                warnings = self.warned(text)

                # Then
                self.assertEqual([], warnings)


class MainTest(unittest.TestCase):

    # ==================== THE COMMAND LINE (maintainer comments 12 and 16) ====================

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        root = Path(self.temporary.name).resolve()
        self.secrets = root / 'run' / 'hookrelay' / 'secrets'
        self.secrets.mkdir(parents=True)
        status = os.stat(self.secrets)
        self.device = f'{os.major(status.st_dev)}:{os.minor(status.st_dev)}'
        self.mountinfo = root / 'mountinfo'
        self.mount('tmpfs')
        self.swaps = root / 'swaps'
        self.swaps.write_text(SWAP_HEADER)
        self.sudoers = root / 'sudoers'
        self.sudoers.write_text('Defaults env_reset\n')
        self.etc = root / 'etc-hookrelay'
        self.etc.mkdir()
        self.patches = [mock.patch.object(storage, 'MOUNTINFO', self.mountinfo),
                        mock.patch.object(storage, 'SWAPS', self.swaps),
                        mock.patch.object(storage, 'IDENTITY_PATHS', (root / 'age.key',)),
                        mock.patch.object(storage, 'IDENTITY_SCAN', (self.etc,)),
                        mock.patch.object(storage, 'SUDOERS', (self.sudoers,))]
        for patch in self.patches:
            patch.start()

    def mount(self, filesystem):
        """The mount table: the test directory's own device mounted as the given filesystem."""
        self.mountinfo.write_text(mountinfo(('/', filesystem, 'none', self.device)))

    def tearDown(self):
        for patch in self.patches:
            patch.stop()
        self.temporary.cleanup()

    def main(self, *arguments):
        stdout, stderr = io.StringIO(), io.StringIO()
        with redirect_stdout(stdout), redirect_stderr(stderr):
            try:
                status = storage.main(list(arguments))
            except SystemExit as exit_:
                status = exit_.code if isinstance(exit_.code, int) else 1
                if not isinstance(exit_.code, int):
                    stderr.write(str(exit_.code))
        return status, stdout.getvalue(), stderr.getvalue()

    def test_givenSafeStorage_whenRun_thenExitZeroAndOneLineOnStdout(self):
        # Given / When
        status, stdout, stderr = self.main('--path', str(self.secrets))

        # Then
        self.assertEqual((0, ''), (status, stderr))
        self.assertIn(f'{self.secrets} on tmpfs; no unencrypted swap; no age identity on disk', stdout)

    def test_givenARefusal_whenRun_thenExitOneAndTheReasonsOnStderr(self):
        for label, change in (('not on tmpfs', lambda: self.mount('ext4')), ('identity on disk',
                              lambda: (self.etc / 'old.key').write_text('AGE-SECRET-KEY-1' + 'Q' * 58 + '\n'))):
            with self.subTest(label):
                # Given
                self.mount('tmpfs')
                change()

                # When
                status, stdout, stderr = self.main('--path', str(self.secrets))

                # Then
                self.assertEqual((1, ''), (status, stdout))
                self.assertIn('check-secret-storage: ', stderr)
                self.assertNotIn('Q' * 58, stderr)

    def test_givenUnreadableTable_whenRun_thenExitOne(self):
        # Given
        self.swaps.unlink()

        # When
        status, _, stderr = self.main('--path', str(self.secrets))

        # Then
        self.assertEqual(1, status)
        self.assertIn('cannot read', stderr)

    def test_givenNoPathOrAnUnknownOption_whenRun_thenUsageErrorTwo(self):
        for arguments in ((), ('--path',), ('--path', '/run/x', '--unknown')):
            with self.subTest(arguments=arguments):
                # Given / When
                status, _, _ = self.main(*arguments)

                # Then
                self.assertEqual(2, status)

    def test_givenSudoLogsInputDuringADeploy_whenRun_thenWarningOnly(self):
        # Given
        self.sudoers.write_text('Defaults log_input\n')

        # When
        status, _, stderr = self.main('--path', str(self.secrets))

        # Then
        self.assertEqual(0, status)
        self.assertIn('warning:', stderr)
        self.assertIn('would record', stderr)

    def test_givenSudoLogsInputDuringAnUnlock_whenRun_thenRefusedBecauseTheIdentityIsAlreadyRecorded(self):
        # Given (maintainer comment 12): sudo logs standard input as it relays it, before unlock.sh runs
        self.sudoers.write_text('deploy ALL=(ALL) NOPASSWD:LOG_INPUT: /opt/hookrelay/deploy/bin/unlock.sh\n')

        # When
        status, _, stderr = self.main('--unlock', '--path', str(self.secrets))

        # Then
        self.assertEqual(1, status)
        self.assertIn('has already recorded the identity of this unlock', stderr)
        self.assertIn('/var/log/sudo-io', stderr)
        self.assertIn('secret-compromise.md, case 5', stderr)


class CommandLineTest(unittest.TestCase):

    def test_givenScript_whenRead_thenExecutableAndDefaultsAreTheHostPaths(self):
        # Given
        # When
        executable = SCRIPT.stat().st_mode & 0o111

        # Then
        self.assertTrue(executable, 'check-secret-storage.py is not executable')
        self.assertEqual(Path('/proc/self/mountinfo'), storage.MOUNTINFO)
        self.assertEqual(Path('/proc/swaps'), storage.SWAPS)
        self.assertEqual((Path('/etc/hookrelay/age.key'), Path('/root/hookrelay-backup.age.key'),
                          Path('/root/.config/sops/age/keys.txt'), Path('/home/deploy/.config/sops/age/keys.txt')),
                         storage.IDENTITY_PATHS)
        self.assertIn(Path('/etc/hookrelay'), storage.IDENTITY_SCAN)
        self.assertEqual(Path('/sys/block'), storage.SYS_BLOCK)
        self.assertEqual((Path('/etc/sudoers'), Path('/etc/sudoers.d')), storage.SUDOERS)
        self.assertEqual(('CRYPT-LUKS1-', 'CRYPT-LUKS2-', 'CRYPT-PLAIN-', 'CRYPT-TCRYPT-', 'CRYPT-BITLK-'),
                         storage.DM_CRYPT_PREFIXES)


if __name__ == '__main__':
    unittest.main()
