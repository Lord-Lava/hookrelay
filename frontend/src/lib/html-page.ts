/**
 * Minimal HTML pages that route handlers answer with (the sign-in errors and the loop breaker of
 * docs/FRONTEND_PLAN.md F.2 H.3 and H.9). No script and no inline style, so the nonce policy
 * needs nothing from them; every dynamic value is escaped. The proxy adds the security headers.
 */

import { brand } from '#lib/brand.ts';

const ESCAPES: Readonly<Record<string, string>> = {
  '&': '&amp;',
  '<': '&lt;',
  '>': '&gt;',
  '"': '&quot;',
  "'": '&#39;',
};

export function escapeHtml(value: string): string {
  return value.replace(/[&<>"']/g, (character) => ESCAPES[character] ?? character);
}

/** A link or a form of the page; the targets are fixed same-origin paths. */
export type PageAction =
  | { readonly kind: 'link'; readonly href: string; readonly label: string }
  | { readonly kind: 'post'; readonly action: string; readonly label: string };

export interface HtmlPage {
  readonly title: string;
  readonly paragraphs: readonly string[];
  readonly actions: readonly PageAction[];
}

function renderAction(action: PageAction): string {
  if (action.kind === 'link') {
    return `<p><a href="${escapeHtml(action.href)}">${escapeHtml(action.label)}</a></p>`;
  }
  return (
    `<form method="post" action="${escapeHtml(action.action)}">` +
    `<button type="submit">${escapeHtml(action.label)}</button></form>`
  );
}

export function renderHtmlPage(page: HtmlPage): string {
  const body = [
    `<h1>${escapeHtml(page.title)}</h1>`,
    ...page.paragraphs.map((paragraph) => `<p>${escapeHtml(paragraph)}</p>`),
    ...page.actions.map(renderAction),
  ].join('');
  return (
    '<!DOCTYPE html><html lang="en"><head><meta charset="utf-8">' +
    '<meta name="viewport" content="width=device-width, initial-scale=1">' +
    `<title>${escapeHtml(page.title)} · ${brand.productName}</title></head>` +
    `<body><main>${body}</main></body></html>`
  );
}

/** An HTML answer that no cache may store. */
export function htmlResponse(page: HtmlPage, status: number, headers: Headers = new Headers()): Response {
  headers.set('Content-Type', 'text/html; charset=utf-8');
  headers.set('Cache-Control', 'no-store');
  return new Response(renderHtmlPage(page), { status, headers });
}
