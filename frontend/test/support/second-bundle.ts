import { registerHooks } from 'node:module';

/**
 * Next.js (Turbopack) evaluates a server module once per bundle: `instrumentation.ts`, every route
 * handler and every page get their own copy of `src/server/**`, and only `globalThis` is shared.
 * `register()` creates the process's Bff from the instrumentation copy, so the route handlers and
 * the DAL meet objects and errors made by classes they did not import (ADR-037 note 3).
 *
 * These module hooks reproduce that in a test process: {@link importFromBundle} loads a `src/`
 * module under the URL `file:///__hookrelay_bundle__/<bundle>/<real path>`, and every `src/`
 * module that it imports in turn, by `#server/...` or by a relative path, is resolved as from the
 * real file and then moved under the same prefix, so the whole graph is a second set of module
 * instances with the real source. Packages under `node_modules` stay shared, as in a Next.js
 * build. The prefix lies outside the working directory, so the coverage report skips the copies
 * and counts the real files only.
 */

const SOURCE_ROOT = new URL('../../src/', import.meta.url).href;
const BUNDLE_ROOT = 'file:///__hookrelay_bundle__/';

function bundleUrl(realUrl: string, bundle: string): string {
  return `${BUNDLE_ROOT}${bundle}${new URL(realUrl).pathname}`;
}

/** The bundle name and the real module URL behind a bundle URL, or null for any other URL. */
function parseBundleUrl(url: string): { readonly bundle: string; readonly realUrl: string } | null {
  if (!url.startsWith(BUNDLE_ROOT)) {
    return null;
  }
  const rest = url.slice(BUNDLE_ROOT.length);
  const separator = rest.indexOf('/');
  return { bundle: rest.slice(0, separator), realUrl: `file://${rest.slice(separator)}` };
}

registerHooks({
  resolve(specifier, context, nextResolve) {
    if (parseBundleUrl(specifier) !== null) {
      return { url: specifier, shortCircuit: true };
    }
    const parent = context.parentURL === undefined ? null : parseBundleUrl(context.parentURL);
    if (parent === null) {
      return nextResolve(specifier, context);
    }
    const resolved = nextResolve(specifier, { ...context, parentURL: parent.realUrl });
    return resolved.url.startsWith(SOURCE_ROOT) ? { ...resolved, url: bundleUrl(resolved.url, parent.bundle) } : resolved;
  },
  load(url, context, nextLoad) {
    const parsed = parseBundleUrl(url);
    return nextLoad(parsed === null ? url : parsed.realUrl, context);
  },
});

/** Imports `src/<sourcePath>` and its whole `src/` graph as the separate module instances of `bundle`. */
export async function importFromBundle<Module>(sourcePath: string, bundle: string): Promise<Module> {
  return (await import(bundleUrl(new URL(sourcePath, SOURCE_ROOT).href, bundle))) as Module;
}
