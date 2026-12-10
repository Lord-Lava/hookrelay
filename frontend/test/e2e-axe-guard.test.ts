import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import { describe, test } from 'node:test';
import { fileURLToPath } from 'node:url';

// The e2e suite's axe scans (F.9, the review of the #73 fixes, L6): Playwright 1.65.2's Firefox
// crashes its content process, intermittently, during axe's analyze() of a live document, so every
// Firefox scan runs on a copy of the document. The decision is made once, in
// expectNoSeriousAxeViolations of e2e/support.ts; this guard keeps every scan going through it, so
// a new spec cannot scan a live document in Firefox. Read from the sources (the unit tests run no
// browser).

const E2E = fileURLToPath(new URL('../e2e/', import.meta.url));

function source(file: string): string {
  return readFileSync(`${E2E}${file}`, 'utf8');
}

// ==================== GUARD TESTS ====================

describe('e2e axe scans', () => {
  test('givenE2eSources_whenScanned_thenOnlySupportTsUsesAxe', () => {
    // Given
    const sources = readdirSync(E2E).filter((file) => file.endsWith('.ts'));

    // When
    const direct = sources.filter((file) => file !== 'support.ts' && /AxeBuilder|@axe-core\/playwright/.test(source(file)));

    // Then
    assert.ok(sources.length > 10, 'no e2e sources found');
    assert.deepEqual(direct, []);
  });

  test('givenSupportTs_whenScanned_thenEveryFullScanGoesThroughTheCopyDecision', () => {
    // Given
    const support = source('support.ts');
    const entry = /export async function expectNoSeriousAxeViolations\([\s\S]*?\n\}\n/.exec(support)?.[0] ?? '';

    // When / Then: two builders, the dialog-contrast copy's and the full scan's; the full scan runs
    // only from the entry point, on a copy in the copy projects and live otherwise
    assert.equal(support.match(/new AxeBuilder\(/g)?.length, 2);
    assert.match(support, /inCopy\(page, \(view\) => new AxeBuilder\(\{ page: view \}\)\.withRules\(\['color-contrast'\]\)/);
    assert.match(support, /async function scanWithAxe\(target: Page,[^\n]*\n\s*const builder = new AxeBuilder\(\{ page: target \}\)\.withTags\(AXE_TAGS\);/);
    assert.equal(support.match(/scanWithAxe\(/g)?.length, 3, 'scanWithAxe is declared once and called twice');
    assert.match(
      entry,
      /if \(scansACopy\(testInfo\.project\.name\)\) \{\n\s*await expectDialogContrastMeasured\(page, testInfo, label\);\n\s*await inCopy\(page, \(copy\) => scanWithAxe\(copy, [^\n]*\n\s*return;\n\s*\}\n\s*await scanWithAxe\(page, /,
    );
  });

  test('givenPlaywrightProjects_whenCopyProjectsRead_thenFirefoxIsOne', () => {
    // Given
    const config = readFileSync(new URL('../playwright.config.ts', import.meta.url), 'utf8');
    const copies = /const COPY_SCAN_PROJECTS: ReadonlySet<string> = new Set\(\[([^\]]*)\]\);/.exec(source('support.ts'))?.[1] ?? '';

    // When / Then: the set names the Firefox project exactly as the configuration does
    assert.match(config, /name: 'firefox',/);
    assert.equal(copies, "'firefox'");
  });
});
