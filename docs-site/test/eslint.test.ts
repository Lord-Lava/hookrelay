// Tests of the ESLint step (eslint.config.mjs; D-DD15 as amended on 2026-12-12): the configuration
// fails a TypeScript fixture and Astro fixtures with a lint error (an unused variable, an HTML sink,
// an inline script), and passes clean ones, so the lint step cannot pass on code it does not
// actually check. In CI these tests run offline in a container (scripts/run-in-container.sh).
import assert from 'node:assert/strict';
import path from 'node:path';
import { describe, test } from 'node:test';
import { ESLint } from 'eslint';
import { SITE_ROOT } from '../scripts/lib/paths.ts';

const eslint = new ESLint({ cwd: SITE_ROOT });

/** The rule IDs of the problems ESLint reports for a text at a (virtual) path in the site. */
async function ruleIds(text: string, relative: string): Promise<string[]> {
  const [result] = await eslint.lintText(text, { filePath: path.join(SITE_ROOT, relative) });
  assert.ok(result, relative);
  return result.messages.map((message) => message.ruleId ?? `fatal: ${message.message}`).sort();
}

describe('ESLint', () => {
  test('givenFixtureWithLintError_whenLinted_thenFails', async () => {
    // Given: TypeScript with an unused variable, an explicit any and an undefined name
    const fixture = 'const unused = 1;\nexport function f(value: any): number {\n  return value + missing;\n}\n';

    // When
    const rules = await ruleIds(fixture, 'scripts/fixture.ts');

    // Then
    assert.deepEqual(rules, ['@typescript-eslint/no-explicit-any', '@typescript-eslint/no-unused-vars']);
  });

  test('givenJavaScriptSampleWithLintError_whenLinted_thenFails', async () => {
    // Given: a Node.js sample that uses a name it never defines (no-undef applies to JavaScript)
    const rules = await ruleIds("console.log(response.status);\n", 'samples/node/requests/fixture.mjs');

    // Then
    assert.deepEqual(rules, ['no-undef']);
  });

  test('givenAstroComponentWithLintError_whenLinted_thenFails', async () => {
    // Given: an Astro component whose frontmatter declares an unused variable (Astro support)
    const fixture = '---\nconst unused = 1;\nconst { title } = Astro.props;\n---\n\n<h2>{title}</h2>\n';

    // When
    const rules = await ruleIds(fixture, 'src/components/Fixture.astro');

    // Then
    assert.deepEqual(rules, ['@typescript-eslint/no-unused-vars']);
  });

  test('givenAstroComponentWithHtmlSinkOrInlineScript_whenLinted_thenFails', async () => {
    // Given: contract text rendered as HTML, and an inline script that the CSP would not list
    const htmlSink = '---\nconst { text } = Astro.props;\n---\n\n<p set:html={text} />\n';
    const inlineScript = '---\n---\n\n<script is:inline>console.log(1);</script>\n';

    // When / Then
    assert.deepEqual(await ruleIds(htmlSink, 'src/components/reference/Fixture.astro'), ['astro/no-set-html-directive']);
    assert.deepEqual(await ruleIds(inlineScript, 'src/pages/api/fixture.astro'), ['astro/no-unsafe-inline-scripts']);
  });

  test('givenCleanTypeScriptAndAstro_whenLinted_thenNoProblems', async () => {
    assert.deepEqual(await ruleIds('export function f(value: number): number {\n  return value + 1;\n}\n', 'scripts/fixture.ts'), []);
    assert.deepEqual(await ruleIds('---\nconst { title } = Astro.props;\n---\n\n<h2>{title}</h2>\n', 'src/components/Fixture.astro'), []);
  });
});
