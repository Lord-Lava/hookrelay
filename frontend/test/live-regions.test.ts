import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import { describe, test } from 'node:test';

// An empty live region stays in the accessibility tree (docs/design/dashboard.md D.17; F.4 review
// U5, F.5 review U5): `display: none` removes it until its message arrives, and a region that
// appears together with its message is not reliably announced. An empty region is clipped to a
// pixel instead (MemberTable.module.css). The rules are read from the source stylesheets.

const SOURCE = new URL('../src/', import.meta.url);

function stylesheets(): string[] {
  return readdirSync(SOURCE, { recursive: true, encoding: 'utf8' }).filter((file) => file.endsWith('.css'));
}

/** The `selector { declarations }` rules of a stylesheet without its comments (no nesting in this code base). */
function rules(css: string): Array<{ readonly selector: string; readonly declarations: string }> {
  const text = css.replace(/\/\*[\s\S]*?\*\//g, '');
  return [...text.matchAll(/([^{}]+)\{([^{}]*)\}/g)].map((match) => ({ selector: (match[1] ?? '').trim(), declarations: match[2] ?? '' }));
}

// ==================== EMPTY LIVE REGION TESTS ====================

describe('empty live regions', () => {
  test('givenSourceStylesheets_whenEmptyElementRulesRead_thenNoneHidesTheElement', () => {
    // Given
    const files = stylesheets();
    assert.ok(files.length > 10, 'no stylesheets found');

    // When: every rule that selects an element while it is empty (not one that selects it once it has content)
    const hiding = files.flatMap((file) =>
      rules(readFileSync(new URL(file, SOURCE), 'utf8'))
        .filter((rule) => rule.selector.replace(/:not\(:empty\)/g, '').includes(':empty'))
        .filter((rule) => /\b(display\s*:\s*none|visibility\s*:\s*hidden)\b/.test(rule.declarations))
        .map((rule) => `${file}: ${rule.selector}`),
    );

    // Then
    assert.deepEqual(hiding, []);
  });
});
