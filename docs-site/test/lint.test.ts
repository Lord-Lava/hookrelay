// Unit tests of the content lint of scripts/lint.ts.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { lintContent } from '../scripts/lint.ts';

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

  test('givenPageWithoutDescription_whenLinted_thenFails', () => {
    assert.ok(lintContent({ 'a.mdx': '---\ntitle: Page\n---\nText\n' }).some((violation) => violation.includes('no description')));
  });
});
