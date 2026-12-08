// ESLint flat configuration of the dashboard (step F.1 of docs/FRONTEND_PLAN.md): eslint-config-next
// (core web vitals and TypeScript) plus the project rules of AGENTS.md section 15. `npm run lint`
// allows no warning (--max-warnings=0); scripts/check-frontend.py repeats the source bans in CI.
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { defineConfig, globalIgnores } from 'eslint/config';
import nextVitals from 'eslint-config-next/core-web-vitals';
import nextTypeScript from 'eslint-config-next/typescript';

const serverDirectory = path.join(path.dirname(fileURLToPath(import.meta.url)), 'src', 'server');

/**
 * A module that starts with the 'use client' directive must not import a server module, by the
 * `#server/...` subpath import or by a relative path into src/server/. Every server module also
 * imports 'server-only', which fails the build when a client module reaches it indirectly.
 */
const noServerImportInClient = {
  meta: {
    type: 'problem',
    schema: [],
    messages: {
      serverImport: "A 'use client' module must not import the server module '{{source}}'.",
    },
  },
  create(context) {
    let clientModule = false;
    const check = (node, source) => {
      if (!clientModule || typeof source !== 'string') {
        return;
      }
      const target = source.startsWith('.') ? path.resolve(path.dirname(context.filename), source) : null;
      const intoServer =
        target !== null && (target === serverDirectory || target.startsWith(serverDirectory + path.sep));
      if (source.startsWith('#server/') || intoServer) {
        context.report({ node, messageId: 'serverImport', data: { source } });
      }
    };
    return {
      Program(node) {
        clientModule = node.body.some(
          (statement) => statement.type === 'ExpressionStatement' && statement.directive === 'use client',
        );
      },
      ImportDeclaration(node) {
        check(node, node.source.value);
      },
      ExportNamedDeclaration(node) {
        if (node.source) {
          check(node, node.source.value);
        }
      },
      ExportAllDeclaration(node) {
        check(node, node.source.value);
      },
      ImportExpression(node) {
        if (node.source.type === 'Literal') {
          check(node, node.source.value);
        }
      },
    };
  },
};

const nextPublicMessage =
  'NEXT_PUBLIC_ variables are inlined into the browser bundle; the dashboard reads configuration on the server only.';

export default defineConfig([
  ...nextVitals,
  ...nextTypeScript,
  globalIgnores(['.next/**', 'out/**', 'build/**', 'next-env.d.ts']),
  {
    plugins: {
      hookrelay: { rules: { 'no-server-import-in-client': noServerImportInClient } },
    },
    rules: {
      '@typescript-eslint/no-explicit-any': 'error',
      'react/no-danger': 'error',
      'hookrelay/no-server-import-in-client': 'error',
      'no-restricted-syntax': [
        'error',
        {
          selector: "MemberExpression[object.property.name='env'][property.name=/^NEXT_PUBLIC_/]",
          message: nextPublicMessage,
        },
        {
          selector: "MemberExpression[object.property.name='env'][property.value=/^NEXT_PUBLIC_/]",
          message: nextPublicMessage,
        },
        {
          selector: "VariableDeclarator[init.property.name='env'] > ObjectPattern > Property[key.name=/^NEXT_PUBLIC_/]",
          message: nextPublicMessage,
        },
      ],
    },
  },
  {
    // Testability rule (docs/FRONTEND_PLAN.md section 5.2): these modules take clock, fetch,
    // configuration and randomness as parameters and are unit-tested without Next.js.
    files: [
      'src/server/session/**',
      'src/server/oidc/**',
      'src/server/security/**',
      'src/server/backend/**',
      'src/lib/**',
    ],
    rules: {
      'no-restricted-imports': [
        'error',
        {
          patterns: [
            {
              group: ['next', 'next/*'],
              message: 'Testable modules must not import Next.js; pass the dependency as a parameter.',
            },
          ],
        },
      ],
    },
  },
]);
