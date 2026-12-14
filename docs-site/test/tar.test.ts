// Unit tests of scripts/lib/tar.ts (Section 8.3, step DD.4): deterministic archives, and an unpacker
// that refuses anything other than regular files and directories inside the target.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync, symlinkSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { describe, test } from 'node:test';
import { pack, readEntries, sha256, treeEntries, unpack, type TarEntry } from '../scripts/lib/tar.ts';
import { tree } from './support.ts';

/** An archive with one raw header whose fields are edited (checksum recomputed unless told not to). */
function rawArchive(edit: (block: Buffer) => void, data = Buffer.from('x'), fixChecksum = true): Buffer {
  const archive = pack([{ path: 'a.txt', type: 'file', data }]);
  const block = archive.subarray(0, 512);
  edit(block);
  if (fixChecksum) {
    block.write('        ', 148, 8, 'ascii');
    let sum = 0;
    for (const byte of block) sum += byte;
    block.write(sum.toString(8).padStart(6, '0') + '\0 ', 148, 8, 'ascii');
  }
  return archive;
}

describe('tar', () => {
  test('givenSameTreeTwice_whenPacked_thenIdenticalBytesSortedWithFixedMetadata', () => {
    // Given: the same files written in different orders
    const first = tree({ 'b/z.txt': 'z', 'a.txt': 'a', 'b/y.txt': 'y' });
    const second = tree({ 'b/y.txt': 'y', 'a.txt': 'a', 'b/z.txt': 'z' });

    // When
    const one = pack(treeEntries(first));
    const two = pack(treeEntries(second));

    // Then
    assert.equal(sha256(one), sha256(two));
    assert.deepEqual(readEntries(one).map((entry) => `${entry.type}:${entry.path}`), ['file:a.txt', 'directory:b', 'file:b/y.txt', 'file:b/z.txt']);
  });

  test('givenPackedTree_whenListedByTheSystemTar_thenSameEntries', () => {
    // Given
    const directory = tree({ 'index.html': '<p>x</p>', 'api/errors/index.html': '<p>e</p>' });
    const file = path.join(tree({}), 'site.tar');
    writeFileSync(file, pack(treeEntries(directory)));

    // When
    const listed = execFileSync('tar', ['-tf', file], { encoding: 'utf8' }).trim().split('\n');

    // Then
    assert.deepEqual(listed, ['api/', 'api/errors/', 'api/errors/index.html', 'index.html']);
  });

  test('givenArchive_whenUnpackedIntoAnEmptyDirectory_thenSameFiles', () => {
    // Given
    const archive = pack(treeEntries(tree({ 'a.txt': 'a', 'b/c.txt': 'c' })));
    const target = path.join(tree({}), 'out');

    // When
    unpack(archive, target);

    // Then
    assert.equal(readFileSync(path.join(target, 'b', 'c.txt'), 'utf8'), 'c');
    assert.throws(() => unpack(archive, target), /is not empty/);
  });

  test('givenTreeWithASymbolicLink_whenPacked_thenRefused', () => {
    const directory = tree({ 'a.txt': 'a' });
    symlinkSync('/etc/passwd', path.join(directory, 'link'));
    assert.throws(() => treeEntries(directory), /link is neither a regular file nor a directory/);
  });

  test('givenUnsafeOrMalformedArchives_whenRead_thenEachRefused', () => {
    const cases: [string, Buffer, RegExp][] = [
      ['a symbolic link', rawArchive((block) => block.write('2', 156, 1, 'ascii')), /entry type "2"/],
      ['a hard link', rawArchive((block) => block.write('1', 156, 1, 'ascii')), /entry type "1"/],
      ['a pax header', rawArchive((block) => block.write('x', 156, 1, 'ascii')), /entry type "x"/],
      ['an absolute path', rawArchive((block) => { block.fill(0, 0, 100); block.write('/etc/x', 0, 'utf8'); }), /absolute, not normalised or leaves/],
      ['a .. segment', rawArchive((block) => { block.fill(0, 0, 100); block.write('a/../../x', 0, 'utf8'); }), /leaves the tree/],
      ['a bad checksum', rawArchive((block) => block.write('b', 0, 'utf8'), undefined, false), /bad header checksum/],
      ['a truncated archive', pack([{ path: 'a.txt', type: 'file', data: Buffer.from('x') }]).subarray(0, 512), /truncated/],
      ['data after the end', Buffer.concat([pack([]), Buffer.from('junk'), Buffer.alloc(508)]), /data after the end/],
    ];
    for (const [name, archive, error] of cases) {
      assert.throws(() => readEntries(archive), error, name);
    }
  });

  test('givenDuplicateOrNestedUnderAFile_whenRead_thenRefused', () => {
    const twice: TarEntry[] = [{ path: 'a', type: 'file', data: Buffer.from('1') }];
    const duplicate = Buffer.concat([pack(twice).subarray(0, 1024), pack(twice)]);
    assert.throws(() => readEntries(duplicate), /has it twice/);
    const nested = pack([{ path: 'a', type: 'file', data: Buffer.from('1') }, { path: 'a/b', type: 'file', data: Buffer.from('2') }]);
    assert.throws(() => readEntries(nested), /a parent path is a file/);
    // and the other order (DD.4 review L6): a file whose path an earlier entry already used as a directory
    const parentLater = Buffer.concat([pack([{ path: 'a/b', type: 'file', data: Buffer.from('2') }]).subarray(0, 1024),
      pack([{ path: 'a', type: 'file', data: Buffer.from('1') }])]);
    assert.throws(() => readEntries(parentLater), /an earlier entry uses it as a directory/);
  });
});
