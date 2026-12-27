// Waitlist mail (ADR-042 decision 9, plan 11.6): the MailTransport port, the capture transport of the
// preview and local Workers (production's is src/resend.ts) and the rendering of the archived templates
// of legal/templates/ with links minted at send time. Every mail carries List-Unsubscribe with the
// one-click URL, List-Unsubscribe-Post, a manage link and the responsible sender's name and postal
// address; plain text plus minimal HTML with no remote resource, pixel or click tracking (plan PRIV-6).
import { brand, siteOrigin as PRODUCTION_ORIGIN } from '../../src/config/site.ts';
import type { Config, SenderIdentity } from './config.ts';
import { encrypt, sha256, utf8, uuidFromBytes } from './crypto.ts';
import { TEMPLATES } from './legal.generated.ts';
import type { D1Database } from './platform.ts';
import { q } from './sql.ts';

export interface OutgoingMail {
  outboxId: string;
  kind: 'confirm' | 'beta_update';
  to: string;
  from: string;
  /** Where an answer to the mail goes: a mailbox that someone reads (null outside production). */
  replyTo: string | null;
  subject: string;
  text: string;
  html: string;
  headers: Readonly<Record<string, string>>;
  /** The outbox id with the epoch the links were rendered at (decision 9). */
  idempotencyKey: string;
}

/** Why the provider takes no mail at all right now: its request rate, its quota, or our credentials. */
export type HoldReason = 'rate' | 'quota' | 'credentials';

/**
 * The classes of a send's outcome:
 * - accepted (`ok`), now or by an earlier attempt; the id is null when no readable one came;
 * - permanent (`rejected_permanent`): the provider refused this mail and did not send it;
 * - held (`rate_limited`): the provider did not send it and would refuse every other mail too, so the
 *   outbox stops sending until `retryAfterMs` has passed;
 * - unknown (`timeout`, `provider_unavailable`): the mail may have been sent, so the outbox tries again
 *   with the same idempotency key. `retryAfterMs` is the provider's Retry-After, when it gave one.
 */
export type SendResult =
  | { ok: true; messageId: string | null }
  | { ok: false; code: 'rejected_permanent' }
  | { ok: false; code: 'rate_limited'; reason: HoldReason; retryAfterMs: number }
  | { ok: false; code: 'provider_unavailable' | 'timeout'; retryAfterMs?: number };

/** The port every provider adapter implements; called with no database transaction open. */
export interface MailTransport {
  readonly name: string;
  send(mail: OutgoingMail, signal: AbortSignal): Promise<SendResult>;
}

/** The sending address: a mailbox under updates. of the marketing domain (never the product's). */
export const SENDER_ADDRESS = `waitlist@updates.${new URL(PRODUCTION_ORIGIN).hostname}`;

/** The From header: the registry's name and the sending address. */
export function sender(): string {
  return `${brand.productName} <${SENDER_ADDRESS}>`;
}

export interface Links {
  confirmUrl: string | null;
  manageUrl: string;
  oneClickUrl: string;
}

function escapeHtml(value: string): string {
  return value.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

function fill(template: string, values: Readonly<Record<string, string>>, html: boolean): string {
  return template.replace(/\{([A-Za-z]+)\}/g, (match, name: string) => {
    const value = values[name];
    if (value === undefined) throw new Error(`mail: no value for ${match}`);
    return html ? escapeHtml(value) : value;
  });
}

/** Renders a template version with the links of this send and the sender's identity. */
export function render(templateVersion: string, links: Links, identity: SenderIdentity): { subject: string; text: string; html: string; headers: Record<string, string> } {
  const template = TEMPLATES[templateVersion];
  if (template === undefined) throw new Error('mail: unknown template version');
  const values: Record<string, string> = {
    productName: brand.productName, manageUrl: links.manageUrl, senderName: identity.name, postalAddress: identity.postalAddress,
  };
  if (links.confirmUrl !== null) values.confirmUrl = links.confirmUrl;
  return {
    subject: fill(template.subject, values, false),
    text: fill(template.text, values, false),
    html: fill(template.html, values, true),
    headers: {
      'List-Unsubscribe': `<${links.oneClickUrl}>`,
      'List-Unsubscribe-Post': 'List-Unsubscribe=One-Click',
    },
  };
}

/**
 * The capture transport: a sink in the preview-only captured_mail table, the whole mail encrypted
 * under CAPTURE_KEYS. It models a provider's idempotency: a second send with the same idempotency key
 * is the same captured mail. The configuration check refuses it on the production origin.
 */
export function captureTransport(db: D1Database, config: Config, now: () => number = Date.now): MailTransport {
  return {
    name: 'capture',
    async send(mail) {
      const ring = config.captureKeys;
      if (ring === null) return { ok: false, code: 'rejected_permanent' };
      const id = uuidFromBytes(await sha256(utf8(`capture|${mail.idempotencyKey}`)));
      const body = JSON.stringify({ to: mail.to, from: mail.from, replyTo: mail.replyTo, subject: mail.subject, text: mail.text, html: mail.html, headers: mail.headers });
      const ciphertext = await encrypt(ring.keys.get(ring.current)!, utf8(body), `captured_mail.body|${id}`);
      try {
        await q(db, `INSERT INTO captured_mail (id, outbox_id, kind, body_ciphertext, body_key_version, captured_at)
          VALUES (:id, :outbox, :kind, :body, :version, :now) ON CONFLICT (id) DO NOTHING`,
        { id, outbox: mail.outboxId, kind: mail.kind, body: ciphertext, version: ring.current, now: now() }).run();
      } catch {
        return { ok: false, code: 'provider_unavailable' };
      }
      return { ok: true, messageId: `capture-${id}` };
    },
  };
}
