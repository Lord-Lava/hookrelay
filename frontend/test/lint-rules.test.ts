import assert from 'node:assert/strict';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, test } from 'node:test';

import { ESLint } from 'eslint';

import { ERROR_KINDS } from '#server/errors.ts';
import type { ErrorKind } from '#server/errors.ts';

// The project rules of eslint.config.mjs (AGENTS.md section 15, docs/FRONTEND_PLAN.md step F.1),
// linted through ESLint's own API with the committed configuration. Source text only: no file is
// written, the paths only select which configuration blocks apply.
const frontendRoot = fileURLToPath(new URL('..', import.meta.url));
const eslint = new ESLint({ cwd: frontendRoot });

async function ruleIds(relativePath: string, code: string): Promise<string[]> {
  const [result] = await eslint.lintText(code, { filePath: path.join(frontendRoot, relativePath) });
  assert.ok(result, 'ESLint returned no result');
  return result.messages.map((message) => message.ruleId ?? `fatal: ${message.message}`);
}

const SERVER_RULE = 'hookrelay/no-server-import-in-client';

// ==================== CLIENT AND SERVER BOUNDARY TESTS ====================

describe('client modules and server modules', () => {
  const violations: ReadonlyArray<readonly [name: string, file: string, code: string]> = [
    [
      'givenClientComponentImportingServerSubpath_whenLinted_thenServerImportError',
      'src/components/Widget.tsx',
      "'use client';\nimport { healthResponse } from '#server/health.ts';\nexport const probe = healthResponse;\n",
    ],
    [
      'givenClientComponentImportingServerByRelativePath_whenLinted_thenServerImportError',
      'src/components/Widget.tsx',
      "'use client';\nimport { healthResponse } from '../server/health.ts';\nexport const probe = healthResponse;\n",
    ],
    [
      'givenClientComponentReexportingServerModule_whenLinted_thenServerImportError',
      'src/app/widget/Client.tsx',
      "'use client';\nexport * from '#server/health.ts';\n",
    ],
    [
      'givenClientComponentDynamicallyImportingServerModule_whenLinted_thenServerImportError',
      'src/components/Widget.tsx',
      "'use client';\nexport const load = () => import('#server/health.ts');\n",
    ],
  ];
  for (const [name, file, code] of violations) {
    test(name, async () => {
      // Given / When
      const rules = await ruleIds(file, code);

      // Then
      assert.deepEqual(rules, [SERVER_RULE]);
    });
  }

  test('givenServerComponentImportingServerModule_whenLinted_thenNoProblem', async () => {
    // Given
    const code = "import { healthResponse } from '#server/health.ts';\nexport const probe = healthResponse;\n";

    // When
    const rules = await ruleIds('src/app/widget/page.tsx', code);

    // Then
    assert.deepEqual(rules, []);
  });

  test('givenClientComponentImportingLibModule_whenLinted_thenNoProblem', async () => {
    // Given
    const code = "'use client';\nimport { formatPaise } from '#lib/format.ts';\nexport const show = formatPaise;\n";

    // When
    const rules = await ruleIds('src/components/Amount.tsx', code);

    // Then
    assert.deepEqual(rules, []);
  });
});

// ==================== BROWSER EXPOSURE TESTS ====================

describe('values that would reach the browser', () => {
  const violations: ReadonlyArray<readonly [name: string, code: string, rule: string]> = [
    [
      'givenNextPublicPropertyRead_whenLinted_thenRestrictedSyntaxError',
      'export const key = process.env.NEXT_PUBLIC_SECRET;\n',
      'no-restricted-syntax',
    ],
    [
      'givenNextPublicComputedRead_whenLinted_thenRestrictedSyntaxError',
      "export const key = process.env['NEXT_PUBLIC_SECRET'];\n",
      'no-restricted-syntax',
    ],
    [
      'givenNextPublicDestructuring_whenLinted_thenRestrictedSyntaxError',
      'const { NEXT_PUBLIC_SECRET } = process.env;\nexport const key = NEXT_PUBLIC_SECRET;\n',
      'no-restricted-syntax',
    ],
    [
      'givenDangerouslySetInnerHtml_whenLinted_thenNoDangerError',
      "export function Payload() {\n  return <div dangerouslySetInnerHTML={{ __html: '<b>x</b>' }} />;\n}\n",
      'react/no-danger',
    ],
    [
      'givenExplicitAny_whenLinted_thenNoExplicitAnyError',
      'export function parse(value: any) {\n  return value;\n}\n',
      '@typescript-eslint/no-explicit-any',
    ],
  ];
  for (const [name, code, rule] of violations) {
    test(name, async () => {
      // Given / When
      const rules = await ruleIds('src/components/Payload.tsx', code);

      // Then
      assert.deepEqual(rules, [rule]);
    });
  }
});

// ==================== INLINE STYLE TESTS ====================

describe('inline styles, which the production CSP refuses', () => {
  const violations: ReadonlyArray<readonly [name: string, code: string, rule: string]> = [
    [
      'givenStyleAttributeOnDomElement_whenLinted_thenForbidDomPropsError',
      "export function Box() {\n  return <div style={{ color: 'red' }} />;\n}\n",
      'react/forbid-dom-props',
    ],
    [
      'givenStylePropOnComponent_whenLinted_thenForbidComponentPropsError',
      "import { Banner } from '#components/Banner/Banner.tsx';\nexport function Box() {\n  return <Banner tone=\"info\" style={{ color: 'red' }} />;\n}\n",
      'react/forbid-component-props',
    ],
    [
      'givenStyleElement_whenLinted_thenForbidElementsError',
      "export function Box() {\n  return <style>{'p { color: red }'}</style>;\n}\n",
      'react/forbid-elements',
    ],
  ];
  for (const [name, code, rule] of violations) {
    test(name, async () => {
      // Given / When
      const rules = await ruleIds('src/components/Box.tsx', code);

      // Then
      assert.deepEqual(rules, [rule]);
    });
  }

  test('givenClassNameOnComponentAndElement_whenLinted_thenNoProblem', async () => {
    // Given: classes stay allowed (forbid-component-props forbids className by default; the rule is narrowed)
    const code =
      "import { Banner } from '#components/Banner/Banner.tsx';\n" +
      'export function Box() {\n  return <div className="a"><Banner tone="info" className="b" /></div>;\n}\n';

    // When
    const rules = await ruleIds('src/components/Box.tsx', code);

    // Then
    assert.deepEqual(rules, []);
  });
});

// ==================== TESTABILITY RULE TESTS ====================

describe('modules that must not import Next.js', () => {
  const testable = ['src/lib/clock.ts', 'src/server/session/store.ts', 'src/server/oidc/client.ts',
    'src/server/security/origin.ts', 'src/server/backend/client.ts', 'src/server/dal/render.ts', 'src/server/errors.ts',
    'src/server/dal/organizations.ts', 'src/server/dal/members.ts', 'src/server/dal/invitations.ts',
    'src/server/invitations/stash.ts', 'src/server/permissions.ts', 'src/server/forms.ts', 'src/server/shell.ts'];
  for (const file of testable) {
    test(`givenNextImportIn_${file.replaceAll(/[^A-Za-z0-9]/g, '_')}_whenLinted_thenRestrictedImportError`, async () => {
      // Given
      const code = "import { headers } from 'next/headers';\nexport const read = headers;\n";

      // When
      const rules = await ruleIds(file, code);

      // Then
      assert.deepEqual(rules, ['no-restricted-imports']);
    });
  }

  test('givenNextImportInDataAccessAdapter_whenLinted_thenNoProblem', async () => {
    // Given: src/server/dal/* are the thin adapters that may use next/headers (covered by Playwright)
    const code = "import { headers } from 'next/headers';\nexport const read = headers;\n";

    // When
    const rules = await ruleIds('src/server/dal/pages.ts', code);

    // Then
    assert.deepEqual(rules, []);
  });
});

// ==================== CROSS-BUNDLE ERROR TESTS ====================

describe('errors thrown across Next.js bundles', () => {
  const definingModule: Readonly<Record<ErrorKind, string>> = {
    BackendError: '#server/backend/problems.ts',
    ConfigError: '#server/config.ts',
    OidcGrantError: '#server/oidc/client.ts',
    RefreshUnavailableError: '#server/session/verify.ts',
    SessionEndedError: '#server/backend/problems.ts',
  };
  for (const kind of ERROR_KINDS) {
    test(`givenInstanceofWith${kind}_whenLinted_thenRestrictedSyntaxError`, async () => {
      // Given
      const code = `import { ${kind} } from '${definingModule[kind]}';\nexport const is = (error: unknown) => error instanceof ${kind};\n`;

      // When
      const rules = await ruleIds('src/server/dal/widget.ts', code);

      // Then
      assert.deepEqual(rules, ['no-restricted-syntax']);
    });
  }

  test('givenInstanceofWithNamespaceMember_whenLinted_thenRestrictedSyntaxError', async () => {
    // Given
    const code =
      "import * as problems from '#server/backend/problems.ts';\n" +
      'export const is = (error: unknown) => error instanceof problems.SessionEndedError;\n';

    // When
    const rules = await ruleIds('src/app/widget/page.tsx', code);

    // Then
    assert.deepEqual(rules, ['no-restricted-syntax']);
  });

  test('givenGuardOrBuiltInInstanceof_whenLinted_thenNoProblem', async () => {
    // Given
    const code =
      "import { isSessionEndedError } from '#server/backend/problems.ts';\n" +
      'export const is = (error: unknown) => isSessionEndedError(error) || error instanceof TypeError;\n';

    // When
    const rules = await ruleIds('src/server/dal/widget.ts', code);

    // Then
    assert.deepEqual(rules, []);
  });
});
