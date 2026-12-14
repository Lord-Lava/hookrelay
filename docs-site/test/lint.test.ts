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
