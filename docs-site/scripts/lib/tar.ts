// Deterministic tar archives of a built tree (docs/DEVELOPER_DOCS_PLAN.md Section 8.3, step DD.4):
// the release artefact of a documented release (its archived copy) and the combined tree that a
// deployment uploads. Standard library only, POSIX ustar (pax-free), so `tar -tf` and `tar -xf` read
// them too.
//
// pack(): regular files and directories only, sorted by path, every entry with mode 0644 (files) or
// 0755 (directories), owner and group 0 with empty names, and the same modification time (the build
// date, a fixed instant by default), so the same tree always gives the same bytes and SHA-256.
// unpack(): reads such an archive and refuses anything that could leave or alter the target
// directory or ship something other than static files: a symbolic or hard link, a device, a FIFO,
// an absolute path, a `..` segment, a path that is not normalised, a duplicate path, a file inside a
// path already written as a file, a file at a path that an earlier entry used as a directory, a bad checksum, a truncated entry, data after the end, and an
// unsupported (pax or GNU) header.
import { createHash } from 'node:crypto';
import { mkdirSync, readdirSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { readRegularFile } from './regular-file.ts';

const BLOCK = 512;
/** 2026-01-01T00:00:00Z: the default modification time of every entry. */
export const DEFAULT_MTIME = 1767225600;

export interface TarEntry {
  /** A POSIX path relative to the tree, without a trailing slash. */
  path: string;
  type: 'file' | 'directory';
  /** The content of a file. */
  data?: Buffer;
}

function octal(value: number, width: number): string {
  return value.toString(8).padStart(width - 1, '0') + '\0';
}

function header(name: string, size: number, type: 'file' | 'directory', mtime: number): Buffer {
  const block = Buffer.alloc(BLOCK);
  const full = type === 'directory' ? `${name}/` : name;
  let prefix = '';
  let base = full;
  if (Buffer.byteLength(full) > 100) {
    const split = full.lastIndexOf('/', full.length - 2);
    prefix = full.slice(0, split);
    base = full.slice(split + 1);
    if (split <= 0 || Buffer.byteLength(prefix) > 155 || Buffer.byteLength(base) > 100) throw new Error(`tar: path too long for ustar: ${name}`);
  }
  block.write(base, 0, 100, 'utf8');
  block.write(octal(type === 'directory' ? 0o755 : 0o644, 8), 100, 8, 'ascii');
  block.write(octal(0, 8), 108, 8, 'ascii');
  block.write(octal(0, 8), 116, 8, 'ascii');
  block.write(octal(size, 12), 124, 12, 'ascii');
  block.write(octal(mtime, 12), 136, 12, 'ascii');
  block.write('        ', 148, 8, 'ascii');
  block.write(type === 'directory' ? '5' : '0', 156, 1, 'ascii');
  block.write('ustar\0', 257, 6, 'ascii');
  block.write('00', 263, 2, 'ascii');
  block.write(prefix, 345, 155, 'utf8');
  let sum = 0;
  for (const byte of block) sum += byte;
  block.write(octal(sum, 7) + ' ', 148, 8, 'ascii');
  return block;
}

function padding(size: number): Buffer {
  return Buffer.alloc((BLOCK - (size % BLOCK)) % BLOCK);
}

/** The entries of a directory tree, sorted; throws on a symbolic link or any other non-regular file. */
export function treeEntries(root: string): TarEntry[] {
  const entries: TarEntry[] = [];
  const walk = (directory: string, relative: string) => {
    for (const entry of readdirSync(directory, { withFileTypes: true }).sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0))) {
      const full = path.join(directory, entry.name);
      const name = relative === '' ? entry.name : `${relative}/${entry.name}`;
      if (entry.isDirectory()) {
        entries.push({ path: name, type: 'directory' });
        walk(full, name);
      } else if (entry.isFile()) {
        const data = readRegularFile(full);
        if (data === null) throw new Error(`tar: ${name} is not a regular file`);
        entries.push({ path: name, type: 'file', data });
      } else {
        throw new Error(`tar: ${name} is neither a regular file nor a directory`);
      }
    }
  };
  walk(root, '');
  return entries;
}

/** A deterministic archive of the entries (sorted by path) with one modification time. */
export function pack(entries: readonly TarEntry[], mtime: number = DEFAULT_MTIME): Buffer {
  const sorted = [...entries].sort((a, b) => (a.path < b.path ? -1 : a.path > b.path ? 1 : 0));
  const parts: Buffer[] = [];
  for (const entry of sorted) {
    const data = entry.type === 'file' ? entry.data ?? Buffer.alloc(0) : Buffer.alloc(0);
    parts.push(header(entry.path, data.length, entry.type, mtime), data, padding(data.length));
  }
  parts.push(Buffer.alloc(BLOCK * 2));
  return Buffer.concat(parts);
}

/** The SHA-256 of a buffer in hexadecimal. */
export function sha256(data: Buffer): string {
  return createHash('sha256').update(data).digest('hex');
}

function field(block: Buffer, start: number, length: number): string {
  const raw = block.subarray(start, start + length);
  const end = raw.indexOf(0);
  return raw.subarray(0, end < 0 ? length : end).toString('utf8');
}

function number(block: Buffer, start: number, length: number, name: string): number {
  const text = field(block, start, length).trim();
  if (!/^[0-7]+$/.test(text)) throw new Error(`tar: ${name} has an invalid numeric field`);
  return parseInt(text, 8);
}

/** Whether a path is a normalised relative POSIX path that stays inside the tree. */
function safePath(name: string): boolean {
  return name !== '' && !name.startsWith('/') && !name.includes('\\') && !name.includes('\0')
    && name.split('/').every((segment) => segment !== '' && segment !== '.' && segment !== '..');
}

/** The entries of an archive; throws on everything unpack() refuses (see the header). */
export function readEntries(archive: Buffer): TarEntry[] {
  const entries: TarEntry[] = [];
  const seen = new Map<string, TarEntry['type']>();
  // Every directory that an entry's path implies, whether or not the archive lists it.
  const implied = new Set<string>();
  let offset = 0;
  for (;;) {
    if (offset + BLOCK > archive.length) throw new Error('tar: the archive is truncated (no end marker)');
    const block = archive.subarray(offset, offset + BLOCK);
    if (block.every((byte) => byte === 0)) {
      const rest = archive.subarray(offset);
      if (rest.length < BLOCK * 2 || !rest.every((byte) => byte === 0)) throw new Error('tar: data after the end of the archive');
      return entries;
    }
    const prefix = field(block, 345, 155);
    const rawName = field(block, 0, 100);
    const label = (prefix ? `${prefix}/${rawName}` : rawName) || '(empty name)';
    if (field(block, 257, 6) !== 'ustar') throw new Error(`tar: ${label}: not a ustar header`);
    const stored = number(block, 148, 8, label);
    let sum = 0;
    for (let index = 0; index < BLOCK; index += 1) sum += index >= 148 && index < 156 ? 32 : block[index]!;
    if (sum !== stored) throw new Error(`tar: ${label}: bad header checksum`);
    const flag = String.fromCharCode(block[156]!);
    if (flag !== '0' && flag !== '\0' && flag !== '5') throw new Error(`tar: ${label}: entry type ${JSON.stringify(flag)} is not a regular file or a directory`);
    const type: TarEntry['type'] = flag === '5' ? 'directory' : 'file';
    const name = type === 'directory' ? label.replace(/\/$/, '') : label;
    if (!safePath(name)) throw new Error(`tar: ${label}: the path is absolute, not normalised or leaves the tree`);
    if (seen.has(name)) throw new Error(`tar: ${name}: the archive has it twice`);
    const parents = name.split('/').slice(0, -1).map((_, index, parts) => parts.slice(0, index + 1).join('/'));
    if (parents.some((parent) => seen.get(parent) === 'file')) throw new Error(`tar: ${name}: a parent path is a file`);
    if (type === 'file' && implied.has(name)) throw new Error(`tar: ${name}: a file, but an earlier entry uses it as a directory`);
    parents.forEach((parent) => implied.add(parent));
    const size = number(block, 124, 12, label);
    if (type === 'directory' && size !== 0) throw new Error(`tar: ${name}: a directory with data`);
    const start = offset + BLOCK;
    if (start + size > archive.length) throw new Error(`tar: ${name}: the entry is truncated`);
    seen.set(name, type);
    entries.push(type === 'file' ? { path: name, type, data: Buffer.from(archive.subarray(start, start + size)) } : { path: name, type });
    offset = start + size + ((BLOCK - (size % BLOCK)) % BLOCK);
  }
}

/** Writes an archive's entries into an empty directory (created when missing); throws if it is not empty. */
export function unpack(archive: Buffer, directory: string): TarEntry[] {
  const entries = readEntries(archive);
  mkdirSync(directory, { recursive: true });
  if (readdirSync(directory).length > 0) throw new Error(`tar: ${directory} is not empty`);
  for (const entry of entries) {
    const target = path.join(directory, ...entry.path.split('/'));
    if (entry.type === 'directory') mkdirSync(target, { recursive: true });
    else {
      mkdirSync(path.dirname(target), { recursive: true });
      writeFileSync(target, entry.data!, { flag: 'wx' });
    }
  }
  return entries;
}

/** Reads an archive file (one open, read through its descriptor). */
export function readArchive(file: string): Buffer {
  const data = readRegularFile(file);
  if (data === null) throw new Error(`tar: ${file} is not a regular file`);
  return data;
}

