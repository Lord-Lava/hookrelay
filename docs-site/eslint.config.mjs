// ESLint configuration of the developer documentation site (docs/DEVELOPER_DOCS_PLAN.md Section 8.2,
// D-DD15 as amended on 2026-12-12; admission: docs/dependency-review.md). The lint step runs it with
// --max-warnings=0 after the brand check and the content lint (scripts/lint.ts): the recommended
// rules of ESLint and typescript-eslint for the TypeScript and JavaScript, eslint-plugin-astro's for
// the components and pages. Type checking stays with astro check and tsc (npm run typecheck).
import js from '@eslint/js';
import astro from 'eslint-plugin-astro';
import { defineConfig } from 'eslint/config';
import globals from 'globals';
import tseslint from 'typescript-eslint';

export default defineConfig(
  {
    // Installed, generated and built trees, and the Lighthouse fixture's deliberately heavy page.
    ignores: ['node_modules/', 'dist/', 'build/', '.astro/', 'test/fixtures/'],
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
    // The end-to-end tests run code in the browser through page.evaluate and addInitScript.
    files: ['e2e/**/*.ts'],
    languageOptions: {
      globals: { ...globals.node, ...globals.browser },
    },
  },
);
