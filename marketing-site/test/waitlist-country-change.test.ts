// Taking a country off the list, or adding one, is a change of src/config/waitlist-countries.json and of
// nothing else. In a copy of the site only that file changes; then the copy's page, Worker and
// deployed configuration follow it, and the copy's own tests still pass.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { cpSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { after, before, describe, test } from 'node:test';
import { countryNames, ISO_3166_1, listedCountryRules, parseCountryRules } from '../src/config/waitlist-countries.ts';

const SITE = path.resolve(import.meta.dirname, '..');
const LIST = 'src/config/waitlist-countries.json';
const { countries } = parseCountryRules(listedCountryRules);

/** What the copy answers to a sign-up from each country, and what its page says. */
const PROBE = `
const { eligibility } = await import('./src/content/waitlist.ts');
const { Harness } = await import('./worker/test/harness.ts');
const answers = {};
for (const country of process.argv.slice(1)) {
  const h = new Harness();
  answers[country] = [(await h.submit('person@mail.example', { country })).status, h.db.count('waitlist_entry')];
}
console.log(JSON.stringify({ codes: eligibility.codes, text: eligibility.who.text, answers }));
`;

describe('a change of the list', () => {
  let copy = '';
  before(() => {
    copy = path.join(mkdtempSync(path.join(tmpdir(), 'country-change-')), 'marketing-site');
    for (const name of ['package.json', 'programme-statements.json', 'contract', 'contract-ref.json', 'legal', 'scripts', 'src', 'test', 'worker']) cpSync(path.join(SITE, name), path.join(copy, name), { recursive: true });
  });
  after(() => rmSync(path.dirname(copy), { recursive: true, force: true }));

  function run(args: string[]): string {
    // Without the parent's test context, which would make the copy's test run report to this one.
    const { NODE_TEST_CONTEXT: _context, ...env } = process.env;
    const result = spawnSync(process.execPath, args, { cwd: copy, encoding: 'utf8', env });
    assert.equal(result.status, 0, `${args[0]}: ${result.stdout.slice(-2000)}${result.stderr.slice(-2000)}`);
    return result.stdout;
  }

  const added = [...ISO_3166_1].find((code) => !countries.includes(code))!;
  const changes: [string, string[]][] = [
    ...countries.map((code): [string, string[]] => [`${code} taken off`, countries.filter((other) => other !== code)]),
    [`${added} added`, [...countries, added]],
  ];
  for (const [name, list] of changes) {
    test(`givenOnlyTheListChanged_whenTheSiteAndTheWorkerRun_thenBothFollow (${name})`, () => {
      const committed = JSON.parse(readFileSync(path.join(SITE, LIST), 'utf8')) as Record<string, unknown>;
      writeFileSync(path.join(copy, LIST), JSON.stringify({ ...committed, countries: list }));
      const asked = [...countries, added];
      const { codes, text, answers } = JSON.parse(run(['--input-type=module', '-e', PROBE, ...asked])) as { codes: string[]; text: string; answers: Record<string, [number, number]> };
      assert.deepEqual(codes, list);
      for (const code of asked) {
        const listed = list.includes(code);
        assert.deepEqual(answers[code], listed ? [202, 1] : [403, 0], code);
        assert.equal(text.includes(countryNames([code])[0]!), listed, `the page and ${code}`);
      }
    });
  }

  test('givenACountryTakenOff_whenTheCopysOwnTestsRun_thenNoneNamesIt', () => {
    const committed = JSON.parse(readFileSync(path.join(SITE, LIST), 'utf8')) as Record<string, unknown>;
    for (const code of countries) {
      writeFileSync(path.join(copy, LIST), JSON.stringify({ ...committed, countries: countries.filter((other) => other !== code) }));
      run(['--test', 'test/waitlist-countries.test.ts', 'worker/test/country.test.ts', 'worker/test/config.test.ts', 'worker/test/contract.test.ts', 'worker/test/submit.test.ts']);
    }
  });
});
