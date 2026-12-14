// Whether the developer documentation has launched (docs/DEVELOPER_DOCS_PLAN.md Sections 8.4 and 12,
// step DD.6). Until it has, every build is noindex everywhere, on the project's pages.dev hosts and on
// the custom domain alike: the X-Robots-Tag header of every response (scripts/csp.ts, _headers) and the
// robots meta element of every page (astro.config.mjs). DD.5 deploys with this false; only DD.6, after
// the naming decision (#75) and every launch criterion of Section 12, sets it to true, in its own
// reviewed pull request. The project's pages.dev hosts stay noindex after the launch too.
export const launched = false;
