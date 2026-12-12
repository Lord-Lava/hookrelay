// A Vite plugin that records which source modules end up in which emitted file, for the
// third-party notices of the JavaScript and CSS the site ships (docs/DEVELOPER_DOCS_PLAN.md Section
// 7.5). It writes build/reports/bundle-modules.json (outside dist/, never deployed): for every
// emitted chunk its file name, its module IDs and the CSS files it imports. The module IDs are
// absolute paths on the build machine, which is why the report never goes into dist/.
import { mkdirSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import type { Plugin } from 'vite';

export interface BundleRecord {
  environment: string;
  fileName: string;
  modules: string[];
  importedCss: string[];
}

export function moduleReport(reportDirectory: string): Plugin {
  const records: BundleRecord[] = [];
  return {
    name: 'docs-site:module-report',
    apply: 'build',
    generateBundle(_options, bundle) {
      const environment = (this as { environment?: { name?: string } }).environment?.name ?? 'unknown';
      for (const output of Object.values(bundle)) {
        if (output.type !== 'chunk') continue;
        const metadata = (output as { viteMetadata?: { importedCss?: Set<string> } }).viteMetadata;
        records.push({ environment, fileName: output.fileName, modules: Object.keys(output.modules ?? {}).sort(),
          importedCss: [...(metadata?.importedCss ?? [])].sort() });
      }
      mkdirSync(reportDirectory, { recursive: true });
      writeFileSync(path.join(reportDirectory, 'bundle-modules.json'), JSON.stringify(records, null, 2) + '\n');
    },
  };
}
