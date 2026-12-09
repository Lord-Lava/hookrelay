/**
 * The one sentence of the dashboard that names the machine API's header: the API key panel tells
 * the user where their services send the new key (docs/design/dashboard.md E.12). The dashboard
 * itself never sends that header (D-F11). This exact line, once, in this file only, is exempt from
 * the header-name ban of scripts/check-frontend.py rule 6 (maintainer decision, 2026-12-09).
 */
export const API_KEY_HEADER_SENTENCE = 'Send it in the X-Api-Key header of the machine API.';
