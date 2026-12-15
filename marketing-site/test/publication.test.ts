// scripts/check-publication.ts, the publication scanner of plan COPY-4 (maintainer review F04). Every
// COPY-4 category maps to rules (COPY4_CATEGORIES) and to fixtures that must be reported and that
// must pass (PUBLICATION_FIXTURES); the tests below run each category's fixtures, so a category
// without a rule or without fixtures fails here.
import assert from 'node:assert/strict';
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
