// Unit tests of scripts/check-claims.ts (Section 6.4). Red first: each fixture breaks one rule, and
// the forbidden-claims fixtures prove both directions.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { applyBrandTokens } from '../src/brand.ts';
import { check, forbiddenClaims, numbersOf, resolvePointer, type Claim, type Inputs } from '../scripts/check-claims.ts';

const CONTRACT = '# Receiver\n\n## 6. Replay protection\n\n- Reject a request when `|now - webhook-timestamp| > 300` seconds.\n\n## 7. Retries\n\nDelivery is at least once.\n';
const PAGE = 'docs-site/src/content/docs/concepts/webhook-signatures.mdx';

function claim(overrides: Partial<Claim> = {}): Claim {
  return { id: 'timestamp-tolerance', text: 'Reject a request whose timestamp differs by more than 300 seconds.', status: 'published',
    timing: false, evidence: { contract: 'receiving-webhooks.md#6', tests: [] }, pages: [PAGE], ...overrides };
}

function inputs(overrides: Partial<Inputs> = {}, claims: Claim[] = [claim()], allowed: string[] = []): Inputs {
  return {
    register: { claims, allowedForbiddenPhrases: allowed },
    contracts: { 'receiving-webhooks.md': CONTRACT, 'openapi.yaml': 'info:\n  description: Limits 30 days.\n' },
    testClasses: new Set(['RetrySchedulerTest']),
    pages: { [PAGE]: '<Claim id="timestamp-tolerance" />' },
    built: { 'index.html': 'Webhook signatures' },
    ...overrides,
  };
}

describe('claims register', () => {
  // ==================== PASSING FIXTURE ====================

  test('givenClaimBackedByTheContract_whenClaimsChecked_thenPasses', () => {
    assert.deepEqual(check(inputs()), []);
  });

  // ==================== EVIDENCE RULES ====================

  test('givenClaimCitingMissingTest_whenClaimsChecked_thenFails', () => {
    // Given
    const claims = [claim({ evidence: { contract: 'receiving-webhooks.md#6', tests: ['NoSuchIntegrationTest'] } })];

    // When
    const violations = check(inputs({}, claims));

    // Then
    assert.ok(violations.some((violation) => violation.includes('NoSuchIntegrationTest does not exist')), violations.join('\n'));
  });

  test('givenClaimValueDifferentFromContract_whenClaimsChecked_thenFails', () => {
    // Given: the page promises 600 seconds, the contract says 300
    const claims = [claim({ text: 'Reject a request whose timestamp differs by more than 600 seconds.' })];

    // When
    const violations = check(inputs({}, claims));

    // Then
    assert.ok(violations.some((violation) => violation.includes('the value 600 does not occur')), violations.join('\n'));
  });

  test('givenUnresolvablePointer_whenClaimsChecked_thenFails', () => {
    for (const pointer of ['receiving-webhooks.md#42', 'openapi.yaml#/info/nothing', 'architecture.md#1']) {
      // When
      const violations = check(inputs({}, [claim({ evidence: { contract: pointer, tests: [] } })]));

      // Then
      assert.ok(violations.some((violation) => violation.includes(`${pointer} does not resolve`)), violations.join('\n'));
    }
  });

  test('givenTimingClaimWithoutTest_whenClaimsChecked_thenFails', () => {
    // When
    const violations = check(inputs({}, [claim({ timing: true })]));

    // Then
    assert.ok(violations.some((violation) => violation.includes('timing claim needs a backend test')), violations.join('\n'));
  });

  test('givenConfigurableClaimWithoutDefaultQualifier_whenClaimsChecked_thenFails', () => {
    // Given: a value that deployment configuration can change, stated as fixed, and then qualified
    const fixed = check(inputs({}, [claim({ configurable: true })]));
    const qualified = check(inputs({}, [claim({ configurable: true,
      text: 'By default, reject a request whose timestamp differs by more than 300 seconds.' })]));

    // Then
    assert.ok(fixed.some((violation) => violation.includes('configurable value needs "by default"')), fixed.join('\n'));
    assert.deepEqual(qualified, []);
  });

  test('givenPendingClaimOnAPage_whenClaimsChecked_thenFails', () => {
    // When
    const violations = check(inputs({}, [claim({ status: 'pending', pending: 'waits for a fix', pages: [] })]));

    // Then
    assert.ok(violations.some((violation) => violation.includes('pending, but')), violations.join('\n'));
  });

  test('givenClaimUsedOnUnlistedPage_whenClaimsChecked_thenFails', () => {
    // When
    const violations = check(inputs({}, [claim({ pages: [] })]));

    // Then
    assert.ok(violations.some((violation) => violation.includes('but its pages list')), violations.join('\n'));
  });

  test('givenUnknownClaimId_whenClaimsChecked_thenFails', () => {
    // When
    const violations = check(inputs({ pages: { [PAGE]: '<Claim id="timestamp-tolerance" /> <Claim id="made-up" />' } }));

    // Then
    assert.ok(violations.some((violation) => violation.includes('unknown claim made-up')), violations.join('\n'));
  });

  // ==================== PAGE FORMAT RULES ====================

  const IMPORT = "import Claim from '../../../components/Claim.astro';\n\n";

  test('givenClaimOnAMarkdownPage_whenClaimsChecked_thenFails', () => {
    // Given: a .md changelog entry that imports and uses <Claim>; Markdown renders no component, so the
    // built page would lose the claim's text and show the import line
    const page = 'docs-site/src/content/docs/changelog/v0.3.2.md';
    const claims = [claim({ pages: [page] })];
    const pages = { [page]: IMPORT + '- Fixed: <Claim id="timestamp-tolerance" />\n' };

    // When
    const violations = check(inputs({ pages }, claims));

    // Then
    assert.ok(violations.some((violation) => violation.includes(`${page} uses <Claim> and an import line, but is Markdown`)), violations.join('\n'));
  });

  test('givenOtherComponentOnAMarkdownPage_whenClaimsChecked_thenFails', () => {
    // Given: a .md page that scopes a sentence with <Since>, without importing it
    const page = 'docs-site/src/content/docs/changelog/v0.3.1.md';
    const pages = { [PAGE]: '<Claim id="timestamp-tolerance" />', [page]: '<Since version="0.3.1">A sentence.</Since>\n' };

    // When
    const violations = check(inputs({ pages }));

    // Then
    assert.ok(violations.some((violation) => violation.includes(`${page} uses <Since>, but is Markdown`)), violations.join('\n'));
  });

  test('givenClaimOnAnMdxPage_whenClaimsChecked_thenPasses', () => {
    // Given: the same entry as MDX, which renders the component
    const page = 'docs-site/src/content/docs/changelog/v0.3.2.mdx';
    const claims = [claim({ pages: [page] })];
    const pages = { [page]: IMPORT + '- Fixed: <Claim id="timestamp-tolerance" />\n' };

    // When / Then
    assert.deepEqual(check(inputs({ pages }, claims)), []);
  });

  test('givenMarkdownPageNamingComponentsInCode_whenClaimsChecked_thenPasses', () => {
    // Given: a .md page that shows a component only in inline code and in a fenced block
    const page = 'docs-site/src/content/docs/changelog/v0.3.1.md';
    const text = 'Write `<Claim />` in an .mdx page:\n\n```mdx\nimport Since from \'./Since.astro\';\n<Since version="0.3.1">A sentence.</Since>\n```\n'
      + '\n- In a list item:\n\n  ```mdx\n  <Since version="0.3.1" />\n  ```\n';
    const pages = { [PAGE]: '<Claim id="timestamp-tolerance" />', [page]: text };

    // When / Then
    assert.deepEqual(check(inputs({ pages })), []);
  });

  test('givenBuiltPageShowingAnImportLine_whenClaimsChecked_thenFails', () => {
    // Given: the built text of main's v0.3.2 entry before this check (typographic quotes, as rendered)
    const built = { 'changelog/v0.3.2/index.html': 'v0.3.2\n\nimport Claim from \u2018../../../components/Claim.astro\u2019;\n\nAdded' };

    // When
    const violations = check(inputs({ built }));

    // Then
    assert.ok(violations.some((violation) => violation.includes('changelog/v0.3.2/index.html shows a component import as text')), violations.join('\n'));
  });

  test('givenClaimTexts_whenNumbersRead_thenStatusClassesAndDecimalsIncluded', () => {
    assert.deepEqual(numbersOf('3 seconds, 408, 429 and 5xx; v1 items; 1.5 hours'), ['3', '408', '429', '5xx', '1.5']);
  });
});

describe('claims of a later release', () => {
  // A claim whose contract text arrives in v0.3.3, used on a page inside <Since version="0.3.3">.
  const later = claim({ id: 'deprecation-notice', text: 'A deprecation stays for at least 90 days.', since: '0.3.3',
    evidence: { contract: 'openapi.yaml#/info/description', tests: [] } });
  const pages = { [PAGE]: '<Since version="0.3.3"><Claim id="deprecation-notice" /></Since>' };

  test('givenClaimOfALaterRelease_whenAnEarlierReleaseBuildIsChecked_thenItsEvidenceIsNotRequired', () => {
    // When: v0.3.2's contract has no 90, and the build does not show the claim
    const problems = check(inputs({ pages, release: 'v0.3.2' }, [later]));

    // Then
    assert.deepEqual(problems, []);
  });

  test('givenClaimOfALaterRelease_whenAnEarlierReleaseBuildShowsIt_thenFails', () => {
    // When: the claim reached v0.3.2's build anyway
    const problems = check(inputs({ pages, release: 'v0.3.2', built: { 'api/versioning/index.html': 'A deprecation stays for at least 90 days.' } }, [later]));

    // Then
    assert.deepEqual(problems, ['claims: deprecation-notice: since 0.3.3, but the build of v0.3.2 shows it on api/versioning/index.html']);
  });

  test('givenClaimOfALaterRelease_whenItsOwnReleaseOrAPreviewIsChecked_thenItsEvidenceIsChecked', () => {
    // When: v0.3.3's build and a preview check the number against the cited contract text
    for (const release of ['v0.3.3', null]) {
      const problems = check(inputs({ pages, release }, [later]));

      // Then
      assert.deepEqual(problems, ['claims: deprecation-notice: the value 90 does not occur in the cited contract text'], String(release));
    }
  });
});

describe('claims backed by the security policy', () => {
  test('givenSecurityPolicyPointer_whenResolved_thenTheSectionUnderItsHeading', () => {
    // Given: SECURITY.md is a published source (the support page, DD.4 review L5)
    const policy = '# Security policy\n\n## Reporting a vulnerability\n\nUse the form.\n\n## What to expect\n\n| Acknowledgement | within 3 business days |\n\n## Scope\n\nIn scope.\n';

    // Then
    assert.equal(resolvePointer('SECURITY.md#what-to-expect', { 'SECURITY.md': policy }), '| Acknowledgement | within 3 business days |');
    assert.equal(resolvePointer('SECURITY.md#no-such-heading', { 'SECURITY.md': policy }), null);
  });
});

describe('forbidden claims', () => {
  test('givenExactlyOnceClaim_whenClaimsChecked_thenFails', () => {
    // When
    const violations = check(inputs({ built: { 'index.html': 'Every event is delivered exactly once.' } }));

    // Then
    assert.ok(violations.some((violation) => violation.includes('"exactly once"')), violations.join('\n'));
  });

  test('givenRegisteredNegativeSentence_whenClaimsChecked_thenPasses', () => {
    // Given: the register lists the negative statement verbatim (brand tokens allowed)
    const sentence = '{productName} does not deliver exactly once: a delivery can arrive more than once.';

    // When
    const violations = check(inputs({ built: { 'index.html': applyBrandTokens(sentence) } }, [claim()], [sentence]));

    // Then
    assert.deepEqual(violations, []);
  });

  test('givenForbiddenPhrases_whenChecked_thenEachFails', () => {
    const phrases = ['We offer guaranteed delivery.', 'Webhooks are delivered in order.', 'Events arrive in real-time.',
      'Our SLA is 99.9%.', 'You never lose an event.', 'There is no data loss.', 'The service has 100% uptime.',
      'It is production-ready.', 'The platform is fully secure.', 'The API is secure.', 'It has zero vulnerabilities.',
      'The build is vulnerability-free.', 'We support in-order delivery.', 'Exactly-once processing of events.'];
    for (const phrase of phrases) {
      // When / Then
      assert.equal(forbiddenClaims(phrase, []).length, 1, phrase);
    }
  });

  test('givenNonMatchingPhrases_whenChecked_thenPass', () => {
    const phrases = ['The signing secret is returned exactly once.', 'The header has exactly one `v1` item.',
      'Verify the body in order to trust it.', 'Ordering is not guaranteed.', 'Use a secure secret store for the key.'];
    for (const phrase of phrases) {
      // When / Then
      assert.deepEqual(forbiddenClaims(phrase, []), [], phrase);
    }
  });
});
