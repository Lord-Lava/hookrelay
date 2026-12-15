// scripts/check-publication.ts, the publication scanner of plan COPY-4 (maintainer review F04). Every
// COPY-4 category maps to rules (COPY4_CATEGORIES) and to fixtures that must be reported and that
// must pass (PUBLICATION_FIXTURES); the tests below run each category's fixtures, so a category
// without a rule or without fixtures fails here.
import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import {
  COPY4_CATEGORIES, PUBLICATION_FIXTURES, PUBLICATION_RULES, brandHostProblems, publicationProblems, type Category,
} from '../scripts/check-publication.ts';

const context = {
  // The contract text names ADR-015 (as the v0.3.2 receiver contract does): that allows nothing.
  published: 'Sign with whsec_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA= or write to receiver@example.com (ADR-015).',
  publishedPaths: ['docs/receiving-webhooks.md'],
};
const categories = Object.keys(COPY4_CATEGORIES) as Category[];

test('givenCopy4Requirements_whenMapped_thenEveryCategoryHasRulesAndBothKindsOfFixture', () => {
  for (const category of categories) {
    assert.equal(PUBLICATION_RULES.some((rule) => rule.category === category), true, `${category}: no rule`);
    assert.equal((PUBLICATION_FIXTURES[category]?.reported.length ?? 0) > 0, true, `${category}: no fixture that must be reported`);
    assert.equal((PUBLICATION_FIXTURES[category]?.allowed.length ?? 0) > 0, true, `${category}: no fixture that must pass`);
  }
  for (const rule of PUBLICATION_RULES) assert.equal(categories.includes(rule.category), true, `${rule.id}: unknown category`);
});

for (const category of categories) {
  test(`givenCopy4Category_${category}_whenItsFixturesAreScanned_thenEachIsReportedUnderThatCategory`, () => {
    for (const fixture of PUBLICATION_FIXTURES[category].reported) {
      const problems = publicationProblems({ [fixture.file ?? '/index.html']: fixture.text }, context);
      assert.equal(problems.some((problem) => problem.includes(`[${category}]`)), true, `${category}: not reported: ${fixture.text}`);
    }
  });

  test(`givenCopy4Category_${category}_whenItsAllowedFixturesAreScanned_thenNothingIsReported`, () => {
    for (const fixture of PUBLICATION_FIXTURES[category].allowed) {
      assert.deepEqual(publicationProblems({ [fixture.file ?? '/index.html']: fixture.text }, context), [], fixture.text);
    }
  });
}

test('givenHostUnderTheBrandDomain_whenNotAPublicHost_thenReported', () => {
  const files = { '/a.js': 'const api = "https://grafana.example.dev/"; const docs = "https://docs.example.dev/";' };
  assert.deepEqual(brandHostProblems(files, 'example.dev', ['docs.example.dev']), ['/a.js: host "grafana.example.dev" under the brand domain is not one of the public hosts']);
});

// The repository-wide secret scan of tracked files (scripts/scan-containers.sh, run by Verify's
// image-scans and docs-site-samples jobs) has its own rules for provider credentials. A fixture
// committed with a credential's shape fails that required check, so the fixtures build these values
// from pieces at run time. Here the site's own provider-credential rules run over its sources.
const PROVIDER_CREDENTIAL_RULES = new Set(['jwt', 'aws-access-key', 'github-token', 'google-api-key', 'slack-token']);
const SOURCE_DIRECTORIES = ['scripts', 'src', 'test', 'e2e', 'tools'];

function sourceFiles(directory: string): string[] {
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    const full = path.join(directory, entry.name);
    if (entry.isDirectory()) return sourceFiles(full);
    return entry.isFile() && /\.(?:ts|astro|js|mjs|json|md|css|sh)$/.test(entry.name) ? [full] : [];
  });
}

test('givenCommittedSources_whenScannedForProviderCredentialShapes_thenNoneHasOne', () => {
  const rules = PUBLICATION_RULES.filter((rule) => PROVIDER_CREDENTIAL_RULES.has(rule.id));
  assert.equal(rules.length, PROVIDER_CREDENTIAL_RULES.size, 'a provider-credential rule is missing');
  const found = SOURCE_DIRECTORIES.flatMap(sourceFiles).flatMap((file) => {
    const text = readFileSync(file, 'utf8');
    return rules.filter((rule) => new RegExp(rule.pattern.source, rule.pattern.flags).test(text)).map((rule) => `${file}: ${rule.id}`);
  });
  assert.deepEqual(found, []);
});

test('givenProviderCredentialFixtures_whenBuiltFromPieces_thenEachStillHasTheFullShape', () => {
  for (const id of ['jwt', 'aws-access-key', 'github-token']) {
    const rule = PUBLICATION_RULES.find((candidate) => candidate.id === id)!;
    const shaped = PUBLICATION_FIXTURES['secret-shape'].reported.some(({ text }) => new RegExp(rule.pattern.source, rule.pattern.flags).test(text));
    assert.equal(shaped, true, `${id}: no fixture of that shape`);
  }
});
