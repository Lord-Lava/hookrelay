"""Unit tests for deploy/bin/check-secret-storage.py (remediation step R8.4b, ADR-025).

The checks run against injected mount and swap tables, a temporary directory standing in for
/sys/dev/block, and real symbolic links in a temporary directory, so they need no Linux host and no
root. The command line itself reads the real tables, which only a Linux host has (the review ran it
there; docs/secrets.md records the result)."""
import importlib.util
import tempfile
import unittest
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


class SysBlock:
    """A temporary /sys/dev/block: devices with a device-mapper UUID and lower devices."""

    def __init__(self, root):
        self.root = Path(root)

    def device(self, number, uuid=None, lower=()):
        base = self.root / number
        base.mkdir(parents=True)
        if uuid is not None:
            (base / 'dm').mkdir()
            (base / 'dm' / 'uuid').write_text(uuid + '\n')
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
                problems = storage.tmpfs_problems([path], mounts, resolve=identity_resolver)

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
                problems = storage.tmpfs_problems([path], mounts, resolve=identity_resolver)

                # Then
                self.assertEqual(1, len(problems), problems)
                self.assertIn(f'is on {kind}', problems[0])
                self.assertIn('not on tmpfs', problems[0])

    def test_givenLaterMountOnTheSamePoint_whenChecked_thenTheLastEntryDecides(self):
        # Given /run first mounted as tmpfs, then over-mounted by a disk filesystem
        mounts = storage.parse_mountinfo(mountinfo(('/', 'ext4', '/dev/sda1', '8:1'),
                                                   ('/run', 'tmpfs', 'tmpfs', '0:25'),
                                                   ('/run', 'ext4', '/dev/sdb1', '8:17')))

        # When
        problems = storage.tmpfs_problems(['/run/hookrelay/secrets'], mounts, resolve=identity_resolver)

        # Then
        self.assertEqual(1, len(problems))
        self.assertIn('is on ext4 mounted at /run', problems[0])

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

            # When
            into_memory = storage.tmpfs_problems([str(disk / 'into-memory')], mounts)
            onto_disk = storage.tmpfs_problems([str(memory / 'onto-disk')], mounts)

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

            # When
            problems = storage.tmpfs_problems([str(memory / 'secrets')], mounts)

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
            problems = storage.tmpfs_problems([str(memory / 'hookrelay' / 'secrets')], mounts)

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
        self.sys = SysBlock(self.temporary.name)
        self.mounts = storage.parse_mountinfo(mountinfo(
            ('/', 'ext4', '/dev/sda1', '8:1'), ('/run', 'tmpfs', 'tmpfs', '0:25'),
            ('/secure', 'ext4', '/dev/mapper/secure', '253:2'), ('/mnt', 'ext4', '/dev/sdb1', '8:17')))
        self.devices = {'/dev/sda2': '8:2', '/dev/mapper/cryptswap': '253:0', '/dev/dm-1': '253:1'}

    def tearDown(self):
        self.temporary.cleanup()

    def device_of(self, path):
        if path not in self.devices:
            raise OSError(f'{path} is not a block device')
        return self.devices[path]

    def problems(self, swaps_text):
        return storage.swap_problems(storage.parse_swaps(swaps_text), self.mounts, self.sys.root,
                                     self.device_of, resolve=lambda path: path)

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

    def test_givenZramSwap_whenChecked_thenAccepted(self):
        # Given compressed swap in RAM, which never reaches a disk
        # When
        problems = self.problems(SWAP_HEADER + '/dev/zram0 partition 4038652 0 100\n')

        # Then
        self.assertEqual([], problems)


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


if __name__ == '__main__':
    unittest.main()
