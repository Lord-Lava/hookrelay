// Runs the verification cases (scripts/run-samples.ts writes cases.tsv from the contract's vectors)
// against samples/node/verify.mjs, or with --section9 FILE against the Node.js example that
// scripts/run-samples.ts extracted from docs/receiving-webhooks.md section 9. That example is a
// CommonJS function, so it runs in a vm context; the case's "now" is passed as its clock parameter,
// and the context's Date.now() throws, so the example cannot fall back to the system clock.
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import vm from 'node:vm';

const [casesFile, mode, examplePath] = process.argv.slice(2);
const cases = readFileSync(casesFile, 'utf8').trim().split('\n').map((line) => {
  const [name, secret, id, timestamp, body, signatureHeader, now, expected] = line.split('\t');
  return { name, secret, id, timestamp, body: Buffer.from(body, 'base64'), signatureHeader, now: Number(now),
    expected: expected === 'true' };
});

let verifyCase;
if (mode === '--section9') {
  const source = readFileSync(examplePath, 'utf8');
  class NoClock extends Date {
    static now() {
      throw new Error('the section 9 example read the system clock instead of its now parameter');
    }
  }
  const context = vm.createContext({ require: createRequire(import.meta.url), Buffer, Date: NoClock });
  vm.runInContext(`${source}\nglobalThis.__verify = verify;`, context);
  verifyCase = (entry) => context.__verify(entry.secret, entry.id, entry.timestamp, entry.body, entry.signatureHeader,
    entry.now);
} else {
  const { verify } = await import(mode);
  verifyCase = (entry) => verify(entry.secret, entry.id, entry.timestamp, entry.body, entry.signatureHeader, entry.now);
}

let failures = 0;
for (const entry of cases) {
  const actual = verifyCase(entry);
  const passed = actual === entry.expected;
  failures += passed ? 0 : 1;
  console.log(`${passed ? 'PASS' : 'FAIL'} ${entry.name}${passed ? '' : ` (expected ${entry.expected}, got ${actual})`}`);
}
process.exitCode = failures === 0 ? 0 : 1;
