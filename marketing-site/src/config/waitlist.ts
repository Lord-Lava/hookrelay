// The waitlist form's build-time settings (MW.4): the API routes it calls (same origin) and the
// Turnstile sitekey, a public value. Local builds and the end-to-end tests use Cloudflare's
// documented always-passing test sitekey, and the tests answer the widget script with a local stub,
// so nothing reaches Cloudflare; MW.5 sets the preview's sitekey and MW.6 production's (restricted to
// the site's hostnames, ADR-042 exception A) before any deployment uses this file.
export const waitlistApi = {
  submit: '/api/v1/waitlist',
  confirm: '/api/v1/waitlist/confirmations',
  followUp: '/api/v1/waitlist/follow-up',
  unsubscribe: '/api/v1/waitlist/unsubscribe',
  designPartnerWithdrawal: '/api/v1/waitlist/design-partner-withdrawal',
  erasure: '/api/v1/waitlist/erasure',
} as const;

/** The widget script, loaded only after the visitor focuses the form, on the form's route only. */
export const turnstile = {
  script: 'https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit',
  origin: 'https://challenges.cloudflare.com',
  /** Cloudflare's test sitekey that always passes. It works on any hostname, so MW.6's deploy check must refuse it on production. */
  sitekey: '1x00000000000000000000AA',
} as const;
