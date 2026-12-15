// The guard of `npm run lint` and `npm test` (decision D-DD32): both load eslint-plugin-astro, which
// the maintainer approved on 2026-12-14 as an AGENTS.md section 2.1 exception on condition that it
// runs only in the read-only, network-less container of scripts/run-in-container.sh, which sets the
// marker below. Without it, the scripts stop before any third-party code runs and name the command
// to use instead. The marker is a guard against an accidental host run, not a security boundary:
// running eslint or node --test directly still bypasses it, which the README forbids.
//
// Usage: node scripts/require-container.ts <script name>
export const CONTAINER_MARKER = 'MARKETING_SITE_OFFLINE_CONTAINER';

export function insideContainer(environment: NodeJS.ProcessEnv = process.env): boolean {
  return environment[CONTAINER_MARKER] === '1';
}

if (import.meta.main) {
  if (!insideContainer()) {
    const script = process.argv[2] ?? 'lint';
    console.error(`npm run ${script} loads eslint-plugin-astro, which runs only in the offline container `
      + `(docs/dependency-review.md, D-DD32; the marketing site follows the same rule): run scripts/run-in-container.sh ${script} instead.`);
    process.exitCode = 1;
  }
}
