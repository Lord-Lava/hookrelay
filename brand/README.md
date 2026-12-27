# Brand registry

The single source of every brand-bearing value of the repository: the product name, the wordmark
text, the domain and hosts, the repository, the documentation site's title and description, the
marketing site's origin and description, the indexing flags, the sender name and sending subdomain,
and the design tokens (colour and typography first). The name, the domain and the mark are
**provisional** (maintainer decision 72); a rebrand is one change to this directory and one command,
plus the few asserted defaults outside it that the brand check then names (Rebrand procedure). The maintainer decided on 2026-12-15 that `brand/brand.json` is the single source (MW-Q04,
reading #73 together with #75; ADR-039's amendment of 2026-12-16).

Nothing here changes a wire identifier. The identifiers that keep their spelling, and the ones that
change later in their own approved product pull requests, are listed in `frozen-identifiers.json`.

## Files

| File | What it holds |
|---|---|
| `brand.json` | The brand values. Validated against `brand.schema.json` (JSON Schema 2020-12; `scripts/brand_registry.py` implements exactly the keywords the schema uses and refuses any other). |
| `frozen-identifiers.json` | Wire contracts, authentication identifiers, persisted and cryptographic bindings and internal identifiers that keep their spelling, each with its status, defining file, reason and rename plan (below). |
| `check-scope.json` | What the repository-wide brand check scans: the customer-visible roots, the generated outputs and the skipped paths, each skip with its reason. |
| `tokens/primitives.tokens.json` | Colour scales, font families, the type scale, weights, leading, tracking, space, radii, focus ring, durations, easings and breakpoints. Names are hue and step names, never brand names. |
| `tokens/theme.dark.tokens.json`, `tokens/theme.light.tokens.json` | The semantic colour roles of each theme as references to primitives. Dark is the default. |
| `tokens/contrast-pairs.json` | Every foreground and background pair a component may produce, with its WCAG 2.2 minimum (text 4.5:1, non-text 3:1). |
| `tokens/legacy-aliases.json` | The dashboard's custom-property names that differ from the registry's, each with the role it reads (Design tokens). |
| `tokens/docs-starlight.json` | The documentation site's colours: each variable of Starlight's colour scale mapped to a registry role or primitive per theme, how Starlight derives its other colour variables, and the site's contrast pairs (Design tokens). |
| `templates/` | The templates of the generated source modules. |
| `assets/fonts/` | The shared typefaces: Atkinson Hyperlegible Next and JetBrains Mono as Latin and Latin Extended variable subsets (WOFF2), their SIL OFL 1.1 licences, `SHA256SUMS` and `coverage.txt` (the code points each subset maps). Built, never edited (below). |
| `tools/fonts/` | How the typefaces are built: the pinned upstream sources (`SOURCES`), the code points (`unicode-ranges.txt`), the subset script and `build-fonts.sh`. |
| `generated/tokens.css`, `generated/tokens.json`, `generated/contrast.md` | Generated: the tokens as `--hr-*` custom properties, resolved per theme with every contrast ratio, and the contrast record as a table. |
| `test-fixtures/brand-matcher.json` | Matcher cases with a fictitious brand, run by both matchers (below). |

## Generated outputs

`python3 scripts/build-brand.py` writes every output; `--check` writes nothing and fails when a
committed output differs from a fresh build. CI runs `--check` in the Verify workflow's `checks`
job, so an edited output, or a registry change without its outputs, fails the pull request.

| Output | Consumer |
|---|---|
| `docs-site/src/brand.ts` | The documentation site's only brand module (D-DD29). Same exports as before the registry: `brand`, `origins`, `repositoryLinks`, `contacts`, `wireContract`, `applyBrandTokens`, `applyBrand`. The `wireContract` values come from `frozen-identifiers.json`. |
| `frontend/src/lib/brand.ts` | The dashboard's only brand module: titles, the sidebar and public-shell wordmark, copy, the audit log's system actor and the third-party notices heading. |
| `marketing-site/src/config/brand.ts` | The marketing site's only brand module: `brand` (`productName`, `wordmark`, `provisional`, `domain`, `github`), `indexing` and `siteOrigin`. `src/config/site.ts` re-exports it to the pages, the scripts and the waitlist Worker. |
| `backend/src/main/java/com/hookrelay/common/Brand.java` | `PRODUCT_NAME`: the webhook `User-Agent` (`<name>-Webhooks/1`), the email provider client's `User-Agent` and the default email product and sender name. The build refuses a `productName` that is not an RFC 9110 token (a name with a space), since it is the product token of both `User-Agent`s. |
| `config/keycloak/hookrelay-realm.local.json` | The local realm: the beta template rendered by `render()` of `deploy/keycloak/bin/render-realm.py` with the registry's name, `http://localhost:3001` and `verifyEmail` false. |
| `brand/generated/tokens.css`, `brand/generated/tokens.json`, `brand/generated/contrast.md` | The design tokens and their contrast record (below). |
| `frontend/src/styles/tokens.generated.css`, `frontend/src/styles/fonts/` | The dashboard's colours, font stacks and legacy names, and byte copies of `assets/fonts/` (its image's build context is `frontend/`). |
| `docs-site/src/styles/brand-tokens.css` | The documentation site's Starlight colour scale, resolved per theme. |

Values that live outside the generated files are **asserted** equal to the registry by
`scripts/check-brand.py`: the backend's `hookrelay.notification.email.product-name` and the
`from-name` default in `backend/src/main/resources/application.yml`, the `from-name` default of
`deploy/compose.email.yml` and the example in `deploy/.env.prod.example` (all `senders.fromName` or
`productName`); the documentation site's `launched` flag in `docs-site/src/launch.ts`
(`indexing.docs`); and the sending subdomain in all three rules of `check_notify_sender` in
`deploy/bin/deploy.sh`, including the subdomain production refuses under beta and staging
(`senders.subdomain`). They are edited by hand after a rebrand; the check names each one.

## Metadata values

| Field | Use | Consumer today |
|---|---|---|
| `domain`, `hosts.*` | The product's public hosts (`docs`, `api`, `app`, `auth` under the domain) | `docs-site/src/brand.ts` (`origins`) |
| `docs.siteTitle`, `docs.siteDescription` | The documentation site's title and default description | `docs-site/src/brand.ts` |
| `marketing.origin` | The marketing site's origin for canonical links, Open Graph, JSON-LD and `security.txt`. Never the product's domain or a subdomain of it (plan SEC-15; `registry_problems()` in `scripts/brand_registry.py` refuses one); a reserved `.invalid` name until the site's own domain is decided (MW.6) | `marketing-site/src/config/brand.ts` (`siteOrigin`) |
| `marketing.description` | The marketing site's default description where a page has none (meta, Open Graph, JSON-LD) | Asserted equal to the home page's description (`marketing-site/test/brand.test.ts`); every other page has its own |
| `indexing.docs`, `indexing.marketing` | Whether each site may be indexed. Both `false` until the naming decision; each is flipped once, in its own reviewed change (DD.6; MW-D22 at MW.9) | `indexing.docs` is asserted equal to `docs-site/src/launch.ts`, so the DD.6 change flips both (`launch.ts` itself is left untouched here: the docs deploy guard accepts a launch erratum only as that file's one-line change against the release tag); `indexing.marketing` is the `indexing` export of `marketing-site/src/config/brand.ts` |
| `senders.fromName`, `senders.subdomain` | Every sender's display name; the first label of every sending domain (`notify.<domain>` in production, `notify.<environment>.<domain>` on the beta and staging hosts) | Asserted (above); Keycloak's SMTP sender name |
| `contacts.supportMailbox`, `github.*` | The support address's local part on the domain; the public repository | `docs-site/src/brand.ts`; `github.*` also `marketing-site/src/config/brand.ts`, for the link to the repository's private vulnerability reporting form |

Open Graph and JSON-LD need no fields of their own: the site name and the organisation name are
`productName`, the URL is the site's origin and the description is the site's description.

Keycloak reads the registry at deploy time: `deploy/keycloak/realm/hookrelay-realm.json` carries the
token `@BRAND_PRODUCT_NAME@` in the realm's `displayName` and in the client names of
`hookrelay-dashboard` and `hookrelay-backend-admin`, which `render-realm.py` replaces with
`productName`; `deploy/keycloak/bin/configure-realm.sh` sets the SMTP sender's display name
(`fromDisplayName`) to `senders.fromName`. Keycloak SMTP stays off unless an operator enables it
(`KEYCLOAK_SMTP_ENABLED`, default `false`); nothing here enables it. `scripts/check-keycloak-realm.py`
checks the token in the template and the registry's name in the local file (rule `brand-names`).

## Frozen and migrating identifiers

Each entry of `frozen-identifiers.json` has a status:

- **frozen**: never renamed without its compatibility plan (`renamePlan`). The API key prefix
  `hr_live_` (MW-Q03.5: the stored hash covers the whole key), the Standard Webhooks headers and
  `whsec_`, and every persisted or cryptographic binding (the AES-GCM associated-data labels, the
  email budget's advisory-lock label, the audit GUC and trigger functions, the backup stanza,
  container and dump names, the broker topology, the database and Compose names; MW-Q03.7). The
  invitation prefix `hri_` and the `__Host-hr_` cookie family are frozen as recommended and marked
  `pending` until the maintainer decides MW-Q03.6.
- **migrating**: decided to change, in separate product pull requests that this registry does not
  perform: the problem-type namespace `urn:hookrelay:problem:` (MW-Q03.1: a `code` member, then
  `about:blank`), both challenge realms (MW-Q03.2), the Keycloak realm id and client, mapper and
  policy names (MW-Q03.3: first de-hard-code the realm path, rename at the auth-host move) and the
  webhook `User-Agent` `HookRelay-Webhooks/1` (MW-Q03.4: kept for v0.4.0, changes with
  `productName` in the rebrand release, with advance notice to customers). Until each lands, the
  brand check accepts the current spelling by exact token. Removing an entry is part of the pull
  request that migrates it.
- **internal**: never leaves the system (dashboard-internal keys, Keycloak's default role).

`internalPatterns` names three internal namespaces as patterns: the `HOOKRELAY_*` environment
variables, the `com.hookrelay` Java package and the backend's `hookrelay.*` configuration tree.

An exact spelling is accepted only as a whole token: `hookrelay-dashboard` is accepted,
`hookrelay-dashboardsuite` is not, and the realm id is accepted only as `/realms/hookrelay` and
`"realm": "hookrelay"`, never bare. `scripts/check-brand.py` also fails when an entry's
`definedIn` file no longer contains its value as a whole token (the same rule), so the list
cannot go stale silently.

## The repository-wide brand check

`python3 scripts/check-brand.py` (Verify, `checks` job) fails on the product name or its domain in
any spelling (any letter case; split by separators, Unicode hyphens and dashes, entities, invisible
characters, opening or closing tags, HTML or JSX comments or a line break; the joined forms inside
identifiers) in a root of `check-scope.json`, outside the generated
outputs, the reasoned skips and the accepted identifiers. The names come from the registry (the
product name, the short name, the wordmark and the contract sources' spelling, and both domains), so
the check follows a rebrand. The matcher is the documentation site's (`docs-site/scripts/check-brand.ts`,
D-DD29), ported to `scripts/brand_registry.py`; both run `test-fixtures/brand-matcher.json` in their
unit tests. Both decode HTML entities and Java or JavaScript source escapes (`\u200b`, `\u{57}`)
before matching.

Accepted gaps, by D-DD29's design: a name that runs on into a lower-case letter is a longer word,
not the name (a plural such as `AcmeWidgets` in the fixture, or `AcmeWidgeted`), and a joined form
that is not canonical (PascalCase, camelCase, all lower or all upper case) inside an identifier,
such as `fooAcmewidget`, is not caught. Review catches these; the fixture records the first. A
split by visible text (a word between two tags or comments) is not a spelling of the name and is
not reported.

Roots: `docs-site/`, `frontend/src/`, `frontend/public/`, `frontend/scripts/`, `marketing-site/`,
the email templates (`backend/src/main/java/com/hookrelay/notification/template/`), `deploy/keycloak/realm/` and
`config/keycloak/`. Not checked: the engineering documentation under `docs/`, backend internals,
deployment scripts and tests, which name the product as an internal identifier or in prose that no
customer sees; binary files (images and fonts carry no copy the check can read; a screenshot is
regenerated after a rebrand).

To add a customer-visible string that names the product, read it from the generated module of that
surface. A new skip needs a path inside a root and a reason; a new wire identifier needs an entry in
`frozen-identifiers.json` with its status, defining file, reason and rename plan.

## The rebrand rehearsal

`python3 scripts/build-brand.py --rehearse` (Verify, `checks` job, so it runs on every pull request,
every push to `main` and the weekly schedule, and therefore on every change to `brand/`) swaps every
brand value for a sentinel, builds every output and renders the beta realm, and fails on any
spelling of the current brand outside the accepted identifiers, on a registry field the swap misses,
and on any token output the brand changes. The documentation site's own rebrand test
(`docs-site/scripts/rebrand-test.ts`) builds the whole site with a sentinel brand in its gates.

The email templates are rehearsed in the backend's unit tests: `EmailTemplatesTest` renders every
template with the sentinel as the email `product-name` and fails on any spelling of the current
name in the subject, the text or the HTML.

Not covered yet (a deviation from MW.1's acceptance criterion 3, for the maintainer to confirm): a
full build of the dashboard under a sentinel brand. The dashboard's source holds no brand string
outside its generated module (the brand check) and the module follows the registry (the rehearsal);
its unit and end-to-end tests read the module.

## Design tokens

Format: a minimal subset of the Design Tokens Community Group format (`$value`, `$type`,
`$description` and `{alias}` references; the published version of the format was not checked when
this was written, and colours and dimensions are CSS strings). Types: `color` (lower-case
`#rrggbb`), `fontFamily`, `dimension` (`px`, `rem`, `em` or `clamp()`), `number`, `fontWeight`,
`duration` (`ms`) and `cubicBezier`.

CSS names: a colour scale drops its category (`color.neutral.950` is `--hr-neutral-950`), every
other token is its path with hyphens (`--hr-font-sans`, `--hr-color-surface-page`). `--hr-` is the
dashboard's internal namespace. `generated/tokens.css` puts the primitives on `:root`, the dark
theme on `:root` and `:root[data-theme='dark']`, the light theme under `:root[data-theme='light']`
and, for `:root[data-theme='system']`, under `prefers-color-scheme: light`; durations are `0ms` under
`prefers-reduced-motion: reduce`. Breakpoints are in the JSON only.

Gates (the build stops on any): a known type and a valid value for every token, every alias naming
a primitive, both themes defining the same roles, every role a colour, every legacy alias naming a
role of both themes and none named like a registry property, every pair of `contrast-pairs.json` at
or above its minimum in both themes, and no brand string in a token file. `generated/contrast.md`
records every pair with its ratio in both themes and the lowest ratio per theme and kind.

The values are those of the marketing site's Datasheet direction, which the dashboard's dark-first
palette shares: the same primitives and the dashboard's full status sets (success, warning, danger,
info and neutral, each with `-bg`, `-border` and `-banner-bg` under `color.status`; `info` is the
dashboard's Queued state and its banners). The dashboard token step (MW-Q24, 2026-12-16) added the
roles only the dashboard had, with the dashboard's values: `color.text.error` and
`color.text.on-danger`, `color.border.invalid`, `color.danger.fill` and `fill-hover`,
`color.disabled.*`, `color.nav.current-*`, `color.tooltip.*` and `color.status.banner-link`, and the
dashboard's contrast pairs that the marketing record did not hold (their `use` starts with
`dashboard:`). It also raised the dark `color.surface.overlay` from `neutral-850` to `neutral-900`,
the dashboard's reviewed value: dialogs and popovers hold hovered items, whose fill
(`color.surface.hover`, `neutral-850`) must differ from the overlay. The marketing site defines that
role and uses it for its menu; its interim token file still holds `neutral-850`, so its move to the
registry either takes `neutral-900` with it, or gives the dashboard a role of its own (such as
`color.surface.popover`). The dashboard's backdrop and shadows stay in its
own stylesheet, as the marketing site keeps its own (values a surface owns), but they mix the
registry's colours through `var()`, so a palette change reaches them.

`legacy-aliases.json` lists the dashboard's custom-property names that differ from the registry's
(`color-page` reads `color.surface.page`, `status-success-text` reads `color.status.success`, and so
on; MW-D19 keeps the dashboard's names); its other colour names equal a registry property already.
One former dashboard name was not kept: `--hr-color-surface-sunken` is the registry's darker figure
plate, so the dashboard's code, JSON, skeleton and hover fills now read `--hr-color-surface-hover`.

Adoption (MW-Q24, 2026-12-16): the dashboard reads every colour and both font stacks from the
registry (`frontend/src/styles/tokens.generated.css`, design section C of `docs/design/dashboard.md`);
the documentation site reads its colours (below); the marketing site still has its own copy of
the tokens (below).

The documentation site keeps Starlight's theme mechanism (its default follows the system) and maps
Starlight's colour scale to registry roles in `tokens/docs-starlight.json`: white, the grey steps and
black to the neutral roles, the accent scale to the accent and link roles, and the orange, green, blue
and red scales of asides and banners to the warning, success, info and danger sets. The purple of
Starlight's tips stays Starlight's, since the registry has no such hue. The gates resolve every
mapped role in both themes and check the site's pairs (headings, body, secondary text, links, the
sidebar's current page, inline code, aside titles and text on their tints, the release banner, focus
and rules), and the site's axe suite checks every built page in light and dark. Its typefaces wait:
the documentation performance budget admits no web font (`docs/DEVELOPER_DOCS_PLAN.md` Section 10).

## Typefaces

`font.sans` and `font.mono` name **Atkinson Hyperlegible Next** 2.001 and **JetBrains Mono** 2.304,
each followed by its size-adjusted fallback face (`Atkinson Fallback`, `JetBrains Mono Fallback`)
and the system stacks. `assets/fonts/` holds the self-hosted files every surface serves: variable
WOFF2 subsets for Latin and Latin Extended (`tools/fonts/unicode-ranges.txt`), the sans limited to
weights 400 to 800 with `tnum` and `case` kept, the mono to 400 to 600 with its ligature features
removed, and both SIL OFL 1.1 licences (no Reserved Font Name).

`brand/tools/fonts/build-fonts.sh` rebuilds them from the pinned upstream files of
`tools/fonts/SOURCES` (each refused unless its SHA-256 matches), with Debian 13's signed
`python3-fonttools` and `python3-brotli` in the digest-pinned `python:3.13-slim` image, the second
container without network, and a fixed `SOURCE_DATE_EPOCH`, so a rebuild gives the same bytes. These
are the pins, image, packages and subset script of the marketing site's MW.2 subsets (decision 133),
and the output is byte for byte its files (checked on 2026-12-16 with two runs). The admission record
is in `docs/dependency-review.md` ("Shared typefaces").

The token gates of `scripts/build-brand.py` also check the typefaces: every file `SHA256SUMS`
records must have that SHA-256, and no other file may sit beside them, so a changed or added font
fails the build before any surface copies it.

## The marketing site

`marketing-site/` landed after this registry, which took four steps; steps 1, 3 and 4 landed with it:

1. `scripts/build-brand.py` writes `marketing-site/src/config/brand.ts`, the site's only brand module,
   with the export shape the site had (`siteOrigin` from `marketing.origin`) and `indexing.marketing`,
   which ties its robots meta, its robots header and its `llms.txt` (MW-D22). The site generates that
   index (`marketing-site/scripts/llms-txt.ts`) with the home page's description as the summary, which
   must equal `marketing.description` (its `test/brand.test.ts`), and publishes it only while its flag is
   `true`. `check-scope.json` lists the module under `generated`.
2. **Open:** the site replaces its interim token file with `brand/generated/tokens.css` (copied by the
   build step or imported), keeping in its own CSS only what a surface owns: layout widths, section
   gaps, control heights, shadows, the backdrop and the motion pause control. Its contrast test then
   reads the generated file or `generated/tokens.json`. It is a change of its own because it replaces
   the site's token layer and changes one value: every role both files define resolves to the same
   colour today, except the dark `color.surface.overlay` (Design tokens, above), which the site's menu
   uses, so its visual baselines (`marketing-site/e2e/visual/`) need a review.
3. `check-scope.json` holds the site's reasoned skips: build output, the verbatim copies of the
   contract sources (`contract/`) and the list of their repository paths (`contract-ref.json`).
4. The rehearsal builds the site's module under the sentinel brand, and the site's own rebrand test
   (`marketing-site/scripts/rebrand-test.ts`) builds the whole site under it in its gates.

The registry holds what an `llms.txt` index (MW-Q30, decided 2026-12-16: generated at build time and
published on each site at its public launch, only while that site's indexing flag is true) needs: the
product name, each site's description (`docs.siteDescription`, `marketing.description`), the origins
(the docs host and `marketing.origin`) and the indexing flags. The documentation site generates its
index from `docs.siteTitle`, `docs.siteDescription` and the docs host through its brand module
(`docs-site/scripts/llms-txt.ts`) and publishes it only in an indexable build (`docs-site/src/launch.ts`
and the build's `release.json`; `indexing.docs` records the same launch for the registry). The
marketing site reads its values through its own generated module (step 1 above).

## Rebrand procedure

1. Edit `brand.json` (never `contractSources`, which follows `docs/openapi.yaml` and
   `docs/receiving-webhooks.md`).
2. `python3 scripts/build-brand.py`, then `python3 scripts/check-brand.py` and
   `python3 scripts/build-brand.py --rehearse`.
3. Update the asserted values that `check-brand.py` reports (`asserted-value` lines): the
   `product-name` and the `from-name` default in `backend/src/main/resources/application.yml`, the
   `from-name` default in `deploy/compose.email.yml` and `HOOKRELAY_EMAIL_FROM_NAME` in
   `deploy/.env.prod.example`, and, if `senders.subdomain` changed, `check_notify_sender` in
   `deploy/bin/deploy.sh`. Rerun the check until it passes, then run every surface's tests and the
   documentation site's rebrand test.
4. The backend's documentation tests then fail until the contract texts that quote the
   `User-Agent` follow: announce the new `User-Agent` to customers first (MW-Q03.4).
5. An existing Keycloak realm is not re-imported: change its `displayName` and client names with a
   change script (`deploy/keycloak/changes/README.md`).
6. Regenerate the screenshots that show the name.

Domains, sender domains, the issuer host and the repository name move in the rebrand release with
their own compatibility plans; they are not a registry edit alone.
