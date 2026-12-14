import 'server-only';

const CONTENT_LENGTH = /^[0-9]{1,10}$/;

/**
 * A request body as UTF-8 text when it is at most `maxBytes`; null otherwise (a declared
 * `Content-Length` above the bound or malformed, a stream that passes it, or bytes that are not
 * UTF-8). Both the declared length and the stream are bounded, so a chunked body cannot pass.
 * Next.js reads a body for proxy.ts before a route handler runs, so the edge's limit
 * (`deploy/caddy/dashboard-site.caddy`: 1 KiB for the stash, the site's 1 MB elsewhere) is the
 * first layer and this is the second.
 */
export async function readBoundedText(request: Request, maxBytes: number): Promise<string | null> {
  const declared = request.headers.get('content-length');
  if (declared !== null && (!CONTENT_LENGTH.test(declared) || Number(declared) > maxBytes)) {
    await request.body?.cancel();
    return null;
  }
  if (request.body === null) {
    return '';
  }
  const reader = request.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) {
      break;
    }
    total += value.byteLength;
    if (total > maxBytes) {
      await reader.cancel();
      return null;
    }
    chunks.push(value);
  }
  try {
    return new TextDecoder('utf-8', { fatal: true }).decode(Buffer.concat(chunks));
  } catch {
    return null;
  }
}
