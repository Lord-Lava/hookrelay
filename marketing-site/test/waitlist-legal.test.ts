// The consent and mail-template registry of the waitlist (plan 11.9, PRIV-1 mechanism, PRIV-6 shape):
// an edited consent sentence or template fails until it gets a new version, templates carry only the
// known placeholders and no remote resource or tracking link, and the built form shows exactly the
// current consent sentence.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { describe, test } from 'node:test';
import {
  consentPageProblems, consentText, identityProblems, legalProblems, parseTemplate, renderModule, sha256Hex, templateProblems, type Registry,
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
    const edited = (relative: string) => (relative === notice.consentFile ? `${consentText(readCommitted(relative)!)} Edited.\n` : readCommitted(relative));
    const problems = legalProblems(registry, edited);
    assert.equal(problems.length, 1);
    assert.match(problems[0]!, /needs a new notice version/);
  });

  test('givenStatementOfTheRequiredBoxEdited_whenBuilt_thenFormVersionMustChange', () => {
    const registry = committed();
    const { statementFile } = registry.forms.find((form) => form.version === registry.currentForm)!;
    const problems = legalProblems(registry, (relative) => (relative === statementFile ? 'I am 16 or older.\n' : readCommitted(relative)));
    assert.equal(problems.length, 1);
    assert.match(problems[0]!, /needs a new form version/);
  });

  test('givenTextThatThePageCouldNotShowExactly_whenChecked_thenRefused', () => {
    for (const text of ['One.\n\n\nTwo.', 'One.\nTwo.', ' One.', 'One.\n\n', 'One  two.']) {
      const registry = committed();
      const notice = registry.notices.find((entry) => entry.version === registry.currentNotice)!;
      notice.consentSha256 = sha256Hex(text);
      const problems = legalProblems(registry, (relative) => (relative === notice.consentFile ? `${text}\n` : readCommitted(relative)));
      assert.ok(problems.length === 1 && /not plain paragraphs/.test(problems[0]!), JSON.stringify([text, problems]));
    }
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
    registry.notices.push({ ...registry.notices.at(-1)!, version: 'n1', consentFile: 'notices/n1.txt', consentSha256: sha256Hex(sentence) });
    registry.currentNotice = 'n1';
    assert.deepEqual(legalProblems(registry, (relative) => (relative === 'notices/n1.txt' ? `${sentence}\n` : readCommitted(relative))), []);
  });

  const broken: [string, (registry: Registry) => void, RegExp][] = [
    ['duplicate version', (registry) => registry.forms.push(registry.forms[0]!), /duplicate version/],
    ['malformed version', (registry) => { registry.forms.push({ version: 'F 1', placeholder: true }); }, /a version is 1 to 32 characters/],
    ['current notice not accepting', (registry) => { registry.notices.find((notice) => notice.version === registry.currentNotice)!.accepting = false; }, /does not accept submissions/],
    ['a current form without a statement', (registry) => { registry.currentForm = 'f1'; }, /has no statement/],
    ['unknown current form', (registry) => { registry.currentForm = 'f9'; }, /is not listed/],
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
  const texts = { noticeVersion: 'n1', consent: 'We will email you to confirm this address.\n\nYou can delete your data at any time.', formVersion: 'f2', statement: 'I am 18 or older.' };
  const paragraphs = '<p>We will email you to confirm this address.</p><p>You can delete your data at any time.</p>';
  const page = (change: { notice?: string; form?: string; consent?: string; statement?: string } = {}) => ({ 'a.html':
    `<waitlist-form><label data-statement-version="${change.form ?? 'f2'}"><input type="checkbox"><span>${change.statement ?? texts.statement}</span></label>`
    + `<div class="wl-consent" data-consent-version="${change.notice ?? 'n1'}">${change.consent ?? paragraphs}</div></waitlist-form>` });

  test('givenBuiltFormWithTheCurrentTexts_whenChecked_thenNoProblem', () => {
    assert.deepEqual(consentPageProblems({ ...page(), 'faq/index.html': '<p>no form</p>' }, texts), []);
  });

  test('givenTextWithEntitiesAndInlineMarkup_whenChecked_thenComparedAsTheReaderSeesIt', () => {
    const quoted = { ...texts, consent: `You agree to "updates" & we'll email you.` };
    assert.deepEqual(consentPageProblems(page({ consent: '<p>You agree to <em>&quot;updates&quot;</em> &amp; we&#39;ll\n  email you.</p>' }), quoted), []);
    assert.match(consentPageProblems(page({ consent: `${paragraphs}<p><code>extra</code></p>` }), texts)[0]!, /needs a new notice version/);
    // An entity encoded twice shows its code to the reader, so it is not the registered text.
    assert.match(consentPageProblems(page({ consent: '<p>You agree to &amp;quot;updates&amp;quot; &amp; we&#39;ll email you.</p>' }), quoted)[0]!, /needs a new notice version/);
  });

  const wrong: [string, Record<string, string>, RegExp][] = [
    ['an edited paragraph', page({ consent: paragraphs.replace('at any time', 'soon') }), /consent text differs from notice n1/],
    ['a missing paragraph', page({ consent: '<p>We will email you to confirm this address.</p>' }), /consent text differs from notice n1/],
    ['joined paragraphs', page({ consent: `<p>${texts.consent}</p>` }), /consent text differs from notice n1/],
    ['an earlier notice version', page({ notice: 'n0' }), /carries version n0/],
    ['an edited statement', page({ statement: 'I am 16 or older.' }), /required box differs from form f2/],
    ['an earlier form version', page({ form: 'f1' }), /carries version f1/],
  ];
  for (const [name, pages, expected] of wrong) {
    test(`givenBuiltFormThatDiffers_whenChecked_thenFails (${name})`, () => {
      const problems = consentPageProblems(pages, texts);
      assert.equal(problems.length, 1, JSON.stringify(problems));
      assert.match(problems[0]!, expected);
    });
  }

  test('givenFormWithoutTheTexts_whenChecked_thenBothReported', () => {
    assert.deepEqual(consentPageProblems({ 'a.html': '<waitlist-form></waitlist-form>' }, texts), [
      'a.html: the waitlist form shows no consent text', 'a.html: the waitlist form shows no statement of the required box',
    ]);
  });
});
