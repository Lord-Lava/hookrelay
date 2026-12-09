import 'server-only';

import { readFile } from 'node:fs/promises';
import path from 'node:path';

import { plainTextResponse } from '#lib/plain-text.ts';

/** The file the image's build stage writes with scripts/third-party-notices.mjs (frontend/Dockerfile). */
export const NOTICES_FILE = 'THIRD-PARTY-NOTICES.txt';

/**
 * `GET /third-party-notices` (public): the licence notices of the image's third-party software and
 * font, read from `<directory>/THIRD-PARTY-NOTICES.txt` (the standalone server's directory in the
 * image). 404 where no notices file was built (`next dev`, a local `next build`).
 */
export async function noticesResponse(directory: string = process.cwd()): Promise<Response> {
  let notices: string;
  try {
    notices = await readFile(path.join(directory, NOTICES_FILE), 'utf8');
  } catch {
    return plainTextResponse('Not Found', 404);
  }
  return plainTextResponse(notices, 200);
}
