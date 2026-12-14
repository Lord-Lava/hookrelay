// Unit tests of the guarantee-vocabulary rule of the content lint (scripts/lib/guarantees.ts): a
// reliability or limit statement reaches a page only through <Claim id="…" />, so the register
// (claims.json) holds every guarantee with its evidence (docs/DEVELOPER_DOCS_PLAN.md Section 6.4,
// DD.3 acceptance criterion 1).
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { GUARANTEE_TERMS, guaranteeViolations, prose, remedyViolations } from '../scripts/lib/guarantees.ts';

const FRONTMATTER = '---\ntitle: Retries and duplicates\ndescription: At-least-once delivery and the retry schedule.\nsince: 0.3.1\n---\n';

function lint(body: string): string[] {
  return guaranteeViolations({ 'src/content/docs/page.mdx': `${FRONTMATTER}\nimport Claim from '../Claim.astro';\n\n${body}\n` });
}

describe('guarantee vocabulary', () => {
  test('givenGuaranteeOutsideClaimComponent_whenChecked_thenFails', () => {
    // Given: guarantees written as prose instead of through the register
    const cases: [string, string][] = [
      ['at least once', 'Delivery is at least once, so expect a repeat.'],
      ['exactly once', 'The secret is returned exactly once.'],
      ['guarantee', 'We guarantee that your endpoint is called.'],
      ['durable', 'Accepted events are stored durably.'],
      ['ordering', 'Deliveries can arrive out of order.'],
      ['retry', 'Each retry is signed again.'],
      ['honour', 'A valid hint is honoured.'],
      ['timeout', 'The attempt has a timeout.'],
      ['quota', 'Replays have a quota of their own.'],
      ['number with a unit', 'Answer within 10 seconds.'],
      ['number with a unit', 'Bodies above 256 KiB are refused.'],
      ['number with a unit', 'Keep ids for 24-hour periods.'],
      ['percentage', 'Each interval varies by 50 %.'],
      ['port', 'Endpoints listen on port 443.'],
    ];

    for (const [term, sentence] of cases) {
      // When
      const violations = lint(sentence);

      // Then
      assert.equal(violations.length, 1, `${term}: ${sentence}`);
      assert.match(violations[0]!, new RegExp(`guarantee-vocabulary \\(${term}\\)`), sentence);
      assert.match(violations[0]!, /src\/content\/docs\/page\.mdx:9:/, 'names the file and the line');
    }
  });

  test('givenGuaranteeThroughClaimComponent_whenChecked_thenPasses', () => {
    // Given: the same statements rendered from the register, with other prose around them
    const body = '<Claim id="at-least-once" /> Build receivers that tolerate duplicates.\n\n'
      + '- **Deduplicate.** <Claim id="deduplicate-24-hours" /> Keep them longer for replays.';

    // When / Then
    assert.deepEqual(lint(body), []);
  });

  test('givenVocabularyInHeadingsCodeLinksAndFrontmatter_whenChecked_thenPasses', () => {
    // Given: topic labels and literal code, which state no guarantee
    const body = [
      '## At-least-once delivery and retries',
      '',
      'Read [retries and duplicates](/concepts/retries-and-duplicates/) first.',
      '',
      'The `Retry-After` header and the `retryAt` field.',
      '',
      '```sh',
      'curl --max-time 10 --retry 3 "$API_BASE/v1/events"',
      '```',
      '',
      '   ```sh',
      '   sleep 300 # an indented fence inside a list item',
      '   ```',
      '',
      '{/* A comment about the retry schedule. */}',
      '',
      '<LinkCard title="Retries" description="What at-least-once delivery means." href="/concepts/retries-and-duplicates/" />',
      '',
      'export const timeout = `30 seconds`;',
    ].join('\n');

    // When / Then
    assert.deepEqual(lint(body), []);
  });

  test('givenNonGuaranteeNumbersAndPhrases_whenChecked_thenPasses', () => {
    // Given: numbers without a unit, status codes and the phrase "in order to"
    const body = 'Answer with a 2xx status; a 404 names the endpoint. Steps 1 to 3 run in order to set up the project.';

    // When / Then
    assert.deepEqual(lint(body), []);
  });

  test('givenFenceClosedByALongerOrLessIndentedFence_whenChecked_thenTheProseAfterItIsChecked', () => {
    // Given: CommonMark closes a fence with a longer fence, and an indented fence with a shallower
    // one; the prose after each must still be read
    for (const [open, close] of [['```sh', '````'], ['   ```sh', '```']]) {
      const body = `${open}\ncurl "$API_BASE"\n${close}\n\nAnswer within 10 seconds.\n\n\`\`\`sh\necho\n\`\`\``;

      // When
      const violations = lint(body);

      // Then
      assert.equal(violations.length, 1, `${open} / ${close}: ${violations.join('; ')}`);
      assert.match(violations[0]!, /number with a unit/);
    }
  });

  test('givenImportWithoutSemicolon_whenChecked_thenTheProseAfterItIsChecked', () => {
    // Given: ESM without semicolons, one import across lines, then prose
    const body = "import { Aside } from '@astrojs/starlight/components'\nimport {\n  Code,\n} from 'x'\n\nAttempts end after 10 seconds.\nThat is all;";

    // When / Then
    assert.equal(lint(body).length, 1);
  });

  test('givenNumberInInlineCodeBeforeAUnit_whenChecked_thenFails', () => {
    assert.equal(lint('Answer within `10` seconds.').length, 1);
  });

  test('givenJsxStringExpression_whenChecked_thenItsTextIsChecked', () => {
    assert.equal(lint("Attempts end after {'10 seconds'} or {\"5 seconds\"}.").length, 1);
  });

  test('givenSpelledOutNumberWithAUnit_whenChecked_thenFails', () => {
    // Given: limits written in words
    for (const sentence of ['Attempts end after ten seconds.', 'Keep a five-minute overlap.', 'Up to thirty days.']) {
      // When / Then
      assert.equal(lint(sentence).length, 1, sentence);
    }
    // And: "one" before a count states no limit ("one delivery for each endpoint")
    for (const sentence of ['It creates one delivery for each endpoint.', 'Each key belongs to one project.']) {
      assert.deepEqual(lint(sentence), [], sentence);
    }
  });

  test('givenNumberAndUnitInOneCodeSpan_whenChecked_thenFails', () => {
    for (const sentence of ['Attempts end after `10s`.', 'Keep ids for `24h`.', 'Wait `300 seconds`.']) {
      assert.equal(lint(sentence).length, 1, sentence);
    }
  });

  test('givenCountInWordsWithACountUnit_whenChecked_thenFails', () => {
    // Given: limits stated as counts in words, including the teens and the tens
    for (const sentence of ['A cycle has eight attempts.', 'Up to five requests.', 'At most a thousand endpoints.',
      'It waits thirteen days.', 'It waits seventy minutes.', 'After eighty seconds.']) {
      // When / Then
      assert.equal(lint(sentence).length, 1, sentence);
    }
  });

  test('givenTemplateLiteralExpression_whenChecked_thenItsTextIsChecked', () => {
    assert.equal(lint('Attempts end after {`10 seconds`}.').length, 1);
  });

  test('givenStatusCodeInCodeSpanBeforeACountUnit_whenChecked_thenPasses', () => {
    // Given: a status code names a response, it states no limit
    assert.deepEqual(lint('A `400` request is refused, and a `404` response names nothing.'), []);
  });

  test('givenTextOfJsxChildren_whenChecked_thenChecked', () => {
    // Given: prose inside a component's children is published prose too
    const violations = lint('<Aside title="Note">\n  Attempts end after 10 seconds.\n</Aside>');

    // Then
    assert.equal(violations.length, 1);
    assert.match(violations[0]!, /number with a unit/);
  });

  test('givenPageProse_whenExtracted_thenOnlyPublishedSentencesRemain', () => {
    // Given
    const text = `${FRONTMATTER}import X from 'y';\n\n## Heading\n\nSee [the guide](/g/) and \`code\`. <Claim id="a" /> Done {brand.productName}.\n`;

    // When
    const paragraphs = prose(text).map((paragraph) => paragraph.text);

    // Then: the heading, link text, code, the claim and the import are gone; the brand token is a word
    assert.deepEqual(paragraphs, ['See and. Done Name.']);
  });

  test('givenGuaranteeInRemedy_whenChecked_thenFails', () => {
    // Given: one remedy that promises a retry, one that only says what to do
    const violations = remedyViolations({
      TIMEOUT: 'Nothing to do: the attempt is retried within 24 hours.',
      HTTP_4XX: 'Fix the endpoint, then replay the `DEAD_LETTERED` deliveries on {productName}.',
    });

    // Then: the promise fails twice (the retry and the number with its unit), the other passes
    assert.deepEqual(violations.map((violation) => violation.split(':').slice(0, 3).join(':')), [
      'lint: remedies.json#TIMEOUT: guarantee-vocabulary (retry)',
      'lint: remedies.json#TIMEOUT: guarantee-vocabulary (number with a unit)',
    ]);
  });

  test('givenTermList_whenRead_thenEveryTermHasANameAndAPattern', () => {
    assert.ok(GUARANTEE_TERMS.length >= 10);
    for (const term of GUARANTEE_TERMS) {
      assert.ok(term.name.length > 0 && term.pattern instanceof RegExp);
    }
  });
});
