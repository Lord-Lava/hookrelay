// The capture sink and the public API as the maintainer's preview tools use them (MW-D23): the mail
// captured for one test address, decrypted with the capture ring, the links in it, and the Worker's
// routes called as the site calls them. Nothing here prints a token or an address.
import { decrypt } from '../../worker/src/crypto.ts';
import { listedCountryRules, parseCountryRules } from '../../src/config/waitlist-countries.ts';
import { TEST_COUNTRY_HEADER } from '../../worker/src/country.ts';
import { bytes, q } from '../../worker/src/sql.ts';
import { TOOL_USER_AGENT, ToolError, type ToolContext } from './lib.ts';

export interface Mail {
  to: string;
  text: string;
  headers: Record<string, string>;
}

export interface Links {
  confirm: string | null;
  manage: string | null;
  oneClickPath: string | null;
}

/** The mail captured for `address` among the newest 50, newest first, polled once a second until `count` arrived or `waitSeconds` passed. */
export async function capturedMail(tool: ToolContext, address: string, count = 1, waitSeconds = 90): Promise<Mail[]> {
  const ring = tool.config.captureKeys;
  if (ring === undefined || ring === null) throw new ToolError('the configuration has no capture ring');
  for (let attempt = 0; ; attempt += 1) {
    const found: Mail[] = [];
    for (const row of (await q(tool.db, 'SELECT id, body_ciphertext, body_key_version FROM captured_mail ORDER BY captured_at DESC LIMIT 50').all()).results) {
      const key = ring.keys.get(Number(row.body_key_version));
      if (key === undefined) continue;
      const body = JSON.parse(new TextDecoder().decode(await decrypt(key, bytes(row.body_ciphertext)!, `captured_mail.body|${String(row.id)}`))) as Mail;
      if (body.to === address) found.push(body);
    }
    if (found.length >= count || attempt >= waitSeconds) return found;
    await new Promise((resolve) => setTimeout(resolve, 1000));
  }
}

/** The confirmation token, the manage token and the one-click path of a captured mail. */
export function linksOf(mail: Mail): Links {
  return {
    confirm: /\/confirm\/#token=([A-Za-z0-9_-]{43})/.exec(mail.text)?.[1] ?? null,
    manage: /\/manage\/#token=(m1\.[A-Za-z0-9._-]+)/.exec(mail.text)?.[1] ?? null,
    oneClickPath: /^<[^>]*?(\/api\/v1\/waitlist\/unsubscribe\/u1\.[A-Za-z0-9._-]+)>$/.exec(mail.headers['List-Unsubscribe'] ?? '')?.[1] ?? null,
  };
}

/** The Worker's public API at `origin`, with the tools' User-Agent and no redirect followed. */
export function api(origin: string) {
  const agent = { 'User-Agent': TOOL_USER_AGENT };
  // The preview and a local Worker take this country for the tool's own, so it works from anywhere.
  const country = { [TEST_COUNTRY_HEADER]: parseCountryRules(listedCountryRules).countries[0]! };
  return {
    get: (path: string) => fetch(`${origin}${path}`, { redirect: 'error', headers: agent }),
    post: (path: string, body: unknown, headers: Record<string, string> = {}) => fetch(`${origin}${path}`, {
      method: 'POST', redirect: 'error', body: JSON.stringify(body),
      headers: { 'Content-Type': 'application/json', Origin: origin, 'Sec-Fetch-Site': 'same-origin', ...agent, ...country, ...headers },
    }),
    // RFC 8058: the mailbox provider's POST carries no Origin.
    oneClick: (path: string) => fetch(`${origin}${path}`, {
      method: 'POST', redirect: 'error', body: 'List-Unsubscribe=One-Click', headers: { 'Content-Type': 'application/x-www-form-urlencoded', ...agent },
    }),
  };
}
