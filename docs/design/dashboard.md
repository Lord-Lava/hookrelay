# HookRelay dashboard — interface design (steps F.4 to F.7)

**Status:** APPROVED by the maintainer on 2026-12-09 (open to later changes); amended on 2026-12-14 for the dark-first themes (maintainer decisions #70 and #71: section C, D-UI8, D.7 glyphs, E.20 Appearance); the open questions Q-D1 to Q-D8 were decided on 2026-12-08 (section I); F.4–F.7 implement it (F.9 verifies it) · **Date:** 2026-12-08 · **Baseline:** `feature/dashboard-foundation` @ `19cbf07` (F.1–F.3 scaffold) · **Nature:** design document; it changes no code, no route and no API.

Companion documents: [FRONTEND_PLAN.md](../FRONTEND_PLAN.md) (routes §6, BFF §7, steps F.4–F.9), [AUTH_PLAN.md](../AUTH_PLAN.md) Section 6 (roles, rank rule), [openapi.yaml](../openapi.yaml) (field names, enums, paging), [AGENTS.md](../../AGENTS.md) §15. Where this document and the plan disagree, the plan wins until the maintainer decides the open question of section I.

## Contents

- A. Purpose, status, decisions and scope
- B. Screen map
- C. Design tokens and contrast
- D. Components
- E. Wireframes
- F. Content and copy
- G. Accessibility checklist (F.9 mapping)
- H. Implementation notes for F.4
- I. Open questions

---

## A. Purpose, status, decisions and scope

**Purpose.** One concrete visual and interaction specification for the product pages of FRONTEND_PLAN §6, so that F.4–F.7 build the same shell, tokens, components and copy, and F.9 has a checklist to verify against. It refines decision Q-F11 of the plan (D-F15, 2026-12-07: neutral design, CSS Modules, a minimal palette and type scale as CSS variables, WCAG AA, text wordmark "HookRelay", no logo).

**Maintainer decisions applied (2026-12-08).**

| ID | Date | Decision |
|---|---|---|
| D-UI1 | 2026-12-08 | **Layout:** left sidebar: wordmark, organization switcher, sections (Overview; Projects with the current project's Endpoints, Deliveries, API keys, Settings nested; Members; Invitations; Audit log; Usage and Billing (F.8, later); Settings), account menu at the bottom (email, Account, Sign out). Below 768 px the sidebar collapses behind a menu button into a modal drawer with a focus trap. The selected organization lives in the URL path, never in a cookie or local storage (plan F.4 H.1). |
| D-UI2 | 2026-12-08, superseded 2026-12-14 | ~~**Accent:** indigo (`#4338CA` family) for primary buttons, links and focus rings; everything else neutral greys; status colours red, amber, green and grey, always paired with text.~~ Superseded by D-UI8: indigo fails on dark (2.33:1 on the dark page, C.4). |
| D-UI3 | 2026-12-08 | **Font:** self-hosted Inter variable `woff2` (SIL OFL 1.1, the official `rsms/inter` release file unmodified per Q-D2, checksum recorded, `next/font/local`) for all text; `ui-monospace, SFMono-Regular, Menlo, Consolas, monospace` for IDs, secrets, URLs and JSON. |
| D-UI4 | 2026-12-08 | **Icons:** `lucide-react` (ISC), the exact icons listed in section D, after the AGENTS.md §4.1 admission review in F.4. Decorative icons next to text are `aria-hidden`; an icon alone has an accessible name. |
| D-UI5 | 2026-12-08 | **Timestamps:** relative in lists, with exact local time and UTC on hover and keyboard focus (`<time dateTime>`); detail pages show exact local time with the UTC offset; no hydration mismatch. |
| D-UI6 | 2026-12-08 | **Destructive actions:** a modal dialog naming the resource and the exact effect, a red button labelled with the action, Cancel focused by default, focus trapped and restored. Type-to-confirm only for account deletion (`delete my account`) and organization deactivation (the organization name). |
| D-UI7 | 2026-12-08 | **Tables:** comfortable density (about 44 px rows), `<caption>` and `<th scope>`, horizontal scroll inside the table container at narrow widths, reflow at 320 CSS px without loss. |
| D-UI8 | 2026-12-14 | **Dark-first themes** (maintainer decisions #70 and #71): dark by default for every visitor; a Dark / Light / System choice on the account page (E.20), kept in the server-read `__Host-hr_theme` cookie and rendered as `<html data-theme>` on first paint, without a script; System follows `prefers-color-scheme` in CSS. Palette: direction B's colour tokens (cyan accent, warm neutrals, status colours; PROPOSED pending MW-Q06, decision #102), both themes WCAG 2.2 AA (C.3). Status is never colour alone: every state badge has a glyph shape and a text label (D.7). Typefaces unchanged. The cookie, the Appearance section and the glyph set are the lead's recommendations, PROPOSED (decisions #103 and #104). |

**What this document does not change.** No new route, BFF endpoint, Server Action contract, console API call shape or configuration variable; no change to any decision of FRONTEND_PLAN §3 or to `docs/openapi.yaml`. Components keep the names the plan gives them (`OrganizationSwitcher`, `MemberTable`, `RoleSelect`, `InvitationForm`, `KeysetPager`, `OffsetPager`, `OneTimeSecret`, `RevokeButton`, `DeliveryFilters`, `AttemptTimeline`, `CycleList`, `ReplayForm`, `JsonText`, `DangerZone`, `TypedConfirmation`, `AuditTable`, `IdleWarning`). Create forms that the plan places on list pages (invitations, API keys, endpoints) stay on those pages; only project creation has its own route.

**Interpretations (not plan changes).**
- "Usage and Billing (F.8, shown as later)": their sidebar positions are reserved in this document; F.4–F.7 render no link for them (no dead links, no "coming soon" items).
- Project routes (`/projects/[projectId]/…`) carry no organization segment (plan §6). The shell takes the organization from the project's `organizationId` (`GET /v1/console/projects/{id}`), so the organization is still never read from a cookie or browser storage.
- Role-dependent controls are not rendered for roles that lack the permission (plan F.4 H.1); the backend's 403 is still handled.

**Conflicts found with the plan** (each was an open question of section I, decided by the maintainer on 2026-12-08; the plan itself is not edited here, and F.4 records the plan-side wording where a decision changes it):
1. ADR-038 (F.1) states "Runtime dependencies are limited to Next.js, React, `openid-client`, `zod` and `server-only`"; D-UI4 adds `lucide-react`, which needs a dated ADR-038 amendment and an admission record in F.4 (Q-D1).
2. D-UI3 asks for a Latin subset "from the official release"; to the author's knowledge the Inter 4.x release ships only the full `InterVariable.woff2` (no unicode-range subsets), so a subset would be a derived file with its own checksum (Q-D2; VERIFY AT IMPLEMENTATION).
3. FRONTEND_PLAN §5.2 describes `lib/format.ts` as "dates in the user's locale"; this document fixes English (en-GB) patterns rendered in the user's time zone (section F.4) (Q-D3).
4. F.4 H.1 sends unverified users to `/verify-email` "for every dashboard route", but A.7 allows an unverified user to delete the account (`DELETE /v1/console/me` is `@AllowUnverifiedEmail`), so `/account` would be unreachable for them (Q-D4).
5. D-UI7 / the brief ask for keyset "Next/Previous"; the API returns only `nextCursor` and the plan's `KeysetPager` is a next-page link (Q-D5).
6. The deliveries endpoint filter and the audit-log project filter need choice lists (`GET …/endpoints`, `GET …/projects`) that §6 does not list for those routes (Q-D6).
7. F.6 H.2 asks for "a fixed legend from the OpenAPI enums" of attempt error codes, but `errorCode` and `lastErrorCode` are free strings (`maxLength: 80`) in `docs/openapi.yaml`; the legend of section F comes from the backend constants (Q-D7).

---

## B. Screen map

Every route of FRONTEND_PLAN §6 for F.2–F.7, with its step, the role it needs (AUTH_PLAN §6.2; "all" = owner, admin, developer, viewer) and how a user reaches it. F.8 routes are listed as later.

```
/                                F.2  session or none  redirect: /organizations, else /auth/login
├─ signed-out                    F.2  public           after Sign out; Keycloak post-logout redirect
├─ verify-email                  F.4  session, unverified  automatic when emailVerified is false
├─ onboarding                    F.4  session          automatic with no membership;
│                                                      Switcher > Create organization
├─ invitations/accept#token=…    F.4  public, then session  the link the inviter sends
├─ account                       F.7  session          Account menu > Account
├─ organizations                 F.4  session          wordmark; Switcher > All organizations
│  └─ [organizationId]           F.4  all              Switcher > <organization>; Sidebar > Overview
│     │                          F.5  (projects panel)
│     ├─ settings                F.4  owner, admin     Sidebar > Settings
│     │                          F.7  danger zone: owner
│     ├─ members                 F.4  all; manage: owner, admin (rank rule); leave: any member
│     │                                                Sidebar > Members
│     ├─ invitations             F.4  owner, admin     Sidebar > Invitations
│     ├─ audit                   F.7  owner, admin     Sidebar > Audit log
│     ├─ projects/new            F.5  owner, admin     Overview > New project
│     ├─ usage                   F.8  later (all)      Sidebar > Usage
│     └─ billing, billing/statements[/[statementId]]
│                                F.8  later (owner, admin; manage: owner)   Sidebar > Billing
└─ projects/[projectId]          F.5  all              Overview > project row; Sidebar > <project>
   │                             F.6  (endpoints panel, recent dead letters)
   ├─ settings                   F.5  owner, admin     Sidebar > <project> > Settings
   ├─ api-keys                   F.5  all; create, revoke: owner, admin, developer
   │                                                   Sidebar > <project> > API keys
   ├─ endpoints                  F.6  all; create: owner, admin, developer
   │  │                                                Sidebar > <project> > Endpoints
   │  └─ [endpointId]            F.6  all; change: owner, admin, developer   Endpoints > row
   ├─ deliveries                 F.6  all              Sidebar > <project> > Deliveries;
   │  │                                                Overview > View all dead letters
   │  └─ [deliveryId]            F.6  all; replay: owner, admin, developer   Deliveries > row
   └─ events/[eventId]           F.6  all              Delivery detail > Event
```

Shared states, not routes: `not-found.tsx` (404 and unknown routes), the 403 error component ("You do not have permission"), `error.tsx` (unexpected error with the request ID only), the loop-breaker page of F.2 H.9, the `IdleWarning` dialog (F.9).

---

## C. Design tokens and contrast

### C.1 `tokens.css`

Exactly as it is in `frontend/src/styles/tokens.css` (`frontend/test/tokens.test.ts` compares the two byte for byte). **Dark-first since 2026-12-14** (maintainer decisions #70 and #71, recorded as D-F16 in FRONTEND_PLAN §1.3; this supersedes "light theme only"). Custom properties cannot be used inside `@media` conditions, so the breakpoints are reference values and media queries repeat the literal `em` values (section H).

**Themes.** Three values of `<html data-theme>`, rendered by the root layout from the `__Host-hr_theme` cookie (ADR-037, amendment of 2026-12-14):
- `dark`: the default for every visitor, and for a missing or invalid cookie. The dark roles are on `:root` itself, so a document without `data-theme` (Next.js's `global-error.tsx`, which replaces the root layout) is dark too.
- `light`: the light roles under `:root[data-theme='light']`.
- `system`: dark, or the light roles under `@media (prefers-color-scheme: light)`; the device's preference is followed in CSS only, with no script. The light block is repeated there verbatim, and a test proves the two blocks are identical.

Each theme sets `color-scheme`, so the browser draws native controls, scrollbars, the date picker and select lists in the same theme. The pages that route handlers render themselves (the sign-in errors, the loop breaker) carry no stylesheet and keep the browser's default light rendering in every theme: with a `color-scheme` meta element, Chromium's dark defaults failed axe's link contrast check there (e2e run of 2026-12-14), and these pages are rare error states.

**Palette.** The colour primitives and the semantic roles come from direction B, "Datasheet", of the marketing design system (`docs/marketing/creative-directions.md` §3.2, §3.3 and §3.6 on the marketing branch; approval of direction B, MW-Q06, is still open). The dashboard adopts B's colour tokens now (PROPOSED, pending decision #102); every ratio below was recomputed here rather than copied. Colour values exist only in this file: components use the roles, never a primitive or a literal (a test scans every stylesheet and component), so re-tuning the palette changes this file and the numbers of C.3, nothing else. The indigo accent is retired: `indigo-700` is 2.33:1 on the dark page (C.4). Two choices differ from B's tables, because the dashboard keeps its existing role names (no component stylesheet changed):
- `color-surface-sunken` is `neutral-850` on dark, B's `surface.hover`, not B's `neutral-1000`. In the dashboard this role is also the hover fill of ghost and secondary buttons, sidebar items and the switcher, and the fill of loading skeletons; at `neutral-1000` those are 1.05:1 against the page, so hover and loading would be invisible. Code, JSON and secret values therefore sit on a slightly lighter plate on dark.
- Dialogs and popovers (ConfirmDialog, IdleWarning, the organization switcher and account menu lists) use the one new role, `color-surface-overlay`: `neutral-900` on dark, raised above the page as B's elevation rule asks (B's own overlay step, `neutral-850`, equals the dashboard's hover fill, so a hovered item in a popover would vanish), and the page colour on light. Over the page the overlay is raised (1.07:1); over the sidebar, which is also `neutral-900`, a wide screen's switcher and account menu are set apart only by their `color-border-subtle` border, the ring and the shadow (C.4). Their edge on dark is the 1 px `neutral-700` ring of `shadow-popover` and `shadow-dialog` (B: `neutral-800`, 1.44:1 against the dimmed page; `neutral-700`, 2.06:1). The other component stylesheets are unchanged.

B's typefaces (Atkinson Hyperlegible Next, JetBrains Mono) and its chart colours are not adopted: Inter and the system monospace stay (a font change needs its own admission with `OFL.txt` and upstream checksums), and the dashboard has no charts.

**Roles.** Token names without `--hr-`; the values are primitives of the first block.

| Role | Use | Dark | Light |
|---|---|---|---|
| `color-page` | — | `neutral-950` | `neutral-25` |
| `color-surface-subtle` | sidebar, table header, hovered row | `neutral-900` | `neutral-50` |
| `color-surface-sunken` | code, JSON, skeleton, button and item hover | `neutral-850` | `neutral-100` |
| `color-surface-overlay` | dialogs and popovers; raised above the page on dark, the page colour on light | `neutral-900` | `neutral-25` |
| `color-text` | — | `neutral-50` | `neutral-950` |
| `color-text-secondary` | hints, captions, metadata | `neutral-300` | `neutral-600` |
| `color-text-nav` | — | `neutral-200` | `neutral-700` |
| `color-link` | — | `cyan-300` | `cyan-700` |
| `color-link-hover` | — | `cyan-200` | `cyan-800` |
| `color-error-text` | — | `red-300` | `red-700` |
| `color-border-subtle` | decorative dividers only | `neutral-800` | `neutral-200` |
| `color-border-control` | inputs, selects, secondary buttons | `neutral-500` | `neutral-500` |
| `color-border-invalid` | — | `red-400` | `red-700` |
| `color-accent` | primary fill, skip link, accent icons | `cyan-400` | `cyan-700` |
| `color-accent-hover` | — | `cyan-300` | `cyan-800` |
| `color-on-accent` | — | `neutral-1000` | `neutral-25` |
| `color-danger` | — | `red-400` | `red-700` |
| `color-danger-hover` | — | `red-300` | `red-800` |
| `color-on-danger` | — | `neutral-1000` | `neutral-25` |
| `color-disabled-bg` | — | `neutral-850` | `neutral-100` |
| `color-disabled-text` | — | `neutral-300` | `neutral-600` |
| `color-disabled-border` | — | `neutral-700` | `neutral-300` |
| `color-nav-current-bg` | — | `cyan-950` | `cyan-50` |
| `color-nav-current-text` | — | `cyan-100` | `cyan-800` |
| `color-nav-current-bar` | — | `cyan-300` | `cyan-700` |
| `color-tooltip-bg` | inverted in both themes | `neutral-50` | `neutral-950` |
| `color-tooltip-text` | — | `neutral-950` | `neutral-25` |
| `color-backdrop` | — | `rgb(0 0 0 / 0.6)` | `rgb(21 20 18 / 0.45)` |
| `status-success-bg` | — | `green-950` | `green-50` |
| `status-success-text` | — | `green-300` | `green-800` |
| `status-success-border` | — | `green-400` | `green-700` |
| `status-success-banner-bg` | — | `green-950` | `green-50` |
| `status-warning-bg` | — | `amber-950` | `amber-100` |
| `status-warning-text` | — | `amber-300` | `amber-800` |
| `status-warning-border` | — | `amber-400` | `amber-700` |
| `status-warning-banner-bg` | — | `amber-950` | `amber-50` |
| `status-danger-bg` | — | `red-950` | `red-100` |
| `status-danger-text` | — | `red-300` | `red-800` |
| `status-danger-border` | — | `red-400` | `red-700` |
| `status-danger-banner-bg` | — | `red-950` | `red-50` |
| `status-info-bg` | — | `cyan-950` | `cyan-50` |
| `status-info-text` | — | `cyan-200` | `cyan-800` |
| `status-info-border` | — | `cyan-400` | `cyan-700` |
| `status-info-banner-bg` | — | `cyan-950` | `cyan-50` |
| `status-neutral-bg` | — | `neutral-850` | `neutral-100` |
| `status-neutral-text` | — | `neutral-200` | `neutral-700` |
| `status-neutral-border` | — | `neutral-500` | `neutral-500` |
| `status-neutral-banner-bg` | — | `neutral-850` | `neutral-100` |
| `banner-link` | links inside any banner | `cyan-200` | `cyan-800` |
| `focus-ring-color` | — | `cyan-300` | `cyan-700` |
| `shadow-popover` | — | `0 4px 16px rgb(0 0 0 / 0.5), 0 0 0 1px var(--hr-neutral-700)` | `0 4px 12px rgb(21 20 18 / 0.12)` |
| `shadow-dialog` | — | `0 12px 32px rgb(0 0 0 / 0.6), 0 0 0 1px var(--hr-neutral-700)` | `0 8px 24px rgb(21 20 18 / 0.18)` |

```css
/* HookRelay dashboard design tokens. Source: docs/design/dashboard.md, section C.
   Dark-first (maintainer decisions #70 and #71, 2026-12-14): dark is the default for every visitor
   and for a document without a valid data-theme; the root layout renders <html data-theme> from
   the theme cookie, so the first paint has the chosen theme without any script. System follows
   prefers-color-scheme here, in CSS only. Colour values live in this file only: components use the
   semantic roles, never a primitive. The contrast of every pair is in section C.3, computed from this
   file by frontend/test/tokens.test.ts; do not add a pair without measuring it. */
:root {
  /* Colour primitives: direction B "Datasheet" (marketing creative directions, 3.2), theme-independent */
  /* Neutral scale (warm carbon to paper) */
  --hr-neutral-25: #fbfaf6;
  --hr-neutral-50: #f4f2ec;
  --hr-neutral-100: #eae7df;
  --hr-neutral-200: #d9d5cb;
  --hr-neutral-300: #bdb8ac;
  --hr-neutral-400: #a19b8f;
  --hr-neutral-500: #7f7a6f;
  --hr-neutral-600: #625e55;
  --hr-neutral-700: #47443d;
  --hr-neutral-800: #2e2c28;
  --hr-neutral-850: #24231f;
  --hr-neutral-900: #1c1b18;
  --hr-neutral-950: #151412;
  --hr-neutral-1000: #0e0d0c;

  /* Accent scale (cyan, hue about 205 degrees) */
  --hr-cyan-50: #eaf6fe;
  --hr-cyan-100: #cfebfd;
  --hr-cyan-200: #a6d9fa;
  --hr-cyan-300: #78c3f2;
  --hr-cyan-400: #4aa8e6;
  --hr-cyan-500: #258bcb;
  --hr-cyan-600: #136fa8;
  --hr-cyan-700: #0c5a8a;
  --hr-cyan-800: #0a466c;
  --hr-cyan-900: #08334f;
  --hr-cyan-950: #061f31;

  /* Status scales: green (success) */
  --hr-green-50: #e7f6ee;
  --hr-green-300: #6fd4a6;
  --hr-green-400: #3bb984;
  --hr-green-700: #0e7049;
  --hr-green-800: #0a573a;
  --hr-green-950: #0a2219;

  /* amber (warning) */
  --hr-amber-50: #fff5e5;
  --hr-amber-100: #ffe9c2;
  --hr-amber-300: #ffc46b;
  --hr-amber-400: #f2a43a;
  --hr-amber-700: #a35c00;
  --hr-amber-800: #7f4700;
  --hr-amber-950: #2a1b07;

  /* red (danger) */
  --hr-red-50: #fdeeeb;
  --hr-red-100: #fbdad4;
  --hr-red-300: #ff9f8e;
  --hr-red-400: #f2725c;
  --hr-red-700: #a62f1f;
  --hr-red-800: #84241a;
  --hr-red-950: #2c110d;

  /* Borders and focus ring widths (the colours are per theme, below) */
  --hr-border-width: 1px;
  --hr-border-width-strong: 2px;                  /* invalid fields, current nav bar */
  --hr-focus-ring-width: 2px;
  --hr-focus-ring-offset: 2px;

  /* Type */
  --hr-font-sans: var(--hr-font-inter, system-ui), system-ui, -apple-system, "Segoe UI", Roboto,
    "Helvetica Neue", Arial, sans-serif;
  --hr-font-mono: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  --hr-font-size-xs: 0.8125rem;   /* 13 px: badges, table captions' secondary line */
  --hr-line-height-xs: 1.125rem;
  --hr-font-size-sm: 0.875rem;    /* 14 px: tables, hints, secondary text */
  --hr-line-height-sm: 1.25rem;
  --hr-font-size-md: 1rem;        /* 16 px: body, inputs, buttons */
  --hr-line-height-md: 1.5rem;
  --hr-font-size-lg: 1.125rem;    /* 18 px: h3 */
  --hr-line-height-lg: 1.75rem;
  --hr-font-size-xl: 1.25rem;     /* 20 px: h2 */
  --hr-line-height-xl: 1.75rem;
  --hr-font-size-2xl: 1.5rem;     /* 24 px: h1 */
  --hr-line-height-2xl: 2rem;
  --hr-font-weight-regular: 400;
  --hr-font-weight-medium: 500;   /* buttons, nav items, table headers */
  --hr-font-weight-semibold: 600; /* headings, wordmark, current nav item */

  /* Spacing (4 px base) */
  --hr-space-0: 0;
  --hr-space-1: 0.25rem;  /* 4 */
  --hr-space-2: 0.5rem;   /* 8 */
  --hr-space-3: 0.75rem;  /* 12 */
  --hr-space-4: 1rem;     /* 16 */
  --hr-space-5: 1.25rem;  /* 20 */
  --hr-space-6: 1.5rem;   /* 24 */
  --hr-space-8: 2rem;     /* 32 */
  --hr-space-10: 2.5rem;  /* 40 */
  --hr-space-12: 3rem;    /* 48 */
  --hr-space-16: 4rem;    /* 64 */

  /* Radii */
  --hr-radius-sm: 0.25rem;   /* inputs, buttons, code */
  --hr-radius-md: 0.375rem;  /* panels, banners, table container */
  --hr-radius-lg: 0.5rem;    /* dialogs, drawer edge */
  --hr-radius-full: 9999px;  /* badges */

  /* Z-index layers (dialogs and the drawer use the native top layer and need none) */
  --hr-z-base: 0;
  --hr-z-sticky: 10;     /* sticky table header inside its scroll container */
  --hr-z-sidebar: 20;
  --hr-z-popover: 30;    /* organization switcher and account menu lists, tooltips */
  --hr-z-skip-link: 40;

  /* Sizes */
  --hr-sidebar-width: 15rem;        /* 240 px */
  --hr-content-max-width: 72rem;    /* 1152 px */
  --hr-control-height: 2.5rem;      /* 40 px: inputs, buttons */
  --hr-control-height-compact: 2.25rem; /* 36 px: row buttons, icon-only buttons */
  --hr-table-row-min-height: 2.75rem;   /* 44 px */
  --hr-measure: 40rem;              /* longest line of running text */

  /* Breakpoints: reference values; media queries use the literals (section H) */
  --hr-breakpoint-md: 48em;   /* 768 px: below it the sidebar becomes a drawer */
  --hr-breakpoint-lg: 64em;   /* 1024 px: two-column detail layouts */
  --hr-breakpoint-xl: 80em;   /* 1280 px */

  /* Motion: none unless the user allows it; colour and opacity only, never movement */
  --hr-duration-fast: 0ms;
  --hr-easing: ease-out;
}

/* Dark: the default, also for data-theme="system" while the device does not prefer light */
:root,
:root[data-theme='dark'] {
  color-scheme: dark;

  /* Surfaces and text */
  --hr-color-page: var(--hr-neutral-950);
  --hr-color-surface-subtle: var(--hr-neutral-900); /* sidebar, table header, hovered row */
  --hr-color-surface-sunken: var(--hr-neutral-850); /* code, JSON, skeleton, button and item hover; a lighter plate on dark */
  --hr-color-surface-overlay: var(--hr-neutral-900); /* dialogs and popovers; raised above the page on dark */
  --hr-color-text: var(--hr-neutral-50);
  --hr-color-text-secondary: var(--hr-neutral-300); /* hints, captions, metadata */
  --hr-color-text-nav: var(--hr-neutral-200);
  --hr-color-link: var(--hr-cyan-300);
  --hr-color-link-hover: var(--hr-cyan-200);
  --hr-color-error-text: var(--hr-red-300);

  /* neutral-500 is never a text colour; nor is a darker step on dark or a lighter one on light (C.4) */

  /* Borders */
  --hr-color-border-subtle: var(--hr-neutral-800); /* decorative dividers only */
  --hr-color-border-control: var(--hr-neutral-500); /* inputs, selects, secondary buttons */
  --hr-color-border-invalid: var(--hr-red-400);

  /* Actions */
  --hr-color-accent: var(--hr-cyan-400); /* primary fill, skip link, accent icons */
  --hr-color-accent-hover: var(--hr-cyan-300);
  --hr-color-on-accent: var(--hr-neutral-1000);
  --hr-color-danger: var(--hr-red-400);
  --hr-color-danger-hover: var(--hr-red-300);
  --hr-color-on-danger: var(--hr-neutral-1000);
  --hr-color-disabled-bg: var(--hr-neutral-850);
  --hr-color-disabled-text: var(--hr-neutral-300);
  --hr-color-disabled-border: var(--hr-neutral-700);
  --hr-color-nav-current-bg: var(--hr-cyan-950);
  --hr-color-nav-current-text: var(--hr-cyan-100);
  --hr-color-nav-current-bar: var(--hr-cyan-300);
  --hr-color-tooltip-bg: var(--hr-neutral-50); /* inverted in both themes */
  --hr-color-tooltip-text: var(--hr-neutral-950);
  --hr-color-backdrop: rgb(0 0 0 / 0.6);

  /* Status sets: background, text, border (badges), banner background */
  --hr-status-success-bg: var(--hr-green-950);
  --hr-status-success-text: var(--hr-green-300);
  --hr-status-success-border: var(--hr-green-400);
  --hr-status-success-banner-bg: var(--hr-green-950);
  --hr-status-warning-bg: var(--hr-amber-950);
  --hr-status-warning-text: var(--hr-amber-300);
  --hr-status-warning-border: var(--hr-amber-400);
  --hr-status-warning-banner-bg: var(--hr-amber-950);
  --hr-status-danger-bg: var(--hr-red-950);
  --hr-status-danger-text: var(--hr-red-300);
  --hr-status-danger-border: var(--hr-red-400);
  --hr-status-danger-banner-bg: var(--hr-red-950);
  --hr-status-info-bg: var(--hr-cyan-950);
  --hr-status-info-text: var(--hr-cyan-200);
  --hr-status-info-border: var(--hr-cyan-400);
  --hr-status-info-banner-bg: var(--hr-cyan-950);
  --hr-status-neutral-bg: var(--hr-neutral-850);
  --hr-status-neutral-text: var(--hr-neutral-200);
  --hr-status-neutral-border: var(--hr-neutral-500);
  --hr-status-neutral-banner-bg: var(--hr-neutral-850);
  --hr-banner-link: var(--hr-cyan-200); /* links inside any banner */

  /* Focus ring: always offset, never drawn directly on a filled control (C.4) */
  --hr-focus-ring-color: var(--hr-cyan-300);

  /* Shadows (only floating layers have one; the 1 px ring is their edge on dark) */
  --hr-shadow-popover: 0 4px 16px rgb(0 0 0 / 0.5), 0 0 0 1px var(--hr-neutral-700);
  --hr-shadow-dialog: 0 12px 32px rgb(0 0 0 / 0.6), 0 0 0 1px var(--hr-neutral-700);
}

/* Light, chosen */
:root[data-theme='light'] {
  color-scheme: light;

  /* Surfaces and text */
  --hr-color-page: var(--hr-neutral-25);
  --hr-color-surface-subtle: var(--hr-neutral-50); /* sidebar, table header, hovered row */
  --hr-color-surface-sunken: var(--hr-neutral-100); /* code, JSON, skeleton, button and item hover */
  --hr-color-surface-overlay: var(--hr-neutral-25); /* dialogs and popovers; the page colour on light */
  --hr-color-text: var(--hr-neutral-950);
  --hr-color-text-secondary: var(--hr-neutral-600); /* hints, captions, metadata */
  --hr-color-text-nav: var(--hr-neutral-700);
  --hr-color-link: var(--hr-cyan-700);
  --hr-color-link-hover: var(--hr-cyan-800);
  --hr-color-error-text: var(--hr-red-700);

  /* neutral-500 is never a text colour; nor is a darker step on dark or a lighter one on light (C.4) */

  /* Borders */
  --hr-color-border-subtle: var(--hr-neutral-200); /* decorative dividers only */
  --hr-color-border-control: var(--hr-neutral-500); /* inputs, selects, secondary buttons */
  --hr-color-border-invalid: var(--hr-red-700);

  /* Actions */
  --hr-color-accent: var(--hr-cyan-700); /* primary fill, skip link, accent icons */
  --hr-color-accent-hover: var(--hr-cyan-800);
  --hr-color-on-accent: var(--hr-neutral-25);
  --hr-color-danger: var(--hr-red-700);
  --hr-color-danger-hover: var(--hr-red-800);
  --hr-color-on-danger: var(--hr-neutral-25);
  --hr-color-disabled-bg: var(--hr-neutral-100);
  --hr-color-disabled-text: var(--hr-neutral-600);
  --hr-color-disabled-border: var(--hr-neutral-300);
  --hr-color-nav-current-bg: var(--hr-cyan-50);
  --hr-color-nav-current-text: var(--hr-cyan-800);
  --hr-color-nav-current-bar: var(--hr-cyan-700);
  --hr-color-tooltip-bg: var(--hr-neutral-950); /* inverted in both themes */
  --hr-color-tooltip-text: var(--hr-neutral-25);
  --hr-color-backdrop: rgb(21 20 18 / 0.45);

  /* Status sets: background, text, border (badges), banner background */
  --hr-status-success-bg: var(--hr-green-50);
  --hr-status-success-text: var(--hr-green-800);
  --hr-status-success-border: var(--hr-green-700);
  --hr-status-success-banner-bg: var(--hr-green-50);
  --hr-status-warning-bg: var(--hr-amber-100);
  --hr-status-warning-text: var(--hr-amber-800);
  --hr-status-warning-border: var(--hr-amber-700);
  --hr-status-warning-banner-bg: var(--hr-amber-50);
  --hr-status-danger-bg: var(--hr-red-100);
  --hr-status-danger-text: var(--hr-red-800);
  --hr-status-danger-border: var(--hr-red-700);
  --hr-status-danger-banner-bg: var(--hr-red-50);
  --hr-status-info-bg: var(--hr-cyan-50);
  --hr-status-info-text: var(--hr-cyan-800);
  --hr-status-info-border: var(--hr-cyan-700);
  --hr-status-info-banner-bg: var(--hr-cyan-50);
  --hr-status-neutral-bg: var(--hr-neutral-100);
  --hr-status-neutral-text: var(--hr-neutral-700);
  --hr-status-neutral-border: var(--hr-neutral-500);
  --hr-status-neutral-banner-bg: var(--hr-neutral-100);
  --hr-banner-link: var(--hr-cyan-800); /* links inside any banner */

  /* Focus ring: always offset, never drawn directly on a filled control (C.4) */
  --hr-focus-ring-color: var(--hr-cyan-700);

  /* Shadows (only floating layers have one) */
  --hr-shadow-popover: 0 4px 12px rgb(21 20 18 / 0.12);
  --hr-shadow-dialog: 0 8px 24px rgb(21 20 18 / 0.18);
}

/* System on a device that prefers light: exactly the light block above (tokens.test.ts checks it) */
@media (prefers-color-scheme: light) {
  :root[data-theme='system'] {
    color-scheme: light;

    /* Surfaces and text */
    --hr-color-page: var(--hr-neutral-25);
    --hr-color-surface-subtle: var(--hr-neutral-50); /* sidebar, table header, hovered row */
    --hr-color-surface-sunken: var(--hr-neutral-100); /* code, JSON, skeleton, button and item hover */
    --hr-color-surface-overlay: var(--hr-neutral-25); /* dialogs and popovers; the page colour on light */
    --hr-color-text: var(--hr-neutral-950);
    --hr-color-text-secondary: var(--hr-neutral-600); /* hints, captions, metadata */
    --hr-color-text-nav: var(--hr-neutral-700);
    --hr-color-link: var(--hr-cyan-700);
    --hr-color-link-hover: var(--hr-cyan-800);
    --hr-color-error-text: var(--hr-red-700);

    /* neutral-500 is never a text colour; nor is a darker step on dark or a lighter one on light (C.4) */

    /* Borders */
    --hr-color-border-subtle: var(--hr-neutral-200); /* decorative dividers only */
    --hr-color-border-control: var(--hr-neutral-500); /* inputs, selects, secondary buttons */
    --hr-color-border-invalid: var(--hr-red-700);

    /* Actions */
    --hr-color-accent: var(--hr-cyan-700); /* primary fill, skip link, accent icons */
    --hr-color-accent-hover: var(--hr-cyan-800);
    --hr-color-on-accent: var(--hr-neutral-25);
    --hr-color-danger: var(--hr-red-700);
    --hr-color-danger-hover: var(--hr-red-800);
    --hr-color-on-danger: var(--hr-neutral-25);
    --hr-color-disabled-bg: var(--hr-neutral-100);
    --hr-color-disabled-text: var(--hr-neutral-600);
    --hr-color-disabled-border: var(--hr-neutral-300);
    --hr-color-nav-current-bg: var(--hr-cyan-50);
    --hr-color-nav-current-text: var(--hr-cyan-800);
    --hr-color-nav-current-bar: var(--hr-cyan-700);
    --hr-color-tooltip-bg: var(--hr-neutral-950); /* inverted in both themes */
    --hr-color-tooltip-text: var(--hr-neutral-25);
    --hr-color-backdrop: rgb(21 20 18 / 0.45);

    /* Status sets: background, text, border (badges), banner background */
    --hr-status-success-bg: var(--hr-green-50);
    --hr-status-success-text: var(--hr-green-800);
    --hr-status-success-border: var(--hr-green-700);
    --hr-status-success-banner-bg: var(--hr-green-50);
    --hr-status-warning-bg: var(--hr-amber-100);
    --hr-status-warning-text: var(--hr-amber-800);
    --hr-status-warning-border: var(--hr-amber-700);
    --hr-status-warning-banner-bg: var(--hr-amber-50);
    --hr-status-danger-bg: var(--hr-red-100);
    --hr-status-danger-text: var(--hr-red-800);
    --hr-status-danger-border: var(--hr-red-700);
    --hr-status-danger-banner-bg: var(--hr-red-50);
    --hr-status-info-bg: var(--hr-cyan-50);
    --hr-status-info-text: var(--hr-cyan-800);
    --hr-status-info-border: var(--hr-cyan-700);
    --hr-status-info-banner-bg: var(--hr-cyan-50);
    --hr-status-neutral-bg: var(--hr-neutral-100);
    --hr-status-neutral-text: var(--hr-neutral-700);
    --hr-status-neutral-border: var(--hr-neutral-500);
    --hr-status-neutral-banner-bg: var(--hr-neutral-100);
    --hr-banner-link: var(--hr-cyan-800); /* links inside any banner */

    /* Focus ring: always offset, never drawn directly on a filled control (C.4) */
    --hr-focus-ring-color: var(--hr-cyan-700);

    /* Shadows (only floating layers have one) */
    --hr-shadow-popover: 0 4px 12px rgb(21 20 18 / 0.12);
    --hr-shadow-dialog: 0 8px 24px rgb(21 20 18 / 0.18);
  }
}

@media (prefers-reduced-motion: no-preference) {
  :root {
    --hr-duration-fast: 120ms;
  }
}
```

### C.2 Type and layout rules

| Element | Size / line height | Weight | Notes |
|---|---|---|---|
| Wordmark "HookRelay" | `lg` | semibold | text only, a link to `/organizations`; never an image |
| `h1` (one per page) | `2xl` | semibold | in `PageHeader` |
| `h2` | `xl` | semibold | page sections, visible table captions |
| `h3` | `lg` | semibold | sub-sections (danger zone, dialog titles) |
| Body, inputs, buttons | `md` | regular; buttons medium | |
| Tables, hints, metadata | `sm` | regular; headers medium | numeric columns `font-variant-numeric: tabular-nums` |
| Badges | `xs` | medium | always text, with a glyph for every state (D.7) |
| IDs, secrets, URLs, JSON, event types, error codes | `sm` in `--hr-font-mono` | regular | `overflow-wrap: anywhere` on detail pages |

No italic anywhere (only the upright Inter file is shipped). Running text is limited to `--hr-measure`. Minimum target size: 24 × 24 CSS px (WCAG 2.5.8); controls are 36 or 40 px high, table rows 44 px.

### C.3 Contrast ratios (computed)

Computed on 2026-12-14 from `tokens.css` with the method of C.5 (WCAG 2.x relative luminance in sRGB), for both themes; `frontend/test/tokens.test.ts` recomputes every row from the token file, compares it with this table (to 0.006) and fails below the requirement. Requirements (WCAG 2.2 AA): text 4.5:1 (every text pair meets 4.5:1, so the large-text allowance of 3:1 is never relied on); non-text UI components, focus rings, control borders and status glyphs 3:1 against adjacent colours (WCAG 1.4.11). Columns name roles without `--hr-`; C.1 maps each role to its primitive per theme. System uses the dark column, or the light column on a device that prefers light. A test also requires every colour role to appear in a row, except the two exempt roles of C.4.

| # | Kind | Use | Foreground | Background | Dark | Light | Required |
|---|---|---|---|---|---|---|---|
| 1 | text | Body text on page | `color-text` | `color-page` | 16.45:1 | 17.63:1 | 4.5:1 |
| 2 | text | Body text on subtle surface (sidebar, table header, hovered row) | `color-text` | `color-surface-subtle` | 15.38:1 | 16.45:1 | 4.5:1 |
| 3 | text | Body text on sunken surface (code, JSON, ghost, secondary and menu-item hover) | `color-text` | `color-surface-sunken` | 14.05:1 | 14.90:1 | 4.5:1 |
| 4 | text | Body text on the overlay (dialogs, popovers) | `color-text` | `color-surface-overlay` | 15.38:1 | 17.63:1 | 4.5:1 |
| 5 | text | Secondary text on page | `color-text-secondary` | `color-page` | 9.31:1 | 6.18:1 | 4.5:1 |
| 6 | text | Secondary text on subtle surface | `color-text-secondary` | `color-surface-subtle` | 8.71:1 | 5.77:1 | 4.5:1 |
| 7 | text | Secondary text on sunken surface (switcher hover) | `color-text-secondary` | `color-surface-sunken` | 7.95:1 | 5.23:1 | 4.5:1 |
| 8 | text | Secondary text on the overlay (dialog effect text, switcher roles) | `color-text-secondary` | `color-surface-overlay` | 8.71:1 | 6.18:1 | 4.5:1 |
| 9 | text | Link on page | `color-link` | `color-page` | 9.54:1 | 7.07:1 | 4.5:1 |
| 10 | text | Link on subtle surface (hovered table row) | `color-link` | `color-surface-subtle` | 8.93:1 | 6.59:1 | 4.5:1 |
| 11 | text | Link on sunken surface | `color-link` | `color-surface-sunken` | 8.15:1 | 5.97:1 | 4.5:1 |
| 12 | text | Link hover on page | `color-link-hover` | `color-page` | 12.21:1 | 9.55:1 | 4.5:1 |
| 13 | text | Link hover on subtle surface | `color-link-hover` | `color-surface-subtle` | 11.42:1 | 8.91:1 | 4.5:1 |
| 14 | text | Link hover on sunken surface | `color-link-hover` | `color-surface-sunken` | 10.43:1 | 8.07:1 | 4.5:1 |
| 15 | text | Link on the overlay | `color-link` | `color-surface-overlay` | 8.93:1 | 7.07:1 | 4.5:1 |
| 16 | text | Sidebar item text | `color-text-nav` | `color-surface-subtle` | 11.75:1 | 8.68:1 | 4.5:1 |
| 17 | text | Sidebar item text, hover | `color-text-nav` | `color-surface-sunken` | 10.73:1 | 7.86:1 | 4.5:1 |
| 18 | text | Current nav item text on its highlight | `color-nav-current-text` | `color-nav-current-bg` | 13.58:1 | 9.08:1 | 4.5:1 |
| 19 | text | Primary button label and skip link | `color-on-accent` | `color-accent` | 7.43:1 | 7.07:1 | 4.5:1 |
| 20 | text | Primary button label, hover | `color-on-accent` | `color-accent-hover` | 10.07:1 | 9.55:1 | 4.5:1 |
| 21 | text | Danger button label | `color-on-danger` | `color-danger` | 6.78:1 | 6.60:1 | 4.5:1 |
| 22 | text | Danger button label, hover | `color-on-danger` | `color-danger-hover` | 9.80:1 | 8.94:1 | 4.5:1 |
| 23 | text | Field error and ghost danger label on page | `color-error-text` | `color-page` | 9.29:1 | 6.60:1 | 4.5:1 |
| 24 | text | Ghost danger label (Remove, Leave) in a hovered table row | `color-error-text` | `color-surface-subtle` | 8.69:1 | 6.15:1 | 4.5:1 |
| 25 | text | Ghost danger label, hover | `color-danger-hover` | `color-surface-sunken` | 7.94:1 | 7.56:1 | 4.5:1 |
| 26 | text | Error text in a dialog | `color-error-text` | `color-surface-overlay` | 8.69:1 | 6.60:1 | 4.5:1 |
| 27 | text | Tooltip text (RelativeTime, TruncatedText) | `color-tooltip-text` | `color-tooltip-bg` | 16.45:1 | 17.63:1 | 4.5:1 |
| 28 | text | Disabled control label (exempt, informative) | `color-disabled-text` | `color-disabled-bg` | 7.95:1 | 5.23:1 | 4.5:1 |
| 29 | text | Success badge text and glyph | `status-success-text` | `status-success-bg` | 9.27:1 | 7.72:1 | 4.5:1 |
| 30 | text | Warning badge text and glyph | `status-warning-text` | `status-warning-bg` | 10.62:1 | 6.31:1 | 4.5:1 |
| 31 | text | Danger badge text and glyph | `status-danger-text` | `status-danger-bg` | 8.89:1 | 7.15:1 | 4.5:1 |
| 32 | text | Info badge text and glyph | `status-info-text` | `status-info-bg` | 11.16:1 | 9.08:1 | 4.5:1 |
| 33 | text | Neutral badge text and glyph | `status-neutral-text` | `status-neutral-bg` | 10.73:1 | 7.86:1 | 4.5:1 |
| 34 | text | Success banner text and icon | `status-success-text` | `status-success-banner-bg` | 9.27:1 | 7.72:1 | 4.5:1 |
| 35 | text | Warning banner text and icon | `status-warning-text` | `status-warning-banner-bg` | 10.62:1 | 6.94:1 | 4.5:1 |
| 36 | text | Danger banner text and icon | `status-danger-text` | `status-danger-banner-bg` | 8.89:1 | 8.28:1 | 4.5:1 |
| 37 | text | Info banner text and icon | `status-info-text` | `status-info-banner-bg` | 11.16:1 | 9.08:1 | 4.5:1 |
| 38 | text | Neutral banner text and icon (no banner uses it today) | `status-neutral-text` | `status-neutral-banner-bg` | 10.73:1 | 7.86:1 | 4.5:1 |
| 39 | text | Link inside success banner | `banner-link` | `status-success-banner-bg` | 11.09:1 | 8.94:1 | 4.5:1 |
| 40 | text | Link inside warning banner | `banner-link` | `status-warning-banner-bg` | 11.07:1 | 9.23:1 | 4.5:1 |
| 41 | text | Link inside danger banner | `banner-link` | `status-danger-banner-bg` | 11.67:1 | 8.84:1 | 4.5:1 |
| 42 | text | Link inside info banner | `banner-link` | `status-info-banner-bg` | 11.16:1 | 9.08:1 | 4.5:1 |
| 43 | text | Link inside neutral banner (no banner uses it today) | `banner-link` | `status-neutral-banner-bg` | 10.43:1 | 8.07:1 | 4.5:1 |
| 44 | text | One-time secret value: warning text on its sunken box inside the warning banner | `status-warning-text` | `color-surface-sunken` | 10.01:1 | 6.06:1 | 4.5:1 |
| 45 | non-text | Focus ring against page | `focus-ring-color` | `color-page` | 9.54:1 | 7.07:1 | 3:1 |
| 46 | non-text | Focus ring against subtle surface | `focus-ring-color` | `color-surface-subtle` | 8.93:1 | 6.59:1 | 3:1 |
| 47 | non-text | Focus ring against sunken surface | `focus-ring-color` | `color-surface-sunken` | 8.15:1 | 5.97:1 | 3:1 |
| 48 | non-text | Focus ring against the overlay | `focus-ring-color` | `color-surface-overlay` | 8.93:1 | 7.07:1 | 3:1 |
| 49 | non-text | Focus ring against current nav highlight | `focus-ring-color` | `color-nav-current-bg` | 8.72:1 | 6.72:1 | 3:1 |
| 50 | non-text | Focus ring against success banner | `focus-ring-color` | `status-success-banner-bg` | 8.67:1 | 6.61:1 | 3:1 |
| 51 | non-text | Focus ring against warning banner | `focus-ring-color` | `status-warning-banner-bg` | 8.65:1 | 6.83:1 | 3:1 |
| 52 | non-text | Focus ring against danger banner | `focus-ring-color` | `status-danger-banner-bg` | 9.12:1 | 6.54:1 | 3:1 |
| 53 | non-text | Focus ring against info banner | `focus-ring-color` | `status-info-banner-bg` | 8.72:1 | 6.72:1 | 3:1 |
| 54 | non-text | Focus ring against neutral banner (no banner uses it today) | `focus-ring-color` | `status-neutral-banner-bg` | 8.15:1 | 5.97:1 | 3:1 |
| 55 | non-text | Input, select and secondary button border on page | `color-border-control` | `color-page` | 4.31:1 | 4.09:1 | 3:1 |
| 56 | non-text | Control border on subtle surface (hovered row, sidebar switcher) | `color-border-control` | `color-surface-subtle` | 4.03:1 | 3.82:1 | 3:1 |
| 57 | non-text | Control border on its sunken hover fill | `color-border-control` | `color-surface-sunken` | 3.68:1 | 3.46:1 | 3:1 |
| 58 | non-text | Control and secondary button border on the overlay (dialog Cancel) | `color-border-control` | `color-surface-overlay` | 4.03:1 | 4.09:1 | 3:1 |
| 59 | non-text | Primary button fill against page | `color-accent` | `color-page` | 7.04:1 | 7.07:1 | 3:1 |
| 60 | non-text | Primary button fill against subtle surface | `color-accent` | `color-surface-subtle` | 6.59:1 | 6.59:1 | 3:1 |
| 61 | non-text | Primary button fill against the overlay (idle warning) | `color-accent` | `color-surface-overlay` | 6.59:1 | 7.07:1 | 3:1 |
| 62 | non-text | Primary button hover fill against page | `color-accent-hover` | `color-page` | 9.54:1 | 9.55:1 | 3:1 |
| 63 | non-text | Danger button fill against page | `color-danger` | `color-page` | 6.43:1 | 6.60:1 | 3:1 |
| 64 | non-text | Danger button fill and dialog icon against the overlay | `color-danger` | `color-surface-overlay` | 6.02:1 | 6.60:1 | 3:1 |
| 65 | non-text | Danger button hover fill against page | `color-danger-hover` | `color-page` | 9.29:1 | 8.94:1 | 3:1 |
| 66 | non-text | Invalid field border on page | `color-border-invalid` | `color-page` | 6.43:1 | 6.60:1 | 3:1 |
| 67 | non-text | Current nav item bar against sidebar | `color-nav-current-bar` | `color-surface-subtle` | 8.93:1 | 6.59:1 | 3:1 |
| 68 | non-text | Current nav item bar against its highlight | `color-nav-current-bar` | `color-nav-current-bg` | 8.72:1 | 6.72:1 | 3:1 |
| 69 | non-text | Secondary button border inside a success banner | `color-border-control` | `status-success-banner-bg` | 3.91:1 | 3.83:1 | 3:1 |
| 70 | non-text | Secondary button border inside a warning banner | `color-border-control` | `status-warning-banner-bg` | 3.91:1 | 3.96:1 | 3:1 |
| 71 | non-text | Secondary button border inside a danger banner | `color-border-control` | `status-danger-banner-bg` | 4.12:1 | 3.78:1 | 3:1 |
| 72 | non-text | Secondary button border inside a info banner | `color-border-control` | `status-info-banner-bg` | 3.94:1 | 3.89:1 | 3:1 |
| 73 | non-text | Secondary button border inside a neutral banner (no banner uses it today) | `color-border-control` | `status-neutral-banner-bg` | 3.68:1 | 3.46:1 | 3:1 |
| 74 | non-text | Status badge border, success, against its fill | `status-success-border` | `status-success-bg` | 6.74:1 | 5.48:1 | 3:1 |
| 75 | non-text | Status badge border, warning, against its fill | `status-warning-border` | `status-warning-bg` | 8.06:1 | 4.33:1 | 3:1 |
| 76 | non-text | Status badge border, danger, against its fill | `status-danger-border` | `status-danger-bg` | 6.15:1 | 5.28:1 | 3:1 |
| 77 | non-text | Status badge border, info, against its fill | `status-info-border` | `status-info-bg` | 6.44:1 | 6.72:1 | 3:1 |
| 78 | non-text | Status badge border, neutral, against its fill | `status-neutral-border` | `status-neutral-bg` | 3.68:1 | 3.46:1 | 3:1 |
| 79 | non-text | Banner left rule, success, against page | `status-success-border` | `color-page` | 7.42:1 | 5.86:1 | 3:1 |
| 80 | non-text | Banner left rule, warning, against page | `status-warning-border` | `color-page` | 8.90:1 | 4.92:1 | 3:1 |
| 81 | non-text | Banner left rule, danger, and the danger-zone border, against page | `status-danger-border` | `color-page` | 6.43:1 | 6.60:1 | 3:1 |
| 82 | non-text | Banner left rule, info, against page | `status-info-border` | `color-page` | 7.04:1 | 7.07:1 | 3:1 |
| 83 | non-text | Banner left rule, neutral, against page (no banner uses it today) | `status-neutral-border` | `color-page` | 4.31:1 | 4.09:1 | 3:1 |

Lowest ratio per category:
- **Dark:** text 6.78:1 (row 21, danger button label); focus ring 8.15:1 (row 47, focus ring against sunken surface); control borders 3.68:1 (row 57, control border on its sunken hover fill); other non-text 3.68:1 (row 78, status badge border, neutral, against its fill).
- **Light:** text 5.23:1 (row 7, secondary text on sunken surface (switcher hover)); focus ring 5.97:1 (row 47, focus ring against sunken surface); control borders 3.46:1 (row 57, control border on its sunken hover fill); other non-text 3.46:1 (row 78, status badge border, neutral, against its fill).

Status glyphs (D.7) are drawn in the badge's text colour, so rows 29 to 33 cover them as well (at least 3:1 is needed; at least 6.31:1 is measured). The native radio buttons of the theme choice (E.20) are drawn by the browser in the theme's `color-scheme`, with the checked mark in `color-accent` (rows 59 and 60).

### C.4 Combinations measured and rejected

| Pair | Ratio | Rule that follows |
|---|---|---|
| retired accent `#4338CA` (indigo-700) on the dark page `neutral-950` | 2.33:1 (2.24:1 on the former `gray-900`) | indigo is retired; the accent is cyan: `cyan-300` for links and the focus ring (9.54:1), `cyan-400` as the fill (7.04:1) on dark, `cyan-700` on light |
| `neutral-500` text on the dark page / on the light page | 4.31:1 / 4.09:1 | `neutral-500` is never a text colour, nor is a darker step on dark or a lighter one on light; it is the control border of both themes (rows 55 to 58) |
| `neutral-400` text on the light page | 2.65:1 | light secondary text is `neutral-600` |
| white label on the dark accent fill `cyan-400` | 2.61:1 | on dark, labels on accent and danger fills are `neutral-1000` (rows 19 to 22) |
| focus ring directly on the primary fill: dark `cyan-300` on `cyan-400` / light `cyan-700` on `cyan-700` | 1.35:1 / 1.00:1 | the ring is always drawn with a 2 px offset, so it sits on the page or surface colour |
| focus ring directly on the danger fill: dark `cyan-300` on `red-400` / light `cyan-700` on `red-700` | 1.48:1 / 1.07:1 | same rule |
| `color-surface-sunken` as B's `neutral-1000` against the dark page | 1.05:1 | the dark sunken role is `neutral-850` (C.1), so hover fills and loading skeletons stay visible |
| `color-border-subtle` on the page: dark `neutral-800` / light `neutral-200` | 1.32:1 / 1.40:1 | exempt, decorative only (dividers, the table container, the popover's border); never the only boundary of a control |
| a dialog against the page dimmed by `color-backdrop`: dark `neutral-900` on `#080807` (its `neutral-700` ring 2.06:1) / light `neutral-25` on `#94928F` | 1.16:1 / 2.97:1 | no requirement (a dialog is not identified by its edge: it takes focus, traps it and has a title); on dark the ring and the overlay's lift give the edge, B's `neutral-800` ring gave 1.44:1 |
| a popover against the sidebar it opens from, dark: `neutral-900` on `neutral-900` (its `neutral-800` border 1.24:1, its `neutral-700` ring 1.77:1) | 1.00:1 | no requirement; the ring and the shadow separate it, and a hovered item (`neutral-850`) stays visible on it (1.10:1, decorative) |
| `color-disabled-border` on `color-disabled-bg`: dark `neutral-700` on `neutral-850` / light `neutral-300` on `neutral-100` | 1.62:1 / 1.60:1 | exempt: disabled controls are exempt (WCAG 1.4.3, 1.4.11), and disabled is used only while pending (D.8) |
| loading skeleton `color-surface-sunken` on the page: dark / light | 1.17:1 / 1.18:1 | decorative, no information; the skeleton's status text says "Loading…" (D.18) |

The favicon (`frontend/public/favicon.ico`, 16 × 16) is a light "H" (`#F9FAFB`) on its own opaque dark tile (`#1F2937`), 14.05:1, so its glyph does not depend on the browser's chrome: the tile's edge disappears on a dark tab strip (1.10:1 against `#202124`), the glyph stays legible on dark and light chrome alike. No new image was needed.

### C.5 How the ratios were computed

```python
def lum(hex_colour):
    r, g, b = (int(hex_colour[i:i + 2], 16) / 255 for i in (1, 3, 5))
    f = lambda c: c / 12.92 if c <= 0.04045 else ((c + 0.055) / 1.055) ** 2.4
    return 0.2126 * f(r) + 0.7152 * f(g) + 0.0722 * f(b)

def ratio(a, b):
    high, low = sorted((lum(a), lum(b)), reverse=True)
    return (high + 0.05) / (low + 0.05)

print(f"{ratio('#0E0D0C', '#F2725C'):.2f}")  # 6.78, the lowest dark text pair (row 21)
print(f"{ratio('#625E55', '#EAE7DF'):.2f}")  # 5.23, the lowest light text pair (row 7)
```

`frontend/test/tokens.test.ts` implements the same formula over the token file. F.9 repeats the check in the browser with axe's `color-contrast` rule in dark, in light, and in system with an emulated light and dark preference, in Chromium and Firefox (`docs/verification/dashboard-accessibility.md`); a new token pair needs a row in C.3 first.

---

## D. Components

All components live in `frontend/src/components/<Name>/` (section H). Server Components unless marked **client**. Every icon is from `lucide-react` (names as exported by 1.89.0, the version admitted in F.4 on 2026-12-09, which renamed `TriangleAlert` and `OctagonAlert` to `TriangleExclamationPoint` and `OctagonExclamationPoint`; verified against its export list): decorative icons get `aria-hidden="true"` and sit next to visible text; an icon-only control has an accessible name.

### D.1 AppShell

- **Purpose:** the authenticated frame of every `(dashboard)` page.
- **Anatomy:** skip link "Skip to main content" (first focusable element) → `<header>` (banner) holding the `Sidebar` on wide screens or a top bar (wordmark + menu button) below 768 px → `<main id="main" tabindex="-1">` with the page. Max content width `--hr-content-max-width`, padding `space-6` (`space-4` below 768 px).
- **States:** with organization context (organization and project layouts), without (`/organizations`, `/onboarding`, `/account`, `/verify-email`: sidebar shows wordmark, switcher with "Choose an organization" and the account menu only).
- **Accessibility:** landmarks banner, navigation "Main", main; the skip link becomes visible on focus; the document title is "<Page> · <Organization> · HookRelay" so Next.js's route announcer reads a meaningful title (VERIFY AT IMPLEMENTATION the announcer in Next.js 16.5). **Tab from main while the page loads (2026-12-11):** while the page is behind its loading skeleton (D.18), main holds no control but the footer's "Third-party notices", so the Tab after the skip link went past the page to it. On a document load this lasts at least 300 ms whenever the browser paints the shell before the page arrives (React's streaming runtime reveals a Suspense boundary that completes after the first paint no sooner than 300 ms after it; the maintainer's Firefox run met it in about one load in twelve). So a plain Tab on `<main>` itself, while a skeleton (`data-loading-skeleton`) is in it and the browser's next stop would leave the page's content (the footer's link, or none), waits for the page and then focuses the page's first control, where it would have gone; the wait also ends as soon as a control of the page comes before a skeleton that remains (a nested segment still loading). A radio group counts as one stop on its checked button, close to but not exactly the browsers' order (they group by form owner and treat a disabled checked button differently); the dashboard's one radio group is the theme choice of the account page (E.20), whose buttons share one form and are never disabled; that section is rendered after the page by its layout and counts, like the footer, as leaving the page's content. The wait lasts at most 1 s (`HOLD_LIMIT_MS`; React's delay is at most 300 ms): then the first control in `<main>` is focused, which is where Chromium and Firefox would have sent the Tab (the footer's link while the skeleton stays; were there no stop in `<main>` at all, focus would stay on `<main>`, which the footer's link rules out today). Where Safari lacks `checkVisibility` (before 17.4), a control counts as rendered when it has a layout box, so a `visibility: hidden` one counts as a stop; and Safari's default Tab order skips links, which the choice of first control does not model. WebKit is not tested. A second Tab during the wait or Shift+Tab is the browser's own at once, focus moved elsewhere meanwhile stays, and with a control of the page before the skeleton nothing waits (`PendingContentFocus`, `AppShell/pending-content.ts`). **Known limit:** the binding exists once the shell has hydrated (it marks `<main>` with `data-pending-content-focus`); a Tab before that is the browser's own and can still reach the footer. The skip link itself, its target and what it announces are unchanged.
- **Icons:** `Menu` (menu button, accessible name "Open navigation"), `X` (drawer close, "Close navigation").

### D.2 Sidebar (**client** for the drawer and current-item detection)

- **Purpose:** primary navigation (D-UI1).
- **Anatomy:** wordmark; `OrganizationSwitcher`; `<nav aria-label="Main">` with a list: Overview · Projects (group label; the current project, if any, with its environment, expanded into Overview, Endpoints, Deliveries, API keys, Settings; then "All projects") · Members · Invitations · Audit log · [Usage, Billing: F.8] · Settings; account menu pinned at the bottom.
- **States:** current item (`aria-current="page"`, `nav-current-bg`, `nav-current-text`, semibold, a 2 px left bar in `nav-current-bar`: shape and weight, not colour alone); hover (`surface-sunken`); role-filtered (items the role cannot open are not rendered: Invitations, Audit log and organization Settings need owner or admin; project Settings needs owner or admin). Below 768 px: hidden; the menu button opens it in a native `<dialog>` opened with `showModal()` (the rest of the page becomes inert, so focus stays inside), left aligned, full height, width `min(20rem, 85vw)`; Escape, the close button and a backdrop click close it; focus returns to the menu button; following a link closes it.
- **Accessibility:** one list, nested list for the project; the group label "Projects" is plain text that labels its nested list (`aria-labelledby`), not a link; drawer `aria-label="Navigation"`.
- **Icons:** `LayoutDashboard` (Overview), `Folder` (Projects and the current project), `Webhook` (Endpoints), `Send` (Deliveries), `KeyRound` (API keys), `Settings` (both Settings), `Users` (Members), `MailPlus` (Invitations), `ScrollText` (Audit log), F.8: `ChartColumn` (Usage), `CreditCard` (Billing).

### D.3 OrganizationSwitcher (**client**)

- **Purpose:** show and change the organization (path segment only).
- **Anatomy:** a disclosure button (current organization name, the user's role in secondary text, chevron) controlling a list of links: each membership of `GET /v1/console/me` (`organizationName`, `role`; at most 100), then "All organizations" (`/organizations`) and "Create organization" (`/onboarding`).
- **States:** closed, open (popover layer, `shadow-popover`), no organization selected ("Choose an organization"), long names (truncate with ellipsis, full name in the list and as the link text).
- **Accessibility:** `<button aria-expanded aria-controls>`; links, not an ARIA menu (no roving focus needed); Escape closes and returns focus to the button; the current organization's link has `aria-current="true"`.
- **Icons:** `ChevronsUpDown` (button), `Check` (current organization, decorative), `Plus` (Create organization).

### D.4 Account menu (**client**)

- **Anatomy:** disclosure button with the email (`ConsoleMe.email`, else `displayName`, else "Your account") → "Account" link (`/account`) and "Sign out" (a plain `<form method="post" action="/auth/logout">` button, as today, so it works before hydration).
- **Accessibility:** as D.3. **Icons:** `CircleUser`, `ChevronUp`, `LogOut`.

### D.5 PageHeader

- **Anatomy:** breadcrumb `<nav aria-label="Breadcrumb"><ol>` (organization › project › section › item; the last item has `aria-current="page"` and is not a link) → `h1` → optional metadata line (badges, ID with copy) → at most one primary action on the right (wraps below the title under 768 px).
- **States:** with or without primary action (absent when the role lacks the permission).
- **Icons:** `ChevronRight` (separators, decorative), the primary action's icon (`Plus` for create).

### D.6 DataTable (and `KeysetPager`, `OffsetPager`)

- **Purpose:** every list (members, invitations, projects, keys, endpoints, subscriptions, deliveries, attempts, cycles, event deliveries, audit).
- **Anatomy:** a container `<div role="region" aria-labelledby="<caption id>" tabindex="0">` with `overflow-x: auto` → `<table>` with `<caption>` (visible `h2` style, or visually hidden when the page `h1` already names the list), `<th scope="col">` headers on `surface-subtle`, the identifying cell of each row as `<th scope="row">`, rows at least 44 px, dividers `border-subtle`, the table's `min-width` set per table so that columns never crush (it scrolls instead) → pager below.
- **States:**
  - *loading*: five skeleton rows of static `surface-sunken` blocks with `aria-busy="true"` on the region and a visually hidden "Loading <list>…" in a `role="status"` element;
  - *empty, first use*: the table is replaced by `EmptyState` (D.16);
  - *empty, filtered*: one row "No <items> match these filters." with "Clear filters";
  - *error*: `Banner` danger "We could not load <list>. Try again." with a "Try again" link to the same URL and the request ID;
  - *populated*.
- **Keyset paging** (`KeysetPager`; members, invitations, keys, deliveries, attempts, cycles, event deliveries, audit): `<nav aria-label="Pagination">` with "Next page" (a link carrying `nextCursor` unchanged, the same filters and an explicit `limit`) and "First page" when a cursor is present (Q-D5: no "Previous page"; every page is its own URL, so the browser's Back returns to the previous page); text "Showing N <items>" (no totals; plan F.6 H.1).
- **Offset paging** (`OffsetPager`; endpoints, subscriptions): "Page N of M" (M = ceil(`total`/`size`), at least 1), "Previous page", "Next page", and "<total> endpoints"; a `page` beyond the last renders a link to the last page (plan F.6 H.1).
- **Accessibility:** the region is focusable only so keyboard users can scroll it; pager links are real links (`<a>`), disabled ends are plain text, not disabled buttons.
- **Icons:** `ChevronLeft`, `ChevronRight` (pager, decorative), `ListFilter` (filters toggle below 768 px).

### D.7 StatusBadge

Text always present; the colour and the glyph are redundant, so no state is told by colour alone (D-UI8). Shape: pill, `xs` medium text, 1 px border in the status border colour, a 12 px glyph before the text in `currentColor` (decorative, `aria-hidden`; it keeps its shape in forced-colours mode). The glyphs are the shared set of the marketing design system (direction B, §3.6), drawn with `lucide-react` icons already admitted: `CircleCheck` (check: done, active), `Clock` (clock: a later try, expired, disabled), `SquareX` (cross: failed for good), `Circle` (ring: not started, open, unknown value), `Contrast` (half: a ring split in half, in progress), `CircleMinus` (bar: stopped), `CircleQuestionMark` (question: result unknown).

| Source (openapi.yaml) | Value | Label | Status colour | Glyph |
|---|---|---|---|---|
| `Delivery.status` | `PENDING` | Pending | neutral | ring |
| | `IN_PROGRESS` | In progress | neutral | half |
| | `RETRY_SCHEDULED` | Retry scheduled | warning | clock |
| | `DELIVERED` | Delivered | success | check |
| | `DEAD_LETTERED` | Dead-lettered | danger | cross |
| | `CANCELLED` | Cancelled | neutral | bar |
| `WebhookEndpoint.enabled` | `true` | Enabled | success | check |
| | `false` | Disabled | warning | clock |
| `DeliveryAttempt.outcome` | `STARTED` | Started | neutral | ring |
| | `SUCCEEDED` | Succeeded | success | check |
| | `RETRYABLE_FAILURE` | Failed, will retry | warning | clock |
| | `PERMANENT_FAILURE` | Failed permanently | danger | cross |
| | `UNKNOWN` | Result unknown | warning | question |
| | `ABORTED` | Aborted | neutral | bar |
| `DeliveryCycle.terminalStatus` | absent | Open | neutral | ring |
| | `DELIVERED` / `DEAD_LETTERED` / `CANCELLED` | as `Delivery.status` | as above | as above |
| `Invitation.status` | `PENDING` / `EXPIRED` | Pending / Expired | neutral / warning | ring / clock |
| `ApiKey.revokedAt` | null / set | Active / Revoked | success / neutral | check / bar |
| `Environment` | `development` / `staging` / `production` | Development / Staging / Production | neutral (no colour meaning) | none (names no state) |
| `MemberRole` | `owner` … `viewer` | Owner, Admin, Developer, Viewer | plain text, no badge | — |

An unknown enum value (a newer backend) renders its raw value as a neutral badge with the ring. Icons: the glyphs above (the text carries the meaning).

### D.8 Button

| Variant | Fill / text / border | Use |
|---|---|---|
| primary | `accent` / `on-accent` / none; hover `accent-hover` | the one main action of a page or form |
| secondary | page / `text` / `border-control` | other actions, Cancel |
| danger | `danger` / `on-danger` / none; hover `danger-hover` | the confirm button of destructive dialogs only |
| ghost | transparent / `text`; hover `surface-sunken` | row actions, disclosure buttons, icon buttons |

- **States:** focus (`outline: var(--hr-focus-ring-width) solid var(--hr-focus-ring-color); outline-offset: var(--hr-focus-ring-offset)` on `:focus-visible`), pending (`disabled`, label changes to the present participle, for example "Revoking…", width kept; React `useFormStatus`), disabled (only while pending; permissions hide controls instead of disabling them). No spinner animation; with motion allowed, a static `LoaderCircle` icon may precede the pending label.
- **Accessibility:** `<button type="submit|button">`; links that look like buttons stay `<a>`; icon-only buttons are 36 × 36 px with `aria-label`.

### D.9 Form fields

- **Anatomy:** `<label>` above the control → hint (`--hr-color-text-secondary`, `id="<field>-hint"`) → control (40 px, `border-control`, `radius-sm`) → error (`error-text`, preceded by "Error:" visually hidden, `id="<field>-error"`). The control has `aria-describedby="<field>-hint <field>-error"` and, when invalid, `aria-invalid="true"` and a 2 px `border-invalid`.
- **Error summary:** after a failed submission, a danger banner at the top of the form titled "There is a problem" listing each error as a link to its field; it receives focus (`tabindex="-1"`) and is announced because focus moves (no `role="alert"`, to avoid double announcement). Errors come from the Server Action's zod validation or from the problem `errors` map (plan F.4 H.1).
- **Controls used:** text, email, `select` (native), `datetime-local` (F.6 filters), checkbox ("Show revoked keys" is a link instead), textarea (none). Required fields carry `required` and "(required)" is not shown; optional fields say "(optional)" in the label.
- **Icons:** none.

### D.10 ConfirmDialog (**client**)

- **Purpose:** every destructive action of D-UI6 (copy in section F.3).
- **Anatomy:** native `<dialog>` with `showModal()`: `h3` title naming the resource, one or two sentences of effect, optional consequence list, buttons right-aligned: Cancel (secondary, `autoFocus`) then the danger button labelled with the action. Width `min(32rem, 100vw - 2rem)`, `radius-lg`, `shadow-dialog`, backdrop `--hr-color-backdrop`.
- **States:** open; pending (danger button "Revoking…", Cancel disabled); failed (danger banner inside the dialog with the message, dialog stays open); done (dialog closes; result in the page's status region).
- **Accessibility:** `aria-labelledby` (title) and `aria-describedby` (effect text); Escape cancels; focus is trapped by the modal top layer and restored to the trigger on close; when the trigger no longer exists (the revoked row), focus moves to the page's status message (`tabindex="-1"`). Without JavaScript the trigger does nothing; every destructive action needs JavaScript (the Server Action validates again regardless).
- **Icons:** `TriangleExclamationPoint` (decorative, beside the title).

### D.11 TypedConfirmation (**client**, F.7)

- Account deletion and organization deactivation only. A text field labelled with the exact phrase ("Type delete my account to confirm" / "Type the organization name, <name>, to confirm"), `autocomplete="off"`, `spellcheck="false"`. The danger button stays enabled; a mismatch on submit gives the field error "Type the text exactly as shown." The Server Action and the backend check again (`X-Confirm-Delete: delete-my-account`, `confirmName` compared after trimming).

### D.12 OneTimeSecret (**client**)

- **Purpose:** the reveal-once panel for an API key secret (`CreatedApiKey.secret`), an endpoint signing secret (`CreatedEndpointResult.signingSecret`, `RotateSecretResult.signingSecret`); since `docs/EMAIL_PLAN.md` E3 no longer the invitation link, which HookRelay emails to the invited address.
- **Anatomy:** warning banner (warning colours) with the sentence of section F.2 → label ("API key", "Signing secret") → the value in `--hr-font-mono` inside a `surface-sunken` box, wrapped with `overflow-wrap: anywhere`, `user-select: all` → "Copy" button → `role="status"` line → "Done" button.
- **States:** shown; copied ("Copied to clipboard."); copy failed ("Copy failed. Select the value and copy it with your keyboard."); dismissed (value removed from state).
- **Rules:** the value exists only in the Server Action's result and this component's state (plan §5.4); never in a URL, storage, log or `<input>`; the panel clears its state on `pagehide` so a back-forward-cache restore shows nothing (VERIFY AT IMPLEMENTATION whether Chromium restores `no-store` pages from the bfcache); reloading or returning to the page never shows it again.
- **Icons:** `Copy`, `Check` (after copying), `TriangleExclamationPoint` (warning).

### D.13 RelativeTime (**client**)

- **Rendering (no hydration mismatch):** the server renders `<time dateTime="<ISO instant>">` whose text is the exact UTC time ("8 Dec 2026, 10:15:30 UTC"); the first client render repeats that text, and an effect after mount replaces it with the relative or local text. Server and first client render are identical, so there is no mismatch and no `suppressHydrationWarning`. This is the "run on the client only with `useEffect`" approach of Next.js's hydration-error guidance (VERIFY AT IMPLEMENTATION that the Next.js 16.5 documentation still recommends it). Without JavaScript the UTC text remains.
- **Lists:** relative text (thresholds in section F.4); ~~the `<time>` element is focusable (`tabindex="0"`) and shows a tooltip on hover and on `:focus-visible` with "<local exact> · <UTC exact>"; the tooltip is `role="tooltip"`, referenced by `aria-describedby`, stays while hovered, and Escape hides it (WCAG 1.4.13). Screen readers read the relative text and the description.~~ Refined in F.9 (Q-D8): the `<time>` is not focusable; visually hidden text after it gives screen readers "(<local exact> · <UTC exact>)"; a tooltip with the same text appears on hover, placed inside the viewport, stays while hovered, and Escape hides it (WCAG 1.4.13); the list's "Show exact times" button above the table switches every time of the list to "<local exact> · <UTC exact>".
- **Width in lists (2026-12-11):** a list's time has one width whatever its text, so its column does not change width at hydration, as the clock moves or with its digits (tabular figures): 12ch, which holds the widest past text and each line of the server's text ("28 Sept 2026,"), and 14ch for a future time ("in under a minute"); the server's UTC text shows on two lines, the date and the time, top-aligned with any label before it ("Next"). A time inside running text ("Revoked 2 days ago by …"; not a list cell's secondary line such as "Next in 5 min") takes its text's width (`inline`), so such a column can still widen until hydration. The fixed width applies to relative text and to the server's text before hydration only: with "Show exact times" on, every time of the list shows its full exact text ("<local exact> · <UTC exact>") at its own width, so the list widens by design, because the user asked for the long text. Before, the server's one-line text (up to 188 px at 14 px Inter, against 54 px for "just now") made a list wider until hydration (main's Verify run 48651153833). **Accepted vertical shift before hydration (2026-12-11):** the two-line server text makes rows taller until hydration, measured: a row with only a time 56 px before and 44 px after, a row with "Next <time>" 76 px and 56 px, so a 50-row audit page moves the content below the list up by about 600 px at hydration. Accepted because it lasts only until hydration: a one-line server text would bring the horizontal widening back, and reserving two lines' height in every state would waste a line in every row. An untried alternative is a shorter one-line server text that fits 12ch (the date or the time alone, the full exact time staying in the `dateTime` attribute and the tooltip); it changes the no-JavaScript text of section F.4 and was not measured.
- **Detail pages:** exact local time with the UTC offset ("8 Dec 2026, 15:45:30 GMT+5:30"), no tooltip, not focusable.
- **Updates:** one shared 30-second ticker updates values younger than one hour; updates are not announced.
- **Icons:** none.

### D.14 JsonText (**client** toggle; plan F.6 H.2, H.3)

- `<pre><code>` text child only, `--hr-font-mono`, `surface-sunken`, `max-height: 40rem` with its own scroll, `tabindex="0"` and `aria-label="Event data"`. Data larger than 64 KiB (UTF-8 bytes of the formatted text, cut at a code-point boundary) shows the first 64 KiB, the note "Showing the first 64 KiB of N KiB.", "Show all" (toggle) and "Download JSON". The page carries only those first 64 KiB: "Show all" reads the whole text from the event's data route and "Download JSON" links to that route's attachment (F.6 security review S1, 2026-12-09; no Blob URL). Text that would pass 4 MiB indented is shown compact with the note "Shown without indentation: indented, this data would be larger than 4 MiB." Numbers keep every digit (H.3 of the plan). No syntax highlighting, no links, no HTML.
- **Icons:** `ChevronDown` / `ChevronUp` (Show all / Show less), `Download`.

### D.15 Banner (Alert)

- **Variants:** info, success, warning, danger: `*-banner-bg`, 4 px left rule in the status border colour, an icon, a short title in semibold and body text; links inside use `--hr-banner-link`.
- **Live behaviour:** a banner present when the page loads has no live role; a banner that appears after an action is inside a `role="status"` region (success, info) or uses `role="alert"` (failures that need attention).
- **Icons:** `Info`, `CircleCheck`, `TriangleExclamationPoint`, `OctagonExclamationPoint`.

### D.16 EmptyState

- Title (`h2`), one sentence, the one action that helps (primary button or link), or, when the role cannot act, a sentence naming who can. Copy in section F.2. **Icons:** the section's sidebar icon, 24 px, decorative.

### D.17 Inline status instead of toasts

Results are shown inline, in a `role="status"` region next to (or at the top of) the section that changed, and stay until the next action or navigation. Toasts are not used: they disappear on a timer (WCAG 2.2.1), appear far from the control (a problem at 200 % zoom and with screen magnifiers) and need a global live region that competes with the route announcer. **Icons:** `CircleCheck`.

### D.18 Skeleton and loading

`loading.tsx` per route segment renders the `PageHeader` text that is already known plus static skeleton blocks (`surface-sunken`, `radius-sm`, no shimmer), `aria-busy="true"` on `<main>` and a visually hidden "Loading…" status. **Icons:** none.

### D.19 Error pages

| Page | Title (`h1`) | Body | Actions | Icon |
|---|---|---|---|---|
| 404 (`not-found.tsx`; also another organization's or project's ID) | Page not found | "This page does not exist, or you do not have access to it." | "Go to your organizations" | `SearchX` |
| 403 (shared error component) | You do not have permission | "Your role in <organization> does not allow this. Ask an owner or admin of the organization." (the organization is named only when known from the path) | "Go back to <section>" | `Lock` |
| Unexpected error (`error.tsx`, 5xx, response validation failure) | Something went wrong | "Try again. If it keeps happening, contact support with this request ID." then "Request ID: <id>" in mono with copy | "Try again" (`reset()`), "Go to your organizations" | `TriangleExclamationPoint` |
| 429 | Too many requests | "Try again in N seconds." (from `Retry-After`) | "Try again" | `TriangleExclamationPoint` |

No exception text, problem `type`, stack or backend detail beyond the fixed messages of section F.5 is shown.

### D.20 IdleWarning (**client**, F.9)

- Modal `<dialog>` (as D.10, not destructive): title "Your session is about to end", body "You will be signed out in 2 minutes because you have been inactive." (the minutes come from the server-calculated duration of plan F.9; the text is set when the dialog opens and is not updated live), buttons "Stay signed in" (primary, `autoFocus`) and "Sign out" (secondary, the logout form). Absolute expiry: "Your session reaches its maximum length in 2 minutes. Sign in again to continue." with "Sign out now" and "Close". **Icons:** `Clock`.

---

## E. Wireframes

Desktop at about 1280 px unless stated. Legend: `[ Label ]` button (`[! Label ]` danger), `[____]` text field, `[ v ]` select, `( )` radio, `<Label>` link, `>` current navigation item, `#` the page's `h1`, `##` an `h2` or visible caption, `[c]` copy button, `{badge}` status badge, `~` relative time with tooltip. The shell is drawn once in full (E.1); later wireframes show only `<main>` and name the current sidebar item.

### E.1 Shell — organization overview (F.4, projects panel F.5), owner

```
+----------------------+-------------------------------------------------------+
| HookRelay            | Organizations / Acme Payments                         |
|                      |                                                       |
| [Acme Payments    ^v]| # Acme Payments                     [ + New project ] |
|  Owner               | Your role: Owner                                      |
|                      |                                                       |
| > Overview           | ## Projects                                           |
|   Projects           | +---------------------------------------------------+ |
|     <All projects>   | | Name            | Environment   | Created         | |
|   Members            | |-----------------+---------------+-----------------| |
|   Invitations        | | <checkout-api>  | {Production}  | ~2 days ago     | |
|   Audit log          | | <checkout-api>  | {Staging}     | ~3 Dec          | |
|   Settings           | | <ledger-sync>   | {Development} | ~12 Nov 2026    | |
|                      | +---------------------------------------------------+ |
|  (F.8: Usage,        |                                                       |
|   Billing here)      | ## Organization                                       |
|                      | <Members>       People and their roles                |
|                      | <Invitations>   Invite people by link                 |
|                      | <Audit log>     Every change, newest first            |
|----------------------|                                                       |
| [ana@acme.example ^] |                                                       |
|   <Account>          |                                                       |
|   [ Sign out ]       |                                                       |
+----------------------+-------------------------------------------------------+
```

Roles: admin as owner. Developer and viewer: no "New project", no Invitations, Audit log or Settings in the sidebar or the Organization panel. F.4 ships the page without the Projects panel (name, role, links only); F.5 adds it. No member count (plan §6).

Empty state (first use, no projects):

```
| ## Projects                                                                  |
|   (Folder icon)                                                              |
|   No projects yet                                                            |
|   A project holds endpoints, API keys and deliveries for one environment.    |
|   [ + Create a project ]                                                     |
```

Developer and viewer see instead: "No projects yet. An owner or admin of Acme Payments can create one."

### E.2 Verify email (F.4) — `/verify-email`, no sidebar sections

```
+------------------------------------------------------------------------------+
| HookRelay                                               [ana@acme.example ^] |
+------------------------------------------------------------------------------+
|                                                                              |
|   # Verify your email address                                               |
|                                                                              |
|   We sent a verification link to ana@acme.example. Open it, then sign in     |
|   again to continue.                                                         |
|                                                                              |
|   [ Sign in again ]   <Use a different account> (signs out)                  |
|                                                                              |
|   Did not get the email? Sign in again and choose "Resend" on the sign-in    |
|   page.                                                                      |
|                                                                              |
|   Signed up with the wrong address? <Delete account>                         |
+------------------------------------------------------------------------------+
```

"Sign in again" is `/auth/login?returnTo=/organizations`. Same for every role (no membership is needed). "Delete account" links to `/account`, which is exempt from the verification redirect (Q-D4); the account page then shows only the profile and account deletion for an unverified user.

### E.3 Onboarding — first organization (F.4) — `/onboarding`

```
| # Create your organization                                                   |
|                                                                              |
| An organization holds your projects and the people who work on them. You    |
| become its owner.                                                            |
|                                                                              |
| Organization name                                                            |
| The name your team will recognise. You can change it later.                  |
| [Acme Payments_______________________________]                               |
|                                                                              |
| [ Create organization ]                                                      |
|                                                                              |
| Were you invited? Open the invitation link you received instead.             |
```

Error (409 `organization-limit-reached`): error summary "You cannot create more organizations. Organization limit reached." Shown to every signed-in, verified user; a user who already has organizations reaches it from the switcher.

### E.4 Organizations list (F.4) — `/organizations`, no organization selected

```
| # Your organizations                              [ + Create organization ]  |
|                                                                              |
| +--------------------------------------------------------------------------+ |
| | Organization (caption hidden: "Your organizations")| Your role | Created | |
| |----------------------------------------------------+-----------+---------| |
| | <Acme Payments>                                    | Owner     | ~3 Dec  | |
| | <Globex Billing>                                   | Viewer    | ~1 Oct  | |
| +--------------------------------------------------------------------------+ |
```

Bounded list (at most 100), no pager. With no membership the user is redirected to `/onboarding` (plan F.4 H.1). Same for every role.

### E.5 Organization settings with danger zone (F.4 rename, F.7 deactivate) — Sidebar > Settings

```
| Acme Payments / Settings                                                     |
| # Organization settings                                                      |
|                                                                              |
| ## Name                                                                      |
| Organization name                                                            |
| [Acme Payments_______________________________]                               |
| [ Save name ]                       (status: "Organization name saved.")     |
|                                                                              |
| +-- ### Danger zone (red border) ------------------------------------------+ |
| | Deactivate this organization                                             | |
| | Every API key of its projects and every open invitation is revoked at    | |
| | once, and no member can open the organization any more. Deliveries of    | |
| | events already accepted still complete. Only HookRelay support can       | |
| | reactivate it.                                                           | |
| |                                                                          | |
| | Type the organization name, Acme Payments, to confirm                    | |
| | [_______________________________]                                        | |
| | [! Deactivate organization ]                                             | |
| +--------------------------------------------------------------------------+ |
```

After success the panel is replaced by: success banner "Acme Payments is deactivated. 3 API keys and 1 invitation were revoked. Deliveries already queued still complete." with "Go to your organizations" (`OrganizationDeactivation.revokedApiKeys`, `revokedInvitations`; the organization's pages answer 404 from then on). Roles: owner sees both sections; admin sees Name only; developer and viewer never reach the page (no sidebar item; a typed URL shows the 403 page).

### E.6 Members (F.4) — Sidebar > Members, admin signed in

```
| Acme Payments / Members                                                      |
| # Members                                                                    |
| (status region)                                                              |
| +--------------------------------------------------------------------------+ |
| | Member                 | Role                  | Joined  | Actions       | |
| |------------------------+-----------------------+---------+---------------| |
| | Ana Rao                | Owner                 | ~3 Dec  |               | |
| | ana@acme.example       |                       |         |               | |
| | Ben Ito (you)          | [Admin     v] [ Save ]| ~4 Dec  | [ Leave ]     | |
| | ben@acme.example       |                       |         |               | |
| | Chen Wu                | [Developer v] [ Save ]| ~5 Dec  | [ Remove ]    | |
| | chen@acme.example      |                       |         |               | |
| | Deleted user           | Viewer                | ~6 Dec  | [ Remove ]    | |
| +--------------------------------------------------------------------------+ |
| Showing 4 members                                   <First page> <Next page> |
```

- Role options follow the rank rule (AUTH_PLAN §6.2): an owner may set any role on anyone; an admin changes only developers and viewers, and only to developer or viewer; on the own row only lower roles are offered ("Admin, Developer, Viewer" for an admin). Rows the actor may not change show the role as text.
- Save with a lower role opens the "Change role" confirm dialog (section F.3); a higher role saves at once with the status "Chen Wu is now Admin."
- "Remove" (ghost, danger text) only on rows the rank rule allows; "Leave" only on the own row; a sole owner who leaves or lowers the own role gets 409 `last-owner` (section F.5).
- `Member.email` null renders "Deleted user" (pending or completed deletion).
- Viewer and developer: no selects, no Remove; only "Leave" on their own row.

### E.7 Invitations (F.4) — Sidebar > Invitations, owner signed in

```
| Acme Payments / Invitations                                                  |
| # Invitations                                                                |
|                                                                              |
| ## Invite someone                                                            |
| Email address                     Role                                       |
| [chen@acme.example__________]     [Developer v]      [ Create invitation ]   |
| Inviting an address again replaces its open invitation.                      |
|                                                                              |
| +-- (success) -------------------------------------------------------------+ |
| | Invitation sent to chen@acme.example (Developer). It expires in 7 days.  | |
| +--------------------------------------------------------------------------+ |
|                                                                              |
| ## Open invitations                                                          |
| Email        | Role      | Status    | Delivery   | By     | Expires  |       |
| -------------+-----------+-----------+------------+--------+----------+------ |
| chen@acme... | Developer | {Pending} | {Sent}     | ana@...| ~in 7 d  | [Resend] [Revoke] |
| dan@acme...  | Viewer    | {Expired} | {Not sent} | ana@...| ~2 d ago | [Resend] [Revoke] |
| Sent means the email provider accepted the invitation email; delivery to the |
| inbox is not confirmed.                                                      |
| Showing 2 invitations                                           <Next page>  |
```

Since `docs/EMAIL_PLAN.md` E3 HookRelay emails the accept link to the invited address (one reminder after 72 hours when at least 24 hours remain); the page never shows it. Delivery badges: Queued (info, clock), Sent (success, check; screen readers also hear "accepted by the email provider; delivery to the inbox is not confirmed"), Failed (danger, cross), Not sent (neutral, hollow ring: cancelled, or an invitation from before invitation emails). Resend asks "Send a new link to <address>?" with "The earlier link stops working." and creates a new invitation to the same address and role (the open one is replaced; quotas and per-address caps apply, a cap answers "Too many requests" with the wait). Admin: role select offers Developer and Viewer only; Resend and Revoke only on developer and viewer invitations. Developer and viewer: no sidebar item; a typed URL shows the 403 page. Errors: 409 `already-member` ("chen@acme.example is already a member."), `invitation-address-unavailable` ("An invitation cannot be created for this address."), "Too many pending invitations" (about:blank 409), 403 when replacing an invitation whose role the admin may not revoke. Empty list: "No open invitations. Invite someone above."

### E.8 Invitation accept (F.4) — `/invitations/accept#token=…`, public page without sidebar

Every state of plan F.4 H.3, in one centred column under the wordmark.

```
 (a) reading the link (fragment removed from the address bar at once)
     # Opening your invitation
     Opening your invitation…                       (role=status)

 (b) signed out: token stashed, then the page navigates to sign-in
     # Sign in to accept your invitation
     Sign in or create an account with the email address the invitation
     was sent to.                                  [ Sign in ]

 (c) signed in, token stashed
     # Join this organization?
     You have an invitation to join an organization on HookRelay.
     You are signed in as chen@acme.example.
     [ Accept invitation ]   <Not now>

 (d) success -> organization overview with the banner
     "You joined Globex Billing as Developer."

 (e) errors (danger banner, title = h1)
     invitation-invalid (404)
       # This invitation is not valid
       It may have expired, been revoked or been used already. Ask the
       person who invited you for a new link.  <Go to your organizations>
     invitation-email-mismatch (403)
       # This invitation is for a different email address
       You are signed in as chen@acme.example. Sign out and sign in with
       the invited address, or ask for a new invitation.  [ Sign out ]
     already-member (409)
       # You are already a member
       <Go to your organizations>
     email-not-verified (403)
       # Verify your email address first        <Verify your email>
     Membership limit reached (409, organization-limit-reached type)
       # You cannot join more organizations
       Leave an organization you no longer need, then open the link again.
     no stashed token (expired in this browser, or used)
       # This invitation link has expired in this browser; open it again
     malformed link (stash refused with 400, or no #token)
       # This invitation link is incomplete
       Open the full link you received.
     429 (stash bucket or invitation-accept quota)
       # Too many attempts
       Try again in 40 seconds.
     no JavaScript (<noscript>)
       Turn on JavaScript to accept this invitation.
```

The organization's name is unknown before acceptance (the API has no preview), so (c) does not name it. Same for every role (the role is granted by the invitation).

### E.9 Project create (F.5) — `/organizations/[organizationId]/projects/new`

```
| Acme Payments / Projects / New project                                       |
| # Create a project                                                           |
|                                                                              |
| Project name                                                                 |
| Unique within the organization for each environment. 1 to 120 characters.  |
| [checkout-api________________________________]                               |
|                                                                              |
| Environment                                                                  |
| It cannot be changed later.                                                  |
| [Choose an environment      v]   (Development / Staging / Production)        |
|                                                                              |
| [ Create project ]   <Cancel>                                                |
```

No environment is preselected (plan F.5 H). Errors: "Choose an environment." (empty), 409 "A project with this name and environment already exists", 409 "Project limit reached". Owner and admin only; developer and viewer never see the "New project" action, and a typed URL shows the 403 page.

### E.10 Project overview (F.5; endpoints panel and dead letters F.6) — Sidebar > checkout-api > Overview

```
+----------------------+-------------------------------------------------------+
| HookRelay            | Acme Payments / checkout-api                          |
| [Acme Payments    ^v]|                                                       |
|  Owner               | # checkout-api  {Production}                          |
| > Overview           | Project ID 3f2a9c1e… [c]                              |
|   Projects           |                                                       |
|     checkout-api     | ## Endpoints                          [ + Endpoint ]  |
|     Production       | URL                                | State     | Since|
|     > Overview       | https://hooks.globex.example/in    | {Enabled} | ~2 d |
|       Endpoints      | https://old.globex.example/hook    | {Disabled}| ~9 d |
|       Deliveries     | <View all 2 endpoints>                                |
|       API keys       |                                                       |
|       Settings       | ## Recent dead letters                                |
|     <All projects>   | Delivery    | Destination        | Last error | When  |
|   Members            | <9b1e44d0…> | https://hooks.g... | HTTP_4XX   | ~5 min|
|   Invitations        | <c2d07a91…> | https://hooks.g... | RETRY_EXH… | ~2 hr |
|   Audit log          | <View all dead letters>                               |
|   Settings           |                                                       |
|                      | ## API keys                                           |
|                      | <Manage API keys>  Keys authenticate the machine API. |
+----------------------+-------------------------------------------------------+
```

The endpoints panel is the first offset page (`size=20`); dead letters are `status=DEAD_LETTERED&limit=5`. Endpoint URLs are text, never links (plan §5.4). Developer: as owner except Settings in the sidebar. Viewer: no "+ Endpoint". Empty states: no endpoints: "No endpoints yet. An endpoint is the HTTPS URL HookRelay delivers your events to. [ + Add an endpoint ]" (viewer: "…An owner, admin or developer can add one."); no dead letters: "No dead letters. Deliveries that fail permanently or run out of retries appear here."

### E.11 Project settings (F.5) — Sidebar > checkout-api > Settings

```
| Acme Payments / checkout-api / Settings                                      |
| # Project settings                                                           |
|                                                                              |
| Project name                                                                 |
| [checkout-api________________________________]                               |
| [ Save name ]                                                                |
|                                                                              |
| Environment                                                                  |
| Production. The environment of a project cannot be changed; create another  |
| project for another environment.                                             |
|                                                                              |
| Project ID                                                                   |
| 3f2a9c1e-5b7d-4e61-9a0c-2d8f6b1e7a44  [c]                                    |
```

Owner and admin only (PROJECT_MANAGE); others have no sidebar item and get the 403 page on a typed URL. There is no project deletion in the API.

### E.12 API keys (F.5) — Sidebar > checkout-api > API keys, developer signed in

```
| Acme Payments / checkout-api / API keys                                      |
| # API keys                                                 [ + Create key ]  |
|                                                                              |
| ## Create an API key            (revealed by "+ Create key")                 |
| Key name                                                                     |
| Where the key is used, for example "orders service". 1 to 80 characters.    |
| [orders service______________________]   [ Create key ]   <Cancel>          |
|                                                                              |
| +-- (warning) Store this key now; it cannot be shown again. ---------------+ |
| | API key "orders service"                                                 | |
| | hr_live_Q7mZx2Lk9pTb_V8tqf3J6m9aGkZx0q1Wl2bN4cYp7rS5uE_hDiK-oLwA [ Copy ]| |
| | Send it in the X-Api-Key header of the machine API.                      | |
| |                                                                 [ Done ] | |
| +--------------------------------------------------------------------------+ |
|                                                                              |
| Keys (caption hidden)                              <Show revoked keys>       |
| Name           | Key                    | Created by    | Last used | Status |
| orders service | hr_live_Q7mZx2Lk9pTb_… | chen@acme...  | Never     |{Active}|
|                |                        | ~just now     |           |[Revoke]|
| billing job    | hr_live_K2pW9sLm4qRt_… | ana@acme...   | ~3 min ago|{Active}|
|                |                        | ~2 days ago   |           |[Revoke]|
| Last used is accurate to about a minute.                       <Next page>  |
```

The key column shows `hr_live_<keyPrefix>_…` (the public prefix only). `createdBy` null renders "Operator"; a revoked key shows `{Revoked}`, "Revoked ~1 day ago by <email>" ("by" omitted when `revokedBy` is null: an operator or a deactivation revoked it) and no action. "Show revoked keys" toggles `includeRevoked=true` (a link, keyset `limit=50`). Viewer: no "+ Create key", no Revoke. 409 `api-key-limit-reached`: "This project has the most active API keys allowed. Revoke a key you no longer use, then try again." Empty state (no keys): "No API keys yet. A key lets your services send events to this project. [ + Create a key ]" (viewer: "…An owner, admin or developer can create one.").

The panel's sentence "Send it in the X-Api-Key header of the machine API." is the dashboard's only text that names the header: `scripts/check-frontend.py` rule 6, which bans the header name in `frontend/src/` (D-F11), exempts exactly that one constant line (`API_KEY_HEADER_SENTENCE` in `frontend/src/components/CreateApiKeyForm/copy.ts`), once (maintainer decision, 2026-12-09).

Revoke dialog (D.10, copy in F.3):

```
+----------------------------------------------------------------+
| ### (!) Revoke API key "billing job"?                          |
|                                                                |
| Requests that use this key are refused from the next request   |
| on. This cannot be undone; create a new key if a service still |
| needs access.                                                  |
|                                                                |
|                           [ Cancel ]   [! Revoke key ]         |
+----------------------------------------------------------------+
  Cancel has focus when the dialog opens; Escape closes it.
```

### E.13 Endpoints list (F.6) — Sidebar > checkout-api > Endpoints

```
| Acme Payments / checkout-api / Endpoints                                     |
| # Endpoints                                               [ + New endpoint ] |
|                                                                              |
| Endpoints (caption hidden)                                                   |
| URL                              | Description        | State      | Created |
| <https://hooks.globex.example/in>| Order events       | {Enabled}  | ~2 days |
| <https://old.globex.example/hook>| -                  | {Disabled} | ~9 days |
|   (the link text is the URL, the target is the endpoint's detail page)      |
|                                                                              |
| 25 endpoints          Page 1 of 2          <Previous page>  <Next page>     |
```

The row link targets `/projects/[projectId]/endpoints/[endpointId]` (a validated UUID); the URL is only its text. Offset paging `size=20`. Viewer: no "New endpoint". Empty state: "No endpoints yet. An endpoint is the HTTPS URL HookRelay delivers your events to. [ + Add an endpoint ]".

### E.14 Endpoint create with one-time signing secret (F.6) — same page, form revealed

```
| ## New endpoint                                                              |
| Endpoint URL                                                                 |
| HTTPS only, port 443. Redirects are never followed.                          |
| [https://hooks.globex.example/in_____________________________]               |
| Description (optional)                                                       |
| Up to 160 characters, shown only in this dashboard.                          |
| [Order events_________________________]                                      |
| [ Create endpoint ]   <Cancel>                                               |
|                                                                              |
|   after 201:                                                                 |
| +-- (warning) Store this signing secret now; it cannot be shown again. ----+ |
| | Signing secret of https://hooks.globex.example/in                        | |
| | whsec_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=              [ Copy ] | |
| | Your receiver uses it to verify the webhook-signature header.            | |
| | The endpoint receives nothing until it subscribes to event types.        | |
| | <Add subscriptions>                                             [ Done ] | |
| +--------------------------------------------------------------------------+ |
```

Errors: 400 field errors from the backend's URL validation (shown as "Enter an HTTPS URL that HookRelay may call."), 409 "Endpoint URL already exists for this project", 503 signing unavailable ("HookRelay cannot create signing secrets right now. Try again in 5 seconds."). Owner, admin, developer only.

### E.15 Endpoint detail (F.6) — Endpoints > row

```
| Acme Payments / checkout-api / Endpoints / Order events                      |
| # Order events                        {Enabled}       [ Disable endpoint ]   |
| https://hooks.globex.example/in                                              |
| Endpoint ID 7c4d2e10-8a3b-4f5c-9e61-0b2d4a6c8e1f [c]                         |
| Created 1 Dec 2026, 09:12:04 GMT+5:30 · Updated 6 Dec 2026, 18:00:41 GMT+5:30|
| <View deliveries to this endpoint>                                           |
|                                                                              |
| ## Details                                                                   |
| Endpoint URL                                                                 |
| [https://hooks.globex.example/in_____________________________]               |
| Description (optional)                                                       |
| [Order events_________________________]                                      |
| [ Save changes ]                                                             |
|                                                                              |
| ## Subscriptions                                                             |
| Event type                                                                   |
| Lower case, dot separated, for example order.created.                        |
| [order.refunded______________]   [ Subscribe ]                               |
| Event type         | Subscribed since            |                           |
| order.created      | ~2 days ago                 | [ Unsubscribe ]           |
| order.paid         | ~2 days ago                 | [ Unsubscribe ]           |
| 2 subscriptions        Page 1 of 1                                           |
|                                                                              |
| ## Signing secret                                                            |
| The secret is shown only when it is created or rotated.                      |
| [ Rotate signing secret ]                                                    |
|                                                                              |
| +-- ### Danger zone -------------------------------------------------------+ |
| | Delete this endpoint                          [! Delete endpoint ]       | |
| +--------------------------------------------------------------------------+ |
```

"Disable endpoint" opens the confirm dialog; on a disabled endpoint the header shows `{Disabled}` and "[ Enable endpoint ]" (no dialog; status "Endpoint enabled. Queued deliveries resume."). Rotate opens its dialog, then `OneTimeSecret` replaces the "Signing secret" section's text. Unsubscribe needs no dialog (reversible; status "Unsubscribed from order.paid."). Subscriptions are offset pages of 50; 409 "Endpoint subscription limit of 100 reached" (the backend's detail). After delete: the endpoints list with the status "Endpoint deleted. Queued deliveries to it were cancelled." Viewer: read-only (Details as text, no forms, no Subscribe, Rotate, Disable or Danger zone).

### E.16 Deliveries with filters and keyset paging (F.6) — Sidebar > checkout-api > Deliveries

```
| Acme Payments / checkout-api / Deliveries                                    |
| # Deliveries                                                                 |
|                                                                              |
| Status           Endpoint                     Created from    Created before |
| [All statuses v] [All endpoints           v]  [__________]    [__________]   |
| Times are in your time zone (GMT+5:30).      [ Apply filters ] <Clear>       |
|                                                                              |
| Deliveries, newest first (caption hidden)                                    |
| Delivery    | Status          | Destination         | Attempts | Created     |
| <9b1e44d0…> | {Dead-lettered} | https://hooks.glo…  | 3        | ~5 min ago  |
|             | HTTP_4XX        |                     |          |             |
| <5a0c3f72…> | {Retry sched.}  | https://hooks.glo…  | 2        | ~8 min ago  |
|             | next ~in 3 min  |                     |          |             |
| <e17b9d24…> | {Delivered}     | https://hooks.glo…  | 1        | ~9 min ago  |
| Showing 20 deliveries                            <First page>  <Next page>  |
```

The filter form is a GET form (bookmarkable); `status` uses the six `Delivery.status` values ("Dead-lettered" is the dead-letter view, plan F.6 H.1); the dates are `datetime-local` converted to UTC ISO for `createdAfter` / `createdBefore`; the endpoint choice list comes from `GET …/endpoints?size=100` (Q-D6). The status cell shows `lastErrorCode` (mono) or the next attempt time. Keyset `limit=20`; "Next page" and "First page" (Q-D5). Same for every role. Empty states: no deliveries at all: "No deliveries yet. Deliveries appear when an event arrives for a subscribed endpoint. <Go to endpoints>"; filtered: "No deliveries match these filters. <Clear filters>". Invalid filter values show field errors without a backend call (plan F.6 H.1).

### E.17 Delivery detail with attempts, cycles and replay (F.6) — Deliveries > row

```
| … / Deliveries / 9b1e44d0                                                    |
| # Delivery 9b1e44d0…   {Dead-lettered}                                       |
| Delivery ID 9b1e44d0-2c6a-4b8e-a1f3-6d5c7e9a0b42 [c]                         |
|                                                                              |
| Destination     https://hooks.globex.example/in                              |
| Event           <order.created 41c7aa08…>                                    |
| Cycle           1 (cycle 0 is the original delivery; each replay adds one)   |
| Attempts        3 in this cycle of at most 8 · 5 in total                    |
| Last error      HTTP_4XX: the receiver answered 4XX, a permanent failure     |
| Finished        8 Dec 2026, 15:40:02 GMT+5:30                                |
| Cycle deadline  9 Dec 2026, 15:20:00 GMT+5:30                                |
|                                                                              |
| ## Replay                                                                    |
| Reason (optional)                                                            |
| Stored with the new cycle and in the audit log. Up to 160 characters.        |
| [ops-ticket-4711_______________]    [ Replay delivery ]                      |
| (status region: replay outcomes, below)                                      |
|                                                                              |
| ## Attempts                                                                  |
| # | Cycle | Outcome              | HTTP | Error code | Duration | Started    |
| 5 | 1     | {Failed permanently} | 410  | HTTP_4XX   | 212 ms   | ~6 min ago |
| 4 | 1     | {Failed, will retry} | 503  | HTTP_5XX   | 1,018 ms | ~9 min ago |
| 3 | 1     | {Failed, will retry} | -    | TIMEOUT    | 10,000 ms| ~10 min ago|
| 2 | 0     | {Failed permanently} | 410  | HTTP_4XX   | 198 ms   | ~2 days ago|
| 1 | 0     | {Failed, will retry} | 503  | HTTP_5XX   | 305 ms   | ~2 days ago|
| Showing 5 attempts                                                           |
|                                                                              |
| ## Cycles                                                                    |
| Cycle | Started      | Deadline    | Budget | Policy | Result                |
| 0     | ~2 days ago  | ~1 day ago  | 8      | v2     | {Dead-lettered}       |
| 1     | ~10 min ago  | ~in 1 day   | 8      | v2     | {Dead-lettered}       |
```

Replay outcomes (plan F.6 H.4), all in the status region with focus moved to it:
- 202 success banner "Replay started: cycle 2." (the page re-renders with `{Pending}`);
- 200 info banner "This replay was already started: cycle 2.";
- 409 danger banner with the backend detail; for the disabled endpoint: "The delivery's endpoint is disabled; enable it before replaying." plus "<Open the endpoint>"; the other 409s: not dead-lettered, outside the 30-day retention window, Idempotency-Key reused with another reason;
- 429 warning banner "Too many replays for this project. Try again in 40 seconds.";
- 503 "HookRelay cannot sign deliveries right now. Try again in 5 seconds.".

The replay section is rendered only for `DEAD_LETTERED` deliveries and only for owner, admin and developer; viewers see the page without it. The attempts list is `AttemptTimeline` drawn as a table (keyset `limit=50`), cycles are `CycleList` (keyset `limit=50`). Error codes link to nothing; their meaning is the legend sentence of section F.6.

### E.18 Event detail with JsonText (F.6) — Delivery detail > Event

```
| … / Events / 41c7aa08                                                        |
| # Event order.created                                                        |
| Event ID 41c7aa08-0d1e-4c2b-8f3a-5e6d7c8b9a01 [c]                            |
| Accepted 8 Dec 2026, 15:39:58 GMT+5:30 · Idempotency key order-88412 [c]     |
|                                                                              |
| ## Data                                                                      |
| +--------------------------------------------------------------------------+ |
| | {                                                                        | |
| |   "orderId": "88412",                                                    | |
| |   "amount": 1499.10,                                                     | |
| |   "note": "<script>alert(1)</script>"      (shown as text, inert)        | |
| | }                                                                        | |
| +--------------------------------------------------------------------------+ |
| Showing the first 64 KiB of 212 KiB.    [ Show all ]   [ Download JSON ]     |
|   (this line appears only above 64 KiB)                                      |
|                                                                              |
| ## Deliveries of this event                                                  |
| Delivery    | Status          | Destination          | Created               |
| <9b1e44d0…> | {Dead-lettered} | https://hooks.glo…   | ~5 min ago            |
| Showing 1 delivery                                                           |
```

Numbers keep every digit (`1499.10` stays `1499.10`, plan F.6 H.3). Same for every role.

### E.19 Audit log (F.7) — Sidebar > Audit log

```
| Acme Payments / Audit log                                                    |
| # Audit log                                                                  |
| Every change made in this organization, newest first. Kept for 400 days.     |
|                                                                              |
| Project                                                                      |
| [All projects            v]   [ Apply ]                                      |
|                                                                              |
| When        | Actor             | Action                   | Target          |
| ~2 min ago  | ana@acme.example  | Changed a member's role  | Member 5d1c…    |
|             |                   | from admin to developer  |                 |
| ~1 hr ago   | HookRelay         | Revoked an invitation    | Invitation 8e…  |
|             |                   | reason creator-removed   |                 |
| ~3 hr ago   | chen@acme.example | Replayed a delivery      | Delivery 9b1e…  |
|             | (checkout-api)    | cycleNumber 2            |                 |
| ~1 day ago  | Deleted user      | Created an API key       | API key 0f3a…   |
| ~2 days ago | Operator          | Renamed the organization | Organization    |
| Request ID per row: shown in the row's details (mono, copy).                 |
| Showing 5 events                                              <Next page>    |
```

Actor: `USER` with email → the email; `USER` with null email → "Deleted user"; `SYSTEM` → "HookRelay"; `OPERATOR` → "Operator" (plan F.7 H). `details` render as "key value" text pairs (allowlisted, never free text). Unknown `action` codes render as the raw code. Keyset `limit=50`, optional `projectId` (choice list from `GET …/projects`, Q-D6). Owner and admin only; developer and viewer get the 403 page (plan F.7 J). Empty state: "No changes recorded yet."

### E.20 Account (F.7) — Account menu > Account

```
| # Account                                                                    |
|                                                                              |
| ## Profile                                                                   |
| Name            Ana Rao                                                      |
| Email           ana@acme.example  (verified)                                 |
| <Manage your password, two-factor authentication and sessions> (ext. icon)   |
|   Opens your HookRelay sign-in account.                                      |
|                                                                              |
| +-- ### Danger zone (red border) ------------------------------------------+ |
| | Delete your account                                                      | |
| | Your memberships end at once and you are signed out everywhere. This     | |
| | cannot be undone. Organizations you are the only owner of must get      | |
| | another owner, or be deactivated, first.                                 | |
| |                                                                          | |
| | Type delete my account to confirm                                        | |
| | [_______________________________]                                        | |
| | [! Delete my account ]                                                   | |
| +--------------------------------------------------------------------------+ |
|                                                                              |
| ## Appearance                                   (id "appearance", D-UI8)     |
| Theme                                                                        |
|   Dark is the default. System follows the light or dark setting of your      |
|   device. Saved in this browser.                                             |
| (o) Dark    ( ) Light    ( ) System                                          |
| [ Save theme ]                                                               |
|                                                                              |
|   409 last-owner (the session stays):                                        |
| +-- (danger) You are the only owner of these organizations ----------------+ |
| | Make another member an owner of each, or deactivate it, then try again.  | |
| |   <Acme Payments>  (links to its Members page)                           | |
| |   <Ledger Labs>                                                          | |
| +--------------------------------------------------------------------------+ |
```

**Appearance (D-UI8, 2026-12-14).** The section comes after the danger zone because the account layout renders it after the page, outside the page's loading boundary: a streamed page segment is revealed by a script, so without JavaScript only the layout's part reaches the screen (the first e2e run showed the page's skeleton alone), and the choice must work without JavaScript. It is marked `data-after-page-content`, so a Tab from `<main>` while the page loads still waits for the page (D.1). A `<fieldset>` with the legend "Theme" and the hint (its `aria-describedby`) holds three native radio buttons of one name, so the group is one Tab stop, the arrow keys move between the choices and assistive technology announces the group, its hint and the checked state. The server checks the current theme (the cookie's value, dark when absent), so the page shows it before any script runs. "Save theme" (secondary) submits a plain `<form method="post" action="/account/theme">`: the route handler sets the cookie and answers 303 to `/account#appearance`, which reloads the page in the new theme and puts the browser's focus starting point back on the section. It works the same with and without JavaScript; no choice is applied before Save, so the arrow keys never change the theme by themselves. Every user sees the section, also an unverified one.

The 409 list names come from `GET /v1/console/me` memberships matched to `organizationIds`; an ID without a matching membership renders "An organization you own" (no ID guessing). 204 → `/signed-out`; 202 (`DELETION_PENDING`) → Keycloak end-session → `/signed-out` (plan F.7 H). The link is the configured `HOOKRELAY_KEYCLOAK_ACCOUNT_URL`. Same for every user.

### E.21 Signed out (F.2, restyled in F.4) — `/signed-out`, public

```
+------------------------------------------------------------------------------+
| HookRelay                                                                    |
+------------------------------------------------------------------------------+
|                                                                              |
|   # You are signed out                                                       |
|   Your HookRelay session has ended.                                          |
|   [ Sign in again ]                                                          |
|                                                                              |
+------------------------------------------------------------------------------+
```

The copy is the existing page's; F.4 only applies tokens and the wordmark header. The post-logout URI is registered exactly, so no query-string variants (for example "account deleted") are added.

### E.22 Not found, forbidden and unexpected error

```
 404 (inside the shell when signed in)       403 (inside the shell)
 # Page not found                            # You do not have permission
 This page does not exist, or you do not     Your role in Acme Payments does
 have access to it.                          not allow this. Ask an owner or
 [ Go to your organizations ]                admin of the organization.
                                             <Go back to Members>

 Unexpected error                            429
 # Something went wrong                      # Too many requests
 Try again. If it keeps happening,           Try again in 40 seconds.
 contact support with this request ID.       [ Try again ]
 Request ID  2f6c1a9e-77d0-4c1b-…  [c]
 [ Try again ]  <Go to your organizations>
```

### E.23 Mobile (375 px): shell with the drawer open

```
+-------------------------------------+
| [=] HookRelay                       |  <- top bar: menu button
+------------------------------+------+
| HookRelay              [ X ] |######|  <- drawer: native modal <dialog>,
| [Acme Payments          ^v]  |######|     page behind is inert and dimmed
|  Owner                       |######|
|                              |######|
| > Overview                   |######|
|   Projects                   |######|
|     checkout-api             |######|
|     Production               |######|
|       Overview               |######|
|       Endpoints              |######|
|       Deliveries             |######|
|       API keys               |######|
|       Settings               |######|
|     <All projects>           |######|
|   Members                    |######|
|   Invitations                |######|
|   Audit log                  |######|
|   Settings                   |######|
|------------------------------|######|
| [ana@acme.example        ^]  |######|
+------------------------------+------+
```

Focus starts on the close button; Tab and Shift+Tab stay inside the drawer; Escape, the close button, a backdrop tap or following a link closes it, and focus returns to the menu button.

### E.24 Mobile (375 px): a table page (deliveries)

```
+-------------------------------------+
| [=] HookRelay                       |
+-------------------------------------+
| checkout-api / Deliveries           |
| # Deliveries                        |
|                                     |
| [ Filters (2 active) v ]            |  <- disclosure; fields stack vertically
|                                     |
| +---------------------------------+ |
| | Delivery    | Status         |>>| |  <- table region scrolls sideways
| | <9b1e44d0…> | {Dead-lettered}|>>| |     (focusable, labelled by caption)
| | <5a0c3f72…> | {Retry sched.} |>>| |
| | <e17b9d24…> | {Delivered}    |>>| |
| +---------------------------------+ |
| Showing 20 deliveries               |
| <First page>         <Next page>    |
+-------------------------------------+
```

The page itself reflows at 320 CSS px (no page-level horizontal scroll); only the table region scrolls, which WCAG 1.4.10 permits for data tables. The first column is `<th scope="row">`, so the delivery link stays readable while scrolling (no sticky column, to keep the CSS simple).

---

## F. Content and copy

### F.1 Voice

- Plain, short, sentence case ("Create API key", not "Create API Key"); English only (plan Q-F04), strings kept in the component or a per-feature `copy.ts` so they can be extracted later.
- Say what happened and what to do next; name the resource ("Revoke API key "billing job"?"); never blame the user; no exclamation marks, no "Oops", no marketing words.
- Buttons are verbs naming the action ("Revoke key", "Replay delivery"); a confirm button repeats the action of its dialog title; "OK" and "Yes" are not used.
- Use the API's nouns: organization, project, endpoint, subscription, event, delivery, attempt, cycle, dead letter, API key, signing secret, invitation, member, role.
- Never show stack traces, exception names, problem `type` URIs, SQL, internal host names or token values. Backend `detail` text is shown only where section F.5 says so (fixed sentences of the API).

### F.2 Shared states

| State | Exact string |
|---|---|
| Loading (visually hidden status) | "Loading <list or page name>…" |
| List failed to load | "We could not load <list>. Try again." + "Request ID: <id>" |
| Saved | "<Thing> saved." (for example "Organization name saved.") |
| Copy succeeded / failed | "Copied to clipboard." / "Copy failed. Select the value and copy it with your keyboard." |
| One-time API key | "Store this key now; it cannot be shown again." (plan F.5 H) |
| One-time signing secret | "Store this signing secret now; it cannot be shown again." |
| Invitation created | "Invitation sent to <address> (<role>). It expires <relative time>." |
| Invitation resent | "Invitation sent to <address> again. The earlier link no longer works." |
| Error summary title | "There is a problem" |
| Filtered list empty | "No <items> match these filters." + "Clear filters" |
| Forbidden action (403 `insufficient-role` after a crafted or stale form) | "You do not have permission" + "Your role does not allow this action." |
| Empty: no projects | "No projects yet" · "A project holds endpoints, API keys and deliveries for one environment." · action "Create a project" (others: "An owner or admin of <organization> can create one.") |
| Empty: no endpoints | "No endpoints yet" · "An endpoint is the HTTPS URL HookRelay delivers your events to." · "Add an endpoint" (viewer: "An owner, admin or developer can add one.") |
| Empty: no deliveries | "No deliveries yet" · "Deliveries appear when an event arrives for a subscribed endpoint." · "Go to endpoints" |
| Empty: no API keys | "No API keys yet" · "A key lets your services send events to this project." · "Create a key" (viewer: "An owner, admin or developer can create one.") |
| Empty: no dead letters | "No dead letters. Deliveries that fail permanently or run out of retries appear here." |
| Empty: no invitations | "No open invitations. Invite someone above." |
| Empty: audit log | "No changes recorded yet." |
| Session warning | see D.20 |

### F.3 Confirm dialogs (D-UI6)

Every dialog: title as below, body as below, buttons "Cancel" (focused) and the danger button; pending label in brackets; the result appears in the page's status region.

| Action | Title | Body | Danger button (pending) | Result status |
|---|---|---|---|---|
| Revoke API key | Revoke API key "<name>"? | Requests that use this key are refused from the next request on. This cannot be undone; create a new key if a service still needs access. | Revoke key (Revoking…) | API key "<name>" revoked. |
| Remove member | Remove <name or email> from <organization>? | They lose access to <organization> at once. Open invitations they created are revoked too. | Remove member (Removing…) | <name> was removed. |
| Leave organization | Leave <organization>? | You lose access to <organization> at once. To come back, an owner or admin must invite you again. Open invitations you created are revoked. | Leave organization (Leaving…) | redirect to `/organizations` with "You left <organization>." |
| Change role downwards (another member) | Change <name>'s role to <new role>? | <name> changes from <old role> to <new role> and will no longer be able to: <list, from the role matrix below>. | Change role (Changing…) | <name> is now <new role>. |
| Change role downwards (self) | Change your role to <new role>? | You change from <old role> to <new role> and will no longer be able to: <list>. You cannot raise your own role again; another owner or admin must do it. | Change my role (Changing…) | Your role is now <new role>. |
| Revoke invitation | Revoke the invitation for <email>? | The invitation link stops working at once. You can invite this address again later. | Revoke invitation (Revoking…) | Invitation for <email> revoked. |
| Delete endpoint | Delete the endpoint <url>? | Queued deliveries to this endpoint are cancelled and new events are no longer sent to it. A request already being sent may still arrive. Delivery history is kept. This cannot be undone. | Delete endpoint (Deleting…) | Endpoint deleted. Queued deliveries to it were cancelled. |
| Disable endpoint | Disable the endpoint <url>? | New events create no deliveries for it and queued deliveries pause. A queued delivery whose retry window ends while the endpoint is disabled is dead-lettered. An attempt already in flight completes. | Disable endpoint (Disabling…) | Endpoint disabled. |
| Rotate signing secret | Rotate the signing secret of <url>? | The current secret stops working at once: deliveries signed after the rotation use the new secret, and your receiver rejects them until you update it. The new secret is shown once. | Rotate secret (Rotating…) | the `OneTimeSecret` panel |
| Replay delivery | Replay delivery <id prefix>…? | HookRelay sends the event to <destination URL> again in a new delivery cycle. Your receiver may get it more than once; deduplicate by the webhook-id header. | Replay delivery (Replaying…) | the replay outcomes of E.17 |

Capabilities lost when a role is lowered (from AUTH_PLAN §6.2; the dialog lists the difference between the old and the new role):

| Change | No longer able to |
|---|---|
| owner → admin | deactivate the organization; change or remove owners and admins; invite owners and admins; manage billing (F.8) |
| admin → developer | rename the organization; manage members and invitations; read the audit log; create and rename projects; read billing (F.8) |
| developer → viewer | create and revoke API keys; change endpoints and subscriptions; replay deliveries |
| any longer step | the union of the rows it spans |

Typed confirmations (D.11): account deletion "Type delete my account to confirm", button "Delete my account" (Deleting…); organization deactivation "Type the organization name, <name>, to confirm", button "Deactivate organization" (Deactivating…). Mismatch: "Type the text exactly as shown."

### F.4 Dates, numbers and identifiers

**Locale choice.** Dates use `en-GB` patterns with a 24-hour clock in the browser's time zone: day-month-year order is unambiguous for the plan's Indian audience as well as others, the 24-hour clock matches the UTC timestamps operators see in logs, and the output does not depend on the browser's locale (English only, Q-F04). Money stays `en-IN` (plan F.8 H.3); counts and other numbers use `en-IN` grouping too, so that event counts and rupee amounts shown side by side in F.8 group digits the same way ("12,34,567"). Checked with Node.js 24.12.0's ICU on 2026-12-08; browsers ship their own ICU, so the unit tests pin the Node output and F.9 checks Chromium and Firefox (VERIFY AT IMPLEMENTATION).

| Use | Format | Example (instant `2026-12-08T10:15:30Z`, browser in Asia/Kolkata) |
|---|---|---|
| Server-rendered and no-JavaScript text | `Intl.DateTimeFormat('en-GB', {day:'numeric', month:'short', year:'numeric', hour:'2-digit', minute:'2-digit', second:'2-digit', hourCycle:'h23', timeZone:'UTC'})` + " UTC" | 8 Dec 2026, 10:15:30 UTC |
| Detail pages (exact local) | the same options without `timeZone`, with `timeZoneName:'shortOffset'` | 8 Dec 2026, 15:45:30 GMT+5:30 |
| Tooltip in lists | "<exact local> · <exact UTC>" | 8 Dec 2026, 15:45:30 GMT+5:30 · 8 Dec 2026, 10:15:30 UTC |
| Lists (relative) | thresholds below; `Intl.RelativeTimeFormat('en-GB', {numeric:'always', style:'short'})` | 3 min ago |

| Absolute difference from now | Past | Future |
|---|---|---|
| under 60 s (and up to 60 s in the future for past events, to absorb clock skew) | just now | in under a minute |
| 1 to 59 min (floored) | 3 min ago | in 3 min |
| 1 to 23 h | 5 hr ago | in 5 hr |
| 1 to 6 days | 1 day ago, 2 days ago | in 2 days |
| 7 days or more, same year | 3 Dec | 3 Dec |
| 7 days or more, other year | 3 Dec 2025 | 3 Dec 2027 |

Durations: `durationMs` in milliseconds with `en-IN` grouping ("212 ms", "1,018 ms", "10,000 ms"). Counts: "1 delivery" / "2 deliveries" (singular and plural forms, no "(s)").

**Identifiers.** UUIDs in lists show the first 8 characters and "…" in mono (`9b1e44d0…`), with a copy button whose accessible name names the full kind ("Copy delivery ID"); the full value is copied. Detail pages show the full UUID in mono with a copy button. API keys show only `hr_live_<keyPrefix>_…`; signing secrets and invitation tokens are never shown outside `OneTimeSecret`. URLs, event types, idempotency keys and error codes are mono text, never links (plan §5.4); long values wrap anywhere on detail pages and truncate with an ellipsis in lists, with the full value as the cell's accessible description and focus tooltip (as in D.13).

### F.5 Messages for the problem types of `docs/openapi.yaml`

| Problem (type or status) | Where | Message shown |
|---|---|---|
| `urn:hookrelay:problem:console-authentication-required` (401) | any | none: the session ends (plan F.2 H.9) |
| `urn:hookrelay:problem:email-not-verified` (403) | any | redirect to `/verify-email` |
| `urn:hookrelay:problem:insufficient-role` (403) | page | the 403 page (D.19); in a form: "You do not have permission. Your role does not allow this action." |
| `urn:hookrelay:problem:console-rate-limited` (429) | any | "Too many requests. Try again in N seconds." (`Retry-After`) |
| `urn:hookrelay:problem:last-owner` (409) | members, leave | "An organization must keep at least one owner. Make another member an owner first." |
| `urn:hookrelay:problem:last-owner` (409, account) | account | the list of E.20 |
| `urn:hookrelay:problem:organization-limit-reached` (409) | onboarding, accept | "You cannot create or join more organizations." + the backend detail ("Organization limit reached" or "Membership limit reached") |
| `urn:hookrelay:problem:already-member` (409) | invitations, accept | "<email> is already a member." / "You are already a member of this organization." |
| `urn:hookrelay:problem:invitation-address-unavailable` (409) | invitations | "An invitation cannot be created for this address." |
| `urn:hookrelay:problem:invitation-invalid` (404) | accept | E.8 (e) |
| `urn:hookrelay:problem:invitation-email-mismatch` (403) | accept | E.8 (e) |
| `urn:hookrelay:problem:api-key-limit-reached` (409) | API keys | "This project has the most active API keys allowed. Revoke a key you no longer use, then try again." |
| `about:blank` 409 (projects, invitations limit, endpoint URL, subscription limit, replay) | forms, replay | the backend `detail` (fixed sentences such as "A project with this name and environment already exists", "Too many pending invitations", "Endpoint URL already exists for this project") |
| `about:blank` 400 with `errors` | forms | field errors from `errors`; otherwise "Check the highlighted fields." |
| `about:blank` 400 "Invalid cursor" | lists | "This page link is no longer valid." + "First page" |
| `about:blank` 404 | pages | the 404 page |
| `about:blank` 413 | forms | "This request is too large." |
| `about:blank` 429 "Project replay limit exceeded" | replay | "Too many replays for this project. Try again in N seconds." |
| `about:blank` 503 (database, `Retry-After`) | any | "HookRelay is temporarily unavailable. Try again in N seconds." |
| `about:blank` 503 signing unavailable | endpoint create, rotate, replay | "HookRelay cannot sign right now. Try again in N seconds." |
| 500, timeout, response validation failure | any | the unexpected-error page with the request ID |

### F.6 Error-code legend (attempts and deliveries)

Shown as one sentence after the mono code in delivery detail and as the cell's description in lists. The list comes from the backend (`DeliveryErrorCodes`, `TransportException`), not from an OpenAPI enum (Q-D7); an unknown code is shown as is with "Unrecognised code". `TOTAL_DEADLINE_EXCEEDED` and `RESPONSE_READ_FAILED` can also appear on a delivered delivery, because the outcome follows the receiver's status.

| Code | Sentence |
|---|---|
| `HTTP_3XX` | The receiver answered with a redirect; redirects are not followed (permanent). |
| `HTTP_4XX` | The receiver answered 4XX (permanent). |
| `HTTP_408` | The receiver answered 408 Request Timeout (retried). |
| `HTTP_429` | The receiver answered 429 Too Many Requests (retried, honouring Retry-After). |
| `HTTP_5XX` | The receiver answered 5XX (retried). |
| `TIMEOUT` | Connecting, the TLS handshake or reading the response timed out (retried). |
| `TOTAL_DEADLINE_EXCEEDED` | The attempt ran past its total time limit (retried); when the limit passed while the response body was being read, the outcome follows the status. |
| `RESPONSE_READ_FAILED` | The receiver's status arrived but its response body could not be read (the outcome follows the status). |
| `TLS_FAILURE` | The receiver's certificate or TLS handshake was rejected (permanent). |
| `DNS_FAILURE`, `DNS_TIMEOUT`, `DNS_INTERRUPTED`, `DNS_CAPACITY_UNAVAILABLE` | The host name could not be resolved (retried). |
| `TRANSPORT_FAILURE` | The connection was refused, reset or returned no valid response (retried). |
| `SSRF_REJECTED` | The URL or its address is not allowed by HookRelay's outbound policy (permanent). |
| `RETRY_EXHAUSTED` | Every attempt of the cycle failed. |
| `RETRY_HORIZON_EXPIRED` | No retry fitted before the cycle deadline. |
| `ENDPOINT_DISABLED_HORIZON_EXPIRED` | The cycle deadline passed while the endpoint was disabled. |
| `ENDPOINT_DELETED` | The endpoint was deleted. |
| `LEASE_EXPIRED`, `LEASE_BUDGET_EXHAUSTED`, `WORKER_SATURATED` | HookRelay retried internally before the attempt could finish or start. |
| `SIGNING_UNAVAILABLE`, `PREFLIGHT_FAILED` | HookRelay could not prepare the request (retried after about 60 seconds). |
| `FANOUT_BODY_MISSING` | HookRelay could not prepare the request because the delivery's stored body is missing (permanent). |

### F.7 Audit action labels

`ORGANIZATION_CREATED` Created the organization · `ORGANIZATION_RENAMED` Renamed the organization · `ORGANIZATION_DEACTIVATED` Deactivated the organization · `MEMBERSHIP_ADDED` Added a member · `MEMBERSHIP_ROLE_CHANGED` Changed a member's role · `MEMBERSHIP_REMOVED` Removed a member · `MEMBERSHIP_LEFT` Left the organization · `USER_DELETED` Deleted their account · `INVITATION_CREATED` Invited someone · `INVITATION_REVOKED` Revoked an invitation · `INVITATION_ACCEPTED` Accepted an invitation · `PROJECT_CREATED` Created a project · `PROJECT_RENAMED` Renamed a project · `API_KEY_CREATED` Created an API key · `API_KEY_REVOKED` Revoked an API key · `ENDPOINT_CREATED` Created an endpoint · `ENDPOINT_UPDATED` Changed an endpoint · `ENDPOINT_ENABLED` Enabled an endpoint · `ENDPOINT_DISABLED` Disabled an endpoint · `ENDPOINT_DELETED` Deleted an endpoint · `ENDPOINT_SECRET_ROTATED` Rotated a signing secret · `SUBSCRIPTION_ADDED` Subscribed an endpoint · `SUBSCRIPTION_REMOVED` Unsubscribed an endpoint · `DELIVERY_REPLAYED` Replayed a delivery. Any other code: shown raw.

---

## G. Accessibility checklist (FRONTEND_PLAN F.9)

Target WCAG 2.2 AA (plan §1.2). This is a design checklist, not a conformance claim; F.9 records the results in `docs/verification/dashboard-accessibility.md`.

| F.9 item | How the design meets it | Components | Evidence planned (F.4–F.9) |
|---|---|---|---|
| Skip link | First focusable element "Skip to main content" → `#main` (`tabindex="-1"`), visible on focus; the next Tab reaches the page's first control, also while the page is still behind its loading skeleton (D.1) | AppShell | keyboard spec: first Tab shows it, Enter moves focus to main; with the page held behind a skeleton the Tab waits on main and reaches the breadcrumb's first link once the page is shown, a second Tab reaches the footer, a header before the skeleton means no wait, and at the 1 s limit the Tab reaches the footer (Playwright's clock); 10 fresh loads with the skip link and an immediate Tab, each reaching the breadcrumb's first link. Not covered: a Tab before the shell hydrates (known limit, D.1) |
| Landmarks | `header` (banner, holds the sidebar), `nav` "Main", `nav` "Breadcrumb", `nav` "Pagination", `main`; public pages: `header` + `main` | AppShell, Sidebar, PageHeader, pagers | axe `landmark-*` rules |
| One `h1`, ordered headings | `h1` only in PageHeader; sections `h2`, sub-sections and dialog titles `h3` | PageHeader, Banner, ConfirmDialog | axe `page-has-heading-one`, `heading-order` |
| Every control labelled | visible `<label>`; icon-only buttons have `aria-label`; row actions include the row name ("Revoke billing job" via visually hidden text) | Form fields, Button, DataTable | axe `label`, `button-name` |
| Errors announced, focus to summary | error summary focused after a failed submit; `aria-invalid` + `aria-describedby`; async results in `role="status"` | Form fields, D.17, OneTimeSecret | Playwright: focus lands on the summary; status text present |
| Visible focus | 2 px `focus-ring-color` outline (`cyan-300` on dark, `cyan-700` on light), 2 px offset, ≥ 8.15:1 (dark) and ≥ 5.97:1 (light) against every surface (C.3); never removed | all | axe; manual check in both browsers and both themes |
| Focus order | DOM order = visual order; sidebar before main; dialogs move focus in and restore it; a Tab from main does not pass a page that is still loading, for up to 1 s, once the shell has hydrated (D.1) | AppShell, ConfirmDialog, drawer | keyboard spec per journey |
| Keyboard-only journeys (F.4–F.8) | every action is a native `button`, `a`, `select` or `input`; disclosures toggle with Enter and Space; no hover-only content; the time tooltip also appears on focus | all | `givenKeyboardOnly_whenCompletingEachJourney_thenSucceeds` |
| Tables | `<caption>`, `<th scope="col">`, row headers `<th scope="row">`, scroll region labelled by the caption | DataTable | axe `th-has-data-cells`, `table-*` |
| No information by colour alone | badges always carry text and a glyph shape (D.7); current nav item has weight, a bar and `aria-current`; invalid fields have an error message and a thicker border | StatusBadge, Sidebar, Form fields | review; forced-colours check; e2e: every state badge has its glyph |
| Contrast | every pair measured in both themes (C.3): text ≥ 6.78:1 dark and ≥ 5.23:1 light, focus ≥ 8.15:1 and ≥ 5.97:1, control borders ≥ 3.68:1 and ≥ 3.46:1; `tokens.test.ts` recomputes them | tokens | axe `color-contrast` in dark, light, system-dark and system-light |
| Reflow at 320 CSS px | single column below 768 px; only data tables scroll inside their region; long IDs and URLs wrap | AppShell, DataTable | Playwright at 320 × 640: `scrollWidth` of the page equals the viewport |
| 200 % zoom | 1280 px at 200 % is 640 CSS px, so the drawer layout applies; no fixed heights on text containers | AppShell | Playwright with device scale and manual zoom |
| Reduced motion | no animation; colour and opacity transitions of 120 ms only with `prefers-reduced-motion: no-preference`; no smooth scrolling; no spinner rotation | tokens | `emulateMedia({ reducedMotion: 'reduce' })` check |
| Dialogs trap and restore focus | native modal `<dialog>` (inert background), Cancel focused, Escape closes, focus restored to the trigger or to the status message | ConfirmDialog, drawer, IdleWarning | keyboard spec |
| Time limits warn | `IdleWarning` two minutes before the earlier of idle and absolute expiry (plan F.9) | IdleWarning | the F.9 idle tests |
| Content on hover or focus (1.4.13) | time tooltips are dismissible (Escape), hoverable and persistent | RelativeTime | Playwright |
| Target size (2.5.8) | controls 36–40 px, rows 44 px, icon buttons 36 × 36 px | Button, DataTable | review |
| Forced colours | focus uses `outline` (kept in forced-colours mode); badges and banners have borders; icons use `currentColor` | tokens, StatusBadge, Banner | manual check with forced colours |

---

## H. Implementation notes for F.4

### H.1 File locations (fit FRONTEND_PLAN §5.2 and the existing tree)

```
frontend/src/
  styles/tokens.css            section C.1, imported once by app/layout.tsx
  styles/globals.css           reset, element defaults (body font and colour, links,
                               :focus-visible), .visuallyHidden, skip link, @media rules
  styles/fonts/InterVariable.woff2   the font file (H.3)
  styles/fonts/OFL.txt         the font's licence, shipped with it
  styles/fonts/SHA256SUMS      the recorded checksum (H.3)
  styles/fonts.ts              the next/font/local instance (variable --hr-font-inter)
  app/layout.tsx               imports globals.css and fonts.ts; <html lang="en"
                               className={inter.variable}>
  app/(dashboard)/layout.tsx   session check and current user only
  app/(dashboard)/organizations/[organizationId]/layout.tsx   AppShell with the
                               organization from the path
  app/(dashboard)/projects/[projectId]/layout.tsx   AppShell with the project and its
                               organizationId
  components/<Name>/<Name>.tsx + <Name>.module.css   one folder per component of D
  lib/time.ts                  relative and exact time formatting (pure, unit-tested)
  lib/labels.ts                status, outcome, error-code and audit-action labels (pure)
  lib/format.ts                existing (formatPaise, formatInstant)
```

`public/` keeps only `favicon.ico` (plan §5.2): the font is imported through the bundler and served from `/_next/static/media/`. Components import nothing from `#server/*` (the existing lint rule); data reaches them as display DTOs. Layout nesting: the `(dashboard)` layout cannot read child segment params, so the shell is rendered by the organization and project layouts (and by a small layout for the context-free pages); a parallel `@sidebar` route is the alternative if the shell must survive navigation between organization and project pages (VERIFY AT IMPLEMENTATION which keeps the drawer state simpler).

### H.2 Styling rules

- CSS Modules for components, two global files (`tokens.css`, `globals.css`); no CSS-in-JS, no Tailwind, no component library (plan D-F07, §12).
- **No inline styles.** The production CSP is `style-src 'self' 'nonce-<n>'` (`src/server/security/csp.ts`, checked on this branch): without `'unsafe-inline'`, every `style="…"` attribute (the React `style` prop) and every `<style>` element without the nonce is blocked. Development uses `style-src 'self' 'unsafe-inline'`, so an inline style works in `npm run dev` and fails in the built image. F.4 therefore adds ESLint `react/forbid-dom-props` and `react/forbid-component-props` for `style` and `react/forbid-elements` for `<style>` (rules of `eslint-plugin-react`, already in the tree through `eslint-config-next`; VERIFY AT IMPLEMENTATION the rule options), and the e2e suite asserts zero CSP violations on every page with the existing `recordCspViolations` helper (`e2e/support.ts`). Dynamic visual values use classes, data attributes or native elements (`<progress>`, `<meter>`); setting a property through the CSSOM from JavaScript is not governed by `style-src` but is not needed by any component of D.
- Media queries use literal `em` values: `@media (width < 48em)` for the drawer layout, `@media (width >= 64em)` for two-column detail pages (range syntax; supported by the browsers of plan Q-F08, VERIFY AT IMPLEMENTATION).
- Only `--hr-*` tokens in component CSS; a literal colour in a module, or a literal `fill`/`stroke`/`color` in a component, fails `frontend/test/tokens.test.ts` (2026-12-14).

### H.3 Inter font

- Source: the latest Inter 4.x release of `github.com/rsms/inter` at F.4 (`InterVariable.woff2` from the release archive's `web/` directory and `LICENSE.txt` as `OFL.txt`; VERIFY AT IMPLEMENTATION the version, the archive layout and whether the licence names a Reserved Font Name). The file ships unmodified (Q-D2); subset it only if its size is measured as a problem, recording the command and both digests.
- Checksum: verify the downloaded archive against the SHA-256 digest GitHub publishes for the release asset, then record `sha256sum InterVariable.woff2` in `src/styles/fonts/SHA256SUMS` together with the release tag and the archive's digest; a unit test `test/font-checksum.test.ts` (`givenCommittedFont_whenHashed_thenMatchesRecordedChecksum`) hashes the committed file with `node:crypto` so a changed binary fails CI. Record the font in `docs/dependency-review.md` (it is not an npm package, so the lock-file licence check and the image SBOM do not cover it).
- Loading: `localFont({ src: './fonts/InterVariable.woff2', weight: '100 900', style: 'normal', display: 'swap', variable: '--hr-font-inter', fallback: ['system-ui', 'Segoe UI', 'Roboto', 'Arial', 'sans-serif'] })` in `src/styles/fonts.ts` (VERIFY AT IMPLEMENTATION the option names in Next.js 16.5's `next/font/local`).
- CSP: the production policy already has `font-src 'self'`; the file is served from `/_next/static/media/` on the dashboard origin, so no change is needed. `next/font` emits its `@font-face` rules into the bundled CSS file and a `<link rel="preload" as="font">`, both allowed by `style-src 'self'` and `font-src 'self'`; VERIFY AT IMPLEMENTATION in the built image that it injects no `<style>` element without the nonce (the zero-violation e2e check of H.2 proves it).

### H.4 `lucide-react` admission checklist (AGENTS.md §4.1, plan §12)

Before F.4 adds it, record in `docs/dependency-review.md` (row format of "Direct dependencies"; `scripts/check-dependency-records.py` requires a row with the package and its exact version) and, because ADR-038 lists the runtime dependencies, append "Amendment (step F.4, YYYY-MM-DD)" to ADR-038 (Q-D1):

1. Identity: npm `lucide-react`, repository `github.com/lucide-icons/lucide`, site lucide.dev; publisher and maintainers on npm.
2. Version: the newest stable release on the admission date, pinned exactly; no pre-release.
3. Peer range: `react` accepts 19.3.1 (`npm ls --all` exits 0, no `overrides`, no `legacy-peer-deps`).
4. Runtime fit: icons render in Server Components without `'use client'`, emit no `style` attribute, and set `aria-hidden="true"` on decorative icons (or the wrapper sets it); verify in a build.
5. Footprint: dependencies (expected none), `hasInstallScript` absent, unpacked size noted, only the named icons are imported (tree-shaken; the bundle grows by the icons of D only).
6. Licence: ISC (on the runtime allowlist of `scripts/check-frontend.py` rule 10); its notice ships with the package.
7. Advisories: OSV, GitHub Security Advisories and the project's security policy; `node scripts/audit-gate.mjs` passes.
8. Provenance: `npm audit signatures` verifies its registry signature (and provenance attestation, if published); `resolved` on `https://registry.npmjs.org/` with a `sha512` integrity (`scripts/check-frontend.py`).
9. Icon names: every name in section D exists in that version (several were renamed in past releases); fix the list in this document if not.
10. Alternative recorded: copy the few SVGs (ISC permits it with the notice) if the package fails any item.

### H.5 Tests that F.4–F.7 add for this design

- Unit (`node:test`): `lib/time.ts` (`givenInstantFiftyNineSecondsAgo_whenFormattedRelative_thenJustNow`, `givenInstantTwoDaysAgo_whenFormattedRelative_thenTwoDaysAgo`, `givenInstantEightDaysAgoSameYear_whenFormattedRelative_thenDayAndMonth`, `givenUtcInstant_whenFormattedForServer_thenExactUtcText`); `lib/labels.ts` (`givenEveryDeliveryStatus_whenLabelled_thenTextStatusColourAndGlyph`, `givenUnknownErrorCode_whenLabelled_thenRawCodeAndUnrecognised`); the font checksum test of H.3; `permissions.ts` capability-loss lists (`givenAdminLoweredToDeveloper_whenLostCapabilitiesListed_thenMatchesRoleMatrix`).
- Playwright: zero CSP violations per page (H.2), axe per page (plan), the drawer and dialog focus tests, the 320 px reflow test (G).

---

## I. Open questions for the maintainer (decided 2026-12-08)

| # | Question | Decision (maintainer, 2026-12-08) |
|---|---|---|
| Q-D1 | ADR-038 limits runtime dependencies to five packages; D-UI4 adds `lucide-react`. | Amend ADR-038 in F.4 with a dated amendment, in the same PR as the H.4 admission record. |
| Q-D2 | Inter's official 4.x release appears to ship only the full `InterVariable.woff2`, not a Latin subset (VERIFY AT IMPLEMENTATION); a subset is a derived file whose checksum is no longer the release's. | Ship the official file unmodified (checksum traceable to the release; cached immutably by `/_next/static`). Subset only if its size is measured as a problem, recording the command, the source digest and the output digest. |
| Q-D3 | Plan §5.2 says `lib/format.ts` formats "dates in the user's locale"; this document fixes `en-GB` patterns in the user's time zone (section F.4). | Fixed `en-GB` patterns in the user's time zone. F.4 updates the §5.2 wording. |
| Q-D4 | Unverified users are sent to `/verify-email` from every dashboard route (F.4 H.1), yet A.7 lets them delete their account. | Exempt `/account` from the redirect; `/verify-email` links to it ("Delete account", E.2). F.4 updates the F.4 H.1 wording. |
| Q-D5 | Keyset lists have only `nextCursor`; a "Previous page" needs a cursor trail in the URL, which can exceed the 512-character `returnTo` limit (plan §5.4). | No "Previous page": keyset lists show "Next page" and "First page"; the browser's Back returns to the previous page. Offset lists (endpoints, subscriptions) keep "Previous page". |
| Q-D6 | The deliveries endpoint filter and the audit project filter need choice lists from `GET …/endpoints?size=100` and `GET …/projects`, calls §6 does not list for those routes. | Allow the two extra reads (no API change); a project with more than 100 endpoints falls back to a UUID text field. F.6 and F.7 add the calls to the §6 rows. |
| Q-D7 | `errorCode` and `lastErrorCode` are free strings in `docs/openapi.yaml`, so F.6 H.2's "legend from the OpenAPI enums" has no enum to use. | A separate backend contract PR documents the code list in `docs/openapi.yaml` from the backend's constants; until it lands, F.6 uses the legend of section F and shows unknown codes raw. |
| Q-D8 | D-UI5 makes every list timestamp focusable for its tooltip: up to 100 extra tab stops on a full page. | Keep as decided; the F.9 keyboard review measures it (alternative then: exact time only on detail pages, visually hidden in lists). **Refined in F.9 (2026-12-10, accessibility review A10):** the review found a full list's times (up to 100, more with a row's second time) between the keyboard user and the pager, so list timestamps are no longer Tab stops. Each keeps its relative text, with the exact local and UTC time after it as visually hidden text for screen readers and in a tooltip on hover (dismissible with Escape, WCAG 1.4.13); each list has one "Show exact times" button above it (`ExactTimes`), which switches its times to exact local and UTC text for sighted keyboard users. A `TruncatedText` value is focusable and described only when it is actually cut (or its description says more than its text), measured in the browser. |
