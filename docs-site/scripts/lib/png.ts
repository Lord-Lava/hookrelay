// The structure check of a published PNG image (the dashboard tour's screenshots, Section 5.5), used
// by the publication scanner (scripts/scan-dist.ts). An image's pixels cannot be scanned for text,
// but its other chunks can carry any text (a capture tool's name, a workstation path, a host, an
// address, a time, an ICC profile's description), so a published image may hold pixel chunks only.

const SIGNATURE = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);

/** Chunks that describe pixels only: header, palette, data, end, transparency, colour space and size. */
export const PIXEL_CHUNKS: ReadonlySet<string> = new Set(['IHDR', 'PLTE', 'IDAT', 'IEND', 'tRNS', 'sRGB', 'gAMA', 'cHRM', 'pHYs', 'sBIT', 'bKGD']);

export interface PngProblem {
  rule: 'image-format' | 'image-metadata';
  message: string;
}

/** The problems of one PNG file: not a PNG, cut short, a chunk other than PIXEL_CHUNKS, data after IEND. */
export function pngProblems(bytes: Buffer): PngProblem[] {
  if (bytes.length < SIGNATURE.length || !bytes.subarray(0, SIGNATURE.length).equals(SIGNATURE)) {
    return [{ rule: 'image-format', message: 'is not a PNG' }];
  }
  const problems: PngProblem[] = [];
  let offset = SIGNATURE.length;
  while (offset < bytes.length) {
    // A chunk is its length (4 bytes), type (4), data and CRC (4).
    if (offset + 8 > bytes.length) {
      return [...problems, { rule: 'image-format', message: 'ends inside a chunk header' }];
    }
    const length = bytes.readUInt32BE(offset);
    const type = bytes.toString('latin1', offset + 4, offset + 8);
    if (offset + 12 + length > bytes.length) {
      return [...problems, { rule: 'image-format', message: `ends inside its ${type} chunk` }];
    }
    if (!PIXEL_CHUNKS.has(type)) {
      problems.push({ rule: 'image-metadata', message: `has a ${type} chunk; a published image may hold only ${[...PIXEL_CHUNKS].join(', ')}` });
    }
    offset += 12 + length;
    if (type === 'IEND') {
      if (offset < bytes.length) problems.push({ rule: 'image-metadata', message: `has ${bytes.length - offset} bytes after its IEND chunk` });
      return problems;
    }
  }
  return [...problems, { rule: 'image-format', message: 'has no IEND chunk' }];
}
