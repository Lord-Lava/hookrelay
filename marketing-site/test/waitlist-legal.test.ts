// The consent and mail-template registry of the waitlist (plan 11.9, PRIV-1 mechanism, PRIV-6 shape):
// an edited consent sentence or template fails until it gets a new version, templates carry only the
// known placeholders and no remote resource or tracking link, and the built form shows exactly the
// current consent sentence.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { describe, test } from 'node:test';
import {
  consentPageProblems, consentSentence, identityProblems, legalProblems, parseTemplate, renderModule, sha256Hex, templateProblems, type Registry,
} from '../scripts/gen-waitlist-legal.ts';

const SITE = path.resolve(import.meta.dirname, '..');
const LEGAL = path.join(SITE, 'legal');
const committed = (): Registry => JSON.parse(readFileSync(path.join(LEGAL, 'notices.json'), 'utf8')) as Registry;
const readCommitted = (relative: string): string | null => readFileSync(path.join(LEGAL, relative), 'utf8');

const TEMPLATE = 'Subject: Confirm your address for {productName}\n--- text\nConfirm: {confirmUrl}\nManage: {manageUrl}\n--- html\n<p><a href="{confirmUrl}">Confirm</a> <a href="{manageUrl}">Manage</a></p>\n';

describe('PRIV-1: versioned consent text', () => {
  test('givenCommittedRegistry_whenChecked_thenNoProblemAndGeneratedModuleUpToDate', () => {
    const registry = committed();
    assert.deepEqual(legalProblems(registry, readCommitted), []);
    assert.equal(readFileSync(path.join(SITE, 'worker', 'src', 'legal.generated.ts'), 'utf8'), renderModule(registry, readCommitted));
  });

  test('givenConsentTextEdited_whenBuilt_thenNoticeVersionMustChange', () => {
    const registry = committed();
    const notice = registry.notices[0]!;
    const edited = (relative: string) => (relative === notice.consentFile ? `${consentSentence(readCommitted(relative)!)} Edited.\n` : readCommitted(relative));
    const problems = legalProblems(registry, edited);
    assert.equal(problems.length, 1);
    assert.match(problems[0]!, /needs a new notice version/);
  });

  test('givenTemplateEdited_whenBuilt_thenTemplateVersionMustChange', () => {
    const registry = committed();
    const template = registry.templates[0]!;
    const edited = (relative: string) => (relative === template.file ? readCommitted(relative)!.replace('\n--- text\n', '\n--- text\nEdited.\n') : readCommitted(relative));
    assert.ok(legalProblems(registry, edited).some((problem) => /needs a new template version/.test(problem)));
  });

  test('givenNewNoticeVersionWithItsHash_whenChecked_thenAccepted', () => {
    const registry = committed();
    const sentence = 'A different consent sentence.';
    registry.notices.push({ ...registry.notices[0]!, version: 'n1', consentFile: 'notices/n1.txt', consentSha256: sha256Hex(sentence) });
    registry.currentNotice = 'n1';
    assert.deepEqual(legalProblems(registry, (relative) => (relative === 'notices/n1.txt' ? `${sentence}\n` : readCommitted(relative))), []);
  });

  const broken: [string, (registry: Registry) => void, RegExp][] = [
    ['duplicate version', (registry) => registry.forms.push(registry.forms[0]!), /duplicate version/],
    ['malformed version', (registry) => { registry.forms = ['F 1']; registry.currentForm = 'F 1'; }, /a version is 1 to 32 characters/],
    ['current notice not accepting', (registry) => { registry.notices[0]!.accepting = false; }, /does not accept submissions/],
    ['unknown current notice', (registry) => { registry.currentNotice = 'n9'; }, /is not listed/],
    ['unknown purpose', (registry) => { registry.notices[0]!.purposes = ['marketing']; }, /unknown purpose/],
    ['current template of another kind', (registry) => { registry.currentTemplates.confirm = registry.currentTemplates.beta_update; }, /is not a confirm template/],
  ];
  for (const [name, change, expected] of broken) {
    test(`givenRegistryWithProblem_whenChecked_thenRefused (${name})`, () => {
      const registry = committed();
      change(registry);
      assert.ok(legalProblems(registry, readCommitted).some((problem) => expected.test(problem)), name);
    });
  }
});

describe('PRIV-6: template shape', () => {
  test('givenPlainTemplate_whenChecked_thenNoProblem', () => {
    assert.deepEqual(templateProblems('confirm', parseTemplate(TEMPLATE)), []);
  });

  const cases: [string, string, RegExp][] = [
    ['remote image', TEMPLATE.replace('<p>', '<p><img src="{manageUrl}">'), /remote resource, image, script or style/],
    ['tracking pixel by style', TEMPLATE.replace('<p>', '<p style="background:url(x)">'), /remote resource, image, script or style/],
    ['tracking link', TEMPLATE.replace('href="{manageUrl}"', 'href="{manageUrl}?utm_source=mail"'), /a link that is not a placeholder/],
    ['literal URL', TEMPLATE.replace('Manage: {manageUrl}', 'Manage: {manageUrl} https://tracker.example/x'), /a literal URL/],
    ['unknown placeholder', TEMPLATE.replace('{productName}', '{firstName}'), /unknown placeholder \{firstName\}/],
    ['link in the subject', TEMPLATE.replace('for {productName}', '{confirmUrl}'), /a link in the subject/],
    ['no manage link', TEMPLATE.replace('Manage: {manageUrl}', 'Manage'), /no manage link in the text part/],
  ];
  for (const [name, file, expected] of cases) {
    test(`givenTemplateWithRemoteResourceOrTracking_whenChecked_thenRefused (${name})`, () => {
      assert.ok(templateProblems('confirm', parseTemplate(file)).some((problem) => expected.test(problem)), name);
    });
  }

  test('givenTemplateWithoutTheSendersNameOrPostalAddress_whenCurrentOrReviewed_thenRefused', () => {
    assert.deepEqual(identityProblems(parseTemplate(TEMPLATE)), [
      'no {senderName} in the text part', 'no {postalAddress} in the text part', 'no {senderName} in the html part', 'no {postalAddress} in the html part',
    ]);
    const missing = /no \{postalAddress\} in the html part/;
    // The archived first placeholders have neither: they may stay, but not become current again or count as reviewed.
    const current = committed();
    current.currentTemplates.confirm = 'confirm-t0-placeholder';
    assert.ok(legalProblems(current, readCommitted).some((problem) => missing.test(problem)));
    const reviewed = committed();
    reviewed.templates.find((template) => template.version === 'beta-update-t0-placeholder')!.placeholder = false;
    assert.ok(legalProblems(reviewed, readCommitted).some((problem) => missing.test(problem)));
  });

  test('givenConfirmationLinkInBetaUpdate_whenChecked_thenRefused', () => {
    assert.ok(templateProblems('beta_update', parseTemplate(TEMPLATE)).some((problem) => /a confirmation link in a beta_update template/.test(problem)));
  });

  test('givenFileWithoutSections_whenParsed_thenRefused', () => {
    assert.throws(() => parseTemplate('Hello'), /not "Subject:"/);
  });
});

describe('the built form', () => {
  const sentence = 'We will email you to confirm this address.';
  const page = (version: string, shown: string) => `<waitlist-form><p class="wl-small" data-consent-version="${version}">${shown}</p></waitlist-form>`;

  test('givenBuiltFormWithCurrentSentence_whenChecked_thenNoProblem', () => {
    assert.deepEqual(consentPageProblems({ 'early-access/index.html': page('n1', sentence), 'faq/index.html': '<p>no form</p>' }, 'n1', sentence), []);
  });

  test('givenSentenceWithEntitiesAndInlineMarkup_whenChecked_thenComparedAsTheReaderSeesIt', () => {
    const quoted = `You agree to "updates" & we'll email you.`;
    assert.deepEqual(consentPageProblems({ 'a.html': page('n1', 'You agree to <em>&quot;updates&quot;</em> &amp; we&#39;ll\n  email you.') }, 'n1', quoted), []);
    assert.match(consentPageProblems({ 'a.html': page('n1', `${sentence} <code>extra</code>`) }, 'n1', sentence)[0]!, /needs a new notice version/);
    // An entity encoded twice shows its code to the reader, so it is not the registered sentence.
    assert.match(consentPageProblems({ 'a.html': page('n1', 'You agree to &amp;quot;updates&amp;quot; &amp; we&#39;ll email you.') }, 'n1', quoted)[0]!, /needs a new notice version/);
  });

  test('givenBuiltFormWithEditedSentenceOrOldVersion_whenChecked_thenFails', () => {
    assert.match(consentPageProblems({ 'a.html': page('n1', `${sentence} Also.`) }, 'n1', sentence)[0]!, /needs a new notice version/);
    assert.match(consentPageProblems({ 'a.html': page('n0', sentence) }, 'n1', sentence)[0]!, /carries version n0/);
    assert.match(consentPageProblems({ 'a.html': '<waitlist-form></waitlist-form>' }, 'n1', sentence)[0]!, /shows no consent sentence/);
  });
});
