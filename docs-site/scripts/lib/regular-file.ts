// Reading a file that a request or a URL names, without a check-then-use race on its path: the file
// is opened once and inspected and read through that one descriptor, so what is read is what was
// checked. Used by the local server (scripts/serve.ts), the Lighthouse runner (scripts/lighthouse.ts),
// the completeness and allowlist checks, the publication scanner and the third-party notices.
import { closeSync, constants, fstatSync, openSync, readFileSync } from 'node:fs';

/**
 * The contents of `file` when it is a regular file, or null when it is missing, a directory or any
 * other kind of file. The open does not block on a FIFO (O_NONBLOCK), and the kind is read from the
 * open descriptor, never from the path.
 */
export function readRegularFile(file: string): Buffer | null {
  let descriptor: number;
  try {
    descriptor = openSync(file, constants.O_RDONLY | constants.O_NONBLOCK);
  } catch {
    return null;
  }
  try {
    return fstatSync(descriptor).isFile() ? readFileSync(descriptor) : null;
  } finally {
    closeSync(descriptor);
  }
}
