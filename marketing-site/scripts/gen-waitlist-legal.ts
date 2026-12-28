// Consent and mail-template versions of the waitlist (plan 11.9, PRIV-1 mechanism; ADR-042 MW-Q16).
// Reads legal/notices.json and the archived texts it names, fails when a consent text, the statement of the
// form's required box or a mail template no longer hashes to its registered value (so an edit forces a new version), checks the
// templates' shape (only the known placeholders; no remote resource, image, script or tracking link,
// plan PRIV-6; the sender's name and postal address in both parts), and writes worker/src/legal.generated.ts, the Worker's copy of the registry.
// With --check it writes nothing and fails when the committed module differs; with --dist it also
// checks that the built waitlist form shows exactly the current consent text and statement.
// Usage (from marketing-site/): node scripts/gen-waitlist-legal.ts [--check] [--dist dist]
import { createHash } from 'node:crypto';
import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { codeBlocks, visibleBlocks } from './lib/text.ts';

export interface Notice {
  version: string;
  placeholder: boolean;
  accepting: boolean;
  consentFile: string;
  consentSha256: string;
  privacyTarget: string;
  purposes: string[];
}

export interface Form {
  version: string;
  placeholder: boolean;
  /** The statement of the form's required box; the first form had none. */
  statementFile?: string;
  statementSha256?: string;
}

export interface Template {
  version: string;
  kind: 'confirm' | 'beta_update';
  placeholder: boolean;
  file: string;
  sha256: string;
}

export interface Registry {
  currentNotice: string;
  currentForm: string;
  forms: Form[];
  notices: Notice[];
  templates: Template[];
  currentTemplates: Record<'confirm' | 'beta_update', string>;
}

export interface ParsedTemplate {
  subject: string;
  text: string;
  html: string;
}

const VERSION = /^[a-z0-9][a-z0-9-]{0,31}$/;
const TOKENS = new Set(['{productName}', '{confirmUrl}', '{manageUrl}', '{senderName}', '{postalAddress}']);
const PURPOSES = new Set(['waitlist', 'waitlist+design_partner']);

export function sha256Hex(text: string): string {
  return createHash('sha256').update(text, 'utf8').digest('hex');
}

/** The text of a notice or statement file, without the one final newline. */
export function consentText(file: string): string {
  return file.endsWith('\n') ? file.slice(0, -1) : file;
}

/** The paragraphs of a consent text, as the form shows them. */
export function consentParagraphs(text: string): string[] {
  return text.split('\n\n');
}

/** A paragraph is one line without space around it, so the page can show the registered text exactly. */
const isParagraph = (text: string): boolean => text !== '' && !/[\n\r\t]| {2}/.test(text) && text.trim() === text;

/** A template file: "Subject: ..." on the first line, then a "--- text" and a "--- html" section. */
export function parseTemplate(file: string): ParsedTemplate {
  const match = /^Subject: ([^\n]+)\n--- text\n([\s\S]*?)\n--- html\n([\s\S]*?)\n?$/.exec(file);
  if (match === null) throw new Error('not "Subject:", "--- text" and "--- html" sections');
  return { subject: match[1]!, text: match[2]!, html: match[3]! };
}

export function templateProblems(kind: Template['kind'], parsed: ParsedTemplate): string[] {
  const problems: string[] = [];
  const all = `${parsed.subject}\n${parsed.text}\n${parsed.html}`;
  for (const token of all.match(/\{[A-Za-z]+\}/g) ?? []) if (!TOKENS.has(token)) problems.push(`unknown placeholder ${token}`);
  if (/\{(?:confirmUrl|manageUrl)\}/.test(parsed.subject)) problems.push('a link in the subject');
  for (const part of ['text', 'html'] as const) {
    if (!parsed[part].includes('{manageUrl}')) problems.push(`no manage link in the ${part} part`);
    const confirm = parsed[part].includes('{confirmUrl}');
    if (kind === 'confirm' && !confirm) problems.push(`no confirmation link in the ${part} part`);
    if (kind !== 'confirm' && confirm) problems.push(`a confirmation link in a ${kind} template`);
  }
  // No remote resource, image, script, style or tracking (plan PRIV-6): every link is a placeholder.
  if (/<(?:img|link|script|style|iframe|object|embed|video|audio|source|svg|form|input)\b|\s(?:src|srcset|background|style|on[a-z]+)\s*=|url\(/i.test(parsed.html)) problems.push('a remote resource, image, script or style in the HTML part');
  for (const href of parsed.html.matchAll(/\shref\s*=\s*"([^"]*)"/gi)) if (!/^\{(?:confirmUrl|manageUrl)\}$/.test(href[1]!)) problems.push(`a link that is not a placeholder: ${href[1]}`);
  if (/https?:\/\//i.test(all)) problems.push('a literal URL (links are rendered from placeholders only)');
  return problems;
}

/** Every part of a mail names who sends it and where that sender can be reached by post (MW.6). */
export function identityProblems(parsed: ParsedTemplate): string[] {
  return (['text', 'html'] as const).flatMap((part) => ['{senderName}', '{postalAddress}']
    .filter((token) => !parsed[part].includes(token)).map((token) => `no ${token} in the ${part} part`));
}

export function legalProblems(registry: Registry, read: (relative: string) => string | null): string[] {
  const problems: string[] = [];
  const versions = new Set<string>();
  const check = (version: string, what: string) => {
    if (!VERSION.test(version)) problems.push(`${what} ${version}: a version is 1 to 32 characters of a-z, 0-9 and -`);
    if (versions.has(version)) problems.push(`${what} ${version}: duplicate version`);
    versions.add(version);
  };
  for (const form of registry.forms) {
    check(form.version, 'form');
    if (form.statementFile === undefined) continue;
    const text = read(form.statementFile);
    if (text === null) problems.push(`form ${form.version}: ${form.statementFile} is missing`);
    else if (sha256Hex(consentText(text)) !== form.statementSha256) problems.push(`form ${form.version}: ${form.statementFile} no longer hashes to its registered statementSha256; an edited statement needs a new form version`);
    else if (!isParagraph(consentText(text))) problems.push(`form ${form.version}: ${form.statementFile} is not one plain paragraph`);
  }
  const currentForm = registry.forms.find((form) => form.version === registry.currentForm);
  if (currentForm === undefined) problems.push(`current form ${registry.currentForm} is not listed`);
  else if (currentForm.statementFile === undefined) problems.push(`current form ${registry.currentForm} has no statement for its required box`);
  for (const notice of registry.notices) {
    check(notice.version, 'notice');
    const text = read(notice.consentFile);
    if (text === null) problems.push(`notice ${notice.version}: ${notice.consentFile} is missing`);
    else if (sha256Hex(consentText(text)) !== notice.consentSha256) problems.push(`notice ${notice.version}: ${notice.consentFile} no longer hashes to its registered consentSha256; an edited consent text needs a new notice version`);
    else if (!consentParagraphs(consentText(text)).every(isParagraph)) problems.push(`notice ${notice.version}: ${notice.consentFile} is not plain paragraphs separated by one empty line`);
    for (const purpose of notice.purposes) if (!PURPOSES.has(purpose)) problems.push(`notice ${notice.version}: unknown purpose ${purpose}`);
  }
  const current = registry.notices.find((notice) => notice.version === registry.currentNotice);
  if (current === undefined) problems.push(`current notice ${registry.currentNotice} is not listed`);
  else if (!current.accepting) problems.push(`current notice ${registry.currentNotice} does not accept submissions`);
  for (const template of registry.templates) {
    check(template.version, 'template');
    const text = read(template.file);
    if (text === null) {
      problems.push(`template ${template.version}: ${template.file} is missing`);
      continue;
    }
    if (sha256Hex(text) !== template.sha256) problems.push(`template ${template.version}: ${template.file} no longer hashes to its registered sha256; an edited template needs a new template version`);
    try {
      const parsed = parseTemplate(text);
      // A placeholder that is no longer current keeps its archived text; nothing renders it for real mail.
      const identity = !template.placeholder || Object.values(registry.currentTemplates).includes(template.version);
      for (const problem of [...templateProblems(template.kind, parsed), ...(identity ? identityProblems(parsed) : [])]) problems.push(`template ${template.version}: ${problem}`);
    } catch (error) {
      problems.push(`template ${template.version}: ${(error as Error).message}`);
    }
  }
  for (const kind of ['confirm', 'beta_update'] as const) {
    const version = registry.currentTemplates[kind];
    if (!registry.templates.some((template) => template.version === version && template.kind === kind)) problems.push(`current ${kind} template ${version} is not a ${kind} template`);
  }
  return problems;
}

export function renderModule(registry: Registry, read: (relative: string) => string | null): string {
  const notices = Object.fromEntries(registry.notices.map((notice) => [notice.version, {
    sha256: notice.consentSha256, accepting: notice.accepting, placeholder: notice.placeholder, purposes: notice.purposes,
  }]));
  const forms = Object.fromEntries(registry.forms.map((form) => [form.version, { placeholder: form.placeholder }]));
  const templates = Object.fromEntries(registry.templates.map((template) => [template.version, {
    kind: template.kind, placeholder: template.placeholder, ...parseTemplate(read(template.file) ?? ''),
  }]));
  return [
    '// Generated by scripts/gen-waitlist-legal.ts from legal/notices.json and the texts it names; do not edit.',
    '// The Worker accepts only these notice versions and the current form, and renders mail only from these templates.',
    `export const CURRENT_NOTICE = ${JSON.stringify(registry.currentNotice)};`,
    `export const CURRENT_FORM = ${JSON.stringify(registry.currentForm)};`,
    `export const FORMS: Readonly<Record<string, { placeholder: boolean }>> = ${JSON.stringify(forms, null, 2)};`,
    `export const NOTICES: Readonly<Record<string, { sha256: string; accepting: boolean; placeholder: boolean; purposes: readonly string[] }>> = ${JSON.stringify(notices, null, 2)};`,
    `export const TEMPLATES: Readonly<Record<string, { kind: 'confirm' | 'beta_update'; placeholder: boolean; subject: string; text: string; html: string }>> = ${JSON.stringify(templates, null, 2)};`,
    `export const CURRENT_TEMPLATES = ${JSON.stringify(registry.currentTemplates)} as const;`,
    '',
  ].join('\n');
}

/** The texts a built form must show, exactly and with their versions. */
export interface FormTexts {
  noticeVersion: string;
  consent: string;
  formVersion: string;
  statement: string;
}

/** The built pages that show the form must show the current consent text and the statement of its required box. */
export function consentPageProblems(pages: Record<string, string>, texts: FormTexts): string[] {
  const problems: string[] = [];
  const parts = [
    { what: 'consent text', attribute: 'data-consent-version', version: texts.noticeVersion, expected: consentParagraphs(texts.consent), kind: 'notice' },
    { what: 'statement of the required box', attribute: 'data-statement-version', version: texts.formVersion, expected: [texts.statement], kind: 'form' },
  ];
  for (const [page, html] of Object.entries(pages)) {
    if (!/<waitlist-form\b/.test(html)) continue;
    for (const { what, attribute, version, expected, kind } of parts) {
      const match = new RegExp(`<([a-z]+)\\b[^>]*\\s${attribute}="([^"]*)"[^>]*>[\\s\\S]*?</\\1>`).exec(html);
      if (match === null) {
        problems.push(`${page}: the waitlist form shows no ${what}`);
        continue;
      }
      // The element's text as the copy gates read it: tags parsed, not cut out, and entities decoded once.
      // That text leaves out <code> and <pre>, which these texts never have.
      const shown = visibleBlocks(match[0]).map((block) => block.text);
      if (match[2] !== version) problems.push(`${page}: the ${what} carries version ${match[2]}, not the current ${version}`);
      if (JSON.stringify(shown) !== JSON.stringify(expected) || codeBlocks(match[0]).length > 0) problems.push(`${page}: the ${what} differs from ${kind} ${version}; an edited text needs a new ${kind} version`);
    }
  }
  return problems;
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { check: { type: 'boolean', default: false }, dist: { type: 'string' } } });
  const site = path.resolve(import.meta.dirname, '..');
  const legal = path.join(site, 'legal');
  const registry = JSON.parse(readFileSync(path.join(legal, 'notices.json'), 'utf8')) as Registry;
  const read = (relative: string): string | null => {
    const file = path.resolve(legal, relative);
    return file.startsWith(legal + path.sep) && existsSync(file) ? readFileSync(file, 'utf8') : null;
  };
  const problems = legalProblems(registry, read);
  const target = path.join(site, 'worker', 'src', 'legal.generated.ts');
  if (problems.length === 0) {
    const module = renderModule(registry, read);
    if (values.check) {
      if (!existsSync(target) || readFileSync(target, 'utf8') !== module) problems.push('worker/src/legal.generated.ts differs from legal/notices.json: run node scripts/gen-waitlist-legal.ts');
    } else {
      writeFileSync(target, module);
    }
    if (values.dist !== undefined) {
      const { distPages } = await import('./lib/dist.ts');
      const current = registry.notices.find((notice) => notice.version === registry.currentNotice)!;
      const form = registry.forms.find((entry) => entry.version === registry.currentForm)!;
      problems.push(...consentPageProblems(distPages(path.resolve(values.dist)), {
        noticeVersion: current.version, consent: consentText(read(current.consentFile)!), formVersion: form.version, statement: consentText(read(form.statementFile!)!),
      }));
    }
  }
  if (problems.length > 0) {
    console.error(problems.map((problem) => `gen-waitlist-legal: ${problem}`).join('\n'));
    process.exitCode = 1;
  } else {
    console.log(`gen-waitlist-legal: OK (notice ${registry.currentNotice}, form ${registry.currentForm})`);
  }
}
