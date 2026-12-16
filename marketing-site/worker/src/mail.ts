// Waitlist mail (ADR-042 decision 9, plan 11.6): the MailTransport port, the capture transport (the
// only transport of MW.4; MW.6 adds the chosen provider's adapter) and the rendering of the archived
// templates of legal/templates/ with links minted at send time. Every mail carries List-Unsubscribe
// with the one-click URL, List-Unsubscribe-Post and a manage link; plain text plus minimal HTML with
// no remote resource, pixel or click tracking (plan PRIV-6).
import { brand, siteOrigin as PRODUCTION_ORIGIN } from '../../src/config/site.ts';
import type { Config } from './config.ts';
import { encrypt, sha256, utf8, uuidFromBytes } from './crypto.ts';
import { TEMPLATES } from './legal.generated.ts';
import type { D1Database } from './platform.ts';
import { q } from './sql.ts';

export interface OutgoingMail {
  outboxId: string;
  kind: 'confirm' | 'beta_update';
  to: string;
  from: string;
  subject: string;
  text: string;
  html: string;
  headers: Readonly<Record<string, string>>;
  /** The outbox id with the epoch the links were rendered at (decision 9). */
  idempotencyKey: string;
}

export type SendResult =
  | { ok: true; messageId: string }
  | { ok: false; code: 'provider_unavailable' | 'rate_limited' | 'rejected_permanent' | 'timeout' };

/** The port every provider adapter implements; called with no database transaction open. */
export interface MailTransport {
  readonly name: string;
  send(mail: OutgoingMail, signal: AbortSignal): Promise<SendResult>;
}

/** The sender: the registry's name, and a mailbox under updates. of the marketing domain (never the product's). */
export function sender(): string {
  return `${brand.productName} <waitlist@updates.${new URL(PRODUCTION_ORIGIN).hostname}>`;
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

/** Renders a template version with the links of this send. */
export function render(templateVersion: string, links: Links): { subject: string; text: string; html: string; headers: Record<string, string> } {
  const template = TEMPLATES[templateVersion];
  if (template === undefined) throw new Error('mail: unknown template version');
  const values: Record<string, string> = { productName: brand.productName, manageUrl: links.manageUrl };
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
      const body = JSON.stringify({ to: mail.to, from: mail.from, subject: mail.subject, text: mail.text, html: mail.html, headers: mail.headers });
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
