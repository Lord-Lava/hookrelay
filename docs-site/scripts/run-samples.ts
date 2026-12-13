// Executes every published verification sample in its pinned toolchain image, offline, against the
// known-answer vectors of docs/receiving-webhooks.md section 8 (docs/DEVELOPER_DOCS_PLAN.md Section
// 6.5, D-DD09), and runs the examples of section 9 of the same file through the same cases, with
// the clock passed as their `now` parameter. The two receiver samples run too: each on its container's loopback, sent signed requests, with its log
// checked (RECEIVER_CASES).
//
// Usage (from docs-site/): node scripts/run-samples.ts [--only node,python,...] [--samples DIR] [--no-pull]
//        node scripts/run-samples.ts --print-images (the distinct toolchain images, one per line)
//
// The vectors are read from the contract at run time (never from a copy) and written to
// build/samples/cases.tsv; each harness under test/samples/ prints "PASS <case>" or "FAIL <case>"
// per case. A run fails when a container exits non-zero or when its PASS lines differ from the
// expected case names, so a harness that skips a case cannot pass. Every container runs with
// --network none, a read-only root file system, no capabilities, no-new-privileges and the
// caller's user ID. --samples points at another samples directory, for example a copy holding an
// older sample to show that a new case fails on it (red first).
import { spawnSync } from 'node:child_process';
import { chmodSync, cpSync, mkdirSync, rmSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { codeBlocks, numberedSection } from './lib/markdown.ts';
import { SITE_ROOT } from './lib/paths.ts';
import { loadPublicSources, readPublishedFile } from './lib/sources.ts';
import { casesTsv, parseVectors, verificationCases, type VerificationCase } from './lib/vectors.ts';

// The toolchain images (PROPOSED pins of Section 6.5): the repository's existing Python and Temurin
// pins, and Node.js and Go on Alpine 3.25, whose BusyBox and OpenSSL packages fix the HIGH advisories
// of the Alpine 3.24 images (docs/dependency-review.md, "Sample toolchain images"). Every image passes
// the Trivy gate of scripts/scan-docs-sample-images.sh, with only the reviewed, expiring exceptions of
// docs-site/sample-images.trivyignore.yaml. scripts/check-stack-versions.py compares each with
// docs/stack-versions.md; Dependabot does not see them, so docs/dependency-update-procedure.md's
// manual refresh applies.
export const TOOLCHAIN_IMAGES = {
  node: 'node:26.15.0-alpine3.25@sha256:86e5f875d14818ce8131f24a3e8936c20694140045b8f03b645e60534852424e',
  python: 'python:3.13.18-alpine@sha256:758d04216452bb905dc25d2c34792b88c111eb4306b754a4cabb655293fca8a5',
  go: 'golang:1.27.5-alpine3.25@sha256:116c17d8c68fa18fe4d06e6701246279c4640780f2b45d91282fa33b3bc8e3b1',
  // Temurin's Ubuntu 24.04 image also carries the OpenSSL 3 command line that the shell sample uses.
  java: 'eclipse-temurin:25.0.5_8-jdk-noble@sha256:3c35c595580ae3342eb34e5832e8e516ded8e767efa4a5fe61b8644d44847b8e',
} as const;

const WORK = path.join(SITE_ROOT, 'build', 'samples');
const HARNESS = path.join(SITE_ROOT, 'test', 'samples');

interface Run {
  name: string;
  image: string;
  command: string[];
  cases: readonly { name: string }[];
  workMount?: string;
  env?: Record<string, string>;
}

/**
 * Pulls each image with bounded retries (Section 8.2; the gates run on every full Verify run, so a
 * transient registry error such as Docker Hub's 429 must not fail an unrelated pull request):
 * `attempts` tries per image, waiting `delays[n]` milliseconds before the (n+2)-th. Returns the
 * images that could not be pulled. `run` and `sleep` are injectable for the tests.
 */
export function pullImages(images: readonly string[], attempts = 3, delays: readonly number[] = [10_000, 30_000],
  run: (image: string) => number | null = (image) => spawnSync('docker', ['pull', '--quiet', image], { stdio: 'inherit', timeout: 600_000 }).status,
  sleep: (milliseconds: number) => void = (milliseconds) => Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, milliseconds)): string[] {
  const failed: string[] = [];
  for (const image of new Set(images)) {
    let pulled = false;
    for (let attempt = 1; attempt <= attempts && !pulled; attempt += 1) {
      if (attempt > 1) sleep(delays[attempt - 2] ?? delays.at(-1) ?? 0);
      pulled = run(image) === 0;
      if (!pulled) console.error(`docker pull ${image.split('@')[0]}: attempt ${attempt} of ${attempts} failed`);
    }
    if (!pulled) failed.push(image);
  }
  return failed;
}

/** The three section 9 examples, by language, from the contract's own text. */
export function section9Examples(markdown: string): { java: string; node: string; python: string } {
  const section = numberedSection(markdown, 9);
  if (section === null) {
    throw new Error('docs/receiving-webhooks.md has no "## 9." section');
  }
  const blocks = codeBlocks(section);
  const pick = (language: string) => {
    const matches = blocks.filter((block) => block.language === language);
    if (matches.length !== 1) {
      throw new Error(`section 9: expected one ${language} example, found ${matches.length}`);
    }
    return matches[0]!.code + '\n';
  };
  return { java: pick('java'), node: pick('js'), python: pick('python') };
}

/**
 * The receiver samples' cases: test/samples/{node,python}/receiver* run each receiver on the
 * container's loopback, send it signed requests and check its log (one line per delivery, control
 * characters of the webhook-id escaped, no line forged through CR/LF in a header).
 */
export const RECEIVER_CASES: readonly { name: string }[] = [
  'givenSignedDelivery_whenReceivedTwice_thenAcknowledgedAndLoggedOnce',
  'givenC1ControlCharactersInSignedWebhookId_whenLogged_thenEscaped',
  'givenCrLfInWebhookId_whenSent_thenRefusedBeforeLoggingAndNoForgedLine',
].map((name) => ({ name }));

/**
 * The cases a section 9 example must pass: every case, except that the Java and Python examples
 * decode the standard alphabet only (section 9 says so and names the URL-safe decoders for legacy
 * secrets), so the legacy-alphabet cases apply to the Node.js example as written, and to the Java
 * and Python examples with section 9's decoder advice applied (section9LegacyVariants).
 */
export function section9Cases(cases: readonly VerificationCase[], language: 'java' | 'node' | 'python'): VerificationCase[] {
  return language === 'node' ? [...cases] : cases.filter((entry) => !entry.legacySecret);
}

/**
 * The Java and Python examples of section 9 with its advice for a legacy URL-safe secret applied:
 * "use Base64.getUrlDecoder() in Java or base64.urlsafe_b64decode (after restoring = padding) in
 * Python". Only the secret's decoder changes; the signature is still compared in the standard
 * alphabet. Throws when an example no longer has exactly the decoder the advice replaces, so a
 * change to section 9 cannot leave the advice untested.
 */
export function section9LegacyVariants(examples: { java: string; python: string }): { java: string; python: string } {
  const replaceOnce = (text: string, from: string, to: string, language: string) => {
    if (text.split(from).length !== 2) throw new Error(`section 9: the ${language} example must call ${from} exactly once`);
    return text.replace(from, to);
  };
  const pythonSecret = 'secret.removeprefix("whsec_")';
  return {
    java: replaceOnce(examples.java, 'Base64.getDecoder()', 'Base64.getUrlDecoder()', 'Java'),
    python: replaceOnce(examples.python, `base64.b64decode(${pythonSecret})`,
      `base64.urlsafe_b64decode(${pythonSecret} + "=" * (-len(${pythonSecret}) % 4))`, 'Python'),
  };
}

/**
 * The request samples of one language (Section 6.5; scripts/check-requests.ts checks what they send
 * against the projection): the published files under samples/curl/ or samples/<language>/requests/,
 * each a case named by its file name. Read from public-sources.json, so this runner needs no
 * package beyond Node's standard library.
 */
export function requestSampleCases(published: readonly string[], language: 'curl' | 'go' | 'java' | 'node' | 'python'): { name: string }[] {
  const directory = language === 'curl' ? 'docs-site/samples/curl/' : `docs-site/samples/${language}/requests/`;
  return published.filter((file) => file.startsWith(directory) && !file.slice(directory.length).includes('/'))
    .map((file) => ({ name: path.posix.basename(file) })).sort((first, second) => first.name.localeCompare(second.name));
}

/**
 * The request samples of one language that send an Idempotency-Key (their text reads
 * IDEMPOTENCY_KEY; scripts/check-requests.ts requires that of every operation that takes the header).
 */
export function idempotentSampleCases(published: readonly string[], language: 'curl' | 'go' | 'java' | 'node' | 'python',
  read: (file: string) => string): { name: string }[] {
  const directory = language === 'curl' ? 'docs-site/samples/curl/' : `docs-site/samples/${language}/requests/`;
  return requestSampleCases(published, language).filter((entry) => read(directory + entry.name).includes('IDEMPOTENCY_KEY'));
}

/** The idempotency key the runner sets for the second run of an idempotent sample. */
export const IDEMPOTENCY_KEY = 'order-1234-created';

/**
 * A shell condition that runs an idempotent request sample twice (`runner "$f"`): without
 * IDEMPOTENCY_KEY it must stop with a non-zero status and a message naming the variable, before any
 * request; with the variable set it must get past that check and attempt its request, which the
 * container's missing network refuses (`attempted`: the output that proves the attempt).
 */
export function idempotencyGuard(runner: string, attempted: string): string {
  return `{ ! out=$(env -u IDEMPOTENCY_KEY ${runner} "$f" 2>&1) && printf '%s\\n' "$out" | grep -q IDEMPOTENCY_KEY `
    + `&& ! printf '%s\\n' "$out" | grep -qiE '${attempted}' `
    + `&& { out=$(env IDEMPOTENCY_KEY=${IDEMPOTENCY_KEY} ${runner} "$f" 2>&1); true; } `
    + `&& ! printf '%s\\n' "$out" | grep -q IDEMPOTENCY_KEY && printf '%s\\n' "$out" | grep -qiE '${attempted}'; }`;
}

/** A shell loop that runs `check` on every file of a directory and prints PASS or FAIL with the file name. */
function eachFile(glob: string, check: string, only = ''): string {
  const filter = only === '' ? '' : `grep -q ${only} "$f" || continue; `;
  return `set -u; for f in ${glob}; do ${filter}n=$(basename "$f"); if ${check}; then echo "PASS $n"; else echo "FAIL $n"; fi; done`;
}

/** What the idempotency runs give every sample besides IDEMPOTENCY_KEY: a closed loopback port (not one of fetch's blocked ports). */
const REQUEST_ENVIRONMENT = { API_BASE: 'http://127.0.0.1:59999', API_KEY: 'sample-runner-key', DELIVERY_ID: '00000000-0000-4000-8000-000000000000' };

function runs(samples: string, cases: VerificationCase[], published: readonly string[], read: (file: string) => string): (Run & { samples: string })[] {
  const list: Run[] = [
    { name: 'node', image: TOOLCHAIN_IMAGES.node, cases,
      command: ['node', '/harness/node/harness.mjs', '/work/cases.tsv', '/samples/node/verify.mjs'] },
    { name: 'python', image: TOOLCHAIN_IMAGES.python, cases,
      command: ['python3', '-I', '/harness/python/harness.py', '/work/cases.tsv', '--sample', '/samples/python/verify.py'] },
    { name: 'receiver-node', image: TOOLCHAIN_IMAGES.node, cases: RECEIVER_CASES,
      command: ['node', '/harness/node/receiver-harness.mjs', '/samples/node/receiver.mjs'] },
    { name: 'receiver-python', image: TOOLCHAIN_IMAGES.python, cases: RECEIVER_CASES,
      command: ['python3', '-I', '/harness/python/receiver_harness.py', '/samples/python/receiver.py'] },
    { name: 'go', image: TOOLCHAIN_IMAGES.go, cases, workMount: 'go-module',
      env: { GOTOOLCHAIN: 'local', GOFLAGS: '-mod=mod', GOCACHE: '/tmp/go-cache', GOPATH: '/tmp/go', CGO_ENABLED: '0',
        HOME: '/tmp' },
      command: ['sh', '-c', 'cd /module && go vet ./... && go run ./cmd/harness /work/cases.tsv'] },
    { name: 'java', image: TOOLCHAIN_IMAGES.java, cases,
      command: ['sh', '-c', 'javac -Xlint:all -Werror -d /tmp/classes /samples/java/WebhookVerifier.java '
        + '/harness/java/Harness.java && java -cp /tmp/classes Harness /work/cases.tsv'] },
    { name: 'shell', image: TOOLCHAIN_IMAGES.java, cases,
      command: ['sh', '/harness/shell/harness.sh', '/work/cases.tsv', '/samples/shell/verify.sh'] },
    // docs/receiving-webhooks.md section 9, each example with the case's clock as its `now`
    // parameter: the Node.js example on every case, the Java and Python examples on every case but
    // the legacy-alphabet ones (section9Cases).
    { name: 'section9-node', image: TOOLCHAIN_IMAGES.node, cases: section9Cases(cases, 'node'),
      command: ['node', '/harness/node/harness.mjs', '/work/cases.tsv', '--section9', '/work/section9/verify.js'] },
    { name: 'section9-python', image: TOOLCHAIN_IMAGES.python, cases: section9Cases(cases, 'python'),
      command: ['python3', '-I', '/harness/python/harness.py', '/work/cases-standard.tsv', '--section9', '/work/section9/verify.py'] },
    { name: 'section9-java', image: TOOLCHAIN_IMAGES.java, cases: section9Cases(cases, 'java'),
      command: ['sh', '-c', 'javac -Xlint:all -Werror -d /tmp/classes /work/section9/WebhookVerifier.java '
        + '/harness/java/Section9Harness.java && java -cp /tmp/classes Section9Harness /work/cases-standard.tsv'] },
    // Section 9's advice for a legacy URL-safe secret, applied to the Java and Python examples and
    // run on the legacy-alphabet cases (section9LegacyVariants).
    { name: 'section9-legacy-python', image: TOOLCHAIN_IMAGES.python, cases: cases.filter((entry) => entry.legacySecret),
      command: ['python3', '-I', '/harness/python/harness.py', '/work/cases-legacy.tsv', '--section9', '/work/section9-legacy/verify.py'] },
    { name: 'section9-legacy-java', image: TOOLCHAIN_IMAGES.java, cases: cases.filter((entry) => entry.legacySecret),
      command: ['sh', '-c', 'javac -Xlint:all -Werror -d /tmp/classes /work/section9-legacy/WebhookVerifier.java '
        + '/harness/java/Section9Harness.java && java -cp /tmp/classes Section9Harness /work/cases-legacy.tsv'] },
    // The request samples compile (each language's own checker, warnings as errors); what they send
    // is checked against the projection by scripts/check-requests.ts, and they run against a live
    // stack in DD.3.
    { name: 'requests-curl', image: TOOLCHAIN_IMAGES.java, cases: requestSampleCases(published, 'curl'),
      command: ['sh', '-c', eachFile('/samples/curl/*.sh', 'sh -n "$f"')] },
    { name: 'requests-node', image: TOOLCHAIN_IMAGES.node, cases: requestSampleCases(published, 'node'),
      command: ['sh', '-c', eachFile('/samples/node/requests/*.mjs', 'node --check "$f"')] },
    { name: 'requests-python', image: TOOLCHAIN_IMAGES.python, cases: requestSampleCases(published, 'python'),
      command: ['sh', '-c', eachFile('/samples/python/requests/*.py',
        'python3 -I -W error -c "import pathlib, sys; compile(pathlib.Path(sys.argv[1]).read_text(), sys.argv[1], \'exec\')" "$f"')] },
    { name: 'requests-go', image: TOOLCHAIN_IMAGES.go, cases: requestSampleCases(published, 'go'),
      env: { GOTOOLCHAIN: 'local', GOCACHE: '/tmp/go-cache', GOPATH: '/tmp/go', CGO_ENABLED: '0', HOME: '/tmp' },
      command: ['sh', '-c', `cd /tmp && ${eachFile('/samples/go/requests/*.go', '[ -z "$(gofmt -l "$f")" ] && go vet "$f"')}`] },
    { name: 'requests-java', image: TOOLCHAIN_IMAGES.java, cases: requestSampleCases(published, 'java'),
      command: ['sh', '-c', 'javac -Xlint:all -Werror -d /tmp/classes /samples/java/requests/*.java && '
        + eachFile('/samples/java/requests/*.java', 'true')] },
    // The samples that send an Idempotency-Key read it from IDEMPOTENCY_KEY, the client's own stable
    // ID: each must stop with a clear message when it is not set and attempt its request when it is
    // (idempotencyGuard). The Temurin image has no curl, so the curl samples run against a stand-in
    // on PATH (/work/bin/curl) that prints its arguments, which must carry the key.
    { name: 'idempotency-curl', image: TOOLCHAIN_IMAGES.java, cases: idempotentSampleCases(published, 'curl', read),
      env: { ...REQUEST_ENVIRONMENT, PATH: '/work/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin' },
      command: ['sh', '-c', eachFile('/samples/curl/*.sh', idempotencyGuard('sh', `curl-stand-in: Idempotency-Key: ${IDEMPOTENCY_KEY}`), 'IDEMPOTENCY_KEY')] },
    { name: 'idempotency-node', image: TOOLCHAIN_IMAGES.node, cases: idempotentSampleCases(published, 'node', read),
      env: REQUEST_ENVIRONMENT,
      command: ['sh', '-c', eachFile('/samples/node/requests/*.mjs', idempotencyGuard('node', 'ECONNREFUSED'), 'IDEMPOTENCY_KEY')] },
    { name: 'idempotency-python', image: TOOLCHAIN_IMAGES.python, cases: idempotentSampleCases(published, 'python', read),
      env: REQUEST_ENVIRONMENT,
      command: ['sh', '-c', eachFile('/samples/python/requests/*.py', idempotencyGuard('python3 -I', 'Connection refused'), 'IDEMPOTENCY_KEY')] },
    { name: 'idempotency-go', image: TOOLCHAIN_IMAGES.go, cases: idempotentSampleCases(published, 'go', read),
      env: { ...REQUEST_ENVIRONMENT, GOTOOLCHAIN: 'local', GOCACHE: '/tmp/go-cache', GOPATH: '/tmp/go', CGO_ENABLED: '0', HOME: '/tmp' },
      command: ['sh', '-c', `cd /tmp && ${eachFile('/samples/go/requests/*.go', idempotencyGuard('go run', 'connection refused'), 'IDEMPOTENCY_KEY')}`] },
    { name: 'idempotency-java', image: TOOLCHAIN_IMAGES.java, cases: idempotentSampleCases(published, 'java', read),
      env: REQUEST_ENVIRONMENT,
      command: ['sh', '-c', eachFile('/samples/java/requests/*.java', idempotencyGuard('java', 'ConnectException'), 'IDEMPOTENCY_KEY')] },
  ];
  return list.map((run) => ({ ...run, samples }));
}

function prepare(samples: string, markdown: string): VerificationCase[] {
  const cases = verificationCases(parseVectors(markdown));
  rmSync(WORK, { recursive: true, force: true });
  mkdirSync(path.join(WORK, 'section9'), { recursive: true });
  // The stand-in for curl of the idempotency-curl run: it prints its arguments and fails as an
  // unreachable host would (curl's exit status 7).
  mkdirSync(path.join(WORK, 'bin'), { recursive: true });
  writeFileSync(path.join(WORK, 'bin', 'curl'), '#!/bin/sh\nfor argument in "$@"; do printf \'curl-stand-in: %s\\n\' "$argument"; done\nexit 7\n');
  chmodSync(path.join(WORK, 'bin', 'curl'), 0o755);
  writeFileSync(path.join(WORK, 'cases.tsv'), casesTsv(cases));
  writeFileSync(path.join(WORK, 'cases-standard.tsv'), casesTsv(section9Cases(cases, 'java')));
  const examples = section9Examples(markdown);
  writeFileSync(path.join(WORK, 'section9', 'WebhookVerifier.java'), examples.java);
  writeFileSync(path.join(WORK, 'section9', 'verify.js'), examples.node);
  writeFileSync(path.join(WORK, 'section9', 'verify.py'), examples.python);
  const legacy = section9LegacyVariants(examples);
  mkdirSync(path.join(WORK, 'section9-legacy'), { recursive: true });
  writeFileSync(path.join(WORK, 'cases-legacy.tsv'), casesTsv(cases.filter((entry) => entry.legacySecret)));
  writeFileSync(path.join(WORK, 'section9-legacy', 'WebhookVerifier.java'), legacy.java);
  writeFileSync(path.join(WORK, 'section9-legacy', 'verify.py'), legacy.python);
  // The Go harness is a module; the sample becomes its webhooks package.
  const module = path.join(WORK, 'go-module');
  cpSync(path.join(HARNESS, 'go'), module, { recursive: true });
  mkdirSync(path.join(module, 'webhooks'), { recursive: true });
  cpSync(path.join(samples, 'go', 'verify.go'), path.join(module, 'webhooks', 'verify.go'));
  return cases;
}

/**
 * The problems of one harness run: a container that did not run or exited non-zero, an expected
 * case without its PASS line, or a PASS line for a case nobody expects (status: the exit status, or
 * why docker could not run).
 */
export function verdict(name: string, status: number | string | null, output: string, expected: readonly string[]): string[] {
  const problems: string[] = [];
  if (typeof status === 'string') {
    problems.push(`${name}: ${status}`);
  } else if (status !== 0) {
    problems.push(`${name}: exit status ${status}`);
  }
  const passed = new Set([...output.matchAll(/^PASS (\S+)$/gm)].map((match) => match[1]!));
  for (const caseName of expected.filter((entry) => !passed.has(entry))) {
    problems.push(`${name}: case ${caseName} did not pass`);
  }
  for (const caseName of [...passed].filter((entry) => !expected.includes(entry))) {
    problems.push(`${name}: unexpected case ${caseName}`);
  }
  return problems;
}

function execute(run: Run & { samples: string }): string[] {
  const user = typeof process.getuid === 'function' ? [`--user`, `${process.getuid()}:${process.getgid?.()}`] : [];
  const mounts = ['-v', `${run.samples}:/samples:ro`, '-v', `${HARNESS}:/harness:ro`, '-v', `${WORK}:/work:ro`];
  if (run.workMount) {
    mounts.push('-v', `${path.join(WORK, run.workMount)}:/module`);
  }
  const env = Object.entries(run.env ?? {}).flatMap(([key, value]) => ['-e', `${key}=${value}`]);
  // No network, no capabilities and no privilege gain (the reachability statements of
  // sample-images.trivyignore.yaml rely on these flags).
  const result = spawnSync('docker', ['run', '--rm', '--network', 'none', '--read-only', '--tmpfs', '/tmp:exec',
    '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges', ...user, ...mounts, ...env, run.image, ...run.command],
    { encoding: 'utf8', timeout: 300_000 });
  const output = `${result.stdout ?? ''}${result.stderr ?? ''}`;
  const expected = run.cases.map((entry) => entry.name);
  const problems = verdict(run.name, result.error ? `docker could not run: ${result.error.message}` : result.status, output, expected);
  console.log(`--- ${run.name} (${run.image.split('@')[0]})\n${output.trimEnd()}`);
  return problems;
}

export function main(argv: string[] = process.argv.slice(2)): number {
  const { values } = parseArgs({ args: argv, options: {
    only: { type: 'string' }, samples: { type: 'string' },
    'print-images': { type: 'boolean', default: false }, 'no-pull': { type: 'boolean', default: false },
  } });
  if (values['print-images']) {
    console.log([...new Set(Object.values(TOOLCHAIN_IMAGES))].join('\n'));
    return 0;
  }
  const samples = path.resolve(values.samples ?? path.join(SITE_ROOT, 'samples'));
  const markdown = readPublishedFile('docs/receiving-webhooks.md');
  const cases = prepare(samples, markdown);
  const only = values.only?.split(',');
  const sources = loadPublicSources();
  const selected = runs(samples, cases, sources.published, (file) => readPublishedFile(file, sources))
    .filter((run) => !only || only.includes(run.name));
  const unpulled = values['no-pull'] ? [] : pullImages(selected.map((run) => run.image));
  const problems = [...unpulled.map((image) => `docker could not pull ${image} after 3 attempts`), ...selected.flatMap(execute)];
  mkdirSync(path.join(SITE_ROOT, 'build', 'reports'), { recursive: true });
  writeFileSync(path.join(SITE_ROOT, 'build', 'reports', 'samples.json'), JSON.stringify({
    runs: selected.map((run) => ({ name: run.name, image: run.image, cases: run.cases.length })), problems,
  }, null, 2) + '\n');
  for (const problem of problems) {
    console.error(`FAIL ${problem}`);
  }
  console.error(`${problems.length === 0 ? 'OK' : 'FAIL'}: samples: ${selected.length} runs, ${problems.length} problems`);
  return problems.length === 0 ? 0 : 1;
}

if (import.meta.main) {
  process.exitCode = main();
}
