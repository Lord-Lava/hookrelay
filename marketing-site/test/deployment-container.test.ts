// The post-deploy check runs in a container that sees only what check-deployment-in-container.sh mounts
// (MW.5). A module that it imports from outside the mounts stops it with ERR_MODULE_NOT_FOUND before it
// checks anything, and a failed production check starts the rollback.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { describe, test } from 'node:test';

const SITE = path.resolve(import.meta.dirname, '..');
const REPOSITORY = path.resolve(SITE, '..');
const RELATIVE_IMPORT = /(?:\bfrom|\bimport)\s*\(?\s*['"](\.{1,2}\/[^'"]+)['"]/g;

/** Every file that `entry` loads through relative imports, itself included. */
function modulesOf(entry: string, seen = new Set<string>()): Set<string> {
  if (seen.has(entry)) return seen;
  seen.add(entry);
  for (const match of readFileSync(entry, 'utf8').matchAll(RELATIVE_IMPORT)) modulesOf(path.resolve(path.dirname(entry), match[1]!), seen);
  return seen;
}

/** The directories of the repository that the script mounts at the place where the check expects them. */
function mountedDirectories(script: string): string[] {
  const mounts = [...script.matchAll(/-v "\$PWD(\/[^:"]*)?:(\/[^:"]+):ro"/g)];
  return mounts.filter((mount) => path.join(SITE, mount[1] ?? '') === path.join(REPOSITORY, mount[2]!.replace(/^\/site(?=\/|$)/, '/marketing-site')))
    .map((mount) => path.join(SITE, mount[1] ?? ''));
}

describe('the container of the post-deploy check', () => {
  test('givenEveryModuleOfTheCheck_whenTheContainerMountsAreRead_thenEachModuleIsMounted', () => {
    const mounted = mountedDirectories(readFileSync(path.join(SITE, 'scripts', 'check-deployment-in-container.sh'), 'utf8'));
    const modules = [...modulesOf(path.join(SITE, 'scripts', 'check-deployment.ts'))];
    assert.ok(modules.some((module) => module.startsWith(path.join(REPOSITORY, 'docs-site') + path.sep)), 'the check still imports from docs-site');
    const missing = modules.filter((module) => !mounted.some((directory) => module.startsWith(directory + path.sep)));
    assert.deepEqual(missing.map((module) => path.relative(REPOSITORY, module)), []);
  });
});
