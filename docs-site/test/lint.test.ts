// Unit tests of the content lint of scripts/lint.ts.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { lintComponents, lintContent } from '../scripts/lint.ts';

const FRONTMATTER = '---\ntitle: Page\ndescription: A page.\n---\n';

describe('content lint', () => {
  test('givenCleanPage_whenLinted_thenNoViolations', () => {
    assert.deepEqual(lintContent({ 'a.mdx': `${FRONTMATTER}\nText with {brand.productName} and hr_live_XXXXXXXXXXXX_ placeholder.\n` }), []);
  });

  test('givenResidueAndUnsafeMarkup_whenLinted_thenEachRuleFails', () => {
    const cases: [string, string][] = [
      ['mustache', 'Hello {{ name }}'],
      ['todo-marker', 'TODO: finish'],
      ['raw-script-or-style', '<script>alert(1)</script>'],
      ['unescaped-html', '<div set:html={value} />'],
    ];
    for (const [rule, line] of cases) {
      const violations = lintContent({ 'a.mdx': `${FRONTMATTER}\n${line}\n` });
      assert.ok(violations.some((violation) => violation.includes(rule)), rule);
    }
  });

  test('givenMarkdownHeadingInsideSince_whenLinted_thenFails', () => {
    // Given: Starlight's table of contents lists a Markdown heading even when <Since> drops it from the
    // build (step DD.4), so the page would link to a missing anchor; an HTML heading is not listed
    const page = `${FRONTMATTER}\n<Since version="0.3.3">\n\n## Deprecation\n\nText.\n\n</Since>\n\n## Kept\n`;
    const html = `${FRONTMATTER}\n<Since version="0.3.3">\n<h2 id="deprecation">Deprecation</h2>\n</Since>\n`;

    // and an opening tag split over lines (DD.4 review L7), and one that closes itself
    const split = `${FRONTMATTER}\n<Since\n  version="0.3.3"\n>\n\n## Deprecation\n\n</Since>\n\n<Since version="0.3.3" />\n\n## Kept\n`;

    // When
    const violations = lintContent({ 'a.mdx': page, 'b.mdx': html, 'c.mdx': split });

    // Then
    assert.deepEqual(violations, [
      'lint: a.mdx:8: heading-in-since: a Markdown heading inside <Since> stays in the table of contents when the build drops it; use an HTML heading',
      'lint: c.mdx:10: heading-in-since: a Markdown heading inside <Since> stays in the table of contents when the build drops it; use an HTML heading',
    ]);
  });

  test('givenGuaranteeOutsideClaimComponent_whenLinted_thenFails', () => {
    // Given: a limit written as prose (the rule itself: test/guarantees.test.ts)
    const violations = lintContent({ 'a.mdx': `${FRONTMATTER}\nAttempts end after 10 seconds.\n` });

    // Then
    assert.ok(violations.some((violation) => violation.includes('guarantee-vocabulary (number with a unit)')), violations.join('\n'));
  });

  test('givenExpressionInInlineCode_whenLinted_thenFails', () => {
    // Given: MDX does not evaluate an expression inside a code span, so the page would show it as written
    const page = `${FRONTMATTER}import { brand } from '../brand.ts';\nexport const cmd = \`run \${brand.domain}\`;\n\n`;
    const violations = lintContent({ 'a.mdx': `${page}The dashboard is at \`{brand.hosts.dashboard}\`.\n` });

    // Then: the code span fails, the ESM template literal and an evaluated expression do not
    assert.deepEqual(violations.filter((violation) => violation.includes('unevaluated-expression')).map((violation) => violation.split(':')[2]),
      ['8']);
    assert.deepEqual(lintContent({ 'a.mdx': `${page}The dashboard is at <code>{brand.hosts.dashboard}</code>.\n` }), []);
  });

  test('givenMultiLineImport_whenItsNameIsInInlineCode_thenFails', () => {
    // Given: the binding is imported over several lines
    const page = `${FRONTMATTER}import {\n  brand,\n  origins,\n} from '../brand.ts';\n\nOpen \`{origins.dashboard}\`.\n`;

    // When / Then
    assert.equal(lintContent({ 'a.mdx': page }).filter((violation) => violation.includes('unevaluated-expression')).length, 1);
  });

  test('givenExpressionInFencedCode_whenLinted_thenFails', () => {
    // Given: MDX shows a fenced block as written, expressions included
    const page = `${FRONTMATTER}import { origins } from '../brand.ts';\n\n\`\`\`sh\ncurl "{origins.api}/v1/events"\n\`\`\`\n`;

    // When
    const violations = lintContent({ 'a.mdx': page }).filter((violation) => violation.includes('unevaluated-expression'));

    // Then: the fence line is reported; a JSON object in a fence is not an expression of the page
    assert.equal(violations.length, 1, violations.join('\n'));
    assert.match(violations[0]!, /a\.mdx:8:/);
    assert.deepEqual(lintContent({ 'a.mdx': `${FRONTMATTER}import { origins } from '../brand.ts';\n\n\`\`\`json\n{"origins": 1}\n\`\`\`\n` }), []);
  });

  test('givenPageWithoutDescription_whenLinted_thenFails', () => {
    assert.ok(lintContent({ 'a.mdx': '---\ntitle: Page\n---\nText\n' }).some((violation) => violation.includes('no description')));
  });

  test('givenComponentWithHtmlSinkOrInlineScript_whenLinted_thenFails', () => {
    // Given: the two sinks in an Astro component (also ESLint's rules, kept here without the plugin)
    const violations = lintComponents({
      'src/components/A.astro': '<p set:html={text} />\n<script is:inline>run()</script>\n',
      'src/components/B.astro': '<p>{text}</p>\n',
    });

    // Then
    assert.deepEqual(violations.map((violation) => violation.split(': ').slice(0, 3).join(': ')), [
      'lint: src/components/A.astro:1: unescaped-html', 'lint: src/components/A.astro:2: inline-script']);
  });
});
