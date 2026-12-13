// ESLint configuration of the developer documentation site (docs/DEVELOPER_DOCS_PLAN.md Section 8.2,
// D-DD15 as amended on 2026-12-12; admission: docs/dependency-review.md, D-DD32). The lint step runs
// it with --max-warnings=0 after the brand check and the content lint (scripts/lint.ts), offline in a
// container (scripts/run-in-container.sh): the recommended rules of ESLint and typescript-eslint for
// the TypeScript and JavaScript, eslint-plugin-astro's for the components and pages, and two of the
// plugin's security rules that keep contract text from ever being interpreted as HTML or script.
// Type checking stays with astro check and tsc (npm run typecheck).
import js from '@eslint/js';
import astro from 'eslint-plugin-astro';
import { defineConfig } from 'eslint/config';
import globals from 'globals';
import tseslint from 'typescript-eslint';

export default defineConfig(
  {
    // Installed, generated and built trees (build/ also holds the Lighthouse self-test's fixture page).
    ignores: ['node_modules/', 'dist/', 'build/', '.astro/'],
  },
  js.configs.recommended,
  tseslint.configs.recommended,
  astro.configs.recommended,
  {
    languageOptions: {
      globals: { ...globals.node },
    },
    linterOptions: {
      reportUnusedDisableDirectives: 'error',
    },
    rules: {
      // A leading underscore marks a value that is deliberately unused (for example a destructured
      // member that is removed from a copy).
      '@typescript-eslint/no-unused-vars': ['error', { argsIgnorePattern: '^_', varsIgnorePattern: '^_', destructuredArrayIgnorePattern: '^_' }],
    },
  },
  {
    // The reference renders text from the contract: never as HTML (set:html), and no inline script
    // beside the ones Starlight emits, whose hashes the CSP lists (csp-inline.json).
    files: ['**/*.astro'],
    rules: {
      'astro/no-set-html-directive': 'error',
      'astro/no-unsafe-inline-scripts': 'error',
    },
  },
  {
    // The end-to-end tests run code in the browser through page.evaluate and addInitScript.
    files: ['e2e/**/*.ts'],
    languageOptions: {
      globals: { ...globals.node, ...globals.browser },
    },
  },
);
