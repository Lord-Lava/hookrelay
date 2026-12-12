// Runs the verification cases (scripts/run-samples.ts writes cases.tsv from the contract's vectors)
// against samples/node/verify.mjs, or with --section9 FILE against the Node.js example that
// scripts/run-samples.ts extracted from docs/receiving-webhooks.md section 9. That example reads the
// clock itself, so it runs in a vm context whose Date.now() returns the case's "now".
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
  verifyCase = (entry) => {
    const RealDate = Date;
    class FixedDate extends RealDate {
      static now() {
        return entry.now * 1000;
      }
    }
    const context = vm.createContext({ require: createRequire(import.meta.url), Buffer, Date: FixedDate });
    vm.runInContext(`${source}\nglobalThis.__verify = verify;`, context);
    return context.__verify(entry.secret, entry.id, entry.timestamp, entry.body, entry.signatureHeader);
  };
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
